package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.storage.DownloadStreamer;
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
 * through validation, RBAC, locking, and execution.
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

    private final UserStore userStore;
    private final GroupStore groupStore;
    private final FileMetadataStore fileMetadataStore;
    private final GroupLockManager lockManager;
    private final UploadStagingManager uploadStagingManager;
    private final DownloadStreamer downloadStreamer;
    private final RbacGuard rbacGuard;

    public RequestRouter(
            UserStore userStore,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            GroupLockManager lockManager,
            UploadStagingManager uploadStagingManager) {
        this(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                new DownloadStreamer(fileMetadataStore, lockManager, uploadStagingManager),
                new RbacGuard());
    }

    public RequestRouter(
            UserStore userStore,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            GroupLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            DownloadStreamer downloadStreamer) {
        this(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                downloadStreamer,
                new RbacGuard());
    }

    public RequestRouter(
            UserStore userStore,
            GroupStore groupStore,
            FileMetadataStore fileMetadataStore,
            GroupLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            DownloadStreamer downloadStreamer,
            RbacGuard rbacGuard) {
        this.userStore = Objects.requireNonNull(userStore, "userStore");
        this.groupStore = Objects.requireNonNull(groupStore, "groupStore");
        this.fileMetadataStore = Objects.requireNonNull(fileMetadataStore, "fileMetadataStore");
        this.lockManager = Objects.requireNonNull(lockManager, "lockManager");
        this.uploadStagingManager = Objects.requireNonNull(uploadStagingManager, "uploadStagingManager");
        this.downloadStreamer = Objects.requireNonNull(downloadStreamer, "downloadStreamer");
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
            case "DIR_LIST" -> RouteResult.replyOnly(handleDirList(session, reqId, request.payload()));
            case "DIR_CREATE" -> handleDirCreate(session, reqId, request.payload());
            case "FILE_INFO" -> RouteResult.replyOnly(handleFileInfo(session, reqId, request.payload()));
            case "FILE_UPLOAD_INIT" -> RouteResult.replyOnly(handleUploadInit(session, reqId, request.payload()));
            case "FILE_UPLOAD_FINISH" -> handleUploadFinish(session, reqId, request.payload());
            case "FILE_UPLOAD_ABORT" -> RouteResult.replyOnly(handleUploadAbort(session, reqId, request.payload()));
            case "FILE_DOWNLOAD_INIT" -> handleDownloadInit(session, reqId, request.payload());
            case "FILE_RENAME" -> handleAdminRename(session, reqId, "FILE_RENAME", request.payload(), false, "GROUP_FILE_RENAMED");
            case "DIR_RENAME" -> handleAdminRename(session, reqId, "DIR_RENAME", request.payload(), true, "GROUP_DIR_RENAMED");
            case "FILE_DELETE" -> handleFileDelete(session, reqId, request.payload());
            case "DIR_DELETE" -> handleDirDelete(session, reqId, request.payload());
            default -> RouteResult.replyOnly(
                    Envelope.error(reqId, cmd, "UNKNOWN_COMMAND", "Unsupported command: " + cmd));
        };
    }

    /**
     * Ingests an incoming Type 0x01 binary chunk frame.
     *
     * @return empty on success (no per-chunk ACK), or an error envelope on failure.
     */
    public Optional<Envelope> handleBinaryChunk(ClientSession session, LtvFrame frame) {
        if (!session.isAuthenticated()) {
            return Optional.of(Envelope.error(
                    "n/a",
                    "BINARY_CHUNK",
                    "BAD_REQUEST",
                    "Unexpected Type 0x01 binary chunk without an active transfer"));
        }
        try {
            uploadStagingManager.ingestChunk(
                    session.connId(),
                    frame.transferId(),
                    frame.offset(),
                    frame.chunkBytesCopy());
            return Optional.empty();
        } catch (FileMetadataStore.FileStoreException e) {
            return Optional.of(Envelope.error("n/a", "BINARY_CHUNK", e.errorCode(), e.getMessage()));
        }
    }

    public void onSessionClosed(ClientSession session) {
        uploadStagingManager.abortConnectionTransfers(session.connId());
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
        uploadStagingManager.abortConnectionTransfers(session.connId());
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

    private Envelope handleDirList(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        if (groupId == null) {
            return Envelope.error(reqId, "DIR_LIST", "BAD_REQUEST", "DIR_LIST requires positive numeric 'groupId'.");
        }
        String rawDirPath = readTextField(payload, "dirPath");
        String dirPath = rawDirPath == null ? "/" : rawDirPath;

        Optional<Envelope> denied = rbacGuard.requireGroupMember(session, groupStore, reqId, "DIR_LIST", groupId);
        if (denied.isPresent()) {
            return denied.get();
        }

        Optional<GroupLockManager.LockLease> readLock = lockManager.tryReadLock(groupId);
        if (readLock.isEmpty()) {
            return Envelope.error(reqId, "DIR_LIST", "LOCK_CONFLICT", "Group is locked for an exclusive write.");
        }

        try (GroupLockManager.LockLease ignored = readLock.get()) {
            FileMetadataStore.ResolvedPath resolved = fileMetadataStore.resolveSafePath(groupId, dirPath);
            List<FileMetadataStore.DirectoryEntry> entries =
                    fileMetadataStore.listDirectory(groupId, resolved.virtualPath());

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("dirPath", resolved.virtualPath());
            ArrayNode arr = resp.putArray("entries");
            for (FileMetadataStore.DirectoryEntry e : entries) {
                ObjectNode item = arr.addObject();
                item.put("name", e.name());
                item.put("isDir", e.isDir());
                item.put("size", e.size());
                item.put("modified", e.modified());
                item.put("author", e.author());
            }
            return Envelope.ok(reqId, "DIR_LIST", resp);
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, "DIR_LIST", e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleDirCreate(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        String parentPath = readTextField(payload, "parentPath");
        String dirName = readTextField(payload, "dirName");
        if (groupId == null || dirName == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId,
                    "DIR_CREATE",
                    "BAD_REQUEST",
                    "DIR_CREATE requires 'groupId' and 'dirName'."));
        }
        if (parentPath == null || parentPath.isBlank()) {
            parentPath = "/";
        }

        Optional<Envelope> denied = rbacGuard.requireGroupMember(session, groupStore, reqId, "DIR_CREATE", groupId);
        if (denied.isPresent()) {
            return RouteResult.replyOnly(denied.get());
        }

        Optional<GroupLockManager.LockLease> writeLock = lockManager.tryWriteLock(groupId);
        if (writeLock.isEmpty()) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "DIR_CREATE", "LOCK_CONFLICT", "Group is busy with another active operation."));
        }

        try (GroupLockManager.LockLease ignored = writeLock.get()) {
            FileMetadataStore.CreateDirResult created =
                    fileMetadataStore.createDirectory(groupId, parentPath, dirName, session.username());

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("path", created.relativePath());
            resp.put("dirName", created.dirName());
            resp.put("author", created.record().author());
            resp.put("modified", created.record().modifiedAt());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", groupId);
            eventPayload.put("path", created.relativePath());
            eventPayload.put("byUser", session.username());
            Envelope push = Envelope.event("GROUP_DIR_CREATED", eventPayload);

            List<OutboundEvent> events = broadcastToOtherMembers(groupId, session.userId(), push);
            return new RouteResult(Envelope.ok(reqId, "DIR_CREATE", resp), events);
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, "DIR_CREATE", e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleFileInfo(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        String filePath = readTextField(payload, "filePath");
        if (groupId == null || filePath == null) {
            return Envelope.error(
                    reqId, "FILE_INFO", "BAD_REQUEST", "FILE_INFO requires 'groupId' and 'filePath'.");
        }

        Optional<Envelope> denied = rbacGuard.requireGroupMember(session, groupStore, reqId, "FILE_INFO", groupId);
        if (denied.isPresent()) {
            return denied.get();
        }

        Optional<GroupLockManager.LockLease> readLock = lockManager.tryReadLock(groupId);
        if (readLock.isEmpty()) {
            return Envelope.error(reqId, "FILE_INFO", "LOCK_CONFLICT", "Group is locked for an exclusive write.");
        }

        try (GroupLockManager.LockLease ignored = readLock.get()) {
            FileEntryRecord info = fileMetadataStore.getFileInfo(groupId, filePath);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("path", info.relativePath());
            resp.put("size", info.size());
            resp.put("sha256", info.sha256());
            resp.put("author", info.author());
            resp.put("timestamp", info.modifiedAt());
            return Envelope.ok(reqId, "FILE_INFO", resp);
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, "FILE_INFO", e.errorCode(), e.getMessage());
        }
    }

    private Envelope handleUploadInit(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        String path = readTextField(payload, "path");
        Long fileSize = readNonNegativeLongField(payload, "fileSize");
        if (groupId == null || path == null || fileSize == null) {
            return Envelope.error(
                    reqId,
                    "FILE_UPLOAD_INIT",
                    "BAD_REQUEST",
                    "FILE_UPLOAD_INIT requires 'groupId', 'path', and non-negative 'fileSize'.");
        }

        Optional<Envelope> denied =
                rbacGuard.requireGroupMember(session, groupStore, reqId, "FILE_UPLOAD_INIT", groupId);
        if (denied.isPresent()) {
            return denied.get();
        }

        try {
            UploadSession up = uploadStagingManager.initUpload(
                    session.connId(),
                    session.userId(),
                    session.username(),
                    groupId,
                    path,
                    fileSize);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("transferId", up.transferId().toString());
            resp.put("chunkSize", UploadStagingManager.CHUNK_SIZE);
            resp.put("nextOffset", 0L);
            return Envelope.ok(reqId, "FILE_UPLOAD_INIT", resp);
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, "FILE_UPLOAD_INIT", e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleUploadFinish(ClientSession session, String reqId, JsonNode payload) {
        UUID transferId = readUuidField(payload, "transferId");
        String sha256 = readTextField(payload, "sha256");
        if (transferId == null || sha256 == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId,
                    "FILE_UPLOAD_FINISH",
                    "BAD_REQUEST",
                    "FILE_UPLOAD_FINISH requires valid 'transferId' and 'sha256'."));
        }

        try {
            FileEntryRecord committed =
                    uploadStagingManager.finishUpload(session.connId(), transferId, sha256).record();

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", committed.groupId());
            resp.put("path", committed.relativePath());
            resp.put("size", committed.size());
            resp.put("sha256", committed.sha256());
            resp.put("author", committed.author());
            resp.put("modified", committed.modifiedAt());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", committed.groupId());
            eventPayload.put("path", committed.relativePath());
            eventPayload.put("byUser", committed.author());
            eventPayload.put("size", committed.size());
            eventPayload.put("sha256", committed.sha256());

            Envelope push = Envelope.event("GROUP_FILE_ADDED", eventPayload);
            List<OutboundEvent> events = broadcastToOtherMembers(committed.groupId(), session.userId(), push);
            return new RouteResult(Envelope.ok(reqId, "FILE_UPLOAD_FINISH", resp), events);
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, "FILE_UPLOAD_FINISH", e.errorCode(), e.getMessage()));
        }
    }

    private Envelope handleUploadAbort(ClientSession session, String reqId, JsonNode payload) {
        UUID transferId = readUuidField(payload, "transferId");
        if (transferId == null) {
            return Envelope.error(
                    reqId, "FILE_UPLOAD_ABORT", "BAD_REQUEST", "FILE_UPLOAD_ABORT requires valid 'transferId'.");
        }
        try {
            uploadStagingManager.abortUpload(session.connId(), transferId);
            ObjectNode resp = JsonCodec.newObject();
            resp.put("transferId", transferId.toString());
            resp.put("aborted", true);
            return Envelope.ok(reqId, "FILE_UPLOAD_ABORT", resp);
        } catch (FileMetadataStore.FileStoreException e) {
            return Envelope.error(reqId, "FILE_UPLOAD_ABORT", e.errorCode(), e.getMessage());
        }
    }

    private RouteResult handleDownloadInit(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        String filePath = readTextField(payload, "filePath");
        if (groupId == null || filePath == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId,
                    "FILE_DOWNLOAD_INIT",
                    "BAD_REQUEST",
                    "FILE_DOWNLOAD_INIT requires 'groupId' and 'filePath'."));
        }

        long offset = 0L;
        if (payload != null && payload.has("offset") && !payload.get("offset").isNull()) {
            Long parsedOffset = readNonNegativeLongField(payload, "offset");
            if (parsedOffset == null) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId,
                        "FILE_DOWNLOAD_INIT",
                        "INVALID_OFFSET",
                        "Download 'offset' must be a non-negative integer."));
            }
            offset = parsedOffset;
        }

        Optional<Envelope> denied =
                rbacGuard.requireGroupMember(session, groupStore, reqId, "FILE_DOWNLOAD_INIT", groupId);
        if (denied.isPresent()) {
            return RouteResult.replyOnly(denied.get());
        }

        try {
            DownloadStreamer.PreparedDownload prep =
                    downloadStreamer.prepareDownload(session.connId(), groupId, filePath, offset);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("transferId", prep.transferId().toString());
            resp.put("fileSize", prep.fileSize());
            resp.put("sha256", prep.sha256());
            resp.put("offset", prep.offset());

            return new RouteResult(
                    Envelope.ok(reqId, "FILE_DOWNLOAD_INIT", resp),
                    List.of(),
                    s -> downloadStreamer.streamChunks(prep, s),
                    prep);
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, "FILE_DOWNLOAD_INIT", e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleAdminRename(
            ClientSession session,
            String reqId,
            String cmd,
            JsonNode payload,
            boolean isDir,
            String eventName) {
        String pathField = isDir ? "path" : "filePath";
        Long groupId = readPositiveLongField(payload, "groupId");
        String targetPath = readTextField(payload, pathField);
        String newName = readTextField(payload, "newName");
        if (groupId == null || targetPath == null || newName == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, cmd, "BAD_REQUEST", cmd + " requires 'groupId', '" + pathField + "', and 'newName'."));
        }

        Optional<Envelope> denied = rbacGuard.requireGroupAdmin(session, groupStore, reqId, cmd, groupId);
        if (denied.isPresent()) {
            return RouteResult.replyOnly(denied.get());
        }

        Optional<GroupLockManager.LockLease> writeLock = lockManager.tryWriteLock(groupId);
        if (writeLock.isEmpty()) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, cmd, "LOCK_CONFLICT", "Group is busy with another active operation."));
        }

        try (GroupLockManager.LockLease ignored = writeLock.get()) {
            FileMetadataStore.RenameResult res = isDir
                    ? fileMetadataStore.renameDirectory(groupId, targetPath, newName)
                    : fileMetadataStore.renameFile(groupId, targetPath, newName);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("oldPath", res.oldPath());
            resp.put("newPath", res.newPath());
            resp.put("modified", res.modifiedAt());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", groupId);
            eventPayload.put("oldPath", res.oldPath());
            eventPayload.put("newPath", res.newPath());
            eventPayload.put("byUser", session.username());

            Envelope push = Envelope.event(eventName, eventPayload);
            return new RouteResult(Envelope.ok(reqId, cmd, resp), broadcastToOtherMembers(groupId, session.userId(), push));
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, cmd, e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleFileDelete(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        String filePath = readTextField(payload, "filePath");
        if (groupId == null || filePath == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "FILE_DELETE", "BAD_REQUEST", "FILE_DELETE requires 'groupId' and 'filePath'."));
        }

        Optional<Envelope> denied = rbacGuard.requireGroupAdmin(session, groupStore, reqId, "FILE_DELETE", groupId);
        if (denied.isPresent()) {
            return RouteResult.replyOnly(denied.get());
        }

        Optional<GroupLockManager.LockLease> writeLock = lockManager.tryWriteLock(groupId);
        if (writeLock.isEmpty()) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "FILE_DELETE", "LOCK_CONFLICT", "Group is busy with another active operation."));
        }

        try (GroupLockManager.LockLease ignored = writeLock.get()) {
            FileMetadataStore.DeleteResult res = fileMetadataStore.deleteFile(groupId, filePath);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("path", res.deletedPath());
            resp.put("deleted", true);

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", groupId);
            eventPayload.put("path", res.deletedPath());
            eventPayload.put("byUser", session.username());

            Envelope push = Envelope.event("GROUP_FILE_DELETED", eventPayload);
            return new RouteResult(
                    Envelope.ok(reqId, "FILE_DELETE", resp),
                    broadcastToOtherMembers(groupId, session.userId(), push));
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, "FILE_DELETE", e.errorCode(), e.getMessage()));
        }
    }

    private RouteResult handleDirDelete(ClientSession session, String reqId, JsonNode payload) {
        Long groupId = readPositiveLongField(payload, "groupId");
        String path = readTextField(payload, "path");
        if (groupId == null || path == null) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "DIR_DELETE", "BAD_REQUEST", "DIR_DELETE requires 'groupId' and 'path'."));
        }

        boolean recursive = false;
        if (payload != null && payload.has("recursive") && !payload.get("recursive").isNull()) {
            if (!payload.get("recursive").isBoolean()) {
                return RouteResult.replyOnly(Envelope.error(
                        reqId, "DIR_DELETE", "BAD_REQUEST", "'recursive' must be a boolean."));
            }
            recursive = payload.get("recursive").asBoolean();
        }

        Optional<Envelope> denied = rbacGuard.requireGroupAdmin(session, groupStore, reqId, "DIR_DELETE", groupId);
        if (denied.isPresent()) {
            return RouteResult.replyOnly(denied.get());
        }

        Optional<GroupLockManager.LockLease> writeLock = lockManager.tryWriteLock(groupId);
        if (writeLock.isEmpty()) {
            return RouteResult.replyOnly(Envelope.error(
                    reqId, "DIR_DELETE", "LOCK_CONFLICT", "Group is busy with another active operation."));
        }

        try (GroupLockManager.LockLease ignored = writeLock.get()) {
            FileMetadataStore.DeleteResult res = fileMetadataStore.deleteDirectory(groupId, path, recursive);

            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", groupId);
            resp.put("path", res.deletedPath());
            resp.put("deleted", true);
            resp.put("removedEntries", res.removedEntries());

            ObjectNode eventPayload = JsonCodec.newObject();
            eventPayload.put("groupId", groupId);
            eventPayload.put("path", res.deletedPath());
            eventPayload.put("recursive", recursive);
            eventPayload.put("byUser", session.username());

            Envelope push = Envelope.event("GROUP_DIR_DELETED", eventPayload);
            return new RouteResult(
                    Envelope.ok(reqId, "DIR_DELETE", resp),
                    broadcastToOtherMembers(groupId, session.userId(), push));
        } catch (FileMetadataStore.FileStoreException e) {
            return RouteResult.replyOnly(Envelope.error(reqId, "DIR_DELETE", e.errorCode(), e.getMessage()));
        }
    }

    private List<OutboundEvent> broadcastToOtherMembers(long groupId, long actorUserId, Envelope event) {
        List<Long> memberIds = groupStore.listMemberUserIds(groupId);
        List<OutboundEvent> events = new ArrayList<>();
        for (Long memberId : memberIds) {
            if (memberId != actorUserId) {
                events.add(new OutboundEvent(memberId, event));
            }
        }
        return events;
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

    private static String safeCmd(Envelope env) {
        return (env.cmd() != null && !env.cmd().isBlank()) ? env.cmd() : "UNKNOWN";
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
                postTask.run(session);
            }
        }

        @Override
        public void close() {
            if (resource != null) {
                try {
                    resource.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
