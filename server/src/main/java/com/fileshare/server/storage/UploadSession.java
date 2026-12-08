package com.fileshare.server.storage;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Tracks a single in-flight staged upload on the server (Slide 13 of Slide_HUST.tex).
 */
public final class UploadSession {

    private final UUID transferId;
    private final String connId;
    private final long userId;
    private final String username;
    private final long groupId;
    private final String relativePath;
    private final Path destDiskPath;
    private final Path stagingPath;
    private final long declaredFileSize;
    private final boolean overwrite;
    private final MessageDigest sha256;

    private OutputStream stagingOut;
    private long nextOffset;
    private boolean closed;
    private boolean committed;
    private boolean aborted;
    private String finalizedSha256;
    private volatile long lastActivityMillis;

    UploadSession(
            UUID transferId,
            String connId,
            long userId,
            String username,
            long groupId,
            String relativePath,
            Path destDiskPath,
            Path stagingPath,
            long declaredFileSize,
            boolean overwrite) throws IOException {
        this.transferId = Objects.requireNonNull(transferId, "transferId");
        this.connId = Objects.requireNonNull(connId, "connId");
        this.userId = userId;
        this.username = Objects.requireNonNull(username, "username");
        this.groupId = groupId;
        this.relativePath = Objects.requireNonNull(relativePath, "relativePath");
        this.destDiskPath = Objects.requireNonNull(destDiskPath, "destDiskPath");
        this.stagingPath = Objects.requireNonNull(stagingPath, "stagingPath");
        this.declaredFileSize = declaredFileSize;
        this.overwrite = overwrite;
        this.sha256 = newSha256();
        this.stagingOut = new BufferedOutputStream(Files.newOutputStream(stagingPath));
        this.nextOffset = 0L;
        this.closed = false;
        this.committed = false;
        this.lastActivityMillis = System.currentTimeMillis();
    }

    public UUID transferId() {
        return transferId;
    }

    public String connId() {
        return connId;
    }

    public long userId() {
        return userId;
    }

    public String username() {
        return username;
    }

    public long groupId() {
        return groupId;
    }

    public String relativePath() {
        return relativePath;
    }

    public Path destDiskPath() {
        return destDiskPath;
    }

    public Path stagingPath() {
        return stagingPath;
    }

    public long declaredFileSize() {
        return declaredFileSize;
    }

    public boolean overwrite() {
        return overwrite;
    }

    public synchronized long nextOffset() {
        return nextOffset;
    }

    public long lastActivityMillis() {
        return lastActivityMillis;
    }

    synchronized boolean isCommitted() {
        return committed;
    }

    synchronized void markCommitted() {
        this.committed = true;
    }

    synchronized boolean isAborted() {
        return aborted;
    }

    synchronized void markAborted() {
        this.aborted = true;
        this.closed = true;
    }

    void touchActivity() {
        this.lastActivityMillis = System.currentTimeMillis();
    }

    synchronized void appendChunk(long offset, byte[] data)
            throws FileMetadataStore.FileStoreException, IOException {
        if (closed) {
            throw new FileMetadataStore.FileStoreException("INVALID_TRANSFER", "Upload transfer already closed.");
        }
        if (offset != nextOffset) {
            throw new FileMetadataStore.FileStoreException(
                    "INVALID_OFFSET",
                    "Expected offset " + nextOffset + ", got " + offset + ".");
        }
        if (data.length > declaredFileSize - nextOffset) {
            throw new FileMetadataStore.FileStoreException(
                    "SIZE_MISMATCH",
                    "Chunk exceeds declared fileSize (" + declaredFileSize + " bytes).");
        }
        stagingOut.write(data);
        sha256.update(data);
        nextOffset += data.length;
        lastActivityMillis = System.currentTimeMillis();
    }

    /**
     * Flushes and closes the staging stream once and caches the resulting SHA-256 hex digest so
     * subsequent {@code finishUpload} retries after {@code LOCK_CONFLICT} remain idempotent.
     */
    synchronized String finalizeAndCloseStream() throws IOException {
        if (finalizedSha256 != null) {
            return finalizedSha256;
        }
        if (!closed && stagingOut != null) {
            stagingOut.flush();
            stagingOut.close();
            stagingOut = null;
        }
        closed = true;
        finalizedSha256 = HexFormat.of().formatHex(sha256.digest());
        return finalizedSha256;
    }

    synchronized void abortAndDelete() {
        if (!committed) {
            aborted = true;
        }
        closed = true;
        if (stagingOut != null) {
            try {
                stagingOut.close();
            } catch (IOException ignored) {
            }
            stagingOut = null;
        }
        try {
            Files.deleteIfExists(stagingPath);
        } catch (IOException ignored) {
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
