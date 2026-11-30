package com.fileshare.server.net;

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
import java.util.Objects;

/**
 * Per-connection server worker that reads LTV frames sequentially and serializes outbound writes.
 */
public final class ClientSession implements Runnable, AutoCloseable {

    private final String connId;
    private final Socket socket;
    private final String remoteAddress;
    private final Instant connectedAt;
    private final SessionRegistry registry;
    private final RequestRouter router;
    private final Object sendLock = new Object();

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
            WireLogger.logTx(peerLabel(), frame);
            LtvCodec.writeFrame(out, frame);
        }
    }

    public void sendEnvelope(Envelope envelope) throws IOException {
        sendFrame(JsonCodec.toFrame(envelope));
    }

    private void dispatchEvents(java.util.List<RequestRouter.OutboundEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        for (RequestRouter.OutboundEvent outbound : events) {
            for (ClientSession target : registry.findByUserId(outbound.targetUserId())) {
                try {
                    target.sendEnvelope(outbound.event());
                } catch (IOException ignored) {
                    // Target disconnected concurrently; session cleanup handles closure.
                }
            }
        }
    }

    @Override
    public void run() {
        String closeReason = "closed";
        try (Socket s = socket) {
            InputStream in = new BufferedInputStream(s.getInputStream());
            this.out = new BufferedOutputStream(s.getOutputStream());
            registry.register(this);

            while (!closed) {
                LtvFrame frame = LtvCodec.readFrame(in);
                if (frame == null) {
                    closeReason = "client EOF";
                    break;
                }

                WireLogger.logRx(peerLabel(), frame);

                if (!frame.isJson()) {
                    router.handleBinaryChunk(this, frame).ifPresent(err -> {
                        try {
                            sendEnvelope(err);
                        } catch (IOException ignored) {
                        }
                    });
                    continue;
                }

                Envelope request = JsonCodec.fromFrame(frame);
                if (!Envelope.KIND_REQUEST.equals(request.kind())) {
                    throw new ProtocolException("Expected REQUEST from client, got: " + request.kind());
                }

                try (RequestRouter.RouteResult result = router.route(this, request)) {
                    sendEnvelope(result.response());
                    dispatchEvents(result.events());
                    result.runPostTask(this);
                }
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
        router.onSessionClosed(this);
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
