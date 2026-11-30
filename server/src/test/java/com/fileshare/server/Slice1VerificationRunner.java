package com.fileshare.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.ConnectionState;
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
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Pure-Java verification suite for Slice 1 (UC1: AUTH_REGISTER, AUTH_LOGIN, AUTH_LOGOUT,
 * RBAC state guards, SessionRegistry user lookup, and CSV persistence across restarts).
 */
public final class Slice1VerificationRunner {

    private Slice1VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path tempStorage = Files.createTempDirectory("slice1-verify-");
        try {
            runSuite(tempStorage);
            System.out.println("=== ALL 6 SLICE 1 TESTS PASSED ===");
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
            System.out.println("=== Running Slice 1 Verification on port " + port + " ===");

            testRegisterAndLoginHappyPath(port, registry);
            testDuplicateUsernameRejected(port);
            testInvalidLoginLeavesConnectionUnauthenticated(port);
            testStateMachineRbacGuards(port);
            testLogoutAndReLoginAsDifferentUser(port, registry);
        }

        // Test 6: Restart server with fresh UserStore pointing at same CSV directory
        testPersistenceAcrossRestart(storageDir);
    }

    private static void testRegisterAndLoginHappyPath(int port, SessionRegistry registry) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);

            Envelope regResp = send(s, "r1", "AUTH_REGISTER", registerPayload("alice", "pass1234", "Alice, Jr."));
            assertTrue(regResp.isOk(), "AUTH_REGISTER ok");
            assertEquals(1L, regResp.payload().get("userId").asLong(), "First userId");
            assertEquals("alice", regResp.payload().get("username").asText(), "Registered username");
            assertEquals("Alice, Jr.", regResp.payload().get("fullName").asText(), "Registered fullName");

            // Registration alone must keep connection CONNECTED (unauthenticated)
            ClientSession session = singleSession(registry);
            assertEquals(ConnectionState.CONNECTED, session.state(), "State after register");
            assertTrue(registry.findByUserId(1L).isEmpty(), "Not bound before login");

            Envelope loginResp = send(s, "r2", "AUTH_LOGIN", loginPayload("alice", "pass1234"));
            assertTrue(loginResp.isOk(), "AUTH_LOGIN ok");
            assertEquals(1L, loginResp.payload().get("userId").asLong(), "Login userId");
            assertEquals(ConnectionState.AUTHENTICATED, session.state(), "State after login");
            assertEquals(1L, session.userId(), "Bound session userId");
            assertEquals(1, registry.findByUserId(1L).size(), "findByUserId should return 1 session");
        }
        System.out.println("[PASS] Test 1: AUTH_REGISTER & AUTH_LOGIN happy path + user binding");
    }

    private static void testDuplicateUsernameRejected(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);

            Envelope dupExact = send(s, "r3", "AUTH_REGISTER", registerPayload("alice", "otherpass", "Another Alice"));
            assertTrue(!dupExact.isOk(), "Duplicate exact username rejected");
            assertEquals("USERNAME_TAKEN", dupExact.error().code(), "Exact duplicate code");

            Envelope dupCase = send(s, "r4", "AUTH_REGISTER", registerPayload("ALICE", "otherpass", "Upper Alice"));
            assertTrue(!dupCase.isOk(), "Duplicate case-insensitive username rejected");
            assertEquals("USERNAME_TAKEN", dupCase.error().code(), "Case-insensitive duplicate code");
        }
        System.out.println("[PASS] Test 2: Duplicate username rejected (case-insensitive)");
    }

    private static void testInvalidLoginLeavesConnectionUnauthenticated(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);

            Envelope badPass = send(s, "r5", "AUTH_LOGIN", loginPayload("alice", "wrongpass"));
            assertTrue(!badPass.isOk(), "Wrong password rejected");
            assertEquals("INVALID_CREDENTIALS", badPass.error().code(), "Wrong password code");

            // Connection remains CONNECTED: HEARTBEAT_PING and subsequent valid login must work
            Envelope ping = send(s, "r6", "HEARTBEAT_PING", JsonCodec.newObject().put("timestamp", 99L));
            assertTrue(ping.isOk(), "HEARTBEAT_PING allowed while CONNECTED");

            Envelope goodLogin = send(s, "r7", "AUTH_LOGIN", loginPayload("alice", "pass1234"));
            assertTrue(goodLogin.isOk(), "Valid login succeeds after failed attempt");
        }
        System.out.println("[PASS] Test 3: Failed login keeps connection CONNECTED");
    }

    private static void testStateMachineRbacGuards(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);

            Envelope logoutBeforeLogin = send(s, "r8", "AUTH_LOGOUT", JsonCodec.newObject());
            assertTrue(!logoutBeforeLogin.isOk(), "Logout before login denied");
            assertEquals("UNAUTHENTICATED", logoutBeforeLogin.error().code(), "Logout before login code");

            Envelope loginOk = send(s, "r9", "AUTH_LOGIN", loginPayload("alice", "pass1234"));
            assertTrue(loginOk.isOk(), "Login succeeded");

            Envelope regWhileAuth = send(s, "r10", "AUTH_REGISTER", registerPayload("charlie", "pass1234", "Charlie"));
            assertTrue(!regWhileAuth.isOk(), "Register while authenticated denied");
            assertEquals("ALREADY_AUTHENTICATED", regWhileAuth.error().code(), "Register while auth code");

            Envelope loginWhileAuth = send(s, "r11", "AUTH_LOGIN", loginPayload("alice", "pass1234"));
            assertTrue(!loginWhileAuth.isOk(), "Login while authenticated denied");
            assertEquals("ALREADY_AUTHENTICATED", loginWhileAuth.error().code(), "Login while auth code");
        }
        System.out.println("[PASS] Test 4: State-machine RBAC guards (UNAUTHENTICATED / ALREADY_AUTHENTICATED)");
    }

    private static void testLogoutAndReLoginAsDifferentUser(int port, SessionRegistry registry) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);

            assertTrue(send(s, "r12", "AUTH_REGISTER", registerPayload("bob", "bobpass", "Bob Builder")).isOk(),
                    "Register bob");
            assertTrue(send(s, "r13", "AUTH_LOGIN", loginPayload("alice", "pass1234")).isOk(), "Login alice");

            ClientSession session = singleSession(registry);
            assertEquals("alice", session.username(), "Session bound to alice");

            Envelope logout = send(s, "r14", "AUTH_LOGOUT", JsonCodec.newObject());
            assertTrue(logout.isOk(), "Logout succeeds");
            assertTrue(logout.payload().get("loggedOut").asBoolean(), "loggedOut=true");
            assertEquals(ConnectionState.CONNECTED, session.state(), "State returned to CONNECTED");
            assertTrue(session.userId() == null, "userId cleared after logout");

            Envelope loginBob = send(s, "r15", "AUTH_LOGIN", loginPayload("bob", "bobpass"));
            assertTrue(loginBob.isOk(), "Re-login as bob succeeds on same socket");
            assertEquals(2L, loginBob.payload().get("userId").asLong(), "Bob userId=2");
            assertEquals("bob", session.username(), "Session bound to bob");
        }
        System.out.println("[PASS] Test 5: AUTH_LOGOUT clears session & allows re-login");
    }

    private static void testPersistenceAcrossRestart(Path storageDir) throws Exception {
        Path usersCsv = storageDir.resolve("db").resolve("users.csv");
        assertTrue(Files.exists(usersCsv), "users.csv persisted on disk");

        UserStore reloadedStore = new UserStore(storageDir);
        assertEquals(2, reloadedStore.count(), "Reloaded 2 users from users.csv");

        GroupStore reloadedGroupStore = new GroupStore(storageDir, reloadedStore);
        FileMetadataStore reloadedFileStore = new FileMetadataStore(storageDir, reloadedGroupStore);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, reloadedGroupStore, reloadedFileStore, lockManager);
        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter(
                reloadedStore, reloadedGroupStore, reloadedFileStore, lockManager, uploadManager);
        try (TcpServer server = new TcpServer(0, registry, router)) {
            server.start();
            try (Socket s = new Socket("127.0.0.1", server.actualPort())) {
                s.setSoTimeout(3000);
                Envelope loginAlice = send(s, "r16", "AUTH_LOGIN", loginPayload("alice", "pass1234"));
                assertTrue(loginAlice.isOk(), "Alice logs in after server restart");
                assertEquals("Alice, Jr.", loginAlice.payload().get("fullName").asText(), "Quoted CSV fullName preserved");
            }
        }
        System.out.println("[PASS] Test 6: CSV persistence preserved across server restart");
    }

    private static Envelope send(Socket s, String reqId, String cmd, ObjectNode payload) throws IOException {
        LtvFrame frame = JsonCodec.toFrame(Envelope.request(reqId, cmd, payload));
        LtvCodec.writeFrame(s.getOutputStream(), frame);
        LtvFrame respFrame = LtvCodec.readFrame(s.getInputStream());
        assertTrue(respFrame != null, "Expected response frame for " + cmd);
        return JsonCodec.fromFrame(respFrame);
    }

    private static ObjectNode registerPayload(String username, String password, String fullName) {
        ObjectNode node = JsonCodec.newObject();
        node.put("username", username);
        node.put("password", password);
        node.put("fullName", fullName);
        return node;
    }

    private static ObjectNode loginPayload(String username, String password) {
        ObjectNode node = JsonCodec.newObject();
        node.put("username", username);
        node.put("password", password);
        return node;
    }

    private static ClientSession singleSession(SessionRegistry registry) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            List<ClientSession> snap = registry.snapshot();
            if (snap.size() == 1) {
                return snap.get(0);
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Expected 1 active session, got " + registry.count());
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
