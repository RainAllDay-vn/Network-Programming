package com.fileshare.client.net;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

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
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Pure TCP client connection with protocol v2 {@code HELLO} handshake, background reader
 * thread demultiplexing {@code RESPONSE} envelopes by {@code reqId}, and {@code EVENT} /
 * {@code TRANSFER_FAILED} dispatch.
 */
public final class ServerConnection implements AutoCloseable {

    public static final int PROTOCOL_VERSION = 2;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private final Object sendLock = new Object();
    private final Object lifecycleLock = new Object();
    private final AtomicLong reqSeq = new AtomicLong(0);
    private final ConcurrentHashMap<String, CompletableFuture<Envelope>> pendingRequests =
            new ConcurrentHashMap<>();

    private volatile ConnectionState state = ConnectionState.DISCONNECTED;
    private volatile boolean negotiated = false;
    private volatile long maxUploadBytes = -1L;
    private volatile int maxFrameBytes = LtvFrame.MAX_FRAME_LENGTH;
    private volatile int maxChunkBytes = LtvFrame.MAX_CHUNK_LEN;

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
    private volatile Consumer<Envelope> activeTransferFailureConsumer;
    private volatile BinaryChunkInbox activeBinaryInbox;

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

    public long maxUploadBytes() {
        return maxUploadBytes;
    }

    public int maxFrameBytes() {
        return maxFrameBytes;
    }

    public int maxChunkBytes() {
        return maxChunkBytes;
    }

    public void setAuthenticated(boolean authenticated) {
        if (state == ConnectionState.DISCONNECTED) {
            return;
        }
        if (authenticated) {
            state = ConnectionState.AUTHENTICATED;
        } else {
            state = negotiated ? ConnectionState.NEGOTIATED : ConnectionState.CONNECTED;
        }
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

    /**
     * Registers an active transfer failure consumer (used by {@code TransferManager} to fail uploads
     * immediately on {@code EVENT: TRANSFER_FAILED}).
     */
    public AutoCloseable registerTransferFailureConsumer(Consumer<Envelope> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        this.activeTransferFailureConsumer = consumer;
        return () -> {
            if (this.activeTransferFailureConsumer == consumer) {
                this.activeTransferFailureConsumer = null;
            }
        };
    }

    /**
     * Opens a dedicated receive queue for incoming Type 0x01 download chunks prior to sending
     * {@code FILE_DOWNLOAD_INIT}, preventing a race with early server chunks.
     */
    public BinaryChunkInbox openBinaryInbox() {
        BinaryChunkInbox inbox = new BinaryChunkInbox();
        this.activeBinaryInbox = inbox;
        return inbox;
    }

    /**
     * Connects to the server over TCP and performs the protocol v2 {@code HELLO} handshake,
     * transitioning the connection state to {@link ConnectionState#NEGOTIATED}.
     */
    public void connect(String host, int port) throws IOException {
        connectRaw(host, port);
        try {
            ObjectNode helloPayload = JsonCodec.newObject();
            helloPayload.put("protocolVersion", PROTOCOL_VERSION);
            Envelope resp = sendRequest("HELLO", helloPayload);
            if (!resp.isOk()) {
                String code = resp.error() != null ? resp.error().code() : "HANDSHAKE_FAILED";
                String msg = resp.error() != null ? resp.error().message() : "HELLO failed";
                throw new IOException("HELLO failed [" + code + "]: " + msg);
            }
            JsonNode p = resp.payload();
            if (p != null) {
                if (p.hasNonNull("maxFrameBytes")) {
                    this.maxFrameBytes = p.path("maxFrameBytes").asInt(LtvFrame.MAX_FRAME_LENGTH);
                }
                if (p.hasNonNull("maxChunkBytes")) {
                    this.maxChunkBytes = p.path("maxChunkBytes").asInt(LtvFrame.MAX_CHUNK_LEN);
                }
                if (p.hasNonNull("maxUploadBytes")) {
                    this.maxUploadBytes = p.path("maxUploadBytes").asLong(-1L);
                }
            }
            synchronized (lifecycleLock) {
                if (state != ConnectionState.DISCONNECTED) {
                    this.negotiated = true;
                    this.state = ConnectionState.NEGOTIATED;
                }
            }
        } catch (IOException e) {
            closeWithReason("HELLO handshake failed: " + e.getMessage());
            throw e;
        }
    }

    /**
     * Connects the raw TCP socket and starts the reader loop without sending {@code HELLO}.
     * Package-private for protocol/wire negative tests.
     */
    void connectRaw(String host, int port) throws IOException {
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
                this.negotiated = false;
                this.maxUploadBytes = -1L;
                this.maxFrameBytes = LtvFrame.MAX_FRAME_LENGTH;
                this.maxChunkBytes = LtvFrame.MAX_CHUNK_LEN;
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
        PendingRequest pending = sendRequestAsync(cmd, payload);
        try {
            return pending.future().get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IOException("Request timed out (" + cmd + ", reqId=" + pending.reqId() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for response (" + cmd + ", reqId=" + pending.reqId() + ")", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioEx) {
                throw ioEx;
            }
            throw new IOException("Request failed (" + cmd + ", reqId=" + pending.reqId() + "): " + cause.getMessage(), cause);
        } finally {
            pendingRequests.remove(pending.reqId(), pending.future());
        }
    }

    /**
     * Sends a request asynchronously and returns a handle whose future completes when the
     * correlated {@code RESPONSE} arrives or the connection closes.
     */
    public PendingRequest sendRequestAsync(String cmd, JsonNode payload) throws IOException {
        Objects.requireNonNull(cmd, "cmd");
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
        } catch (IOException | RuntimeException e) {
            pendingRequests.remove(reqId, future);
            throw e;
        }
        return new PendingRequest(reqId, future);
    }

    public void releasePendingRequest(PendingRequest pending) {
        if (pending != null) {
            pendingRequests.remove(pending.reqId(), pending.future());
        }
    }

    /**
     * Logs before sending and writes a single LTV frame atomically over the TCP socket.
     */
    public void sendFrame(LtvFrame frame) throws IOException {
        Objects.requireNonNull(frame, "frame");
        synchronized (sendLock) {
            OutputStream targetOut = this.out;
            if (!isConnected() || targetOut == null) {
                throw new IOException("Not connected to server");
            }
            WireLogger.logTx(peerLabel, frame);
            LtvCodec.writeFrame(targetOut, frame);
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
                LtvFrame frame = LtvCodec.readFrame(in);
                if (frame == null) {
                    closeReason = "server EOF";
                    break;
                }

                WireLogger.logRx(peerLabel, frame);

                if (frame.isBinaryChunk()) {
                    BinaryChunkInbox inbox = this.activeBinaryInbox;
                    if (inbox != null) {
                        inbox.pushChunk(frame);
                    }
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
                    case Envelope.KIND_EVENT -> {
                        if ("TRANSFER_FAILED".equals(envelope.event())) {
                            BinaryChunkInbox inbox = this.activeBinaryInbox;
                            if (inbox != null) {
                                inbox.pushTransferFailed(envelope);
                            }
                            Consumer<Envelope> failureConsumer = this.activeTransferFailureConsumer;
                            if (failureConsumer != null) {
                                safeNotify(failureConsumer, envelope);
                            }
                        }
                        safeNotify(eventListener, envelope);
                    }
                    default -> throw new ProtocolException(
                            "Unexpected envelope kind from server: " + envelope.kind());
                }
            }
        } catch (ProtocolException e) {
            closeReason = "protocol error: " + e.getMessage();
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

    private void closeWithReason(String reason) {
        if (!closingFlag.compareAndSet(false, true)) {
            return;
        }
        state = ConnectionState.DISCONNECTED;
        negotiated = false;
        maxUploadBytes = -1L;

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
        BinaryChunkInbox inbox = this.activeBinaryInbox;
        if (inbox != null) {
            inbox.pushClosed(abortEx);
        }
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

    public record PendingRequest(String reqId, CompletableFuture<Envelope> future) {
    }

    public static final class TransferFailedException extends IOException {
        private final UUID transferId;
        private final String direction;
        private final String code;
        private final String message;

        public TransferFailedException(UUID transferId, String direction, String code, String message) {
            super("Transfer failed [" + code + "]: " + message);
            this.transferId = transferId;
            this.direction = direction;
            this.code = code;
            this.message = message;
        }

        public UUID transferId() {
            return transferId;
        }

        public String direction() {
            return direction;
        }

        public String code() {
            return code;
        }

        public String message() {
            return message;
        }
    }

    public final class BinaryChunkInbox implements AutoCloseable {
        private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();

        void pushChunk(LtvFrame frame) {
            queue.offer(frame);
        }

        void pushClosed(IOException err) {
            queue.offer(err);
        }

        public void pushAborted(UUID transferId, String code, String message) {
            queue.offer(new TransferFailedException(transferId, "DOWNLOAD", code, message));
        }

        void pushTransferFailed(Envelope transferFailedEvent) {
            JsonNode p = transferFailedEvent.payload();
            UUID tid = null;
            if (p != null && p.hasNonNull("transferId")) {
                try {
                    tid = UUID.fromString(p.get("transferId").asText());
                } catch (IllegalArgumentException ignored) {
                }
            }
            String direction = p != null ? p.path("direction").asText("") : "";
            String code = p != null ? p.path("code").asText("TRANSFER_FAILED") : "TRANSFER_FAILED";
            String message = p != null ? p.path("message").asText("Transfer failed.") : "Transfer failed.";
            queue.offer(new TransferFailedException(tid, direction, code, message));
        }

        public LtvFrame pollChunk(Duration timeout) throws IOException {
            try {
                Object item = queue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
                if (item == null) {
                    throw new IOException("Timed out waiting for download chunk");
                }
                if (item instanceof IOException ioEx) {
                    throw ioEx;
                }
                return (LtvFrame) item;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted waiting for download chunk", e);
            }
        }

        @Override
        public void close() {
            if (ServerConnection.this.activeBinaryInbox == this) {
                ServerConnection.this.activeBinaryInbox = null;
            }
        }
    }
}
