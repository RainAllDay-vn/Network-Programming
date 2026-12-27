package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When a live push or sync replay removes the user's membership or deletes a
 * group, the client caches change immediately — the GUI listener must be told
 * via {@code onCachesChanged} so it can re-render, without waiting for the
 * user to press refresh.
 */
class ClientControllerEventCacheTest extends ControllerTestBase {

    @Test
    void selfKickClearsWorkspaceAndNotifiesCacheListeners() throws Exception {
        activateActiveGroup();
        cacheChanges.clear();

        pushLiveEvent("GROUP_MEMBER_REMOVED", JsonCodec.newObject()
                .put("groupId", 1L)
                .put("userId", 10L)
                .put("username", "alice")
                .put("groupName", "G")
                .put("byUser", "bob"));

        assertEquals(1, cacheChanges.size(),
                "self-kick mutates the group + workspace caches; the view must be notified");
        assertNull(controller.clientState().activeGroupId(),
                "self-kick must clear the active group like the TUI does");
    }

    @Test
    void groupDeletionNotifiesCacheListeners() throws Exception {
        activateActiveGroup();
        cacheChanges.clear();

        pushLiveEvent("GROUP_DELETED", JsonCodec.newObject()
                .put("groupId", 1L)
                .put("groupName", "G")
                .put("byUser", "bob"));

        assertEquals(1, cacheChanges.size(),
                "group deletion mutates the caches; the view must be notified");
        assertNull(controller.clientState().activeGroupId());
    }

    @Test
    void selfKickDuringSyncReplayAlsoNotifiesCacheListeners() throws Exception {
        activateActiveGroup();
        cacheChanges.clear();

        server.onRequest("EVENT_SYNC", (req, out) -> {
            ObjectNode resp = JsonCodec.newObject();
            ObjectNode ev = resp.putArray("events").addObject();
            ev.put("eventId", 201L);
            ev.put("event", "GROUP_MEMBER_REMOVED");
            ev.set("payload", JsonCodec.newObject()
                    .put("groupId", 1L)
                    .put("userId", 10L)
                    .put("username", "alice")
                    .put("groupName", "G")
                    .put("byUser", "bob"));
            resp.put("latestEventId", 201L);
            resp.put("hasMore", false);
            out.send(Envelope.ok(req.reqId(), resp));
        });

        controller.syncFrom(0L, 100).get(5, TimeUnit.SECONDS);

        assertTrue(cacheChanges.size() >= 1,
                "sync replay of a self-kick must notify cache listeners too");
        assertNull(controller.clientState().activeGroupId());
    }

    private void activateActiveGroup() throws Exception {
        connectAndLogin();
        controller.useGroup(1L).get(5, TimeUnit.SECONDS);
        assertEquals(1L, controller.clientState().activeGroupId());
        cacheChanges.clear();
    }

    private void pushLiveEvent(String eventName, ObjectNode payload) throws Exception {
        server.onRequest("HEARTBEAT_PING", (req, out) -> {
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject().put("timestamp", 1L)));
            out.send(Envelope.event(101L, eventName, payload));
        });
        controller.ping().get(5, TimeUnit.SECONDS);
        // The EVENT frame is handled by the reader thread after the RESPONSE wakes
        // ping(); wait for it instead of racing it.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (cacheChanges.isEmpty() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }
}
