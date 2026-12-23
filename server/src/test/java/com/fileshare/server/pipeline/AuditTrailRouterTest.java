package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.storage.AuditLogger;
import com.fileshare.server.storage.DownloadStreamer;
import com.fileshare.server.storage.EventRecord;
import com.fileshare.server.storage.EventStore;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupRecord;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditTrailRouterTest {

    private static final String AUDIT_HEADER =
            "timestamp,actorUserId,actorUsername,action,target,groupId,outcome,errorCode,detail";

    @TempDir
    Path tempDir;

    private UserStore userStore;
    private GroupStore groupStore;
    private FileMetadataStore fileMetadataStore;
    private EventStore eventStore;
    private PathLockManager lockManager;
    private UploadStagingManager uploadStagingManager;
    private DownloadStreamer downloadStreamer;
    private SessionRegistry registry;
    private RbacGuard rbacGuard;
    private AuditLogger auditLogger;
    private RequestRouter router;

    private UserRecord alice;
    private UserRecord bob;
    private UserRecord charlie;
    private GroupRecord alphaGroup;

    @BeforeEach
    void setUp() throws Exception {
        WireLogger.setSink(line -> {
        });
        userStore = new UserStore(tempDir);
        groupStore = new GroupStore(tempDir, userStore);
        fileMetadataStore = new FileMetadataStore(tempDir, groupStore);
        eventStore = new EventStore(tempDir);
        lockManager = new PathLockManager();
        registry = new SessionRegistry();
        uploadStagingManager = new UploadStagingManager(
                tempDir,
                groupStore,
                fileMetadataStore,
                lockManager,
                10_485_760L,
                0L,
                0L);
        uploadStagingManager.setSessionEventEmitter((connId, event) ->
                registry.findByConnId(connId).ifPresent(s -> {
                    try {
                        s.sendEnvelope(event);
                    } catch (IOException ignored) {
                    }
                }));
        downloadStreamer = new DownloadStreamer(fileMetadataStore, lockManager, uploadStagingManager, 0L);
        rbacGuard = new RbacGuard();
        auditLogger = new AuditLogger(tempDir);
        router = new RequestRouter(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                downloadStreamer,
                eventStore,
                registry,
                rbacGuard,
                auditLogger);

        alice = userStore.register("alice", "pass1234", "Alice Admin");
        bob = userStore.register("bob", "pass1234", "Bob Member");
        charlie = userStore.register("charlie", "pass1234", "Charlie Outsider");

        alphaGroup = groupStore.createGroup(alice.userId(), "Alpha", "Core workspace");
        GroupStore.CreateJoinRequestResult joinReq =
                groupStore.createJoinRequest(bob.userId(), alphaGroup.groupId(), "Please approve");
        groupStore.reviewJoinRequest(alice.userId(), joinReq.request().joinRequestId(), "ACCEPT");
    }

    @AfterEach
    void tearDown() {
        try {
            registry.closeAll();
        } finally {
            try {
                uploadStagingManager.close();
            } finally {
                WireLogger.resetSink();
            }
        }
    }

    @Test
    void auditFileStartsWithHeaderOnlyAfterSetup() throws IOException {
        List<String> lines = auditLines();
        assertEquals(1, lines.size(), "Setup (direct store calls) must not produce audit rows");
        assertEquals(AUDIT_HEADER, lines.get(0));
    }

    @Test
    void authRegisterIsAuditedWithoutEverLoggingThePassword() throws Exception {
        ClientSession session = newNegotiatedSession();

        try (RequestRouter.RouteResult ok = router.route(session, Envelope.request(
                "reg-1", "AUTH_REGISTER",
                JsonCodec.newObject()
                        .put("username", "dave")
                        .put("password", "SuperSecret123")
                        .put("fullName", "Dave New")))) {
            assertTrue(ok.response().isOk());
        }
        try (RequestRouter.RouteResult dup = router.route(session, Envelope.request(
                "reg-2", "AUTH_REGISTER",
                JsonCodec.newObject()
                        .put("username", "dave")
                        .put("password", "SuperSecret123")
                        .put("fullName", "Dave Again")))) {
            assertErrorCode(dup.response(), "USERNAME_TAKEN");
        }

        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(2, entries.size());
        AuditLogger.AuditEntry okRow = entries.get(0);
        assertEquals("AUTH_REGISTER", okRow.action());
        assertEquals("OK", okRow.outcome());
        assertEquals("dave", okRow.actorUsername(), "actorUsername must come from payload pre-auth");
        assertEquals("dave", okRow.target());
        assertEquals("", okRow.errorCode());

        AuditLogger.AuditEntry dupRow = entries.get(1);
        assertEquals("ERROR", dupRow.outcome(), "USERNAME_TAKEN is a business error, not an RBAC denial");
        assertEquals("USERNAME_TAKEN", dupRow.errorCode());

        assertFalse(rawAuditFileText().contains("SuperSecret123"), "Raw password must never hit audit.csv");
    }

    @Test
    void authLoginIsAuditedWithoutEverLoggingThePassword() throws Exception {
        ClientSession session = newNegotiatedSession();

        try (RequestRouter.RouteResult bad = router.route(session, Envelope.request(
                "login-bad", "AUTH_LOGIN",
                JsonCodec.newObject().put("username", "alice").put("password", "wrongPass99")))) {
            assertErrorCode(bad.response(), "INVALID_CREDENTIALS");
        }
        try (RequestRouter.RouteResult good = router.route(session, Envelope.request(
                "login-ok", "AUTH_LOGIN",
                JsonCodec.newObject().put("username", "alice").put("password", "pass1234")))) {
            assertTrue(good.response().isOk());
        }

        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(2, entries.size());
        AuditLogger.AuditEntry badRow = entries.get(0);
        assertEquals("AUTH_LOGIN", badRow.action());
        assertEquals("ERROR", badRow.outcome());
        assertEquals("INVALID_CREDENTIALS", badRow.errorCode());
        assertEquals("alice", badRow.actorUsername());

        AuditLogger.AuditEntry okRow = entries.get(1);
        assertEquals("OK", okRow.outcome());
        assertEquals("alice", okRow.actorUsername());
        assertEquals(alice.userId(), okRow.actorUserId(), "actorUserId captured from session after login");

        String raw = rawAuditFileText();
        assertFalse(raw.contains("pass1234"), "Raw password must never hit audit.csv");
        assertFalse(raw.contains("wrongPass99"), "Raw password must never hit audit.csv");
    }

    @Test
    void handshakeRequiredAndUnauthenticatedDenialsAreAudited() throws Exception {
        ClientSession session = newConnectedSession();
        try (RequestRouter.RouteResult preHello = router.route(
                session, Envelope.request("gc-1", "GROUP_CREATE", JsonCodec.newObject().put("groupName", "X")))) {
            assertErrorCode(preHello.response(), "HANDSHAKE_REQUIRED");
        }

        session.markNegotiated();
        try (RequestRouter.RouteResult unauth = router.route(
                session, Envelope.request("gc-2", "GROUP_CREATE", JsonCodec.newObject().put("groupName", "X")))) {
            assertErrorCode(unauth.response(), "UNAUTHENTICATED");
        }

        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(2, entries.size());
        assertEquals("GROUP_CREATE", entries.get(0).action());
        assertEquals("DENIED", entries.get(0).outcome());
        assertEquals("HANDSHAKE_REQUIRED", entries.get(0).errorCode());
        assertEquals("DENIED", entries.get(1).outcome());
        assertEquals("UNAUTHENTICATED", entries.get(1).errorCode());
    }

    @Test
    void authLogoutCapturesActorBeforeSessionIsCleared() throws Exception {
        ClientSession session = newNegotiatedSession();
        login(session, "bob", "pass1234");
        try (RequestRouter.RouteResult logout = router.route(
                session, Envelope.request("lo-1", "AUTH_LOGOUT", JsonCodec.newObject()))) {
            assertTrue(logout.response().isOk());
        }
        assertFalse(session.isAuthenticated(), "logout must clear the session");

        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(2, entries.size(), "login + logout must both be audited");
        AuditLogger.AuditEntry logoutRow = entries.get(1);
        assertEquals("AUTH_LOGOUT", logoutRow.action());
        assertEquals("OK", logoutRow.outcome());
        assertEquals(bob.userId(), logoutRow.actorUserId(), "actor must be captured before logout clears session");
        assertEquals("bob", logoutRow.actorUsername());
    }

    @Test
    void changePasswordIsAuditedWithoutEverLoggingPasswords() throws Exception {
        ClientSession session = newNegotiatedSession();
        login(session, "bob", "pass1234");

        try (RequestRouter.RouteResult bad = router.route(session, Envelope.request(
                "pw-bad", "AUTH_CHANGE_PASSWORD",
                JsonCodec.newObject().put("oldPassword", "wrongOld").put("newPassword", "newSecret77")))) {
            assertErrorCode(bad.response(), "INVALID_CREDENTIALS");
        }
        try (RequestRouter.RouteResult good = router.route(session, Envelope.request(
                "pw-ok", "AUTH_CHANGE_PASSWORD",
                JsonCodec.newObject().put("oldPassword", "pass1234").put("newPassword", "newSecret77")))) {
            assertTrue(good.response().isOk());
        }

        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(3, entries.size(), "login + failed change + ok change");
        AuditLogger.AuditEntry badRow = entries.get(1);
        assertEquals("AUTH_CHANGE_PASSWORD", badRow.action());
        assertEquals("ERROR", badRow.outcome());
        assertEquals("INVALID_CREDENTIALS", badRow.errorCode());
        AuditLogger.AuditEntry okRow = entries.get(2);
        assertEquals("OK", okRow.outcome());
        assertEquals(bob.userId(), okRow.actorUserId());

        String raw = rawAuditFileText();
        assertFalse(raw.contains("pass1234"));
        assertFalse(raw.contains("wrongOld"));
        assertFalse(raw.contains("newSecret77"), "New password must never hit audit.csv");
    }

    @Test
    void groupCreateIsAuditedForOkAndBadRequest() throws Exception {
        ClientSession session = newNegotiatedSession();
        login(session, "alice", "pass1234");

        try (RequestRouter.RouteResult ok = router.route(session, Envelope.request(
                "gc-ok", "GROUP_CREATE", JsonCodec.newObject().put("groupName", "Gamma")))) {
            assertTrue(ok.response().isOk());
        }
        try (RequestRouter.RouteResult bad = router.route(
                session, Envelope.request("gc-bad", "GROUP_CREATE", JsonCodec.newObject()))) {
            assertErrorCode(bad.response(), "BAD_REQUEST");
        }

        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(3, entries.size(), "login + create ok + create bad");
        AuditLogger.AuditEntry okRow = entries.get(1);
        assertEquals("GROUP_CREATE", okRow.action());
        assertEquals("OK", okRow.outcome());
        assertEquals("Gamma", okRow.target());
        assertEquals(0L, okRow.groupId(), "GROUP_CREATE payload carries no groupId; group is created by the server");
        assertEquals(alice.userId(), okRow.actorUserId());

        AuditLogger.AuditEntry badRow = entries.get(2);
        assertEquals("GROUP_CREATE", badRow.action());
        assertEquals("ERROR", badRow.outcome());
        assertEquals("BAD_REQUEST", badRow.errorCode());
    }

    @Test
    void entryDeleteByPlainMemberIsAuditedAsForbiddenNotAdmin() throws Exception {
        ClientSession session = newNegotiatedSession();
        login(session, "bob", "pass1234");

        try (RequestRouter.RouteResult denied = router.route(session, Envelope.request(
                "ed-1", "ENTRY_DELETE",
                JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("path", "/docs")))) {
            assertErrorCode(denied.response(), "FORBIDDEN_NOT_ADMIN");
        }

        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(2, entries.size());
        AuditLogger.AuditEntry row = entries.get(1);
        assertEquals("ENTRY_DELETE", row.action());
        assertEquals("DENIED", row.outcome());
        assertEquals("FORBIDDEN_NOT_ADMIN", row.errorCode());
        assertEquals(alphaGroup.groupId(), row.groupId());
        assertEquals("/docs", row.target());
        assertEquals(bob.userId(), row.actorUserId());
    }

    @Test
    void uploadAndDownloadInitAreAuditedForOkAndDenied() throws Exception {
        ClientSession bobSession = newNegotiatedSession();
        login(bobSession, "bob", "pass1234");
        long gid = alphaGroup.groupId();

        // Upload OK row
        UUID uploadId;
        try (RequestRouter.RouteResult up = router.route(bobSession, Envelope.request(
                "up-1", "FILE_UPLOAD_INIT",
                JsonCodec.newObject().put("groupId", gid).put("path", "/audit.bin").put("fileSize", 4L)))) {
            assertTrue(up.response().isOk());
            uploadId = UUID.fromString(up.response().payload().get("transferId").asText());
        }
        assertTrue(router.handleBinaryChunk(bobSession, LtvFrame.binaryChunk(uploadId, 0L, new byte[]{1, 2, 3, 4})).isEmpty());
        try (RequestRouter.RouteResult fin = router.route(bobSession, Envelope.request(
                "fin-1", "FILE_UPLOAD_FINISH",
                JsonCodec.newObject().put("transferId", uploadId.toString()).put("sha256", sha256Hex(new byte[]{1, 2, 3, 4}))))) {
            assertTrue(fin.response().isOk());
        }

        // Download OK row (file now exists)
        try (RequestRouter.RouteResult dl = router.route(bobSession, Envelope.request(
                "dl-1", "FILE_DOWNLOAD_INIT",
                JsonCodec.newObject().put("groupId", gid).put("path", "/audit.bin")))) {
            assertTrue(dl.response().isOk());
        }

        // Outsider download denial row
        ClientSession charlieSession = newNegotiatedSession();
        login(charlieSession, "charlie", "pass1234");
        try (RequestRouter.RouteResult denied = router.route(charlieSession, Envelope.request(
                "dl-2", "FILE_DOWNLOAD_INIT",
                JsonCodec.newObject().put("groupId", gid).put("path", "/audit.bin")))) {
            assertErrorCode(denied.response(), "FORBIDDEN_NOT_MEMBER");
        }

        // Upload init denial row for outsider
        try (RequestRouter.RouteResult deniedUp = router.route(charlieSession, Envelope.request(
                "up-2", "FILE_UPLOAD_INIT",
                JsonCodec.newObject().put("groupId", gid).put("path", "/evil.bin").put("fileSize", 1L)))) {
            assertErrorCode(deniedUp.response(), "FORBIDDEN_NOT_MEMBER");
        }

        List<AuditLogger.AuditEntry> entries = auditEntries();
        // login bob, up init, up finish, dl init, login charlie, dl denied, up denied
        assertEquals(7, entries.size());

        AuditLogger.AuditEntry upRow = entries.get(1);
        assertEquals("FILE_UPLOAD_INIT", upRow.action());
        assertEquals("OK", upRow.outcome());
        assertEquals("/audit.bin", upRow.target());
        assertEquals(gid, upRow.groupId());

        AuditLogger.AuditEntry dlRow = entries.get(3);
        assertEquals("FILE_DOWNLOAD_INIT", dlRow.action());
        assertEquals("OK", dlRow.outcome());
        assertEquals("/audit.bin", dlRow.target());

        AuditLogger.AuditEntry dlDenied = entries.get(5);
        assertEquals("FILE_DOWNLOAD_INIT", dlDenied.action());
        assertEquals("DENIED", dlDenied.outcome());
        assertEquals("FORBIDDEN_NOT_MEMBER", dlDenied.errorCode());
        assertEquals("charlie", dlDenied.actorUsername());

        AuditLogger.AuditEntry upDenied = entries.get(6);
        assertEquals("FILE_UPLOAD_INIT", upDenied.action());
        assertEquals("DENIED", upDenied.outcome());
        assertEquals("FORBIDDEN_NOT_MEMBER", upDenied.errorCode());
    }

    @Test
    void unauthenticatedAndFailedUploadChunksAreAudited() throws Exception {
        ClientSession guest = newNegotiatedSession();
        LtvFrame chunk = LtvFrame.binaryChunk(UUID.randomUUID(), 0L, new byte[]{1, 2, 3});
        assertErrorCode(router.handleBinaryChunk(guest, chunk).orElseThrow(), "UNAUTHENTICATED");

        ClientSession bobSession = newNegotiatedSession();
        login(bobSession, "bob", "pass1234");
        UUID upId;
        try (RequestRouter.RouteResult up = router.route(bobSession, Envelope.request(
                "up-1", "FILE_UPLOAD_INIT",
                JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("path", "/bad.bin").put("fileSize", 10L)))) {
            upId = UUID.fromString(up.response().payload().get("transferId").asText());
        }
        // Bad offset -> FileStoreException path
        assertErrorCode(router.handleBinaryChunk(bobSession, LtvFrame.binaryChunk(upId, 5L, new byte[]{1, 2})).orElseThrow(), "INVALID_OFFSET");

        List<AuditLogger.AuditEntry> entries = auditEntries();
        // guest chunk, login, upload init, chunk error
        assertEquals(4, entries.size());

        AuditLogger.AuditEntry guestChunk = entries.get(0);
        assertEquals("UPLOAD_CHUNK", guestChunk.action());
        assertEquals("DENIED", guestChunk.outcome());
        assertEquals("UNAUTHENTICATED", guestChunk.errorCode());

        AuditLogger.AuditEntry badChunk = entries.get(3);
        assertEquals("UPLOAD_CHUNK", badChunk.action());
        assertEquals("ERROR", badChunk.outcome());
        assertEquals("INVALID_OFFSET", badChunk.errorCode());
        assertEquals(upId.toString(), badChunk.target());
    }

    @Test
    void helloAndHeartbeatPingAreNeverAudited() throws Exception {
        ClientSession session = newConnectedSession();
        try (RequestRouter.RouteResult hello = router.route(
                session, Envelope.request("h-1", "HELLO", JsonCodec.newObject().put("protocolVersion", 2)))) {
            assertTrue(hello.response().isOk());
        }
        try (RequestRouter.RouteResult hb = router.route(
                session, Envelope.request("hb-1", "HEARTBEAT_PING", JsonCodec.newObject()))) {
            assertTrue(hb.response().isOk());
        }
        assertTrue(auditEntries().isEmpty(), "HELLO/HEARTBEAT_PING must not be audited");
    }

    @Test
    void unknownCommandIsAuditedAsDenied() throws Exception {
        ClientSession session = newConnectedSession();
        try (RequestRouter.RouteResult res = router.route(
                session, Envelope.request("u-1", "TOTALLY_BOGUS", JsonCodec.newObject()))) {
            assertErrorCode(res.response(), "UNKNOWN_COMMAND");
        }
        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertEquals(1, entries.size());
        assertEquals("TOTALLY_BOGUS", entries.get(0).action());
        assertEquals("DENIED", entries.get(0).outcome());
        assertEquals("UNKNOWN_COMMAND", entries.get(0).errorCode());
    }

    @Test
    void eventSyncOutputIsCompletelyUntouchedByAuditLogging() throws Exception {
        // Seed one event for bob directly in the EventStore, pre-audit.
        EventRecord seeded = eventStore.recordEvent(bob.userId(), "GROUP_FILE_ADDED", "{\"groupId\":1,\"path\":\"/seed.bin\"}");
        EventStore.SyncResult before = eventStore.syncEvents(bob.userId(), 0L, 100);
        assertEquals(1, before.events().size());
        String seededPayloadJson = seeded.payloadJson();

        // Route audited commands that legitimately produce exactly one new event for bob.
        ClientSession session = newNegotiatedSession();
        login(session, "alice", "pass1234");
        try (RequestRouter.RouteResult dir = router.route(session, Envelope.request(
                "dc-1", "DIR_CREATE",
                JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("path", "/audit-dir")))) {
            assertTrue(dir.response().isOk());
        }
        // EVENT_SYNC over the wire as well (audited itself, but must not perturb EventStore).
        try (RequestRouter.RouteResult sync = router.route(session, Envelope.request(
                "sync-1", "EVENT_SYNC",
                JsonCodec.newObject().put("afterEventId", 0L).put("limit", 100)))) {
            assertTrue(sync.response().isOk());
        }

        EventStore.SyncResult after = eventStore.syncEvents(bob.userId(), 0L, 100);
        assertEquals(2, after.events().size(), "Only the legit DIR_CREATE event may be added");
        EventRecord first = after.events().get(0);
        assertEquals(seeded.eventId(), first.eventId());
        assertEquals("GROUP_FILE_ADDED", first.eventName());
        assertEquals(seededPayloadJson, first.payloadJson(), "Pre-existing event payload must be byte-identical");
        EventRecord second = after.events().get(1);
        assertEquals("GROUP_DIR_CREATED", second.eventName());

        for (EventRecord rec : after.events()) {
            assertFalse(rec.eventName().contains("AUDIT"), "No audit rows may leak into the event stream");
            assertFalse(rec.payloadJson().contains("audit.csv"), "No audit file references in event payloads");
        }

        // The audit log itself recorded the routed commands (register of activity is separate from events).
        List<AuditLogger.AuditEntry> entries = auditEntries();
        assertTrue(entries.stream().anyMatch(e -> "DIR_CREATE".equals(e.action())));
        assertTrue(entries.stream().anyMatch(e -> "EVENT_SYNC".equals(e.action())));
    }

    private void login(ClientSession session, String username, String password) throws Exception {
        try (RequestRouter.RouteResult res = router.route(
                session,
                Envelope.request("login-" + username, "AUTH_LOGIN",
                        JsonCodec.newObject().put("username", username).put("password", password)))) {
            assertTrue(res.response().isOk(), "login " + username + " must succeed");
        }
    }

    private List<AuditLogger.AuditEntry> auditEntries() {
        return AuditLogger.readLast(tempDir, 1000);
    }

    private String rawAuditFileText() throws IOException {
        return Files.readString(tempDir.resolve("db").resolve("audit.csv"), StandardCharsets.UTF_8);
    }

    private List<String> auditLines() throws IOException {
        return Files.readAllLines(tempDir.resolve("db").resolve("audit.csv"), StandardCharsets.UTF_8);
    }

    private ClientSession newConnectedSession() {
        ClientSession session = new ClientSession(registry.nextConnectionId(), new Socket(), registry, router);
        registry.register(session);
        return session;
    }

    private ClientSession newNegotiatedSession() {
        ClientSession session = newConnectedSession();
        session.markNegotiated();
        return session;
    }

    private static void assertErrorCode(Envelope response, String expectedCode) {
        assertFalse(response.isOk());
        if (Envelope.KIND_EVENT.equals(response.kind())) {
            assertEquals(expectedCode, response.payload().get("code").asText());
        } else {
            assertEquals(expectedCode, response.error().code());
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }
}
