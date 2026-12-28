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
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-connection server worker that reads LTV frames sequentially, serializes outbound writes,
 * and manages connection FSM and async download execution.
 */
public final class ClientSession implements Runnable, AutoCloseable {

    private static final long ABORT_WAIT_MS = 1_000L;

    private final String connId;
    private final Socket socket;
    private final String remoteAddress;
    private final Instant connectedAt;
    private final SessionRegistry registry;
    private final RequestRouter router;
    private final ExecutorService downloadExecutor;
    private final boolean ownsDownloadExecutor;
    private final Object sendLock = new Object();
    private final Object downloadLock = new Object();

    private volatile ConnectionState state = ConnectionState.CONNECTED;
    private volatile Long userId;
    private volatile String username;
    private volatile String fullName;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile OutputStream out;
    private volatile ActiveDownload activeDownload;
    private DownloadHandle activeDownloadHandle;
    private volatile DownloadProgress downloadProgress;

    public ClientSession(
            String connId,
            Socket socket,
            SessionRegistry registry,
            RequestRouter router) {
        this(connId, socket, registry, router, null);
    }

    public ClientSession(
            String connId,
            Socket socket,
            SessionRegistry registry,
            RequestRouter router,
            ExecutorService downloadExecutor) {
        this.connId = Objects.requireNonNull(connId, "connId");
        this.socket = Objects.requireNonNull(socket, "socket");
        this.remoteAddress = socket.getRemoteSocketAddress() != null
                ? socket.getRemoteSocketAddress().toString()
                : "unknown";
        this.connectedAt = Instant.now();
        this.registry = Objects.requireNonNull(registry, "registry");
        this.router = Objects.requireNonNull(router, "router");
        if (downloadExecutor != null) {
            this.downloadExecutor = downloadExecutor;
            this.ownsDownloadExecutor = false;
        } else {
            this.downloadExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "session-dl-" + connId);
                t.setDaemon(true);
                return t;
            });
            this.ownsDownloadExecutor = true;
        }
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

    public boolean isClosed() {
        return closed.get();
    }

    public boolean isAuthenticated() {
        return state == ConnectionState.AUTHENTICATED && userId != null;
    }

    public synchronized void markNegotiated() {
        if (!closed.get() && state == ConnectionState.CONNECTED) {
            this.state = ConnectionState.NEGOTIATED;
        }
    }

    public synchronized void bindUser(long userId, String username, String fullName) {
        if (closed.get() || state == ConnectionState.DISCONNECTED) {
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
        if (!closed.get() && state != ConnectionState.DISCONNECTED) {
            this.state = (this.state == ConnectionState.CONNECTED)
                    ? ConnectionState.CONNECTED
                    : ConnectionState.NEGOTIATED;
        }
    }

    /** Progress of the download being streamed, or {@code null} when there is none. */
    public DownloadProgress downloadProgress() {
        return downloadProgress;
    }

    /** Published by the download streamer after every chunk; {@code null} when it ends. */
    public void reportDownloadProgress(DownloadProgress progress) {
        this.downloadProgress = progress;
    }

    public boolean hasActiveDownload() {
        return activeDownload != null;
    }

    public boolean hasActiveDownloadInGroup(long groupId) {
        ActiveDownload dl = activeDownload;
        return dl != null && dl.groupId() == groupId;
    }

    public void startAsyncDownload(
            UUID transferId,
            long groupId,
            ThrowingConsumer<AtomicBoolean> task) {
        Objects.requireNonNull(transferId, "transferId");
        Objects.requireNonNull(task, "task");

        synchronized (downloadLock) {
            if (closed.get() || state == ConnectionState.DISCONNECTED) {
                throw new IllegalStateException("Session closed: " + connId);
            }
            if (activeDownload != null) {
                throw new IllegalStateException("Download transfer already active on session: " + connId);
            }

            AtomicBoolean aborted = new AtomicBoolean(false);
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<Thread> workerThread = new AtomicReference<>();

            Future<?> future = downloadExecutor.submit(() -> {
                workerThread.set(Thread.currentThread());
                try {
                    task.accept(aborted);
                } catch (Exception e) {
                    if (!aborted.get() && !closed.get()) {
                        sendTransferFailed(
                                transferId,
                                "DOWNLOAD",
                                "INTERNAL_ERROR",
                                e.getMessage() != null ? e.getMessage() : "Download failed.");
                    }
                } finally {
                    synchronized (downloadLock) {
                        workerThread.set(null);
                        if (activeDownload != null && activeDownload.transferId().equals(transferId)) {
                            activeDownload = null;
                            activeDownloadHandle = null;
                        }
                    }
                    // Clear any abortDownload() interrupt before returning the thread to a shared pool.
                    Thread.interrupted();
                    done.countDown();
                }
            });

            ActiveDownload dl = new ActiveDownload(transferId, groupId, aborted, future);
            this.activeDownload = dl;
            this.activeDownloadHandle = new DownloadHandle(dl, done, workerThread);
        }
    }

    public boolean abortDownload(UUID transferId) {
        if (transferId == null) {
            return false;
        }
        final DownloadHandle handle;
        synchronized (downloadLock) {
            if (activeDownloadHandle == null || !activeDownloadHandle.download().transferId().equals(transferId)) {
                return false;
            }
            handle = activeDownloadHandle;
            handle.download().aborted().set(true);
            Thread worker = handle.workerThread().get();
            if (worker != null) {
                worker.interrupt();
            }
        }
        awaitDownloadExit(handle.done());
        return true;
    }

    public void abortDownloadsForGroup(long groupId, boolean emitFailureEvent) {
        abortMatchingDownload(dl -> dl.groupId() == groupId, emitFailureEvent);
    }

    public void abortAllDownloads(boolean emitFailureEvent) {
        abortMatchingDownload(dl -> true, emitFailureEvent);
    }

    private void abortMatchingDownload(java.util.function.Predicate<ActiveDownload> predicate, boolean emitFailureEvent) {
        final DownloadHandle handle;
        final boolean firstAbort;
        synchronized (downloadLock) {
            if (activeDownloadHandle == null || !predicate.test(activeDownloadHandle.download())) {
                return;
            }
            handle = activeDownloadHandle;
            firstAbort = handle.download().aborted().compareAndSet(false, true);
            Thread worker = handle.workerThread().get();
            if (worker != null) {
                worker.interrupt();
            }
        }
        awaitDownloadExit(handle.done());
        if (firstAbort && emitFailureEvent && !closed.get()) {
            sendTransferFailed(
                    handle.download().transferId(),
                    "DOWNLOAD",
                    "TRANSFER_ABORTED",
                    "Download transfer aborted.");
        }
    }

    private static void awaitDownloadExit(CountDownLatch done) {
        try {
            done.await(ABORT_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void sendTransferFailed(UUID transferId, String direction, String code, String message) {
        ObjectNode payload = JsonCodec.newObject();
        payload.put("transferId", transferId != null ? transferId.toString() : "00000000-0000-0000-0000-000000000000");
        payload.put("direction", direction);
        payload.put("code", code);
        payload.put("message", message != null ? message : "Transfer failed.");
        try {
            sendEnvelope(Envelope.event("TRANSFER_FAILED", payload));
        } catch (IOException ignored) {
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
            if (closed.get() || out == null) {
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

            while (!closed.get()) {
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
            closeReason = closed.get() ? "server shutdown" : "socket reset: " + e.getMessage();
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
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        String labelBeforeClear = peerLabel();
        abortAllDownloads(false);
        router.onSessionClosed(this);
        clearUser();
        state = ConnectionState.DISCONNECTED;
        registry.unregister(this);
        if (ownsDownloadExecutor) {
            downloadExecutor.shutdownNow();
        }
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        WireLogger.logClose(labelBeforeClear, reason);
    }

    @FunctionalInterface
    public interface ThrowingConsumer<T> {
        void accept(T value) throws Exception;
    }

    public record ActiveDownload(
            UUID transferId,
            long groupId,
            AtomicBoolean aborted,
            Future<?> future) {
    }

    public record DownloadProgress(
            UUID transferId,
            long groupId,
            String relativePath,
            long sentBytes,
            long fileSize,
            long lastActivityMillis) {
    }

    private record DownloadHandle(
            ActiveDownload download,
            CountDownLatch done,
            AtomicReference<Thread> workerThread) {
    }
}
