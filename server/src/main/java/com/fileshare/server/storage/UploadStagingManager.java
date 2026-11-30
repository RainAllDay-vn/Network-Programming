package com.fileshare.server.storage;

import com.fileshare.server.concurrency.GroupLockManager;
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
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-f]{64}$");

    private final Path tmpDir;
    private final GroupStore groupStore;
    private final FileMetadataStore fileMetadataStore;
    private final GroupLockManager lockManager;
    private final long idleTimeoutMs;
    private final ScheduledExecutorService watchdogExecutor;
    private final int purgedStartupTempCount;
    private final ConcurrentHashMap<String, UploadSession> activeByConnId = new ConcurrentHashMap<>();

    public UploadStagingManager(
            Path storageRoot,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            GroupLockManager lockManager) throws IOException {
        this(
                storageRoot,
                groupStore,
                fileMetadataStore,
                lockManager,
                DEFAULT_IDLE_TIMEOUT_MS,
                DEFAULT_WATCHDOG_INTERVAL_MS);
    }

    public UploadStagingManager(
            Path storageRoot,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            GroupLockManager lockManager,
            long idleTimeoutMs,
            long watchdogIntervalMs) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        this.groupStore = Objects.requireNonNull(groupStore, "groupStore");
        this.fileMetadataStore = Objects.requireNonNull(fileMetadataStore, "fileMetadataStore");
        this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
        this.idleTimeoutMs = idleTimeoutMs;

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
     * Aborts and deletes staged uploads idle longer than {@code idleTimeoutMs}.
     */
    public int reapStalledUploads() {
        if (idleTimeoutMs <= 0) {
            return 0;
        }
        long now = System.currentTimeMillis();
        int reaped = 0;
        for (UploadSession session : activeByConnId.values()) {
            if (now - session.lastActivityMillis() >= idleTimeoutMs) {
                if (activeByConnId.remove(session.connId(), session)) {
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

    public boolean hasActiveUpload(String connId) {
        return connId != null && activeByConnId.containsKey(connId);
    }

    public UploadSession initUpload(
            String connId,
            long userId,
            String username,
            long groupId,
            String rawPath,
            long fileSize) throws FileMetadataStore.FileStoreException {
        if (fileSize < 0) {
            throw new FileMetadataStore.FileStoreException("BAD_REQUEST", "fileSize must be >= 0.");
        }

        FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, rawPath);
        if ("/".equals(resolved.virtualPath())) {
            throw new FileMetadataStore.FileStoreException("INVALID_PATH", "Upload path must include a file name.");
        }
        Path destPath = resolved.diskPath();
        Path parentDir = destPath.getParent();
        if (parentDir == null || !Files.exists(parentDir)) {
            throw new FileMetadataStore.FileStoreException("NOT_FOUND", "Target parent directory does not exist.");
        }
        if (!Files.isDirectory(parentDir)) {
            throw new FileMetadataStore.FileStoreException("BAD_REQUEST", "Target parent path is not a directory.");
        }
        if (Files.exists(destPath)) {
            throw new FileMetadataStore.FileStoreException(
                    "ALREADY_EXISTS",
                    "Target path already exists (overwrite not allowed): " + resolved.virtualPath());
        }

        if (activeByConnId.containsKey(connId)) {
            throw new FileMetadataStore.FileStoreException(
                    "TRANSFER_IN_PROGRESS",
                    "Only one active upload transfer per connection is allowed in v1.");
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
                    fileSize);
            UploadSession existing = activeByConnId.putIfAbsent(connId, session);
            if (existing != null) {
                session.abortAndDelete();
                throw new FileMetadataStore.FileStoreException(
                        "TRANSFER_IN_PROGRESS",
                        "Only one active upload transfer per connection is allowed in v1.");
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
        UploadSession session = requireOwnedTransfer(connId, transferId);
        try {
            session.appendChunk(offset, data);
        } catch (IOException e) {
            activeByConnId.remove(connId, session);
            session.abortAndDelete();
            throw new FileMetadataStore.FileStoreException(
                    "INTERNAL_ERROR", "Failed writing staging chunk: " + e.getMessage());
        }
    }

    public FileEntryRecord finishUpload(String connId, UUID transferId, String rawClientSha256)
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
        activeByConnId.remove(connId, session);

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

            // Recheck group role, destination, and publish under exclusive group WriteLock
            Optional<GroupLockManager.LockLease> writeLock = lockManager.tryWriteLock(session.groupId());
            if (writeLock.isEmpty()) {
                throw new FileMetadataStore.FileStoreException(
                        "LOCK_CONFLICT",
                        "Group is busy with another active operation during commit.");
            }

            try (GroupLockManager.LockLease ignored = writeLock.get()) {
                Optional<GroupRole> role = groupStore.getRole(session.groupId(), session.userId());
                if (role.isEmpty()) {
                    throw new FileMetadataStore.FileStoreException(
                            "FORBIDDEN_NOT_MEMBER",
                            "Membership revoked before upload commit.");
                }
                Path dest = session.destDiskPath();
                if (Files.exists(dest)) {
                    throw new FileMetadataStore.FileStoreException(
                            "ALREADY_EXISTS",
                            "Target path already exists: " + session.relativePath());
                }

                moveAtomically(session.stagingPath(), dest);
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
                    try {
                        Files.deleteIfExists(dest);
                    } catch (IOException ignoredDel) {
                    }
                    throw new FileMetadataStore.FileStoreException(
                            "INTERNAL_ERROR",
                            "Failed to persist uploaded file metadata: " + metaErr.getMessage());
                }
                return record;
            }
        } catch (IOException e) {
            throw new FileMetadataStore.FileStoreException(
                    "INTERNAL_ERROR", "Upload commit failed: " + e.getMessage());
        } finally {
            session.abortAndDelete();
        }
    }

    public void abortUpload(String connId, UUID transferId) throws FileMetadataStore.FileStoreException {
        UploadSession session = requireOwnedTransfer(connId, transferId);
        activeByConnId.remove(connId, session);
        session.abortAndDelete();
    }

    public void abortConnectionTransfers(String connId) {
        if (connId == null) {
            return;
        }
        UploadSession session = activeByConnId.remove(connId);
        if (session != null) {
            session.abortAndDelete();
        }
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

    private static void moveAtomically(Path src, Path dest) throws IOException {
        try {
            Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dest);
        }
    }
}
