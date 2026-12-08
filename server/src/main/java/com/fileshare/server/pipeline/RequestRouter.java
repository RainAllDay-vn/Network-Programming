package com.fileshare.server.pipeline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.storage.DownloadStreamer;
import com.fileshare.server.storage.EventRecord;
import com.fileshare.server.storage.EventStore;
import com.fileshare.server.storage.FileEntryRecord;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupRecord;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.JoinRequestStatus;
import com.fileshare.server.storage.UploadSession;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Routes decoded Type 0x00 {@link Envelope} requests and Type 0x01 binary chunks
 * through protocol v2 validation, RBAC-first authorization, hierarchical path locking,
 * EventStore persistence, and async download execution.
 */
public final class RequestRouter {

    public static final int PROTOCOL_VERSION = 2;
    public static final int DEFAULT_EVENT_SYNC_LIMIT = 100;
    public static final int MAX_EVENT_SYNC_LIMIT = 500;

    private static final Set<String> KNOWN_COMMANDS = Set.of(
            "HELLO",
            "HEARTBEAT_PING",
            "AUTH_REGISTER",
            "AUTH_LOGIN",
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
            "GROUP_LEAVE",
            "GROUP_KICK",
            "GROUP_TRANSFER_ADMIN",
            "DIR_LIST",
            "DIR_CREATE",
            "ENTRY_INFO",
            "FILE_SEARCH",
            "ENTRY_RENAME",
            "ENTRY_MOVE",
            "ENTRY_DELETE",
            "FILE_UPLOAD_INIT",
            "FILE_UPLOAD_FINISH",
            "FILE_UPLOAD_ABORT",
            "FILE_DOWNLOAD_INIT",
            "FILE_DOWNLOAD_ABORT");

    private final UserStore userStore;
    private final GroupStore groupStore;
    private final FileMetadataStore fileMetadataStore;
    private final PathLockManager lockManager;
    private final UploadStagingManager uploadStagingManager;
    private final DownloadStreamer downloadStreamer;
    private final EventStore eventStore;
    private final SessionRegistry sessionRegistry;
    private final RbacGuard rbacGuard;

    public RequestRouter(
            UserStore userStore,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            EventStore eventStore,
            SessionRegistry sessionRegistry) {
        this(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                new DownloadStreamer(fileMetadataStore, lockManager, uploadStagingManager),
                eventStore,
                sessionRegistry,
                new RbacGuard());
    }

    public RequestRouter(
            UserStore userStore,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            DownloadStreamer downloadStreamer,
            EventStore eventStore,
            SessionRegistry sessionRegistry) {
        this(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                downloadStreamer,
                eventStore,
                sessionRegistry,
                new RbacGuard());
    }

    public RequestRouter(
            UserStore userStore,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            PathLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            DownloadStreamer downloadStreamer,
            EventStore eventStore,
            SessionRegistry sessionRegistry,
            RbacGuard rbacGuard) {
        this.userStore = Objects.requireNonNull(userStore, "userStore");
        this.groupStore = Objects.requireNonNull(groupStore, "groupStore");
        this.fileMetadataStore = Objects.requireNonNull(fileMetadataStore, "fileMetadataStore");
        this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
        this.uploadStagingManager = Objects.requireNonNull(uploadStagingManager, "uploadStagingManager");
        this.downloadStreamer = Objects.requireNonNull(downloadStreamer, "downloadStreamer");
        this.eventStore = Objects.requireNonNull(eventStore, "eventStore");
        this.sessionRegistry = sessionRegistry;
        this.rbacGuard = Objects.requireNonNull(rbacGuard, "rbacGuard");
    }

    public RouteResult route(ClientSession session, Envelope request) {
        if (!Envelope.KIND_REQUEST.equals(request.kind())) {
            return RouteResult.replyOnly(Envelope.error(
                    safeReqId(request),
                    "BAD_REQUEST",
                    "Expected REQUEST envelope, got: " + request.kind()));
        }

        String reqId = request.reqId();
        String cmd = request.cmd();

        if (!KNOWN_COMMANDS.contains(cmd)) {
            return RouteResult.replyOnly(
                    Envelope.error(reqId, "UNKNOWN_COMMAND", "Unsupported command: " + cmd));
        }

        Optional<Envelope> denied = rbacGuard.authorize(session, reqId, cmd);
        if (denied.isPresent()) {
            return RouteResult.replyOnly(denied.get());
        }

        return switch (cmd) {
            case "HELLO" -> RouteResult.replyOnly(handleHello(session, reqId, request.payload()));
            case "HEARTBEAT_PING" -> RouteResult.replyOnly(handleHeartbeatPing(reqId, request.payload()));
            case "AUTH_REGISTER" -> RouteResult.replyOnly(handleAuthRegister(reqId, request.payload()));
            case "AUTH_LOGIN" -> RouteResult.replyOnly(handleAuthLogin(session, reqId, request.payload()));
            case "AUTH_LOGOUT" -> RouteResult.replyOnly(handleAuthLogout(session, reqId));
            case "AUTH_CHANGE_PASSWORD" -> RouteResult.replyOnly(handleAuthChangePassword(session, reqId, request.payload()));
            case "EVENT_SYNC" -> RouteResult.replyOnly(handleEventSync(session, reqId, request.payload()));
            case "GROUP_CREATE" -> RouteResult.replyOnly(handleGroupCreate(session, reqId, request.payload()));
            case "GROUP_UPDATE" -> handleGroupUpdate(session, reqId, request.payload());
            case "GROUP_DELETE" -> handleGroupDelete(session, reqId, request.payload());
            case "GROUP_LIST" -> RouteResult.replyOnly(handleGroupList(session, reqId, request.payload()));
            case "GROUP_MEMBERS" -> RouteResult.replyOnly(handleGroupMembers(session, reqId, request.payload()));
            case "GROUP_JOIN_REQ" -> handleGroupJoinReq(session, reqId, request.payload());
            case "GROUP_JOIN_MINE" -> RouteResult.replyOnly(handleGroupJoinMine(session, reqId, request.payload()));
            case "GROUP_JOIN_CANCEL" -> handleGroupJoinCancel(session, reqId, request.payload());
            case "GROUP_JOIN_LIST" -> RouteResult.replyOnly(handleGroupJoinList(session, reqId, request.payload()));
            case "GROUP_JOIN_REVIEW" -> handleGroupJoinReview(session, reqId, request.payload());
            case "GROUP_LEAVE" -> handleGroupLeave(session, reqId, request.payload());
            case "GROUP_KICK" -> handleGroupKick(session, reqId, request.payload());
            case "GROUP_TRANSFER_ADMIN" -> handleGroupTransferAdmin(session, reqId, request.payload());
            case "DIR_LIST" -> RouteResult.replyOnly(handleDirList(session, reqId, request.payload()));
            case "DIR_CREATE" -> handleDirCreate(session, reqId, request.payload());
            case "ENTRY_INFO" -> RouteResult.replyOnly(handleEntryInfo(session, reqId, request.payload()));
            case "FILE_SEARCH" -> RouteResult.replyOnly(handleFileSearch(session, reqId, request.payload()));
            case "ENTRY_RENAME" -> handleEntryRename(session, reqId, request.payload());
            case "ENTRY_MOVE" -> handleEntryMove(session, reqId, request.payload());
            case "ENTRY_DELETE" -> handleEntryDelete(session, reqId, request.payload());
            case "FILE_UPLOAD_INIT" -> RouteResult.replyOnly(handleUploadInit(session, reqId, request.payload()));
            case "FILE_UPLOAD_FINISH" -> handleUploadFinish(session, reqId, request.payload());
            case "FILE_UPLOAD_ABORT" -> RouteResult.replyOnly(handleUploadAbort(session, reqId, request.payload()));
            case "FILE_DOWNLOAD_INIT" -> handleDownloadInit(session, reqId, request.payload());
            case "FILE_DOWNLOAD_ABORT" -> RouteResult.replyOnly(handleDownloadAbort(session, reqId, request.payload()));
            default -> RouteResult.replyOnly(
                    Envelope.error(reqId, "UNKNOWN_COMMAND", "Unsupported command: " + cmd));
        };
    }

    /**
     * Ingests an incoming Type 0x01 binary chunk frame.
     *
     * @return empty on success, or an ephemeral {@code TRANSFER_FAILED} {@code EVENT} envelope.
     */
    public Optional<Envelope> handleBinaryChunk(ClientSession session, LtvFrame frame) {
        UUID transferId = frame.transferId();
        if (!session.isAuthenticated()) {
            uploadStagingManager.abortConnectionTransfers(session.connId());
            return Optional.of(transferFailedEvent(
                    transferId,
                    "UNAUTHENTICATED",
                    "Authentication required before sending Type 0x01 binary chunks."));
        }
        try {
            uploadStagingManager.ingestChunk(
                    session.connId(),
                    transferId,
                    frame.offset(),
                    frame.chunkBytesCopy());
            return Optional.empty();
        } catch (FileMetadataStore.FileStoreException e) {
            if ("INVALID_OFFSET".equals(e.errorCode()) || "SIZE_MISMATCH".equals(e.errorCode())) {
                uploadStagingManager.abortConnectionTransfers(session.connId());
            }
            return Optional.of(transferFailedEvent(transferId, e.errorCode(), e.getMessage()));
        }
    }

    public void onSessionClosed(ClientSession session) {
        uploadStagingManager.abortConnectionTransfers(session.connId());
    }

    private Envelope handleHello(ClientSession session, String reqId, JsonNode payload) {
        Integer version = readIntField(payload, "protocolVersion");
        if (version == null) {
            return Envelope.error(reqId, "BAD_REQUEST", "HELLO requires integer 'protocolVersion'.");
        }
        if (version != PROTOCOL_VERSION) {
            return Envelope.error(
                    reqId,
                    "UNSUPPORTED_VERSION",
                    "Unsupported protocolVersion " + version + ". Only v=" + PROTOCOL_VERSION + " is supported.");
        }
        session.markNegotiated();

        ObjectNode resp = JsonCodec.newObject();
        resp.put("protocolVersion", PROTOCOL_VERSION);
        resp.put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH);
        resp.put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN);
        resp.put("maxUploadBytes", uploadStagingManager.maxUploadBytes());
        return Envelope.ok(reqId, resp);
    }

    private Envelope handleHeartbeatPing(String reqId, JsonNode payload) {
        ObjectNode responsePayload = JsonCodec.newObject();
        responsePayload.put("pong", true);
        if (payload != null && payload.isObject() && payload.has("timestamp") && !payload.get("timestamp").isNull()) {
            responsePayload.set("timestamp", payload.get("timestamp"));
        }
        responsePayload.put("serverTime", System.currentTimeMillis());
        return Envelope.ok(reqId, responsePayload);
    }

    private Envelope handleAuthRegister(String reqId, JsonNode payload) {
        String username = readTextField(payload, "username");
        String password = readTextField(payload, "password");
        String fullName = readTextField(payload, "fullName");

        if (username == null || password == null || fullName == null) {
            return Envelope.error(
                    reqId,
                    "BAD_REQUEST",
                    "AUTH_REGISTER requires string fields: username, password, fullName.");
        }

        try {
            UserRecord user = userStore.register(username, password, fullName);
            return Envelope.ok(reqId, userPayload(user));
        } catch (UserStore.UserStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleAuthLogin(ClientSession session, String reqId, JsonNode payload) {
        String username = readTextField(payload, "username");
        String password = readTextField(payload, "password");

        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            return Envelope.error(
                    reqId,
                    "BAD_REQUEST",
                    "AUTH_LOGIN requires non-empty username and password.");
        }

        Optional<UserRecord> authenticated = userStore.authenticate(username, password);
        if (authenticated.isEmpty()) {
            return Envelope.error(reqId, "INVALID_CREDENTIALS", "Invalid username or password.");
        }

        UserRecord user = authenticated.get();
        session.bindUser(user.userId(), user.username(), user.fullName());
        return Envelope.ok(reqId, userPayload(user));
    }

    private Envelope handleAuthLogout(ClientSession session, String reqId) {
        uploadStagingManager.abortConnectionTransfers(
                session.connId(), "TRANSFER_ABORTED", "Upload aborted due to logout.");
        session.abortAllDownloads(true);
        session.clearUser();
        ObjectNode responsePayload = JsonCodec.newObject();
        responsePayload.put("loggedOut", true);
        return Envelope.ok(reqId, responsePayload);
    }

    private Envelope handleAuthChangePassword(ClientSession session, String reqId, JsonNode payload) {
        String oldPassword = readTextField(payload, "oldPassword");
        String newPassword = readTextField(payload, "newPassword");
        if (oldPassword == null || newPassword == null) {
            return Envelope.error(
                    reqId,
                    "BAD_REQUEST",
                    "AUTH_CHANGE_PASSWORD requires string fields: oldPassword, newPassword.");
        }

        try {
            userStore.changePassword(session.userId(), oldPassword, newPassword);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("changed", true);
            return Envelope.ok(reqId, resp);
        } catch (UserStore.UserStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleEventSync(ClientSession session, String reqId, JsonNode payload) {
        long afterEventId = 0L;
        if (hasNonNullField(payload, "afterEventId")) {
            Long parsed = readNonNegativeLongField(payload, "afterEventId");
            if (parsed == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'afterEventId' must be a non-negative integer.");
            }
            afterEventId = parsed;
        }

        int limit = DEFAULT_EVENT_SYNC_LIMIT;
        if (hasNonNullField(payload, "limit")) {
            Integer parsed = readIntField(payload, "limit");
            if (parsed == null || parsed <= 0) {
                return Envelope.error(reqId, "BAD_REQUEST", "'limit' must be a positive integer.");
            }
            limit = Math.min(parsed, MAX_EVENT_SYNC_LIMIT);
        }

        EventStore.SyncResult sync = eventStore.syncEvents(session.userId(), afterEventId, limit);
        ObjectNode resp = JsonCodec.newObject();
        ArrayNode arr = resp.putArray("events");
        for (EventRecord rec : sync.events()) {
            ObjectNode item = arr.addObject();
            item.put("eventId", rec.eventId());
            item.put("event", rec.eventName());
            item.set("payload", parseEventPayloadJson(rec.payloadJson()));
            item.put("createdAt", rec.createdAt());
        }
        resp.put("latestEventId", sync.latestEventId());
        resp.put("hasMore", sync.hasMore());
        return Envelope.ok(reqId, resp);
    }

    private Envelope handleGroupCreate(ClientSession session, String reqId, JsonNode payload) {
        String groupName = readTextField(payload, "groupName");
        if (groupName == null) {
            return Envelope.error(reqId, "BAD_REQUEST", "GROUP_CREATE requires 'groupName'.");
        }
        if (hasNonNullField(payload, "description") && readTextField(payload, "description") == null) {
            return Envelope.error(reqId, "BAD_REQUEST", "'description' must be a string.");
        }
        String description = readTextField(payload, "description");

        try {
            GroupRecord group = groupStore.createGroup(session.userId(), groupName, description);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", group.groupId());
            resp.put("groupName", group.groupName());
            resp.put("description", group.description());
            resp.put("adminUserId", group.adminUserId());
            resp.put("adminUsername", session.username());
            resp.put("role", "ADMIN");
            return Envelope.ok(reqId, resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleGroupUpdate(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "GROUP_UPDATE", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        boolean hasName = hasNonNullField(payload, "groupName");
        boolean hasDesc = hasNonNullField(payload, "description");
        if (!hasName && !hasDesc) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "GROUP_UPDATE requires 'groupName' or 'description'."));
        }
        String groupName = null;
        if (hasName) {
            groupName = readTextField(payload, "groupName");
            if (groupName == null) {
                return RouteResult.replyOnly(Envelope.error(reqId, "BAD_REQUEST", "'groupName' must be a string."));
            }
        }
        String description = null;
        if (hasDesc) {
            description = readTextField(payload, "description");
            if (description == null) {
                return RouteResult.replyOnly(Envelope.error(reqId, "BAD_REQUEST", "'description' must be a string."));
            }
        }

        try {
            GroupRecord updated = groupStore.updateGroup(session.userId(), groupId, groupName, description);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", updated.groupId());
            resp.put("groupName", updated.groupName());
            resp.put("description", updated.description());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", updated.groupId());
            eventPayload.put("groupName", updated.groupName());
            eventPayload.put("description", updated.description());
            eventPayload.put("byUser", session.username());

            List<OutboundEvent> events = persistForOtherMembers(groupId, session.userId(), "GROUP_UPDATED", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleGroupDelete(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "GROUP_DELETE", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        Optional<PathLockManager.LockLease> writeLock = lockManager.tryWriteLock(groupId, "/", true);
        if (writeLock.isEmpty()) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "LOCK_CONFLICT", "Group has active transfers or path locks."));
        }

        try (PathLockManager.LockLease ignored = writeLock.get()) {
            if (uploadStagingManager.hasActiveUploadInGroup(groupId)) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "LOCK_CONFLICT", "Group has active upload transfers."));
            }
            GroupStore.DeleteGroupResult deleted = groupStore.deleteGroup(groupId, session.userId());
            try {
                fileMetadataStore.purgeGroupEntries(groupId);
            } catch (IOException ignoredCleanup) {
                // Metadata reconciliation on startup prunes orphaned entries if persistence fails here.
            }

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", deleted.groupId());
            resp.put("deleted", true);

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", deleted.groupId());
            eventPayload.put("groupName", deleted.groupName());
            eventPayload.put("byUser", session.username());

            List<Long> recipients = deleted.affectedMemberUserIds().stream()
                    .filter(uid -> uid != session.userId())
                    .toList();
            List<OutboundEvent> events = persistForUsers(recipients, "GROUP_DELETED", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleGroupList(ClientSession session, String reqId, JsonNode payload) {
        String filter = null;
        if (hasNonNullField(payload, "filter")) {
            filter = readTextField(payload, "filter");
            if (filter == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'filter' must be a string.");
            }
        }
        String normalizedFilter = (filter == null || filter.isBlank()) ? "ALL" : filter.trim().toUpperCase();
        try {
            List<GroupStore.GroupSummary> groups = groupStore.listGroups(session.userId(), normalizedFilter);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("filter", normalizedFilter);
            ArrayNode arr = resp.putArray("groups");
            for (GroupStore.GroupSummary g : groups) {
                ObjectNode item = arr.addObject();
                item.put("groupId", g.groupId());
                item.put("groupName", g.name());
                item.put("description", g.description());
                item.put("role", g.role());
                item.put("adminUserId", g.adminUserId());
                item.put("adminUsername", g.adminUsername());
            }
            return Envelope.ok(reqId, resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleGroupMembers(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupMember(session, reqId, "GROUP_MEMBERS", payload);
        if (guard.error() != null) {
            return guard.error();
        }
        long groupId = guard.groupId();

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
            return Envelope.ok(reqId, resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleGroupJoinReq(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "GROUP_JOIN_REQ requires positive numeric 'groupId'."));
        }
        if (hasNonNullField(payload, "message") && readTextField(payload, "message") == null) {
            return RouteResult.replyOnly(Envelope.error(reqId, "BAD_REQUEST", "'message' must be a string."));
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

            List<OutboundEvent> events = persistForUsers(
                    List.of(res.group().adminUserId()), "JOIN_REQUESTED", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleGroupJoinMine(ClientSession session, String reqId, JsonNode payload) {
        String status = null;
        if (hasNonNullField(payload, "status")) {
            status = readTextField(payload, "status");
            if (status == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'status' must be a string.");
            }
        }
        try {
            List<GroupStore.JoinRequestSummary> list = groupStore.listMyJoinRequests(session.userId(), status);
            ObjectNode resp = JsonCodec.newObject();
            ArrayNode arr = resp.putArray("requests");
            for (GroupStore.JoinRequestSummary r : list) {
                ObjectNode item = arr.addObject();
                item.put("joinRequestId", r.joinRequestId());
                item.put("groupId", r.groupId());
                item.put("groupName", r.groupName());
                item.put("message", r.message());
                item.put("status", r.status().name());
                item.put("createdAt", r.createdAt());
                if (r.reviewedAt() != null) {
                    item.put("reviewedAt", r.reviewedAt());
                } else {
                    item.putNull("reviewedAt");
                }
            }
            return Envelope.ok(reqId, resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleGroupJoinCancel(ClientSession session, String reqId, JsonNode payload) {
        Long joinRequestId = readPositiveLongField(payload, "joinRequestId");
        if (joinRequestId == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "GROUP_JOIN_CANCEL requires positive numeric 'joinRequestId'."));
        }

        try {
            GroupStore.CancelJoinRequestResult res = groupStore.cancelJoinRequest(session.userId(), joinRequestId);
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

            List<OutboundEvent> events = persistForUsers(
                    List.of(res.group().adminUserId()), "JOIN_CANCELLED", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleGroupJoinList(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "GROUP_JOIN_LIST", payload);
        if (guard.error() != null) {
            return guard.error();
        }
        long groupId = guard.groupId();

        String status = null;
        if (hasNonNullField(payload, "status")) {
            status = readTextField(payload, "status");
            if (status == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'status' must be a string.");
            }
        }

        try {
            List<GroupStore.JoinRequestSummary> list = groupStore.listJoinRequests(session.userId(), groupId, status);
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
                if (r.reviewedAt() != null) {
                    item.put("reviewedAt", r.reviewedAt());
                } else {
                    item.putNull("reviewedAt");
                }
            }
            return Envelope.ok(reqId, resp);
        } catch (GroupStore.GroupStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleGroupJoinReview(ClientSession session, String reqId, JsonNode payload) {
        Long joinRequestId = readPositiveLongField(payload, "joinRequestId");
        if (joinRequestId == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId,
                    "BAD_REQUEST",
                    "GROUP_JOIN_REVIEW requires positive numeric 'joinRequestId'."));
        }
        String decision = readTextField(payload, "decision");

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
            ObjectNode applicantEventPayload = JsonCodec.newObject();
            applicantEventPayload.put("joinRequestId", res.request().joinRequestId());
            applicantEventPayload.put("groupId", res.group().groupId());
            applicantEventPayload.put("groupName", res.group().groupName());

            List<OutboundEvent> events = new ArrayList<>(
                    persistForUsers(List.of(res.request().userId()), eventName, applicantEventPayload));

            if (res.request().status() == JoinRequestStatus.ACCEPTED) {
                String applicantUsername = userStore.findById(res.request().userId())
                        .map(UserRecord::username)
                        .orElse("unknown");
                ObjectNode joinedPayload = JsonCodec.newObject();
                joinedPayload.put("groupId", res.group().groupId());
                joinedPayload.put("groupName", res.group().groupName());
                joinedPayload.put("userId", res.request().userId());
                joinedPayload.put("username", applicantUsername);
                joinedPayload.put("byUser", session.username());

                events.addAll(persistForOtherMembers(
                        res.group().groupId(), res.request().userId(), "GROUP_MEMBER_JOINED", joinedPayload));
            }
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleGroupLeave(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupMember(session, reqId, "GROUP_LEAVE", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();
        String groupName = groupStore.findGroup(groupId).map(GroupRecord::groupName).orElse("unknown");

        try {
            groupStore.leaveGroup(session.userId(), groupId);
            abortUserGroupTransfers(groupId, session.userId(), "Left group " + groupName + ".");
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("left", true);

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", groupId);
            eventPayload.put("groupName", groupName);
            eventPayload.put("userId", session.userId());
            eventPayload.put("username", session.username());

            List<Long> remaining = groupStore.listMemberUserIds(groupId);
            List<OutboundEvent> events = persistForUsers(remaining, "GROUP_MEMBER_LEFT", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleGroupKick(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "GROUP_KICK", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        Long targetUserId = readPositiveLongField(payload, "targetUserId");
        if (targetUserId == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "GROUP_KICK requires positive numeric 'targetUserId'."));
        }

        try {
            GroupStore.KickMemberResult res = groupStore.kickMember(session.userId(), groupId, targetUserId);
            abortUserGroupTransfers(
                    groupId, targetUserId, "Removed from group " + res.group().groupName() + ".");

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("userId", targetUserId);
            resp.put("removed", true);

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", groupId);
            eventPayload.put("groupName", res.group().groupName());
            eventPayload.put("userId", targetUserId);
            eventPayload.put("username", res.kickedUsername());
            eventPayload.put("byUser", session.username());

            List<Long> recipients = new ArrayList<>(1 + res.remainingMemberUserIds().size());
            recipients.add(targetUserId);
            recipients.addAll(res.remainingMemberUserIds());
            List<OutboundEvent> events = persistForUsers(recipients, "GROUP_MEMBER_REMOVED", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleGroupTransferAdmin(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "GROUP_TRANSFER_ADMIN", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        Long targetUserId = readPositiveLongField(payload, "targetUserId");
        if (targetUserId == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "GROUP_TRANSFER_ADMIN requires positive numeric 'targetUserId'."));
        }

        try {
            GroupStore.TransferAdminResult res = groupStore.transferAdmin(session.userId(), groupId, targetUserId);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("previousAdminUserId", res.previousAdminUserId());
            resp.put("newAdminUserId", res.newAdminUserId());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", groupId);
            eventPayload.put("groupName", res.group().groupName());
            eventPayload.put("previousAdminUserId", res.previousAdminUserId());
            eventPayload.put("newAdminUserId", res.newAdminUserId());
            eventPayload.put("newAdminUsername", res.newAdminUsername());

            List<OutboundEvent> events = persistForUsers(res.memberUserIds(), "GROUP_ADMIN_TRANSFERRED", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (GroupStore.GroupStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleDirList(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupMember(session, reqId, "DIR_LIST", payload);
        if (guard.error() != null) {
            return guard.error();
        }
        long groupId = guard.groupId();

        String rawPath = "/";
        if (hasNonNullField(payload, "path")) {
            rawPath = readTextField(payload, "path");
            if (rawPath == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'path' must be a string.");
            }
        }

        try {
            FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, rawPath);
            Optional<PathLockManager.LockLease> readLock = lockManager.tryReadLock(groupId, resolved.virtualPath());
            if (readLock.isEmpty()) {
                return Envelope.error(reqId, "LOCK_CONFLICT", "Target path is locked for an exclusive write.");
            }
            try (PathLockManager.LockLease ignored = readLock.get()) {
                List<FileMetadataStore.DirectoryEntry> entries =
                        fileMetadataStore.listDirectory(groupId, resolved.virtualPath());

                ObjectNode resp = JsonCodec.newObject();
                resp.put("groupId", groupId);
                resp.put("path", resolved.virtualPath());
                ArrayNode arr = resp.putArray("entries");
                for (FileMetadataStore.DirectoryEntry e : entries) {
                    ObjectNode item = arr.addObject();
                    item.put("name", e.name());
                    item.put("isDir", e.isDir());
                    item.put("size", e.size());
                    item.put("sha256", e.sha256());
                    item.put("author", e.author());
                    item.put("modifiedAt", e.modifiedAt());
                }
                return Envelope.ok(reqId, resp);
            }
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleDirCreate(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupMember(session, reqId, "DIR_CREATE", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        String rawPath = readTextField(payload, "path");
        if (rawPath == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "DIR_CREATE requires 'groupId' and 'path'."));
        }
        Boolean createParents = readOptionalBooleanField(payload, "createParents", false);
        if (createParents == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "'createParents' must be a boolean."));
        }

        try {
            FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, rawPath);
            if ("/".equals(resolved.virtualPath())) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "INVALID_PATH", "Cannot create root directory '/'."));
            }
            Optional<PathLockManager.LockLease> writeLock =
                    lockManager.tryWriteLock(groupId, resolved.virtualPath(), false);
            if (writeLock.isEmpty()) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "LOCK_CONFLICT", "Target path is busy with another active operation."));
            }

            try (PathLockManager.LockLease ignored = writeLock.get()) {
                List<FileMetadataStore.CreateDirResult> created =
                        fileMetadataStore.createDirectory(groupId, resolved.virtualPath(), createParents, session.username());
                FileMetadataStore.CreateDirResult leaf = created.get(created.size() - 1);

                ObjectNode resp = JsonCodec.newObject();
                resp.put("groupId", groupId);
                resp.put("path", leaf.relativePath());
                resp.put("author", leaf.record().author());
                resp.put("modifiedAt", leaf.record().modifiedAt());

                List<OutboundEvent> events = new ArrayList<>();
                for (FileMetadataStore.CreateDirResult dir : created) {
                    ObjectNode eventPayload = JsonCodec.newObject();
                    eventPayload.put("groupId", groupId);
                    eventPayload.put("path", dir.relativePath());
                    eventPayload.put("byUser", session.username());
                    events.addAll(persistForOtherMembers(groupId, session.userId(), "GROUP_DIR_CREATED", eventPayload));
                }
                return new RouteResult(Envelope.ok(reqId, resp), events);
            }
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleEntryInfo(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupMember(session, reqId, "ENTRY_INFO", payload);
        if (guard.error() != null) {
            return guard.error();
        }
        long groupId = guard.groupId();

        String rawPath = readTextField(payload, "path");
        if (rawPath == null) {
            return Envelope.error(reqId, "BAD_REQUEST", "ENTRY_INFO requires 'groupId' and 'path'.");
        }

        try {
            FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, rawPath);
            Optional<PathLockManager.LockLease> readLock = lockManager.tryReadLock(groupId, resolved.virtualPath());
            if (readLock.isEmpty()) {
                return Envelope.error(reqId, "LOCK_CONFLICT", "Target path is locked for an exclusive write.");
            }
            try (PathLockManager.LockLease ignored = readLock.get()) {
                FileEntryRecord info = fileMetadataStore.getEntryInfo(groupId, resolved.virtualPath());
                ObjectNode resp = JsonCodec.newObject();
                resp.put("groupId", groupId);
                resp.put("path", info.relativePath());
                resp.put("isDir", info.isDir());
                resp.put("size", info.size());
                resp.put("sha256", info.sha256());
                resp.put("author", info.author());
                resp.put("modifiedAt", info.modifiedAt());
                return Envelope.ok(reqId, resp);
            }
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleFileSearch(ClientSession session, String reqId, JsonNode payload) {
        final List<GroupRecord> allowedGroups;
        if (hasNonNullField(payload, "groupId")) {
            GroupGuardResult guard = requireGroupMember(session, reqId, "FILE_SEARCH", payload);
            if (guard.error() != null) {
                return guard.error();
            }
            allowedGroups = groupStore.findGroup(guard.groupId()).map(List::of).orElse(List.of());
        } else {
            try {
                List<GroupStore.GroupSummary> summaries = groupStore.listGroups(session.userId(), "MY_GROUPS");
                List<GroupRecord> groups = new ArrayList<>(summaries.size());
                for (GroupStore.GroupSummary summary : summaries) {
                    groupStore.findGroup(summary.groupId()).ifPresent(groups::add);
                }
                allowedGroups = groups;
            } catch (GroupStore.GroupStoreException e) {
                return Envelope.error(reqId, e.errorCode(), e.getMessage());
            }
        }

        String query = null;
        if (hasNonNullField(payload, "query")) {
            query = readTextField(payload, "query");
            if (query == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'query' must be a string.");
            }
        }
        String type = "ALL";
        if (hasNonNullField(payload, "type")) {
            type = readTextField(payload, "type");
            if (type == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'type' must be a string.");
            }
        }
        String author = null;
        if (hasNonNullField(payload, "author")) {
            author = readTextField(payload, "author");
            if (author == null) {
                return Envelope.error(reqId, "BAD_REQUEST", "'author' must be a string.");
            }
        }

        try {
            List<FileMetadataStore.SearchMatch> matches =
                    fileMetadataStore.searchEntries(allowedGroups, query, type, author);
            ObjectNode resp = JsonCodec.newObject();
            ArrayNode arr = resp.putArray("matches");
            for (FileMetadataStore.SearchMatch m : matches) {
                ObjectNode item = arr.addObject();
                item.put("groupId", m.groupId());
                item.put("groupName", m.groupName());
                item.put("path", m.path());
                item.put("isDir", m.isDir());
                item.put("size", m.size());
                item.put("sha256", m.sha256());
                item.put("author", m.author());
                item.put("modifiedAt", m.modifiedAt());
            }
            return Envelope.ok(reqId, resp);
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleEntryRename(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "ENTRY_RENAME", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        String rawPath = readTextField(payload, "path");
        String newName = readTextField(payload, "newName");
        if (rawPath == null || newName == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "ENTRY_RENAME requires 'groupId', 'path', and 'newName'."));
        }
        String expectedType = "ANY";
        if (hasNonNullField(payload, "expectedType")) {
            expectedType = readTextField(payload, "expectedType");
            if (expectedType == null) {
                return RouteResult.replyOnly(Envelope.error(reqId, "BAD_REQUEST", "'expectedType' must be a string."));
            }
        }

        try {
            FileMetadataStore.ResolvedPath source = fileMetadataStore.resolveSafePath(groupId, rawPath);
            if ("/".equals(source.virtualPath())) {
                return RouteResult.replyOnly(Envelope.error(reqId, "INVALID_PATH", "Cannot rename group root '/'."));
            }
            String validatedNewName = FileMetadataStore.validateSegmentName(newName, "newName");
            String destVirtual = FileMetadataStore.childVirtualPath(
                    FileMetadataStore.parentVirtualPath(source.virtualPath()), validatedNewName);

            // Delegate same-path renames directly so renameEntry reports NOT_FOUND or ALREADY_EXISTS
            // without spurious LOCK_CONFLICT from tryMoveWriteLock.
            if (source.virtualPath().equals(destVirtual)) {
                FileMetadataStore.RenameResult res =
                        fileMetadataStore.renameEntry(groupId, source.virtualPath(), validatedNewName, expectedType);
                return buildRenameRouteResult(session, reqId, groupId, res);
            }

            Optional<PathLockManager.LockLease> moveLock =
                    lockManager.tryMoveWriteLock(groupId, source.virtualPath(), destVirtual);
            if (moveLock.isEmpty()) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "LOCK_CONFLICT", "Source or destination path is busy with another active operation."));
            }

            try (PathLockManager.LockLease ignored = moveLock.get()) {
                FileMetadataStore.RenameResult res =
                        fileMetadataStore.renameEntry(groupId, source.virtualPath(), validatedNewName, expectedType);
                return buildRenameRouteResult(session, reqId, groupId, res);
            }
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult buildRenameRouteResult(
            ClientSession session, String reqId, long groupId, FileMetadataStore.RenameResult res) {
        ObjectNode resp = JsonCodec.newObject();
        resp.put("groupId", groupId);
        resp.put("oldPath", res.oldPath());
        resp.put("newPath", res.newPath());
        resp.put("isDir", res.isDir());
        resp.put("modifiedAt", res.modifiedAt());

        ObjectNode eventPayload = JsonCodec.newObject();
        eventPayload.put("groupId", groupId);
        eventPayload.put("oldPath", res.oldPath());
        eventPayload.put("newPath", res.newPath());
        eventPayload.put("isDir", res.isDir());
        eventPayload.put("byUser", session.username());

        List<OutboundEvent> events = persistForOtherMembers(
                groupId, session.userId(), "GROUP_ENTRY_RENAMED", eventPayload);
        return new RouteResult(Envelope.ok(reqId, resp), events);
    }

    private void abortUserGroupTransfers(long groupId, long userId, String uploadMessage) {
        uploadStagingManager.abortGroupUserUploads(
                groupId, userId, "TRANSFER_ABORTED", uploadMessage);
        if (sessionRegistry != null) {
            for (ClientSession targetSession : sessionRegistry.findByUserId(userId)) {
                targetSession.abortDownloadsForGroup(groupId, true);
            }
        }
    }

    private RouteResult handleEntryMove(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "ENTRY_MOVE", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        String rawPath = readTextField(payload, "path");
        String rawDestPath = readTextField(payload, "destPath");
        if (rawPath == null || rawDestPath == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "ENTRY_MOVE requires 'groupId', 'path', and 'destPath'."));
        }

        try {
            FileMetadataStore.ResolvedPath source = fileMetadataStore.resolveSafePath(groupId, rawPath);
            FileMetadataStore.ResolvedPath dest = fileMetadataStore.resolveSafePath(groupId, rawDestPath);
            String srcPath = source.virtualPath();
            String dstPath = dest.virtualPath();

            if ("/".equals(srcPath) || "/".equals(dstPath)) {
                return RouteResult.replyOnly(Envelope.error(reqId, "INVALID_PATH", "Cannot move group root '/'."));
            }
            if (dstPath.startsWith(srcPath + "/")) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "INVALID_PATH", "Cannot move an entry into its own descendant: " + dstPath));
            }
            // If source and dest overlap via equality or dest being an ancestor of source, delegate directly so
            // moveEntry reports NOT_FOUND or ALREADY_EXISTS without spurious LOCK_CONFLICT from tryMoveWriteLock.
            if (dstPath.equals(srcPath) || srcPath.startsWith(dstPath + "/")) {
                FileMetadataStore.MoveResult res = fileMetadataStore.moveEntry(groupId, srcPath, dstPath);
                return buildMoveRouteResult(session, reqId, groupId, res);
            }

            Optional<PathLockManager.LockLease> moveLock =
                    lockManager.tryMoveWriteLock(groupId, srcPath, dstPath);
            if (moveLock.isEmpty()) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "LOCK_CONFLICT", "Source or destination path is busy with another active operation."));
            }

            try (PathLockManager.LockLease ignored = moveLock.get()) {
                FileMetadataStore.MoveResult res = fileMetadataStore.moveEntry(groupId, srcPath, dstPath);
                return buildMoveRouteResult(session, reqId, groupId, res);
            }
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult buildMoveRouteResult(
            ClientSession session, String reqId, long groupId, FileMetadataStore.MoveResult res) {
        ObjectNode resp = JsonCodec.newObject();
        resp.put("groupId", groupId);
        resp.put("oldPath", res.oldPath());
        resp.put("newPath", res.newPath());
        resp.put("isDir", res.isDir());
        resp.put("modifiedAt", res.modifiedAt());

        ObjectNode eventPayload = JsonCodec.newObject();
        eventPayload.put("groupId", groupId);
        eventPayload.put("oldPath", res.oldPath());
        eventPayload.put("newPath", res.newPath());
        eventPayload.put("isDir", res.isDir());
        eventPayload.put("byUser", session.username());

        List<OutboundEvent> events = persistForOtherMembers(
                groupId, session.userId(), "GROUP_ENTRY_MOVED", eventPayload);
        return new RouteResult(Envelope.ok(reqId, resp), events);
    }

    private RouteResult handleEntryDelete(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupAdmin(session, reqId, "ENTRY_DELETE", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        String rawPath = readTextField(payload, "path");
        if (rawPath == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "ENTRY_DELETE requires 'groupId' and 'path'."));
        }
        Boolean recursive = readOptionalBooleanField(payload, "recursive", false);
        if (recursive == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "'recursive' must be a boolean."));
        }

        try {
            FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, rawPath);
            if ("/".equals(resolved.virtualPath())) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "INVALID_PATH", "Cannot rename or delete group root '/'."));
            }
            Optional<PathLockManager.LockLease> writeLock =
                    lockManager.tryWriteLock(groupId, resolved.virtualPath(), true);
            if (writeLock.isEmpty()) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "LOCK_CONFLICT", "Target path is busy with another active operation."));
            }

            try (PathLockManager.LockLease ignored = writeLock.get()) {
                FileMetadataStore.DeleteResult res =
                        fileMetadataStore.deleteEntry(groupId, resolved.virtualPath(), recursive);

                ObjectNode resp = JsonCodec.newObject();
                resp.put("groupId", groupId);
                resp.put("path", res.deletedPath());
                resp.put("isDir", res.isDir());
                resp.put("deleted", true);
                resp.put("removedEntries", res.removedEntries());

                ObjectNode eventPayload = JsonCodec.newObject();
                eventPayload.put("groupId", groupId);
                eventPayload.put("path", res.deletedPath());
                eventPayload.put("isDir", res.isDir());
                eventPayload.put("recursive", recursive);
                eventPayload.put("removedEntries", res.removedEntries());
                eventPayload.put("byUser", session.username());

                List<OutboundEvent> events = persistForOtherMembers(
                        groupId, session.userId(), "GROUP_ENTRY_DELETED", eventPayload);
                return new RouteResult(Envelope.ok(reqId, resp), events);
            }
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleUploadInit(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupMember(session, reqId, "FILE_UPLOAD_INIT", payload);
        if (guard.error() != null) {
            return guard.error();
        }
        long groupId = guard.groupId();

        Boolean overwrite = readOptionalBooleanField(payload, "overwrite", false);
        if (overwrite == null) {
            return Envelope.error(reqId, "BAD_REQUEST", "'overwrite' must be a boolean.");
        }
        if (overwrite) {
            Optional<Envelope> adminDenied =
                    rbacGuard.requireGroupAdmin(session, groupStore, reqId, "FILE_UPLOAD_INIT", groupId);
            if (adminDenied.isPresent()) {
                return adminDenied.get();
            }
        }

        String path = readTextField(payload, "path");
        Long fileSize = readNonNegativeLongField(payload, "fileSize");
        if (path == null || fileSize == null) {
            return Envelope.error(
                    reqId,
                    "BAD_REQUEST",
                    "FILE_UPLOAD_INIT requires 'groupId', 'path', and non-negative 'fileSize'.");
        }
        if (session.hasActiveDownload()) {
            return Envelope.error(
                    reqId,
                    "TRANSFER_IN_PROGRESS",
                    "A download transfer is already active on this connection.");
        }

        try {
            UploadSession up = uploadStagingManager.initUpload(
                    session.connId(),
                    session.userId(),
                    session.username(),
                    groupId,
                    path,
                    fileSize,
                    overwrite);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("transferId", up.transferId().toString());
            resp.put("chunkSize", UploadStagingManager.CHUNK_SIZE);
            return Envelope.ok(reqId, resp);
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleUploadFinish(ClientSession session, String reqId, JsonNode payload) {
        UUID transferId = readUuidField(payload, "transferId");
        String sha256 = readTextField(payload, "sha256");
        if (transferId == null || sha256 == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId,
                    "BAD_REQUEST",
                    "FILE_UPLOAD_FINISH requires valid 'transferId' and 'sha256'."));
        }

        try {
            UploadStagingManager.FinishResult res =
                    uploadStagingManager.finishUpload(session.connId(), transferId, sha256);
            FileEntryRecord committed = res.record();

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", committed.groupId());
            resp.put("path", committed.relativePath());
            resp.put("size", committed.size());
            resp.put("sha256", committed.sha256());
            resp.put("author", committed.author());
            resp.put("modifiedAt", committed.modifiedAt());
            resp.put("overwritten", res.overwritten());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", committed.groupId());
            eventPayload.put("path", committed.relativePath());
            eventPayload.put("byUser", committed.author());
            eventPayload.put("size", committed.size());
            eventPayload.put("sha256", committed.sha256());
            eventPayload.put("overwritten", res.overwritten());

            List<OutboundEvent> events = persistForOtherMembers(
                    committed.groupId(), session.userId(), "GROUP_FILE_ADDED", eventPayload);
            return new RouteResult(Envelope.ok(reqId, resp), events);
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleUploadAbort(ClientSession session, String reqId, JsonNode payload) {
        UUID transferId = readUuidField(payload, "transferId");
        if (transferId == null) {
            return Envelope.error(reqId, "BAD_REQUEST", "FILE_UPLOAD_ABORT requires valid 'transferId'.");
        }
        try {
            uploadStagingManager.abortUpload(session.connId(), transferId);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("transferId", transferId.toString());
            resp.put("aborted", true);
            return Envelope.ok(reqId, resp);
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleDownloadInit(ClientSession session, String reqId, JsonNode payload) {
        GroupGuardResult guard = requireGroupMember(session, reqId, "FILE_DOWNLOAD_INIT", payload);
        if (guard.error() != null) {
            return RouteResult.replyOnly(guard.error());
        }
        long groupId = guard.groupId();

        String path = readTextField(payload, "path");
        if (path == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "BAD_REQUEST", "FILE_DOWNLOAD_INIT requires 'groupId' and 'path'."));
        }

        long offset = 0L;
        if (hasNonNullField(payload, "offset")) {
            Long parsedOffset = readNonNegativeLongField(payload, "offset");
            if (parsedOffset == null) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "INVALID_OFFSET", "Download 'offset' must be a non-negative integer."));
            }
            offset = parsedOffset;
        }

        if (session.hasActiveDownload()) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "TRANSFER_IN_PROGRESS", "A download transfer is already active on this connection."));
        }

        try {
            DownloadStreamer.PreparedDownload prep =
                    downloadStreamer.prepareDownload(session.connId(), groupId, path, offset);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("transferId", prep.transferId().toString());
            resp.put("fileSize", prep.fileSize());
            resp.put("sha256", prep.sha256());
            resp.put("offset", prep.offset());

            return new RouteResult(
                    Envelope.ok(reqId, resp),
                    List.of(),
                    s -> {
                        try {
                            s.startAsyncDownload(
                                    prep.transferId(),
                                    prep.groupId(),
                                    aborted -> downloadStreamer.streamChunks(prep, s, aborted));
                        } catch (Throwable t) {
                            prep.close();
                            throw t;
                        }
                    },
                    prep);
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleDownloadAbort(ClientSession session, String reqId, JsonNode payload) {
        UUID transferId = readUuidField(payload, "transferId");
        if (transferId == null) {
            return Envelope.error(reqId, "BAD_REQUEST", "FILE_DOWNLOAD_ABORT requires valid 'transferId'.");
        }
        if (!session.abortDownload(transferId)) {
            return Envelope.error(
                    reqId,
                    "INVALID_TRANSFER",
                    "No active download transfer found for transferId=" + transferId);
        }
        ObjectNode resp = JsonCodec.newObject();
        resp.put("transferId", transferId.toString());
        resp.put("aborted", true);
        return Envelope.ok(reqId, resp);
    }

    private GroupGuardResult requireGroupMember(
            ClientSession session, String reqId, String cmd, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return new GroupGuardResult(
                    0L, Envelope.error(reqId, "BAD_REQUEST", cmd + " requires positive numeric 'groupId'."));
        }
        Optional<Envelope> denied = rbacGuard.requireGroupMember(session, groupStore, reqId, cmd, groupId);
        return denied.map(env -> new GroupGuardResult(groupId, env))
                .orElseGet(() -> new GroupGuardResult(groupId, null));
    }

    private GroupGuardResult requireGroupAdmin(
            ClientSession session, String reqId, String cmd, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return new GroupGuardResult(
                    0L, Envelope.error(reqId, "BAD_REQUEST", cmd + " requires positive numeric 'groupId'."));
        }
        Optional<Envelope> denied = rbacGuard.requireGroupAdmin(session, groupStore, reqId, cmd, groupId);
        return denied.map(env -> new GroupGuardResult(groupId, env))
                .orElseGet(() -> new GroupGuardResult(groupId, null));
    }

    private List<OutboundEvent> persistForOtherMembers(
            long groupId, long excludedUserId, String eventName, ObjectNode payload) {
        List<Long> memberIds = groupStore.listMemberUserIds(groupId);
        List<Long> recipients = new ArrayList<>(memberIds.size());
        for (Long memberId : memberIds) {
            if (memberId != excludedUserId) {
                recipients.add(memberId);
            }
        }
        return persistForUsers(recipients, eventName, payload);
    }

    private List<OutboundEvent> persistForUsers(
            List<Long> recipientUserIds, String eventName, ObjectNode payload) {
        if (recipientUserIds == null || recipientUserIds.isEmpty()) {
            return List.of();
        }
        String payloadJson = serializePayloadJson(payload);
        List<OutboundEvent> events = new ArrayList<>(recipientUserIds.size());
        for (Long userId : recipientUserIds) {
            EventRecord rec = eventStore.recordEvent(userId, eventName, payloadJson);
            Envelope envelope = Envelope.event(rec.eventId(), eventName, payload);
            events.add(new OutboundEvent(userId, envelope));
        }
        return events;
    }

    private static String serializePayloadJson(ObjectNode payload) {
        try {
            return JsonCodec.mapper().writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize event payload", e);
        }
    }

    private static JsonNode parseEventPayloadJson(String payloadJson) {
        try {
            return JsonCodec.mapper().readTree(payloadJson);
        } catch (JsonProcessingException e) {
            return JsonCodec.newObject();
        }
    }

    private static Envelope transferFailedEvent(UUID transferId, String code, String message) {
        ObjectNode payload = JsonCodec.newObject();
        payload.put("transferId", transferId.toString());
        payload.put("direction", "UPLOAD");
        payload.put("code", code);
        payload.put("message", message != null ? message : "Upload transfer failed.");
        return Envelope.event("TRANSFER_FAILED", payload);
    }

    private static ObjectNode userPayload(UserRecord user) {
        ObjectNode node = JsonCodec.newObject();
        node.put("userId", user.userId());
        node.put("username", user.username());
        node.put("fullName", user.fullName());
        return node;
    }

    private static boolean hasNonNullField(JsonNode payload, String field) {
        return payload != null && payload.isObject() && payload.has(field) && !payload.get(field).isNull();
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

    private static Boolean readOptionalBooleanField(JsonNode payload, String field, boolean defaultValue) {
        if (!hasNonNullField(payload, field)) {
            return defaultValue;
        }
        JsonNode value = payload.get(field);
        return value.isBoolean() ? value.asBoolean() : null;
    }

    private static Integer readIntField(JsonNode payload, String field) {
        if (payload == null || !payload.isObject()) {
            return null;
        }
        JsonNode value = payload.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) {
            return null;
        }
        return value.asInt();
    }

    private static Long readPositiveLongField(JsonNode payload, String field) {
        Long val = readNonNegativeLongField(payload, field);
        return (val != null && val > 0) ? val : null;
    }

    private static Long readNonNegativeLongField(JsonNode payload, String field) {
        if (payload == null || !payload.isObject()) {
            return null;
        }
        JsonNode value = payload.get(field);
        if (value == null || !value.isIntegralNumber()) {
            return null;
        }
        long id = value.asLong();
        return id >= 0 ? id : null;
    }

    private static UUID readUuidField(JsonNode payload, String field) {
        String raw = readTextField(payload, field);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String safeReqId(Envelope env) {
        return (env.reqId() != null && !env.reqId().isBlank()) ? env.reqId() : "n/a";
    }

    private record GroupGuardResult(long groupId, Envelope error) {
    }

    public record OutboundEvent(long targetUserId, Envelope event) {
    }

    @FunctionalInterface
    public interface PostResponseTask {
        void run(ClientSession session) throws IOException;
    }

    public static final class RouteResult implements AutoCloseable {
        private final Envelope response;
        private final List<OutboundEvent> events;
        private final PostResponseTask postTask;
        private final AutoCloseable resource;
        private boolean postTaskAttempted = false;

        public RouteResult(Envelope response, List<OutboundEvent> events) {
            this(response, events, null, null);
        }

        public RouteResult(
                Envelope response,
                List<OutboundEvent> events,
                PostResponseTask postTask,
                AutoCloseable resource) {
            this.response = Objects.requireNonNull(response, "response");
            this.events = events == null ? List.of() : events;
            this.postTask = postTask;
            this.resource = resource;
        }

        public static RouteResult replyOnly(Envelope response) {
            return new RouteResult(response, List.of(), null, null);
        }

        public Envelope response() {
            return response;
        }

        public List<OutboundEvent> events() {
            return events;
        }

        public void runPostTask(ClientSession session) throws IOException {
            if (postTask != null) {
                postTaskAttempted = true;
                postTask.run(session);
            }
        }

        @Override
        public void close() {
            if (resource != null && !postTaskAttempted) {
                try {
                    resource.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
