package com.fileshare.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.storage.DownloadStreamer;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Pure-Java verification suite for Slice 5 (UC6: FILE_DOWNLOAD_INIT, Type 0x01 streaming,
 * offset resume, concurrent shared ReadLock downloads, LOCK_CONFLICT arbitration, and RBAC).
 */
public final class Slice5VerificationRunner {

    private Slice5VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path tempStorage = Files.createTempDirectory("slice5-verify-");
        try {
            runStandardSuite(tempStorage);
            runThrottledConflictTest(tempStorage);
            System.out.println("=== ALL 6 SLICE 5 TESTS PASSED ===");
        } finally {
            WireLogger.resetSink();
            deleteRecursively(tempStorage);
        }
    }

    private static void runStandardSuite(Path storageDir) throws Exception {
        UserStore userStore = new UserStore(storageDir);
        GroupStore groupStore = new GroupStore(storageDir, userStore);
        FileMetadataStore fileStore = new FileMetadataStore(storageDir, groupStore);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, groupStore, fileStore, lockManager);
        DownloadStreamer downloadStreamer = new DownloadStreamer(fileStore, lockManager, uploadManager);
        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter(
                userStore, groupStore, fileStore, lockManager, uploadManager, downloadStreamer);

        try (TcpServer server = new TcpServer(0, registry, router)) {
            server.start();
            int port = server.actualPort();
            System.out.println("=== Running Slice 5 Verification on port " + port + " ===");

            try (Socket alice = connectAndLogin(port, "alice", "pass1234", "Alice Admin");
                 Socket bob = connectAndLogin(port, "bob", "pass1234", "Bob Member");
                 Socket charlie = connectAndLogin(port, "charlie", "pass1234", "Charlie Outsider")) {

                long groupId = setupGroupWithBob(alice, bob);
                byte[] sampleData = new byte[100_000];
                new Random(77L).nextBytes(sampleData);
                uploadFile(alice, bob, groupId, "/big.bin", sampleData);
                uploadFile(alice, bob, groupId, "/zero.txt", new byte[0]);

                testFullAndZeroByteDownload(bob, groupId, sampleData);
                testConcurrentDownloadsSharedReadLock(port, groupId, sampleData);
                testResumeFromOffsetAndBoundaryChecks(bob, groupId, sampleData);
                testRbacAndErrorGuards(charlie, bob, groupId);
            }
        }
    }

    private static void runThrottledConflictTest(Path storageDir) throws Exception {
        UserStore userStore = new UserStore(storageDir);
        GroupStore groupStore = new GroupStore(storageDir, userStore);
        FileMetadataStore fileStore = new FileMetadataStore(storageDir, groupStore);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, groupStore, fileStore, lockManager);
        // 80ms delay between chunks keeps ReadLock held long enough for deterministic conflict testing
        DownloadStreamer throttled = new DownloadStreamer(fileStore, lockManager, uploadManager, 80L);
        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter(
                userStore, groupStore, fileStore, lockManager, uploadManager, throttled);

        try (TcpServer server = new TcpServer(0, registry, router)) {
            server.start();
            int port = server.actualPort();
            try (Socket alice = loginOnly(port, "alice", "pass1234");
                 Socket bob = loginOnly(port, "bob", "pass1234")) {

                // Start 100 KB download on Bob (4 chunks * 80ms ~= 240ms+)
                LtvCodec.writeFrame(bob.getOutputStream(), JsonCodec.toFrame(Envelope.request(
                        "b-dl-slow", "FILE_DOWNLOAD_INIT",
                        JsonCodec.newObject().put("groupId", 1L).put("filePath", "/big.bin").put("offset", 0L))));

                Envelope initResp = readFrameAsEnvelope(bob);
                assertTrue(initResp.isOk(), "Throttled download init ok");
                long fileSize = initResp.payload().get("fileSize").asLong();

                // Read only the first chunk so Bob's download is actively mid-stream holding ReadLock
                LtvFrame firstChunk = LtvCodec.readFrame(bob.getInputStream());
                assertTrue(firstChunk != null && firstChunk.isBinaryChunk(), "First download chunk arrived");

                // Admin Alice attempts write operation (DIR_CREATE -> WriteLock) during active download
                Envelope conflict = sendRequest(alice, "a-conf", "DIR_CREATE", JsonCodec.newObject()
                        .put("groupId", 1L).put("parentPath", "/").put("dirName", "during_dl"));
                assertTrue(!conflict.isOk(), "Write during active download must fail");
                assertEquals("LOCK_CONFLICT", conflict.error().code(), "Expected LOCK_CONFLICT");

                // Drain remaining chunks until EOF of transfer
                long received = firstChunk.chunkLen();
                while (received < fileSize) {
                    LtvFrame next = LtvCodec.readFrame(bob.getInputStream());
                    assertTrue(next != null && next.isBinaryChunk(), "Remaining chunk arrived");
                    received += next.chunkLen();
                }

                // Wait briefly for server ReadLock release right after final sendFrame, then retry write
                boolean succeeded = false;
                for (int i = 0; i < 20; i++) {
                    Envelope retry = sendRequest(alice, "a-retry-" + i, "DIR_CREATE", JsonCodec.newObject()
                            .put("groupId", 1L).put("parentPath", "/").put("dirName", "after_dl"));
                    if (retry.isOk()) {
                        succeeded = true;
                        break;
                    }
                    Thread.sleep(20);
                }
                assertTrue(succeeded, "DIR_CREATE must succeed after download ReadLock releases");
            }
        }
        System.out.println("[PASS] Test 3: Active download ReadLock triggers LOCK_CONFLICT, then releases cleanly");
    }

    private static void testFullAndZeroByteDownload(Socket bob, long groupId, byte[] expected) throws Exception {
        byte[] downloaded = downloadFromOffset(bob, "b-dl1", groupId, "/big.bin", 0L);
        assertTrue(Arrays.equals(expected, downloaded), "100KB downloaded bytes match original");

        byte[] empty = downloadFromOffset(bob, "b-dl0", groupId, "/zero.txt", 0L);
        assertEquals(0, empty.length, "0-byte download returns 0 bytes");
        System.out.println("[PASS] Test 1: Full 100KB & 0-byte downloads match byte-for-byte");
    }

    private static void testConcurrentDownloadsSharedReadLock(int port, long groupId, byte[] expected)
            throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(2);
             Socket c1 = loginOnly(port, "alice", "pass1234");
             Socket c2 = loginOnly(port, "bob", "pass1234")) {
            Callable<byte[]> task1 = () -> downloadFromOffset(c1, "c1-dl", groupId, "/big.bin", 0L);
            Callable<byte[]> task2 = () -> downloadFromOffset(c2, "c2-dl", groupId, "/big.bin", 0L);
            Future<byte[]> f1 = pool.submit(task1);
            Future<byte[]> f2 = pool.submit(task2);
            assertTrue(Arrays.equals(expected, f1.get()), "Concurrent download 1 matches");
            assertTrue(Arrays.equals(expected, f2.get()), "Concurrent download 2 matches");
        }
        System.out.println("[PASS] Test 2: Concurrent downloads succeed via shared ReadLock");
    }

    private static void testResumeFromOffsetAndBoundaryChecks(Socket bob, long groupId, byte[] expected)
            throws Exception {
        int resumeOffset = 40_000;
        byte[] tail = downloadFromOffset(bob, "b-res", groupId, "/big.bin", resumeOffset);
        assertEquals(expected.length - resumeOffset, tail.length, "Resumed byte count");

        byte[] combined = new byte[expected.length];
        System.arraycopy(expected, 0, combined, 0, resumeOffset);
        System.arraycopy(tail, 0, combined, resumeOffset, tail.length);
        assertTrue(Arrays.equals(expected, combined), "Resumed assembly matches full file");

        // offset == fileSize returns 0 chunks cleanly
        byte[] atEof = downloadFromOffset(bob, "b-eof", groupId, "/big.bin", expected.length);
        assertEquals(0, atEof.length, "offset == fileSize streams 0 chunks");

        // offset > fileSize rejected with INVALID_OFFSET
        Envelope badOffset = sendRequest(bob, "b-bad-off", "FILE_DOWNLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("filePath", "/big.bin").put("offset", expected.length + 1L));
        assertTrue(!badOffset.isOk(), "offset > fileSize rejected");
        assertEquals("INVALID_OFFSET", badOffset.error().code(), "Expected INVALID_OFFSET");

        System.out.println("[PASS] Test 4: Offset resume, EOF offset, & INVALID_OFFSET boundary checks");
    }

    private static void testRbacAndErrorGuards(Socket charlie, Socket bob, long groupId) throws IOException {
        Envelope nonMember = sendRequest(charlie, "c-dl", "FILE_DOWNLOAD_INIT",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/big.bin"));
        assertEquals("FORBIDDEN_NOT_MEMBER", nonMember.error().code(), "Non-member download blocked");

        Envelope missing = sendRequest(bob, "b-miss", "FILE_DOWNLOAD_INIT",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/nope.bin"));
        assertEquals("NOT_FOUND", missing.error().code(), "Missing file returns NOT_FOUND");

        Envelope rootDir = sendRequest(bob, "b-dir", "FILE_DOWNLOAD_INIT",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/"));
        assertEquals("BAD_REQUEST", rootDir.error().code(), "Directory returns BAD_REQUEST");

        System.out.println("[PASS] Test 5: Download RBAC (FORBIDDEN_NOT_MEMBER), NOT_FOUND, & BAD_REQUEST");
    }

    private static byte[] downloadFromOffset(Socket s, String reqId, long groupId, String filePath, long offset)
            throws IOException {
        Envelope init = sendRequest(s, reqId, "FILE_DOWNLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("filePath", filePath).put("offset", offset));
        assertTrue(init.isOk(), "FILE_DOWNLOAD_INIT ok for " + filePath);
        UUID transferId = UUID.fromString(init.payload().get("transferId").asText());
        long fileSize = init.payload().get("fileSize").asLong();
        assertEquals(offset, init.payload().get("offset").asLong(), "Echoed offset");

        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.max(0L, fileSize - offset));
        long cursor = offset;
        while (cursor < fileSize) {
            LtvFrame chunk = LtvCodec.readFrame(s.getInputStream());
            assertTrue(chunk != null && chunk.isBinaryChunk(), "Expected Type 0x01 download chunk");
            assertEquals(transferId, chunk.transferId(), "Transfer UUID matches");
            assertEquals(cursor, chunk.offset(), "Chunk offset matches cursor");
            byte[] bytes = chunk.chunkBytesCopy();
            out.write(bytes);
            cursor += bytes.length;
        }
        return out.toByteArray();
    }

    private static long setupGroupWithBob(Socket alice, Socket bob) throws IOException {
        long groupId = sendRequest(alice, "a-g1", "GROUP_CREATE",
                JsonCodec.newObject().put("groupName", "DownloadsTeam").put("description", "Shared"))
                .payload().get("groupId").asLong();
        long reqId = sendRequest(bob, "b-j1", "GROUP_JOIN_REQ",
                JsonCodec.newObject().put("groupId", groupId).put("message", "Hi"))
                .payload().get("joinRequestId").asLong();
        assertEquals("JOIN_REQUESTED", readFrameAsEnvelope(alice).event(), "Admin JOIN_REQUESTED");
        sendRequest(alice, "a-r1", "GROUP_JOIN_REVIEW",
                JsonCodec.newObject().put("joinRequestId", reqId).put("decision", "ACCEPT"));
        assertEquals("JOIN_ACCEPTED", readFrameAsEnvelope(bob).event(), "Bob JOIN_ACCEPTED");
        return groupId;
    }

    private static void uploadFile(Socket uploader, Socket peer, long groupId, String path, byte[] data)
            throws Exception {
        Envelope init = sendRequest(uploader, "up-i-" + path, "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", path).put("fileSize", data.length));
        UUID tid = UUID.fromString(init.payload().get("transferId").asText());
        int offset = 0;
        while (offset < data.length) {
            int len = Math.min(32_768, data.length - offset);
            LtvCodec.writeFrame(uploader.getOutputStream(), LtvFrame.binaryChunk(tid, offset, data, offset, len));
            offset += len;
        }
        Envelope fin = sendRequest(uploader, "up-f-" + path, "FILE_UPLOAD_FINISH", JsonCodec.newObject()
                .put("transferId", tid.toString()).put("sha256", sha256Hex(data)));
        assertTrue(fin.isOk(), "Upload finished for " + path);
        assertEquals("GROUP_FILE_ADDED", readFrameAsEnvelope(peer).event(), "Peer notified");
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static Socket connectAndLogin(int port, String username, String password, String fullName)
            throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(5000);
        assertTrue(sendRequest(s, "reg-" + username, "AUTH_REGISTER", JsonCodec.newObject()
                .put("username", username).put("password", password).put("fullName", fullName)).isOk(),
                "Register " + username);
        assertTrue(sendRequest(s, "log-" + username, "AUTH_LOGIN", JsonCodec.newObject()
                .put("username", username).put("password", password)).isOk(),
                "Login " + username);
        return s;
    }

    private static Socket loginOnly(int port, String username, String password) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(5000);
        assertTrue(sendRequest(s, "log-" + username, "AUTH_LOGIN", JsonCodec.newObject()
                .put("username", username).put("password", password)).isOk(),
                "Login " + username);
        return s;
    }

    private static Envelope sendRequest(Socket s, String reqId, String cmd, ObjectNode payload) throws IOException {
        LtvCodec.writeFrame(s.getOutputStream(), JsonCodec.toFrame(Envelope.request(reqId, cmd, payload)));
        return readFrameAsEnvelope(s);
    }

    private static Envelope readFrameAsEnvelope(Socket s) throws IOException {
        LtvFrame frame = LtvCodec.readFrame(s.getInputStream());
        assertTrue(frame != null, "Expected LTV frame");
        return JsonCodec.fromFrame(frame);
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " -> expected=" + expected + ", actual=" + actual);
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
