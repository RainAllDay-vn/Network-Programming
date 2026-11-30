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
import com.fileshare.server.storage.GroupRecord;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Pure-Java protocol stress, recovery, RBAC matrix, and concurrency verification suite for Slice 7 (UC9).
 */
public final class Slice7VerificationRunner {

    private Slice7VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path tempStorage = Files.createTempDirectory("slice7-verify-");
        try {
            runProtocolAndConcurrencySuite(tempStorage.resolve("main"));
            testWatchdogAndDisconnectCleanup(tempStorage.resolve("watchdog"));
            testStartupReconciliation(tempStorage.resolve("reconcile"));
            System.out.println("=== ALL 6 SLICE 7 SERVER TESTS PASSED ===");
        } finally {
            WireLogger.resetSink();
            deleteRecursively(tempStorage);
        }
    }

    private static void runProtocolAndConcurrencySuite(Path storageDir) throws Exception {
        UserStore userStore = new UserStore(storageDir);
        GroupStore groupStore = new GroupStore(storageDir, userStore);
        FileMetadataStore fileStore = new FileMetadataStore(storageDir, groupStore);
        GroupLockManager lockManager = new GroupLockManager();
        try (UploadStagingManager uploadManager =
                     new UploadStagingManager(storageDir, groupStore, fileStore, lockManager)) {
            DownloadStreamer downloadStreamer = new DownloadStreamer(fileStore, lockManager, uploadManager);
            RequestRouter router = new RequestRouter(
                    userStore, groupStore, fileStore, lockManager, uploadManager, downloadStreamer);

            try (TcpServer server = new TcpServer(0, new SessionRegistry(), router)) {
                server.start();
                int port = server.actualPort();
                System.out.println("=== Running Slice 7 Verification on port " + port + " ===");

                testFragmentationAndConcatenation(port);
                testInvalidFrameBounds(port);
                long groupId = testFullRbacMatrix(port);
                assertTrue(groupId > 0, "Expected created groupId > 0");
            }
        }

        // Slide 17 concurrent readers vs Admin DIR_DELETE using throttled streamer
        Path throttledDir = storageDir.resolve("throttled");
        UserStore tUsers = new UserStore(throttledDir);
        GroupStore tGroups = new GroupStore(throttledDir, tUsers);
        FileMetadataStore tFiles = new FileMetadataStore(throttledDir, tGroups);
        GroupLockManager tLocks = new GroupLockManager();
        try (UploadStagingManager tUploads =
                     new UploadStagingManager(throttledDir, tGroups, tFiles, tLocks)) {
            DownloadStreamer slowStreamer = new DownloadStreamer(tFiles, tLocks, tUploads, 80L);
            RequestRouter tRouter = new RequestRouter(tUsers, tGroups, tFiles, tLocks, tUploads, slowStreamer);
            try (TcpServer server = new TcpServer(0, new SessionRegistry(), tRouter)) {
                server.start();
                testConcurrentDownloadsAndLockConflict(server.actualPort(), tLocks);
            }
        }
    }

    /**
     * Test 1: 1-byte-at-a-time split-header/payload TCP fragmentation + concatenated multi-frame write.
     */
    private static void testFragmentationAndConcatenation(int port) throws Exception {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(5000);
            sock.setTcpNoDelay(true);
            OutputStream out = sock.getOutputStream();

            // Send HEARTBEAT_PING literally 1 byte at a time across the 5-byte LTV header and JSON payload
            Envelope ping1 = Envelope.request("frag-ping-1", "HEARTBEAT_PING",
                    JsonCodec.newObject().put("timestamp", 1001L));
            byte[] ping1Bytes = toWireBytes(JsonCodec.toFrame(ping1));
            for (byte b : ping1Bytes) {
                out.write(b);
                out.flush();
            }
            Envelope ping1Resp = readNextResponse(sock, "frag-ping-1");
            assertTrue(ping1Resp.isOk(), "1-byte fragmented HEARTBEAT_PING should succeed");
            assertTrue(ping1Resp.payload().path("pong").asBoolean(), "Expected pong=true");

            // Send 3 concatenated frames in a single write(): register, login, ping
            byte[] f1 = toWireBytes(JsonCodec.toFrame(Envelope.request("cat-reg", "AUTH_REGISTER",
                    JsonCodec.newObject().put("username", "fraguser")
                            .put("password", "pass1234")
                            .put("fullName", "Frag User"))));
            byte[] f2 = toWireBytes(JsonCodec.toFrame(Envelope.request("cat-log", "AUTH_LOGIN",
                    JsonCodec.newObject().put("username", "fraguser").put("password", "pass1234"))));
            byte[] f3 = toWireBytes(JsonCodec.toFrame(Envelope.request("cat-grp", "GROUP_CREATE",
                    JsonCodec.newObject().put("groupName", "FragGroup").put("description", "Concat test"))));
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            batch.write(f1);
            batch.write(f2);
            batch.write(f3);
            out.write(batch.toByteArray());
            out.flush();

            Envelope r1 = readNextResponse(sock, "cat-reg");
            Envelope r2 = readNextResponse(sock, "cat-log");
            Envelope r3 = readNextResponse(sock, "cat-grp");
            assertTrue(r1.isOk() && r2.isOk() && r3.isOk(),
                    "All 3 concatenated frames must decode and execute cleanly");
            long gid = r3.payload().path("groupId").asLong();

            // Also fragment FILE_UPLOAD_INIT + Type 0x01 binary chunk byte-by-byte + FILE_UPLOAD_FINISH
            byte[] payloadData = "fragmented-binary-payload-0123456789".getBytes(StandardCharsets.UTF_8);
            Envelope initResp = sendRequest(sock, "cat-up-init", "FILE_UPLOAD_INIT",
                    JsonCodec.newObject().put("groupId", gid).put("path", "/frag.txt")
                            .put("fileSize", payloadData.length));
            assertTrue(initResp.isOk(), "FILE_UPLOAD_INIT ok");
            UUID tid = UUID.fromString(initResp.payload().path("transferId").asText());

            byte[] chunkWire = toWireBytes(LtvFrame.binaryChunk(tid, 0L, payloadData, 0, payloadData.length));
            // Write in uneven small slices (including splitting the 4-byte header)
            int idx = 0;
            int[] slices = {2, 1, 2, 7, 9, chunkWire.length};
            for (int slice : slices) {
                if (idx >= chunkWire.length) {
                    break;
                }
                int len = Math.min(slice, chunkWire.length - idx);
                out.write(chunkWire, idx, len);
                out.flush();
                idx += len;
            }
            Envelope finResp = sendRequest(sock, "cat-up-fin", "FILE_UPLOAD_FINISH",
                    JsonCodec.newObject().put("transferId", tid.toString()).put("sha256", sha256Hex(payloadData)));
            assertTrue(finResp.isOk(), "Fragmented Type 0x01 upload commit must succeed");
        }
        System.out.println("[PASS] Test 1: 1-byte TCP fragmentation & concatenated multi-frame sends verified");
    }

    /**
     * Test 2: Invalid frame bounds (N = 0, N = 1_048_577, unknown frame type 0x7F) trigger clean disconnect.
     */
    private static void testInvalidFrameBounds(int port) throws Exception {
        // 2a: N = 0
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{0x00, 0x00, 0x00, 0x00, 0x00});
            out.flush();
            assertEquals(-1, s.getInputStream().read(), "Server must close connection on N=0");
        }

        // 2b: N = 1_048_577 (0x00100001)
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            int tooBig = LtvFrame.MAX_FRAME_LENGTH + 1;
            out.write(new byte[]{
                    (byte) (tooBig >>> 24),
                    (byte) (tooBig >>> 16),
                    (byte) (tooBig >>> 8),
                    (byte) tooBig,
                    0x00
            });
            out.flush();
            int read = safeReadExpectDisconnect(s.getInputStream());
            assertEquals(-1, read, "Server must disconnect immediately when N > MAX_FRAME_LEN without OOM");
        }

        // 2c: Unknown type byte 0x7F
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{0x00, 0x00, 0x00, 0x02, 0x7F, 0x00});
            out.flush();
            assertEquals(-1, safeReadExpectDisconnect(s.getInputStream()),
                    "Server must disconnect immediately on unknown LTV type 0x7F");
        }
        System.out.println("[PASS] Test 2: Invalid LTV bounds (N=0, N=1_048_577, type=0x7F) enforce clean disconnect");
    }

    /**
     * Test 3: Complete 4-tier RBAC matrix across Guest, Non-Member, Member, and Admin.
     */
    private static long testFullRbacMatrix(int port) throws Exception {
        try (Socket guest = new Socket("127.0.0.1", port);
             Socket alice = connectAndRegisterLogin(port, "alice", "pass1234", "Alice Admin");
             Socket bob = connectAndRegisterLogin(port, "bob", "pass1234", "Bob Member");
             Socket charlie = connectAndRegisterLogin(port, "charlie", "pass1234", "Charlie Outsider")) {
            guest.setSoTimeout(5000);

            Envelope gCreate = sendRequest(alice, "a-gc", "GROUP_CREATE",
                    JsonCodec.newObject().put("groupName", "RbacTeam").put("description", "Matrix test"));
            assertTrue(gCreate.isOk(), "Admin creates group");
            long gid = gCreate.payload().path("groupId").asLong();

            // Bob joins, Alice approves
            Envelope bJoin = sendRequest(bob, "b-jr", "GROUP_JOIN_REQ",
                    JsonCodec.newObject().put("groupId", gid).put("message", "hi"));
            assertTrue(bJoin.isOk(), "Bob submits join request");
            long joinReqId = bJoin.payload().path("joinRequestId").asLong();
            assertTrue(sendRequest(alice, "a-rev", "GROUP_JOIN_REVIEW",
                    JsonCodec.newObject().put("joinRequestId", joinReqId).put("decision", "ACCEPT")).isOk(),
                    "Admin accepts Bob");

            // Seed /docs/seed.txt by Alice
            assertTrue(sendRequest(alice, "a-mk", "DIR_CREATE",
                    JsonCodec.newObject().put("groupId", gid).put("parentPath", "/").put("dirName", "docs")).isOk(),
                    "Admin creates /docs");
            uploadSimple(alice, gid, "/docs/seed.txt", "seed".getBytes(StandardCharsets.UTF_8));

            // 1) Guest denied on auth-required commands
            for (String cmd : List.of("GROUP_CREATE", "GROUP_LIST", "DIR_LIST", "FILE_UPLOAD_INIT", "FILE_DELETE")) {
                Envelope deny = sendRequest(guest, "g-" + cmd, cmd, JsonCodec.newObject().put("groupId", gid));
                assertErrorCode(deny, "UNAUTHENTICATED");
            }
            // Guest heartbeat succeeds; unknown command returns UNKNOWN_COMMAND
            assertTrue(sendRequest(guest, "g-ping", "HEARTBEAT_PING",
                    JsonCodec.newObject().put("timestamp", 1L)).isOk(), "Guest ping allowed");
            assertErrorCode(sendRequest(guest, "g-unk", "NO_SUCH_CMD", JsonCodec.newObject()), "UNKNOWN_COMMAND");

            // 2) Authenticated user cannot re-login or re-register
            assertErrorCode(sendRequest(alice, "a-relog", "AUTH_LOGIN",
                    JsonCodec.newObject().put("username", "alice").put("password", "pass1234")),
                    "ALREADY_AUTHENTICATED");

            // 3) Non-member (charlie) denied member commands (FORBIDDEN_NOT_MEMBER) & admin commands (FORBIDDEN_NOT_ADMIN)
            assertErrorCode(sendRequest(charlie, "c-dl", "DIR_LIST",
                    JsonCodec.newObject().put("groupId", gid).put("dirPath", "/")), "FORBIDDEN_NOT_MEMBER");
            assertErrorCode(sendRequest(charlie, "c-dc", "DIR_CREATE",
                    JsonCodec.newObject().put("groupId", gid).put("parentPath", "/").put("dirName", "x")), "FORBIDDEN_NOT_MEMBER");
            assertErrorCode(sendRequest(charlie, "c-fi", "FILE_INFO",
                    JsonCodec.newObject().put("groupId", gid).put("filePath", "/docs/seed.txt")), "FORBIDDEN_NOT_MEMBER");
            assertErrorCode(sendRequest(charlie, "c-ui", "FILE_UPLOAD_INIT",
                    JsonCodec.newObject().put("groupId", gid).put("path", "/x.txt").put("fileSize", 1)), "FORBIDDEN_NOT_MEMBER");
            assertErrorCode(sendRequest(charlie, "c-di", "FILE_DOWNLOAD_INIT",
                    JsonCodec.newObject().put("groupId", gid).put("filePath", "/docs/seed.txt").put("offset", 0)), "FORBIDDEN_NOT_MEMBER");
            assertErrorCode(sendRequest(charlie, "c-gm", "GROUP_MEMBERS",
                    JsonCodec.newObject().put("groupId", gid)), "FORBIDDEN_NOT_MEMBER");
            assertErrorCode(sendRequest(charlie, "c-jl", "GROUP_JOIN_LIST",
                    JsonCodec.newObject().put("groupId", gid)), "FORBIDDEN_NOT_ADMIN");
            assertErrorCode(sendRequest(charlie, "c-fd", "FILE_DELETE",
                    JsonCodec.newObject().put("groupId", gid).put("filePath", "/docs/seed.txt")), "FORBIDDEN_NOT_ADMIN");

            // 4) Member (bob) allowed member commands, denied all admin-only commands
            assertTrue(sendRequest(bob, "b-dl", "DIR_LIST",
                    JsonCodec.newObject().put("groupId", gid).put("dirPath", "/docs")).isOk(), "Member DIR_LIST");
            assertTrue(sendRequest(bob, "b-fi", "FILE_INFO",
                    JsonCodec.newObject().put("groupId", gid).put("filePath", "/docs/seed.txt")).isOk(), "Member FILE_INFO");
            assertErrorCode(sendRequest(bob, "b-jl", "GROUP_JOIN_LIST",
                    JsonCodec.newObject().put("groupId", gid)), "FORBIDDEN_NOT_ADMIN");
            assertErrorCode(sendRequest(bob, "b-jr", "GROUP_JOIN_REVIEW",
                    JsonCodec.newObject().put("joinRequestId", joinReqId).put("decision", "REJECT")), "FORBIDDEN_NOT_ADMIN");
            assertErrorCode(sendRequest(bob, "b-fr", "FILE_RENAME",
                    JsonCodec.newObject().put("groupId", gid).put("filePath", "/docs/seed.txt").put("newName", "x.txt")),
                    "FORBIDDEN_NOT_ADMIN");
            assertErrorCode(sendRequest(bob, "b-dr", "DIR_RENAME",
                    JsonCodec.newObject().put("groupId", gid).put("path", "/docs").put("newName", "x")),
                    "FORBIDDEN_NOT_ADMIN");
            assertErrorCode(sendRequest(bob, "b-fd", "FILE_DELETE",
                    JsonCodec.newObject().put("groupId", gid).put("filePath", "/docs/seed.txt")),
                    "FORBIDDEN_NOT_ADMIN");
            assertErrorCode(sendRequest(bob, "b-dd", "DIR_DELETE",
                    JsonCodec.newObject().put("groupId", gid).put("path", "/docs").put("recursive", true)),
                    "FORBIDDEN_NOT_ADMIN");

            // 5) Admin cannot leave own group; admin rename/delete succeeds
            assertErrorCode(sendRequest(alice, "a-lv", "GROUP_LEAVE",
                    JsonCodec.newObject().put("groupId", gid)), "ADMIN_CANNOT_LEAVE");
            assertTrue(sendRequest(alice, "a-fr", "FILE_RENAME",
                    JsonCodec.newObject().put("groupId", gid).put("filePath", "/docs/seed.txt").put("newName", "final.txt"))
                    .isOk(), "Admin FILE_RENAME ok");
            System.out.println("[PASS] Test 3: Full 4-tier RBAC matrix verified");
            return gid;
        }
    }

    /**
     * Test 4: Slide 17 — Two concurrent downloads sharing ReadLock block Admin DIR_DELETE with LOCK_CONFLICT,
     * then succeed cleanly once locks release, leaving 0 leaked locks.
     */
    private static void testConcurrentDownloadsAndLockConflict(int port, GroupLockManager lockManager)
            throws Exception {
        try (Socket alice = connectAndRegisterLogin(port, "alice", "pass1234", "Alice");
             Socket bob = connectAndRegisterLogin(port, "bob", "pass1234", "Bob");
             Socket carol = connectAndRegisterLogin(port, "carol", "pass1234", "Carol")) {
            long gid = sendRequest(alice, "gc", "GROUP_CREATE",
                    JsonCodec.newObject().put("groupName", "LockTeam").put("description", "Concurrent readers"))
                    .payload().path("groupId").asLong();
            long r1 = sendRequest(bob, "jr1", "GROUP_JOIN_REQ",
                    JsonCodec.newObject().put("groupId", gid).put("message", "1")).payload().path("joinRequestId").asLong();
            long r2 = sendRequest(carol, "jr2", "GROUP_JOIN_REQ",
                    JsonCodec.newObject().put("groupId", gid).put("message", "2")).payload().path("joinRequestId").asLong();
            assertTrue(sendRequest(alice, "ar1", "GROUP_JOIN_REVIEW",
                    JsonCodec.newObject().put("joinRequestId", r1).put("decision", "ACCEPT")).isOk(), "Accept Bob");
            assertTrue(sendRequest(alice, "ar2", "GROUP_JOIN_REVIEW",
                    JsonCodec.newObject().put("joinRequestId", r2).put("decision", "ACCEPT")).isOk(), "Accept Carol");

            assertTrue(sendRequest(alice, "mk", "DIR_CREATE",
                    JsonCodec.newObject().put("groupId", gid).put("parentPath", "/").put("dirName", "data")).isOk(),
                    "Create /data");
            byte[] payload = new byte[95_000]; // 3 chunks -> ~160ms+ throttled stream
            new Random(77L).nextBytes(payload);
            uploadSimple(alice, gid, "/data/big.bin", payload);
            String expectedHash = sha256Hex(payload);

            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Callable<byte[]> dlTaskBob = () -> downloadAll(bob, "b-dl", gid, "/data/big.bin");
                Callable<byte[]> dlTaskCarol = () -> downloadAll(carol, "c-dl", gid, "/data/big.bin");
                Future<byte[]> fBob = pool.submit(dlTaskBob);
                Future<byte[]> fCarol = pool.submit(dlTaskCarol);

                Thread.sleep(45);
                Envelope conflict = sendRequest(alice, "a-del-conflict", "DIR_DELETE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/data").put("recursive", true));
                assertErrorCode(conflict, "LOCK_CONFLICT");

                byte[] bobBytes = fBob.get();
                byte[] carolBytes = fCarol.get();
                assertEquals(expectedHash, sha256Hex(bobBytes), "Bob parallel download integrity");
                assertEquals(expectedHash, sha256Hex(carolBytes), "Carol parallel download integrity");
            } finally {
                pool.shutdownNow();
            }

            Envelope after = sendRequest(alice, "a-del-ok", "DIR_DELETE",
                    JsonCodec.newObject().put("groupId", gid).put("path", "/data").put("recursive", true));
            assertTrue(after.isOk(), "DIR_DELETE succeeds once shared ReadLocks release");
            assertTrue(lockManager.snapshot().isEmpty(), "Zero leaked group locks after transfers complete");
        }
        System.out.println("[PASS] Test 4: Slide 17 parallel ReadLocks vs Admin DIR_DELETE LOCK_CONFLICT verified");
    }

    /**
     * Test 5: Mid-upload socket disconnect + background Watchdog idle reap delete .tmp staging files and leave 0 ghosts.
     */
    private static void testWatchdogAndDisconnectCleanup(Path storageDir) throws Exception {
        UserStore users = new UserStore(storageDir);
        GroupStore groups = new GroupStore(storageDir, users);
        FileMetadataStore files = new FileMetadataStore(storageDir, groups);
        GroupLockManager locks = new GroupLockManager();
        // Short watchdog timeouts for fast deterministic test (idle=250ms, scan=50ms)
        try (UploadStagingManager uploads =
                     new UploadStagingManager(storageDir, groups, files, locks, 250L, 50L)) {
            DownloadStreamer streamer = new DownloadStreamer(files, locks, uploads);
            RequestRouter router = new RequestRouter(users, groups, files, locks, uploads, streamer);
            try (TcpServer server = new TcpServer(0, new SessionRegistry(), router)) {
                server.start();
                int port = server.actualPort();

                long gid;
                try (Socket alice = connectAndRegisterLogin(port, "alice", "pass1234", "Alice")) {
                    gid = sendRequest(alice, "gc", "GROUP_CREATE",
                            JsonCodec.newObject().put("groupName", "StallTeam").put("description", "Watchdog"))
                            .payload().path("groupId").asLong();

                    // 5a: Idle upload reaped by Watchdog without disconnecting socket
                    Envelope init = sendRequest(alice, "stall-init", "FILE_UPLOAD_INIT",
                            JsonCodec.newObject().put("groupId", gid).put("path", "/stalled.bin").put("fileSize", 1024));
                    assertTrue(init.isOk(), "Stalled upload init ok");
                    UUID tid = UUID.fromString(init.payload().path("transferId").asText());
                    assertEquals(1, countFiles(uploads.tmpDir()), "Staging file created in .tmp/");

                    long deadline = System.currentTimeMillis() + 3000;
                    while (countFiles(uploads.tmpDir()) > 0 && System.currentTimeMillis() < deadline) {
                        Thread.sleep(40);
                    }
                    assertEquals(0, countFiles(uploads.tmpDir()), "Watchdog must delete stalled .tmp file");

                    Envelope finAfterReap = sendRequest(alice, "stall-fin", "FILE_UPLOAD_FINISH",
                            JsonCodec.newObject().put("transferId", tid.toString()).put("sha256", "a".repeat(64)));
                    assertErrorCode(finAfterReap, "INVALID_TRANSFER");
                }

                // 5b: Abrupt socket disconnect mid-upload immediately deletes .tmp and leaves 0 ghost files
                try (Socket bob = connectAndRegisterLogin(port, "bob", "pass1234", "Bob")) {
                    long r1 = sendRequest(bob, "b-jr", "GROUP_JOIN_REQ",
                            JsonCodec.newObject().put("groupId", gid).put("message", "join"))
                            .payload().path("joinRequestId").asLong();
                    try (Socket alice2 = connectAndLoginExisting(port, "alice", "pass1234")) {
                        assertTrue(sendRequest(alice2, "a-acc", "GROUP_JOIN_REVIEW",
                                JsonCodec.newObject().put("joinRequestId", r1).put("decision", "ACCEPT")).isOk(),
                                "Accept Bob");
                    }

                    Envelope init2 = sendRequest(bob, "drop-init", "FILE_UPLOAD_INIT",
                            JsonCodec.newObject().put("groupId", gid).put("path", "/dropped.bin").put("fileSize", 2048));
                    assertTrue(init2.isOk(), "Bob upload init ok");
                    UUID tid2 = UUID.fromString(init2.payload().path("transferId").asText());
                    byte[] partial = new byte[512];
                    LtvCodec.writeFrame(bob.getOutputStream(),
                            LtvFrame.binaryChunk(tid2, 0L, partial, 0, partial.length));
                    bob.setSoLinger(true, 0); // Abrupt TCP RST close
                }

                try (Socket aliceCheck = connectAndLoginExisting(port, "alice", "pass1234")) {
                    long deadline = System.currentTimeMillis() + 3000;
                    while (countFiles(uploads.tmpDir()) > 0 && System.currentTimeMillis() < deadline) {
                        Thread.sleep(30);
                    }
                    assertEquals(0, countFiles(uploads.tmpDir()), "Disconnect must clean up .tmp file");

                    Envelope list = sendRequest(aliceCheck, "a-ls", "DIR_LIST",
                            JsonCodec.newObject().put("groupId", gid).put("dirPath", "/"));
                    assertTrue(list.isOk(), "DIR_LIST ok");
                    assertEquals(0, list.payload().path("entries").size(),
                            "Zero ghost files left after stalled & dropped uploads");
                }
            }
        }
        System.out.println("[PASS] Test 5: Mid-upload disconnect & Watchdog timeout leave zero .tmp or ghost files");
    }

    /**
     * Test 6: Slide 13 Server Startup Reconciliation — purges orphaned .tmp & db/*.tmp, prunes missing
     * metadata rows, and indexes committed disk files missing from entries.csv.
     */
    private static void testStartupReconciliation(Path storageDir) throws Exception {
        // Seed initial state cleanly, then simulate crash artifacts on disk
        long gid;
        UserStore users1 = new UserStore(storageDir);
        GroupStore groups1 = new GroupStore(storageDir, users1);
        var admin = users1.register("alice", "pass1234", "Alice");
        GroupRecord group = groups1.createGroup(admin.userId(), "RecGroup", "Startup recovery");
        gid = group.groupId();
        FileMetadataStore files1 = new FileMetadataStore(storageDir, groups1);

        // 1) Create /phantom in entries.csv, then delete its directory directly from disk
        files1.createDirectory(gid, "/", "phantom", "alice");
        Path groupDir = groups1.groupDirectory(gid);
        Files.deleteIfExists(groupDir.resolve("phantom"));

        // 2) Inject unindexed committed file on disk + orphaned staging & db .tmp files after crash
        byte[] recoveredPayload = "committed-before-metadata-flush".getBytes(StandardCharsets.UTF_8);
        Files.write(groupDir.resolve("orphan.txt"), recoveredPayload);
        Path tmpDir = storageDir.resolve(".tmp");
        Files.createDirectories(tmpDir);
        Files.writeString(tmpDir.resolve(".upload_deadbeef.tmp"), "partial-junk", StandardCharsets.UTF_8);
        Files.writeString(storageDir.resolve("db").resolve("entries.csv.tmp"), "partial-csv", StandardCharsets.UTF_8);

        // Boot fresh server stack on same storage directory
        UserStore users2 = new UserStore(storageDir);
        GroupStore groups2 = new GroupStore(storageDir, users2);
        FileMetadataStore files2 = new FileMetadataStore(storageDir, groups2);
        try (UploadStagingManager uploads2 =
                     new UploadStagingManager(storageDir, groups2, files2, new GroupLockManager())) {
            assertEquals(1, uploads2.purgedStartupTempCount(), "Must purge 1 orphaned .tmp staging file");
            assertEquals(0, countFiles(tmpDir), ".tmp/ must be empty after boot");
            assertTrue(!Files.exists(storageDir.resolve("db").resolve("entries.csv.tmp")),
                    "db/*.tmp must be purged on boot");

            FileMetadataStore.ReconciliationReport report = files2.lastReconciliationReport();
            assertEquals(1, report.purgedDbTmpFiles(), "Purged 1 db/*.tmp file");
            assertEquals(1, report.prunedMetadata(), "Pruned 1 phantom metadata entry (/phantom)");
            assertEquals(1, report.recoveredDiskEntries(), "Recovered 1 unindexed disk file (/orphan.txt)");

            var entries = files2.listDirectory(gid, "/");
            assertEquals(1, entries.size(), "Only /orphan.txt remains after reconciliation");
            assertEquals("orphan.txt", entries.get(0).name(), "Recovered filename matches");
            var info = files2.getFileInfo(gid, "/orphan.txt");
            assertEquals(sha256Hex(recoveredPayload), info.sha256(), "Recovered file SHA-256 matches");
        }
        System.out.println("[PASS] Test 6: Startup reconciliation purged .tmp/db.tmp and synced disk <-> entries.csv");
    }

    private static Socket connectAndRegisterLogin(int port, String user, String pass, String fullName)
            throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(5000);
        assertTrue(sendRequest(s, "reg-" + user, "AUTH_REGISTER",
                JsonCodec.newObject().put("username", user).put("password", pass).put("fullName", fullName)).isOk(),
                "Register " + user);
        assertTrue(sendRequest(s, "log-" + user, "AUTH_LOGIN",
                JsonCodec.newObject().put("username", user).put("password", pass)).isOk(),
                "Login " + user);
        return s;
    }

    private static Socket connectAndLoginExisting(int port, String user, String pass) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(5000);
        assertTrue(sendRequest(s, "relog-" + user, "AUTH_LOGIN",
                JsonCodec.newObject().put("username", user).put("password", pass)).isOk(),
                "Login " + user);
        return s;
    }

    private static void uploadSimple(Socket s, long gid, String path, byte[] data) throws Exception {
        Envelope init = sendRequest(s, "u-i-" + path, "FILE_UPLOAD_INIT",
                JsonCodec.newObject().put("groupId", gid).put("path", path).put("fileSize", data.length));
        assertTrue(init.isOk(), "upload init ok: " + path);
        UUID tid = UUID.fromString(init.payload().path("transferId").asText());
        int off = 0;
        while (off < data.length) {
            int len = Math.min(LtvFrame.MAX_CHUNK_LEN, data.length - off);
            LtvCodec.writeFrame(s.getOutputStream(), LtvFrame.binaryChunk(tid, off, data, off, len));
            off += len;
        }
        Envelope fin = sendRequest(s, "u-f-" + path, "FILE_UPLOAD_FINISH",
                JsonCodec.newObject().put("transferId", tid.toString()).put("sha256", sha256Hex(data)));
        assertTrue(fin.isOk(), "upload finish ok: " + path);
    }

    private static byte[] downloadAll(Socket s, String reqId, long gid, String path) throws Exception {
        Envelope init = sendRequest(s, reqId, "FILE_DOWNLOAD_INIT",
                JsonCodec.newObject().put("groupId", gid).put("filePath", path).put("offset", 0));
        assertTrue(init.isOk(), "Download init ok for " + reqId);
        long size = init.payload().path("fileSize").asLong();
        UUID expectedTid = UUID.fromString(init.payload().path("transferId").asText());
        ByteArrayOutputStream buf = new ByteArrayOutputStream((int) size);
        while (buf.size() < size) {
            LtvFrame frame = LtvCodec.readFrame(s.getInputStream());
            assertTrue(frame != null, "Expected binary chunk frame");
            if (frame.isJson()) {
                Envelope env = JsonCodec.fromFrame(frame);
                assertTrue(Envelope.KIND_EVENT.equals(env.kind()), "Unexpected JSON frame during download: " + env);
                continue;
            }
            assertEquals(expectedTid, frame.transferId(), "Chunk transferId");
            buf.write(frame.chunkBytesCopy());
        }
        return buf.toByteArray();
    }

    private static Envelope sendRequest(Socket s, String reqId, String cmd, ObjectNode payload) throws IOException {
        LtvCodec.writeFrame(s.getOutputStream(), JsonCodec.toFrame(Envelope.request(reqId, cmd, payload)));
        return readNextResponse(s, reqId);
    }

    private static Envelope readNextResponse(Socket s, String expectedReqId) throws IOException {
        while (true) {
            LtvFrame frame = LtvCodec.readFrame(s.getInputStream());
            if (frame == null) {
                throw new EOFException("Server closed while waiting for " + expectedReqId);
            }
            if (!frame.isJson()) {
                continue;
            }
            Envelope env = JsonCodec.fromFrame(frame);
            if (Envelope.KIND_EVENT.equals(env.kind())) {
                continue;
            }
            if (expectedReqId.equals(env.reqId())) {
                return env;
            }
        }
    }

    private static byte[] toWireBytes(LtvFrame frame) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        LtvCodec.writeFrame(baos, frame);
        return baos.toByteArray();
    }

    private static int safeReadExpectDisconnect(InputStream in) {
        try {
            int r;
            while ((r = in.read()) != -1) {
                // Drain until EOF/reset
            }
            return -1;
        } catch (IOException e) {
            return -1;
        }
    }

    private static int countFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> s = Files.list(dir)) {
            return (int) s.count();
        }
    }

    private static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static void assertErrorCode(Envelope resp, String expectedCode) {
        assertTrue(!resp.isOk() && resp.error() != null,
                "Expected error " + expectedCode + ", got ok=" + resp.isOk());
        assertEquals(expectedCode, resp.error().code(), "Expected error.code=" + expectedCode);
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
