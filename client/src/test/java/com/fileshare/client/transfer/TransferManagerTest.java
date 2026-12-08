package com.fileshare.client.transfer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.LtvCodec;
import com.fileshare.client.net.LtvFrame;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransferManagerTest {

    @TempDir
    Path tempDir;

    private final List<AutoCloseable> closeables = new ArrayList<>();
    private ExecutorService stubExecutor;

    @FunctionalInterface
    private interface SocketHandler {
        void handle(InputStream in, OutputStream out) throws Exception;
    }

    @BeforeEach
    void setUp() {
        WireLogger.setSink(line -> {
        });
        stubExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "transfer-test-stub");
            t.setDaemon(true);
            return t;
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        for (int i = closeables.size() - 1; i >= 0; i--) {
            try {
                closeables.get(i).close();
            } catch (Exception ignored) {
            }
        }
        closeables.clear();
        if (stubExecutor != null) {
            stubExecutor.shutdownNow();
            stubExecutor.awaitTermination(2, TimeUnit.SECONDS);
        }
        WireLogger.resetSink();
    }

    private ServerConnection connectToStub(SocketHandler handler, CompletableFuture<Void> serverDone)
            throws IOException {
        return connectToStub(104_857_600L, handler, serverDone);
    }

    private ServerConnection connectToStub(
            long maxUploadBytes, SocketHandler handler, CompletableFuture<Void> serverDone)
            throws IOException {
        ServerSocket ss = new ServerSocket(0);
        closeables.add(ss);
        stubExecutor.execute(() -> {
            try (Socket sock = ss.accept()) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                Envelope helloReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
                assertEquals("HELLO", helloReq.cmd());
                ObjectNode helloOk = JsonCodec.newObject()
                        .put("protocolVersion", ServerConnection.PROTOCOL_VERSION)
                        .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                        .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                        .put("maxUploadBytes", maxUploadBytes);
                LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(helloReq.reqId(), helloOk)));
                handler.handle(in, out);
                serverDone.complete(null);
            } catch (Throwable t) {
                serverDone.completeExceptionally(t);
            }
        });
        ServerConnection conn = new ServerConnection();
        closeables.add(conn);
        conn.connect("127.0.0.1", ss.getLocalPort());
        return conn;
    }

    private static byte[] deterministicBytes(int len) {
        byte[] data = new byte[len];
        for (int i = 0; i < len; i++) {
            data[i] = (byte) ((i * 31 + 7) & 0xFF);
        }
        return data;
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void sendChunks(OutputStream out, UUID transferId, byte[] data, int fromOffset, int chunkSize)
            throws IOException {
        int off = fromOffset;
        while (off < data.length) {
            int len = Math.min(chunkSize, data.length - off);
            LtvCodec.writeFrame(out, LtvFrame.binaryChunk(transferId, off, data, off, len));
            off += len;
        }
    }

    @Test
    void uploadFileMultiChunkWithOverwriteVerifiesSha256AtFinish() throws Exception {
        byte[] content = deterministicBytes(2500);
        String expectedSha = sha256Hex(content);
        Path localFile = tempDir.resolve("upload.bin");
        Files.write(localFile, content);

        UUID transferId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        ByteArrayOutputStream assembled = new ByteArrayOutputStream();
        CompletableFuture<Void> serverDone = new CompletableFuture<>();

        ServerConnection conn = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals("FILE_UPLOAD_INIT", initReq.cmd());
            assertEquals(7L, initReq.payload().path("groupId").asLong());
            assertEquals("/docs/upload.bin", initReq.payload().path("path").asText());
            assertEquals(2500L, initReq.payload().path("fileSize").asLong());
            assertTrue(initReq.payload().path("overwrite").asBoolean());

            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("chunkSize", 1024);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(initReq.reqId(), initOk)));

            long expectedOff = 0L;
            Envelope finishReq;
            while (true) {
                LtvFrame frame = LtvCodec.readFrame(in);
                if (frame.isBinaryChunk()) {
                    assertEquals(transferId, frame.transferId());
                    assertEquals(expectedOff, frame.offset());
                    byte[] bytes = frame.chunkBytesCopy();
                    assembled.write(bytes);
                    expectedOff += bytes.length;
                } else {
                    finishReq = JsonCodec.fromFrame(frame);
                    break;
                }
            }

            assertEquals("FILE_UPLOAD_FINISH", finishReq.cmd());
            assertEquals(transferId.toString(), finishReq.payload().path("transferId").asText());
            assertEquals(expectedSha, finishReq.payload().path("sha256").asText());

            ObjectNode finishOk = JsonCodec.newObject()
                    .put("groupId", 7L)
                    .put("path", "/docs/upload.bin")
                    .put("size", 2500L)
                    .put("sha256", expectedSha)
                    .put("author", "alice")
                    .put("modifiedAt", 123456L)
                    .put("overwritten", true);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(finishReq.reqId(), finishOk)));
        }, serverDone);

        List<long[]> progress = new ArrayList<>();
        TransferManager tm = new TransferManager();
        TransferManager.UploadResult res = tm.uploadFile(
                conn, 7L, localFile, "/docs/upload.bin", true,
                (sent, total) -> progress.add(new long[]{sent, total}));

        serverDone.get(5, TimeUnit.SECONDS);
        assertTrue(res.ok());
        assertTrue(res.overwritten());
        assertEquals("/docs/upload.bin", res.remotePath());
        assertEquals(2500L, res.size());
        assertEquals(expectedSha, res.sha256());
        assertEquals(3, res.chunksSent());
        assertArrayEquals(content, assembled.toByteArray());
        assertEquals(3, progress.size());
        assertArrayEquals(new long[]{2500L, 2500L}, progress.get(2));
    }

    @Test
    void uploadFileEnforcesClientMaxUploadBytesFromHello() throws Exception {
        Path localFile = tempDir.resolve("too-big.bin");
        Files.write(localFile, deterministicBytes(2048));

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub(1024L, (in, out) -> {
            // Client must reject locally before sending FILE_UPLOAD_INIT.
            assertEquals(-1, in.read());
        }, serverDone);

        TransferManager.UploadResult res = new TransferManager().uploadFile(
                conn, 1L, localFile, "/too-big.bin", false, null);
        assertFalse(res.ok());
        assertEquals("FILE_TOO_LARGE", res.errorCode());
        assertEquals(0, res.chunksSent());
        conn.close();
        serverDone.get(5, TimeUnit.SECONDS);
    }

    @Test
    void uploadFileThrowsOnMissingOrNonRegularLocalFile() {
        TransferManager tm = new TransferManager();
        ServerConnection conn = new ServerConnection();
        assertThrows(IOException.class,
                () -> tm.uploadFile(conn, 1L, tempDir.resolve("missing.bin"), "/missing.bin", false, null));
        assertThrows(IOException.class,
                () -> tm.uploadFile(conn, 1L, tempDir, "/dir", false, null));
    }

    @Test
    void uploadFileReturnsErrorWhenInitRejected() throws Exception {
        Path localFile = tempDir.resolve("denied.bin");
        Files.write(localFile, deterministicBytes(128));

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            LtvCodec.writeFrame(out, JsonCodec.toFrame(
                    Envelope.error(initReq.reqId(), "FORBIDDEN_NOT_ADMIN", "Overwrite requires admin")));
        }, serverDone);

        TransferManager.UploadResult res = new TransferManager().uploadFile(
                conn, 3L, localFile, "/denied.bin", true, null);

        serverDone.get(5, TimeUnit.SECONDS);
        assertFalse(res.ok());
        assertEquals("FORBIDDEN_NOT_ADMIN", res.errorCode());
        assertEquals("Overwrite requires admin", res.errorMessage());
        assertEquals(0, res.chunksSent());
    }

    @Test
    void uploadFileAbortsImmediatelyOnTransferFailedEvent() throws Exception {
        Path localFile = tempDir.resolve("fail-mid.bin");
        Files.write(localFile, deterministicBytes(1024));
        UUID transferId = UUID.fromString("77777777-7777-7777-7777-777777777777");

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        CountDownLatch allowClose = new CountDownLatch(1);
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("chunkSize", 512);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(initReq.reqId(), initOk)));

            // Read first chunk, then push TRANSFER_FAILED without waiting for/replying to FINISH.
            LtvFrame firstChunk = LtvCodec.readFrame(in);
            assertTrue(firstChunk.isBinaryChunk());
            ObjectNode failPayload = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("direction", "UPLOAD")
                    .put("code", "TRANSFER_TIMEOUT")
                    .put("message", "Upload watchdog expired");
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.event("TRANSFER_FAILED", failPayload)));
            assertTrue(allowClose.await(5, TimeUnit.SECONDS));
        }, serverDone);

        TransferManager.UploadResult res;
        try {
            res = new TransferManager().uploadFile(
                    conn, 1L, localFile, "/fail-mid.bin", false, null);
        } finally {
            allowClose.countDown();
        }

        serverDone.get(5, TimeUnit.SECONDS);
        assertFalse(res.ok());
        assertEquals("TRANSFER_TIMEOUT", res.errorCode());
        assertEquals("Upload watchdog expired", res.errorMessage());
    }

    @Test
    void uploadFileReportsServerFinishErrorAndThrowsOnMidTransferDisconnect() throws Exception {
        Path localFile = tempDir.resolve("mid.bin");
        Files.write(localFile, deterministicBytes(1200));
        UUID transferId = UUID.randomUUID();

        CompletableFuture<Void> serverDone1 = new CompletableFuture<>();
        ServerConnection conn1 = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("chunkSize", 512);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(initReq.reqId(), initOk)));

            Envelope finishReq;
            while (true) {
                LtvFrame frame = LtvCodec.readFrame(in);
                if (frame.isJson()) {
                    finishReq = JsonCodec.fromFrame(frame);
                    break;
                }
            }
            LtvCodec.writeFrame(out, JsonCodec.toFrame(
                    Envelope.error(finishReq.reqId(), "HASH_MISMATCH", "Corrupt staging")));
        }, serverDone1);

        TransferManager.UploadResult finishErr = new TransferManager().uploadFile(
                conn1, 1L, localFile, "/mid.bin", false, null);
        serverDone1.get(5, TimeUnit.SECONDS);
        assertFalse(finishErr.ok());
        assertEquals("HASH_MISMATCH", finishErr.errorCode());
        assertEquals(3, finishErr.chunksSent());

        CompletableFuture<Void> serverDone2 = new CompletableFuture<>();
        ServerConnection conn2 = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", UUID.randomUUID().toString())
                    .put("chunkSize", 512);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(initReq.reqId(), initOk)));
            // Read first chunk, then drop connection abruptly before finish.
            LtvCodec.readFrame(in);
        }, serverDone2);

        assertThrows(IOException.class,
                () -> new TransferManager().uploadFile(conn2, 1L, localFile, "/drop.bin", false, null));
        serverDone2.get(5, TimeUnit.SECONDS);
    }

    @Test
    void downloadFileFreshMultiChunkVerifiesContentAndSha256() throws Exception {
        byte[] content = deterministicBytes(2500);
        String expectedSha = sha256Hex(content);
        UUID transferId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        Path destFile = tempDir.resolve("fresh.bin");

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals("FILE_DOWNLOAD_INIT", initReq.cmd());
            assertEquals("/fresh.bin", initReq.payload().path("path").asText());
            assertTrue(initReq.payload().path("filePath").isMissingNode());
            assertEquals(0L, initReq.payload().path("offset").asLong());

            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("fileSize", content.length)
                    .put("sha256", expectedSha)
                    .put("offset", 0L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(initReq.reqId(), initOk)));
            sendChunks(out, transferId, content, 0, 1000);
        }, serverDone);

        List<long[]> progress = new ArrayList<>();
        TransferManager.DownloadResult res = new TransferManager().downloadFile(
                conn, 5L, "/fresh.bin", destFile, true, (rx, total) -> progress.add(new long[]{rx, total}));

        serverDone.get(5, TimeUnit.SECONDS);
        assertTrue(res.ok());
        assertEquals(0L, res.resumedFromOffset());
        assertEquals(3, res.chunksReceived());
        assertEquals(2500L, res.size());
        assertEquals(expectedSha, res.sha256());
        assertArrayEquals(content, Files.readAllBytes(destFile));
        assertFalse(Files.exists(tempDir.resolve("fresh.bin.part")));
        assertArrayEquals(new long[]{2500L, 2500L}, progress.get(progress.size() - 1));
    }

    @Test
    void downloadFileResumesFromValidPartOffset() throws Exception {
        byte[] content = deterministicBytes(2500);
        String expectedSha = sha256Hex(content);
        UUID transferId = UUID.fromString("33333333-3333-3333-3333-333333333333");
        Path destFile = tempDir.resolve("resume.bin");
        Path partFile = tempDir.resolve("resume.bin.part");
        Files.write(partFile, Arrays.copyOfRange(content, 0, 1000));

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals("FILE_DOWNLOAD_INIT", initReq.cmd());
            assertEquals("/resume.bin", initReq.payload().path("path").asText());
            assertEquals(1000L, initReq.payload().path("offset").asLong());

            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("fileSize", content.length)
                    .put("sha256", expectedSha)
                    .put("offset", 1000L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(initReq.reqId(), initOk)));
            sendChunks(out, transferId, content, 1000, 1000);
        }, serverDone);

        TransferManager.DownloadResult res = new TransferManager().downloadFile(
                conn, 5L, "/resume.bin", destFile, true, null);

        serverDone.get(5, TimeUnit.SECONDS);
        assertTrue(res.ok());
        assertEquals(1000L, res.resumedFromOffset());
        assertEquals(2, res.chunksReceived());
        assertArrayEquals(content, Files.readAllBytes(destFile));
        assertFalse(Files.exists(partFile));
    }

    @Test
    void downloadFileRecoversFromOversizedStalePartOnInvalidOffset() throws Exception {
        byte[] content = deterministicBytes(2500);
        String expectedSha = sha256Hex(content);
        UUID transferId = UUID.fromString("44444444-4444-4444-4444-444444444444");
        Path destFile = tempDir.resolve("stale.bin");
        Path partFile = tempDir.resolve("stale.bin.part");
        Files.write(partFile, deterministicBytes(4000));

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope firstReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals(4000L, firstReq.payload().path("offset").asLong());
            LtvCodec.writeFrame(out, JsonCodec.toFrame(
                    Envelope.error(firstReq.reqId(), "INVALID_OFFSET", "Offset exceeds file size")));

            Envelope retryReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals(0L, retryReq.payload().path("offset").asLong());
            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("fileSize", content.length)
                    .put("sha256", expectedSha)
                    .put("offset", 0L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(retryReq.reqId(), initOk)));
            sendChunks(out, transferId, content, 0, 1024);
        }, serverDone);

        TransferManager.DownloadResult res = new TransferManager().downloadFile(
                conn, 5L, "/stale.bin", destFile, true, null);

        serverDone.get(5, TimeUnit.SECONDS);
        assertTrue(res.ok());
        assertEquals(0L, res.resumedFromOffset());
        assertArrayEquals(content, Files.readAllBytes(destFile));
        assertFalse(Files.exists(partFile));
    }

    @Test
    void downloadFileRecoversFromCorruptedPartOnHashMismatchWithoutCorruptingTarget() throws Exception {
        byte[] content = deterministicBytes(2500);
        String expectedSha = sha256Hex(content);
        UUID transferId1 = UUID.fromString("55555555-5555-5555-5555-555555555555");
        UUID transferId2 = UUID.fromString("66666666-6666-6666-6666-666666666666");
        Path destFile = tempDir.resolve("corrupt-resume.bin");
        Path partFile = tempDir.resolve("corrupt-resume.bin.part");

        byte[] badPrefix = new byte[1000];
        Arrays.fill(badPrefix, (byte) 0xFF);
        Files.write(partFile, badPrefix);

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope firstReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals(1000L, firstReq.payload().path("offset").asLong());
            ObjectNode initOk1 = JsonCodec.newObject()
                    .put("transferId", transferId1.toString())
                    .put("fileSize", content.length)
                    .put("sha256", expectedSha)
                    .put("offset", 1000L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(firstReq.reqId(), initOk1)));
            sendChunks(out, transferId1, content, 1000, 1000);

            Envelope retryReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals(0L, retryReq.payload().path("offset").asLong());
            ObjectNode initOk2 = JsonCodec.newObject()
                    .put("transferId", transferId2.toString())
                    .put("fileSize", content.length)
                    .put("sha256", expectedSha)
                    .put("offset", 0L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(retryReq.reqId(), initOk2)));
            sendChunks(out, transferId2, content, 0, 1000);
        }, serverDone);

        TransferManager.DownloadResult res = new TransferManager().downloadFile(
                conn, 5L, "/corrupt-resume.bin", destFile, true, null);

        serverDone.get(5, TimeUnit.SECONDS);
        assertTrue(res.ok());
        assertEquals(0L, res.resumedFromOffset());
        assertArrayEquals(content, Files.readAllBytes(destFile));
        assertFalse(Files.exists(partFile));

        Path freshFailDest = tempDir.resolve("fresh-corrupt.bin");
        CompletableFuture<Void> serverDone2 = new CompletableFuture<>();
        ServerConnection conn2 = connectToStub((in, out) -> {
            Envelope req = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            UUID tid = UUID.randomUUID();
            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", tid.toString())
                    .put("fileSize", 100L)
                    .put("sha256", expectedSha)
                    .put("offset", 0L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), initOk)));
            sendChunks(out, tid, new byte[100], 0, 100);
        }, serverDone2);

        TransferManager.DownloadResult mismatch = new TransferManager().downloadFile(
                conn2, 5L, "/fresh-corrupt.bin", freshFailDest, false, null);
        serverDone2.get(5, TimeUnit.SECONDS);
        assertFalse(mismatch.ok());
        assertEquals("HASH_MISMATCH", mismatch.errorCode());
        assertFalse(Files.exists(freshFailDest));
        assertFalse(Files.exists(tempDir.resolve("fresh-corrupt.bin.part")));
    }

    @Test
    void downloadFileReturnsLockConflictError() throws Exception {
        Path destFile = tempDir.resolve("locked.bin");
        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope req = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            LtvCodec.writeFrame(out, JsonCodec.toFrame(
                    Envelope.error(req.reqId(), "LOCK_CONFLICT", "File is locked by upload")));
        }, serverDone);

        TransferManager.DownloadResult res = new TransferManager().downloadFile(
                conn, 5L, "/locked.bin", destFile, true, null);

        serverDone.get(5, TimeUnit.SECONDS);
        assertFalse(res.ok());
        assertEquals("LOCK_CONFLICT", res.errorCode());
        assertEquals("File is locked by upload", res.errorMessage());
        assertFalse(Files.exists(destFile));
    }

    @Test
    void downloadFileFailsFastOnTransferFailedEvent() throws Exception {
        byte[] content = deterministicBytes(3000);
        String expectedSha = sha256Hex(content);
        UUID transferId = UUID.fromString("88888888-8888-8888-8888-888888888888");
        Path destFile = tempDir.resolve("mid-fail.bin");

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope req = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("fileSize", content.length)
                    .put("sha256", expectedSha)
                    .put("offset", 0L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), initOk)));
            // Send first 1000 bytes, then push TRANSFER_FAILED.
            LtvCodec.writeFrame(out, LtvFrame.binaryChunk(transferId, 0L, content, 0, 1000));
            ObjectNode failPayload = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("direction", "DOWNLOAD")
                    .put("code", "INTERNAL_ERROR")
                    .put("message", "Storage I/O failure");
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.event("TRANSFER_FAILED", failPayload)));
        }, serverDone);

        TransferManager.DownloadResult res = new TransferManager().downloadFile(
                conn, 5L, "/mid-fail.bin", destFile, true, null);

        serverDone.get(5, TimeUnit.SECONDS);
        assertFalse(res.ok());
        assertEquals("INTERNAL_ERROR", res.errorCode());
        assertEquals("Storage I/O failure", res.errorMessage());
        assertFalse(Files.exists(destFile));
    }

    @Test
    void abortDownloadSendsFileDownloadAbortAndUnblocksActiveDownload() throws Exception {
        byte[] content = deterministicBytes(4096);
        String expectedSha = sha256Hex(content);
        UUID transferId = UUID.fromString("99999999-9999-9999-9999-999999999999");
        Path destFile = tempDir.resolve("aborted.bin");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch allowClose = new CountDownLatch(1);

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        ServerConnection conn = connectToStub((in, out) -> {
            Envelope initReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals("FILE_DOWNLOAD_INIT", initReq.cmd());
            ObjectNode initOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("fileSize", content.length)
                    .put("sha256", expectedSha)
                    .put("offset", 0L);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(initReq.reqId(), initOk)));
            LtvCodec.writeFrame(out, LtvFrame.binaryChunk(transferId, 0L, content, 0, 1024));

            Envelope abortReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            assertEquals("FILE_DOWNLOAD_ABORT", abortReq.cmd());
            assertEquals(transferId.toString(), abortReq.payload().path("transferId").asText());
            ObjectNode abortOk = JsonCodec.newObject()
                    .put("transferId", transferId.toString())
                    .put("aborted", true);
            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(abortReq.reqId(), abortOk)));
            assertTrue(allowClose.await(5, TimeUnit.SECONDS));
        }, serverDone);

        TransferManager tm = new TransferManager();
        CompletableFuture<TransferManager.DownloadResult> dlFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return tm.downloadFile(conn, 5L, "/aborted.bin", destFile, true, null,
                        tid -> started.countDown());
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });

        assertTrue(started.await(5, TimeUnit.SECONDS));
        Envelope abortResp = tm.abortDownload(conn, transferId);
        assertTrue(abortResp.isOk());
        assertTrue(abortResp.payload().path("aborted").asBoolean());

        TransferManager.DownloadResult dlRes = dlFuture.get(5, TimeUnit.SECONDS);
        allowClose.countDown();
        serverDone.get(5, TimeUnit.SECONDS);
        assertFalse(dlRes.ok());
        assertEquals("TRANSFER_ABORTED", dlRes.errorCode());
        assertFalse(Files.exists(destFile));
    }
}
