package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.Membership;

/**
 * Pushes events to every connection on which a user is logged in. Offline users get nothing and
 * discover the change through the list commands.
 */
public final class Notifier {

    private final SessionRegistry registry;

    private final GroupStore groups;

    Notifier(SessionRegistry registry, GroupStore groups) {
        this.registry = registry;
        this.groups = groups;
    }

    /** Sends to every member of the group, except the connection that caused the change. */
    void group(long groupId, ClientSession origin, String event, ObjectNode payload) {
        for (Membership member : groups.members(groupId)) {
            for (ClientSession session : registry.findByUserId(member.userId())) {
                if (session != origin) {
                    session.push(Envelope.event(event, payload));
                }
            }
        }
    }

    void send(long userId, String event, ObjectNode payload) {
        for (ClientSession session : registry.findByUserId(userId)) {
            session.push(Envelope.event(event, payload));
        }
    }
}
