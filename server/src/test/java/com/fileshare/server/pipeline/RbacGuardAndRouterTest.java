package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.ConnectionState;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.storage.DownloadStreamer;
import com.fileshare.server.storage.EventStore;
import com.fileshare.server.storage.FileEntryRecord;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RbacGuardAndRouterTest {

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
        router = new RequestRouter(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                downloadStreamer,
                eventStore,
                registry,
                rbacGuard);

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
    void nonRequestAndRemovedOrUnknownCommandsReturnExpectedErrors() {
        ClientSession guest = newConnectedSession();

        Envelope eventEnv = Envelope.event("JOIN_ACCEPTED", JsonCodec.newObject());
        try (RequestRouter.RouteResult eventRes = router.route(guest, eventEnv)) {
            assertErrorResponse(eventRes.response(), "BAD_REQUEST");
        }

        Envelope responseEnv = Envelope.ok("req-resp", JsonCodec.newObject());
        try (RequestRouter.RouteResult respRes = router.route(guest, responseEnv)) {
            assertErrorResponse(respRes.response(), "BAD_REQUEST");
            assertEquals("req-resp", respRes.response().reqId());
        }

        for (String removedOrUnknown : List.of(
                "UNKNOWN_COMMAND", "FILE_INFO", "FILE_RENAME", "DIR_RENAME", "FILE_DELETE", "DIR_DELETE")) {
            Envelope req = Envelope.request("r-" + removedOrUnknown, removedOrUnknown, JsonCodec.newObject());
            try (RequestRouter.RouteResult res = router.route(guest, req)) {
                assertErrorResponse(res.response(), "UNKNOWN_COMMAND");
                assertEquals("r-" + removedOrUnknown, res.response().reqId());
            }
        }
    }

    @Test
    void helloHandshakeAndConnectionStateFsmEnforcedAcrossStates() {
        ClientSession session = newConnectedSession();
        assertEquals(ConnectionState.CONNECTED, session.state());

        // HEARTBEAT_PING is allowed before HELLO
        try (RequestRouter.RouteResult hbBefore = router.route(
                session, Envelope.request("hb-1", "HEARTBEAT_PING", JsonCodec.newObject().put("timestamp", 123L)))) {
            assertTrue(hbBefore.response().isOk());
            assertTrue(hbBefore.response().payload().get("pong").asBoolean());
            assertEquals(123L, hbBefore.response().payload().get("timestamp").asLong());
        }

        // Auth and protected commands rejected before HELLO
        for (String cmd : List.of("AUTH_LOGIN", "AUTH_REGISTER", "GROUP_CREATE", "DIR_LIST", "EVENT_SYNC")) {
            try (RequestRouter.RouteResult preHello =
                         router.route(session, Envelope.request("pre-" + cmd, cmd, JsonCodec.newObject()))) {
                assertErrorResponse(preHello.response(), "HANDSHAKE_REQUIRED");
            }
        }

        // Unsupported protocolVersion rejected without changing state
        try (RequestRouter.RouteResult badHello = router.route(
                session, Envelope.request("h-bad", "HELLO", JsonCodec.newObject().put("protocolVersion", 1)))) {
            assertErrorResponse(badHello.response(), "UNSUPPORTED_VERSION");
            assertEquals(ConnectionState.CONNECTED, session.state());
        }

        // Valid HELLO v=2 transitions to NEGOTIATED
        try (RequestRouter.RouteResult okHello = router.route(
                session, Envelope.request("h-ok", "HELLO", JsonCodec.newObject().put("protocolVersion", 2)))) {
            assertTrue(okHello.response().isOk());
            assertEquals(2, okHello.response().payload().get("protocolVersion").asInt());
            assertEquals(LtvFrame.MAX_FRAME_LENGTH, okHello.response().payload().get("maxFrameBytes").asInt());
            assertEquals(LtvFrame.MAX_CHUNK_LEN, okHello.response().payload().get("maxChunkBytes").asInt());
            assertEquals(10_485_760L, okHello.response().payload().get("maxUploadBytes").asLong());
            assertEquals(ConnectionState.NEGOTIATED, session.state());
        }

        // NEGOTIATED rejects protected commands with UNAUTHENTICATED
        try (RequestRouter.RouteResult unauth = router.route(
                session, Envelope.request("unauth-1", "GROUP_CREATE", JsonCodec.newObject()))) {
            assertErrorResponse(unauth.response(), "UNAUTHENTICATED");
        }

        // AUTH_LOGIN transitions to AUTHENTICATED
        try (RequestRouter.RouteResult login = router.route(
                session,
                Envelope.request("login-1", "AUTH_LOGIN",
                        JsonCodec.newObject().put("username", "alice").put("password", "pass1234")))) {
            assertTrue(login.response().isOk());
            assertEquals(alice.userId(), login.response().payload().get("userId").asLong());
            assertEquals(ConnectionState.AUTHENTICATED, session.state());
        }

        // AUTHENTICATED rejects AUTH_LOGIN and AUTH_REGISTER with ALREADY_AUTHENTICATED
        for (String authCmd : List.of("AUTH_LOGIN", "AUTH_REGISTER")) {
            try (RequestRouter.RouteResult dupAuth =
                         router.route(session, Envelope.request("dup-" + authCmd, authCmd, JsonCodec.newObject()))) {
                assertErrorResponse(dupAuth.response(), "ALREADY_AUTHENTICATED");
            }
        }

        // AUTH_LOGOUT aborts active upload (emitting TRANSFER_FAILED) and returns to NEGOTIATED (not CONNECTED)
        try (RequestRouter.RouteResult upOnAuth = router.route(
                session,
                Envelope.request("up-before-logout", "FILE_UPLOAD_INIT",
                        JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("path", "/tmp.bin").put("fileSize", 10L)))) {
            assertTrue(upOnAuth.response().isOk());
            assertTrue(uploadStagingManager.hasActiveUpload(session.connId()));
        }
        try (RequestRouter.RouteResult logout =
                     router.route(session, Envelope.request("logout-1", "AUTH_LOGOUT", JsonCodec.newObject()))) {
            assertTrue(logout.response().isOk());
            assertTrue(logout.response().payload().get("loggedOut").asBoolean());
            assertFalse(uploadStagingManager.hasActiveUpload(session.connId()));
            assertEquals(ConnectionState.NEGOTIATED, session.state());
        }

        // Can re-login without re-sending HELLO
        try (RequestRouter.RouteResult relogin = router.route(
                session,
                Envelope.request("login-2", "AUTH_LOGIN",
                        JsonCodec.newObject().put("username", "bob").put("password", "pass1234")))) {
            assertTrue(relogin.response().isOk());
            assertEquals(ConnectionState.AUTHENTICATED, session.state());
        }

        // Disconnected session never returns UNAUTHENTICATED from RbacGuard
        ClientSession disconnected = newConnectedSession();
        disconnected.close();
        Optional<Envelope> discAuth = rbacGuard.authorize(disconnected, "r-disc", "HEARTBEAT_PING");
        assertTrue(discAuth.isEmpty() || !"UNAUTHENTICATED".equals(discAuth.get().error().code()));
    }

    @Test
    void rbacChecksExecuteBeforePathOffsetOrFlagValidation() throws Exception {
        ClientSession memberSession = newAuthenticatedSession(bob);
        ClientSession outsiderSession = newAuthenticatedSession(charlie);
        long gid = alphaGroup.groupId();

        // Non-member calling FILE_DOWNLOAD_INIT with invalid offset=-1 gets FORBIDDEN_NOT_MEMBER, not INVALID_OFFSET
        ObjectNode badDownload = JsonCodec.newObject()
                .put("groupId", gid)
                .put("path", "/../secret.txt")
                .put("offset", -1L);
        try (RequestRouter.RouteResult res = router.route(
                outsiderSession, Envelope.request("dl-rbac", "FILE_DOWNLOAD_INIT", badDownload))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_MEMBER");
        }

        // Non-member calling FILE_UPLOAD_INIT(overwrite=true) with bad path/size gets FORBIDDEN_NOT_MEMBER
        ObjectNode badUpload = JsonCodec.newObject()
                .put("groupId", gid)
                .put("path", "/../bad.txt")
                .put("fileSize", -5L)
                .put("overwrite", true);
        try (RequestRouter.RouteResult res = router.route(
                outsiderSession, Envelope.request("up-outsider", "FILE_UPLOAD_INIT", badUpload))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_MEMBER");
        }

        // Member calling FILE_UPLOAD_INIT(overwrite=true) with bad path/size gets FORBIDDEN_NOT_ADMIN
        try (RequestRouter.RouteResult res = router.route(
                memberSession, Envelope.request("up-member", "FILE_UPLOAD_INIT", badUpload))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }

        // Member calling ENTRY_DELETE with invalid recursive field gets FORBIDDEN_NOT_ADMIN
        ObjectNode badDelete = JsonCodec.newObject()
                .put("groupId", gid)
                .put("path", "/")
                .put("recursive", "invalid");
        try (RequestRouter.RouteResult res = router.route(
                memberSession, Envelope.request("del-member", "ENTRY_DELETE", badDelete))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }

        // Member calling GROUP_JOIN_REVIEW with invalid/missing decision gets FORBIDDEN_NOT_ADMIN before decision validation
        GroupStore.CreateJoinRequestResult pendingJoin =
                groupStore.createJoinRequest(charlie.userId(), gid, "Let me in");
        long pendingReqId = pendingJoin.request().joinRequestId();
        try (RequestRouter.RouteResult res = router.route(
                memberSession,
                Envelope.request("jrev-member-invalid", "GROUP_JOIN_REVIEW",
                        JsonCodec.newObject().put("joinRequestId", pendingReqId).put("decision", "MAYBE")))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }
        try (RequestRouter.RouteResult res = router.route(
                outsiderSession,
                Envelope.request("jrev-outsider-missing", "GROUP_JOIN_REVIEW",
                        JsonCodec.newObject().put("joinRequestId", pendingReqId)))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }
        try (RequestRouter.RouteResult res = router.route(
                memberSession,
                Envelope.request("jrev-missing-id", "GROUP_JOIN_REVIEW",
                        JsonCodec.newObject().put("joinRequestId", 999999L).put("decision", "MAYBE")))) {
            assertErrorResponse(res.response(), "NOT_FOUND");
        }
        try (RequestRouter.RouteResult res = router.route(
                newAuthenticatedSession(alice),
                Envelope.request("jrev-admin-invalid", "GROUP_JOIN_REVIEW",
                        JsonCodec.newObject().put("joinRequestId", pendingReqId).put("decision", "MAYBE")))) {
            assertErrorResponse(res.response(), "BAD_REQUEST");
        }
        groupStore.cancelJoinRequest(charlie.userId(), pendingReqId);

        // Missing group returns NOT_FOUND before path validation
        ObjectNode missingGroup = JsonCodec.newObject()
                .put("groupId", 9999L)
                .put("path", "/../bad");
        try (RequestRouter.RouteResult res = router.route(
                outsiderSession, Envelope.request("missing-g", "DIR_LIST", missingGroup))) {
            assertErrorResponse(res.response(), "NOT_FOUND");
        }
    }

    @Test
    void authChangePasswordAndEventSyncCursorPagination() throws Exception {
        ClientSession bobSession = newAuthenticatedSession(bob);

        try (RequestRouter.RouteResult badOld = router.route(
                bobSession,
                Envelope.request("pw-1", "AUTH_CHANGE_PASSWORD",
                        JsonCodec.newObject().put("oldPassword", "wrong").put("newPassword", "newPass99")))) {
            assertErrorResponse(badOld.response(), "INVALID_CREDENTIALS");
        }

        try (RequestRouter.RouteResult goodPw = router.route(
                bobSession,
                Envelope.request("pw-2", "AUTH_CHANGE_PASSWORD",
                        JsonCodec.newObject().put("oldPassword", "pass1234").put("newPassword", "newPass99")))) {
            assertTrue(goodPw.response().isOk());
            assertTrue(goodPw.response().payload().get("changed").asBoolean());
        }
        assertTrue(userStore.authenticate("bob", "pass1234").isEmpty());
        assertTrue(userStore.authenticate("bob", "newPass99").isPresent());

        // Generate 3 persisted events for Bob while offline (or via EventStore / router actions)
        ClientSession aliceSession = newAuthenticatedSession(alice);
        try (RequestRouter.RouteResult dirRes = router.route(
                aliceSession,
                Envelope.request("dc-1", "DIR_CREATE",
                        JsonCodec.newObject()
                                .put("groupId", alphaGroup.groupId())
                                .put("path", "/a/b/c")
                                .put("createParents", true)))) {
            assertTrue(dirRes.response().isOk());
            assertEquals(3, dirRes.events().size());
            for (RequestRouter.OutboundEvent ev : dirRes.events()) {
                assertEquals(bob.userId(), ev.targetUserId());
                assertNotNull(ev.event().eventId());
                assertTrue(ev.event().eventId() >= 1L);
            }
        }

        try (RequestRouter.RouteResult page1 = router.route(
                bobSession,
                Envelope.request("sync-1", "EVENT_SYNC", JsonCodec.newObject().put("afterEventId", 0L).put("limit", 2)))) {
            assertTrue(page1.response().isOk());
            JsonNode p1 = page1.response().payload();
            assertEquals(2, p1.get("events").size());
            assertTrue(p1.get("hasMore").asBoolean());
            assertEquals("/a", p1.get("events").get(0).get("payload").get("path").asText());
            assertEquals("/a/b", p1.get("events").get(1).get("payload").get("path").asText());
            long cursor = p1.get("latestEventId").asLong();

            try (RequestRouter.RouteResult page2 = router.route(
                    bobSession,
                    Envelope.request("sync-2", "EVENT_SYNC",
                            JsonCodec.newObject().put("afterEventId", cursor).put("limit", 2)))) {
                assertTrue(page2.response().isOk());
                JsonNode p2 = page2.response().payload();
                assertEquals(1, p2.get("events").size());
                assertFalse(p2.get("hasMore").asBoolean());
                assertEquals("/a/b/c", p2.get("events").get(0).get("payload").get("path").asText());
                long cursor2 = p2.get("latestEventId").asLong();

                try (RequestRouter.RouteResult emptyPage = router.route(
                        bobSession,
                        Envelope.request("sync-3", "EVENT_SYNC",
                                JsonCodec.newObject().put("afterEventId", cursor2).put("limit", 2)))) {
                    assertTrue(emptyPage.response().isOk());
                    assertEquals(0, emptyPage.response().payload().get("events").size());
                    assertFalse(emptyPage.response().payload().get("hasMore").asBoolean());
                    assertEquals(cursor2, emptyPage.response().payload().get("latestEventId").asLong());
                }
            }
        }
    }

    @Test
    void groupLifecycleJoinMineCancelKickTransferAdminUpdateAndDelete() throws Exception {
        ClientSession aliceSession = newAuthenticatedSession(alice);
        ClientSession bobSession = newAuthenticatedSession(bob);
        ClientSession charlieSession = newAuthenticatedSession(charlie);
        long gid = alphaGroup.groupId();

        // GROUP_LIST uses v2 field names: groupName, adminUserId, adminUsername
        try (RequestRouter.RouteResult listRes = router.route(
                aliceSession, Envelope.request("gl-1", "GROUP_LIST", JsonCodec.newObject().put("filter", "MY_GROUPS")))) {
            assertTrue(listRes.response().isOk());
            JsonNode g = listRes.response().payload().get("groups").get(0);
            assertEquals("Alpha", g.get("groupName").asText());
            assertEquals(alice.userId(), g.get("adminUserId").asLong());
            assertEquals("alice", g.get("adminUsername").asText());
        }

        // GROUP_UPDATE emits persisted GROUP_UPDATED to other members
        try (RequestRouter.RouteResult updRes = router.route(
                aliceSession,
                Envelope.request("gu-1", "GROUP_UPDATE",
                        JsonCodec.newObject().put("groupId", gid).put("groupName", "Alpha v2").put("description", "New")))) {
            assertTrue(updRes.response().isOk());
            assertEquals("Alpha v2", updRes.response().payload().get("groupName").asText());
            assertEquals(1, updRes.events().size());
            assertEquals("GROUP_UPDATED", updRes.events().get(0).event().event());
            assertNotNull(updRes.events().get(0).event().eventId());
        }

        // GROUP_JOIN_REQ -> GROUP_JOIN_MINE -> GROUP_JOIN_CANCEL
        long reqId;
        try (RequestRouter.RouteResult joinReq = router.route(
                charlieSession,
                Envelope.request("jr-1", "GROUP_JOIN_REQ",
                        JsonCodec.newObject().put("groupId", gid).put("message", "Hello")))) {
            assertTrue(joinReq.response().isOk());
            reqId = joinReq.response().payload().get("joinRequestId").asLong();
            assertEquals("JOIN_REQUESTED", joinReq.events().get(0).event().event());
        }

        try (RequestRouter.RouteResult mineRes = router.route(
                charlieSession, Envelope.request("jm-1", "GROUP_JOIN_MINE", JsonCodec.newObject()))) {
            assertTrue(mineRes.response().isOk());
            assertEquals(1, mineRes.response().payload().get("requests").size());
            assertEquals("PENDING", mineRes.response().payload().get("requests").get(0).get("status").asText());
        }

        // Non-owner cannot cancel
        try (RequestRouter.RouteResult badCancel = router.route(
                bobSession, Envelope.request("jc-bad", "GROUP_JOIN_CANCEL",
                        JsonCodec.newObject().put("joinRequestId", reqId)))) {
            assertErrorResponse(badCancel.response(), "FORBIDDEN_NOT_OWNER");
        }

        try (RequestRouter.RouteResult cancelRes = router.route(
                charlieSession, Envelope.request("jc-1", "GROUP_JOIN_CANCEL",
                        JsonCodec.newObject().put("joinRequestId", reqId)))) {
            assertTrue(cancelRes.response().isOk());
            assertEquals("CANCELLED", cancelRes.response().payload().get("status").asText());
            assertEquals("JOIN_CANCELLED", cancelRes.events().get(0).event().event());
        }

        // New join request accepted -> applicant gets JOIN_ACCEPTED, existing members get GROUP_MEMBER_JOINED
        long reqId2;
        try (RequestRouter.RouteResult joinReq2 = router.route(
                charlieSession,
                Envelope.request("jr-2", "GROUP_JOIN_REQ", JsonCodec.newObject().put("groupId", gid)))) {
            reqId2 = joinReq2.response().payload().get("joinRequestId").asLong();
        }
        try (RequestRouter.RouteResult reviewRes = router.route(
                aliceSession,
                Envelope.request("jrev-1", "GROUP_JOIN_REVIEW",
                        JsonCodec.newObject().put("joinRequestId", reqId2).put("decision", "ACCEPT")))) {
            assertTrue(reviewRes.response().isOk());
            List<String> eventNames = reviewRes.events().stream().map(e -> e.event().event()).toList();
            assertTrue(eventNames.contains("JOIN_ACCEPTED"));
            assertTrue(eventNames.contains("GROUP_MEMBER_JOINED"));
        }

        // GROUP_KICK aborts active upload of kicked user and emits GROUP_MEMBER_REMOVED
        try (RequestRouter.RouteResult upInit = router.route(
                charlieSession,
                Envelope.request("c-up", "FILE_UPLOAD_INIT",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/charlie.bin").put("fileSize", 10L)))) {
            assertTrue(upInit.response().isOk());
            assertTrue(uploadStagingManager.hasActiveUpload(charlieSession.connId()));
        }
        try (RequestRouter.RouteResult kickRes = router.route(
                aliceSession,
                Envelope.request("kick-1", "GROUP_KICK",
                        JsonCodec.newObject().put("groupId", gid).put("targetUserId", charlie.userId())))) {
            assertTrue(kickRes.response().isOk());
            assertTrue(kickRes.response().payload().get("removed").asBoolean());
            assertFalse(uploadStagingManager.hasActiveUpload(charlieSession.connId()));
            assertTrue(kickRes.events().stream().allMatch(e -> "GROUP_MEMBER_REMOVED".equals(e.event().event())));
        }

        // GROUP_DELETE returns LOCK_CONFLICT if upload or lock is active
        try (RequestRouter.RouteResult bobUp = router.route(
                bobSession,
                Envelope.request("b-up", "FILE_UPLOAD_INIT",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/bob.bin").put("fileSize", 10L)))) {
            assertTrue(bobUp.response().isOk());
        }
        try (RequestRouter.RouteResult delBusy = router.route(
                aliceSession, Envelope.request("gd-busy", "GROUP_DELETE", JsonCodec.newObject().put("groupId", gid)))) {
            assertErrorResponse(delBusy.response(), "LOCK_CONFLICT");
        }
        uploadStagingManager.abortConnectionTransfers(bobSession.connId());

        // GROUP_TRANSFER_ADMIN -> former admin leaves -> new admin deletes group
        try (RequestRouter.RouteResult xferRes = router.route(
                aliceSession,
                Envelope.request("ta-1", "GROUP_TRANSFER_ADMIN",
                        JsonCodec.newObject().put("groupId", gid).put("targetUserId", bob.userId())))) {
            assertTrue(xferRes.response().isOk());
            assertEquals(alice.userId(), xferRes.response().payload().get("previousAdminUserId").asLong());
            assertEquals(bob.userId(), xferRes.response().payload().get("newAdminUserId").asLong());
            assertEquals(2, xferRes.events().size());
            assertTrue(xferRes.events().stream().allMatch(e -> "GROUP_ADMIN_TRANSFERRED".equals(e.event().event())));
        }

        try (RequestRouter.RouteResult leaveRes = router.route(
                aliceSession, Envelope.request("glv-1", "GROUP_LEAVE", JsonCodec.newObject().put("groupId", gid)))) {
            assertTrue(leaveRes.response().isOk());
            assertEquals(1, leaveRes.events().size());
            assertEquals("GROUP_MEMBER_LEFT", leaveRes.events().get(0).event().event());
        }

        // GROUP_LEAVE aborts departing user's active upload and active download in the left group across sessions
        GroupStore.CreateJoinRequestResult rejoinCharlie =
                groupStore.createJoinRequest(charlie.userId(), gid, "rejoin for leave abort");
        groupStore.reviewJoinRequest(bob.userId(), rejoinCharlie.request().joinRequestId(), "ACCEPT");
        ClientSession charlieDlSession = newAuthenticatedSession(charlie);
        try (RequestRouter.RouteResult charlieUpLeave = router.route(
                charlieSession,
                Envelope.request("c-up-leave", "FILE_UPLOAD_INIT",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/charlie-leave.bin").put("fileSize", 10L)))) {
            assertTrue(charlieUpLeave.response().isOk());
            assertTrue(uploadStagingManager.hasActiveUpload(charlieSession.connId()));
        }
        UUID charlieDlId = UUID.randomUUID();
        charlieDlSession.startAsyncDownload(charlieDlId, gid, aborted -> {
            while (!aborted.get()) {
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException ie) {
                    if (aborted.get()) {
                        return;
                    }
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
        assertTrue(charlieDlSession.hasActiveDownloadInGroup(gid));
        try (RequestRouter.RouteResult charlieLeaveRes = router.route(
                charlieSession, Envelope.request("glv-charlie", "GROUP_LEAVE", JsonCodec.newObject().put("groupId", gid)))) {
            assertTrue(charlieLeaveRes.response().isOk());
            assertFalse(uploadStagingManager.hasActiveUpload(charlieSession.connId()));
            assertFalse(charlieDlSession.hasActiveDownloadInGroup(gid));
        }

        // Re-join charlie under bob so GROUP_DELETE broadcasts GROUP_DELETED to charlie
        GroupStore.CreateJoinRequestResult rejoin =
                groupStore.createJoinRequest(charlie.userId(), gid, "rejoin");
        groupStore.reviewJoinRequest(bob.userId(), rejoin.request().joinRequestId(), "ACCEPT");

        try (RequestRouter.RouteResult delOk = router.route(
                bobSession, Envelope.request("gd-ok", "GROUP_DELETE", JsonCodec.newObject().put("groupId", gid)))) {
            assertTrue(delOk.response().isOk());
            assertTrue(delOk.response().payload().get("deleted").asBoolean());
            assertEquals(1, delOk.events().size());
            assertEquals(charlie.userId(), delOk.events().get(0).targetUserId());
            assertEquals("GROUP_DELETED", delOk.events().get(0).event().event());
        }
    }

    @Test
    void entryInfoSearchRenameMoveDeleteAndOverwriteUploadWorkWithPathLocks() throws Exception {
        ClientSession aliceSession = newAuthenticatedSession(alice);
        long gid = alphaGroup.groupId();

        // Create /docs/sub via DIR_CREATE(createParents=true)
        try (RequestRouter.RouteResult dc = router.route(
                aliceSession,
                Envelope.request("dc", "DIR_CREATE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub").put("createParents", true)))) {
            assertTrue(dc.response().isOk());
            assertEquals("/docs/sub", dc.response().payload().get("path").asText());
        }

        // Upload /docs/sub/plan.txt
        byte[] v1 = "plan-v1".getBytes(StandardCharsets.UTF_8);
        UUID up1 = uploadFile(aliceSession, gid, "/docs/sub/plan.txt", v1, false, false);

        // Overwrite /docs/sub/plan.txt as Admin
        byte[] v2 = "plan-v2-updated".getBytes(StandardCharsets.UTF_8);
        UUID up2 = uploadFile(aliceSession, gid, "/docs/sub/plan.txt", v2, true, true);
        assertNotNull(up1);
        assertNotNull(up2);

        // ENTRY_INFO on file and root
        try (RequestRouter.RouteResult info = router.route(
                aliceSession,
                Envelope.request("ei-1", "ENTRY_INFO",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub/plan.txt")))) {
            assertTrue(info.response().isOk());
            assertEquals(v2.length, info.response().payload().get("size").asLong());
            assertEquals(sha256Hex(v2), info.response().payload().get("sha256").asText());
            assertFalse(info.response().payload().get("isDir").asBoolean());
        }

        // FILE_SEARCH succeeds even while a write lock is held in the group
        try (PathLockManager.LockLease writeLock =
                     lockManager.tryWriteLock(gid, "/docs/sub/plan.txt", false).orElseThrow();
             RequestRouter.RouteResult search = router.route(
                     aliceSession,
                     Envelope.request("fs-1", "FILE_SEARCH",
                             JsonCodec.newObject().put("query", "plan").put("type", "FILE")))) {
            assertNotNull(writeLock);
            assertTrue(search.response().isOk());
            assertEquals(1, search.response().payload().get("matches").size());
            assertEquals("/docs/sub/plan.txt", search.response().payload().get("matches").get(0).get("path").asText());
        }

        // ENTRY_RENAME returns LOCK_CONFLICT when destination path is locked, and ALREADY_EXISTS on same-name rename
        try (PathLockManager.LockLease destRenameLock =
                     lockManager.tryReadLock(gid, "/docs/sub/roadmap.txt").orElseThrow();
             RequestRouter.RouteResult renameDestLocked = router.route(
                     aliceSession,
                     Envelope.request("er-dest-lock", "ENTRY_RENAME",
                             JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub/plan.txt")
                                     .put("newName", "roadmap.txt")))) {
            assertNotNull(destRenameLock);
            assertErrorResponse(renameDestLocked.response(), "LOCK_CONFLICT");
        }
        try (RequestRouter.RouteResult renameSameName = router.route(
                aliceSession,
                Envelope.request("er-same", "ENTRY_RENAME",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub/plan.txt")
                                .put("newName", "plan.txt")))) {
            assertErrorResponse(renameSameName.response(), "ALREADY_EXISTS");
        }

        // ENTRY_RENAME
        try (RequestRouter.RouteResult ren = router.route(
                aliceSession,
                Envelope.request("er-1", "ENTRY_RENAME",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub/plan.txt")
                                .put("newName", "roadmap.txt").put("expectedType", "FILE")))) {
            assertTrue(ren.response().isOk());
            assertEquals("/docs/sub/roadmap.txt", ren.response().payload().get("newPath").asText());
            assertEquals("GROUP_ENTRY_RENAMED", ren.events().get(0).event().event());
        }

        // FILE_SEARCH single-group RBAC check
        try (RequestRouter.RouteResult searchNonMember = router.route(
                newAuthenticatedSession(charlie),
                Envelope.request("fs-rbac", "FILE_SEARCH",
                        JsonCodec.newObject().put("groupId", gid).put("query", "plan")))) {
            assertErrorResponse(searchNonMember.response(), "FORBIDDEN_NOT_MEMBER");
        }

        // ENTRY_MOVE returns LOCK_CONFLICT when destination or source is locked
        try (PathLockManager.LockLease destLock =
                     lockManager.tryReadLock(gid, "/roadmap.txt").orElseThrow();
             RequestRouter.RouteResult mvLocked = router.route(
                     aliceSession,
                     Envelope.request("em-lock", "ENTRY_MOVE",
                             JsonCodec.newObject().put("groupId", gid)
                                     .put("path", "/docs/sub/roadmap.txt").put("destPath", "/roadmap.txt")))) {
            assertNotNull(destLock);
            assertErrorResponse(mvLocked.response(), "LOCK_CONFLICT");
        }

        // ENTRY_MOVE rejects descendant move with INVALID_PATH, then moves cleanly
        try (RequestRouter.RouteResult badMove = router.route(
                aliceSession,
                Envelope.request("em-bad", "ENTRY_MOVE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs").put("destPath", "/docs/sub/x")))) {
            assertErrorResponse(badMove.response(), "INVALID_PATH");
        }
        try (RequestRouter.RouteResult mv = router.route(
                aliceSession,
                Envelope.request("em-1", "ENTRY_MOVE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub/roadmap.txt").put("destPath", "/roadmap.txt")))) {
            assertTrue(mv.response().isOk());
            assertEquals("/roadmap.txt", mv.response().payload().get("newPath").asText());
            assertEquals("GROUP_ENTRY_MOVED", mv.events().get(0).event().event());
        }

        // ENTRY_DELETE non-recursive fails on non-empty dir, recursive succeeds
        try (RequestRouter.RouteResult delNonEmpty = router.route(
                aliceSession,
                Envelope.request("ed-1", "ENTRY_DELETE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs").put("recursive", false)))) {
            assertErrorResponse(delNonEmpty.response(), "DIR_NOT_EMPTY");
        }
        try (RequestRouter.RouteResult delRec = router.route(
                aliceSession,
                Envelope.request("ed-2", "ENTRY_DELETE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs").put("recursive", true)))) {
            assertTrue(delRec.response().isOk());
            assertEquals(2, delRec.response().payload().get("removedEntries").asInt());
            assertEquals("GROUP_ENTRY_DELETED", delRec.events().get(0).event().event());
        }
    }

    @Test
    void entryCopyEnforcesAdminLocksAndEmitsCopiedEvents() throws Exception {
        ClientSession aliceSession = newAuthenticatedSession(alice);
        ClientSession bobSession = newAuthenticatedSession(bob);
        long gid = alphaGroup.groupId();

        // Setup: /docs/sub/plan.txt and /dest
        try (RequestRouter.RouteResult dc = router.route(
                aliceSession,
                Envelope.request("dc-copy", "DIR_CREATE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub").put("createParents", true)))) {
            assertTrue(dc.response().isOk());
        }
        byte[] plan = "plan-copy-bytes".getBytes(StandardCharsets.UTF_8);
        uploadFile(aliceSession, gid, "/docs/sub/plan.txt", plan, false, false);
        try (RequestRouter.RouteResult dc2 = router.route(
                aliceSession,
                Envelope.request("dc-dest", "DIR_CREATE",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/dest")))) {
            assertTrue(dc2.response().isOk());
        }

        // 1) Member -> FORBIDDEN_NOT_ADMIN
        try (RequestRouter.RouteResult res = router.route(
                bobSession,
                Envelope.request("ec-member", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/docs/sub/plan.txt").put("destPath", "/dest/plan.txt")))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }

        // 2) Destination read-locked -> LOCK_CONFLICT
        try (PathLockManager.LockLease destLock = lockManager.tryReadLock(gid, "/dest/plan.txt").orElseThrow();
             RequestRouter.RouteResult res = router.route(
                     aliceSession,
                     Envelope.request("ec-locked", "ENTRY_COPY",
                             JsonCodec.newObject().put("groupId", gid)
                                     .put("path", "/docs/sub/plan.txt").put("destPath", "/dest/plan.txt")))) {
            assertNotNull(destLock);
            assertErrorResponse(res.response(), "LOCK_CONFLICT");
        }

        // 3) Descendant destination -> INVALID_PATH
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-desc", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/docs").put("destPath", "/docs/sub/copy")))) {
            assertErrorResponse(res.response(), "INVALID_PATH");
        }

        // 3b) Group root as source or destination -> INVALID_PATH
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-root-src", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/").put("destPath", "/dest/root")))) {
            assertErrorResponse(res.response(), "INVALID_PATH");
        }
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-root-dst", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/docs").put("destPath", "/")))) {
            assertErrorResponse(res.response(), "INVALID_PATH");
        }

        // 4) Missing fields -> BAD_REQUEST
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-no-dest", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid).put("path", "/docs/sub/plan.txt")))) {
            assertErrorResponse(res.response(), "BAD_REQUEST");
        }
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-no-group", "ENTRY_COPY",
                        JsonCodec.newObject().put("path", "/docs/sub/plan.txt").put("destPath", "/dest/plan.txt")))) {
            assertErrorResponse(res.response(), "BAD_REQUEST");
        }

        // 4b) Missing source -> NOT_FOUND
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-no-src", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/no-such.txt").put("destPath", "/dest/x.txt")))) {
            assertErrorResponse(res.response(), "NOT_FOUND");
        }

        // 5) Same source and destination delegates to store -> ALREADY_EXISTS (no spurious LOCK_CONFLICT)
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-same", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/docs/sub/plan.txt").put("destPath", "/docs/sub/plan.txt")))) {
            assertErrorResponse(res.response(), "ALREADY_EXISTS");
        }

        // 6) OK file copy emits GROUP_ENTRY_COPIED to other members only
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-file", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/docs/sub/plan.txt").put("destPath", "/dest/plan-copy.txt")))) {
            assertTrue(res.response().isOk());
            JsonNode payload = res.response().payload();
            assertEquals(gid, payload.get("groupId").asLong());
            assertEquals("/docs/sub/plan.txt", payload.get("srcPath").asText());
            assertEquals("/dest/plan-copy.txt", payload.get("destPath").asText());
            assertFalse(payload.get("isDir").asBoolean());
            assertEquals(plan.length, payload.get("size").asLong());
            assertEquals(sha256Hex(plan), payload.get("sha256").asText());
            assertTrue(payload.get("modifiedAt").asLong() > 0L);

            assertEquals(1, res.events().size());
            RequestRouter.OutboundEvent ev = res.events().get(0);
            assertEquals(bob.userId(), ev.targetUserId());
            assertEquals("GROUP_ENTRY_COPIED", ev.event().event());
            assertEquals("/docs/sub/plan.txt", ev.event().payload().get("srcPath").asText());
            assertEquals("/dest/plan-copy.txt", ev.event().payload().get("destPath").asText());
            assertFalse(ev.event().payload().get("isDir").asBoolean());
            assertEquals(plan.length, ev.event().payload().get("size").asLong());
            assertEquals(sha256Hex(plan), ev.event().payload().get("sha256").asText());
            assertEquals("alice", ev.event().payload().get("byUser").asText());
        }
        FileEntryRecord copiedInfo = fileMetadataStore.getEntryInfo(gid, "/dest/plan-copy.txt");
        assertEquals("alice", copiedInfo.author());
        assertEquals(sha256Hex(plan), copiedInfo.sha256());
        fileMetadataStore.getEntryInfo(gid, "/docs/sub/plan.txt");

        // 7) OK directory copy emits GROUP_ENTRY_COPIED (folder) to other members only
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("ec-dir", "ENTRY_COPY",
                        JsonCodec.newObject().put("groupId", gid)
                                .put("path", "/docs").put("destPath", "/dest/docs-copy")))) {
            assertTrue(res.response().isOk());
            JsonNode payload = res.response().payload();
            assertTrue(payload.get("isDir").asBoolean());
            assertEquals(0L, payload.get("size").asLong());
            assertEquals("", payload.get("sha256").asText());
            assertEquals("/dest/docs-copy", payload.get("destPath").asText());

            assertEquals(1, res.events().size());
            RequestRouter.OutboundEvent ev = res.events().get(0);
            assertEquals(bob.userId(), ev.targetUserId());
            assertEquals("GROUP_ENTRY_COPIED", ev.event().event());
            assertTrue(ev.event().payload().get("isDir").asBoolean());
            assertEquals("/docs", ev.event().payload().get("srcPath").asText());
            assertEquals("/dest/docs-copy", ev.event().payload().get("destPath").asText());
            assertEquals("alice", ev.event().payload().get("byUser").asText());
        }
        FileEntryRecord copiedDirInfo = fileMetadataStore.getEntryInfo(gid, "/dest/docs-copy");
        assertTrue(copiedDirInfo.isDir());
        assertEquals("alice", copiedDirInfo.author());
        FileEntryRecord copiedDirFile = fileMetadataStore.getEntryInfo(gid, "/dest/docs-copy/sub/plan.txt");
        assertEquals(sha256Hex(plan), copiedDirFile.sha256());
    }

    @Test
    void groupInviteUnauthenticatedMemberRbacOrderingHappyPathAndListShapes() throws Exception {
        long gid = alphaGroup.groupId();
        ClientSession guest = newNegotiatedSession();

        // All five invite commands require authentication
        for (String cmd : List.of(
                "GROUP_INVITE", "GROUP_INVITE_MINE", "GROUP_INVITE_LIST", "GROUP_INVITE_RESPOND", "GROUP_INVITE_CANCEL")) {
            try (RequestRouter.RouteResult res = router.route(
                    guest, Envelope.request("unauth-" + cmd, cmd, JsonCodec.newObject().put("groupId", gid)))) {
                assertErrorResponse(res.response(), "UNAUTHENTICATED");
            }
        }

        UserRecord dave = userStore.register("dave", "pass1234", "Dave Invitee");
        ClientSession aliceSession = newAuthenticatedSession(alice);
        ClientSession bobSession = newAuthenticatedSession(bob);

        // Member (non-admin) invite with an unknown username -> FORBIDDEN_NOT_ADMIN before username lookup
        try (RequestRouter.RouteResult res = router.route(
                bobSession,
                Envelope.request("gi-member-ghost", "GROUP_INVITE",
                        JsonCodec.newObject().put("groupId", gid).put("username", "ghost").put("message", "")))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }

        // Happy path: admin invites dave -> response fields + INVITE_RECEIVED targeted to invitee only
        long inviteId;
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gi-1", "GROUP_INVITE",
                        JsonCodec.newObject().put("groupId", gid).put("username", "dave").put("message", "Welcome")))) {
            assertTrue(res.response().isOk());
            JsonNode payload = res.response().payload();
            inviteId = payload.get("inviteId").asLong();
            assertEquals(1L, inviteId);
            assertEquals(gid, payload.get("groupId").asLong());
            assertEquals(dave.userId(), payload.get("inviteeUserId").asLong());
            assertEquals("dave", payload.get("inviteeUsername").asText());
            assertEquals("PENDING", payload.get("status").asText());

            assertEquals(1, res.events().size());
            RequestRouter.OutboundEvent ev = res.events().get(0);
            assertEquals(dave.userId(), ev.targetUserId());
            assertEquals("INVITE_RECEIVED", ev.event().event());
            assertEquals(inviteId, ev.event().payload().get("inviteId").asLong());
            assertEquals(gid, ev.event().payload().get("groupId").asLong());
            assertEquals("Alpha", ev.event().payload().get("groupName").asText());
            assertEquals("alice", ev.event().payload().get("inviterUsername").asText());
            assertEquals("Welcome", ev.event().payload().get("message").asText());
        }

        // Duplicate PENDING invite -> INVITE_EXISTS
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gi-dup", "GROUP_INVITE",
                        JsonCodec.newObject().put("groupId", gid).put("username", "dave")))) {
            assertErrorResponse(res.response(), "INVITE_EXISTS");
        }

        // Unknown username -> NOT_FOUND
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gi-ghost", "GROUP_INVITE",
                        JsonCodec.newObject().put("groupId", gid).put("username", "ghost")))) {
            assertErrorResponse(res.response(), "NOT_FOUND");
        }

        // GROUP_INVITE_MINE: invitee sees pending invite; invalid status filter -> BAD_REQUEST
        ClientSession daveSession = newAuthenticatedSession(dave);
        try (RequestRouter.RouteResult res = router.route(
                daveSession, Envelope.request("gim-1", "GROUP_INVITE_MINE", JsonCodec.newObject()))) {
            assertTrue(res.response().isOk());
            JsonNode invite = res.response().payload().get("invites").get(0);
            assertEquals(inviteId, invite.get("inviteId").asLong());
            assertEquals(gid, invite.get("groupId").asLong());
            assertEquals("Alpha", invite.get("groupName").asText());
            assertEquals("Welcome", invite.get("message").asText());
            assertEquals("PENDING", invite.get("status").asText());
            assertTrue(invite.get("createdAt").asLong() > 0L);
            assertTrue(invite.get("respondedAt").isNull());
        }
        try (RequestRouter.RouteResult res = router.route(
                daveSession, Envelope.request("gim-bad", "GROUP_INVITE_MINE",
                        JsonCodec.newObject().put("status", "BOGUS")))) {
            assertErrorResponse(res.response(), "BAD_REQUEST");
        }

        // GROUP_INVITE_LIST: member -> FORBIDDEN_NOT_ADMIN; admin default PENDING shape; invalid filter -> BAD_REQUEST
        try (RequestRouter.RouteResult res = router.route(
                bobSession,
                Envelope.request("gil-member", "GROUP_INVITE_LIST", JsonCodec.newObject().put("groupId", gid)))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gil-1", "GROUP_INVITE_LIST", JsonCodec.newObject().put("groupId", gid)))) {
            assertTrue(res.response().isOk());
            JsonNode payload = res.response().payload();
            assertEquals(gid, payload.get("groupId").asLong());
            JsonNode invite = payload.get("invites").get(0);
            assertEquals(inviteId, invite.get("inviteId").asLong());
            assertEquals(dave.userId(), invite.get("inviteeUserId").asLong());
            assertEquals("dave", invite.get("username").asText());
            assertEquals("Dave Invitee", invite.get("fullName").asText());
            assertEquals("Welcome", invite.get("message").asText());
            assertEquals("PENDING", invite.get("status").asText());
            assertTrue(invite.get("respondedAt").isNull());
        }
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gil-bad", "GROUP_INVITE_LIST",
                        JsonCodec.newObject().put("groupId", gid).put("status", "BOGUS")))) {
            assertErrorResponse(res.response(), "BAD_REQUEST");
        }
    }

    @Test
    void groupInviteRespondAcceptRejectCancelAndEventSyncReplay() throws Exception {
        long gid = alphaGroup.groupId();
        UserRecord dave = userStore.register("dave", "pass1234", "Dave Invitee");
        UserRecord erin = userStore.register("erin", "pass1234", "Erin Invitee");
        UserRecord frank = userStore.register("frank", "pass1234", "Frank Invitee");
        UserRecord gina = userStore.register("gina", "pass1234", "Gina Offline");

        ClientSession aliceSession = newAuthenticatedSession(alice);
        ClientSession bobSession = newAuthenticatedSession(bob);
        ClientSession daveSession = newAuthenticatedSession(dave);
        ClientSession erinSession = newAuthenticatedSession(erin);
        ClientSession frankSession = newAuthenticatedSession(frank);

        long daveInvite = newInvite(gid, "dave", "Join Alpha");
        long erinInvite = newInvite(gid, "erin", "Join too");
        long frankInvite = newInvite(gid, "frank", "Join also");
        long ginaInvite = newInvite(gid, "gina", "Join offline");

        // Respond RBAC: non-invitee member with an invalid decision -> FORBIDDEN_NOT_INVITEE (before decision check)
        try (RequestRouter.RouteResult res = router.route(
                bobSession,
                Envelope.request("gir-not-invitee", "GROUP_INVITE_RESPOND",
                        JsonCodec.newObject().put("inviteId", daveInvite).put("decision", "MAYBE")))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_INVITEE");
        }

        // Invitee with invalid decision -> BAD_REQUEST
        try (RequestRouter.RouteResult res = router.route(
                erinSession,
                Envelope.request("gir-bad-decision", "GROUP_INVITE_RESPOND",
                        JsonCodec.newObject().put("inviteId", erinInvite).put("decision", "MAYBE")))) {
            assertErrorResponse(res.response(), "BAD_REQUEST");
        }

        // ACCEPT: invitee gets OK, admin gets INVITE_ACCEPTED, other members get GROUP_MEMBER_JOINED
        try (RequestRouter.RouteResult res = router.route(
                daveSession,
                Envelope.request("gir-accept", "GROUP_INVITE_RESPOND",
                        JsonCodec.newObject().put("inviteId", daveInvite).put("decision", "ACCEPT")))) {
            assertTrue(res.response().isOk());
            JsonNode payload = res.response().payload();
            assertEquals(daveInvite, payload.get("inviteId").asLong());
            assertEquals(gid, payload.get("groupId").asLong());
            assertEquals(dave.userId(), payload.get("userId").asLong());
            assertEquals("ACCEPTED", payload.get("status").asText());

            List<RequestRouter.OutboundEvent> accepted =
                    res.events().stream().filter(e -> "INVITE_ACCEPTED".equals(e.event().event())).toList();
            assertEquals(1, accepted.size());
            assertEquals(alice.userId(), accepted.get(0).targetUserId());
            JsonNode acceptedPayload = accepted.get(0).event().payload();
            assertEquals(daveInvite, acceptedPayload.get("inviteId").asLong());
            assertEquals(gid, acceptedPayload.get("groupId").asLong());
            assertEquals("Alpha", acceptedPayload.get("groupName").asText());
            assertEquals(dave.userId(), acceptedPayload.get("inviteeUserId").asLong());
            assertEquals("dave", acceptedPayload.get("inviteeUsername").asText());

            List<RequestRouter.OutboundEvent> joined =
                    res.events().stream().filter(e -> "GROUP_MEMBER_JOINED".equals(e.event().event())).toList();
            assertEquals(2, joined.size());
            assertTrue(joined.stream().allMatch(e -> e.targetUserId() != dave.userId()));
            assertTrue(joined.stream().anyMatch(e -> e.targetUserId() == alice.userId()));
            assertTrue(joined.stream().anyMatch(e -> e.targetUserId() == bob.userId()));
            assertEquals(dave.userId(), joined.get(0).event().payload().get("userId").asLong());
            assertEquals("dave", joined.get(0).event().payload().get("username").asText());
            assertEquals("dave", joined.get(0).event().payload().get("byUser").asText());
        }

        // Dave is now a MEMBER; double respond -> INVITE_ALREADY_RESPONDED
        try (RequestRouter.RouteResult members = router.route(
                bobSession, Envelope.request("gm-1", "GROUP_MEMBERS", JsonCodec.newObject().put("groupId", gid)))) {
            assertTrue(members.response().isOk());
            assertTrue(members.response().payload().get("members").toString().contains("dave"));
        }
        try (RequestRouter.RouteResult res = router.route(
                daveSession,
                Envelope.request("gir-double", "GROUP_INVITE_RESPOND",
                        JsonCodec.newObject().put("inviteId", daveInvite).put("decision", "ACCEPT")))) {
            assertErrorResponse(res.response(), "INVITE_ALREADY_RESPONDED");
        }

        // REJECT: admin gets INVITE_REJECTED; no membership added
        try (RequestRouter.RouteResult res = router.route(
                erinSession,
                Envelope.request("gir-reject", "GROUP_INVITE_RESPOND",
                        JsonCodec.newObject().put("inviteId", erinInvite).put("decision", "REJECT")))) {
            assertTrue(res.response().isOk());
            assertEquals("REJECTED", res.response().payload().get("status").asText());
            assertEquals(1, res.events().size());
            assertEquals(alice.userId(), res.events().get(0).targetUserId());
            assertEquals("INVITE_REJECTED", res.events().get(0).event().event());
            assertEquals("erin", res.events().get(0).event().payload().get("inviteeUsername").asText());
        }
        assertTrue(groupStore.getRole(gid, erin.userId()).isEmpty());

        // Cancel: admin cancels pending invite -> invitee only gets INVITE_CANCELLED
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gic-1", "GROUP_INVITE_CANCEL",
                        JsonCodec.newObject().put("inviteId", ginaInvite)))) {
            assertTrue(res.response().isOk());
            JsonNode payload = res.response().payload();
            assertEquals(ginaInvite, payload.get("inviteId").asLong());
            assertEquals(gid, payload.get("groupId").asLong());
            assertEquals(gina.userId(), payload.get("inviteeUserId").asLong());
            assertEquals("CANCELLED", payload.get("status").asText());

            assertEquals(1, res.events().size());
            assertEquals(gina.userId(), res.events().get(0).targetUserId());
            assertEquals("INVITE_CANCELLED", res.events().get(0).event().event());
            assertEquals("Alpha", res.events().get(0).event().payload().get("groupName").asText());
        }

        // Respond after cancel -> INVITE_ALREADY_RESPONDED; non-admin cancel -> FORBIDDEN_NOT_ADMIN
        ClientSession ginaSession = newAuthenticatedSession(gina);
        try (RequestRouter.RouteResult res = router.route(
                ginaSession,
                Envelope.request("gir-after-cancel", "GROUP_INVITE_RESPOND",
                        JsonCodec.newObject().put("inviteId", ginaInvite).put("decision", "ACCEPT")))) {
            assertErrorResponse(res.response(), "INVITE_ALREADY_RESPONDED");
        }
        try (RequestRouter.RouteResult res = router.route(
                bobSession,
                Envelope.request("gic-member", "GROUP_INVITE_CANCEL",
                        JsonCodec.newObject().put("inviteId", frankInvite)))) {
            assertErrorResponse(res.response(), "FORBIDDEN_NOT_ADMIN");
        }

        // EVENT_SYNC replays INVITE_RECEIVED for the offline invitee gina
        try (RequestRouter.RouteResult inviteAgain = router.route(
                aliceSession,
                Envelope.request("gi-gina2", "GROUP_INVITE",
                        JsonCodec.newObject().put("groupId", gid).put("username", "gina").put("message", "Sync test")))) {
            assertTrue(inviteAgain.response().isOk(), "re-invite after CANCELLED must be allowed");
        }
        try (RequestRouter.RouteResult sync = router.route(
                ginaSession, Envelope.request("sync-1", "EVENT_SYNC", JsonCodec.newObject()))) {
            assertTrue(sync.response().isOk());
            List<JsonNode> receivedPayloads = new ArrayList<>();
            for (JsonNode ev : sync.response().payload().get("events")) {
                if ("INVITE_RECEIVED".equals(ev.get("event").asText())) {
                    receivedPayloads.add(ev.get("payload"));
                }
            }
            assertFalse(receivedPayloads.isEmpty(), "EVENT_SYNC must replay INVITE_RECEIVED");
            JsonNode latest = receivedPayloads.get(receivedPayloads.size() - 1);
            assertEquals(gid, latest.get("groupId").asLong());
            assertEquals("Alpha", latest.get("groupName").asText());
            assertEquals("alice", latest.get("inviterUsername").asText());
            assertEquals("Sync test", latest.get("message").asText());
        }
    }

    private long newInvite(long groupId, String username, String message) throws Exception {
        try (RequestRouter.RouteResult res = router.route(
                newAuthenticatedSession(alice),
                Envelope.request("gi-" + username, "GROUP_INVITE",
                        JsonCodec.newObject().put("groupId", groupId).put("username", username).put("message", message)))) {
            assertTrue(res.response().isOk());
            return res.response().payload().get("inviteId").asLong();
        }
    }

    @Test
    void binaryChunkErrorsEmitTransferFailedEventAndUploadFinishPreservesTmpOnLockConflict() throws Exception {
        LtvFrame chunk = LtvFrame.binaryChunk(UUID.randomUUID(), 0L, new byte[]{1, 2, 3, 4});

        ClientSession guest = newNegotiatedSession();
        Envelope guestErr = router.handleBinaryChunk(guest, chunk).orElseThrow();
        assertTransferFailedEvent(guestErr, "UNAUTHENTICATED");

        ClientSession aliceSession = newAuthenticatedSession(alice);
        Envelope invalidTransferErr = router.handleBinaryChunk(aliceSession, chunk).orElseThrow();
        assertTransferFailedEvent(invalidTransferErr, "INVALID_TRANSFER");

        // Active upload with bad offset emits TRANSFER_FAILED(INVALID_OFFSET) and aborts staged upload
        UUID upId;
        try (RequestRouter.RouteResult initRes = router.route(
                aliceSession,
                Envelope.request("up-off", "FILE_UPLOAD_INIT",
                        JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("path", "/bad.bin").put("fileSize", 10L)))) {
            upId = UUID.fromString(initRes.response().payload().get("transferId").asText());
        }
        Envelope badOffsetEvent = router.handleBinaryChunk(
                aliceSession, LtvFrame.binaryChunk(upId, 5L, new byte[]{1, 2})).orElseThrow();
        assertTransferFailedEvent(badOffsetEvent, "INVALID_OFFSET");
        assertFalse(uploadStagingManager.hasActiveUpload(aliceSession.connId()));

        // LOCK_CONFLICT on FILE_UPLOAD_FINISH preserves staged upload and succeeds on retry
        byte[] content = "concurrent-lock-check".getBytes(StandardCharsets.UTF_8);
        String expectedSha = sha256Hex(content);
        UUID retryId;
        try (RequestRouter.RouteResult initRes = router.route(
                aliceSession,
                Envelope.request("up-init", "FILE_UPLOAD_INIT",
                        JsonCodec.newObject().put("groupId", alphaGroup.groupId())
                                .put("path", "/report.txt").put("fileSize", content.length)))) {
            assertTrue(initRes.response().isOk());
            assertFalse(initRes.response().payload().has("nextOffset"));
            retryId = UUID.fromString(initRes.response().payload().get("transferId").asText());
        }
        assertTrue(router.handleBinaryChunk(aliceSession, LtvFrame.binaryChunk(retryId, 0L, content)).isEmpty());

        ObjectNode finishPayload = JsonCodec.newObject()
                .put("transferId", retryId.toString())
                .put("sha256", expectedSha);
        try (PathLockManager.LockLease readLock =
                     lockManager.tryReadLock(alphaGroup.groupId(), "/report.txt").orElseThrow();
             RequestRouter.RouteResult finishConflict = router.route(
                     aliceSession, Envelope.request("up-fin-1", "FILE_UPLOAD_FINISH", finishPayload))) {
            assertNotNull(readLock);
            assertErrorResponse(finishConflict.response(), "LOCK_CONFLICT");
        }
        assertTrue(uploadStagingManager.hasActiveUpload(aliceSession.connId()));

        try (RequestRouter.RouteResult finishOk = router.route(
                aliceSession, Envelope.request("up-fin-2", "FILE_UPLOAD_FINISH", finishPayload))) {
            assertTrue(finishOk.response().isOk());
            assertFalse(finishOk.response().payload().get("overwritten").asBoolean());
            assertTrue(Files.exists(groupStore.groupDirectory(alphaGroup.groupId()).resolve("report.txt")));
        }
    }

    @Test
    void asyncDownloadCanBeAbortedViaFileDownloadAbortAndKickOverTcpServer() throws Exception {
        byte[] big = new byte[DownloadStreamer.CHUNK_SIZE * 4];
        Arrays.fill(big, (byte) 'A');
        ClientSession seedSession = newAuthenticatedSession(alice);
        uploadFile(seedSession, alphaGroup.groupId(), "/big.bin", big, false, false);

        DownloadStreamer slowStreamer = new DownloadStreamer(fileMetadataStore, lockManager, uploadStagingManager, 40L);
        RequestRouter slowRouter = new RequestRouter(
                userStore, groupStore, fileMetadataStore, lockManager, uploadStagingManager, slowStreamer, eventStore, registry);

        try (TcpServer tcpServer = new TcpServer(0, registry, slowRouter)) {
            tcpServer.start();
            try (Socket sock = new Socket("127.0.0.1", tcpServer.actualPort())) {
                sock.setSoTimeout(3000);
                sendReq(sock, "h1", "HELLO", JsonCodec.newObject().put("protocolVersion", 2));
                assertTrue(readJson(sock).isOk());

                sendReq(sock, "l1", "AUTH_LOGIN",
                        JsonCodec.newObject().put("username", "bob").put("password", "pass1234"));
                assertTrue(readJson(sock).isOk());

                sendReq(sock, "dl1", "FILE_DOWNLOAD_INIT",
                        JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("path", "/big.bin"));
                Envelope dlInitResp = readJson(sock);
                assertTrue(dlInitResp.isOk());
                UUID dlId = UUID.fromString(dlInitResp.payload().get("transferId").asText());

                // Read first binary chunk while download streams asynchronously
                LtvFrame firstChunk = LtvCodec.readFrame(sock.getInputStream());
                assertTrue(firstChunk.isBinaryChunk());
                assertEquals(dlId, firstChunk.transferId());

                // HEARTBEAT_PING succeeds concurrently during async download
                sendReq(sock, "hb-dl", "HEARTBEAT_PING", JsonCodec.newObject());
                Envelope hbResp = readJsonSkippingBinary(sock);
                assertTrue(hbResp.isOk());
                assertEquals("hb-dl", hbResp.reqId());

                // FILE_DOWNLOAD_ABORT stops stream and releases PathLockManager read lock
                sendReq(sock, "ab-1", "FILE_DOWNLOAD_ABORT",
                        JsonCodec.newObject().put("transferId", dlId.toString()));
                Envelope abortResp = readJsonSkippingBinary(sock);
                assertTrue(abortResp.isOk());
                assertTrue(abortResp.payload().get("aborted").asBoolean());

                assertTrue(lockManager.snapshot().isEmpty());

                // Start a second download and abort it via GROUP_KICK from Alice
                sendReq(sock, "dl2", "FILE_DOWNLOAD_INIT",
                        JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("path", "/big.bin"));
                Envelope dl2Resp = readJsonSkippingBinary(sock);
                assertTrue(dl2Resp.isOk());

                LtvFrame chunk2 = LtvCodec.readFrame(sock.getInputStream());
                assertTrue(chunk2.isBinaryChunk());

                try (RequestRouter.RouteResult kickRes = slowRouter.route(
                        seedSession,
                        Envelope.request("k-dl", "GROUP_KICK",
                                JsonCodec.newObject().put("groupId", alphaGroup.groupId()).put("targetUserId", bob.userId())))) {
                    assertTrue(kickRes.response().isOk());
                }

                List<Envelope> tailEvents = new ArrayList<>();
                for (int i = 0; i < 8; i++) {
                    LtvFrame f = LtvCodec.readFrame(sock.getInputStream());
                    if (f != null && f.isJson()) {
                        tailEvents.add(JsonCodec.fromFrame(f));
                        if (tailEvents.stream().anyMatch(e -> "TRANSFER_FAILED".equals(e.event()))) {
                            break;
                        }
                    }
                }
                Envelope tf = tailEvents.stream()
                        .filter(e -> "TRANSFER_FAILED".equals(e.event()))
                        .findFirst()
                        .orElseThrow();
                assertTransferFailedEvent(tf, "TRANSFER_ABORTED");
                assertTrue(lockManager.snapshot().isEmpty());
            }
        }
    }

    @Test
    void groupInviteListResolvesGroupAndActorCorrectlyForSecondGroup() throws Exception {
        // Regression guard for swapped listInvites args: the admin's userId (1) differs
        // from the target groupId (2), so a swapped call would resolve invites for group 1
        // with bob (userId=2) as the actor and fail RBAC.
        GroupRecord betaGroup = groupStore.createGroup(alice.userId(), "Beta", "Second workspace");
        assertTrue(betaGroup.groupId() != alice.userId());

        UserRecord dave = userStore.register("dave", "pass1234", "Dave Invitee");
        GroupStore.CreateInviteResult invite = groupStore.createInvite(
                betaGroup.groupId(), alice.userId(), "dave", "Welcome to Beta");

        ClientSession aliceSession = newAuthenticatedSession(alice);
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gil-beta", "GROUP_INVITE_LIST",
                        JsonCodec.newObject().put("groupId", betaGroup.groupId())))) {
            assertTrue(res.response().isOk());
            JsonNode payload = res.response().payload();
            assertEquals(betaGroup.groupId(), payload.get("groupId").asLong());
            JsonNode inviteNode = payload.get("invites").get(0);
            assertEquals(invite.invite().inviteId(), inviteNode.get("inviteId").asLong());
            assertEquals(dave.userId(), inviteNode.get("inviteeUserId").asLong());
            assertEquals("dave", inviteNode.get("username").asText());
            assertEquals("Welcome to Beta", inviteNode.get("message").asText());
            assertEquals("PENDING", inviteNode.get("status").asText());
            assertTrue(inviteNode.get("respondedAt").isNull());
        }
        try (RequestRouter.RouteResult res = router.route(
                aliceSession,
                Envelope.request("gil-beta-accepted", "GROUP_INVITE_LIST",
                        JsonCodec.newObject().put("groupId", betaGroup.groupId()).put("status", "ACCEPTED")))) {
            assertTrue(res.response().isOk());
            assertTrue(res.response().payload().get("invites").isEmpty());
        }
    }

    private UUID uploadFile(
            ClientSession session,
            long groupId,
            String path,
            byte[] content,
            boolean overwrite,
            boolean expectedOverwritten) throws Exception {
        UUID transferId;
        try (RequestRouter.RouteResult init = router.route(
                session,
                Envelope.request("up-i-" + path, "FILE_UPLOAD_INIT",
                        JsonCodec.newObject()
                                .put("groupId", groupId)
                                .put("path", path)
                                .put("fileSize", content.length)
                                .put("overwrite", overwrite)))) {
            assertTrue(init.response().isOk());
            transferId = UUID.fromString(init.response().payload().get("transferId").asText());
        }
        for (int offset = 0; offset < content.length; offset += LtvFrame.MAX_CHUNK_LEN) {
            int len = Math.min(LtvFrame.MAX_CHUNK_LEN, content.length - offset);
            assertTrue(router.handleBinaryChunk(
                    session, LtvFrame.binaryChunk(transferId, offset, content, offset, len)).isEmpty());
        }
        try (RequestRouter.RouteResult fin = router.route(
                session,
                Envelope.request("up-f-" + path, "FILE_UPLOAD_FINISH",
                        JsonCodec.newObject().put("transferId", transferId.toString()).put("sha256", sha256Hex(content))))) {
            assertTrue(fin.response().isOk());
            assertEquals(expectedOverwritten, fin.response().payload().get("overwritten").asBoolean());
        }
        return transferId;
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

    private ClientSession newAuthenticatedSession(UserRecord user) {
        ClientSession session = newNegotiatedSession();
        session.bindUser(user.userId(), user.username(), user.fullName());
        return session;
    }

    private static void sendReq(Socket sock, String reqId, String cmd, ObjectNode payload) throws IOException {
        LtvCodec.writeFrame(sock.getOutputStream(), JsonCodec.toFrame(Envelope.request(reqId, cmd, payload)));
    }

    private static Envelope readJson(Socket sock) throws IOException {
        return JsonCodec.fromFrame(LtvCodec.readFrame(sock.getInputStream()));
    }

    private static Envelope readJsonSkippingBinary(Socket sock) throws IOException {
        while (true) {
            LtvFrame frame = LtvCodec.readFrame(sock.getInputStream());
            assertNotNull(frame);
            if (frame.isJson()) {
                return JsonCodec.fromFrame(frame);
            }
        }
    }

    private static void assertErrorResponse(Envelope response, String expectedCode) {
        assertEquals(Envelope.KIND_RESPONSE, response.kind());
        assertFalse(response.isOk());
        assertNull(response.cmd());
        assertNotNull(response.error());
        assertEquals(expectedCode, response.error().code());
    }

    private static void assertTransferFailedEvent(Envelope event, String expectedCode) {
        assertEquals(Envelope.KIND_EVENT, event.kind());
        assertEquals("TRANSFER_FAILED", event.event());
        assertNull(event.eventId());
        assertEquals(expectedCode, event.payload().get("code").asText());
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }
}
