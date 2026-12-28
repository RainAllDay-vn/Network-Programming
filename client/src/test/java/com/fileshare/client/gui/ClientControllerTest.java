package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.ConnectionState;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire-contract tests for the GUI controller: every operation must send the same
 * command and payload as the TUI (ClientTui), and update the shared ClientState
 * the same way. A dropped command, wrong payload field, or missing state change
 * is a parity break.
 */
class ClientControllerTest extends ControllerTestBase {

    @Test
    void connectPerformsV2HelloHandshakeAndCapturesServerLimits() throws Exception {
        ClientController.ConnectInfo info = controller
                .connect("127.0.0.1", server.port())
                .get(5, TimeUnit.SECONDS);

        assertEquals(ConnectionState.NEGOTIATED, controller.connection().state());
        assertEquals(104_857_600L, info.maxUploadBytes());
        assertEquals(104_857_600L, controller.clientState().maxUploadBytes());

        StubFileServer.Recorded hello = server.awaitRequest("HELLO");
        assertEquals(2, hello.payload().path("protocolVersion").asInt());
    }

    @Test
    void connectToUnreachablePortFailsFutureWithoutThrowing() throws Exception {
        CompletableFuture<ClientController.ConnectInfo> future =
                controller.connect("127.0.0.1", 1);

        var thrown = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertTrue(thrown.getCause() instanceof IOException);
        assertNull(controller.connection().host());
    }

    @Test
    void loginSendsCredentialsSetsUserAndSyncsMissedEventsSilently() throws Exception {
        controller.connect("127.0.0.1", server.port()).get(5, TimeUnit.SECONDS);
        server.onRequest("EVENT_SYNC", (req, out) -> {
            ObjectNode resp = JsonCodec.newObject();
            ObjectNode ev = resp.putArray("events").addObject();
            ev.put("eventId", 5L);
            ev.put("event", "GROUP_FILE_ADDED");
            ev.set("payload", JsonCodec.newObject()
                    .put("groupId", 1L)
                    .put("path", "/missed.txt")
                    .put("byUser", "bob")
                    .put("size", 42L));
            resp.put("latestEventId", 5L);
            resp.put("hasMore", false);
            out.send(Envelope.ok(req.reqId(), resp));
        });

        ClientController.LoginInfo login = controller
                .login("alice", "secret".toCharArray())
                .get(5, TimeUnit.SECONDS);

        assertEquals(10L, login.userId());
        assertEquals("alice", login.username());
        assertEquals("Alice Example", login.fullName());
        assertEquals("alice", controller.clientState().username());
        assertTrue(controller.clientState().isAuthenticated());
        assertEquals(5L, controller.clientState().lastEventId());

        StubFileServer.Recorded auth = server.awaitRequest("AUTH_LOGIN");
        assertEquals("alice", auth.payload().path("username").asText());
        assertEquals("secret", auth.payload().path("password").asText());

        StubFileServer.Recorded sync = server.awaitRequest("EVENT_SYNC");
        assertEquals(0L, sync.payload().path("afterEventId").asLong());
        assertEquals(100, sync.payload().path("limit").asInt());

        assertEquals(1, notifications.size());
        assertTrue(notifications.get(0).contains("/missed.txt"));
    }

    @Test
    void loginFailureEnvelopeKeepsClientUnauthenticated() throws Exception {
        controller.connect("127.0.0.1", server.port()).get(5, TimeUnit.SECONDS);
        server.onRequest("AUTH_LOGIN", (req, out) -> out.send(Envelope.error(
                req.reqId(), "AUTH_FAILED", "Bad credentials")));

        var thrown = assertThrows(ExecutionException.class,
                () -> controller.login("alice", "bad".toCharArray()).get(5, TimeUnit.SECONDS));
        assertTrue(thrown.getCause() instanceof IOException);

        assertNull(controller.clientState().username());
        assertEquals(ConnectionState.NEGOTIATED, controller.connection().state());
    }

    @Test
    void registerChangePasswordLogoutPingSendExactPayloads() throws Exception {
        controller.connect("127.0.0.1", server.port()).get(5, TimeUnit.SECONDS);

        controller.register("carol", "pw1234".toCharArray(), "Carol Example").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded reg = server.awaitRequest("AUTH_REGISTER");
        assertEquals("carol", reg.payload().path("username").asText());
        assertEquals("pw1234", reg.payload().path("password").asText());
        assertEquals("Carol Example", reg.payload().path("fullName").asText());

        controller.changePassword("oldp".toCharArray(), "newp".toCharArray()).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded passwd = server.awaitRequest("AUTH_CHANGE_PASSWORD");
        assertEquals("oldp", passwd.payload().path("oldPassword").asText());
        assertEquals("newp", passwd.payload().path("newPassword").asText());

        controller.ping().get(5, TimeUnit.SECONDS);
        server.awaitRequest("HEARTBEAT_PING");

        controller.logout().get(5, TimeUnit.SECONDS);
        server.awaitRequest("AUTH_LOGOUT");
        assertNull(controller.clientState().username());
    }

    @Test
    void reconnectToDifferentEndpointResetsEventWatermarks() throws Exception {
        server.setEventSeed(5L);
        controller.connect("127.0.0.1", server.port()).get(5, TimeUnit.SECONDS);
        controller.login("alice", "secret".toCharArray()).get(5, TimeUnit.SECONDS);
        controller.disconnect().get(5, TimeUnit.SECONDS);
        assertEquals(List.of(0L), server.syncAfterIds());
        assertEquals(5L, controller.clientState().lastEventId());

        try (StubFileServer serverB = new StubFileServer()) {
            serverB.setEventSeed(5L);
            serverB.start();
            controller.connect("127.0.0.1", serverB.port()).get(5, TimeUnit.SECONDS);
            controller.login("alice", "secret".toCharArray()).get(5, TimeUnit.SECONDS);
            assertEquals(List.of(0L), serverB.syncAfterIds(),
                    "Different endpoint must reset watermarks and re-sync from 0");
            assertEquals(5L, controller.clientState().lastEventId());
        }
    }

    @Test
    void reconnectToSameEndpointPreservesEventWatermarks() throws Exception {
        server.setEventSeed(5L);
        controller.connect("127.0.0.1", server.port()).get(5, TimeUnit.SECONDS);
        controller.login("alice", "secret".toCharArray()).get(5, TimeUnit.SECONDS);
        controller.disconnect().get(5, TimeUnit.SECONDS);

        controller.connect("127.0.0.1", server.port()).get(5, TimeUnit.SECONDS);
        controller.login("alice", "secret".toCharArray()).get(5, TimeUnit.SECONDS);
        assertEquals(List.of(0L, 5L), server.syncAfterIds(),
                "Same endpoint must keep lastEventId=5 and resume sync from there");
    }
}
