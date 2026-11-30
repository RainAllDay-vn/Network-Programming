package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.storage.ActivityLog;
import com.fileshare.server.storage.FileStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.Sequences;
import com.fileshare.server.storage.UserStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Routes decoded requests through: known command, login state, execution, activity log.
 */
public final class RequestRouter {

    private static final List<String> SECRET_FIELDS = List.of("password", "oldPassword", "newPassword");

    private final Map<String, CommandHandler> handlers = new HashMap<>();
    private final RbacGuard rbacGuard = new RbacGuard();
    private final ActivityLog activity;

    public RequestRouter(Path storageRoot, UserStore userStore, SessionRegistry registry) throws IOException {
        Objects.requireNonNull(userStore, "userStore");
        Objects.requireNonNull(registry, "registry");
        this.activity = new ActivityLog(storageRoot);

        Sequences ids = new Sequences(storageRoot);
        GroupStore groups = new GroupStore(storageRoot, ids);
        Access access = new Access(groups);
        Locks locks = new Locks(new GroupLockManager());
        Notifier notifier = new Notifier(registry, groups);
        FileStore files = new FileStore(storageRoot, ids);
        Paths paths = new Paths(files);
        Path groupFolders = storageRoot.resolve("groups");

        new AccountCommands(userStore).register(this);
        new GroupCommands(groups, userStore, access, locks, notifier, groupFolders).register(this);
        new FileCommands(files, userStore, access, locks, paths, notifier).register(this);
        new TransferCommands(files, access, locks, paths, notifier, activity).register(this);
    }

    public ActivityLog activity() {
        return activity;
    }

    void add(String command, CommandHandler handler) {
        if (handlers.put(command, handler) != null) {
            throw new IllegalStateException("Command registered twice: " + command);
        }
    }

    public Envelope route(ClientSession session, Envelope request) {
        String reqId = request.reqId();
        String cmd = request.cmd();
        String actor = session.username();
        Envelope response = dispatch(session, reqId, cmd, request.payload());
        if (actor == null) {
            actor = session.username();
        }
        if (!"HEARTBEAT_PING".equals(cmd)) {
            activity.record(
                    session.connId(),
                    actor,
                    cmd,
                    response.isOk() ? "OK" : response.error().code(),
                    describe(request.payload()));
        }
        return response;
    }

    private Envelope dispatch(ClientSession session, String reqId, String cmd, JsonNode payload) {
        CommandHandler handler = handlers.get(cmd);
        if (handler == null) {
            return Envelope.error(reqId, cmd, "UNKNOWN_COMMAND", "Unsupported command: " + cmd);
        }
        Optional<Envelope> denied = rbacGuard.authorize(session, reqId, cmd);
        if (denied.isPresent()) {
            return denied.get();
        }
        try {
            return Envelope.ok(reqId, cmd, handler.handle(session, new Payload(payload)));
        } catch (ApiException e) {
            return Envelope.error(reqId, cmd, e.code(), e.getMessage());
        } catch (UncheckedIOException e) {
            System.err.println("[SERVER ERROR] " + cmd + " failed: " + e.getCause());
            return Envelope.error(reqId, cmd, "INTERNAL_ERROR", "Internal server error.");
        }
    }

    /** The request payload as recorded in the activity log, without credentials. */
    private static String describe(JsonNode payload) {
        if (payload == null || !payload.isObject()) {
            return "";
        }
        ObjectNode copy = ((ObjectNode) payload).deepCopy();
        copy.remove(SECRET_FIELDS);
        return copy.toString();
    }
}
