package com.fileshare.server.pipeline;

import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.ConnectionState;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.storage.GroupRole;
import com.fileshare.server.storage.GroupStore;

import java.util.Optional;
import java.util.Set;

/**
 * Enforces protocol v2 connection-state FSM and role-based access rules.
 */
public final class RbacGuard {

    private static final Set<String> AUTH_REQUIRED_COMMANDS = Set.of(
            "AUTH_LOGOUT",
            "AUTH_CHANGE_PASSWORD",
            "EVENT_SYNC",
            "GROUP_CREATE",
            "GROUP_UPDATE",
            "GROUP_DELETE",
            "GROUP_LIST",
            "GROUP_MEMBERS",
            "GROUP_JOIN_REQ",
            "GROUP_JOIN_MINE",
            "GROUP_JOIN_CANCEL",
            "GROUP_JOIN_LIST",
            "GROUP_JOIN_REVIEW",
            "GROUP_INVITE",
            "GROUP_INVITE_MINE",
            "GROUP_INVITE_LIST",
            "GROUP_INVITE_RESPOND",
            "GROUP_INVITE_CANCEL",
            "GROUP_LEAVE",
            "GROUP_KICK",
            "GROUP_TRANSFER_ADMIN",
            "DIR_LIST",
            "DIR_CREATE",
            "ENTRY_INFO",
            "FILE_SEARCH",
            "ENTRY_RENAME",
            "ENTRY_MOVE",
            "ENTRY_COPY",
            "ENTRY_DELETE",
            "FILE_UPLOAD_INIT",
            "FILE_UPLOAD_FINISH",
            "FILE_UPLOAD_ABORT",
            "FILE_DOWNLOAD_INIT",
            "FILE_DOWNLOAD_ABORT");

    /**
     * Checks whether the session is permitted to invoke a known command.
     *
     * @return empty if authorized, or an error {@link Envelope} explaining the denial.
     */
    public Optional<Envelope> authorize(ClientSession session, String reqId, String cmd) {
        ConnectionState state = session.state();
        if (state == ConnectionState.DISCONNECTED) {
            return Optional.of(Envelope.error(reqId, "BAD_REQUEST", "Connection is closed."));
        }

        if ("HELLO".equals(cmd) || "HEARTBEAT_PING".equals(cmd)) {
            return Optional.empty();
        }

        if (state == ConnectionState.CONNECTED) {
            return Optional.of(Envelope.error(
                    reqId,
                    "HANDSHAKE_REQUIRED",
                    "HELLO handshake required before calling " + cmd + "."));
        }

        if ("AUTH_REGISTER".equals(cmd) || "AUTH_LOGIN".equals(cmd)) {
            if (session.isAuthenticated()) {
                return Optional.of(Envelope.error(
                        reqId,
                        "ALREADY_AUTHENTICATED",
                        "Already logged in as '" + session.username() + "'. Logout first."));
            }
            return Optional.empty();
        }

        if (AUTH_REQUIRED_COMMANDS.contains(cmd) && !session.isAuthenticated()) {
            return Optional.of(Envelope.error(
                    reqId,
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
            return Optional.of(Envelope.error(reqId, "NOT_FOUND", "Group not found: " + groupId));
        }
        Optional<GroupRole> role = groupStore.getRole(groupId, session.userId());
        if (role.isEmpty()) {
            return Optional.of(Envelope.error(
                    reqId,
                    "FORBIDDEN_NOT_MEMBER",
                    "Only approved members of group " + groupId + " can perform " + cmd + "."));
        }
        return Optional.empty();
    }

    /**
     * Verifies group existence and Group Admin role.
     */
    public Optional<Envelope> requireGroupAdmin(
            ClientSession session,
            GroupStore groupStore,
            String reqId,
            String cmd,
            long groupId) {
        if (groupStore.findGroup(groupId).isEmpty()) {
            return Optional.of(Envelope.error(reqId, "NOT_FOUND", "Group not found: " + groupId));
        }
        Optional<GroupRole> role = groupStore.getRole(groupId, session.userId());
        if (role.isEmpty() || role.get() != GroupRole.ADMIN) {
            return Optional.of(Envelope.error(
                    reqId,
                    "FORBIDDEN_NOT_ADMIN",
                    "Only Group Admin can perform " + cmd + "."));
        }
        return Optional.empty();
    }
}
