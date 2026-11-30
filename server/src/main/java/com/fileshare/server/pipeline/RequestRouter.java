package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.storage.GroupRecord;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.JoinRequestStatus;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Routes decoded Type 0x00 {@link Envelope} requests through validation, RBAC, and execution.
 */
public final class RequestRouter {

    private static final Set<String> KNOWN_COMMANDS = Set.of(
            "HEARTBEAT_PING",
            "AUTH_REGISTER",
            "AUTH_LOGIN",
            "AUTH_LOGOUT",
            "GROUP_CREATE",
            "GROUP_LIST",
            "GROUP_JOIN_REQ",
            "GROUP_JOIN_REVIEW",
            "GROUP_JOIN_LIST",
            "GROUP_MEMBERS",
            "GROUP_LEAVE");

    private final UserStore userStore;
    private final GroupStore groupStore;
    private final RbacGuard rbacGuard;

    public RequestRouter(UserStore userStore, GroupStore groupStore) {
        this(userStore, groupStore, new RbacGuard());
    }

    public RequestRouter(UserStore userStore, GroupStore groupStore, RbacGuard rbacGuard) {
        this.userStore = Objects.requireNonNull(userStore, "userStore");
        this.groupStore = Objects.requireNonNull(groupStore, "groupStore");
        this.rbacGuard = Objects.requireNonNull(rbacGuard, "rbacGuard");
    }

    public RouteResult route(ClientSession session, Envelope request) {
        if (!Envelope.KIND_REQUEST.equals(request.kind())) {
            return RouteResult.replyOnly(Envelope.error(
                    safeReqId(request),
                    safeCmd(request),
                    "BAD_REQUEST",
                    "Expected REQUEST envelope, got: " + request.kind()));
        }

        String reqId = request.reqId();
        String cmd = request.cmd();

        if (!KNOWN_COMMANDS.contains(cmd)) {
            return RouteResult.replyOnly(
                    Envelope.error(reqId, cmd, "UNKNOWN_COMMAND", "Unsupported command: " + cmd));
        }

        Optional<Envelope> denied = rbacGuard.authorize(session, reqId, cmd);
        if (denied.isPresent()) {
            return RouteResult.replyOnly(denied.get());
        }

        return switch (cmd) {
            case "HEARTBEAT_PING" -> RouteResult.replyOnly(handleHeartbeatPing(reqId, request.payload()));
            case "AUTH_REGISTER" -> RouteResult.replyOnly(handleAuthRegister(reqId, request.payload()));
            case "AUTH_LOGIN" -> RouteResult.replyOnly(handleAuthLogin(session, reqId, request.payload()));
            case "AUTH_LOGOUT" -> RouteResult.replyOnly(handleAuthLogout(session, reqId));
            case "GROUP_CREATE" -> RouteResult.replyOnly(handleGroupCreate(session, reqId, request.payload()));
            case "GROUP_LIST" -> RouteResult.replyOnly(handleGroupList(session, reqId, request.payload()));
            case "GROUP_JOIN_REQ" -> handleGroupJoinReq(session, reqId, request.payload());
            case "GROUP_JOIN_REVIEW" -> handleGroupJoinReview(session, reqId, request.payload());
            case "GROUP_JOIN_LIST" -> RouteResult.replyOnly(handleGroupJoinList(session, reqId, request.payload()));
            case "GROUP_MEMBERS" -> RouteResult.replyOnly(handleGroupMembers(session, reqId, request.payload()));
            case "GROUP_LEAVE" -> RouteResult.replyOnly(handleGroupLeave(session, reqId, request.payload()));
            default -> RouteResult.replyOnly(
                    Envelope.error(reqId, cmd, "UNKNOWN_COMMAND", "Unsupported command: " + cmd));
        };
    }

    private Envelope handleHeartbeatPing(String reqId, JsonNode payload) {
        ObjectNode responsePayload = JsonCodec.newObject();
        responsePayload.put("pong", true);
        if (payload != null && payload.isObject() && payload.has("timestamp")) {
            responsePayload.set("timestamp", payload.get("timestamp"));
        }
        responsePayload.put("serverTime", System.currentTimeMillis());
        return Envelope.ok(reqId, "HEARTBEAT_PING", responsePayload);
    }

    private Envelope handleAuthRegister(String reqId, JsonNode payload) {
        String username = readTextField(payload, "username");
        String password = readTextField(payload, "password");
        String fullName = readTextField(payload, "fullName");

        if (username == null || password == null || fullName == null) {
            return Envelope.error(
                    reqId,
                    "AUTH_REGISTER",
                    "BAD_REQUEST",
                    "AUTH_REGISTER requires string fields: username, password, fullName.");
        }

        try {
            UserRecord user = userStore.register(username, password, fullName);
            return Envelope.ok(reqId, "AUTH_REGISTER", userPayload(user));
        } catch (UserStore.UserStoreException e) {
            return Envelope.error(reqId, "AUTH_REGISTER", e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleAuthLogin(ClientSession session, String reqId, JsonNode payload) {
        String username = readTextField(payload, "username");
        String password = readTextField(payload, "password");

        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            return Envelope.error(
                    reqId,
                    "AUTH_LOGIN",
                    "BAD_REQUEST",
                    "AUTH_LOGIN requires non-empty username and password.");
        }

        Optional<UserRecord> authenticated = userStore.authenticate(username, password);
        if (authenticated.isEmpty()) {
            return Envelope.error(
                    reqId,
                    "AUTH_LOGIN",
                    "INVALID_CREDENTIALS",
                    "Invalid username or password.");
        }

        UserRecord user = authenticated.get();
        session.bindUser(user.userId(), user.username(), user.fullName());
        return Envelope.ok(reqId, "AUTH_LOGIN", userPayload(user));
    }

    private Envelope handleAuthLogout(ClientSession session, String reqId) {
        session.clearUser();
        ObjectNode responsePayload = JsonCodec.newObject();
        responsePayload.put("loggedOut", true);
        return Envelope.ok(reqId, "AUTH_LOGOUT", responsePayload);
    }

    private Envelope handleGroupCreate(ClientSession session, String reqId, JsonNode payload) {
        String groupName = readTextField(payload, "groupName");
        String description = readTextField(payload, "description");
        if (groupName == null) {
            return Envelope.error(reqId, "GROUP_CREATE", "BAD_REQUEST", "GROUP_CREATE requires 'groupName'.");
        }

        try {
            GroupRecord group = groupStore.createGroup(session.userId(), groupName, description);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", group.groupId());
            resp.put("groupName", group.groupName());
            resp.put("description", group.description());
            resp.put("role", "ADMIN");
            return Envelope.ok(reqId, "GROUP_CREATE", resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, "GROUP_CREATE", e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleGroupList(ClientSession session, String reqId, JsonNode payload) {
        String filter = readTextField(payload, "filter");
        String normalizedFilter = (filter == null || filter.isBlank()) ? "ALL" : filter.trim().toUpperCase();
        try {
            List<GroupStore.GroupSummary> groups = groupStore.listGroups(session.userId(), normalizedFilter);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("filter", normalizedFilter);
            ArrayNode arr = resp.putArray("groups");
            for (GroupStore.GroupSummary g : groups) {
                ObjectNode item = arr.addObject();
                item.put("groupId", g.groupId());
                item.put("name", g.name());
                item.put("description", g.description());
                item.put("role", g.role());
                item.put("adminName", g.adminName());
            }
            return Envelope.ok(reqId, "GROUP_LIST", resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, "GROUP_LIST", e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleGroupJoinReq(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "GROUP_JOIN_REQ", "BAD_REQUEST", "GROUP_JOIN_REQ requires positive numeric 'groupId'."));
        }
        String message = readTextField(payload, "message");

        try {
            GroupStore.CreateJoinRequestResult res = groupStore.createJoinRequest(session.userId(), groupId, message);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("joinRequestId", res.request().joinRequestId());
            resp.put("groupId", res.group().groupId());
            resp.put("status", res.request().status().name());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("joinRequestId", res.request().joinRequestId());
            eventPayload.put("groupId", res.group().groupId());
            eventPayload.put("groupName", res.group().groupName());
            eventPayload.put("applicantUserId", res.applicant().userId());
            eventPayload.put("applicantUsername", res.applicant().username());
            eventPayload.put("message", res.request().message());

            Envelope push = Envelope.event("JOIN_REQUESTED", eventPayload);
            return new RouteResult(
                    Envelope.ok(reqId, "GROUP_JOIN_REQ", resp),
                    List.of(new OutboundEvent(res.group().adminUserId(), push)));
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, "GROUP_JOIN_REQ", e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleGroupJoinReview(ClientSession session, String reqId, JsonNode payload) {
        Long joinRequestId = readPositiveLongField(payload, "joinRequestId");
        String decision = readTextField(payload, "decision");
        if (decision == null) {
            decision = readTextField(payload, "action");
        }
        if (joinRequestId == null || decision == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId,
                    "GROUP_JOIN_REVIEW",
                    "BAD_REQUEST",
                    "GROUP_JOIN_REVIEW requires 'joinRequestId' and 'decision' ('ACCEPT' or 'REJECT')."));
        }

        try {
            GroupStore.ReviewResult res = groupStore.reviewJoinRequest(session.userId(), joinRequestId, decision);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("joinRequestId", res.request().joinRequestId());
            resp.put("groupId", res.group().groupId());
            resp.put("userId", res.request().userId());
            resp.put("status", res.request().status().name());

            String eventName = res.request().status() == JoinRequestStatus.ACCEPTED
                    ? "JOIN_ACCEPTED"
                    : "JOIN_REJECTED";
            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("joinRequestId", res.request().joinRequestId());
            eventPayload.put("groupId", res.group().groupId());
            eventPayload.put("groupName", res.group().groupName());

            Envelope push = Envelope.event(eventName, eventPayload);
            return new RouteResult(
                    Envelope.ok(reqId, "GROUP_JOIN_REVIEW", resp),
                    List.of(new OutboundEvent(res.request().userId(), push)));
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, "GROUP_JOIN_REVIEW", e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleGroupJoinList(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return Envelope.error(
                    reqId, "GROUP_JOIN_LIST", "BAD_REQUEST", "GROUP_JOIN_LIST requires positive numeric 'groupId'.");
        }
        try {
            List<GroupStore.JoinRequestSummary> list = groupStore.listPendingJoinRequests(session.userId(), groupId);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            ArrayNode arr = resp.putArray("requests");
            for (GroupStore.JoinRequestSummary r : list) {
                ObjectNode item = arr.addObject();
                item.put("joinRequestId", r.joinRequestId());
                item.put("userId", r.userId());
                item.put("username", r.username());
                item.put("fullName", r.fullName());
                item.put("message", r.message());
                item.put("status", r.status().name());
                item.put("createdAt", r.createdAt());
            }
            return Envelope.ok(reqId, "GROUP_JOIN_LIST", resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, "GROUP_JOIN_LIST", e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleGroupMembers(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return Envelope.error(
                    reqId, "GROUP_MEMBERS", "BAD_REQUEST", "GROUP_MEMBERS requires positive numeric 'groupId'.");
        }
        try {
            List<GroupStore.MemberSummary> members = groupStore.listMembers(session.userId(), groupId);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            ArrayNode arr = resp.putArray("members");
            for (GroupStore.MemberSummary m : members) {
                ObjectNode item = arr.addObject();
                item.put("userId", m.userId());
                item.put("username", m.username());
                item.put("fullName", m.fullName());
                item.put("role", m.role().name());
                item.put("joinedAt", m.joinedAt());
            }
            return Envelope.ok(reqId, "GROUP_MEMBERS", resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, "GROUP_MEMBERS", e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleGroupLeave(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return Envelope.error(
                    reqId, "GROUP_LEAVE", "BAD_REQUEST", "GROUP_LEAVE requires positive numeric 'groupId'.");
        }
        try {
            groupStore.leaveGroup(session.userId(), groupId);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("left", true);
            return Envelope.ok(reqId, "GROUP_LEAVE", resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, "GROUP_LEAVE", e.errorCode(), e.getMessage());
        }
    }

    private static ObjectNode userPayload(UserRecord user) {
        ObjectNode node = JsonCodec.newObject();
        node.put("userId", user.userId());
        node.put("username", user.username());
        node.put("fullName", user.fullName());
        return node;
    }

    private static String readTextField(JsonNode payload, String field) {
        if (payload == null || !payload.isObject()) {
            return null;
        }
        JsonNode value = payload.get(field);
        if (value == null || !value.isTextual()) {
            return null;
        }
        return value.asText();
    }

    private static Long readPositiveLongField(JsonNode payload, String field) {
        if (payload == null || !payload.isObject()) {
            return null;
        }
        JsonNode value = payload.get(field);
        if (value == null || !value.isIntegralNumber()) {
            return null;
        }
        long id = value.asLong();
        return id > 0 ? id : null;
    }

    private static String safeReqId(Envelope env) {
        return (env.reqId() != null && !env.reqId().isBlank()) ? env.reqId() : "n/a";
    }

    private static String safeCmd(Envelope env) {
        return (env.cmd() != null && !env.cmd().isBlank()) ? env.cmd() : "UNKNOWN";
    }

    public record OutboundEvent(long targetUserId, Envelope event) {
    }

    public record RouteResult(Envelope response, List<OutboundEvent> events) {
        public static RouteResult replyOnly(Envelope response) {
            return new RouteResult(response, List.of());
        }
    }
}
