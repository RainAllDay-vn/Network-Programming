package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.WireLogger;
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

import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RbacGuardAndRouterTest {

    @TempDir
    Path tempDir;

    private GroupStore groupStore;
    private GroupLockManager lockManager;
    private UploadStagingManager uploadStagingManager;
    private SessionRegistry registry;
    private RbacGuard rbacGuard;
    private RequestRouter router;

    private UserRecord alice;
    private UserRecord bob;
    private UserRecord charlie;
    private GroupRecord alphaGroup;

    @BeforeEach
    void setUp() throws Exception {
        WireLogger.setSink(line -> {
        });
        UserStore userStore = new UserStore(tempDir);
        groupStore = new GroupStore(tempDir, userStore);
        FileMetadataStore fileMetadataStore = new FileMetadataStore(tempDir, groupStore);
        lockManager = new GroupLockManager();
        uploadStagingManager = new UploadStagingManager(tempDir, groupStore, fileMetadataStore, lockManager, 0L, 0L);
        registry = new SessionRegistry();
        rbacGuard = new RbacGuard();
        router = new RequestRouter(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager);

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
    void nonRequestEnvelopeRoutedDirectlyReturnsBadRequest() {
        ClientSession guest = newGuestSession();

        Envelope eventEnv = Envelope.event("JOIN_ACCEPTED", JsonCodec.newObject());
        try (RequestRouter.RouteResult eventRes = router.route(guest, eventEnv)) {
            assertErrorResponse(eventRes.response(), "UNKNOWN", "BAD_REQUEST");
        }

        Envelope responseEnv = Envelope.ok("req-resp", "HEARTBEAT_PING", JsonCodec.newObject());
        try (RequestRouter.RouteResult respRes = router.route(guest, responseEnv)) {
            assertErrorResponse(respRes.response(), "HEARTBEAT_PING", "BAD_REQUEST");
            assertEquals("req-resp", respRes.response().reqId());
        }
    }

    @Test
    void unknownCommandReturnsUnknownCommandError() {
        ClientSession guest = newGuestSession();

        Envelope request = Envelope.request("req-unk", "UNKNOWN_COMMAND", JsonCodec.newObject());
        try (RequestRouter.RouteResult result = router.route(guest, request)) {
            assertErrorResponse(result.response(), "UNKNOWN_COMMAND", "UNKNOWN_COMMAND");
            assertEquals("req-unk", result.response().reqId());
        }
    }

    @Test
    void rbacAuthorizeEnforcesAuthenticationAndRejectsLoginOrRegisterWhenAuthenticated() {
        ClientSession guest = newGuestSession();

        assertTrue(rbacGuard.authorize(guest, "r-hb", "HEARTBEAT_PING").isEmpty());

        Envelope unauthDirList = rbacGuard.authorize(guest, "r-1", "DIR_LIST").orElseThrow();
        assertErrorResponse(unauthDirList, "DIR_LIST", "UNAUTHENTICATED");

        try (RequestRouter.RouteResult routedUnauth =
                     router.route(guest, Envelope.request("r-2", "GROUP_CREATE", JsonCodec.newObject()))) {
            assertErrorResponse(routedUnauth.response(), "GROUP_CREATE", "UNAUTHENTICATED");
        }

        ClientSession disconnected = newGuestSession();
        disconnected.close();
        Envelope closedHb = rbacGuard.authorize(disconnected, "r-hb2", "HEARTBEAT_PING").orElseThrow();
        assertErrorResponse(closedHb, "HEARTBEAT_PING", "UNAUTHENTICATED");

        ClientSession authenticated = newAuthenticatedSession(alice);

        for (String authCmd : new String[]{"AUTH_LOGIN", "AUTH_REGISTER"}) {
            Envelope directDenied = rbacGuard.authorize(authenticated, "r-auth", authCmd).orElseThrow();
            assertErrorResponse(directDenied, authCmd, "ALREADY_AUTHENTICATED");

            try (RequestRouter.RouteResult routedDenied =
                         router.route(authenticated, Envelope.request("r-auth-route", authCmd, JsonCodec.newObject()))) {
                assertErrorResponse(routedDenied.response(), authCmd, "ALREADY_AUTHENTICATED");
            }
        }
    }

    @Test
    void requireGroupMemberAndRequireGroupAdminEnforceGroupExistenceAndRoles() {
        ClientSession adminSession = newAuthenticatedSession(alice);
        ClientSession memberSession = newAuthenticatedSession(bob);
        ClientSession outsiderSession = newAuthenticatedSession(charlie);
        long gid = alphaGroup.groupId();
        long missingGid = 999L;

        assertErrorResponse(
                rbacGuard.requireGroupMember(adminSession, groupStore, "r1", "DIR_LIST", missingGid).orElseThrow(),
                "DIR_LIST",
                "NOT_FOUND");
        assertErrorResponse(
                rbacGuard.requireGroupAdmin(adminSession, groupStore, "r2", "FILE_DELETE", missingGid).orElseThrow(),
                "FILE_DELETE",
                "NOT_FOUND");

        assertErrorResponse(
                rbacGuard.requireGroupMember(outsiderSession, groupStore, "r3", "DIR_LIST", gid).orElseThrow(),
                "DIR_LIST",
                "FORBIDDEN_NOT_MEMBER");
        assertErrorResponse(
                rbacGuard.requireGroupAdmin(outsiderSession, groupStore, "r4", "FILE_DELETE", gid).orElseThrow(),
                "FILE_DELETE",
                "FORBIDDEN_NOT_ADMIN");

        assertTrue(rbacGuard.requireGroupMember(memberSession, groupStore, "r5", "DIR_LIST", gid).isEmpty());
        assertErrorResponse(
                rbacGuard.requireGroupAdmin(memberSession, groupStore, "r6", "FILE_DELETE", gid).orElseThrow(),
                "FILE_DELETE",
                "FORBIDDEN_NOT_ADMIN");

        assertTrue(rbacGuard.requireGroupMember(adminSession, groupStore, "r7", "DIR_LIST", gid).isEmpty());
        assertTrue(rbacGuard.requireGroupAdmin(adminSession, groupStore, "r8", "FILE_DELETE", gid).isEmpty());

        ObjectNode dirListPayload = JsonCodec.newObject().put("groupId", gid);
        try (RequestRouter.RouteResult outsiderRoute =
                     router.route(outsiderSession, Envelope.request("r9", "DIR_LIST", dirListPayload))) {
            assertErrorResponse(outsiderRoute.response(), "DIR_LIST", "FORBIDDEN_NOT_MEMBER");
        }

        ObjectNode deletePayload = JsonCodec.newObject().put("groupId", gid).put("filePath", "/x.txt");
        try (RequestRouter.RouteResult memberDeleteRoute =
                     router.route(memberSession, Envelope.request("r10", "FILE_DELETE", deletePayload))) {
            assertErrorResponse(memberDeleteRoute.response(), "FILE_DELETE", "FORBIDDEN_NOT_ADMIN");
        }
    }

    @Test
    void handleBinaryChunkRejectsGuestWithBadRequestAndIdleAuthSessionWithInvalidTransfer() throws Exception {
        LtvFrame chunk = LtvFrame.binaryChunk(UUID.randomUUID(), 0L, new byte[]{1, 2, 3, 4});

        ClientSession guest = newGuestSession();
        Envelope guestErr = router.handleBinaryChunk(guest, chunk).orElseThrow();
        assertErrorResponse(guestErr, "BINARY_CHUNK", "BAD_REQUEST");

        ClientSession authWithoutUpload = newAuthenticatedSession(alice);
        Envelope authErr = router.handleBinaryChunk(authWithoutUpload, chunk).orElseThrow();
        assertErrorResponse(authErr, "BINARY_CHUNK", "INVALID_TRANSFER");
    }

    @Test
    void fileUploadFinishReturnsLockConflictWhenReadLockIsHeldOnTargetGroup() throws Exception {
        ClientSession aliceSession = newAuthenticatedSession(alice);
        byte[] content = "concurrent-lock-check".getBytes(StandardCharsets.UTF_8);
        String expectedSha = sha256Hex(content);

        ObjectNode initPayload = JsonCodec.newObject()
                .put("groupId", alphaGroup.groupId())
                .put("path", "/report.txt")
                .put("fileSize", content.length);

        UUID transferId;
        try (RequestRouter.RouteResult initRes =
                     router.route(aliceSession, Envelope.request("up-init", "FILE_UPLOAD_INIT", initPayload))) {
            assertTrue(initRes.response().isOk());
            transferId = UUID.fromString(initRes.response().payload().get("transferId").asText());
        }

        Optional<Envelope> chunkErr = router.handleBinaryChunk(
                aliceSession,
                LtvFrame.binaryChunk(transferId, 0L, content));
        assertTrue(chunkErr.isEmpty());

        ObjectNode finishPayload = JsonCodec.newObject()
                .put("transferId", transferId.toString())
                .put("sha256", expectedSha);

        try (GroupLockManager.LockLease readLock = lockManager.tryReadLock(alphaGroup.groupId()).orElseThrow();
             RequestRouter.RouteResult finishRes =
                     router.route(aliceSession, Envelope.request("up-fin", "FILE_UPLOAD_FINISH", finishPayload))) {
            assertNotNull(readLock);
            assertErrorResponse(finishRes.response(), "FILE_UPLOAD_FINISH", "LOCK_CONFLICT");
        }

        assertFalse(uploadStagingManager.hasActiveUpload(aliceSession.connId()));
        assertTrue(Files.notExists(groupStore.groupDirectory(alphaGroup.groupId()).resolve("report.txt")));
    }

    private ClientSession newGuestSession() {
        ClientSession session = new ClientSession(registry.nextConnectionId(), new Socket(), registry, router);
        registry.register(session);
        return session;
    }

    private ClientSession newAuthenticatedSession(UserRecord user) {
        ClientSession session = newGuestSession();
        session.bindUser(user.userId(), user.username(), user.fullName());
        return session;
    }

    private static void assertErrorResponse(Envelope response, String expectedCmd, String expectedCode) {
        assertFalse(response.isOk());
        assertEquals(Boolean.FALSE, response.ok());
        assertEquals(expectedCmd, response.cmd());
        assertNotNull(response.error());
        assertEquals(expectedCode, response.error().code());
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }
}
