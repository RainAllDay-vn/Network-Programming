package com.fileshare.server.net;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.pipeline.RequestRouter;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.net.Socket;
import java.net.SocketException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Per-connection server worker that reads LTV frames sequentially and serializes outbound writes.
 */
public final class ClientSession implements Runnable, AutoCloseable {

    private static final int DRAIN_TIMEOUT_MS = 200;
    private static final int MAX_DRAIN_BYTES = 2 * LtvFrame.MAX_FRAME_LENGTH;
    private static final int MAX_REMEMBERED_TRANSFERS = 100;

    private final String connId;
    private final Socket socket;
    private final String remoteAddress;
    private final Instant connectedAt;
    private final SessionRegistry registry;
    private final RequestRouter router;
    private final Object sendLock = new Object();
    private final Set<UUID> rejectedTransfers = new HashSet<>();
    private final ExecutorService events = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "session-events");
        thread.setDaemon(true);
        return thread;
    });

    private volatile ConnectionState state = ConnectionState.CONNECTED;
    private volatile Long userId;
    private volatile String username;
    private volatile String fullName;
    private volatile boolean closed = false;
    private volatile OutputStream out;

    public ClientSession(
            String connId,
            Socket socket,
            SessionRegistry registry,
            RequestRouter router) {
        this.connId = Objects.requireNonNull(connId, "connId");
        this.socket = Objects.requireNonNull(socket, "socket");
        this.remoteAddress = socket.getRemoteSocketAddress() != null
                ? socket.getRemoteSocketAddress().toString()
                : "unknown";
        this.connectedAt = Instant.now();
        this.registry = Objects.requireNonNull(registry, "registry");
        this.router = Objects.requireNonNull(router, "router");
    }

    public String connId() {
        return connId;
    }

    public String remoteAddress() {
        return remoteAddress;
    }

    public Instant connectedAt() {
        return connectedAt;
    }

    public ConnectionState state() {
        return state;
    }

    public Long userId() {
        return userId;
    }

    public String username() {
        return username;
    }

    public String fullName() {
        return fullName;
    }

    public boolean isAuthenticated() {
        return state == ConnectionState.AUTHENTICATED && userId != null;
    }

    public synchronized void bindUser(long userId, String username, String fullName) {
        if (closed || state == ConnectionState.DISCONNECTED) {
            return;
        }
        this.userId = userId;
        this.username = Objects.requireNonNull(username, "username");
        this.fullName = Objects.requireNonNull(fullName, "fullName");
        this.state = ConnectionState.AUTHENTICATED;
    }

    public synchronized void clearUser() {
        this.userId = null;
        this.username = null;
        this.fullName = null;
        if (!closed && state != ConnectionState.DISCONNECTED) {
            this.state = ConnectionState.CONNECTED;
        }
    }

    public String peerLabel() {
        String base = connId + " " + remoteAddress;
        String currentUser = this.username;
        return currentUser != null ? base + " user=" + currentUser : base;
    }

    /**
     * Logs before sending and writes one frame atomically with respect to this socket.
     */
    public void sendFrame(LtvFrame frame) throws IOException {
        Objects.requireNonNull(frame, "frame");
        synchronized (sendLock) {
            if (closed || out == null) {
                throw new IOException("Session closed: " + connId);
            }
            byte[] wire = LtvCodec.encode(frame);
            WireLogger.logTx(peerLabel(), wire);
            out.write(wire);
            out.flush();
        }
    }

    /**
     * Queues an event for delivery without blocking the thread that caused it, so one slow
     * connection cannot stall other users. Events keep their order.
     */
    public void push(Envelope event) {
        try {
            events.execute(() -> {
                try {
                    sendEnvelope(event);
                } catch (IOException ignored) {
                    // The connection is closing; the user will see the change through list commands.
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Already closed.
        }
    }

    public void sendEnvelope(Envelope envelope) throws IOException {
        sendFrame(JsonCodec.toFrame(envelope));
    }

    @Override
    public void run() {
        String closeReason = "closed";
        try (Socket s = socket) {
            InputStream in = new BufferedInputStream(s.getInputStream());
            this.out = new BufferedOutputStream(s.getOutputStream());
            registry.register(this);

            try {
                while (!closed) {
                    LtvFrame frame = LtvCodec.readFrame(in, bytes -> WireLogger.logRx(peerLabel(), bytes));
                    if (frame == null) {
                        closeReason = "client EOF";
                        break;
                    }

                    if (!frame.isJson()) {
                        rejectChunk(frame.transferId());
                        continue;
                    }

                    Envelope request = JsonCodec.fromFrame(frame);
                    if (!Envelope.KIND_REQUEST.equals(request.kind())) {
                        throw new ProtocolViolation(
                                "INVALID_ENVELOPE", "Expected REQUEST from client, got: " + request.kind());
                    }

                    sendEnvelope(execute(request));
                }
            } catch (ProtocolViolation e) {
                closeReason = "protocol error: " + e.getMessage();
                reportViolation(e, s, in);
            }
        } catch (ProtocolException e) {
            closeReason = "protocol error: " + e.getMessage();
        } catch (EOFException e) {
            closeReason = "truncated frame: " + e.getMessage();
        } catch (SocketException e) {
            closeReason = closed ? "server shutdown" : "socket reset: " + e.getMessage();
        } catch (IOException e) {
            closeReason = "I/O error: " + e.getMessage();
        } finally {
            closeWithReason(closeReason);
        }
    }

    private Envelope execute(Envelope request) {
        try {
            return router.route(this, request);
        } catch (RuntimeException e) {
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.err.println("[SERVER ERROR] " + request.cmd() + " failed: " + e);
            }
            return Envelope.error(request.reqId(), request.cmd(), "INTERNAL_ERROR", "Internal server error.");
        }
    }

    /**
     * No transfer can be active yet, so every chunk is refused once per transfer id.
     */
    private void rejectChunk(UUID transferId) throws IOException {
        if (rejectedTransfers.size() >= MAX_REMEMBERED_TRANSFERS) {
            rejectedTransfers.clear();
        }
        if (!rejectedTransfers.add(transferId)) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("transferId", transferId.toString());
        payload.put("code", "TRANSFER_NOT_FOUND");
        payload.put("message", "Transfer does not exist.");
        sendEnvelope(Envelope.event("TRANSFER_ABORTED", payload));
    }

    /**
     * Sends {@code PROTOCOL_ERROR}, then reads and logs what the peer already sent so that closing
     * the socket does not reset the connection before the event is delivered.
     */
    private void reportViolation(ProtocolViolation violation, Socket s, InputStream in) {
        try {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("code", violation.code());
            payload.put("message", violation.getMessage());
            sendEnvelope(Envelope.event("PROTOCOL_ERROR", payload));
            s.shutdownOutput();
            s.setSoTimeout(DRAIN_TIMEOUT_MS);

            long deadline = System.nanoTime() + DRAIN_TIMEOUT_MS * 5_000_000L;
            byte[] buffer = new byte[8192];
            int total = 0;
            int n;
            while (total < MAX_DRAIN_BYTES && System.nanoTime() < deadline && (n = in.read(buffer)) != -1) {
                total += n;
                WireLogger.logRx(peerLabel() + " unparsed", Arrays.copyOf(buffer, n));
            }
        } catch (IOException ignored) {
            // The peer is gone or silent; the connection is closed either way.
        }
    }

    @Override
    public void close() {
        closeWithReason("server shutdown");
    }

    private void closeWithReason(String reason) {
        if (closed) {
            return;
        }
        String labelBeforeClear = peerLabel();
        closed = true;
        events.shutdown();
        clearUser();
        state = ConnectionState.DISCONNECTED;
        registry.unregister(this);
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        WireLogger.logClose(labelBeforeClear, reason);
    }
}
