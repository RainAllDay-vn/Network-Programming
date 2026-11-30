package com.fileshare.server.pipeline;

import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.ConnectionState;
import com.fileshare.server.net.Envelope;

import java.util.Optional;

/**
 * Enforces connection-state and role-based access rules (Slides 3 & 12 of Slide_HUST.tex).
 */
public final class RbacGuard {

    /**
     * Checks whether the session is permitted to invoke a known command.
     *
     * @return empty if authorized, or an error {@link Envelope} explaining the denial.
     */
    public Optional<Envelope> authorize(ClientSession session, String reqId, String cmd) {
        return switch (cmd) {
            case "HEARTBEAT_PING" -> {
                if (session.state() == ConnectionState.DISCONNECTED) {
                    yield Optional.of(Envelope.error(reqId, cmd, "UNAUTHENTICATED", "Connection is closed."));
                }
                yield Optional.empty();
            }
            case "AUTH_REGISTER", "AUTH_LOGIN" -> {
                if (session.isAuthenticated()) {
                    yield Optional.of(Envelope.error(
                            reqId,
                            cmd,
                            "ALREADY_AUTHENTICATED",
                            "Already logged in as '" + session.username() + "'. Logout first."));
                }
                yield Optional.empty();
            }
            case "AUTH_LOGOUT" -> {
                if (!session.isAuthenticated()) {
                    yield Optional.of(Envelope.error(
                            reqId,
                            cmd,
                            "UNAUTHENTICATED",
                            "Authentication required before calling " + cmd + "."));
                }
                yield Optional.empty();
            }
            default -> Optional.empty();
        };
    }
}
