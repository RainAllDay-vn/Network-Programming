package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.tui.ClientState;
import com.fileshare.client.transfer.TransferManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Headless controller for the Swing GUI. Owns the {@link ServerConnection},
 * {@link ClientState} and all protocol operations, mirroring the command
 * behavior of the console TUI (ClientTui) so both front-ends stay in parity.
 *
 * <p>All network and file I/O runs on a single background executor; UI listeners
 * are invoked from background threads and must be marshalled onto the EDT by
 * the view (e.g. via {@code SwingUtilities.invokeLater}).
 */
public final class ClientController implements AutoCloseable {

    private static final int DEFAULT_SYNC_LIMIT = 100;

    /** Callbacks for the view; always called off the EDT. */
    public interface UiListener {
        default void onNotification(String eventName, String message) {
        }

        default void onDisconnected(String reason) {
        }

        default void onCachesChanged() {
        }
    }

        /** Result of a successful {@code connect}: negotiated server limits. */
    public record ConnectInfo(String host, int port, long maxUploadBytes) {
    }

    /** Result of a successful {@code login} including silently synced events. */
    public record LoginInfo(long userId, String username, String fullName, int syncedEvents) {
    }

    /** Result of a directory listing for the active group. */
    public record DirListing(long groupId, String path, java.util.List<ClientState.CachedDirEntry> entries) {
    }

    private record Endpoint(String host, int port) {
    }

    private final ServerConnection connection;
    private final ClientState clientState;
    private final TransferManager transferManager = new TransferManager();
    private final ExecutorService executor;
    /**
     * Runs {@code abortDownload} off the main controller executor: the download itself
     * blocks that thread in {@code pollChunk}, so a queued abort could never run until
     * the transfer it is meant to cancel had already finished.
     */
    private final ExecutorService abortExecutor;
    private volatile UiListener uiListener = new UiListener() {
    };
    private volatile UUID lastDownloadTransferId;
    private Endpoint lastConnectedEndpoint;

    public ClientController() {
        this(new ServerConnection());
    }

    ClientController(ServerConnection connection) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.clientState = new ClientState();
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "client-gui-controller");
            t.setDaemon(true);
            return t;
        });
        this.abortExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "client-gui-abort");
            t.setDaemon(true);
            return t;
        });

        this.connection.setEventListener(env ->
                processIncomingEvent(env.eventId(), env.event(), env.payload(), false));
        this.connection.setDisconnectListener(reason -> {
            clientState.clear();
            uiListener.onDisconnected(reason);
        });
    }

    public ServerConnection connection() {
        return connection;
    }

    public ClientState clientState() {
        return clientState;
    }

    public void setUiListener(UiListener listener) {
        this.uiListener = Objects.requireNonNull(listener, "listener");
    }

    public CompletableFuture<ConnectInfo> connect(String host, int port) {
        return supply(() -> {
            connection.connect(host, port);
            Endpoint current = new Endpoint(host.trim().toLowerCase(Locale.ROOT), port);
            if (lastConnectedEndpoint != null && !lastConnectedEndpoint.equals(current)) {
                clientState.resetSyncWatermarks();
            }
            lastConnectedEndpoint = current;
            clientState.setMaxUploadBytes(connection.maxUploadBytes());
            return new ConnectInfo(connection.host(), connection.port(), connection.maxUploadBytes());
        });
    }

    public CompletableFuture<Void> disconnect() {
        return run(() -> connection.disconnect());
    }

    public CompletableFuture<Envelope> register(String username, char[] password, String fullName) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("username", username.trim());
            payload.put("password", charsToString(password));
            payload.put("fullName", fullName.trim());
            return connection.sendRequest("AUTH_REGISTER", payload);
        });
    }

    public CompletableFuture<LoginInfo> login(String username, char[] password) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("username", username.trim());
            payload.put("password", charsToString(password));

            Envelope response = connection.sendRequest("AUTH_LOGIN", payload);
            if (!response.isOk()) {
                throw new IOException("AUTH_LOGIN failed [" + response.error().code() + "]: "
                        + response.error().message());
            }
            JsonNode p = response.payload();
            long userId = p.path("userId").asLong(-1L);
            String respUser = p.path("username").asText(username.trim());
            String respFullName = p.path("fullName").asText("");
            clientState.setUser(userId, respUser, respFullName);
            connection.setAuthenticated(true);
            int synced = syncEvents(clientState.lastEventId(), DEFAULT_SYNC_LIMIT);
            return new LoginInfo(userId, respUser, respFullName, synced);
        });
    }

    public CompletableFuture<Envelope> logout() {
        return supply(() -> {
            Envelope response = connection.sendRequest("AUTH_LOGOUT", JsonCodec.newObject());
            if (response.isOk()) {
                clientState.clear();
                connection.setAuthenticated(false);
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> changePassword(char[] oldPassword, char[] newPassword) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("oldPassword", charsToString(oldPassword));
            payload.put("newPassword", charsToString(newPassword));
            return connection.sendRequest("AUTH_CHANGE_PASSWORD", payload);
        });
    }

    public CompletableFuture<Envelope> ping() {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("timestamp", System.currentTimeMillis());
            return connection.sendRequest("HEARTBEAT_PING", payload);
        });
    }

    // ------------------------------------------------------------------
    // Groups & membership (TUI parity: 8-21, 36-40)
    // ------------------------------------------------------------------

    public CompletableFuture<java.util.List<ClientState.CachedGroup>> listGroups(String filter) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("filter", filter != null ? filter.toUpperCase(Locale.ROOT) : "ALL");
            Envelope response = connection.sendRequest("GROUP_LIST", payload);
            if (response.isOk() && response.payload() != null) {
                JsonNode groups = response.payload().path("groups");
                cacheGroupsFromPayload(groups);
                uiListener.onCachesChanged();
                java.util.List<ClientState.CachedGroup> list =
                        new java.util.ArrayList<>(groups.size());
                for (JsonNode g : groups) {
                    list.add(new ClientState.CachedGroup(
                            g.path("groupId").asLong(),
                            g.path("groupName").asText(),
                            g.path("description").asText(""),
                            g.path("role").asText(""),
                            g.path("adminUsername").asText("")));
                }
                return list;
            }
            throw errorFrom(response, "GROUP_LIST");
        });
    }

    public CompletableFuture<Envelope> createGroup(String groupName, String description) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupName", groupName.trim());
            payload.put("description", description != null ? description.trim() : "");
            return connection.sendRequest("GROUP_CREATE", payload);
        });
    }

    public CompletableFuture<Envelope> updateGroup(long groupId, String groupName, String description) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            if (groupName != null) {
                payload.put("groupName", groupName.trim());
            }
            if (description != null) {
                payload.put("description", description.trim());
            }
            Envelope response = connection.sendRequest("GROUP_UPDATE", payload);
            if (response.isOk()) {
                clientState.invalidateGroupCache();
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> deleteGroup(long groupId) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            Envelope response = connection.sendRequest("GROUP_DELETE", payload);
            if (response.isOk()) {
                clientState.applyGroupDelete(groupId);
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> requestJoin(long groupId, String message) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            payload.put("message", message != null ? message.trim() : "");
            return connection.sendRequest("GROUP_JOIN_REQ", payload);
        });
    }

    public CompletableFuture<Envelope> myJoinRequests(String status) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            if (GuiEventFormatter.isNotBlank(status)) {
                payload.put("status", status.trim().toUpperCase(Locale.ROOT));
            }
            return connection.sendRequest("GROUP_JOIN_MINE", payload);
        });
    }

    public CompletableFuture<Envelope> cancelJoinRequest(long joinRequestId) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("joinRequestId", joinRequestId);
            return connection.sendRequest("GROUP_JOIN_CANCEL", payload);
        });
    }

    public CompletableFuture<Envelope> pendingJoinRequests(long groupId, String status) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            if (GuiEventFormatter.isNotBlank(status)) {
                payload.put("status", status.trim().toUpperCase(Locale.ROOT));
            }
            return connection.sendRequest("GROUP_JOIN_LIST", payload);
        });
    }

    public CompletableFuture<Envelope> reviewJoinRequest(long joinRequestId, String decision) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("joinRequestId", joinRequestId);
            payload.put("decision", decision.trim().toUpperCase(Locale.ROOT));
            return connection.sendRequest("GROUP_JOIN_REVIEW", payload);
        });
    }

    public CompletableFuture<Envelope> groupMembers(long groupId) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            return connection.sendRequest("GROUP_MEMBERS", payload);
        });
    }

    public CompletableFuture<Envelope> leaveGroup(long groupId) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            Envelope response = connection.sendRequest("GROUP_LEAVE", payload);
            if (response.isOk() && Long.valueOf(groupId).equals(clientState.activeGroupId())) {
                clientState.clearWorkspace();
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> kickMember(long groupId, long targetUserId) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            payload.put("targetUserId", targetUserId);
            return connection.sendRequest("GROUP_KICK", payload);
        });
    }

    public CompletableFuture<Envelope> transferAdmin(long groupId, long targetUserId) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            payload.put("targetUserId", targetUserId);
            Envelope response = connection.sendRequest("GROUP_TRANSFER_ADMIN", payload);
            if (response.isOk()) {
                clientState.invalidateGroupCache();
            }
            return response;
        });
    }

    public CompletableFuture<DirListing> useGroup(long groupId) {
        return supply(() -> {
            Envelope response = requestDirList(groupId, "/");
            if (!response.isOk()) {
                throw errorFrom(response, "DIR_LIST");
            }
            clientState.setActiveGroup(groupId);
            return dirListingFrom(groupId, "/", response.payload());
        });
    }

    // ------------------------------------------------------------------
    // Invites (TUI parity: 36-40)
    // ------------------------------------------------------------------

    public CompletableFuture<Envelope> inviteUser(long groupId, String username, String message) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            payload.put("username", username.trim());
            payload.put("message", message != null ? message.trim() : "");
            return connection.sendRequest("GROUP_INVITE", payload);
        });
    }

    public CompletableFuture<Envelope> myInvites(String status) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            if (GuiEventFormatter.isNotBlank(status)) {
                payload.put("status", status.trim().toUpperCase(Locale.ROOT));
            }
            return connection.sendRequest("GROUP_INVITE_MINE", payload);
        });
    }

    public CompletableFuture<Envelope> respondInvite(long inviteId, String decision) {
        return supply(() -> {
            String normalized = decision.trim().toUpperCase(Locale.ROOT);
            ObjectNode payload = JsonCodec.newObject();
            payload.put("inviteId", inviteId);
            payload.put("decision", normalized);
            Envelope response = connection.sendRequest("GROUP_INVITE_RESPOND", payload);
            if (response.isOk() && "ACCEPT".equals(normalized)) {
                clientState.invalidateGroupCache();
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> cancelInvite(long inviteId) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("inviteId", inviteId);
            return connection.sendRequest("GROUP_INVITE_CANCEL", payload);
        });
    }

    public CompletableFuture<Envelope> groupInvites(long groupId, String status) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", groupId);
            if (GuiEventFormatter.isNotBlank(status)) {
                payload.put("status", status.trim().toUpperCase(Locale.ROOT));
            }
            return connection.sendRequest("GROUP_INVITE_LIST", payload);
        });
    }

    // ------------------------------------------------------------------
    // Files & transfers (TUI parity: 22-32, 35, 28, 29)
    // ------------------------------------------------------------------

    /**
     * Resolves a raw user-typed path against the current directory, exactly like
     * the TUI's {@code resolveClientPath}.
     */
    public String resolvePath(String input, boolean collapseDotDot) {
        return GuiPaths.resolve(clientState.currentDirPath(), input, collapseDotDot);
    }

    public CompletableFuture<DirListing> listDirectory(String rawPath) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            String targetPath = resolvePath(rawPath, false);
            Envelope response = requestDirList(activeGroup, targetPath);
            if (!response.isOk()) {
                throw errorFrom(response, "DIR_LIST");
            }
            DirListing listing = dirListingFrom(activeGroup, targetPath, response.payload());
            clientState.updateCachedDirectory(listing.groupId(), listing.path(), listing.entries());
            uiListener.onCachesChanged();
            return listing;
        });
    }

    public CompletableFuture<DirListing> changeDirectory(String rawPath) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            String targetPath = resolvePath(rawPath, true);
            Envelope response = requestDirList(activeGroup, targetPath);
            if (!response.isOk()) {
                throw errorFrom(response, "DIR_LIST");
            }
            DirListing listing = dirListingFrom(activeGroup, targetPath, response.payload());
            clientState.updateCachedDirectory(listing.groupId(), listing.path(), listing.entries());
            clientState.setCurrentDirPath(listing.path());
            uiListener.onCachesChanged();
            return listing;
        });
    }

    public CompletableFuture<Envelope> createDirectory(String rawPath, boolean createParents) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", activeGroup);
            payload.put("path", resolvePath(rawPath, false));
            if (createParents) {
                payload.put("createParents", true);
            }
            return connection.sendRequest("DIR_CREATE", payload);
        });
    }

    public CompletableFuture<Envelope> entryInfo(String rawPath) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", activeGroup);
            payload.put("path", resolvePath(rawPath, false));
            return connection.sendRequest("ENTRY_INFO", payload);
        });
    }

    public CompletableFuture<Envelope> search(String query, Long groupId, String type, String author) {
        return supply(() -> {
            ObjectNode payload = JsonCodec.newObject();
            if (groupId != null) {
                payload.put("groupId", groupId);
            }
            if (GuiEventFormatter.isNotBlank(query)) {
                payload.put("query", query.trim());
            }
            if (GuiEventFormatter.isNotBlank(type)) {
                payload.put("type", type.trim().toUpperCase(Locale.ROOT));
            }
            if (GuiEventFormatter.isNotBlank(author)) {
                payload.put("author", author.trim());
            }
            return connection.sendRequest("FILE_SEARCH", payload);
        });
    }

    public CompletableFuture<TransferManager.UploadResult> uploadFile(
            java.nio.file.Path localFile, String rawRemotePath, boolean overwrite,
            TransferManager.ProgressListener progressListener) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            String remotePath = rawRemotePath == null || rawRemotePath.isBlank()
                    ? resolvePath(localFile.getFileName().toString(), false)
                    : resolvePath(rawRemotePath, false);
            return transferManager.uploadFile(
                    connection, activeGroup, localFile, remotePath, overwrite, progressListener);
        });
    }

    public CompletableFuture<TransferManager.DownloadResult> downloadFile(
            String rawRemotePath, java.nio.file.Path localDest,
            TransferManager.ProgressListener progressListener) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            String remotePath = resolvePath(rawRemotePath, false);
            return transferManager.downloadFile(
                    connection, activeGroup, remotePath, localDest, true, progressListener,
                    transferId -> this.lastDownloadTransferId = transferId);
        });
    }

    /**
     * Transfer id of the most recent download attempt, so the GUI abort action can
     * target it without manual input (TUI parity for {@code dabort}).
     */
    public UUID lastDownloadTransferId() {
        return lastDownloadTransferId;
    }

    public CompletableFuture<Envelope> abortDownload(java.util.UUID transferId) {
        return supplyOn(abortExecutor, () -> transferManager.abortDownload(connection, transferId));
    }

    public CompletableFuture<Envelope> renameEntry(String rawPath, String newName) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            String resolved = resolvePath(rawPath, false);
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", activeGroup);
            payload.put("path", resolved);
            payload.put("newName", newName.trim());
            Envelope response = connection.sendRequest("ENTRY_RENAME", payload);
            if (response.isOk() && response.payload() != null) {
                clientState.applyEntryMove(activeGroup,
                        response.payload().path("oldPath").asText(""),
                        response.payload().path("newPath").asText(""));
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> moveEntry(String rawPath, String rawDestPath) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            String resolvedSrc = resolvePath(rawPath, false);
            String resolvedDest = resolvePath(rawDestPath, false);
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", activeGroup);
            payload.put("path", resolvedSrc);
            payload.put("destPath", resolvedDest);
            Envelope response = connection.sendRequest("ENTRY_MOVE", payload);
            if (response.isOk() && response.payload() != null) {
                clientState.applyEntryMove(activeGroup,
                        response.payload().path("oldPath").asText(resolvedSrc),
                        response.payload().path("newPath").asText(resolvedDest));
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> copyEntry(String rawPath, String rawDestPath) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", activeGroup);
            payload.put("path", resolvePath(rawPath, false));
            payload.put("destPath", resolvePath(rawDestPath, false));
            Envelope response = connection.sendRequest("ENTRY_COPY", payload);
            if (response.isOk()) {
                clientState.invalidateDirectoryCache(activeGroup);
            }
            return response;
        });
    }

    public CompletableFuture<Envelope> deleteEntry(String rawPath, boolean recursive) {
        return supply(() -> {
            Long activeGroup = clientState.activeGroupId();
            if (activeGroup == null) {
                throw new IOException("No active group selected. Use a group first.");
            }
            String resolved = resolvePath(rawPath, false);
            ObjectNode payload = JsonCodec.newObject();
            payload.put("groupId", activeGroup);
            payload.put("path", resolved);
            payload.put("recursive", recursive);
            Envelope response = connection.sendRequest("ENTRY_DELETE", payload);
            if (response.isOk()) {
                clientState.applyEntryDelete(activeGroup, resolved);
            }
            return response;
        });
    }

    // ------------------------------------------------------------------
    // Event sync (TUI parity: 33)
    // ------------------------------------------------------------------

    public CompletableFuture<Integer> syncNow() {
        return syncFrom(clientState.lastEventId(), DEFAULT_SYNC_LIMIT);
    }

    public CompletableFuture<Integer> syncFrom(long afterEventId, int limit) {
        return supply(() -> syncEvents(afterEventId, limit));
    }

    @Override
    public void close() {
        executor.shutdownNow();
        abortExecutor.shutdownNow();
        connection.close();
    }

    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    private <T> CompletableFuture<T> supply(ThrowingSupplier<T> body) {
        return supplyOn(executor, body);
    }

    private <T> CompletableFuture<T> supplyOn(ExecutorService pool, ThrowingSupplier<T> body) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            pool.execute(() -> {
                try {
                    future.complete(body.get());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    private CompletableFuture<Void> run(ThrowingRunnable body) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            executor.execute(() -> {
                try {
                    body.run();
                    future.complete(null);
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (RejectedExecutionException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static String charsToString(char[] chars) {
        String value = new String(chars);
        java.util.Arrays.fill(chars, '\0');
        return value;
    }

    private Envelope requestDirList(long groupId, String dirPath) throws IOException {
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        payload.put("path", dirPath);
        return connection.sendRequest("DIR_LIST", payload);
    }

    private static DirListing dirListingFrom(long groupId, String requestedPath, JsonNode payload) {
        JsonNode entries = payload.path("entries");
        String canonical = payload.path("path").asText(requestedPath);
        java.util.List<ClientState.CachedDirEntry> list = new java.util.ArrayList<>(entries.size());
        for (JsonNode e : entries) {
            list.add(new ClientState.CachedDirEntry(
                    e.path("name").asText(),
                    e.path("isDir").asBoolean(),
                    e.path("size").asLong(),
                    e.path("modifiedAt").asLong(),
                    e.path("author").asText("")));
        }
        return new DirListing(groupId, canonical, list);
    }

    private static IOException errorFrom(Envelope response, String cmd) {
        String code = response.error() != null ? response.error().code() : "UNKNOWN";
        String message = response.error() != null ? response.error().message() : "no error details";
        return new IOException(cmd + " failed [" + code + "]: " + message);
    }

    private int syncEvents(long afterEventId, int limit) throws IOException {
        long cursor = afterEventId;
        int totalApplied = 0;
        while (true) {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("afterEventId", cursor);
            payload.put("limit", limit);

            Envelope response = connection.sendRequest("EVENT_SYNC", payload);
            if (response == null || !response.isOk() || response.payload() == null) {
                return totalApplied;
            }
            JsonNode respPayload = response.payload();
            JsonNode events = respPayload.path("events");
            if (events.isArray()) {
                for (JsonNode ev : events) {
                    long evId = ev.path("eventId").asLong(0L);
                    String evName = ev.path("event").asText("");
                    JsonNode evPayload = ev.path("payload");
                    processIncomingEvent(evId > 0L ? evId : null, evName, evPayload, true);
                    totalApplied++;
                }
            }
            long latestEventId = respPayload.path("latestEventId").asLong(cursor);
            clientState.advanceSyncWatermark(latestEventId);

            boolean hasMore = respPayload.path("hasMore").asBoolean(false);
            if (!hasMore || latestEventId <= cursor) {
                break;
            }
            cursor = latestEventId;
        }
        return totalApplied;
    }

    private void processIncomingEvent(Long eventId, String eventName, JsonNode p, boolean fromSync) {
        if (eventName == null || eventName.isBlank()) {
            return;
        }
        if (!clientState.markEventSeen(eventId)) {
            return;
        }
        JsonNode payload = p != null ? p : JsonCodec.newObject();
        applyEventSideEffects(eventName, payload, fromSync);

        String formatted = GuiEventFormatter.format(eventName, payload);
        clientState.recordNotification(eventName, formatted);
        uiListener.onNotification(eventName, formatted);
    }

    private void applyEventSideEffects(String eventName, JsonNode payload, boolean fromSync) {
        switch (eventName) {
            case "JOIN_ACCEPTED", "INVITE_ACCEPTED", "GROUP_ADMIN_TRANSFERRED", "GROUP_UPDATED" -> {
                clientState.invalidateGroupCache();
                if (!fromSync) {
                    scheduleGroupCacheRefresh();
                }
            }
            case "JOIN_REJECTED" -> clientState.invalidateGroupCache();
            case "GROUP_MEMBER_REMOVED" -> {
                long gid = payload.path("groupId").asLong();
                long kickedUid = payload.path("userId").asLong(-1L);
                if (Objects.equals(clientState.userId(), kickedUid)) {
                    clientState.invalidateGroupCache();
                    if (Objects.equals(clientState.activeGroupId(), gid)) {
                        clientState.clearWorkspace();
                    }
                    uiListener.onCachesChanged();
                }
            }
            case "GROUP_DELETED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.applyGroupDelete(gid);
                uiListener.onCachesChanged();
                if (!fromSync) {
                    scheduleGroupCacheRefresh();
                }
            }
            case "GROUP_DIR_CREATED", "GROUP_FILE_ADDED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
            }
            case "GROUP_ENTRY_RENAMED", "GROUP_ENTRY_MOVED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.applyEntryMove(gid,
                        payload.path("oldPath").asText(),
                        payload.path("newPath").asText());
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
            }
            case "GROUP_ENTRY_DELETED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.applyEntryDelete(gid, payload.path("path").asText());
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
            }
            case "GROUP_ENTRY_COPIED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
            }
            default -> {
            }
        }
    }

    private void scheduleGroupCacheRefresh() {
        if (!connection.isConnected() || !clientState.isAuthenticated() || executor.isShutdown()) {
            return;
        }
        executor.execute(() -> {
            if (!connection.isConnected() || !clientState.isAuthenticated()) {
                return;
            }
            try {
                ObjectNode payload = JsonCodec.newObject();
                payload.put("filter", "ALL");
                Envelope response = connection.sendRequest("GROUP_LIST", payload);
                if (response != null && response.isOk() && response.payload() != null) {
                    cacheGroupsFromPayload(response.payload().path("groups"));
                    uiListener.onCachesChanged();
                }
            } catch (IOException ignored) {
            }
        });
    }

    private void scheduleActiveDirectoryRefresh(long eventGroupId) {
        Long activeGroup = clientState.activeGroupId();
        if (activeGroup == null || activeGroup != eventGroupId
                || !connection.isConnected() || !clientState.isAuthenticated()
                || executor.isShutdown()) {
            return;
        }
        executor.execute(() -> {
            Long currentGroup = clientState.activeGroupId();
            if (currentGroup == null || currentGroup != eventGroupId
                    || !connection.isConnected() || !clientState.isAuthenticated()) {
                return;
            }
            String targetDir = clientState.currentDirPath();
            try {
                ObjectNode payload = JsonCodec.newObject();
                payload.put("groupId", currentGroup);
                payload.put("path", targetDir);
                Envelope response = connection.sendRequest("DIR_LIST", payload);
                if (response != null && response.isOk() && response.payload() != null) {
                    String canonical = response.payload().path("path").asText(targetDir);
                    cacheDirectoryFromPayload(currentGroup, canonical, response.payload().path("entries"));
                    uiListener.onCachesChanged();
                } else if (response != null && response.error() != null
                        && "NOT_FOUND".equals(response.error().code())) {
                    clientState.setCurrentDirPath("/");
                    uiListener.onCachesChanged();
                }
            } catch (IOException ignored) {
            }
        });
    }

    private void cacheGroupsFromPayload(JsonNode groups) {
        if (groups == null || !groups.isArray()) {
            return;
        }
        java.util.List<ClientState.CachedGroup> list = new java.util.ArrayList<>(groups.size());
        for (JsonNode g : groups) {
            list.add(new ClientState.CachedGroup(
                    g.path("groupId").asLong(),
                    g.path("groupName").asText(),
                    g.path("description").asText(""),
                    g.path("role").asText(""),
                    g.path("adminUsername").asText("")));
        }
        clientState.updateCachedGroups(list);
    }

    private void cacheDirectoryFromPayload(long groupId, String dirPath, JsonNode entries) {
        if (entries == null || !entries.isArray()) {
            return;
        }
        java.util.List<ClientState.CachedDirEntry> list = new java.util.ArrayList<>(entries.size());
        for (JsonNode e : entries) {
            list.add(new ClientState.CachedDirEntry(
                    e.path("name").asText(),
                    e.path("isDir").asBoolean(),
                    e.path("size").asLong(),
                    e.path("modifiedAt").asLong(),
                    e.path("author").asText("")));
        }
        clientState.updateCachedDirectory(groupId, dirPath, list);
    }
}
