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
import com.fileshare.server.storage.DownloadStreamer;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Pure-Java verification suite for Slice 6 (UC8: Admin-only FILE_RENAME, DIR_RENAME,
 * FILE_DELETE, DIR_DELETE, FORBIDDEN_NOT_ADMIN, Slide 17 download vs DIR_DELETE LOCK_CONFLICT,
 * descendant metadata updates, and restart persistence).
 */
public final class Slice6VerificationRunner {

    private Slice6VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path tempStorage = Files.createTempDirectory("slice6-verify-");
        try {
            runStandardSuite(tempStorage);
            runSlide17ConflictTest(tempStorage);
            testPersistenceAfterRestart(tempStorage);
            System.out.println("=== ALL 5 SLICE 6 TESTS PASSED ===");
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
        RequestRouter router = new RequestRouter(
                userStore, groupStore, fileStore, lockManager, uploadManager, downloadStreamer);

        try (TcpServer server = new TcpServer(0, new SessionRegistry(), router)) {
            server.start();
            int port = server.actualPort();
            System.out.println("=== Running Slice 6 Verification on port " + port + " ===");

            try (Socket alice = connectAndLogin(port, "alice", "pass1234", "Alice Admin");
                 Socket bob = connectAndLogin(port, "bob", "pass1234", "Bob Member");
                 Socket charlie = connectAndLogin(port, "charlie", "pass1234", "Charlie Outsider");
                 Socket guest = new Socket("127.0.0.1", port)) {
                guest.setSoTimeout(5000);

                long groupId = setupGroupWithBob(alice, bob);
                // Seed folders and files: /reports/draft.txt, /reports/keep.txt, /temp/old.txt
                assertTrue(sendRequest(bob, "b-d1", "DIR_CREATE",
                        JsonCodec.newObject().put("groupId", groupId).put("parentPath", "/").put("dirName", "reports"))
                        .isOk(), "Bob creates /reports");
                assertEquals("GROUP_DIR_CREATED", readFrameAsEnvelope(alice).event(), "Alice dir event");

                assertTrue(sendRequest(bob, "b-d2", "DIR_CREATE",
                        JsonCodec.newObject().put("groupId", groupId).put("parentPath", "/").put("dirName", "temp"))
                        .isOk(), "Bob creates /temp");
                assertEquals("GROUP_DIR_CREATED", readFrameAsEnvelope(alice).event(), "Alice dir2 event");

                uploadFile(bob, alice, groupId, "/reports/draft.txt", "draft-body".getBytes(StandardCharsets.UTF_8));
                uploadFile(bob, alice, groupId, "/reports/keep.txt", "keep-body".getBytes(StandardCharsets.UTF_8));
                uploadFile(bob, alice, groupId, "/temp/old.txt", "old-body".getBytes(StandardCharsets.UTF_8));

                byte[] bigData = new byte[90_000];
                new Random(123L).nextBytes(bigData);
                uploadFile(bob, alice, groupId, "/bigdata.bin", bigData);

                testNonAdminAndGuestBlocked(bob, charlie, guest, groupId);
                testAdminRenamesAndDescendantSync(alice, bob, groupId);
                testAdminDeletesAndGuards(alice, bob, groupId);
            }
        }
    }

    private static void testNonAdminAndGuestBlocked(Socket bob, Socket charlie, Socket guest, long groupId)
            throws IOException {
        assertEquals("UNAUTHENTICATED", sendRequest(guest, "g-fd", "FILE_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/reports/draft.txt"))
                .error().code(), "Guest FILE_DELETE denied");

        assertEquals("FORBIDDEN_NOT_ADMIN", sendRequest(charlie, "c-dd", "DIR_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("path", "/reports").put("recursive", true))
                .error().code(), "Non-member DIR_DELETE denied");

        // Regular member Bob denied on all 4 admin-only commands
        assertEquals("FORBIDDEN_NOT_ADMIN", sendRequest(bob, "b-fr", "FILE_RENAME",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/reports/draft.txt").put("newName", "x.txt"))
                .error().code(), "Member FILE_RENAME denied");
        assertEquals("FORBIDDEN_NOT_ADMIN", sendRequest(bob, "b-dr", "DIR_RENAME",
                JsonCodec.newObject().put("groupId", groupId).put("path", "/reports").put("newName", "docs"))
                .error().code(), "Member DIR_RENAME denied");
        assertEquals("FORBIDDEN_NOT_ADMIN", sendRequest(bob, "b-fd", "FILE_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/reports/draft.txt"))
                .error().code(), "Member FILE_DELETE denied");
        assertEquals("FORBIDDEN_NOT_ADMIN", sendRequest(bob, "b-dd", "DIR_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("path", "/reports").put("recursive", true))
                .error().code(), "Member DIR_DELETE denied");

        System.out.println("[PASS] Test 1: Non-admin member & outsider blocked with FORBIDDEN_NOT_ADMIN");
    }

    private static void testAdminRenamesAndDescendantSync(Socket alice, Socket bob, long groupId) throws IOException {
        // Rename file /reports/draft.txt -> /reports/final.txt
        Envelope fr = sendRequest(alice, "a-fr", "FILE_RENAME", JsonCodec.newObject()
                .put("groupId", groupId).put("filePath", "/reports/draft.txt").put("newName", "final.txt"));
        assertTrue(fr.isOk(), "Admin FILE_RENAME ok");
        assertEquals("/reports/final.txt", fr.payload().get("newPath").asText(), "New file path");

        Envelope bobEv1 = readFrameAsEnvelope(bob);
        assertEquals("GROUP_FILE_RENAMED", bobEv1.event(), "Bob notified GROUP_FILE_RENAMED");

        // Collision rejected
        Envelope collision = sendRequest(alice, "a-col", "FILE_RENAME", JsonCodec.newObject()
                .put("groupId", groupId).put("filePath", "/reports/keep.txt").put("newName", "final.txt"));
        assertEquals("ALREADY_EXISTS", collision.error().code(), "Rename collision rejected");

        // Rename directory /reports -> /docs and confirm descendant /docs/final.txt retains author 'bob'
        Envelope dr = sendRequest(alice, "a-dr", "DIR_RENAME", JsonCodec.newObject()
                .put("groupId", groupId).put("path", "/reports").put("newName", "docs"));
        assertTrue(dr.isOk(), "Admin DIR_RENAME ok");
        assertEquals("/docs", dr.payload().get("newPath").asText(), "New dir path");

        Envelope bobEv2 = readFrameAsEnvelope(bob);
        assertEquals("GROUP_DIR_RENAMED", bobEv2.event(), "Bob notified GROUP_DIR_RENAMED");

        Envelope info = sendRequest(bob, "b-info", "FILE_INFO",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/docs/final.txt"));
        assertTrue(info.isOk(), "FILE_INFO inside renamed dir ok");
        assertEquals("bob", info.payload().get("author").asText(), "Descendant author preserved after dir rename");

        System.out.println("[PASS] Test 2: Admin FILE_RENAME & DIR_RENAME sync descendants and broadcast events");
    }

    private static void testAdminDeletesAndGuards(Socket alice, Socket bob, long groupId) throws IOException {
        // Root '/' cannot be deleted or renamed
        assertEquals("BAD_REQUEST", sendRequest(alice, "a-root", "DIR_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("path", "/").put("recursive", true))
                .error().code(), "Root delete blocked");

        // Non-empty dir with recursive=false rejected
        assertEquals("BAD_REQUEST", sendRequest(alice, "a-nonrec", "DIR_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("path", "/temp").put("recursive", false))
                .error().code(), "Non-recursive non-empty dir delete rejected");

        // Delete /docs/keep.txt
        Envelope fd = sendRequest(alice, "a-fd", "FILE_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("filePath", "/docs/keep.txt"));
        assertTrue(fd.isOk(), "Admin FILE_DELETE ok");
        assertEquals("GROUP_FILE_DELETED", readFrameAsEnvelope(bob).event(), "Bob notified GROUP_FILE_DELETED");

        // Recursive delete /temp
        Envelope dd = sendRequest(alice, "a-dd", "DIR_DELETE",
                JsonCodec.newObject().put("groupId", groupId).put("path", "/temp").put("recursive", true));
        assertTrue(dd.isOk(), "Admin recursive DIR_DELETE ok");
        assertEquals("GROUP_DIR_DELETED", readFrameAsEnvelope(bob).event(), "Bob notified GROUP_DIR_DELETED");

        // Confirm /temp is gone
        assertEquals("NOT_FOUND", sendRequest(bob, "b-gone", "DIR_LIST",
                JsonCodec.newObject().put("groupId", groupId).put("dirPath", "/temp"))
                .error().code(), "Deleted directory returns NOT_FOUND");

        System.out.println("[PASS] Test 3: Admin FILE_DELETE & recursive DIR_DELETE work and notify members");
    }

    private static void runSlide17ConflictTest(Path storageDir) throws Exception {
        UserStore userStore = new UserStore(storageDir);
        GroupStore groupStore = new GroupStore(storageDir, userStore);
        FileMetadataStore fileStore = new FileMetadataStore(storageDir, groupStore);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, groupStore, fileStore, lockManager);
        DownloadStreamer throttled = new DownloadStreamer(fileStore, lockManager, uploadManager, 80L);
        RequestRouter router = new RequestRouter(
                userStore, groupStore, fileStore, lockManager, uploadManager, throttled);

        try (TcpServer server = new TcpServer(0, new SessionRegistry(), router)) {
            server.start();
            int port = server.actualPort();
            try (Socket alice = loginOnly(port, "alice", "pass1234");
                 Socket bob = loginOnly(port, "bob", "pass1234")) {

                // Member Bob begins downloading /bigdata.bin (ReadLock acquired)
                LtvCodec.writeFrame(bob.getOutputStream(), JsonCodec.toFrame(Envelope.request(
                        "b-dl", "FILE_DOWNLOAD_INIT",
                        JsonCodec.newObject().put("groupId", 1L).put("filePath", "/bigdata.bin").put("offset", 0L))));
                Envelope initResp = readFrameAsEnvelope(bob);
                assertTrue(initResp.isOk(), "Download init ok");
                long fileSize = initResp.payload().get("fileSize").asLong();

                LtvFrame firstChunk = LtvCodec.readFrame(bob.getInputStream());
                assertTrue(firstChunk != null && firstChunk.isBinaryChunk(), "First chunk received");

                // Admin Alice attempts DIR_DELETE(/docs) mid-download -> LOCK_CONFLICT (Slide 17)
                Envelope conflict = sendRequest(alice, "a-conf-del", "DIR_DELETE", JsonCodec.newObject()
                        .put("groupId", 1L).put("path", "/docs").put("recursive", true));
                assertTrue(!conflict.isOk(), "DIR_DELETE during active download must fail");
                assertEquals("LOCK_CONFLICT", conflict.error().code(), "Expected LOCK_CONFLICT");

                // Finish draining Bob's download
                long received = firstChunk.chunkLen();
                while (received < fileSize) {
                    LtvFrame next = LtvCodec.readFrame(bob.getInputStream());
                    assertTrue(next != null && next.isBinaryChunk(), "Next chunk received");
                    received += next.chunkLen();
                }

                // Retry Admin DIR_DELETE(/docs) after ReadLock releases -> succeeds
                boolean deleted = false;
                for (int i = 0; i < 20; i++) {
                    Envelope retry = sendRequest(alice, "a-del-retry-" + i, "DIR_DELETE", JsonCodec.newObject()
                            .put("groupId", 1L).put("path", "/docs").put("recursive", true));
                    if (retry.isOk()) {
                        deleted = true;
                        break;
                    }
                    Thread.sleep(20);
                }
                assertTrue(deleted, "DIR_DELETE succeeds after download ReadLock released");
                assertEquals("GROUP_DIR_DELETED", readFrameAsEnvelope(bob).event(), "Bob notified after delete");
            }
        }
        System.out.println("[PASS] Test 4: Slide 17 conflict — active download vs DIR_DELETE returns LOCK_CONFLICT");
    }

    private static void testPersistenceAfterRestart(Path storageDir) throws Exception {
        UserStore users = new UserStore(storageDir);
        GroupStore groups = new GroupStore(storageDir, users);
        FileMetadataStore files = new FileMetadataStore(storageDir, groups);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, groups, files, lockManager);
        RequestRouter router = new RequestRouter(users, groups, files, lockManager, uploadManager);

        try (TcpServer server = new TcpServer(0, new SessionRegistry(), router)) {
            server.start();
            try (Socket alice = loginOnly(server.actualPort(), "alice", "pass1234")) {
                Envelope list = sendRequest(alice, "a-re", "DIR_LIST",
                        JsonCodec.newObject().put("groupId", 1L).put("dirPath", "/"));
                assertTrue(list.isOk(), "Reloaded DIR_LIST ok");
                JsonNode entries = list.payload().get("entries");
                assertEquals(1, entries.size(), "Only bigdata.bin remains after deletes");
                assertEquals("bigdata.bin", entries.get(0).get("name").asText(), "Remaining entry name");
            }
        }
        System.out.println("[PASS] Test 5: Deleted & renamed metadata persisted cleanly in entries.csv");
    }

    private static long setupGroupWithBob(Socket alice, Socket bob) throws IOException {
        long groupId = sendRequest(alice, "a-g1", "GROUP_CREATE",
                JsonCodec.newObject().put("groupName", "AdminTeam").put("description", "Protected"))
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
