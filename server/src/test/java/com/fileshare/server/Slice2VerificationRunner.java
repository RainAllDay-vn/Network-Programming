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
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Pure-Java verification suite for Slice 2 (UC2 & UC3: GROUP_CREATE, GROUP_LIST,
 * GROUP_JOIN_REQ, GROUP_JOIN_REVIEW, GROUP_JOIN_LIST, GROUP_MEMBERS, GROUP_LEAVE,
 * real-time push events, RBAC checks, and CSV persistence across restarts).
 */
public final class Slice2VerificationRunner {

    private Slice2VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        Path tempStorage = Files.createTempDirectory("slice2-verify-");
        try {
            runSuite(tempStorage);
            System.out.println("=== ALL 6 SLICE 2 TESTS PASSED ===");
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
            System.out.println("=== Running Slice 2 Verification on port " + port + " ===");

            try (Socket alice = connectAndLogin(port, "alice", "pass1234", "Alice Admin");
                 Socket bob = connectAndLogin(port, "bob", "pass1234", "Bob Member");
                 Socket charlie = connectAndLogin(port, "charlie", "pass1234", "Charlie Applicant");
                 Socket guest = new Socket("127.0.0.1", port)) {
                guest.setSoTimeout(3000);

                long groupId = testGroupCreateAndUnauthenticatedGuard(alice, guest, storageDir);
                testGroupListAllAndMyGroups(alice, bob, groupId);
                long bobReqId = testJoinRequestAndPushToAdmin(alice, bob, groupId);
                long charlieReqId = testJoinReviewRbacAndAcceptRejectEvents(
                        alice, bob, charlie, groupId, bobReqId);
                testMembersRosterAndLeaveRules(alice, bob, charlie, groupId, charlieReqId);
            }
        }

        testPersistenceAcrossRestart(storageDir);
    }

    private static long testGroupCreateAndUnauthenticatedGuard(Socket alice, Socket guest, Path storageDir)
            throws IOException {
        Envelope guestCreate = sendRequest(guest, "g1", "GROUP_CREATE",
                JsonCodec.newObject().put("groupName", "Denied").put("description", "Nope"));
        assertTrue(!guestCreate.isOk(), "Guest GROUP_CREATE rejected");
        assertEquals("UNAUTHENTICATED", guestCreate.error().code(), "Guest error code");

        ObjectNode createPayload = JsonCodec.newObject();
        createPayload.put("groupName", "Project Alpha");
        createPayload.put("description", "Shared team, files");
        Envelope resp = sendRequest(alice, "a1", "GROUP_CREATE", createPayload);

        assertTrue(resp.isOk(), "GROUP_CREATE ok");
        long groupId = resp.payload().get("groupId").asLong();
        assertEquals(1L, groupId, "First groupId");
        assertEquals("ADMIN", resp.payload().get("role").asText(), "Creator becomes ADMIN");
        assertTrue(Files.isDirectory(storageDir.resolve("groups").resolve("1")),
                "Physical group directory created");
        System.out.println("[PASS] Test 1: GROUP_CREATE auto-assigns ADMIN & creates group directory");
        return groupId;
    }

    private static void testGroupListAllAndMyGroups(Socket alice, Socket bob, long groupId) throws IOException {
        Envelope bobAll = sendRequest(bob, "b1", "GROUP_LIST", JsonCodec.newObject().put("filter", "ALL"));
        assertTrue(bobAll.isOk(), "Bob GROUP_LIST ALL ok");
        JsonNode allGroups = bobAll.payload().get("groups");
        assertEquals(1, allGroups.size(), "One group visible in ALL");
        assertEquals(groupId, allGroups.get(0).get("groupId").asLong(), "Group id");
        assertEquals("NONE", allGroups.get(0).get("role").asText(), "Bob role is NONE");
        assertEquals("alice", allGroups.get(0).get("adminName").asText(), "Admin name is alice");

        Envelope bobMine = sendRequest(bob, "b2", "GROUP_LIST", JsonCodec.newObject().put("filter", "MY_GROUPS"));
        assertTrue(bobMine.isOk(), "Bob GROUP_LIST MY_GROUPS ok");
        assertEquals(0, bobMine.payload().get("groups").size(), "Bob has 0 groups before joining");

        Envelope aliceMine = sendRequest(alice, "a2", "GROUP_LIST", JsonCodec.newObject().put("filter", "MY_GROUPS"));
        assertEquals(1, aliceMine.payload().get("groups").size(), "Alice sees 1 group");
        assertEquals("ADMIN", aliceMine.payload().get("groups").get(0).get("role").asText(), "Alice role is ADMIN");
        System.out.println("[PASS] Test 2: GROUP_LIST (ALL vs MY_GROUPS) reports accurate roles");
    }

    private static long testJoinRequestAndPushToAdmin(Socket alice, Socket bob, long groupId) throws IOException {
        ObjectNode reqPayload = JsonCodec.newObject();
        reqPayload.put("groupId", groupId);
        reqPayload.put("message", "Please add me, Alice!");

        Envelope bobResp = sendRequest(bob, "b3", "GROUP_JOIN_REQ", reqPayload);
        assertTrue(bobResp.isOk(), "Bob GROUP_JOIN_REQ ok");
        assertEquals("PENDING", bobResp.payload().get("status").asText(), "Join request status PENDING");
        long joinReqId = bobResp.payload().get("joinRequestId").asLong();

        // Admin Alice must receive real-time push EVENT: JOIN_REQUESTED
        Envelope adminEvent = readFrameAsEnvelope(alice);
        assertEquals(Envelope.KIND_EVENT, adminEvent.kind(), "Expected EVENT frame on admin socket");
        assertEquals("JOIN_REQUESTED", adminEvent.event(), "Expected JOIN_REQUESTED event");
        assertEquals(joinReqId, adminEvent.payload().get("joinRequestId").asLong(), "Event joinRequestId");
        assertEquals("bob", adminEvent.payload().get("applicantUsername").asText(), "Event applicant");

        // Duplicate pending request must be rejected
        Envelope dupResp = sendRequest(bob, "b4", "GROUP_JOIN_REQ", reqPayload);
        assertTrue(!dupResp.isOk(), "Duplicate join request rejected");
        assertEquals("ALREADY_EXISTS", dupResp.error().code(), "Duplicate pending code");

        // Alice (already member/admin) cannot request to join her own group
        Envelope selfJoin = sendRequest(alice, "a3", "GROUP_JOIN_REQ", JsonCodec.newObject().put("groupId", groupId));
        assertTrue(!selfJoin.isOk(), "Admin join request rejected");
        assertEquals("ALREADY_MEMBER", selfJoin.error().code(), "Already member code");

        System.out.println("[PASS] Test 3: GROUP_JOIN_REQ creates PENDING request & pushes JOIN_REQUESTED to Admin");
        return joinReqId;
    }

    private static long testJoinReviewRbacAndAcceptRejectEvents(
            Socket alice, Socket bob, Socket charlie, long groupId, long bobReqId) throws IOException {
        // Non-admin (Bob) trying to review must get FORBIDDEN_NOT_ADMIN
        ObjectNode badReview = JsonCodec.newObject().put("joinRequestId", bobReqId).put("decision", "ACCEPT");
        Envelope forbidden = sendRequest(bob, "b5", "GROUP_JOIN_REVIEW", badReview);
        assertTrue(!forbidden.isOk(), "Non-admin review denied");
        assertEquals("FORBIDDEN_NOT_ADMIN", forbidden.error().code(), "Expected FORBIDDEN_NOT_ADMIN");

        // Charlie also submits a join request (Alice receives JOIN_REQUESTED)
        Envelope charlieReq = sendRequest(charlie, "c1", "GROUP_JOIN_REQ",
                JsonCodec.newObject().put("groupId", groupId).put("message", "Hi"));
        assertTrue(charlieReq.isOk(), "Charlie join request ok");
        long charlieReqId = charlieReq.payload().get("joinRequestId").asLong();
        Envelope adminEv2 = readFrameAsEnvelope(alice);
        assertEquals("JOIN_REQUESTED", adminEv2.event(), "Second JOIN_REQUESTED event");

        // Admin checks GROUP_JOIN_LIST (2 pending requests)
        Envelope pendingList = sendRequest(alice, "a4", "GROUP_JOIN_LIST",
                JsonCodec.newObject().put("groupId", groupId));
        assertTrue(pendingList.isOk(), "GROUP_JOIN_LIST ok");
        assertEquals(2, pendingList.payload().get("requests").size(), "2 pending requests");

        // Alice accepts Bob -> Bob receives JOIN_ACCEPTED
        Envelope acceptResp = sendRequest(alice, "a5", "GROUP_JOIN_REVIEW",
                JsonCodec.newObject().put("joinRequestId", bobReqId).put("decision", "ACCEPT"));
        assertTrue(acceptResp.isOk(), "Accept Bob ok");
        assertEquals("ACCEPTED", acceptResp.payload().get("status").asText(), "Status ACCEPTED");

        Envelope bobEv = readFrameAsEnvelope(bob);
        assertEquals(Envelope.KIND_EVENT, bobEv.kind(), "Bob receives EVENT");
        assertEquals("JOIN_ACCEPTED", bobEv.event(), "Bob receives JOIN_ACCEPTED");
        assertEquals(groupId, bobEv.payload().get("groupId").asLong(), "Accepted groupId");

        // Alice rejects Charlie -> Charlie receives JOIN_REJECTED and remains non-member
        Envelope rejectResp = sendRequest(alice, "a6", "GROUP_JOIN_REVIEW",
                JsonCodec.newObject().put("joinRequestId", charlieReqId).put("decision", "REJECT"));
        assertTrue(rejectResp.isOk(), "Reject Charlie ok");
        assertEquals("REJECTED", rejectResp.payload().get("status").asText(), "Status REJECTED");

        Envelope charlieEv = readFrameAsEnvelope(charlie);
        assertEquals("JOIN_REJECTED", charlieEv.event(), "Charlie receives JOIN_REJECTED");

        Envelope charlieMine = sendRequest(charlie, "c2", "GROUP_LIST",
                JsonCodec.newObject().put("filter", "MY_GROUPS"));
        assertEquals(0, charlieMine.payload().get("groups").size(), "Rejected Charlie is not a member");

        System.out.println("[PASS] Test 4: GROUP_JOIN_REVIEW enforces Admin RBAC & pushes JOIN_ACCEPTED/REJECTED");
        return charlieReqId;
    }

    private static void testMembersRosterAndLeaveRules(
            Socket alice, Socket bob, Socket charlie, long groupId, long unusedCharlieReqId) throws IOException {
        // Non-member Charlie cannot list group members
        Envelope charlieMembers = sendRequest(charlie, "c3", "GROUP_MEMBERS",
                JsonCodec.newObject().put("groupId", groupId));
        assertTrue(!charlieMembers.isOk(), "Non-member GROUP_MEMBERS denied");
        assertEquals("FORBIDDEN_NOT_MEMBER", charlieMembers.error().code(), "Expected FORBIDDEN_NOT_MEMBER");

        // Member Bob sees Alice (ADMIN) and Bob (MEMBER)
        Envelope bobMembers = sendRequest(bob, "b6", "GROUP_MEMBERS",
                JsonCodec.newObject().put("groupId", groupId));
        assertTrue(bobMembers.isOk(), "Bob GROUP_MEMBERS ok");
        JsonNode members = bobMembers.payload().get("members");
        assertEquals(2, members.size(), "2 members in group");
        assertEquals("ADMIN", members.get(0).get("role").asText(), "Admin listed first");
        assertEquals("MEMBER", members.get(1).get("role").asText(), "Bob listed as MEMBER");

        // Admin Alice cannot leave group
        Envelope adminLeave = sendRequest(alice, "a7", "GROUP_LEAVE",
                JsonCodec.newObject().put("groupId", groupId));
        assertTrue(!adminLeave.isOk(), "Admin leave denied");
        assertEquals("ADMIN_CANNOT_LEAVE", adminLeave.error().code(), "Expected ADMIN_CANNOT_LEAVE");

        // Member Bob leaves cleanly -> loses GROUP_MEMBERS access
        Envelope bobLeave = sendRequest(bob, "b7", "GROUP_LEAVE",
                JsonCodec.newObject().put("groupId", groupId));
        assertTrue(bobLeave.isOk(), "Member leave ok");

        Envelope bobAfterLeave = sendRequest(bob, "b8", "GROUP_MEMBERS",
                JsonCodec.newObject().put("groupId", groupId));
        assertEquals("FORBIDDEN_NOT_MEMBER", bobAfterLeave.error().code(), "Bob lost access after leave");

        System.out.println("[PASS] Test 5: GROUP_MEMBERS & GROUP_LEAVE enforce membership & Admin guard");
    }

    private static void testPersistenceAcrossRestart(Path storageDir) throws Exception {
        assertTrue(Files.exists(storageDir.resolve("db").resolve("groups.csv")), "groups.csv exists");
        assertTrue(Files.exists(storageDir.resolve("db").resolve("memberships.csv")), "memberships.csv exists");
        assertTrue(Files.exists(storageDir.resolve("db").resolve("join_requests.csv")), "join_requests.csv exists");

        UserStore users = new UserStore(storageDir);
        GroupStore groups = new GroupStore(storageDir, users);
        FileMetadataStore fileStore = new FileMetadataStore(storageDir, groups);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(storageDir, groups, fileStore, lockManager);
        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter(users, groups, fileStore, lockManager, uploadManager);

        try (TcpServer server = new TcpServer(0, registry, router)) {
            server.start();
            try (Socket alice = loginOnly(server.actualPort(), "alice", "pass1234")) {
                Envelope listResp = sendRequest(alice, "r-re", "GROUP_LIST",
                        JsonCodec.newObject().put("filter", "MY_GROUPS"));
                assertTrue(listResp.isOk(), "Reloaded GROUP_LIST ok");
                assertEquals(1, listResp.payload().get("groups").size(), "Reloaded 1 group");
                assertEquals("Project Alpha", listResp.payload().get("groups").get(0).get("name").asText(),
                        "Reloaded group name");
                assertEquals("Shared team, files",
                        listResp.payload().get("groups").get(0).get("description").asText(),
                        "Reloaded CSV quoted description");
            }
        }
        System.out.println("[PASS] Test 6: Group CSV persistence preserved across server restart");
    }

    private static Socket connectAndLogin(int port, String username, String password, String fullName)
            throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(3000);

        ObjectNode reg = JsonCodec.newObject();
        reg.put("username", username);
        reg.put("password", password);
        reg.put("fullName", fullName);
        assertTrue(sendRequest(s, "reg-" + username, "AUTH_REGISTER", reg).isOk(), "Register " + username);

        ObjectNode login = JsonCodec.newObject();
        login.put("username", username);
        login.put("password", password);
        assertTrue(sendRequest(s, "log-" + username, "AUTH_LOGIN", login).isOk(), "Login " + username);
        return s;
    }

    private static Socket loginOnly(int port, String username, String password) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(3000);
        ObjectNode login = JsonCodec.newObject();
        login.put("username", username);
        login.put("password", password);
        assertTrue(sendRequest(s, "log-" + username, "AUTH_LOGIN", login).isOk(), "Login " + username);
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
