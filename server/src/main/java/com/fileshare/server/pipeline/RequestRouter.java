package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;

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
            "AUTH_LOGOUT");

    private final UserStore userStore;
    private final RbacGuard rbacGuard;

    public RequestRouter(UserStore userStore) {
        this(userStore, new RbacGuard());
    }

    public RequestRouter(UserStore userStore, RbacGuard rbacGuard) {
        this.userStore = Objects.requireNonNull(userStore, "userStore");
        this.rbacGuard = Objects.requireNonNull(rbacGuard, "rbacGuard");
    }

    public Envelope route(ClientSession session, Envelope request) {
        if (!Envelope.KIND_REQUEST.equals(request.kind())) {
            return Envelope.error(
                    safeReqId(request),
                    safeCmd(request),
                    "BAD_REQUEST",
                    "Expected REQUEST envelope, got: " + request.kind());
        }

        String reqId = request.reqId();
        String cmd = request.cmd();

        if (!KNOWN_COMMANDS.contains(cmd)) {
            return Envelope.error(reqId, cmd, "UNKNOWN_COMMAND", "Unsupported command: " + cmd);
        }

        Optional<Envelope> denied = rbacGuard.authorize(session, reqId, cmd);
        if (denied.isPresent()) {
            return denied.get();
        }

        return switch (cmd) {
            case "HEARTBEAT_PING" -> handleHeartbeatPing(reqId, request.payload());
            case "AUTH_REGISTER" -> handleAuthRegister(reqId, request.payload());
            case "AUTH_LOGIN" -> handleAuthLogin(session, reqId, request.payload());
            case "AUTH_LOGOUT" -> handleAuthLogout(session, reqId);
            default -> Envelope.error(reqId, cmd, "UNKNOWN_COMMAND", "Unsupported command: " + cmd);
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

    private static String safeReqId(Envelope env) {
        return (env.reqId() != null && !env.reqId().isBlank()) ? env.reqId() : "n/a";
    }

    private static String safeCmd(Envelope env) {
        return (env.cmd() != null && !env.cmd().isBlank()) ? env.cmd() : "UNKNOWN";
    }
}
