package com.fileshare.client.transfer;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Handles chunked Type 0x01 uploads (rolling SHA-256 at {@code FILE_UPLOAD_FINISH}, optional
 * {@code overwrite}, client-side {@code maxUploadBytes} check, and fast {@code TRANSFER_FAILED}
 * abort) and streamed Type 0x01 downloads with {@code .part} offset resume, SHA-256 verification,
 * and {@code FILE_DOWNLOAD_ABORT}.
 */
public final class TransferManager {

    private static final Duration CHUNK_POLL_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration FINISH_TIMEOUT = Duration.ofSeconds(10);
    private static final long FAILURE_EVENT_GRACE_MS = 100L;

    private final ConcurrentHashMap<UUID, ServerConnection.BinaryChunkInbox> activeDownloads =
            new ConcurrentHashMap<>();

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
            boolean overwritten,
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
        return uploadFile(connection, groupId, localFile, remotePath, false, progressListener);
    }

    public UploadResult uploadFile(
            ServerConnection connection,
            long groupId,
            Path localFile,
            String remotePath,
            boolean overwrite,
            ProgressListener progressListener) throws IOException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(localFile, "localFile");
        Objects.requireNonNull(remotePath, "remotePath");

        if (!Files.exists(localFile) || !Files.isRegularFile(localFile)) {
            throw new IOException("Local file does not exist or is not a regular file: " + localFile);
        }

        long startNanos = System.nanoTime();
        long fileSize = Files.size(localFile);
        long maxUploadBytes = connection.maxUploadBytes();
        if (maxUploadBytes > 0L && fileSize > maxUploadBytes) {
            return new UploadResult(
                    false,
                    "FILE_TOO_LARGE",
                    "File size (" + fileSize + " bytes) exceeds server maxUploadBytes (" + maxUploadBytes + ").",
                    remotePath,
                    fileSize,
                    "",
                    0,
                    false,
                    elapsedMs(startNanos));
        }

        AtomicReference<UUID> expectedTransferId = new AtomicReference<>();
        CompletableFuture<Envelope> failureFuture = new CompletableFuture<>();

        try (AutoCloseable ignored = connection.registerTransferFailureConsumer(ev -> {
            JsonNode p = ev.payload();
            UUID expected = expectedTransferId.get();
            if (expected != null && p != null && expected.toString().equals(p.path("transferId").asText())) {
                failureFuture.complete(ev);
            }
        })) {
            ObjectNode initPayload = JsonCodec.newObject();
            initPayload.put("groupId", groupId);
            initPayload.put("path", remotePath);
            initPayload.put("fileSize", fileSize);
            if (overwrite) {
                initPayload.put("overwrite", true);
            }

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
                        false,
                        elapsedMs(startNanos));
            }

            UUID transferId = UUID.fromString(initResp.payload().path("transferId").asText());
            expectedTransferId.set(transferId);

            int maxChunk = Math.min(LtvFrame.MAX_CHUNK_LEN, Math.max(1, connection.maxChunkBytes()));
            int chunkSize = Math.min(
                    Math.max(1, initResp.payload().path("chunkSize").asInt(maxChunk)),
                    maxChunk);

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
                    Envelope earlyFailure = failureFuture.getNow(null);
                    if (earlyFailure != null) {
                        return uploadFailureFromEvent(earlyFailure, remotePath, fileSize, "", chunksSent, startNanos);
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
                Envelope earlyFailure = pollFailureEvent(failureFuture);
                if (earlyFailure != null) {
                    return uploadFailureFromEvent(earlyFailure, remotePath, fileSize, "", chunksSent, startNanos);
                }
                bestEffortAbort(connection, transferId);
                throw streamErr;
            }

            Envelope preFinishFailure = failureFuture.getNow(null);
            if (preFinishFailure != null) {
                return uploadFailureFromEvent(preFinishFailure, remotePath, fileSize, "", chunksSent, startNanos);
            }

            String sha256Hex = HexFormat.of().formatHex(sha256.digest());
            ObjectNode finishPayload = JsonCodec.newObject();
            finishPayload.put("transferId", transferId.toString());
            finishPayload.put("sha256", sha256Hex);

            Envelope finishOutcome = awaitFinishOrFailure(connection, finishPayload, failureFuture);
            double elapsed = elapsedMs(startNanos);
            if (Envelope.KIND_EVENT.equals(finishOutcome.kind())) {
                return uploadFailureFromEvent(finishOutcome, remotePath, fileSize, sha256Hex, chunksSent, startNanos);
            }
            if (!finishOutcome.isOk()) {
                Envelope asyncFailure = failureFuture.getNow(null);
                if (asyncFailure != null) {
                    return uploadFailureFromEvent(asyncFailure, remotePath, fileSize, sha256Hex, chunksSent, startNanos);
                }
                return new UploadResult(
                        false,
                        finishOutcome.error().code(),
                        finishOutcome.error().message(),
                        remotePath,
                        fileSize,
                        sha256Hex,
                        chunksSent,
                        false,
                        elapsed);
            }

            return new UploadResult(
                    true,
                    null,
                    null,
                    finishOutcome.payload().path("path").asText(remotePath),
                    finishOutcome.payload().path("size").asLong(fileSize),
                    finishOutcome.payload().path("sha256").asText(sha256Hex),
                    chunksSent,
                    finishOutcome.payload().path("overwritten").asBoolean(false),
                    elapsed);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Upload error: " + e.getMessage(), e);
        }
    }

    private static Envelope awaitFinishOrFailure(
            ServerConnection connection,
            ObjectNode finishPayload,
            CompletableFuture<Envelope> failureFuture) throws IOException {
        Envelope preFailure = failureFuture.getNow(null);
        if (preFailure != null) {
            return preFailure;
        }
        final ServerConnection.PendingRequest pending;
        try {
            pending = connection.sendRequestAsync("FILE_UPLOAD_FINISH", finishPayload);
        } catch (IOException sendErr) {
            Envelope failure = pollFailureEvent(failureFuture);
            if (failure != null) {
                return failure;
            }
            throw sendErr;
        }
        try {
            Object result = CompletableFuture.anyOf(pending.future(), failureFuture)
                    .get(FINISH_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return (Envelope) result;
        } catch (TimeoutException e) {
            Envelope failure = failureFuture.getNow(null);
            if (failure != null) {
                return failure;
            }
            throw new IOException("Request timed out (FILE_UPLOAD_FINISH, reqId=" + pending.reqId() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for FILE_UPLOAD_FINISH", e);
        } catch (ExecutionException e) {
            Envelope failure = pollFailureEvent(failureFuture);
            if (failure != null) {
                return failure;
            }
            Throwable cause = e.getCause();
            if (cause instanceof IOException ioEx) {
                throw ioEx;
            }
            throw new IOException("FILE_UPLOAD_FINISH failed: " + cause.getMessage(), cause);
        } finally {
            connection.releasePendingRequest(pending);
        }
    }

    private static Envelope pollFailureEvent(CompletableFuture<Envelope> failureFuture) {
        Envelope immediate = failureFuture.getNow(null);
        if (immediate != null) {
            return immediate;
        }
        try {
            return failureFuture.get(FAILURE_EVENT_GRACE_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException ignored) {
            return failureFuture.getNow(null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return failureFuture.getNow(null);
        }
    }

    private static UploadResult uploadFailureFromEvent(
            Envelope event,
            String remotePath,
            long fileSize,
            String sha256Hex,
            int chunksSent,
            long startNanos) {
        JsonNode p = event.payload();
        String code = p != null ? p.path("code").asText("TRANSFER_FAILED") : "TRANSFER_FAILED";
        String msg = p != null ? p.path("message").asText("Upload failed.") : "Upload failed.";
        return new UploadResult(
                false,
                code,
                msg,
                remotePath,
                fileSize,
                sha256Hex,
                chunksSent,
                false,
                elapsedMs(startNanos));
    }

    public DownloadResult downloadFile(
            ServerConnection connection,
            long groupId,
            String remotePath,
            Path localDestFile,
            boolean resumeIfPartExists,
            ProgressListener progressListener) throws IOException {
        return downloadFile(
                connection,
                groupId,
                remotePath,
                localDestFile,
                resumeIfPartExists,
                progressListener,
                null);
    }

    public DownloadResult downloadFile(
            ServerConnection connection,
            long groupId,
            String remotePath,
            Path localDestFile,
            boolean resumeIfPartExists,
            ProgressListener progressListener,
            Consumer<UUID> onTransferStarted) throws IOException {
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
                connection,
                groupId,
                remotePath,
                normalizedDest,
                partPath,
                requestedOffset,
                true,
                progressListener,
                onTransferStarted);
    }

    public Envelope abortDownload(ServerConnection connection, UUID transferId) throws IOException {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(transferId, "transferId");

        // Cancel the local receive loop first: the blocked pollChunk must wake up
        // right away, without waiting for the server's abort round-trip.
        ServerConnection.BinaryChunkInbox inbox = activeDownloads.get(transferId);
        if (inbox != null) {
            inbox.pushAborted(transferId, "TRANSFER_ABORTED", "Download aborted by client.");
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("transferId", transferId.toString());
        return connection.sendRequest("FILE_DOWNLOAD_ABORT", payload);
    }

    private DownloadResult downloadAttempt(
            ServerConnection connection,
            long groupId,
            String remotePath,
            Path localDestFile,
            Path partPath,
            long requestedOffset,
            boolean allowRestartFromZero,
            ProgressListener progressListener,
            Consumer<UUID> onTransferStarted) throws IOException {
        long startNanos = System.nanoTime();

        try (ServerConnection.BinaryChunkInbox inbox = connection.openBinaryInbox()) {
            ObjectNode initPayload = JsonCodec.newObject();
            initPayload.put("groupId", groupId);
            initPayload.put("path", remotePath);
            initPayload.put("offset", requestedOffset);

            Envelope initResp = connection.sendRequest("FILE_DOWNLOAD_INIT", initPayload);
            if (!initResp.isOk()) {
                String errCode = initResp.error().code();
                if (allowRestartFromZero && requestedOffset > 0L && "INVALID_OFFSET".equals(errCode)) {
                    Files.deleteIfExists(partPath);
                    return downloadAttempt(
                            connection,
                            groupId,
                            remotePath,
                            localDestFile,
                            partPath,
                            0L,
                            false,
                            progressListener,
                            onTransferStarted);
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

            activeDownloads.put(transferId, inbox);
            try {
                if (onTransferStarted != null) {
                    onTransferStarted.accept(transferId);
                }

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
                        final LtvFrame chunk;
                        try {
                            chunk = inbox.pollChunk(CHUNK_POLL_TIMEOUT);
                        } catch (ServerConnection.TransferFailedException tfe) {
                            if (tfe.transferId() != null && !tfe.transferId().equals(transferId)) {
                                continue;
                            }
                            return new DownloadResult(
                                    false,
                                    tfe.code(),
                                    tfe.message(),
                                    remotePath,
                                    localDestFile,
                                    fileSize,
                                    confirmedOffset,
                                    "",
                                    chunksReceived,
                                    elapsedMs(startNanos));
                        }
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
                                connection,
                                groupId,
                                remotePath,
                                localDestFile,
                                partPath,
                                0L,
                                false,
                                progressListener,
                                null);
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
            } finally {
                activeDownloads.remove(transferId, inbox);
            }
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
