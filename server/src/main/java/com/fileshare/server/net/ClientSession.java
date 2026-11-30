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

    public String peerLabel() {
        return connId + " " + remoteAddress;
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
                    Envelope err = Envelope.error(
                            "n/a",
                            "BINARY_CHUNK",
                            "BAD_REQUEST",
                            "Unexpected Type 0x01 binary chunk without an active transfer");
                    sendEnvelope(err);
                    continue;
                }

                Envelope request = JsonCodec.fromFrame(frame);
                if (!Envelope.KIND_REQUEST.equals(request.kind())) {
                    throw new ProtocolException("Expected REQUEST from client, got: " + request.kind());
                }

                Envelope response = router.route(this, request);
                sendEnvelope(response);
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
        closed = true;
        state = ConnectionState.DISCONNECTED;
        registry.unregister(this);
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        WireLogger.logClose(peerLabel(), reason);
    }
}
