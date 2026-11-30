package com.fileshare.client.net;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Pure TCP client connection with a background reader thread that demultiplexes
 * {@code RESPONSE} envelopes by {@code reqId} and dispatches unsolicited {@code EVENT} frames.
 */
public final class ServerConnection implements AutoCloseable {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private static final int DRAIN_TIMEOUT_MS = 200;
    private static final int MAX_DRAIN_BYTES = 2 * LtvFrame.MAX_FRAME_LENGTH;

    private final Object sendLock = new Object();
    private final Object lifecycleLock = new Object();
    private final AtomicLong reqSeq = new AtomicLong(0);
    private final ConcurrentHashMap<String, CompletableFuture<Envelope>> pendingRequests =
            new ConcurrentHashMap<>();

    private volatile ConnectionState state = ConnectionState.DISCONNECTED;
    private volatile Socket socket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile Thread readerThread;
    private volatile String peerLabel = "server";
    private volatile String host;
    private volatile int port;
    private volatile AtomicBoolean closingFlag = new AtomicBoolean(false);

    private volatile Consumer<Envelope> eventListener = env -> { };
    private volatile Consumer<LtvFrame> binaryChunkListener = frame -> { };
    private volatile Consumer<String> disconnectListener = reason -> { };

    public ConnectionState state() {
        return state;
    }

    public boolean isConnected() {
        return state != ConnectionState.DISCONNECTED;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String peerLabel() {
        return peerLabel;
    }

    public void setAuthenticated(boolean authenticated) {
        if (state == ConnectionState.DISCONNECTED) {
            return;
        }
        state = authenticated ? ConnectionState.AUTHENTICATED : ConnectionState.CONNECTED;
    }

    public void setEventListener(Consumer<Envelope> eventListener) {
        this.eventListener = Objects.requireNonNull(eventListener, "eventListener");
    }

    public void setBinaryChunkListener(Consumer<LtvFrame> binaryChunkListener) {
        this.binaryChunkListener = Objects.requireNonNull(binaryChunkListener, "binaryChunkListener");
    }

    public void setDisconnectListener(Consumer<String> disconnectListener) {
        this.disconnectListener = Objects.requireNonNull(disconnectListener, "disconnectListener");
    }

    public void connect(String host, int port) throws IOException {
        Objects.requireNonNull(host, "host");
        if (host.isBlank()) {
            throw new IllegalArgumentException("host must not be blank");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid TCP port: " + port);
        }

        synchronized (lifecycleLock) {
            if (state != ConnectionState.DISCONNECTED) {
                throw new IllegalStateException("Already connected to " + this.host + ":" + this.port);
            }

            Socket sock = new Socket();
            try {
                sock.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                this.socket = sock;
                this.in = new BufferedInputStream(sock.getInputStream());
                this.out = new BufferedOutputStream(sock.getOutputStream());
                this.host = host;
                this.port = port;
                this.peerLabel = "server " + host + ":" + port;
                this.closingFlag = new AtomicBoolean(false);
                this.state = ConnectionState.CONNECTED;

                Thread reader = new Thread(this::readerLoop, "client-reader");
                reader.setDaemon(true);
                this.readerThread = reader;
                reader.start();
            } catch (IOException e) {
                try {
                    sock.close();
                } catch (IOException ignored) {
                }
                this.socket = null;
                this.in = null;
                this.out = null;
                this.state = ConnectionState.DISCONNECTED;
                throw e;
            }
        }
    }

    public Envelope sendRequest(String cmd, JsonNode payload) throws IOException {
        return sendRequest(cmd, payload, DEFAULT_REQUEST_TIMEOUT);
    }

    public Envelope sendRequest(String cmd, JsonNode payload, Duration timeout) throws IOException {
        Objects.requireNonNull(cmd, "cmd");
        Objects.requireNonNull(timeout, "timeout");
        if (!isConnected()) {
            throw new IOException("Not connected to server");
        }

        String reqId = "r" + reqSeq.incrementAndGet();
        Envelope request = Envelope.request(reqId, cmd, payload);
        LtvFrame frame = JsonCodec.toFrame(request);

        CompletableFuture<Envelope> future = new CompletableFuture<>();
        pendingRequests.put(reqId, future);

        try {
            sendFrame(frame);
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            closeWithReason("response timeout");
            throw new IOException("Request timed out (" + cmd + ", reqId=" + reqId + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for response (" + cmd + ", reqId=" + reqId + ")", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioEx) {
                throw ioEx;
            }
            throw new IOException("Request failed (" + cmd + ", reqId=" + reqId + "): " + cause.getMessage(), cause);
        } finally {
            pendingRequests.remove(reqId, future);
        }
    }

    /**
     * Logs before sending and writes a single LTV frame atomically over the TCP socket.
     */
    public void sendFrame(LtvFrame frame) throws IOException {
        Objects.requireNonNull(frame, "frame");
        synchronized (sendLock) {
            if (!isConnected() || out == null) {
                throw new IOException("Not connected to server");
            }
            byte[] wire = LtvCodec.encode(frame);
            WireLogger.logTx(peerLabel, wire);
            out.write(wire);
            out.flush();
        }
    }

    public void disconnect() {
        closeWithReason("client disconnect");
    }

    @Override
    public void close() {
        disconnect();
    }

    private void readerLoop() {
        String closeReason = "disconnected";
        try {
            while (isConnected()) {
                LtvFrame frame = LtvCodec.readFrame(in, bytes -> WireLogger.logRx(peerLabel, bytes));
                if (frame == null) {
                    closeReason = "server EOF";
                    break;
                }

                if (frame.isBinaryChunk()) {
                    safeNotify(binaryChunkListener, frame);
                    continue;
                }

                Envelope envelope = JsonCodec.fromFrame(frame);
                switch (envelope.kind()) {
                    case Envelope.KIND_RESPONSE -> {
                        CompletableFuture<Envelope> future = pendingRequests.remove(envelope.reqId());
                        if (future != null) {
                            future.complete(envelope);
                        }
                    }
                    case Envelope.KIND_EVENT -> safeNotify(eventListener, envelope);
                    default -> throw new ProtocolException(
                            "Unexpected envelope kind from server: " + envelope.kind());
                }
            }
        } catch (ProtocolException e) {
            closeReason = "protocol error: " + e.getMessage();
            logUnparsedBytes();
        } catch (EOFException e) {
            closeReason = "truncated frame: " + e.getMessage();
        } catch (SocketException e) {
            closeReason = closingFlag.get() ? "client disconnect" : "socket reset: " + e.getMessage();
        } catch (IOException e) {
            closeReason = "I/O error: " + e.getMessage();
        } finally {
            closeWithReason(closeReason);
        }
    }

    /**
     * Prints whatever else the server already sent before the broken connection is closed.
     */
    private void logUnparsedBytes() {
        Socket sock = this.socket;
        InputStream stream = this.in;
        if (sock == null || stream == null) {
            return;
        }
        try {
            sock.setSoTimeout(DRAIN_TIMEOUT_MS);
            long deadline = System.nanoTime() + DRAIN_TIMEOUT_MS * 5_000_000L;
            byte[] buffer = new byte[8192];
            int total = 0;
            int n;
            while (total < MAX_DRAIN_BYTES && System.nanoTime() < deadline && (n = stream.read(buffer)) != -1) {
                total += n;
                WireLogger.logRx(peerLabel + " unparsed", Arrays.copyOf(buffer, n));
            }
        } catch (IOException ignored) {
            // Nothing more to read.
        }
    }

    private void closeWithReason(String reason) {
        if (!closingFlag.compareAndSet(false, true)) {
            return;
        }
        state = ConnectionState.DISCONNECTED;

        Socket sock = this.socket;
        Thread reader = this.readerThread;
        this.socket = null;
        this.in = null;
        this.out = null;
        this.readerThread = null;
        if (sock != null) {
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }
        if (reader != null && reader != Thread.currentThread()) {
            try {
                reader.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        IOException abortEx = new IOException("Connection closed: " + reason);
        for (Map.Entry<String, CompletableFuture<Envelope>> entry : pendingRequests.entrySet()) {
            CompletableFuture<Envelope> fut = pendingRequests.remove(entry.getKey());
            if (fut != null) {
                fut.completeExceptionally(abortEx);
            }
        }

        WireLogger.logClose(peerLabel, reason);
        safeNotify(disconnectListener, reason);
    }

    private static <T> void safeNotify(Consumer<T> listener, T item) {
        try {
            listener.accept(item);
        } catch (RuntimeException ignored) {
        }
    }
}
