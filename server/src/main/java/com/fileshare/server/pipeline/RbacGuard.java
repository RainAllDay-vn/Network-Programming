package com.fileshare.server.pipeline;

import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.ConnectionState;
import com.fileshare.server.net.Envelope;

import java.util.Optional;
import java.util.Set;

/**
 * Enforces connection-state and role-based access rules (Slides 3 & 12 of Slide_HUST.tex).
 */
public final class RbacGuard {

    private static final Set<String> AUTH_REQUIRED_COMMANDS = Set.of(
            "AUTH_LOGOUT",
            "GROUP_CREATE",
            "GROUP_LIST",
            "GROUP_JOIN_REQ",
            "GROUP_JOIN_REVIEW",
            "GROUP_JOIN_LIST",
            "GROUP_MEMBERS",
            "GROUP_LEAVE");

    /**
     * Checks whether the session is permitted to invoke a known command.
     *
     * @return empty if authorized, or an error {@link Envelope} explaining the denial.
     */
    public Optional<Envelope> authorize(ClientSession session, String reqId, String cmd) {
        if ("HEARTBEAT_PING".equals(cmd)) {
            if (session.state() == ConnectionState.DISCONNECTED) {
                return Optional.of(Envelope.error(reqId, cmd, "UNAUTHENTICATED", "Connection is closed."));
            }
            return Optional.empty();
        }

        if ("AUTH_REGISTER".equals(cmd) || "AUTH_LOGIN".equals(cmd)) {
            if (session.isAuthenticated()) {
                return Optional.of(Envelope.error(
                        reqId,
                        cmd,
                        "ALREADY_AUTHENTICATED",
                        "Already logged in as '" + session.username() + "'. Logout first."));
            }
            return Optional.empty();
        }

        if (AUTH_REQUIRED_COMMANDS.contains(cmd) && !session.isAuthenticated()) {
            return Optional.of(Envelope.error(
                    reqId,
                    cmd,
                    "UNAUTHENTICATED",
                    "Authentication required before calling " + cmd + "."));
        }

        return Optional.empty();
    }
}
