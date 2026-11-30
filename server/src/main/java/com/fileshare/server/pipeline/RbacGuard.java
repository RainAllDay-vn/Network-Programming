package com.fileshare.server.pipeline;

import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.ConnectionState;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.storage.GroupRole;
import com.fileshare.server.storage.GroupStore;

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
            "GROUP_LEAVE",
            "DIR_LIST",
            "DIR_CREATE",
            "FILE_INFO",
            "FILE_UPLOAD_INIT",
            "FILE_UPLOAD_FINISH",
            "FILE_UPLOAD_ABORT",
            "FILE_DOWNLOAD_INIT",
            "FILE_RENAME",
            "DIR_RENAME",
            "FILE_DELETE",
            "DIR_DELETE");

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

    /**
     * Verifies group existence and approved membership (MEMBER or ADMIN).
     */
    public Optional<Envelope> requireGroupMember(
            ClientSession session,
            GroupStore groupStore,
            String reqId,
            String cmd,
            long groupId) {
        if (groupStore.findGroup(groupId).isEmpty()) {
            return Optional.of(Envelope.error(reqId, cmd, "NOT_FOUND", "Group not found: " + groupId));
        }
        Optional<GroupRole> role = groupStore.getRole(groupId, session.userId());
        if (role.isEmpty()) {
            return Optional.of(Envelope.error(
                    reqId,
                    cmd,
                    "FORBIDDEN_NOT_MEMBER",
                    "Only approved members of group " + groupId + " can perform " + cmd + "."));
        }
        return Optional.empty();
    }

    /**
     * Verifies group existence and Group Admin role (Slide 3 & Slide 8).
     */
    public Optional<Envelope> requireGroupAdmin(
            ClientSession session,
            GroupStore groupStore,
            String reqId,
            String cmd,
            long groupId) {
        if (groupStore.findGroup(groupId).isEmpty()) {
            return Optional.of(Envelope.error(reqId, cmd, "NOT_FOUND", "Group not found: " + groupId));
        }
        Optional<GroupRole> role = groupStore.getRole(groupId, session.userId());
        if (role.isEmpty() || role.get() != GroupRole.ADMIN) {
            return Optional.of(Envelope.error(
                    reqId,
                    cmd,
                    "FORBIDDEN_NOT_ADMIN",
                    "Only Group Admin can perform " + cmd + "."));
        }
        return Optional.empty();
    }
}
