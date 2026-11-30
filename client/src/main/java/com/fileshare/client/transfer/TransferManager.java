package com.fileshare.client.transfer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.LtvFrame;
import com.fileshare.client.net.ServerConnection;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Streams chunked Type 0x01 uploads with rolling SHA-256 computation sent at {@code FILE_UPLOAD_FINISH}.
 */
public final class TransferManager {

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
