package com.fileshare.server.net;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.transfer.FollowUp;
import com.fileshare.server.transfer.Upload;
import com.fileshare.server.transfer.UploadSlot;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
    private static final Map<String, String> ABORT_MESSAGES = Map.of(
            "TRANSFER_NOT_FOUND", "Transfer does not exist.",
            "OFFSET_MISMATCH", "Unexpected chunk offset.",
            "SIZE_EXCEEDED", "Chunk exceeds declared file size.",
            "STORAGE_FULL", "Server storage is full.",
            "INTERNAL_ERROR", "Cannot write the file.",
            "TRANSFER_TIMEOUT", "Transfer timed out.");

    private final String connId;
    private final Socket socket;
    private final String remoteAddress;
    private final Instant connectedAt;
    private final SessionRegistry registry;
    private final RequestRouter router;
    private final Object sendLock = new Object();
    private final Set<UUID> rejectedTransfers = ConcurrentHashMap.newKeySet();
    private final UploadSlot uploads = new UploadSlot();
    private FollowUp followUp;
    private volatile long sendingSince;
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
            router.activity().record(connId, null, "CONNECT", "OK", remoteAddress);

            try {
                while (!closed) {
                    LtvFrame frame = LtvCodec.readFrame(in, bytes -> WireLogger.logRx(peerLabel(), bytes));
                    if (frame == null) {
                        closeReason = "client EOF";
                        break;
                    }

                    if (!frame.isJson()) {
                        receiveChunk(frame);
                        continue;
                    }

                    Envelope request = JsonCodec.fromFrame(frame);
                    if (!Envelope.KIND_REQUEST.equals(request.kind())) {
                        throw new ProtocolViolation(
                                "INVALID_ENVELOPE", "Expected REQUEST from client, got: " + request.kind());
                    }

                    reply(execute(request));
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

    /** Sends the response, then runs any streaming the command asked for. */
    private void reply(Envelope response) throws IOException {
        FollowUp next = followUp;
        followUp = null;
        if (next == null) {
            sendEnvelope(response);
            return;
        }
        try (next) {
            sendEnvelope(response);
            next.run();
        }
    }

    /** Called by a command handler to continue after its response. */
    public void continueWith(FollowUp next) {
        this.followUp = next;
    }

    public boolean hasUpload() {
        return uploads.isBusy();
    }

    public void beginUpload(Upload upload) {
        uploads.put(upload);
    }

    public Upload takeUpload(UUID transferId) {
        return uploads.take(transferId);
    }

    public void discardUpload() {
        uploads.discard();
    }

    /** A bad chunk is reported once; later chunks of the same transfer are ignored. */
    private void receiveChunk(LtvFrame frame) throws IOException {
        UUID transferId = frame.transferId();
        if (!uploads.owns(transferId) && rejectedTransfers.contains(transferId)) {
            return;
        }
        UploadSlot.Aborted aborted = uploads.append(transferId, frame.offset(), frame.chunkBytesCopy());
        if (aborted != null) {
            sendEnvelope(abortEvent(aborted));
        }
    }

    private Envelope abortEvent(UploadSlot.Aborted aborted) {
        if (rejectedTransfers.size() >= MAX_REMEMBERED_TRANSFERS) {
            rejectedTransfers.clear();
        }
        rejectedTransfers.add(aborted.transferId());
        ObjectNode payload = JsonCodec.newObject();
        payload.put("transferId", aborted.transferId().toString());
        payload.put("code", aborted.code());
        payload.put("message", ABORT_MESSAGES.get(aborted.code()));
        return Envelope.event("TRANSFER_ABORTED", payload);
    }

    public void sendingStarted() {
        sendingSince = System.nanoTime();
    }

    public void sendingProgressed() {
        sendingSince = System.nanoTime();
    }

    public void sendingStopped() {
        sendingSince = 0;
    }

    /**
     * Called by the watchdog: an idle upload is discarded, and a download that cannot make
     * progress closes the connection, which releases its group lock.
     */
    void expireStalled(Duration limit) {
        UploadSlot.Aborted aborted = uploads.expire(limit);
        if (aborted != null) {
            push(abortEvent(aborted));
        }
        long since = sendingSince;
        if (since != 0 && System.nanoTime() - since > limit.toNanos()) {
            closeWithReason("download stalled");
        }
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

    private synchronized void closeWithReason(String reason) {
        if (closed) {
            return;
        }
        String labelBeforeClear = peerLabel();
        router.activity().record(connId, username, "DISCONNECT", "OK", reason);
        closed = true;
        events.shutdown();
        uploads.discard();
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
