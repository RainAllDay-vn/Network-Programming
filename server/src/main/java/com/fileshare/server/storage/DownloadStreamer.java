package com.fileshare.server.storage;

import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.LtvFrame;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Streams file downloads as Type 0x01 chunks starting at a requested offset under a shared
 * hierarchical path ReadLock (Slides 11, 14 & 17 of Slide_HUST.tex).
 */
public final class DownloadStreamer {

    public static final int CHUNK_SIZE = LtvFrame.MAX_CHUNK_LEN;

    private final FileMetadataStore fileMetadataStore;
    private final PathLockManager lockManager;
    private final UploadStagingManager uploadStagingManager;
    private final long perChunkDelayMs;

    public DownloadStreamer(
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            UploadStagingManager uploadStagingManager) {
        this(fileMetadataStore, lockManager, uploadStagingManager, 0L);
    }

    public DownloadStreamer(
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            long perChunkDelayMs) {
        this.fileMetadataStore = Objects.requireNonNull(fileMetadataStore, "fileMetadataStore");
        this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
        this.uploadStagingManager = Objects.requireNonNull(uploadStagingManager, "uploadStagingManager");
        this.perChunkDelayMs = Math.max(0L, perChunkDelayMs);
    }

    /**
     * Temporary compile bridge for pre-Task-6 callers still passing {@link GroupLockManager}.
     */
    @Deprecated
    public DownloadStreamer(
            FileMetadataStore fileMetadataStore,
            GroupLockManager lockManager,
            UploadStagingManager uploadStagingManager) {
        this(fileMetadataStore, lockManager, uploadStagingManager, 0L);
    }

    /**
     * Temporary compile bridge for pre-Task-6 callers still passing {@link GroupLockManager}.
     */
    @Deprecated
    public DownloadStreamer(
            FileMetadataStore fileMetadataStore,
            GroupLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            long perChunkDelayMs) {
        this(fileMetadataStore, new PathLockManager(), uploadStagingManager, perChunkDelayMs);
        Objects.requireNonNull(lockManager, "lockManager");
    }

    public PreparedDownload prepareDownload(
            String connId,
            long groupId,
            String rawFilePath,
            long offset) throws FileMetadataStore.FileStoreException {
        if (uploadStagingManager.hasActiveUpload(connId)) {
            throw new FileMetadataStore.FileStoreException(
                    "TRANSFER_IN_PROGRESS",
                    "An upload transfer is already active on this connection.");
        }
        if (offset < 0L) {
            throw new FileMetadataStore.FileStoreException(
                    "INVALID_OFFSET",
                    "Download offset must be >= 0, got: " + offset);
        }

        FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, rawFilePath);
        Optional<PathLockManager.LockLease> readLockOpt = lockManager.tryReadLock(groupId, resolved.virtualPath());
        if (readLockOpt.isEmpty()) {
            throw new FileMetadataStore.FileStoreException(
                    "LOCK_CONFLICT",
                    "Target path is locked for an exclusive write.");
        }

        PathLockManager.LockLease readLock = readLockOpt.get();
        try {
            FileEntryRecord info = fileMetadataStore.getEntryInfo(groupId, resolved.virtualPath());
            if (info.isDir()) {
                throw new FileMetadataStore.FileStoreException(
                        "TYPE_MISMATCH",
                        "Path is a directory, not a file: " + info.relativePath());
            }
            if (offset > info.size()) {
                throw new FileMetadataStore.FileStoreException(
                        "INVALID_OFFSET",
                        "Requested offset " + offset + " exceeds fileSize " + info.size() + ".");
            }
            Path diskPath = resolved.diskPath();
            if (!Files.exists(diskPath) || Files.isDirectory(diskPath)) {
                throw new FileMetadataStore.FileStoreException("NOT_FOUND", "File not found: " + info.relativePath());
            }

            return new PreparedDownload(
                    UUID.randomUUID(),
                    groupId,
                    info.relativePath(),
                    diskPath,
                    info.size(),
                    info.sha256(),
                    offset,
                    readLock);
        } catch (Throwable t) {
            readLock.close();
            if (t instanceof FileMetadataStore.FileStoreException fse) {
                throw fse;
            }
            throw new FileMetadataStore.FileStoreException("INTERNAL_ERROR", t.getMessage());
        }
    }

    /**
     * Temporary compile bridge for pre-Task-6 callers invoking the 2-arg overload.
     */
    @Deprecated
    public void streamChunks(PreparedDownload prep, ClientSession session) throws IOException {
        streamChunks(prep, session, new AtomicBoolean(false));
    }

    public void streamChunks(PreparedDownload prep, ClientSession session, AtomicBoolean abortedFlag)
            throws IOException {
        Objects.requireNonNull(prep, "prep");
        Objects.requireNonNull(session, "session");
        AtomicBoolean abort = abortedFlag != null ? abortedFlag : new AtomicBoolean(false);

        try (PathLockManager.LockLease ignored = prep.readLock()) {
            if (abort.get()) {
                return;
            }
            long currentOffset = prep.offset();
            if (currentOffset >= prep.fileSize()) {
                return; // 0 chunks for 0-byte file or offset == fileSize
            }

            byte[] buf = new byte[CHUNK_SIZE];
            ByteBuffer bb = ByteBuffer.wrap(buf);
            try (SeekableByteChannel channel = Files.newByteChannel(prep.diskPath(), StandardOpenOption.READ)) {
                channel.position(currentOffset);
                while (currentOffset < prep.fileSize() && !abort.get()) {
                    bb.clear();
                    int n = channel.read(bb);
                    if (n <= 0) {
                        throw new IOException("Unexpected EOF while reading " + prep.relativePath()
                                + " at offset " + currentOffset);
                    }
                    if (abort.get()) {
                        return;
                    }
                    int toSend = (int) Math.min(n, prep.fileSize() - currentOffset);
                    LtvFrame chunk = LtvFrame.binaryChunk(prep.transferId(), currentOffset, buf, 0, toSend);
                    session.sendFrame(chunk);
                    currentOffset += toSend;

                    if (perChunkDelayMs > 0 && currentOffset < prep.fileSize() && !abort.get()) {
                        try {
                            Thread.sleep(perChunkDelayMs);
                        } catch (InterruptedException ie) {
                            if (abort.get()) {
                                return;
                            }
                            Thread.currentThread().interrupt();
                            throw new IOException("Download streaming interrupted", ie);
                        }
                    }
                }
            }
        }
    }

    public record PreparedDownload(
            UUID transferId,
            long groupId,
            String relativePath,
            Path diskPath,
            long fileSize,
            String sha256,
            long offset,
            PathLockManager.LockLease readLock) implements AutoCloseable {
        @Override
        public void close() {
            readLock.close();
        }
    }
}
