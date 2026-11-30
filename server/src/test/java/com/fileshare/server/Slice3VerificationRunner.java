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
import com.fileshare.server.storage.FileEntryRecord;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Pure-Java verification suite for Slice 3 (UC4 & UC7: DIR_LIST, DIR_CREATE, FILE_INFO,
 * path traversal blocking, RBAC membership checks, GroupLockManager concurrency, and CSV persistence).
 */
public final class Slice3VerificationRunner {

    private Slice3VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path tempStorage = Files.createTempDirectory("slice3-verify-");
        try {
            runSuite(tempStorage);
            System.out.println("=== ALL 6 SLICE 3 TESTS PASSED ===");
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
            System.out.println("=== Running Slice 3 Verification on port " + port + " ===");

            try (Socket alice = connectAndLogin(port, "alice", "pass1234", "Alice Admin");
                 Socket bob = connectAndLogin(port, "bob", "pass1234", "Bob Member");
                 Socket charlie = connectAndLogin(port, "charlie", "pass1234", "Charlie Outsider");
                 Socket guest = new Socket("127.0.0.1", port)) {
                guest.setSoTimeout(3000);

                long groupId = setupGroupWithBob(alice, bob);
                testSubfolderCreateListAndPushEvent(alice, bob, groupId);
                testRbacMembershipAndGuestGuards(charlie, guest, groupId);
                testPathTraversalRejected(bob, groupId);
                testFileInfoAndErrorCases(bob, groupId, storageDir, fileStore);
                testGroupLockConcurrency(bob, groupId, lockManager);
            }
        }

        testPersistenceAcrossRestart(storageDir);
    }

    private static long setupGroupWithBob(Socket alice, Socket bob) throws IOException {
        Envelope createResp = sendRequest(alice, "a-g1", "GROUP_CREATE",
                JsonCodec.newObject().put("groupName", "WorkspaceTeam").put("description", "Docs"));
        assertTrue(createResp.isOk(), "GROUP_CREATE ok");
        long groupId = createResp.payload().get("groupId").asLong();

        Envelope joinReq = sendRequest(bob, "b-j1", "GROUP_JOIN_REQ",
                JsonCodec.newObject().put("groupId", groupId).put("message", "Add me"));
        assertTrue(joinReq.isOk(), "GROUP_JOIN_REQ ok");
        long reqId = joinReq.payload().get("joinRequestId").asLong();
        assertEquals("JOIN_REQUESTED", readFrameAsEnvelope(alice).event(), "Admin receives JOIN_REQUESTED");

        Envelope review = sendRequest(alice, "a-r1", "GROUP_JOIN_REVIEW",
                JsonCodec.newObject().put("joinRequestId", reqId).put("decision", "ACCEPT"));
        assertTrue(review.isOk(), "Admin accepts Bob");
        assertEquals("JOIN_ACCEPTED", readFrameAsEnvelope(bob).event(), "Bob receives JOIN_ACCEPTED");
        return groupId;
    }

    private static void testSubfolderCreateListAndPushEvent(Socket alice, Socket bob, long groupId)
            throws IOException {
        ObjectNode mkdir1 = JsonCodec.newObject()
                .put("groupId", groupId)
                .put("parentPath", "/")
                .put("dirName", "reports");
        Envelope c1 = sendRequest(bob, "b-d1", "DIR_CREATE", mkdir1);
        assertTrue(c1.isOk(), "Create /reports ok");
        assertEquals("/reports", c1.payload().get("path").asText(), "Created /reports");
        assertEquals("bob", c1.payload().get("author").asText(), "Author bob");

        Envelope aliceEv1 = readFrameAsEnvelope(alice);
        assertEquals("GROUP_DIR_CREATED", aliceEv1.event(), "Alice receives GROUP_DIR_CREATED");
        assertEquals("/reports", aliceEv1.payload().get("path").asText(), "Event path /reports");

        ObjectNode mkdir2 = JsonCodec.newObject()
                .put("groupId", groupId)
                .put("parentPath", "/reports")
                .put("dirName", "2026");
        Envelope c2 = sendRequest(alice, "a-d1", "DIR_CREATE", mkdir2);
        assertTrue(c2.isOk(), "Create /reports/2026 ok");
        assertEquals("/reports/2026", c2.payload().get("path").asText(), "Nested path /reports/2026");
        assertEquals("GROUP_DIR_CREATED", readFrameAsEnvelope(bob).event(), "Bob receives GROUP_DIR_CREATED");

        // Duplicate directory rejected
        Envelope dup = sendRequest(bob, "b-d2", "DIR_CREATE", mkdir1);
        assertTrue(!dup.isOk(), "Duplicate directory rejected");
        assertEquals("ALREADY_EXISTS", dup.error().code(), "Expected ALREADY_EXISTS");

        // DIR_LIST on '/' and '/reports'
        Envelope rootList = sendRequest(bob, "b-l1", "DIR_LIST",
                JsonCodec.newObject().put("groupId", groupId).put("dirPath", "/"));
        assertTrue(rootList.isOk(), "DIR_LIST / ok");
        JsonNode rootEntries = rootList.payload().get("entries");
        assertEquals(1, rootEntries.size(), "One subfolder in /");
        assertEquals("reports", rootEntries.get(0).get("name").asText(), "Entry name");
        assertTrue(rootEntries.get(0).get("isDir").asBoolean(), "Entry isDir=true");
        assertEquals("bob", rootEntries.get(0).get("author").asText(), "Entry author=bob");

        Envelope subList = sendRequest(bob, "b-l2", "DIR_LIST",
                JsonCodec.newObject().put("groupId", groupId).put("dirPath", "/reports"));
        assertEquals("2026", subList.payload().get("entries").get(0).get("name").asText(), "Subfolder 2026 listed");

        System.out.println("[PASS] Test 1: DIR_CREATE nested folders, DIR_LIST, duplicate check & push events");
    }

    private static void testRbacMembershipAndGuestGuards(Socket charlie, Socket guest, long groupId)
            throws IOException {
        Envelope guestList = sendRequest(guest, "g-l1", "DIR_LIST",
                JsonCodec.newObject().put("groupId", groupId).put("dirPath", "/"));
        assertEquals("UNAUTHENTICATED", guestList.error().code(), "Guest DIR_LIST rejected");

        Envelope nonMemberList = sendRequest(charlie, "c-l1", "DIR_LIST",
                JsonCodec.newObject().put("groupId", groupId).put("dirPath", "/"));
        assertEquals("FORBIDDEN_NOT_MEMBER", nonMemberList.error().code(), "Non-member DIR_LIST rejected");

        Envelope nonMemberCreate = sendRequest(charlie, "c-d1", "DIR_CREATE",
                JsonCodec.newObject().put("groupId", groupId).put("parentPath", "/").put("dirName", "hack"));
        assertEquals("FORBIDDEN_NOT_MEMBER", nonMemberCreate.error().code(), "Non-member DIR_CREATE rejected");

        Envelope nonMemberInfo = sendRequest(charlie, "c-f1", "FILE_INFO",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/reports"));
        assertEquals("FORBIDDEN_NOT_MEMBER", nonMemberInfo.error().code(), "Non-member FILE_INFO rejected");

        System.out.println("[PASS] Test 2: Guest and non-member requests blocked by RBAC");
    }

    private static void testPathTraversalRejected(Socket bob, long groupId) throws IOException {
        String[] badPaths = {"../secret", "/reports/../../etc/passwd", "/reports\\win", "/./reports"};
        int idx = 0;
        for (String bad : badPaths) {
            Envelope resp = sendRequest(bob, "b-trav-" + (idx++), "DIR_LIST",
                    JsonCodec.newObject().put("groupId", groupId).put("dirPath", bad));
            assertTrue(!resp.isOk(), "Path traversal must fail: " + bad);
            assertEquals("INVALID_PATH", resp.error().code(), "Expected INVALID_PATH for " + bad);
        }

        Envelope badName = sendRequest(bob, "b-name", "DIR_CREATE",
                JsonCodec.newObject().put("groupId", groupId).put("parentPath", "/").put("dirName", "a/b"));
        assertEquals("INVALID_PATH", badName.error().code(), "Slash in dirName rejected");

        System.out.println("[PASS] Test 3: Path traversal & illegal segment names rejected with INVALID_PATH");
    }

    private static void testFileInfoAndErrorCases(
            Socket bob, long groupId, Path storageDir, FileMetadataStore fileStore) throws Exception {
        byte[] content = "hello network programming".getBytes(StandardCharsets.UTF_8);
        Path targetFile = storageDir.resolve("groups").resolve(Long.toString(groupId))
                .resolve("reports").resolve("summary.txt");
        Files.write(targetFile, content);
        String expectedSha = FileMetadataStore.computeSha256Hex(targetFile);
        fileStore.putEntry(new FileEntryRecord(
                groupId, "/reports/summary.txt", false, content.length, expectedSha, "alice", 1700000000000L));

        Envelope infoResp = sendRequest(bob, "b-fi1", "FILE_INFO",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/reports/summary.txt"));
        assertTrue(infoResp.isOk(), "FILE_INFO ok");
        assertEquals((long) content.length, infoResp.payload().get("size").asLong(), "FILE_INFO size");
        assertEquals(expectedSha, infoResp.payload().get("sha256").asText(), "FILE_INFO sha256");
        assertEquals("alice", infoResp.payload().get("author").asText(), "FILE_INFO author");
        assertEquals(1700000000000L, infoResp.payload().get("timestamp").asLong(), "FILE_INFO timestamp");

        Envelope missing = sendRequest(bob, "b-fi2", "FILE_INFO",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/reports/missing.txt"));
        assertEquals("NOT_FOUND", missing.error().code(), "Missing file returns NOT_FOUND");

        Envelope dirAsFile = sendRequest(bob, "b-fi3", "FILE_INFO",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/reports"));
        assertEquals("BAD_REQUEST", dirAsFile.error().code(), "Directory passed to FILE_INFO returns BAD_REQUEST");

        System.out.println("[PASS] Test 4: FILE_INFO returns metadata/SHA-256 and validates target");
    }

    private static void testGroupLockConcurrency(Socket bob, long groupId, GroupLockManager lockManager)
            throws IOException {
        try (GroupLockManager.LockLease readLease = lockManager.tryReadLock(groupId).orElseThrow()) {
            assertTrue(readLease != null, "Held ReadLock");

            // Concurrent ReadLock (DIR_LIST) succeeds while ReadLock is held
            Envelope listWhileRead = sendRequest(bob, "b-lk1", "DIR_LIST",
                    JsonCodec.newObject().put("groupId", groupId).put("dirPath", "/"));
            assertTrue(listWhileRead.isOk(), "DIR_LIST allowed concurrently under ReadLock");

            // Exclusive WriteLock (DIR_CREATE) fails with LOCK_CONFLICT while ReadLock is held
            Envelope writeWhileRead = sendRequest(bob, "b-lk2", "DIR_CREATE",
                    JsonCodec.newObject().put("groupId", groupId).put("parentPath", "/").put("dirName", "blocked"));
            assertTrue(!writeWhileRead.isOk(), "DIR_CREATE blocked while ReadLock held");
            assertEquals("LOCK_CONFLICT", writeWhileRead.error().code(), "Expected LOCK_CONFLICT");
        }

        // After ReadLock is released, DIR_CREATE succeeds
        Envelope writeAfterRelease = sendRequest(bob, "b-lk3", "DIR_CREATE",
                JsonCodec.newObject().put("groupId", groupId).put("parentPath", "/").put("dirName", "unblocked"));
        assertTrue(writeAfterRelease.isOk(), "DIR_CREATE succeeds after ReadLock release");

        System.out.println("[PASS] Test 5: GroupLockManager allows shared ReadLock & rejects contended WriteLock");
    }

    private static void testPersistenceAcrossRestart(Path storageDir) throws Exception {
        assertTrue(Files.exists(storageDir.resolve("db").resolve("entries.csv")), "entries.csv persisted");

        UserStore users = new UserStore(storageDir);
        GroupStore groups = new GroupStore(storageDir, users);
        FileMetadataStore files = new FileMetadataStore(storageDir, groups);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, groups, files, lockManager);
        RequestRouter router = new RequestRouter(users, groups, files, lockManager, uploadManager);

        try (TcpServer server = new TcpServer(0, new SessionRegistry(), router)) {
            server.start();
            try (Socket bob = loginOnly(server.actualPort(), "bob", "pass1234")) {
                Envelope listResp = sendRequest(bob, "b-re", "DIR_LIST",
                        JsonCodec.newObject().put("groupId", 1L).put("dirPath", "/reports"));
                assertTrue(listResp.isOk(), "Reloaded DIR_LIST ok");
                JsonNode entries = listResp.payload().get("entries");
                assertEquals(2, entries.size(), "2 entries in /reports (2026 dir + summary.txt)");
                assertEquals("2026", entries.get(0).get("name").asText(), "Directory sorted first");
                assertEquals("summary.txt", entries.get(1).get("name").asText(), "File sorted second");
                assertEquals("alice", entries.get(1).get("author").asText(), "Reloaded author preserved");
            }
        }
        System.out.println("[PASS] Test 6: entries.csv metadata preserved across server restart");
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
