package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.tui.ClientState;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Group and invite operations must send exactly the same commands and payloads
 * as the TUI handlers (gcreate/gupdate/gdelete/gjoin/myrequests/jcancel/gpending/
 * greview/gmembers/gleave/kick/transferadmin/use/ginvite/myinvites/irespond/
 * icancel/ginvites) and maintain the same ClientState caches.
 */
class ClientControllerGroupsTest extends ControllerTestBase {

    @Test
    void listGroupsSendsFilterAndCachesGroups() throws Exception {
        connectAndLogin();
        server.onRequest("GROUP_LIST", (req, out) -> {
            assertEquals("MY_GROUPS", req.payload().path("filter").asText());
            ObjectNode resp = JsonCodec.newObject();
            resp.putArray("groups").addObject()
                    .put("groupId", 3L)
                    .put("groupName", "Gamma")
                    .put("description", "Third")
                    .put("role", "ADMIN")
                    .put("adminUsername", "alice");
            out.send(Envelope.ok(req.reqId(), resp));
        });

        List<ClientState.CachedGroup> groups = controller.listGroups("MY_GROUPS").get(5, TimeUnit.SECONDS);

        assertEquals(1, groups.size());
        assertEquals("Gamma", groups.get(0).name());
        assertEquals("ADMIN", groups.get(0).role());
        assertEquals(1, controller.clientState().cachedGroups().size());
    }

    @Test
    void groupCreateUpdateDeleteSendExactPayloadsAndMaintainCaches() throws Exception {
        connectAndLogin();
        controller.clientState().updateCachedGroups(List.of(
                new ClientState.CachedGroup(1L, "Old", "d", "ADMIN", "alice")));
        server.onRequest("GROUP_UPDATE", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject()
                        .put("groupId", 1L)
                        .put("groupName", "Renamed")
                        .put("description", "New desc"))));

        controller.createGroup("Engineering", "core team").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded create = server.awaitRequest("GROUP_CREATE");
        assertEquals("Engineering", create.payload().path("groupName").asText());
        assertEquals("core team", create.payload().path("description").asText());

        controller.updateGroup(1L, "Renamed", "New desc").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded update = server.awaitRequest("GROUP_UPDATE");
        assertEquals(1L, update.payload().path("groupId").asLong());
        assertEquals("Renamed", update.payload().path("groupName").asText());
        assertEquals("New desc", update.payload().path("description").asText());
        assertTrue(controller.clientState().cachedGroups().isEmpty(),
                "GROUP_UPDATE ok must invalidate the group cache");

        controller.deleteGroup(1L).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded delete = server.awaitRequest("GROUP_DELETE");
        assertEquals(1L, delete.payload().path("groupId").asLong());
    }

    @Test
    void updateGroupWithNullFieldsOmitsOptionalKeys() throws Exception {
        connectAndLogin();
        controller.updateGroup(2L, "OnlyName", null).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded update = server.awaitRequest("GROUP_UPDATE");
        assertTrue(update.payload().has("groupName"));
        assertTrue(!update.payload().has("description"),
                "null description must be omitted like the TUI does");
    }

    @Test
    void joinRequestLifecycleSendsExactPayloads() throws Exception {
        connectAndLogin();

        controller.requestJoin(4L, "please").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded join = server.awaitRequest("GROUP_JOIN_REQ");
        assertEquals(4L, join.payload().path("groupId").asLong());
        assertEquals("please", join.payload().path("message").asText());

        controller.myJoinRequests("PENDING").get(5, TimeUnit.SECONDS);
        assertEquals("PENDING", server.awaitRequest("GROUP_JOIN_MINE").payload().path("status").asText());

        controller.myJoinRequests(null).get(5, TimeUnit.SECONDS);
        assertTrue(!server.awaitRequest("GROUP_JOIN_MINE").payload().has("status"),
                "null status must omit the key like the TUI does");

        controller.cancelJoinRequest(77L).get(5, TimeUnit.SECONDS);
        assertEquals(77L, server.awaitRequest("GROUP_JOIN_CANCEL").payload().path("joinRequestId").asLong());

        controller.pendingJoinRequests(4L, null).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded pending = server.awaitRequest("GROUP_JOIN_LIST");
        assertEquals(4L, pending.payload().path("groupId").asLong());
        assertTrue(!pending.payload().has("status"));

        controller.reviewJoinRequest(9L, "accept").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded review = server.awaitRequest("GROUP_JOIN_REVIEW");
        assertEquals(9L, review.payload().path("joinRequestId").asLong());
        assertEquals("ACCEPT", review.payload().path("decision").asText(),
                "decision must be normalized to uppercase like the TUI does");
    }

    @Test
    void membersLeaveKickTransferAdminSendExactPayloadsAndMaintainWorkspace() throws Exception {
        connectAndLogin();
        server.onRequest("GROUP_LEAVE", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject().put("groupId", req.payload().path("groupId").asLong()))));
        controller.useGroup(5L).get(5, TimeUnit.SECONDS);
        assertEquals(Long.valueOf(5L), controller.clientState().activeGroupId());

        controller.groupMembers(5L).get(5, TimeUnit.SECONDS);
        assertEquals(5L, server.awaitRequest("GROUP_MEMBERS").payload().path("groupId").asLong());

        controller.kickMember(5L, 20L).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded kick = server.awaitRequest("GROUP_KICK");
        assertEquals(5L, kick.payload().path("groupId").asLong());
        assertEquals(20L, kick.payload().path("targetUserId").asLong());

        controller.transferAdmin(5L, 21L).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded transfer = server.awaitRequest("GROUP_TRANSFER_ADMIN");
        assertEquals(5L, transfer.payload().path("groupId").asLong());
        assertEquals(21L, transfer.payload().path("targetUserId").asLong());

        controller.leaveGroup(5L).get(5, TimeUnit.SECONDS);
        assertEquals(5L, server.awaitRequest("GROUP_LEAVE").payload().path("groupId").asLong());
        assertNull(controller.clientState().activeGroupId(),
                "leaving the active group must clear the workspace like the TUI does");
    }

    @Test
    void useGroupListsRootDirectoryBeforeActivatingGroup() throws Exception {
        connectAndLogin();
        server.onRequest("DIR_LIST", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject()
                        .put("groupId", req.payload().path("groupId").asLong())
                        .put("path", "/")
                        .putArray("entries"))));

        ClientController.DirListing listing = controller.useGroup(7L).get(5, TimeUnit.SECONDS);

        StubFileServer.Recorded dirList = server.awaitRequest("DIR_LIST");
        assertEquals(7L, dirList.payload().path("groupId").asLong());
        assertEquals("/", dirList.payload().path("path").asText());
        assertEquals(Long.valueOf(7L), controller.clientState().activeGroupId());
        assertEquals("/", listing.path());
    }

    @Test
    void inviteLifecycleSendsExactPayloadsAndInvalidatesCacheOnAccept() throws Exception {
        connectAndLogin();
        controller.clientState().updateCachedGroups(List.of(
                new ClientState.CachedGroup(3L, "Gamma", "d", "ADMIN", "alice")));
        server.onRequest("GROUP_INVITE_RESPOND", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject()
                        .put("inviteId", 5L)
                        .put("groupId", 3L)
                        .put("status", "ACCEPTED"))));

        controller.inviteUser(3L, "bob", "Welcome aboard").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded invite = server.awaitRequest("GROUP_INVITE");
        assertEquals(3L, invite.payload().path("groupId").asLong());
        assertEquals("bob", invite.payload().path("username").asText());
        assertEquals("Welcome aboard", invite.payload().path("message").asText());

        controller.myInvites(null).get(5, TimeUnit.SECONDS);
        assertTrue(!server.awaitRequest("GROUP_INVITE_MINE").payload().has("status"));

        controller.respondInvite(5L, "accept").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded respond = server.awaitRequest("GROUP_INVITE_RESPOND");
        assertEquals(5L, respond.payload().path("inviteId").asLong());
        assertEquals("ACCEPT", respond.payload().path("decision").asText());
        assertTrue(controller.clientState().cachedGroups().isEmpty(),
                "accepted invite must invalidate the group cache like the TUI does");

        controller.cancelInvite(6L).get(5, TimeUnit.SECONDS);
        assertEquals(6L, server.awaitRequest("GROUP_INVITE_CANCEL").payload().path("inviteId").asLong());

        controller.groupInvites(3L, "PENDING").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded list = server.awaitRequest("GROUP_INVITE_LIST");
        assertEquals(3L, list.payload().path("groupId").asLong());
        assertEquals("PENDING", list.payload().path("status").asText());
    }
}
