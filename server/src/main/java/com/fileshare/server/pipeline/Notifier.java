package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.SessionRegistry;

/**
 * Pushes events to every connection on which a user is logged in. Offline users get nothing and
 * discover the change through the list commands.
 */
public final class Notifier {

    private final SessionRegistry registry;

    Notifier(SessionRegistry registry) {
        this.registry = registry;
    }

    void send(long userId, String event, ObjectNode payload) {
        for (ClientSession session : registry.findByUserId(userId)) {
            session.push(Envelope.event(event, payload));
        }
    }
}
