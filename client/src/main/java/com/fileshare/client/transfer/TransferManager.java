package com.fileshare.client.transfer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.LtvFrame;
import com.fileshare.client.net.ServerConnection;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Handles chunked Type 0x01 uploads (rolling SHA-256 at {@code FILE_UPLOAD_FINISH})
 * and streamed Type 0x01 downloads with {@code .part} offset resume and SHA-256 verification.
 */
public final class TransferManager {

    private static final Duration CHUNK_POLL_TIMEOUT = Duration.ofSeconds(15);

    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(long bytesTransferred, long totalBytes);
    }

    public record UploadResult(
            boolean ok,
            String errorCode,
            String errorMessage,
            String remotePath,
            long size,
            String sha256,
            int chunksSent,
            double elapsedMs) {
    }

    public record DownloadResult(
            boolean ok,
            String errorCode,
            String errorMessage,
            String remotePath,
            Path localFile,
            long size,
            long resumedFromOffset,
            String sha256,
            int chunksReceived,
            double elapsedMs) {
    }

    public UploadResult uploadFile(
            ServerConnection connection,
            long groupId,
            Path localFile,
            String remotePath,
            ProgressListener progressListener) throws IOException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(localFile, "localFile");
        Objects.requireNonNull(remotePath, "remotePath");

        if (!Files.exists(localFile) || !Files.isRegularFile(localFile)) {
            throw new IOException("Local file does not exist or is not a regular file: " + localFile);
        }

        long startNanos = System.nanoTime();
        long fileSize = Files.size(localFile);

        ObjectNode initPayload = JsonCodec.newObject();
        initPayload.put("groupId", groupId);
        initPayload.put("path", remotePath);
        initPayload.put("fileSize", fileSize);

        Envelope initResp = connection.sendRequest("FILE_UPLOAD_INIT", initPayload);
        if (!initResp.isOk()) {
            return new UploadResult(
                    false,
                    initResp.error().code(),
                    initResp.error().message(),
                    remotePath,
                    fileSize,
                    "",
                    0,
                    elapsedMs(startNanos));
        }

        UUID transferId = UUID.fromString(initResp.payload().path("transferId").asText());
        int chunkSize = Math.min(
                Math.max(1, initResp.payload().path("chunkSize").asInt(LtvFrame.MAX_CHUNK_LEN)),
                LtvFrame.MAX_CHUNK_LEN);

        MessageDigest sha256 = newSha256();
        byte[] buf = new byte[chunkSize];
        long offset = 0L;
        int chunksSent = 0;

        try (InputStream in = new BufferedInputStream(Files.newInputStream(localFile))) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n == 0) {
                    continue;
                }
                sha256.update(buf, 0, n);
                LtvFrame chunkFrame = LtvFrame.binaryChunk(transferId, offset, buf, 0, n);
                connection.sendFrame(chunkFrame);
                offset += n;
                chunksSent++;
                if (progressListener != null) {
                    progressListener.onProgress(offset, fileSize);
                }
            }
        } catch (IOException streamErr) {
            bestEffortAbort(connection, transferId);
            throw streamErr;
        }

        String sha256Hex = HexFormat.of().formatHex(sha256.digest());
        ObjectNode finishPayload = JsonCodec.newObject();
        finishPayload.put("transferId", transferId.toString());
        finishPayload.put("sha256", sha256Hex);

        Envelope finishResp = connection.sendRequest("FILE_UPLOAD_FINISH", finishPayload);
        double elapsed = elapsedMs(startNanos);
        if (!finishResp.isOk()) {
            return new UploadResult(
                    false,
                    finishResp.error().code(),
                    finishResp.error().message(),
                    remotePath,
                    fileSize,
                    sha256Hex,
                    chunksSent,
                    elapsed);
        }

        return new UploadResult(
                true,
                null,
                null,
                finishResp.payload().path("path").asText(remotePath),
                finishResp.payload().path("size").asLong(fileSize),
                finishResp.payload().path("sha256").asText(sha256Hex),
                chunksSent,
                elapsed);
    }

    public DownloadResult downloadFile(
            ServerConnection connection,
            long groupId,
            String remotePath,
            Path localDestFile,
            boolean resumeIfPartExists,
            ProgressListener progressListener) throws IOException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(remotePath, "remotePath");
        Objects.requireNonNull(localDestFile, "localDestFile");

        Path normalizedDest = localDestFile.toAbsolutePath().normalize();
        if (Files.exists(normalizedDest)) {
            throw new IOException("Local destination file already exists: " + normalizedDest);
        }
        Path parent = normalizedDest.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path partPath = normalizedDest.resolveSibling(normalizedDest.getFileName().toString() + ".part");
        long requestedOffset = (resumeIfPartExists && Files.exists(partPath)) ? Files.size(partPath) : 0L;

        return downloadAttempt(
                connection, groupId, remotePath, normalizedDest, partPath, requestedOffset, true, progressListener);
    }

    private DownloadResult downloadAttempt(
            ServerConnection connection,
            long groupId,
            String remotePath,
            Path localDestFile,
            Path partPath,
            long requestedOffset,
            boolean allowRestartFromZero,
            ProgressListener progressListener) throws IOException {
        long startNanos = System.nanoTime();

        try (ServerConnection.BinaryChunkInbox inbox = connection.openBinaryInbox()) {
            ObjectNode initPayload = JsonCodec.newObject();
            initPayload.put("groupId", groupId);
            initPayload.put("filePath", remotePath);
            initPayload.put("offset", requestedOffset);

            Envelope initResp = connection.sendRequest("FILE_DOWNLOAD_INIT", initPayload);
            if (!initResp.isOk()) {
                String errCode = initResp.error().code();
                if (allowRestartFromZero && requestedOffset > 0L && "INVALID_OFFSET".equals(errCode)) {
                    Files.deleteIfExists(partPath);
                    return downloadAttempt(
                            connection, groupId, remotePath, localDestFile, partPath, 0L, false, progressListener);
                }
                return new DownloadResult(
                        false,
                        errCode,
                        initResp.error().message(),
                        remotePath,
                        localDestFile,
                        0L,
                        requestedOffset,
                        "",
                        0,
                        elapsedMs(startNanos));
            }

            UUID transferId = UUID.fromString(initResp.payload().path("transferId").asText());
            long fileSize = initResp.payload().path("fileSize").asLong();
            String expectedSha256 = initResp.payload().path("sha256").asText().toLowerCase();
            long confirmedOffset = initResp.payload().path("offset").asLong(requestedOffset);

            MessageDigest sha256 = newSha256();
            if (confirmedOffset > 0L) {
                hashExistingPrefix(partPath, confirmedOffset, sha256);
            }

            long receivedOffset = confirmedOffset;
            int chunksReceived = 0;

            StandardOpenOption[] openOpts = confirmedOffset > 0L
                    ? new StandardOpenOption[]{StandardOpenOption.WRITE, StandardOpenOption.APPEND}
                    : new StandardOpenOption[]{
                            StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE,
                            StandardOpenOption.TRUNCATE_EXISTING};

            try (OutputStream partOut = new BufferedOutputStream(Files.newOutputStream(partPath, openOpts))) {
                if (receivedOffset == 0L && fileSize == 0L && progressListener != null) {
                    progressListener.onProgress(0L, 0L);
                } else if (receivedOffset > 0L && progressListener != null) {
                    progressListener.onProgress(receivedOffset, fileSize);
                }

                while (receivedOffset < fileSize) {
                    LtvFrame chunk = inbox.pollChunk(CHUNK_POLL_TIMEOUT);
                    if (!chunk.transferId().equals(transferId)) {
                        continue;
                    }
                    if (chunk.offset() != receivedOffset) {
                        throw new IOException(
                                "Out-of-order download chunk: expected offset "
                                        + receivedOffset + ", got " + chunk.offset());
                    }
                    byte[] bytes = chunk.chunkBytesCopy();
                    partOut.write(bytes);
                    sha256.update(bytes);
                    receivedOffset += bytes.length;
                    chunksReceived++;
                    if (progressListener != null) {
                        progressListener.onProgress(receivedOffset, fileSize);
                    }
                }
                partOut.flush();
            }

            String actualSha256 = HexFormat.of().formatHex(sha256.digest());
            if (receivedOffset != fileSize) {
                return new DownloadResult(
                        false,
                        "SIZE_MISMATCH",
                        "Expected " + fileSize + " bytes, got " + receivedOffset + ".",
                        remotePath,
                        localDestFile,
                        fileSize,
                        confirmedOffset,
                        actualSha256,
                        chunksReceived,
                        elapsedMs(startNanos));
            }
            if (!actualSha256.equals(expectedSha256)) {
                Files.deleteIfExists(partPath);
                if (allowRestartFromZero && confirmedOffset > 0L) {
                    return downloadAttempt(
                            connection, groupId, remotePath, localDestFile, partPath, 0L, false, progressListener);
                }
                return new DownloadResult(
                        false,
                        "HASH_MISMATCH",
                        "Downloaded SHA-256 mismatch (expected " + expectedSha256 + ", got " + actualSha256 + ").",
                        remotePath,
                        localDestFile,
                        fileSize,
                        confirmedOffset,
                        actualSha256,
                        chunksReceived,
                        elapsedMs(startNanos));
            }

            moveAtomically(partPath, localDestFile);
            return new DownloadResult(
                    true,
                    null,
                    null,
                    remotePath,
                    localDestFile,
                    fileSize,
                    confirmedOffset,
                    actualSha256,
                    chunksReceived,
                    elapsedMs(startNanos));
        }
    }

    private static void hashExistingPrefix(Path partPath, long expectedOffset, MessageDigest digest)
            throws IOException {
        long actualSize = Files.size(partPath);
        if (actualSize < expectedOffset) {
            throw new IOException("Local .part file truncated: expected " + expectedOffset + ", got " + actualSize);
        }
        byte[] buf = new byte[LtvFrame.MAX_CHUNK_LEN];
        long remaining = expectedOffset;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(partPath))) {
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = in.read(buf, 0, toRead);
                if (n == -1) {
                    throw new IOException("Unexpected EOF hashing .part file");
                }
                digest.update(buf, 0, n);
                remaining -= n;
            }
        }
    }

    private static void moveAtomically(Path src, Path dest) throws IOException {
        try {
            Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void bestEffortAbort(ServerConnection connection, UUID transferId) {
        if (!connection.isConnected()) {
            return;
        }
        try {
            ObjectNode abortPayload = JsonCodec.newObject();
            abortPayload.put("transferId", transferId.toString());
            connection.sendRequest("FILE_UPLOAD_ABORT", abortPayload);
        } catch (IOException ignored) {
        }
    }

    private static double elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
