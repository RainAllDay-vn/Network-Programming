package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.storage.Group;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.GroupStore.Kind;
import com.fileshare.server.storage.Role;
import com.fileshare.server.storage.Ticket;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Group lifecycle, membership, join requests and invitations.
 */
final class GroupCommands {

    private final GroupStore groups;
    private final UserStore users;
    private final Access access;
    private final Locks locks;
    private final Notifier notifier;
    private final Path groupFolders;

    GroupCommands(GroupStore groups, UserStore users, Access access, Locks locks, Notifier notifier,
            Path groupFolders) {
        this.groups = groups;
        this.users = users;
        this.access = access;
        this.locks = locks;
        this.notifier = notifier;
        this.groupFolders = groupFolders;
    }

    void register(RequestRouter router) {
        router.add("GROUP_CREATE", this::create);
        router.add("GROUP_LIST", this::list);
        router.add("GROUP_MEMBERS", this::members);
        router.add("GROUP_LEAVE", this::leave);
        router.add("GROUP_KICK", this::kick);
        router.add("GROUP_JOIN_REQ", this::requestToJoin);
        router.add("GROUP_JOIN_LIST", this::joinRequests);
        router.add("GROUP_JOIN_REVIEW", this::reviewRequest);
        router.add("GROUP_INVITE", this::invite);
        router.add("GROUP_INVITE_LIST", this::myInvites);
        router.add("GROUP_INVITE_REVIEW", this::reviewInvite);
    }

    private ObjectNode create(ClientSession session, Payload payload) throws ApiException {
        String name = payload.text("groupName", 1, 64).trim();
        String description = payload.optionalText("description", 255, "");
        if (name.isEmpty()) {
            throw new ApiException("BAD_REQUEST", "Field 'groupName' is missing or invalid.");
        }
        Group group;
        synchronized (groups) {
            if (groups.nameTaken(name)) {
                throw new ApiException("GROUP_NAME_TAKEN", "Group name already taken.");
            }
            group = groups.create(name, description, session.userId());
        }
        try {
            Files.createDirectories(groupFolders.resolve(Long.toString(group.groupId())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return JsonCodec.newObject()
                .put("groupId", group.groupId())
                .put("groupName", group.name())
                .put("role", Role.ADMIN.name());
    }

    private ObjectNode list(ClientSession session, Payload payload) throws ApiException {
        boolean mine = payload.oneOf("filter", "ALL", "MY_GROUPS").equals("MY_GROUPS");
        Page page = Page.from(payload);
        long userId = session.userId();
        synchronized (groups) {
            List<Group> selected = groups.all().stream()
                    .filter(g -> !mine || groups.role(g.groupId(), userId).isPresent())
                    .toList();
            return page.render("groups", selected, g -> JsonCodec.newObject()
                    .put("groupId", g.groupId())
                    .put("name", g.name())
                    .put("role", groups.role(g.groupId(), userId).map(Role::name).orElse("NONE"))
                    .put("adminName", username(groups.adminOf(g.groupId()))));
        }
    }

    private ObjectNode members(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        Page page = Page.from(payload);
        access.member(groupId, session.userId());
        return page.render("members", groups.members(groupId), m -> JsonCodec.newObject()
                .put("userId", m.userId())
                .put("username", username(m.userId()))
                .put("role", m.role().name()));
    }

    private ObjectNode leave(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        long userId = session.userId();
        long adminId;
        synchronized (groups) {
            access.member(groupId, userId);
            adminId = groups.adminOf(groupId);
            if (adminId == userId) {
                throw new ApiException("ADMIN_CANNOT_LEAVE", "Group Admin cannot leave the group.");
            }
            groups.removeMember(groupId, userId);
        }
        notifier.send(adminId, "MEMBER_LEFT", JsonCodec.newObject()
                .put("groupId", groupId).put("userId", userId).put("username", session.username()));
        return JsonCodec.newObject().put("groupId", groupId).put("left", true);
    }

    private ObjectNode kick(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        long targetId = payload.id("userId");
        access.admin(groupId, session.userId());
        synchronized (groups) {
            Role role = groups.role(groupId, targetId).orElseThrow(
                    () -> new ApiException("MEMBER_NOT_FOUND", "User is not a member of this group."));
            if (role == Role.ADMIN) {
                throw new ApiException("CANNOT_KICK_ADMIN", "Group Admin cannot be removed.");
            }
            // Exclusive lock: a member is never removed in the middle of reading or changing files.
            try (GroupLockManager.Held ignored = locks.write(groupId)) {
                groups.removeMember(groupId, targetId);
            }
        }
        notifier.send(targetId, "MEMBER_REMOVED", JsonCodec.newObject()
                .put("groupId", groupId).put("byUser", session.username()));
        return JsonCodec.newObject().put("groupId", groupId).put("userId", targetId).put("removed", true);
    }

    private ObjectNode requestToJoin(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        String message = payload.optionalText("message", 255, "");
        long userId = session.userId();
        Ticket ticket;
        long adminId;
        synchronized (groups) {
            access.group(groupId);
            if (groups.role(groupId, userId).isPresent()) {
                throw new ApiException("ALREADY_MEMBER", "User is already a member.");
            }
            if (groups.hasPending(Kind.JOIN_REQUEST, groupId, userId)) {
                throw new ApiException("REQUEST_ALREADY_PENDING", "Join request is already pending.");
            }
            ticket = groups.open(Kind.JOIN_REQUEST, groupId, userId, userId, message);
            adminId = groups.adminOf(groupId);
        }
        notifier.send(adminId, "JOIN_REQUESTED", JsonCodec.newObject()
                .put("joinRequestId", ticket.id()).put("groupId", groupId).put("username", session.username()));
        return JsonCodec.newObject().put("joinRequestId", ticket.id()).put("status", ticket.status().name());
    }

    private ObjectNode joinRequests(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        Page page = Page.from(payload);
        access.admin(groupId, session.userId());
        List<Ticket> pending = groups.pending(Kind.JOIN_REQUEST).stream()
                .filter(t -> t.groupId() == groupId)
                .toList();
        return page.render("requests", pending, t -> JsonCodec.newObject()
                .put("joinRequestId", t.id())
                .put("userId", t.userId())
                .put("username", username(t.userId()))
                .put("message", t.message()));
    }

    private ObjectNode reviewRequest(ClientSession session, Payload payload) throws ApiException {
        long requestId = payload.id("joinRequestId");
        boolean accept = payload.oneOf("decision", "ACCEPT", "REJECT").equals("ACCEPT");
        Ticket ticket;
        synchronized (groups) {
            ticket = groups.ticket(Kind.JOIN_REQUEST, requestId).orElseThrow(
                    () -> new ApiException("REQUEST_NOT_FOUND", "Join request does not exist."));
            access.admin(ticket.groupId(), session.userId());
            if (ticket.status() != Ticket.Status.PENDING) {
                throw new ApiException("REQUEST_ALREADY_RESOLVED", "Join request was already resolved.");
            }
            groups.resolve(Kind.JOIN_REQUEST, ticket, accept);
        }
        notifier.send(ticket.userId(), accept ? "JOIN_ACCEPTED" : "JOIN_REJECTED", JsonCodec.newObject()
                .put("joinRequestId", requestId).put("groupId", ticket.groupId()));
        return JsonCodec.newObject()
                .put("joinRequestId", requestId)
                .put("groupId", ticket.groupId())
                .put("status", accept ? "ACCEPTED" : "REJECTED");
    }

    private ObjectNode invite(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        String username = payload.text("username", 1, 64);
        Ticket ticket;
        synchronized (groups) {
            access.admin(groupId, session.userId());
            UserRecord invitee = users.findByUsername(username)
                    .orElseThrow(() -> new ApiException("USER_NOT_FOUND", "User does not exist."));
            if (groups.role(groupId, invitee.userId()).isPresent()) {
                throw new ApiException("ALREADY_MEMBER", "User is already a member.");
            }
            if (groups.hasPending(Kind.INVITE, groupId, invitee.userId())) {
                throw new ApiException("INVITE_ALREADY_PENDING", "Invitation is already pending.");
            }
            ticket = groups.open(Kind.INVITE, groupId, invitee.userId(), session.userId(), "");
        }
        notifier.send(ticket.userId(), "INVITED", JsonCodec.newObject()
                .put("inviteId", ticket.id()).put("groupId", groupId).put("invitedBy", session.username()));
        return JsonCodec.newObject().put("inviteId", ticket.id()).put("status", ticket.status().name());
    }

    private ObjectNode myInvites(ClientSession session, Payload payload) throws ApiException {
        Page page = Page.from(payload);
        long userId = session.userId();
        List<Ticket> pending = groups.pending(Kind.INVITE).stream().filter(t -> t.userId() == userId).toList();
        return page.render("invites", pending, t -> JsonCodec.newObject()
                .put("inviteId", t.id())
                .put("groupId", t.groupId())
                .put("groupName", groups.find(t.groupId()).map(Group::name).orElse(""))
                .put("invitedBy", username(t.createdBy())));
    }

    private ObjectNode reviewInvite(ClientSession session, Payload payload) throws ApiException {
        long inviteId = payload.id("inviteId");
        boolean accept = payload.oneOf("decision", "ACCEPT", "REJECT").equals("ACCEPT");
        long userId = session.userId();
        Ticket ticket;
        synchronized (groups) {
            ticket = groups.ticket(Kind.INVITE, inviteId)
                    .filter(t -> t.userId() == userId)
                    .orElseThrow(() -> new ApiException("INVITE_NOT_FOUND", "Invitation does not exist."));
            if (ticket.status() != Ticket.Status.PENDING) {
                throw new ApiException("INVITE_ALREADY_RESOLVED", "Invitation was already resolved.");
            }
            if (groups.role(ticket.groupId(), userId).isPresent()) {
                throw new ApiException("ALREADY_MEMBER", "User is already a member.");
            }
            groups.resolve(Kind.INVITE, ticket, accept);
        }
        String status = accept ? "ACCEPTED" : "REJECTED";
        notifier.send(groups.adminOf(ticket.groupId()), "INVITE_ANSWERED", JsonCodec.newObject()
                .put("inviteId", inviteId)
                .put("groupId", ticket.groupId())
                .put("username", session.username())
                .put("status", status));
        return JsonCodec.newObject().put("inviteId", inviteId).put("groupId", ticket.groupId()).put("status", status);
    }

    private String username(long userId) {
        return users.findById(userId).map(UserRecord::username).orElse("?");
    }
}
