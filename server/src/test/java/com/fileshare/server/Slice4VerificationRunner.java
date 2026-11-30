package com.fileshare.server;

import com.fasterxml.jackson.databind.JsonNode;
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
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;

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
import java.util.stream.Stream;

/**
 * Pure-Java verification suite for Slice 4 (UC5: FILE_UPLOAD_INIT, Type 0x01 streaming chunks,
 * FILE_UPLOAD_FINISH with final SHA-256 verification, FILE_UPLOAD_ABORT, atomic commit,
 * GROUP_FILE_ADDED push event, and disconnect rollback).
 */
public final class Slice4VerificationRunner {

    private Slice4VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path tempStorage = Files.createTempDirectory("slice4-verify-");
        try {
            runSuite(tempStorage);
            System.out.println("=== ALL 6 SLICE 4 TESTS PASSED ===");
        } finally {
            WireLogger.resetSink();
            deleteRecursively(tempStorage);
        }
    }

    private static void runSuite(Path storageDir) throws Exception {
        UserStore userStore = new UserStore(storageDir);
        GroupStore groupStore = new GroupStore(storageDir, userStore);
        FileMetadataStore fileStore = new FileMetadataStore(storageDir, groupStore);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, groupStore, fileStore, lockManager);
        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter(userStore, groupStore, fileStore, lockManager, uploadManager);

        try (TcpServer server = new TcpServer(0, registry, router)) {
            server.start();
            int port = server.actualPort();
            System.out.println("=== Running Slice 4 Verification on port " + port + " ===");

            try (Socket alice = connectAndLogin(port, "alice", "pass1234", "Alice Admin");
                 Socket bob = connectAndLogin(port, "bob", "pass1234", "Bob Member");
                 Socket charlie = connectAndLogin(port, "charlie", "pass1234", "Charlie Outsider")) {

                long groupId = setupGroupWithBob(alice, bob);
                testMultiChunkAndEmptyFileUpload(alice, bob, groupId, storageDir);
                testNoOverwriteAndSingleActiveTransfer(bob, groupId);
                testHashAndSizeMismatchCleanup(bob, groupId, uploadManager.tmpDir());
                testInvalidOffsetAndAbortCleanup(bob, groupId, uploadManager.tmpDir());
                testDisconnectRollsBackStagingFile(port, groupId, uploadManager.tmpDir());
                testNonMemberAndLockConflictOnFinish(bob, charlie, groupId, lockManager, uploadManager.tmpDir());
            }
        }
    }

    private static long setupGroupWithBob(Socket alice, Socket bob) throws IOException {
        long groupId = sendRequest(alice, "a-g1", "GROUP_CREATE",
                JsonCodec.newObject().put("groupName", "UploadsTeam").put("description", "Binaries"))
                .payload().get("groupId").asLong();

        long reqId = sendRequest(bob, "b-j1", "GROUP_JOIN_REQ",
                JsonCodec.newObject().put("groupId", groupId).put("message", "Join"))
                .payload().get("joinRequestId").asLong();
        assertEquals("JOIN_REQUESTED", readFrameAsEnvelope(alice).event(), "Admin JOIN_REQUESTED");

        sendRequest(alice, "a-r1", "GROUP_JOIN_REVIEW",
                JsonCodec.newObject().put("joinRequestId", reqId).put("decision", "ACCEPT"));
        assertEquals("JOIN_ACCEPTED", readFrameAsEnvelope(bob).event(), "Bob JOIN_ACCEPTED");
        return groupId;
    }

    private static void testMultiChunkAndEmptyFileUpload(Socket alice, Socket bob, long groupId, Path storageDir)
            throws Exception {
        byte[] data = new byte[100_000];
        new Random(42L).nextBytes(data);
        String expectedSha = sha256Hex(data);

        Envelope init = sendRequest(bob, "b-u1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/bundle.bin").put("fileSize", data.length));
        assertTrue(init.isOk(), "FILE_UPLOAD_INIT ok");
        assertEquals(32_768, init.payload().get("chunkSize").asInt(), "Chunk size 32 KiB");
        assertEquals(0L, init.payload().get("nextOffset").asLong(), "nextOffset=0");
        UUID transferId = UUID.fromString(init.payload().get("transferId").asText());

        int offset = 0;
        while (offset < data.length) {
            int len = Math.min(32_768, data.length - offset);
            LtvCodec.writeFrame(bob.getOutputStream(), LtvFrame.binaryChunk(transferId, offset, data, offset, len));
            offset += len;
        }

        Envelope finish = sendRequest(bob, "b-u2", "FILE_UPLOAD_FINISH", JsonCodec.newObject()
                .put("transferId", transferId.toString()).put("sha256", expectedSha));
        assertTrue(finish.isOk(), "FILE_UPLOAD_FINISH ok");
        assertEquals("/bundle.bin", finish.payload().get("path").asText(), "Committed path");
        assertEquals((long) data.length, finish.payload().get("size").asLong(), "Committed size");
        assertEquals(expectedSha, finish.payload().get("sha256").asText(), "Committed sha256");

        // Verify Alice received GROUP_FILE_ADDED push event
        Envelope ev = readFrameAsEnvelope(alice);
        assertEquals(Envelope.KIND_EVENT, ev.kind(), "Expected EVENT");
        assertEquals("GROUP_FILE_ADDED", ev.event(), "Expected GROUP_FILE_ADDED");
        assertEquals("/bundle.bin", ev.payload().get("path").asText(), "Event path");
        assertEquals("bob", ev.payload().get("byUser").asText(), "Event byUser");

        // Verify bytes on disk and FILE_INFO + DIR_LIST
        Path diskFile = storageDir.resolve("groups").resolve(Long.toString(groupId)).resolve("bundle.bin");
        assertTrue(Arrays.equals(data, Files.readAllBytes(diskFile)), "Disk bytes match original exactly");

        Envelope info = sendRequest(alice, "a-fi1", "FILE_INFO",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/bundle.bin"));
        assertEquals(expectedSha, info.payload().get("sha256").asText(), "FILE_INFO sha256");
        assertEquals("bob", info.payload().get("author").asText(), "FILE_INFO author");

        // Zero-byte file upload (0 Type 0x01 chunks)
        String emptySha = sha256Hex(new byte[0]);
        Envelope initZero = sendRequest(alice, "a-u0", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/empty.txt").put("fileSize", 0));
        assertTrue(initZero.isOk(), "0-byte init ok");
        Envelope finishZero = sendRequest(alice, "a-u0f", "FILE_UPLOAD_FINISH", JsonCodec.newObject()
                .put("transferId", initZero.payload().get("transferId").asText()).put("sha256", emptySha));
        assertTrue(finishZero.isOk(), "0-byte finish ok");
        assertEquals("GROUP_FILE_ADDED", readFrameAsEnvelope(bob).event(), "Bob notified of empty.txt");

        System.out.println("[PASS] Test 1: Multi-chunk (100KB) & 0-byte upload commit, SHA-256 & GROUP_FILE_ADDED");
    }

    private static void testNoOverwriteAndSingleActiveTransfer(Socket bob, long groupId) throws IOException {
        Envelope overwrite = sendRequest(bob, "b-ov", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/bundle.bin").put("fileSize", 10));
        assertTrue(!overwrite.isOk(), "Overwrite rejected");
        assertEquals("ALREADY_EXISTS", overwrite.error().code(), "Expected ALREADY_EXISTS");

        Envelope first = sendRequest(bob, "b-tr1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/one.bin").put("fileSize", 10));
        assertTrue(first.isOk(), "First transfer starts");
        String firstId = first.payload().get("transferId").asText();

        Envelope second = sendRequest(bob, "b-tr2", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/two.bin").put("fileSize", 10));
        assertTrue(!second.isOk(), "Second concurrent transfer rejected");
        assertEquals("TRANSFER_IN_PROGRESS", second.error().code(), "Expected TRANSFER_IN_PROGRESS");

        assertTrue(sendRequest(bob, "b-ab", "FILE_UPLOAD_ABORT",
                JsonCodec.newObject().put("transferId", firstId)).isOk(), "Abort cleans up first transfer");
        System.out.println("[PASS] Test 2: No overwrite (ALREADY_EXISTS) & 1 active transfer per connection");
    }

    private static void testHashAndSizeMismatchCleanup(Socket bob, long groupId, Path tmpDir) throws Exception {
        byte[] payload = "integrity check data".getBytes();

        // Case A: HASH_MISMATCH
        Envelope initA = sendRequest(bob, "b-hm1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/badhash.txt").put("fileSize", payload.length));
        UUID idA = UUID.fromString(initA.payload().get("transferId").asText());
        LtvCodec.writeFrame(bob.getOutputStream(), LtvFrame.binaryChunk(idA, 0L, payload));

        Envelope finA = sendRequest(bob, "b-hm2", "FILE_UPLOAD_FINISH", JsonCodec.newObject()
                .put("transferId", idA.toString()).put("sha256", "0".repeat(64)));
        assertTrue(!finA.isOk(), "Bad hash rejected");
        assertEquals("HASH_MISMATCH", finA.error().code(), "Expected HASH_MISMATCH");
        assertTrue(isDirEmpty(tmpDir), ".tmp cleaned after HASH_MISMATCH");

        // Case B: SIZE_MISMATCH (fewer bytes sent than declared)
        Envelope initB = sendRequest(bob, "b-sm1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/badsize.txt").put("fileSize", payload.length + 5));
        UUID idB = UUID.fromString(initB.payload().get("transferId").asText());
        LtvCodec.writeFrame(bob.getOutputStream(), LtvFrame.binaryChunk(idB, 0L, payload));

        Envelope finB = sendRequest(bob, "b-sm2", "FILE_UPLOAD_FINISH", JsonCodec.newObject()
                .put("transferId", idB.toString()).put("sha256", sha256Hex(payload)));
        assertTrue(!finB.isOk(), "Size mismatch rejected");
        assertEquals("SIZE_MISMATCH", finB.error().code(), "Expected SIZE_MISMATCH");
        assertTrue(isDirEmpty(tmpDir), ".tmp cleaned after SIZE_MISMATCH");

        // Confirm neither ghost file appears in DIR_LIST
        Envelope list = sendRequest(bob, "b-ls1", "DIR_LIST",
                JsonCodec.newObject().put("groupId", groupId).put("dirPath", "/"));
        for (JsonNode e : list.payload().get("entries")) {
            String name = e.get("name").asText();
            assertTrue(!"badhash.txt".equals(name) && !"badsize.txt".equals(name), "No ghost file: " + name);
        }
        System.out.println("[PASS] Test 3: HASH_MISMATCH & SIZE_MISMATCH discard .tmp with zero ghost files");
    }

    private static void testInvalidOffsetAndAbortCleanup(Socket bob, long groupId, Path tmpDir) throws Exception {
        Envelope init = sendRequest(bob, "b-io1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/offset.bin").put("fileSize", 100));
        UUID tid = UUID.fromString(init.payload().get("transferId").asText());

        // Send chunk at wrong offset=10 instead of 0
        LtvCodec.writeFrame(bob.getOutputStream(), LtvFrame.binaryChunk(tid, 10L, new byte[]{1, 2, 3}));
        Envelope errResp = readFrameAsEnvelope(bob);
        assertTrue(!errResp.isOk(), "Wrong offset rejected");
        assertEquals("INVALID_OFFSET", errResp.error().code(), "Expected INVALID_OFFSET");

        Envelope abortResp = sendRequest(bob, "b-io2", "FILE_UPLOAD_ABORT",
                JsonCodec.newObject().put("transferId", tid.toString()));
        assertTrue(abortResp.isOk(), "FILE_UPLOAD_ABORT ok");
        assertTrue(abortResp.payload().get("aborted").asBoolean(), "aborted=true");
        assertTrue(isDirEmpty(tmpDir), ".tmp cleaned after FILE_UPLOAD_ABORT");

        System.out.println("[PASS] Test 4: INVALID_OFFSET & FILE_UPLOAD_ABORT cleanup");
    }

    private static void testDisconnectRollsBackStagingFile(int port, long groupId, Path tmpDir) throws Exception {
        try (Socket tempClient = loginOnly(port, "bob", "pass1234")) {
            Envelope init = sendRequest(tempClient, "b-dc1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                    .put("groupId", groupId).put("path", "/abrupt.bin").put("fileSize", 1024));
            assertTrue(init.isOk(), "Upload init ok");
            UUID tid = UUID.fromString(init.payload().get("transferId").asText());
            LtvCodec.writeFrame(tempClient.getOutputStream(), LtvFrame.binaryChunk(tid, 0L, new byte[128]));
            assertTrue(Files.exists(tmpDir.resolve(".upload_" + tid + ".tmp")), "Staging .tmp exists mid-upload");
        } // Socket closed abruptly without FINISH/ABORT

        for (int i = 0; i < 40; i++) {
            if (isDirEmpty(tmpDir)) {
                break;
            }
            Thread.sleep(25);
        }
        assertTrue(isDirEmpty(tmpDir), "Staging .tmp deleted automatically on disconnect");
        System.out.println("[PASS] Test 5: Abrupt TCP disconnect deletes staging .tmp file");
    }

    private static void testNonMemberAndLockConflictOnFinish(
            Socket bob,
            Socket charlie,
            long groupId,
            GroupLockManager lockManager,
            Path tmpDir) throws Exception {
        Envelope denied = sendRequest(charlie, "c-u1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/hack.txt").put("fileSize", 5));
        assertEquals("FORBIDDEN_NOT_MEMBER", denied.error().code(), "Non-member upload blocked");

        byte[] data = "12345".getBytes();
        Envelope init = sendRequest(bob, "b-lc1", "FILE_UPLOAD_INIT", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/locked.txt").put("fileSize", data.length));
        UUID tid = UUID.fromString(init.payload().get("transferId").asText());
        LtvCodec.writeFrame(bob.getOutputStream(), LtvFrame.binaryChunk(tid, 0L, data));

        try (GroupLockManager.LockLease readLease = lockManager.tryReadLock(groupId).orElseThrow()) {
            assertTrue(readLease != null, "ReadLock acquired");
            Envelope finish = sendRequest(bob, "b-lc2", "FILE_UPLOAD_FINISH", JsonCodec.newObject()
                    .put("transferId", tid.toString()).put("sha256", sha256Hex(data)));
            assertTrue(!finish.isOk(), "Commit blocked by ReadLock");
            assertEquals("LOCK_CONFLICT", finish.error().code(), "Expected LOCK_CONFLICT");
        }
        assertTrue(isDirEmpty(tmpDir), "Failed commit under LOCK_CONFLICT discards staging .tmp");

        System.out.println("[PASS] Test 6: Non-member blocked & LOCK_CONFLICT on finish discards staging .tmp");
    }

    private static boolean isDirEmpty(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.findAny().isEmpty();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static Socket connectAndLogin(int port, String username, String password, String fullName)
            throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(3000);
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
        s.setSoTimeout(3000);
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
