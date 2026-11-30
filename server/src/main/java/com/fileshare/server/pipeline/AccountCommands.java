package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;

/**
 * Connection, authentication and account commands.
 */
final class AccountCommands {

    private final UserStore users;

    AccountCommands(UserStore users) {
        this.users = users;
    }

    void register(RequestRouter router) {
        router.add("HEARTBEAT_PING", this::ping);
        router.add("AUTH_REGISTER", this::createAccount);
        router.add("AUTH_LOGIN", this::login);
        router.add("AUTH_LOGOUT", this::logout);
        router.add("ACCOUNT_INFO", this::info);
        router.add("ACCOUNT_UPDATE", this::update);
        router.add("ACCOUNT_CHANGE_PASSWORD", this::changePassword);
    }

    private ObjectNode ping(ClientSession session, Payload payload) throws ApiException {
        ObjectNode result = JsonCodec.newObject();
        result.put("pong", true);
        if (payload.has("timestamp")) {
            result.put("timestamp", payload.optionalInteger("timestamp", Long.MIN_VALUE, Long.MAX_VALUE, 0));
        }
        result.put("serverTime", System.currentTimeMillis());
        return result;
    }

    private ObjectNode createAccount(ClientSession session, Payload payload) throws ApiException {
        String username = payload.text("username", 1, 64);
        String password = payload.text("password", 1, 256);
        String fullName = payload.text("fullName", 1, 200);
        try {
            return summary(users.register(username, password, fullName));
        } catch (UserStore.UserStoreException e) {
            throw new ApiException(e.errorCode(), e.getMessage());
        }
    }

    private ObjectNode login(ClientSession session, Payload payload) throws ApiException {
        String username = payload.text("username", 1, 64);
        String password = payload.text("password", 1, 256);
        UserRecord user = users.authenticate(username, password).orElseThrow(
                () -> new ApiException("INVALID_CREDENTIALS", "Invalid username or password."));
        session.bindUser(user.userId(), user.username(), user.fullName());
        return summary(user);
    }

    private ObjectNode logout(ClientSession session, Payload payload) {
        session.discardUpload();
        session.clearUser();
        return JsonCodec.newObject().put("loggedOut", true);
    }

    private ObjectNode info(ClientSession session, Payload payload) {
        UserRecord user = current(session);
        return summary(user).put("createdAt", user.createdAt());
    }

    private ObjectNode update(ClientSession session, Payload payload) throws ApiException {
        String fullName = payload.text("fullName", 1, 200);
        try {
            UserRecord user = users.updateFullName(session.userId(), fullName);
            session.bindUser(user.userId(), user.username(), user.fullName());
            return summary(user);
        } catch (UserStore.UserStoreException e) {
            throw new ApiException(e.errorCode(), e.getMessage());
        }
    }

    private ObjectNode changePassword(ClientSession session, Payload payload) throws ApiException {
        String oldPassword = payload.text("oldPassword", 1, 256);
        String newPassword = payload.text("newPassword", 1, 256);
        try {
            users.changePassword(session.userId(), oldPassword, newPassword);
        } catch (UserStore.UserStoreException e) {
            throw new ApiException(e.errorCode(), e.getMessage());
        }
        return JsonCodec.newObject().put("changed", true);
    }

    private UserRecord current(ClientSession session) {
        return users.findById(session.userId())
                .orElseThrow(() -> new IllegalStateException("Logged-in user has no account"));
    }

    private static ObjectNode summary(UserRecord user) {
        ObjectNode node = JsonCodec.newObject();
        node.put("userId", user.userId());
        node.put("username", user.username());
        node.put("fullName", user.fullName());
        return node;
    }
}
