package com.fileshare.server.storage;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.WireLogger;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Manages staged {@code .tmp} uploads, streaming SHA-256 verification, atomic commits,
 * startup orphan purging, and stalled upload watchdog reaping (Slides 11, 12, 13 & 16).
 */
public final class UploadStagingManager implements AutoCloseable {

    public static final int CHUNK_SIZE = 32_768;
    public static final long DEFAULT_IDLE_TIMEOUT_MS = 30_000L;
    public static final long DEFAULT_WATCHDOG_INTERVAL_MS = 5_000L;
    public static final long DEFAULT_MAX_UPLOAD_BYTES = 104_857_600L;
    private static final int MAX_NAME_LEN = 128;
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final BiConsumer<String, Envelope> NOOP_EVENT_EMITTER = (connId, event) -> {
    };

    private final Path tmpDir;
    private final GroupStore groupStore;
    private final FileMetadataStore fileMetadataStore;
    private final PathLockManager lockManager;
    private final long maxUploadBytes;
    private final long idleTimeoutMs;
    private final long perChunkDelayMs;
    private final ScheduledExecutorService watchdogExecutor;
    private final int purgedStartupTempCount;
    private final ConcurrentHashMap<String, UploadSession> activeByConnId = new ConcurrentHashMap<>();
    private volatile BiConsumer<String, Envelope> sessionEventEmitter;

    public UploadStagingManager(
            Path storageRoot,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager) throws IOException {
        this(
                storageRoot,
                groupStore,
                fileMetadataStore,
                lockManager,
                DEFAULT_MAX_UPLOAD_BYTES,
                DEFAULT_IDLE_TIMEOUT_MS,
                DEFAULT_WATCHDOG_INTERVAL_MS,
                0L,
                null);
    }

    public UploadStagingManager(
            Path storageRoot,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            long maxUploadBytes) throws IOException {
        this(
                storageRoot,
                groupStore,
                fileMetadataStore,
                lockManager,
                maxUploadBytes,
                DEFAULT_IDLE_TIMEOUT_MS,
                DEFAULT_WATCHDOG_INTERVAL_MS,
                0L,
                null);
    }

    public UploadStagingManager(
            Path storageRoot,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            long maxUploadBytes,
            long idleTimeoutMs,
            long watchdogIntervalMs) throws IOException {
        this(
                storageRoot,
                groupStore,
                fileMetadataStore,
                lockManager,
                maxUploadBytes,
                idleTimeoutMs,
                watchdogIntervalMs,
                0L,
                null);
    }

    public UploadStagingManager(
            Path storageRoot,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            long maxUploadBytes,
            long idleTimeoutMs,
            long watchdogIntervalMs,
            BiConsumer<String, Envelope> sessionEventEmitter) throws IOException {
        this(
                storageRoot,
                groupStore,
                fileMetadataStore,
                lockManager,
                maxUploadBytes,
                idleTimeoutMs,
                watchdogIntervalMs,
                0L,
                sessionEventEmitter);
    }

    public UploadStagingManager(
            Path storageRoot,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            long maxUploadBytes,
            long idleTimeoutMs,
            long watchdogIntervalMs,
            long perChunkDelayMs,
            BiConsumer<String, Envelope> sessionEventEmitter) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        this.groupStore = Objects.requireNonNull(groupStore, "groupStore");
        this.fileMetadataStore = Objects.requireNonNull(fileMetadataStore, "fileMetadataStore");
        this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
        if (maxUploadBytes < 0) {
            throw new IllegalArgumentException("maxUploadBytes must be >= 0, got: " + maxUploadBytes);
        }
        this.maxUploadBytes = maxUploadBytes;
        this.idleTimeoutMs = idleTimeoutMs;
        this.perChunkDelayMs = Math.max(0L, perChunkDelayMs);
        this.sessionEventEmitter = sessionEventEmitter != null ? sessionEventEmitter : NOOP_EVENT_EMITTER;

        this.tmpDir = storageRoot.resolve(".tmp").toAbsolutePath().normalize();
        Files.createDirectories(this.tmpDir);
        this.purgedStartupTempCount = purgeOrphanedTempFiles();

        if (idleTimeoutMs > 0 && watchdogIntervalMs > 0) {
            this.watchdogExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "upload-watchdog");
                t.setDaemon(true);
                return t;
            });
            this.watchdogExecutor.scheduleWithFixedDelay(
                    this::reapStalledUploadsSafe,
                    watchdogIntervalMs,
                    watchdogIntervalMs,
                    TimeUnit.MILLISECONDS);
        } else {
            this.watchdogExecutor = null;
        }
    }

    public void setSessionEventEmitter(BiConsumer<String, Envelope> sessionEventEmitter) {
        this.sessionEventEmitter = sessionEventEmitter != null ? sessionEventEmitter : NOOP_EVENT_EMITTER;
    }

    public long maxUploadBytes() {
        return maxUploadBytes;
    }

    public Path tmpDir() {
        return tmpDir;
    }

    public int purgedStartupTempCount() {
        return purgedStartupTempCount;
    }

    /**
     * Deletes all orphaned staging files left inside {@code <storageRoot>/.tmp/} on startup.
     */
    public int purgeOrphanedTempFiles() throws IOException {
        if (!Files.isDirectory(tmpDir)) {
            return 0;
        }
        int purged = 0;
        List<Path> entries;
        try (Stream<Path> s = Files.list(tmpDir)) {
            entries = s.toList();
        }
        for (Path entry : entries) {
            if (Files.isDirectory(entry)) {
                try (Stream<Path> walk = Files.walk(entry)) {
                    for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                        if (Files.deleteIfExists(p) && Files.isRegularFile(p)) {
                            purged++;
                        }
                    }
                }
            } else if (Files.deleteIfExists(entry)) {
                purged++;
            }
        }
        return purged;
    }

    private void reapStalledUploadsSafe() {
        try {
            reapStalledUploads();
        } catch (RuntimeException ignored) {
        }
    }

    /**
     * Aborts and deletes staged uploads idle longer than {@code idleTimeoutMs},
     * emitting {@code TRANSFER_FAILED} ({@code TRANSFER_TIMEOUT}) before deleting {@code .tmp}.
     */
    public int reapStalledUploads() {
        if (idleTimeoutMs <= 0) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int reaped = 0;
        for (UploadSession session : activeByConnId.values()) {
            boolean removed = false;
            synchronized (session) {
                if (!session.isCommitted()
                        && !session.isAborted()
                        && now - session.lastActivityMillis() >= idleTimeoutMs
                        && activeByConnId.remove(session.connId(), session)) {
                    session.markAborted();
                    removed = true;
                }
            }
            if (removed) {
                emitTransferFailed(
                        session.connId(),
                        session.transferId(),
                        "TRANSFER_TIMEOUT",
                        "Upload timed out due to inactivity on " + session.relativePath() + ".");
                session.abortAndDelete();
                reaped++;
                synchronized (WireLogger.CONSOLE_LOCK) {
                    System.out.printf(
                            "[WATCHDOG] Aborted stalled upload transferId=%s conn=%s path=%s%n",
                            session.transferId(), session.connId(), session.relativePath());
                    System.out.flush();
                }
            }
        }
        return reaped;
    }

    public List<ActiveUploadSummary> activeUploads() {
        long now = System.currentTimeMillis();
        List<ActiveUploadSummary> list = new ArrayList<>();
        for (UploadSession s : activeByConnId.values()) {
            list.add(new ActiveUploadSummary(
                    s.transferId(),
                    s.connId(),
                    s.username(),
                    s.groupId(),
                    s.relativePath(),
                    s.nextOffset(),
                    s.declaredFileSize(),
                    Math.max(0L, now - s.lastActivityMillis())));
        }
        list.sort(Comparator.comparing(ActiveUploadSummary::connId));
        return list;
    }

    @Override
    public void close() {
        if (watchdogExecutor != null) {
            watchdogExecutor.shutdownNow();
        }
        for (String connId : List.copyOf(activeByConnId.keySet())) {
            abortConnectionTransfers(connId);
        }
    }

    public record ActiveUploadSummary(
            UUID transferId,
            String connId,
            String username,
            long groupId,
            String relativePath,
            long receivedBytes,
            long declaredFileSize,
            long idleMs) {
    }

    public record FinishResult(FileEntryRecord record, boolean overwritten) {
    }

    public boolean hasActiveUpload(String connId) {
        return connId != null && activeByConnId.containsKey(connId);
    }

    public boolean hasActiveUploadInGroup(long groupId) {
        for (UploadSession session : activeByConnId.values()) {
            if (session.groupId() == groupId) {
                return true;
            }
        }
        return false;
    }

    public int abortGroupUserUploads(long groupId, long userId, String reasonCode, String message) {
        int aborted = 0;
        for (UploadSession session : activeByConnId.values()) {
            if (session.groupId() == groupId && session.userId() == userId) {
                boolean removed = false;
                synchronized (session) {
                    if (!session.isCommitted()
                            && !session.isAborted()
                            && activeByConnId.remove(session.connId(), session)) {
                        session.markAborted();
                        removed = true;
                    }
                }
                if (removed) {
                    if (reasonCode != null && !reasonCode.isBlank()) {
                        emitTransferFailed(session.connId(), session.transferId(), reasonCode, message);
                    }
                    session.abortAndDelete();
                    aborted++;
                }
            }
        }
        return aborted;
    }

    public UploadSession initUpload(
            String connId,
            long userId,
            String username,
            long groupId,
            String rawPath,
            long fileSize,
            boolean overwrite) throws FileMetadataStore.FileStoreException {
        if (fileSize < 0) {
            throw new FileMetadataStore.FileStoreException("BAD_REQUEST", "fileSize must be >= 0.");
        }
        if (fileSize > maxUploadBytes) {
            throw new FileMetadataStore.FileStoreException(
                    "FILE_TOO_LARGE",
                    "fileSize " + fileSize + " exceeds maxUploadBytes (" + maxUploadBytes + ").");
        }

        FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, rawPath);
        if ("/".equals(resolved.virtualPath())) {
            throw new FileMetadataStore.FileStoreException("INVALID_PATH", "Upload path must include a file name.");
        }
        validateVirtualPathSegments(resolved.virtualPath());

        Path destPath = resolved.diskPath();
        Path parentDir = destPath.getParent();
        if (parentDir == null || !Files.exists(parentDir)) {
            throw new FileMetadataStore.FileStoreException("NOT_FOUND", "Target parent directory does not exist.");
        }
        if (!Files.isDirectory(parentDir)) {
            throw new FileMetadataStore.FileStoreException("TYPE_MISMATCH", "Target parent path is not a directory.");
        }
        if (Files.isDirectory(destPath)) {
            throw new FileMetadataStore.FileStoreException(
                    "TYPE_MISMATCH",
                    "Target path is a directory, not a file: " + resolved.virtualPath());
        }
        if (!overwrite && Files.exists(destPath)) {
            throw new FileMetadataStore.FileStoreException(
                    "ALREADY_EXISTS",
                    "Target path already exists (overwrite not allowed): " + resolved.virtualPath());
        }

        if (activeByConnId.containsKey(connId)) {
            throw new FileMetadataStore.FileStoreException(
                    "TRANSFER_IN_PROGRESS",
                    "Only one active upload transfer per connection is allowed.");
        }

        UUID transferId = UUID.randomUUID();
        Path stagingPath = tmpDir.resolve(".upload_" + transferId + ".tmp");
        try {
            UploadSession session = new UploadSession(
                    transferId,
                    connId,
                    userId,
                    username,
                    groupId,
                    resolved.virtualPath(),
                    destPath,
                    stagingPath,
                    fileSize,
                    overwrite);
            UploadSession existing = activeByConnId.putIfAbsent(connId, session);
            if (existing != null) {
                session.abortAndDelete();
                throw new FileMetadataStore.FileStoreException(
                        "TRANSFER_IN_PROGRESS",
                        "Only one active upload transfer per connection is allowed.");
            }
            return session;
        } catch (IOException e) {
            try {
                Files.deleteIfExists(stagingPath);
            } catch (IOException ignored) {
            }
            throw new FileMetadataStore.FileStoreException(
                    "INTERNAL_ERROR", "Failed to allocate staging file: " + e.getMessage());
        }
    }

    public void ingestChunk(String connId, UUID transferId, long offset, byte[] data)
            throws FileMetadataStore.FileStoreException {
        if (data == null) {
            throw new FileMetadataStore.FileStoreException("BAD_REQUEST", "Chunk data must not be null.");
        }
        UploadSession session = requireOwnedTransfer(connId, transferId);
        try {
            session.appendChunk(offset, data);
        } catch (IOException e) {
            activeByConnId.remove(connId, session);
            session.abortAndDelete();
            throw new FileMetadataStore.FileStoreException(
                    "INTERNAL_ERROR", "Failed writing staging chunk: " + e.getMessage());
        }
        paceIngestChunk();
    }

    /**
     * Paces inbound upload chunks with the server-wide per-chunk delay
     * (mirrors the outbound pacing in {@link DownloadStreamer#streamChunks}).
     */
    private void paceIngestChunk() throws FileMetadataStore.FileStoreException {
        if (perChunkDelayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(perChunkDelayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new FileMetadataStore.FileStoreException(
                    "INTERNAL_ERROR", "Upload chunk pacing interrupted.");
        }
    }

    public FinishResult finishUpload(String connId, UUID transferId, String rawClientSha256)
            throws FileMetadataStore.FileStoreException {
        if (rawClientSha256 == null) {
            throw new FileMetadataStore.FileStoreException(
                    "BAD_REQUEST", "FILE_UPLOAD_FINISH requires 'sha256'.");
        }
        String clientSha256 = rawClientSha256.trim().toLowerCase(Locale.ROOT);
        if (!SHA256_HEX_PATTERN.matcher(clientSha256).matches()) {
            throw new FileMetadataStore.FileStoreException(
                    "BAD_REQUEST", "sha256 must be a 64-character hexadecimal digest.");
        }

        UploadSession session = requireOwnedTransfer(connId, transferId);
        synchronized (session) {
            if (session.isCommitted() || session.isAborted() || activeByConnId.get(connId) != session) {
                throw new FileMetadataStore.FileStoreException(
                        "INVALID_TRANSFER",
                        "No active upload transfer found for transferId=" + transferId);
            }

            boolean keepSessionForRetry = false;
            try {
                long received = session.nextOffset();
                if (received != session.declaredFileSize()) {
                    throw new FileMetadataStore.FileStoreException(
                            "SIZE_MISMATCH",
                            "Expected " + session.declaredFileSize() + " bytes, received " + received + ".");
                }

                String actualSha256 = session.finalizeAndCloseStream();
                if (!actualSha256.equals(clientSha256)) {
                    throw new FileMetadataStore.FileStoreException(
                            "HASH_MISMATCH",
                            "SHA-256 verification failed (expected " + clientSha256 + ", got " + actualSha256 + ").");
                }

                Optional<PathLockManager.LockLease> writeLock =
                        lockManager.tryWriteLock(session.groupId(), session.relativePath(), false);
                if (writeLock.isEmpty()) {
                    keepSessionForRetry = true;
                    session.touchActivity();
                    throw new FileMetadataStore.FileStoreException(
                            "LOCK_CONFLICT",
                            "Target path is busy with another active operation during commit.");
                }

                try (PathLockManager.LockLease ignored = writeLock.get()) {
                    Optional<GroupRole> role = groupStore.getRole(session.groupId(), session.userId());
                    if (role.isEmpty()) {
                        throw new FileMetadataStore.FileStoreException(
                                "FORBIDDEN_NOT_MEMBER",
                                "Membership revoked before upload commit.");
                    }
                    if (session.overwrite() && role.get() != GroupRole.ADMIN) {
                        throw new FileMetadataStore.FileStoreException(
                                "FORBIDDEN_NOT_ADMIN",
                                "Overwrite requires Group Admin role.");
                    }

                    Path dest = session.destDiskPath();
                    Path parentDir = dest.getParent();
                    if (parentDir == null || !Files.exists(parentDir)) {
                        throw new FileMetadataStore.FileStoreException(
                                "NOT_FOUND", "Target parent directory does not exist.");
                    }
                    if (!Files.isDirectory(parentDir)) {
                        throw new FileMetadataStore.FileStoreException(
                                "TYPE_MISMATCH", "Target parent path is not a directory.");
                    }
                    if (Files.isDirectory(dest)) {
                        throw new FileMetadataStore.FileStoreException(
                                "TYPE_MISMATCH",
                                "Target path is a directory, not a file: " + session.relativePath());
                    }

                    boolean targetExists = Files.exists(dest);
                    if (!session.overwrite() && targetExists) {
                        throw new FileMetadataStore.FileStoreException(
                                "ALREADY_EXISTS",
                                "Target path already exists: " + session.relativePath());
                    }

                    boolean overwritten = session.overwrite() && targetExists;
                    moveAtomically(session.stagingPath(), dest, overwritten);
                    FileEntryRecord record = new FileEntryRecord(
                            session.groupId(),
                            session.relativePath(),
                            false,
                            session.declaredFileSize(),
                            actualSha256,
                            session.username(),
                            System.currentTimeMillis());
                    try {
                        fileMetadataStore.putEntry(record);
                    } catch (IOException metaErr) {
                        if (!overwritten) {
                            try {
                                Files.deleteIfExists(dest);
                            } catch (IOException ignoredDel) {
                            }
                        }
                        throw new FileMetadataStore.FileStoreException(
                                "INTERNAL_ERROR",
                                "Failed to persist uploaded file metadata: " + metaErr.getMessage());
                    }
                    session.markCommitted();
                    return new FinishResult(record, overwritten);
                }
            } catch (IOException e) {
                throw new FileMetadataStore.FileStoreException(
                        "INTERNAL_ERROR", "Upload commit failed: " + e.getMessage());
            } finally {
                if (!keepSessionForRetry) {
                    activeByConnId.remove(connId, session);
                    session.abortAndDelete();
                }
            }
        }
    }

    public void abortUpload(String connId, UUID transferId) throws FileMetadataStore.FileStoreException {
        UploadSession session = requireOwnedTransfer(connId, transferId);
        synchronized (session) {
            if (session.isCommitted() || session.isAborted() || activeByConnId.get(connId) != session) {
                throw new FileMetadataStore.FileStoreException(
                        "INVALID_TRANSFER",
                        "No active upload transfer found for transferId=" + transferId);
            }
            activeByConnId.remove(connId, session);
            session.abortAndDelete();
        }
    }

    public void abortConnectionTransfers(String connId) {
        abortConnectionTransfers(connId, null, null);
    }

    public boolean abortConnectionTransfers(String connId, String reasonCode, String message) {
        if (connId == null) {
            return false;
        }
        UploadSession session = activeByConnId.get(connId);
        if (session == null) {
            return false;
        }
        boolean removed = false;
        synchronized (session) {
            if (!session.isCommitted()
                    && !session.isAborted()
                    && activeByConnId.remove(connId, session)) {
                session.markAborted();
                removed = true;
            }
        }
        if (removed) {
            if (reasonCode != null && !reasonCode.isBlank()) {
                emitTransferFailed(connId, session.transferId(), reasonCode, message);
            }
            session.abortAndDelete();
        }
        return removed;
    }

    private UploadSession requireOwnedTransfer(String connId, UUID transferId)
            throws FileMetadataStore.FileStoreException {
        if (transferId == null) {
            throw new FileMetadataStore.FileStoreException("BAD_REQUEST", "transferId must not be null.");
        }
        UploadSession session = activeByConnId.get(connId);
        if (session == null || !session.transferId().equals(transferId)) {
            throw new FileMetadataStore.FileStoreException(
                    "INVALID_TRANSFER",
                    "No active upload transfer found for transferId=" + transferId);
        }
        return session;
    }

    private void emitTransferFailed(String connId, UUID transferId, String code, String message) {
        ObjectNode payload = JsonCodec.newObject();
        payload.put("transferId", transferId.toString());
        payload.put("direction", "UPLOAD");
        payload.put("code", code);
        payload.put("message", message != null ? message : "Upload transfer failed.");
        Envelope event = Envelope.event("TRANSFER_FAILED", payload);
        try {
            sessionEventEmitter.accept(connId, event);
        } catch (RuntimeException ignored) {
        }
    }

    private static void validateVirtualPathSegments(String virtualPath)
            throws FileMetadataStore.FileStoreException {
        String[] segments = virtualPath.substring(1).split("/");
        for (String seg : segments) {
            if (seg.trim().isEmpty() || seg.length() > MAX_NAME_LEN) {
                throw new FileMetadataStore.FileStoreException(
                        "INVALID_PATH", "path segment must be 1-" + MAX_NAME_LEN + " characters.");
            }
        }
    }

    private static void moveAtomically(Path src, Path dest, boolean replaceExisting) throws IOException {
        if (replaceExisting) {
            try {
                Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } else {
            try {
                Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(src, dest);
            }
        }
    }
}
