package com.fileshare.client.tui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.ConnectionState;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;
import com.fileshare.client.transfer.TransferManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Interactive console TUI for the File Sharing Client (Protocol v2).
 *
 * <p>Synchronizes terminal rendering on {@link WireLogger#CONSOLE_LOCK} so mandatory
 * TX/RX wire traces and unsolicited push events print cleanly alongside prompts.
 */
public final class ClientTui {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());
    private static final int DEFAULT_SYNC_LIMIT = 100;

    private final ServerConnection connection;
    private final ClientState clientState;
    private final TransferManager transferManager;
    private final String defaultHost;
    private final int defaultPort;
    private final BufferedReader reader;
    private final ExecutorService refreshExecutor;
    private final ExecutorService downloadExecutor;
    private volatile boolean awaitingCommandPrompt = false;
    private Endpoint lastConnectedEndpoint;

    public ClientTui(ServerConnection connection, String defaultHost, int defaultPort) {
        this(
                connection,
                defaultHost,
                defaultPort,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
    }

    public ClientTui(
            ServerConnection connection,
            String defaultHost,
            int defaultPort,
            BufferedReader reader) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.clientState = new ClientState();
        this.transferManager = new TransferManager();
        this.defaultHost = Objects.requireNonNull(defaultHost, "defaultHost");
        this.defaultPort = defaultPort;
        this.reader = Objects.requireNonNull(reader, "reader");
        this.refreshExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "client-cache-refresh");
            t.setDaemon(true);
            return t;
        });
        this.downloadExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "client-async-download");
            t.setDaemon(true);
            return t;
        });

        this.connection.setEventListener(this::handleServerEvent);
        this.connection.setDisconnectListener(reason -> {
            clientState.clear();
            printAsyncLine("[CLIENT] Disconnected from server (" + reason + ")");
        });
    }

    public ClientState clientState() {
        return clientState;
    }

    public void run() throws IOException {
        printBanner();
        printMenu();

        try {
            while (true) {
                printStatusPrompt();
                awaitingCommandPrompt = true;
                String line = reader.readLine();
                awaitingCommandPrompt = false;
                if (line == null) {
                    break;
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }

                String[] parts = trimmed.split("\\s+");
                String action = parts[0].toLowerCase();

                switch (action) {
                    case "1", "connect" -> handleConnect(parts);
                    case "2", "register" -> handleRegister(parts);
                    case "3", "login" -> handleLogin(parts);
                    case "4", "logout" -> handleLogout();
                    case "5", "passwd" -> handleChangePassword(parts);
                    case "6", "ping" -> handlePing();
                    case "7", "disconnect" -> handleDisconnect();
                    case "8", "groups" -> handleGroupList(parts);
                    case "9", "gcreate" -> handleGroupCreate(parts);
                    case "10", "gupdate" -> handleGroupUpdate(parts);
                    case "11", "gdelete" -> handleGroupDelete(parts);
                    case "12", "gjoin" -> handleGroupJoinReq(parts);
                    case "13", "myrequests" -> handleGroupJoinMine(parts);
                    case "14", "jcancel" -> handleGroupJoinCancel(parts);
                    case "15", "gpending" -> handleGroupPending(parts);
                    case "16", "greview" -> handleGroupReview(parts);
                    case "17", "gmembers" -> handleGroupMembers(parts);
                    case "18", "gleave" -> handleGroupLeave(parts);
                    case "19", "kick" -> handleGroupKick(parts);
                    case "20", "transferadmin" -> handleGroupTransferAdmin(parts);
                    case "21", "use" -> handleUseGroup(parts);
                    case "22", "ls" -> handleDirList(parts);
                    case "23", "cd" -> handleChangeDir(parts);
                    case "24", "mkdir" -> handleDirCreate(parts);
                    case "25", "info" -> handleEntryInfo(parts);
                    case "26", "search" -> handleFileSearch(parts);
                    case "27", "upload" -> handleUpload(parts);
                    case "28", "download" -> handleDownload(parts);
                    case "29", "dabort" -> handleDownloadAbort(parts);
                    case "30", "rename" -> handleEntryRename(parts);
                    case "31", "mv" -> handleEntryMove(parts);
                    case "32", "del" -> handleEntryDelete(parts);
                    case "33", "sync" -> handleSync(parts);
                    case "34", "events", "notif" -> handleEvents();
                    case "help", "h", "?" -> printMenu();
                    case "0", "quit", "exit", "q" -> {
                        if (connection.isConnected()) {
                            connection.disconnect();
                        }
                        printLine("[CLIENT] Bye.");
                        return;
                    }
                    default -> printLine("[CLIENT] Unknown option '" + trimmed + "'. Type 'help' for menu.");
                }
            }
        } finally {
            awaitingCommandPrompt = false;
            refreshExecutor.shutdownNow();
            downloadExecutor.shutdownNow();
        }
    }

    private void handleServerEvent(Envelope env) {
        processIncomingEvent(env.eventId(), env.event(), env.payload(), false);
    }

    private void processIncomingEvent(Long eventId, String eventName, JsonNode p, boolean fromSync) {
        if (eventName == null || eventName.isBlank()) {
            return;
        }
        if (!clientState.markEventSeen(eventId)) {
            return;
        }
        JsonNode payload = p != null ? p : JsonCodec.newObject();

        String formatted = switch (eventName) {
            case "JOIN_REQUESTED" -> String.format(
                    "[NOTIFICATION] New join request #%d for group #%d (%s) from %s: \"%s\"",
                    payload.path("joinRequestId").asLong(),
                    payload.path("groupId").asLong(),
                    payload.path("groupName").asText(),
                    payload.path("applicantUsername").asText(),
                    payload.path("message").asText(""));
            case "JOIN_CANCELLED" -> String.format(
                    "[NOTIFICATION] Join request #%d for group #%d (%s) was cancelled by %s.",
                    payload.path("joinRequestId").asLong(),
                    payload.path("groupId").asLong(),
                    payload.path("groupName").asText(),
                    payload.path("applicantUsername").asText());
            case "JOIN_ACCEPTED" -> {
                clientState.invalidateGroupCache();
                if (!fromSync) {
                    scheduleGroupCacheRefresh();
                }
                yield String.format(
                        "[NOTIFICATION] Your join request #%d for group #%d (%s) was ACCEPTED!",
                        payload.path("joinRequestId").asLong(),
                        payload.path("groupId").asLong(),
                        payload.path("groupName").asText());
            }
            case "JOIN_REJECTED" -> {
                clientState.invalidateGroupCache();
                yield String.format(
                        "[NOTIFICATION] Your join request #%d for group #%d (%s) was REJECTED.",
                        payload.path("joinRequestId").asLong(),
                        payload.path("groupId").asLong(),
                        payload.path("groupName").asText());
            }
            case "GROUP_MEMBER_JOINED" -> String.format(
                    "[NOTIFICATION] User %s joined group #%d (%s) (approved by %s).",
                    payload.path("username").asText(),
                    payload.path("groupId").asLong(),
                    payload.path("groupName").asText(),
                    payload.path("byUser").asText());
            case "GROUP_MEMBER_LEFT" -> String.format(
                    "[NOTIFICATION] User %s left group #%d (%s).",
                    payload.path("username").asText(),
                    payload.path("groupId").asLong(),
                    payload.path("groupName").asText());
            case "GROUP_MEMBER_REMOVED" -> {
                long gid = payload.path("groupId").asLong();
                long kickedUid = payload.path("userId").asLong(-1L);
                if (Objects.equals(clientState.userId(), kickedUid)) {
                    clientState.invalidateGroupCache();
                    if (Objects.equals(clientState.activeGroupId(), gid)) {
                        clientState.clearWorkspace();
                    }
                }
                yield String.format(
                        "[NOTIFICATION] User %s was removed from group #%d (%s) by %s.",
                        payload.path("username").asText(),
                        gid,
                        payload.path("groupName").asText(),
                        payload.path("byUser").asText());
            }
            case "GROUP_ADMIN_TRANSFERRED" -> {
                clientState.invalidateGroupCache();
                if (!fromSync) {
                    scheduleGroupCacheRefresh();
                }
                yield String.format(
                        "[NOTIFICATION] Group #%d (%s) admin transferred to %s (id=%d).",
                        payload.path("groupId").asLong(),
                        payload.path("groupName").asText(),
                        payload.path("newAdminUsername").asText(),
                        payload.path("newAdminUserId").asLong());
            }
            case "GROUP_UPDATED" -> {
                clientState.invalidateGroupCache();
                if (!fromSync) {
                    scheduleGroupCacheRefresh();
                }
                yield String.format(
                        "[NOTIFICATION] Group #%d updated to '%s' by %s.",
                        payload.path("groupId").asLong(),
                        payload.path("groupName").asText(),
                        payload.path("byUser").asText());
            }
            case "GROUP_DELETED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.applyGroupDelete(gid);
                if (!fromSync) {
                    scheduleGroupCacheRefresh();
                }
                yield String.format(
                        "[NOTIFICATION] Group #%d (%s) was deleted by %s.",
                        gid,
                        payload.path("groupName").asText(),
                        payload.path("byUser").asText());
            }
            case "GROUP_DIR_CREATED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
                yield String.format(
                        "[NOTIFICATION] Group #%d new folder '%s' created by %s.",
                        gid, payload.path("path").asText(), payload.path("byUser").asText());
            }
            case "GROUP_FILE_ADDED" -> {
                long gid = payload.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
                String verb = payload.path("overwritten").asBoolean(false) ? "overwrote" : "uploaded";
                yield String.format(
                        "[NOTIFICATION] Group #%d file '%s' (%d bytes) %s by %s.",
                        gid,
                        payload.path("path").asText(),
                        payload.path("size").asLong(),
                        verb,
                        payload.path("byUser").asText());
            }
            case "GROUP_ENTRY_RENAMED" -> {
                long gid = payload.path("groupId").asLong();
                String oldPath = payload.path("oldPath").asText();
                String newPath = payload.path("newPath").asText();
                clientState.applyEntryMove(gid, oldPath, newPath);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
                String kind = payload.path("isDir").asBoolean(false) ? "folder" : "file";
                yield String.format(
                        "[NOTIFICATION] Group #%d %s renamed '%s' -> '%s' by %s.",
                        gid, kind, oldPath, newPath, payload.path("byUser").asText());
            }
            case "GROUP_ENTRY_MOVED" -> {
                long gid = payload.path("groupId").asLong();
                String oldPath = payload.path("oldPath").asText();
                String newPath = payload.path("newPath").asText();
                clientState.applyEntryMove(gid, oldPath, newPath);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
                String kind = payload.path("isDir").asBoolean(false) ? "folder" : "file";
                yield String.format(
                        "[NOTIFICATION] Group #%d %s moved '%s' -> '%s' by %s.",
                        gid, kind, oldPath, newPath, payload.path("byUser").asText());
            }
            case "GROUP_ENTRY_DELETED" -> {
                long gid = payload.path("groupId").asLong();
                String delPath = payload.path("path").asText();
                clientState.applyEntryDelete(gid, delPath);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
                String kind = payload.path("isDir").asBoolean(false) ? "folder" : "file";
                yield String.format(
                        "[NOTIFICATION] Group #%d %s '%s' deleted by %s.",
                        gid, kind, delPath, payload.path("byUser").asText());
            }
            case "TRANSFER_FAILED" -> String.format(
                    "[NOTIFICATION] Transfer failed (%s id=%s): code=%s message=%s",
                    payload.path("direction").asText("TRANSFER"),
                    payload.path("transferId").asText(""),
                    payload.path("code").asText("TRANSFER_FAILED"),
                    payload.path("message").asText(""));
            default -> "[EVENT <-] " + eventName + " payload=" + payload;
        };

        clientState.recordNotification(eventName, formatted);
        if (fromSync) {
            printLine(formatted);
        } else {
            printAsyncLine(formatted);
        }
    }

    private void scheduleGroupCacheRefresh() {
        if (!connection.isConnected() || !clientState.isAuthenticated() || refreshExecutor.isShutdown()) {
            return;
        }
        refreshExecutor.execute(() -> {
            if (!connection.isConnected() || !clientState.isAuthenticated()) {
                return;
            }
            try {
                ObjectNode payload = JsonCodec.newObject();
                payload.put("filter", "ALL");
                Envelope response = connection.sendRequest("GROUP_LIST", payload);
                if (response != null && response.isOk() && response.payload() != null) {
                    cacheGroupsFromPayload(response.payload().path("groups"));
                }
            } catch (IOException ignored) {
            }
        });
    }

    private void scheduleActiveDirectoryRefresh(long eventGroupId) {
        Long activeGroup = clientState.activeGroupId();
        if (activeGroup == null || activeGroup != eventGroupId
                || !connection.isConnected() || !clientState.isAuthenticated()
                || refreshExecutor.isShutdown()) {
            return;
        }
        refreshExecutor.execute(() -> {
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
                } else if (response != null && response.error() != null
                        && "NOT_FOUND".equals(response.error().code())) {
                    clientState.setCurrentDirPath("/");
                }
            } catch (IOException ignored) {
            }
        });
    }

    private void handleConnect(String[] parts) throws IOException {
        if (connection.isConnected()) {
            printLine("[CLIENT] Already connected to " + connection.host() + ":" + connection.port());
            return;
        }

        String host = defaultHost;
        int port = defaultPort;

        if (parts.length >= 2) {
            host = parts[1];
            if (parts.length >= 3) {
                port = parsePositiveIntOrInvalid(parts[2], "port", 65535);
                if (port < 0) {
                    return;
                }
            }
        } else {
            String hostInput = promptInput("Server host [" + defaultHost + "]: ");
            if (hostInput == null) {
                return;
            }
            if (!hostInput.isBlank()) {
                host = hostInput.trim();
            }

            String portInput = promptInput("Server port [" + defaultPort + "]: ");
            if (portInput == null) {
                return;
            }
            if (!portInput.isBlank()) {
                port = parsePositiveIntOrInvalid(portInput.trim(), "port", 65535);
                if (port < 0) {
                    return;
                }
            }
        }

        try {
            connection.connect(host, port);
            Endpoint currentEndpoint = new Endpoint(host.trim().toLowerCase(Locale.ROOT), port);
            if (lastConnectedEndpoint != null && !lastConnectedEndpoint.equals(currentEndpoint)) {
                clientState.resetSyncWatermarks();
            }
            lastConnectedEndpoint = currentEndpoint;
            clientState.setMaxUploadBytes(connection.maxUploadBytes());
            printLine("[CLIENT] Connected to " + host + ":" + port
                    + " (v2 negotiated, maxUploadBytes=" + connection.maxUploadBytes() + ")");
        } catch (IOException | IllegalArgumentException e) {
            printLine("[CLIENT ERROR] Connect failed: " + e.getMessage());
        }
    }

    private void handleRegister(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }

        String username;
        String password;
        String fullName;

        if (parts.length >= 4) {
            username = parts[1];
            password = parts[2];
            fullName = String.join(" ", Arrays.copyOfRange(parts, 3, parts.length));
        } else {
            username = promptInput("Username (3-32 chars): ");
            if (username == null) {
                return;
            }
            password = promptInput("Password (min 4 chars): ");
            if (password == null) {
                return;
            }
            fullName = promptInput("Full name: ");
            if (fullName == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("username", username.trim());
        payload.put("password", password);
        payload.put("fullName", fullName.trim());

        Envelope response = sendAndPrint("AUTH_REGISTER", payload);
        if (response != null && response.isOk()) {
            printLine("[CLIENT] Account created. Use 'login' to sign in.");
        }
    }

    private void handleLogin(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }

        String username;
        String password;

        if (parts.length >= 3) {
            username = parts[1];
            password = parts[2];
        } else {
            username = promptInput("Username: ");
            if (username == null) {
                return;
            }
            password = promptInput("Password: ");
            if (password == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("username", username.trim());
        payload.put("password", password);

        Envelope response = sendAndPrint("AUTH_LOGIN", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode p = response.payload();
            long userId = p.path("userId").asLong(-1L);
            String respUser = p.path("username").asText(username.trim());
            String respFullName = p.path("fullName").asText("");
            clientState.setUser(userId, respUser, respFullName);
            connection.setAuthenticated(true);
            syncEvents(clientState.lastEventId(), DEFAULT_SYNC_LIMIT, false);
        }
    }

    private void handleLogout() {
        if (!requireConnected()) {
            return;
        }
        Envelope response = sendAndPrint("AUTH_LOGOUT", JsonCodec.newObject());
        if (response != null && response.isOk()) {
            clientState.clear();
            connection.setAuthenticated(false);
        }
    }

    private void handleChangePassword(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        String oldPassword;
        String newPassword;
        if (parts.length >= 3) {
            oldPassword = parts[1];
            newPassword = parts[2];
        } else {
            oldPassword = promptInput("Current password: ");
            if (oldPassword == null) {
                return;
            }
            newPassword = promptInput("New password (min 4 chars): ");
            if (newPassword == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("oldPassword", oldPassword);
        payload.put("newPassword", newPassword);
        sendAndPrint("AUTH_CHANGE_PASSWORD", payload);
    }

    private void handlePing() {
        if (!requireConnected()) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("timestamp", System.currentTimeMillis());
        sendAndPrint("HEARTBEAT_PING", payload);
    }

    private void handleDisconnect() {
        if (!connection.isConnected()) {
            printLine("[CLIENT] Not currently connected.");
            return;
        }
        connection.disconnect();
    }

    private void handleGroupList(String[] parts) {
        if (!requireConnected()) {
            return;
        }
        String filter = parts.length >= 2 ? parts[1].toUpperCase() : "ALL";
        ObjectNode payload = JsonCodec.newObject();
        payload.put("filter", filter);

        Envelope response = sendAndPrint("GROUP_LIST", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode groups = response.payload().path("groups");
            cacheGroupsFromPayload(groups);
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" Groups (" + filter + "): " + groups.size());
                System.out.println("----------------------------------------------------------------------------");
                if (groups.isEmpty()) {
                    System.out.println(" (none)");
                } else {
                    System.out.printf(" %-5s %-22s %-10s %-16s %s%n", "ID", "NAME", "ROLE", "ADMIN", "DESCRIPTION");
                    for (JsonNode g : groups) {
                        System.out.printf(
                                " %-5d %-22s %-10s %-16s %s%n",
                                g.path("groupId").asLong(),
                                g.path("groupName").asText(),
                                g.path("role").asText(),
                                g.path("adminUsername").asText(),
                                g.path("description").asText(""));
                    }
                }
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
    }

    private void handleGroupCreate(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        String groupName;
        String description;
        if (parts.length >= 2) {
            groupName = parts[1];
            description = parts.length >= 3
                    ? String.join(" ", Arrays.copyOfRange(parts, 2, parts.length))
                    : "";
        } else {
            groupName = promptInput("Group name (3-64 chars): ");
            if (groupName == null) {
                return;
            }
            description = promptInput("Description (optional): ");
            if (description == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupName", groupName.trim());
        payload.put("description", description.trim());
        sendAndPrint("GROUP_CREATE", payload);
    }

    private void handleGroupUpdate(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }
        String groupName = null;
        String description = null;
        if (parts.length >= 3) {
            groupName = parts[2];
            if (parts.length >= 4) {
                description = String.join(" ", Arrays.copyOfRange(parts, 3, parts.length));
            }
        } else {
            String nameInput = promptInput("New group name (Enter to keep current): ");
            if (nameInput == null) {
                return;
            }
            if (!nameInput.isBlank()) {
                groupName = nameInput.trim();
            }
            String descInput = promptInput("New description (Enter to keep current): ");
            if (descInput == null) {
                return;
            }
            if (!descInput.isBlank()) {
                description = descInput.trim();
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        if (groupName != null) {
            payload.put("groupName", groupName.trim());
        }
        if (description != null) {
            payload.put("description", description.trim());
        }
        Envelope resp = sendAndPrint("GROUP_UPDATE", payload);
        if (resp != null && resp.isOk()) {
            clientState.invalidateGroupCache();
        }
    }

    private void handleGroupDelete(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID to delete: ");
        if (groupId < 0) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        Envelope resp = sendAndPrint("GROUP_DELETE", payload);
        if (resp != null && resp.isOk()) {
            clientState.applyGroupDelete(groupId);
        }
    }

    private void handleGroupJoinReq(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }
        String message;
        if (parts.length >= 3) {
            message = String.join(" ", Arrays.copyOfRange(parts, 2, parts.length));
        } else if (parts.length == 2) {
            message = "";
        } else {
            message = promptInput("Join message (optional): ");
            if (message == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        payload.put("message", message.trim());
        sendAndPrint("GROUP_JOIN_REQ", payload);
    }

    private void handleGroupJoinMine(String[] parts) {
        if (!requireConnected()) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        if (parts.length >= 2 && !parts[1].isBlank()) {
            payload.put("status", parts[1].trim().toUpperCase());
        }
        Envelope response = sendAndPrint("GROUP_JOIN_MINE", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode requests = response.payload().path("requests");
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" My Join Requests (" + requests.size() + ")");
                System.out.println("----------------------------------------------------------------------------");
                if (requests.isEmpty()) {
                    System.out.println(" (none)");
                } else {
                    System.out.printf(" %-7s %-8s %-20s %-10s %s%n",
                            "REQ_ID", "GROUP_ID", "GROUP_NAME", "STATUS", "MESSAGE");
                    for (JsonNode r : requests) {
                        System.out.printf(
                                " %-7d %-8d %-20s %-10s %s%n",
                                r.path("joinRequestId").asLong(),
                                r.path("groupId").asLong(),
                                r.path("groupName").asText(),
                                r.path("status").asText(),
                                r.path("message").asText(""));
                    }
                }
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
    }

    private void handleGroupJoinCancel(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long joinRequestId = resolvePositiveId(parts, 1, "Join request ID to cancel: ");
        if (joinRequestId < 0) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("joinRequestId", joinRequestId);
        sendAndPrint("GROUP_JOIN_CANCEL", payload);
    }

    private void handleGroupPending(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        if (parts.length >= 3 && !parts[2].isBlank()) {
            payload.put("status", parts[2].trim().toUpperCase());
        }
        Envelope response = sendAndPrint("GROUP_JOIN_LIST", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode requests = response.payload().path("requests");
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" Join Requests for Group #" + groupId + " (" + requests.size() + ")");
                System.out.println("----------------------------------------------------------------------------");
                if (requests.isEmpty()) {
                    System.out.println(" (no matching requests)");
                } else {
                    System.out.printf(" %-7s %-8s %-14s %-18s %-10s %s%n",
                            "REQ_ID", "USER_ID", "USERNAME", "FULL_NAME", "STATUS", "MESSAGE");
                    for (JsonNode r : requests) {
                        System.out.printf(
                                " %-7d %-8d %-14s %-18s %-10s %s%n",
                                r.path("joinRequestId").asLong(),
                                r.path("userId").asLong(),
                                r.path("username").asText(),
                                r.path("fullName").asText(),
                                r.path("status").asText(),
                                r.path("message").asText(""));
                    }
                }
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
    }

    private void handleGroupReview(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long joinRequestId = resolvePositiveId(parts, 1, "Join request ID: ");
        if (joinRequestId < 0) {
            return;
        }
        String decision;
        if (parts.length >= 3) {
            decision = parts[2];
        } else {
            decision = promptInput("Decision (ACCEPT / REJECT): ");
            if (decision == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("joinRequestId", joinRequestId);
        payload.put("decision", decision.trim().toUpperCase());
        sendAndPrint("GROUP_JOIN_REVIEW", payload);
    }

    private void handleGroupMembers(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        Envelope response = sendAndPrint("GROUP_MEMBERS", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode members = response.payload().path("members");
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" Group #" + groupId + " Members (" + members.size() + ")");
                System.out.println("----------------------------------------------------------------------------");
                System.out.printf(" %-8s %-18s %-22s %s%n", "USER_ID", "USERNAME", "FULL_NAME", "ROLE");
                for (JsonNode m : members) {
                    System.out.printf(
                            " %-8d %-18s %-22s %s%n",
                            m.path("userId").asLong(),
                            m.path("username").asText(),
                            m.path("fullName").asText(),
                            m.path("role").asText());
                }
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
    }

    private void handleGroupLeave(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        Envelope response = sendAndPrint("GROUP_LEAVE", payload);
        if (response != null && response.isOk()
                && Long.valueOf(groupId).equals(clientState.activeGroupId())) {
            clientState.clearWorkspace();
        }
    }

    private void handleGroupKick(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }
        long targetUserId = resolvePositiveId(parts, 2, "Target User ID to kick: ");
        if (targetUserId < 0) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        payload.put("targetUserId", targetUserId);
        sendAndPrint("GROUP_KICK", payload);
    }

    private void handleGroupTransferAdmin(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }
        long targetUserId = resolvePositiveId(parts, 2, "Target Member User ID: ");
        if (targetUserId < 0) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        payload.put("targetUserId", targetUserId);
        Envelope resp = sendAndPrint("GROUP_TRANSFER_ADMIN", payload);
        if (resp != null && resp.isOk()) {
            clientState.invalidateGroupCache();
        }
    }

    private void handleUseGroup(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }
        Envelope response = listDirectoryAndPrint(groupId, "/");
        if (response != null && response.isOk()) {
            clientState.setActiveGroup(groupId);
        }
    }

    private void handleDirList(String[] parts) {
        if (!requireActiveGroup()) {
            return;
        }
        String targetPath = parts.length >= 2
                ? resolveClientPath(parts[1], false)
                : clientState.currentDirPath();
        listDirectoryAndPrint(clientState.activeGroupId(), targetPath);
    }

    private void handleChangeDir(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawTarget;
        if (parts.length >= 2) {
            rawTarget = parts[1];
        } else {
            rawTarget = promptInput("Target directory (e.g. /, .., reports): ");
            if (rawTarget == null) {
                return;
            }
        }
        String targetPath = resolveClientPath(rawTarget.trim(), true);
        Envelope response = listDirectoryAndPrint(clientState.activeGroupId(), targetPath);
        if (response != null && response.isOk() && response.payload() != null) {
            clientState.setCurrentDirPath(response.payload().path("path").asText(targetPath));
        }
    }

    private void handleDirCreate(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        boolean createParents = false;
        List<String> positional = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
            String tok = parts[i];
            if ("--parents".equals(tok) || "-p".equals(tok)) {
                createParents = true;
            } else {
                positional.add(tok);
            }
        }

        final String resolvedPath;
        if (positional.isEmpty()) {
            String rawPath = promptInput("New folder path (relative or /absolute): ");
            if (rawPath == null || rawPath.isBlank()) {
                return;
            }
            String parentsInput = promptInput("Create missing parents? [y/N]: ");
            if (parentsInput == null) {
                return;
            }
            createParents = isAffirmative(parentsInput);
            resolvedPath = resolveClientPath(rawPath.trim(), false);
        } else if (positional.size() >= 2
                && ("true".equalsIgnoreCase(positional.get(1)) || "false".equalsIgnoreCase(positional.get(1)))) {
            createParents = Boolean.parseBoolean(positional.get(1));
            resolvedPath = resolveClientPath(positional.get(0), false);
        } else if (positional.size() >= 2 && positional.get(1).startsWith("/")) {
            String base = positional.get(1).endsWith("/") ? positional.get(1) : positional.get(1) + "/";
            resolvedPath = resolveClientPath(base + positional.get(0), false);
        } else {
            resolvedPath = resolveClientPath(positional.get(0), false);
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("path", resolvedPath);
        if (createParents) {
            payload.put("createParents", true);
        }
        sendAndPrint("DIR_CREATE", payload);
    }

    private void handleEntryInfo(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawPath;
        if (parts.length >= 2) {
            rawPath = parts[1];
        } else {
            rawPath = promptInput("Entry path: ");
            if (rawPath == null) {
                return;
            }
        }
        String resolvedPath = resolveClientPath(rawPath.trim(), false);
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("path", resolvedPath);

        Envelope response = sendAndPrint("ENTRY_INFO", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode p = response.payload();
            boolean isDir = p.path("isDir").asBoolean();
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" Entry Info: " + p.path("path").asText());
                System.out.println("   Type     : " + (isDir ? "DIR" : "FILE"));
                System.out.println("   Size     : " + p.path("size").asLong() + " bytes");
                System.out.println("   SHA-256  : " + p.path("sha256").asText(""));
                System.out.println("   Author   : " + p.path("author").asText());
                System.out.println("   Modified : "
                        + TIME_FMT.format(Instant.ofEpochMilli(p.path("modifiedAt").asLong())));
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
    }

    private void handleFileSearch(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        String query = null;
        Long groupId = null;
        String type = null;
        String author = null;

        if (parts.length == 1) {
            String q = promptInput("Search query (Enter to omit): ");
            if (q == null) {
                return;
            }
            if (!q.isBlank()) {
                query = q.trim();
            }
            String gidStr = promptInput("Group ID (Enter for all my groups): ");
            if (gidStr == null) {
                return;
            }
            if (!gidStr.isBlank()) {
                try {
                    groupId = Long.parseLong(gidStr.trim());
                } catch (NumberFormatException e) {
                    printLine("[CLIENT ERROR] Invalid groupId: " + gidStr);
                    return;
                }
            }
            String t = promptInput("Type [ALL|FILE|DIR, default ALL]: ");
            if (t == null) {
                return;
            }
            if (!t.isBlank()) {
                type = t.trim().toUpperCase();
            }
            String a = promptInput("Author username (Enter to omit): ");
            if (a == null) {
                return;
            }
            if (!a.isBlank()) {
                author = a.trim();
            }
        } else {
            List<String> positional = new ArrayList<>();
            for (int i = 1; i < parts.length; i++) {
                String tok = parts[i];
                if ("--group".equals(tok) && i + 1 < parts.length) {
                    try {
                        groupId = Long.parseLong(parts[++i]);
                    } catch (NumberFormatException e) {
                        printLine("[CLIENT ERROR] Invalid groupId: " + parts[i]);
                        return;
                    }
                } else if ("--type".equals(tok) && i + 1 < parts.length) {
                    type = parts[++i].toUpperCase();
                } else if ("--author".equals(tok) && i + 1 < parts.length) {
                    author = parts[++i];
                } else {
                    positional.add(tok);
                }
            }
            if (!positional.isEmpty() && !"*".equals(positional.get(0)) && !"-".equals(positional.get(0))) {
                query = positional.get(0);
            }
            if (positional.size() >= 2 && groupId == null) {
                try {
                    groupId = Long.parseLong(positional.get(1));
                } catch (NumberFormatException e) {
                    printLine("[CLIENT ERROR] Invalid groupId: " + positional.get(1));
                    return;
                }
            }
            if (positional.size() >= 3 && type == null) {
                type = positional.get(2).toUpperCase();
            }
            if (positional.size() >= 4 && author == null) {
                author = positional.get(3);
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        if (groupId != null) {
            payload.put("groupId", groupId);
        }
        if (query != null) {
            payload.put("query", query);
        }
        if (type != null) {
            payload.put("type", type);
        }
        if (author != null) {
            payload.put("author", author);
        }

        Envelope response = sendAndPrint("FILE_SEARCH", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode matches = response.payload().path("matches");
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" Search Matches (" + matches.size() + ")");
                System.out.println("----------------------------------------------------------------------------");
                if (matches.isEmpty()) {
                    System.out.println(" (no matches)");
                } else {
                    System.out.printf(" %-5s %-16s %-6s %-10s %-12s %s%n",
                            "GID", "GROUP", "TYPE", "SIZE", "AUTHOR", "PATH");
                    for (JsonNode m : matches) {
                        boolean isDir = m.path("isDir").asBoolean();
                        System.out.printf(
                                " %-5d %-16s %-6s %-10s %-12s %s%n",
                                m.path("groupId").asLong(),
                                m.path("groupName").asText(),
                                isDir ? "[DIR]" : "[FILE]",
                                isDir ? "-" : Long.toString(m.path("size").asLong()),
                                m.path("author").asText(),
                                m.path("path").asText());
                    }
                }
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
    }

    private void handleUpload(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        boolean overwrite = false;
        List<String> positional = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
            String tok = parts[i];
            if ("--overwrite".equals(tok) || "-f".equals(tok)) {
                overwrite = true;
            } else {
                positional.add(tok);
            }
        }

        String rawLocal;
        String rawRemote;
        if (!positional.isEmpty()) {
            rawLocal = positional.get(0);
            rawRemote = positional.size() >= 2 ? positional.get(1) : "";
        } else {
            rawLocal = promptInput("Local file path: ");
            if (rawLocal == null || rawLocal.isBlank()) {
                return;
            }
            rawRemote = promptInput("Remote path in group (Enter = current dir + filename): ");
            if (rawRemote == null) {
                return;
            }
            String ovInput = promptInput("Overwrite existing file if Admin? [y/N]: ");
            if (ovInput == null) {
                return;
            }
            overwrite = isAffirmative(ovInput);
        }

        Path localPath = Path.of(rawLocal.trim()).toAbsolutePath().normalize();
        String remotePath = rawRemote.isBlank()
                ? resolveClientPath(localPath.getFileName().toString(), false)
                : resolveClientPath(rawRemote.trim(), false);

        final int[] lastMilestone = {-1};
        try {
            TransferManager.UploadResult res = transferManager.uploadFile(
                    connection,
                    clientState.activeGroupId(),
                    localPath,
                    remotePath,
                    overwrite,
                    (sent, total) -> {
                        int pct = total <= 0 ? 100 : (int) ((sent * 100L) / total);
                        int bucket = pct / 25;
                        if (bucket > lastMilestone[0]) {
                            lastMilestone[0] = bucket;
                            printLine(String.format(
                                    "[UPLOAD] %s %d%% (%d/%d bytes)",
                                    renderProgressBar(pct), pct, sent, total));
                        }
                    });
            if (res.ok()) {
                printLine(String.format(
                        "[CLIENT] UPLOAD OK (%.2f ms) path=%s size=%d chunks=%d overwritten=%s sha256=%s",
                        res.elapsedMs(),
                        res.remotePath(),
                        res.size(),
                        res.chunksSent(),
                        res.overwritten(),
                        res.sha256()));
            } else {
                printLine(String.format(
                        "[CLIENT] UPLOAD ERROR (%.2f ms) code=%s message=%s",
                        res.elapsedMs(), res.errorCode(), res.errorMessage()));
            }
        } catch (IOException e) {
            printLine("[CLIENT ERROR] Upload failed: " + e.getMessage());
        }
    }

    private void handleDownload(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        boolean async = false;
        List<String> positional = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
            String tok = parts[i];
            if ("--async".equals(tok)) {
                async = true;
            } else {
                positional.add(tok);
            }
        }

        String rawRemote;
        String rawLocal;
        if (!positional.isEmpty()) {
            rawRemote = positional.get(0);
            rawLocal = positional.size() >= 2 ? positional.get(1) : "";
        } else {
            rawRemote = promptInput("Remote file path in group: ");
            if (rawRemote == null || rawRemote.isBlank()) {
                return;
            }
            rawLocal = promptInput("Local save path or directory (Enter = client/downloads/): ");
            if (rawLocal == null) {
                return;
            }
        }

        String remotePath = resolveClientPath(rawRemote.trim(), false);
        Path fileNamePath = Path.of(remotePath).getFileName();
        String fileName = fileNamePath != null ? fileNamePath.toString() : null;
        Path localDest;
        if (rawLocal.isBlank()) {
            if (fileName == null) {
                printLine("[CLIENT ERROR] Cannot infer local filename for directory path '"
                        + remotePath + "'; specify a file path or local destination.");
                return;
            }
            localDest = Path.of("client", "downloads", fileName);
        } else {
            Path candidate = Path.of(rawLocal.trim());
            if (Files.isDirectory(candidate)) {
                if (fileName == null) {
                    printLine("[CLIENT ERROR] Cannot infer local filename for directory path '"
                            + remotePath + "'; specify a file path or local destination.");
                    return;
                }
                localDest = candidate.resolve(fileName);
            } else {
                localDest = candidate;
            }
        }
        localDest = localDest.toAbsolutePath().normalize();
        Path partPath = localDest.resolveSibling(localDest.getFileName().toString() + ".part");
        if (Files.exists(partPath)) {
            printLine("[RESUME] Found partial file (" + Files.size(partPath) + " bytes), resuming download...");
        }

        long groupId = clientState.activeGroupId();
        if (!async) {
            runBlockingDownload(groupId, remotePath, localDest);
            return;
        }

        if (Files.exists(localDest)) {
            printLine("[CLIENT ERROR] Download failed: Local destination file already exists: " + localDest);
            return;
        }
        if (downloadExecutor.isShutdown()) {
            printLine("[CLIENT ERROR] Download executor is shut down.");
            return;
        }

        CompletableFuture<UUID> startedTransferId = new CompletableFuture<>();
        Path finalDest = localDest;
        downloadExecutor.execute(() -> {
            final int[] lastMilestone = {-1};
            try {
                TransferManager.DownloadResult res = transferManager.downloadFile(
                        connection,
                        groupId,
                        remotePath,
                        finalDest,
                        true,
                        (received, total) -> {
                            int pct = total <= 0 ? 100 : (int) ((received * 100L) / total);
                            int bucket = pct / 25;
                            if (bucket > lastMilestone[0]) {
                                lastMilestone[0] = bucket;
                                printAsyncLine(String.format(
                                        "[DOWNLOAD] %s %d%% (%d/%d bytes)",
                                        renderProgressBar(pct), pct, received, total));
                            }
                        },
                        startedTransferId::complete);
                if (!startedTransferId.isDone()) {
                    startedTransferId.complete(null);
                    printLine(formatDownloadResult(res));
                } else {
                    printAsyncLine(formatDownloadResult(res));
                }
            } catch (IOException e) {
                if (!startedTransferId.isDone()) {
                    startedTransferId.completeExceptionally(e);
                } else {
                    printAsyncLine("[CLIENT ERROR] Async download failed: " + e.getMessage());
                }
            }
        });

        try {
            UUID tid = startedTransferId.get(10, TimeUnit.SECONDS);
            if (tid != null) {
                printLine("[CLIENT] Async download started transferId=" + tid
                        + " path=" + remotePath + " dest=" + finalDest);
            }
        } catch (TimeoutException e) {
            printLine("[CLIENT ERROR] Timed out waiting for FILE_DOWNLOAD_INIT.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            printLine("[CLIENT ERROR] Interrupted waiting for FILE_DOWNLOAD_INIT.");
        } catch (ExecutionException e) {
            printLine("[CLIENT ERROR] Download failed: " + e.getCause().getMessage());
        }
    }

    private void runBlockingDownload(long groupId, String remotePath, Path localDest) {
        final int[] lastMilestone = {-1};
        try {
            TransferManager.DownloadResult res = transferManager.downloadFile(
                    connection,
                    groupId,
                    remotePath,
                    localDest,
                    true,
                    (received, total) -> {
                        int pct = total <= 0 ? 100 : (int) ((received * 100L) / total);
                        int bucket = pct / 25;
                        if (bucket > lastMilestone[0]) {
                            lastMilestone[0] = bucket;
                            printLine(String.format(
                                    "[DOWNLOAD] %s %d%% (%d/%d bytes)",
                                    renderProgressBar(pct), pct, received, total));
                        }
                    });
            printLine(formatDownloadResult(res));
        } catch (IOException e) {
            printLine("[CLIENT ERROR] Download failed: " + e.getMessage());
        }
    }

    private static String formatDownloadResult(TransferManager.DownloadResult res) {
        if (res.ok()) {
            return String.format(
                    "[CLIENT] DOWNLOAD VERIFIED OK (%.2f ms) saved=%s size=%d resumedFrom=%d chunks=%d sha256=%s",
                    res.elapsedMs(),
                    res.localFile(),
                    res.size(),
                    res.resumedFromOffset(),
                    res.chunksReceived(),
                    res.sha256());
        }
        return String.format(
                "[CLIENT] DOWNLOAD ERROR (%.2f ms) code=%s message=%s",
                res.elapsedMs(), res.errorCode(), res.errorMessage());
    }

    private void handleDownloadAbort(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        String rawId;
        if (parts.length >= 2) {
            rawId = parts[1];
        } else {
            rawId = promptInput("Transfer UUID to abort: ");
            if (rawId == null || rawId.isBlank()) {
                return;
            }
        }
        final UUID transferId;
        try {
            transferId = UUID.fromString(rawId.trim());
        } catch (IllegalArgumentException e) {
            printLine("[CLIENT ERROR] Invalid transferId UUID: " + rawId);
            return;
        }
        try {
            long startNanos = System.nanoTime();
            Envelope resp = transferManager.abortDownload(connection, transferId);
            double rttMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            printResponseSummary("FILE_DOWNLOAD_ABORT", resp, rttMs);
        } catch (IOException e) {
            printLine("[CLIENT ERROR] FILE_DOWNLOAD_ABORT failed: " + e.getMessage());
        }
    }

    private void handleEntryRename(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawPath;
        String newName;
        String expectedType = "ANY";
        if (parts.length >= 3) {
            rawPath = parts[1];
            newName = parts[2];
            if (parts.length >= 4) {
                expectedType = parts[3].trim().toUpperCase();
            }
        } else {
            rawPath = promptInput("Target entry path: ");
            if (rawPath == null || rawPath.isBlank()) {
                return;
            }
            newName = promptInput("New entry name: ");
            if (newName == null || newName.isBlank()) {
                return;
            }
        }

        String resolved = resolveClientPath(rawPath.trim(), false);
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("path", resolved);
        payload.put("newName", newName.trim());
        if (!"ANY".equals(expectedType)) {
            payload.put("expectedType", expectedType);
        }

        Envelope resp = sendAndPrint("ENTRY_RENAME", payload);
        if (resp != null && resp.isOk() && resp.payload() != null) {
            String oldPath = resp.payload().path("oldPath").asText("");
            String updatedPath = resp.payload().path("newPath").asText("");
            clientState.applyEntryMove(clientState.activeGroupId(), oldPath, updatedPath);
        }
    }

    private void handleEntryMove(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawPath;
        String rawDestPath;
        if (parts.length >= 3) {
            rawPath = parts[1];
            rawDestPath = parts[2];
        } else {
            rawPath = promptInput("Source entry path: ");
            if (rawPath == null || rawPath.isBlank()) {
                return;
            }
            rawDestPath = promptInput("Destination full path: ");
            if (rawDestPath == null || rawDestPath.isBlank()) {
                return;
            }
        }

        String resolvedSrc = resolveClientPath(rawPath.trim(), false);
        String resolvedDest = resolveClientPath(rawDestPath.trim(), false);
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("path", resolvedSrc);
        payload.put("destPath", resolvedDest);

        Envelope resp = sendAndPrint("ENTRY_MOVE", payload);
        if (resp != null && resp.isOk() && resp.payload() != null) {
            String oldPath = resp.payload().path("oldPath").asText(resolvedSrc);
            String newPath = resp.payload().path("newPath").asText(resolvedDest);
            clientState.applyEntryMove(clientState.activeGroupId(), oldPath, newPath);
        }
    }

    private void handleEntryDelete(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        boolean recursive = false;
        List<String> positional = new ArrayList<>();
        for (int i = 1; i < parts.length; i++) {
            String tok = parts[i];
            if ("--recursive".equals(tok) || "-r".equals(tok)) {
                recursive = true;
            } else {
                positional.add(tok);
            }
        }

        String rawPath;
        if (!positional.isEmpty()) {
            rawPath = positional.get(0);
            if (positional.size() >= 2) {
                recursive = Boolean.parseBoolean(positional.get(1));
            }
        } else {
            rawPath = promptInput("Entry path to delete: ");
            if (rawPath == null || rawPath.isBlank()) {
                return;
            }
            String recInput = promptInput("Recursive delete (for non-empty dirs)? [true/false, default false]: ");
            if (recInput == null) {
                return;
            }
            if (!recInput.isBlank()) {
                recursive = Boolean.parseBoolean(recInput.trim());
            }
        }

        String resolved = resolveClientPath(rawPath.trim(), false);
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("path", resolved);
        payload.put("recursive", recursive);

        Envelope resp = sendAndPrint("ENTRY_DELETE", payload);
        if (resp != null && resp.isOk()) {
            clientState.applyEntryDelete(clientState.activeGroupId(), resolved);
        }
    }

    private void handleSync(String[] parts) {
        if (!requireConnected()) {
            return;
        }
        long afterEventId = clientState.lastEventId();
        int limit = DEFAULT_SYNC_LIMIT;
        if (parts.length >= 2) {
            try {
                afterEventId = Long.parseLong(parts[1]);
                if (afterEventId < 0L) {
                    printLine("[CLIENT ERROR] afterEventId must be >= 0.");
                    return;
                }
            } catch (NumberFormatException e) {
                printLine("[CLIENT ERROR] Invalid afterEventId: " + parts[1]);
                return;
            }
        }
        if (parts.length >= 3) {
            limit = parsePositiveIntOrInvalid(parts[2], "limit", 500);
            if (limit < 0) {
                return;
            }
        }
        syncEvents(afterEventId, limit, true);
    }

    private void syncEvents(long afterEventId, int limit, boolean printHeader) {
        long cursor = afterEventId;
        int totalApplied = 0;

        while (true) {
            ObjectNode payload = JsonCodec.newObject();
            payload.put("afterEventId", cursor);
            payload.put("limit", limit);

            Envelope response = printHeader
                    ? sendAndPrint("EVENT_SYNC", payload)
                    : sendSilent("EVENT_SYNC", payload);
            if (response == null || !response.isOk() || response.payload() == null) {
                return;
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

        if (totalApplied > 0 || printHeader) {
            printLine("[CLIENT] EVENT_SYNC complete (synced=" + totalApplied
                    + ", lastEventId=" + clientState.lastEventId() + ")");
        }
    }

    private void handleEvents() {
        List<ClientState.NotificationEntry> notes = clientState.recentNotifications();
        List<ClientState.CachedGroup> groups = clientState.cachedGroups();
        Long activeGid = clientState.activeGroupId();
        List<ClientState.CachedDirEntry> cachedDir = activeGid == null
                ? null
                : clientState.cachedDirectory(activeGid, clientState.currentDirPath());

        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("----------------------------------------------------------------------------");
            System.out.println(" Recent Notifications (" + notes.size() + ") | lastEventId="
                    + clientState.lastEventId()
                    + " | Cached Groups=" + groups.size()
                    + (activeGid != null
                    ? " | Active Dir Cache (" + clientState.currentDirPath() + ")="
                    + (cachedDir == null ? "stale" : cachedDir.size() + " items")
                    : ""));
            System.out.println("----------------------------------------------------------------------------");
            if (notes.isEmpty()) {
                System.out.println(" (no notifications received yet)");
            } else {
                for (ClientState.NotificationEntry entry : notes) {
                    System.out.println(" [" + TIME_FMT.format(Instant.ofEpochMilli(entry.timestampMs())) + "] "
                            + entry.message());
                }
            }
            System.out.println("----------------------------------------------------------------------------");
            System.out.flush();
        }
    }

    private void cacheGroupsFromPayload(JsonNode groups) {
        if (groups == null || !groups.isArray()) {
            return;
        }
        List<ClientState.CachedGroup> list = new ArrayList<>(groups.size());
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
        List<ClientState.CachedDirEntry> list = new ArrayList<>(entries.size());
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

    private static String renderProgressBar(int pct) {
        int filled = Math.max(0, Math.min(10, pct / 10));
        return "[" + "#".repeat(filled) + "-".repeat(10 - filled) + "]";
    }

    private Envelope listDirectoryAndPrint(long groupId, String dirPath) {
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        payload.put("path", dirPath);

        Envelope response = sendAndPrint("DIR_LIST", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode entries = response.payload().path("entries");
            String canonicalDir = response.payload().path("path").asText(dirPath);
            cacheDirectoryFromPayload(groupId, canonicalDir, entries);
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" Group #" + groupId + ":" + canonicalDir + " (" + entries.size() + " items)");
                System.out.println("----------------------------------------------------------------------------");
                if (entries.isEmpty()) {
                    System.out.println(" (empty directory)");
                } else {
                    System.out.printf(" %-6s %-12s %-14s %-17s %s%n", "TYPE", "SIZE", "AUTHOR", "MODIFIED", "NAME");
                    for (JsonNode e : entries) {
                        boolean isDir = e.path("isDir").asBoolean();
                        String type = isDir ? "[DIR]" : "[FILE]";
                        String sizeStr = isDir ? "-" : Long.toString(e.path("size").asLong());
                        String mod = TIME_FMT.format(Instant.ofEpochMilli(e.path("modifiedAt").asLong()));
                        System.out.printf(
                                " %-6s %-12s %-14s %-17s %s%n",
                                type,
                                sizeStr,
                                e.path("author").asText(),
                                mod,
                                e.path("name").asText());
                    }
                }
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
        return response;
    }

    private boolean requireActiveGroup() {
        if (!requireConnected()) {
            return false;
        }
        if (clientState.activeGroupId() == null) {
            printLine("[CLIENT] No active group selected. Run '21' or 'use <groupId>' first.");
            return false;
        }
        return true;
    }

    private String resolveClientPath(String input, boolean collapseDotDot) {
        if (input == null || input.isBlank()) {
            return clientState.currentDirPath();
        }
        if (!collapseDotDot && (input.contains("..") || input.contains("\\"))) {
            return input;
        }
        List<String> segments = new ArrayList<>();
        if (!input.startsWith("/")) {
            for (String s : clientState.currentDirPath().split("/")) {
                if (!s.isEmpty()) {
                    segments.add(s);
                }
            }
        }
        for (String seg : input.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (!segments.isEmpty()) {
                    segments.remove(segments.size() - 1);
                }
            } else {
                segments.add(seg);
            }
        }
        return segments.isEmpty() ? "/" : "/" + String.join("/", segments);
    }

    private Envelope sendAndPrint(String cmd, ObjectNode payload) {
        try {
            long startNanos = System.nanoTime();
            Envelope response = connection.sendRequest(cmd, payload);
            double rttMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            printResponseSummary(cmd, response, rttMs);
            return response;
        } catch (IOException e) {
            printLine("[CLIENT ERROR] " + cmd + " failed: " + e.getMessage());
            return null;
        }
    }

    private Envelope sendSilent(String cmd, ObjectNode payload) {
        try {
            return connection.sendRequest(cmd, payload);
        } catch (IOException e) {
            printLine("[CLIENT ERROR] " + cmd + " failed: " + e.getMessage());
            return null;
        }
    }

    private long resolvePositiveId(String[] parts, int argIndex, String prompt) throws IOException {
        String raw;
        if (parts.length > argIndex) {
            raw = parts[argIndex];
        } else {
            raw = promptInput(prompt);
            if (raw == null) {
                return -1L;
            }
        }
        try {
            long id = Long.parseLong(raw.trim());
            if (id <= 0) {
                printLine("[CLIENT ERROR] ID must be positive.");
                return -1L;
            }
            return id;
        } catch (NumberFormatException e) {
            printLine("[CLIENT ERROR] Invalid numeric ID: " + raw);
            return -1L;
        }
    }

    private boolean requireConnected() {
        if (!connection.isConnected()) {
            printLine("[CLIENT] Not connected. Run '1' or 'connect' first.");
            return false;
        }
        return true;
    }

    private int parsePositiveIntOrInvalid(String raw, String label, int max) {
        try {
            int p = Integer.parseInt(raw);
            if (p < 1 || p > max) {
                printLine("[CLIENT ERROR] " + label + " must be between 1 and " + max + ".");
                return -1;
            }
            return p;
        } catch (NumberFormatException e) {
            printLine("[CLIENT ERROR] Invalid " + label + ": " + raw);
            return -1;
        }
    }

    private static boolean isAffirmative(String input) {
        String s = input.trim().toLowerCase();
        return "y".equals(s) || "yes".equals(s) || "true".equals(s);
    }

    private void printResponseSummary(String cmd, Envelope response, double rttMs) {
        if (response.isOk()) {
            printLine(String.format(
                    "[CLIENT] %s OK (%.2f ms) payload=%s",
                    cmd,
                    rttMs,
                    response.payload()));
        } else {
            printLine(String.format(
                    "[CLIENT] %s ERROR (%.2f ms) code=%s message=%s",
                    cmd,
                    rttMs,
                    response.error().code(),
                    response.error().message()));
        }
    }

    private void printBanner() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("============================================================================");
            System.out.println(" File Sharing Client (TUI) | Protocol: v2 LTV over pure TCP");
            System.out.println("============================================================================");
            System.out.flush();
        }
    }

    private void printMenu() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("Menu:");
            System.out.println("  1  | connect [host] [port]                - Connect & HELLO v2 (default "
                    + defaultHost + ":" + defaultPort + ")");
            System.out.println("  2  | register [user] [pass] [fullName]    - Register a new account");
            System.out.println("  3  | login [user] [pass]                  - Log in & sync missed events");
            System.out.println("  4  | logout                               - Log out of current session");
            System.out.println("  5  | passwd [oldPass] [newPass]           - Change current user password");
            System.out.println("  6  | ping                                 - Send HEARTBEAT_PING");
            System.out.println("  7  | disconnect                           - Close TCP connection");
            System.out.println("  8  | groups [ALL|MY_GROUPS]               - List sharing groups");
            System.out.println("  9  | gcreate [name] [description]         - Create a group (become Admin)");
            System.out.println("  10 | gupdate <groupId> <name> [desc]      - Update group metadata (Admin)");
            System.out.println("  11 | gdelete <groupId>                    - Delete group permanently (Admin)");
            System.out.println("  12 | gjoin [groupId] [message]            - Request to join a group");
            System.out.println("  13 | myrequests [status]                  - List my join requests");
            System.out.println("  14 | jcancel <joinRequestId>              - Cancel my pending join request");
            System.out.println("  15 | gpending [groupId] [status]          - View join requests (Admin)");
            System.out.println("  16 | greview [reqId] [ACCEPT|REJECT]      - Review join request (Admin)");
            System.out.println("  17 | gmembers [groupId]                   - List group members");
            System.out.println("  18 | gleave [groupId]                     - Leave a group");
            System.out.println("  19 | kick <groupId> <userId>              - Kick member from group (Admin)");
            System.out.println("  20 | transferadmin <groupId> <userId>     - Transfer group Admin role");
            System.out.println("  21 | use <groupId>                        - Enter group workspace & list '/'");
            System.out.println("  22 | ls [path]                            - List directory entries");
            System.out.println("  23 | cd <path|..|/>                       - Navigate directory");
            System.out.println("  24 | mkdir <path> [--parents]             - Create directory");
            System.out.println("  25 | info <path>                          - Show entry metadata & SHA-256");
            System.out.println("  26 | search [query] [gid] [type] [author] - Search files/dirs across groups");
            System.out.println("  27 | upload <local> [remote] [--overwrite]- Upload file via Type 0x01 chunks");
            System.out.println("  28 | download <remote> [local] [--async]  - Download & verify (.part resume)");
            System.out.println("  29 | dabort <transferId>                  - Abort active async download");
            System.out.println("  30 | rename <path> <newName> [type]       - Rename file/folder (Admin only)");
            System.out.println("  31 | mv <path> <destPath>                 - Move file/folder (Admin only)");
            System.out.println("  32 | del <path> [true|false]              - Delete file/folder (Admin only)");
            System.out.println("  33 | sync [afterEventId] [limit]          - Sync missed server events");
            System.out.println("  34 | events                               - Show notifications & cache state");
            System.out.println("  help                                      - Show this menu");
            System.out.println("  0  | quit                                 - Exit client");
            System.out.flush();
        }
    }

    private void printStatusPrompt() {
        ConnectionState st = connection.state();
        final String status;
        if (st == ConnectionState.DISCONNECTED) {
            status = "[State: DISCONNECTED]";
        } else if (clientState.isAuthenticated()) {
            String workspace = clientState.activeGroupId() != null
                    ? " | group=#" + clientState.activeGroupId() + " dir=" + clientState.currentDirPath()
                    : "";
            status = "[State: " + st + " " + connection.host() + ":" + connection.port()
                    + " | user=" + clientState.username() + " (id=" + clientState.userId() + ")"
                    + workspace + "]";
        } else {
            status = "[State: " + st + " " + connection.host() + ":" + connection.port() + " | guest]";
        }
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println(status);
            System.out.print("client> ");
            System.out.flush();
        }
    }

    private String promptInput(String label) throws IOException {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.print(label);
            System.out.flush();
        }
        return reader.readLine();
    }

    private void printLine(String msg) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println(msg);
            System.out.flush();
        }
    }

    private void printAsyncLine(String msg) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            if (awaitingCommandPrompt) {
                System.out.println();
                System.out.println(msg);
                System.out.print("client> ");
            } else {
                System.out.println(msg);
            }
            System.out.flush();
        }
    }

    private record Endpoint(String host, int port) {
    }
}
