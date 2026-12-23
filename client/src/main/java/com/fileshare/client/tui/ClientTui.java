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
import java.io.Console;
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
import java.util.function.Consumer;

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
    private static final String RULE_LINE =
            "----------------------------------------------------------------------------";
    private static final String BANNER_RULE =
            "============================================================================";

    private final ServerConnection connection;
    private final ClientState clientState;
    private final TransferManager transferManager;
    private final String defaultHost;
    private final int defaultPort;
    private final BufferedReader reader;
    private final TuiStyle style;
    private final boolean passwordMaskingAllowed;
    private final ExecutorService refreshExecutor;
    private final ExecutorService downloadExecutor;
    private volatile boolean awaitingCommandPrompt = false;
    private boolean activeProgressLine = false;
    private Endpoint lastConnectedEndpoint;

    public ClientTui(ServerConnection connection, String defaultHost, int defaultPort) {
        this(
                connection,
                defaultHost,
                defaultPort,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                TuiStyle.detectDefault(),
                System.console() != null);
    }

    public ClientTui(
            ServerConnection connection,
            String defaultHost,
            int defaultPort,
            BufferedReader reader) {
        this(connection, defaultHost, defaultPort, reader, TuiStyle.detectDefault(), false);
    }

    public ClientTui(
            ServerConnection connection,
            String defaultHost,
            int defaultPort,
            BufferedReader reader,
            TuiStyle style,
            boolean passwordMaskingAllowed) {
        this.connection = Objects.requireNonNull(connection, "connection");
        this.clientState = new ClientState();
        this.transferManager = new TransferManager();
        this.defaultHost = Objects.requireNonNull(defaultHost, "defaultHost");
        this.defaultPort = defaultPort;
        this.reader = Objects.requireNonNull(reader, "reader");
        this.style = Objects.requireNonNull(style, "style");
        this.passwordMaskingAllowed = passwordMaskingAllowed;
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
            printAsyncLine(styleClientTag("[CLIENT]", false) + " Disconnected from server (" + reason + ")");
        });
    }

    public ClientState clientState() {
        return clientState;
    }

    public void run() throws IOException {
        Consumer<String> previousWireSink = null;
        if (style.isEnabled()) {
            previousWireSink = WireLogger.currentSink();
            Consumer<String> delegate = previousWireSink;
            WireLogger.setSink(wireLine -> {
                synchronized (WireLogger.CONSOLE_LOCK) {
                    finishProgressLineLocked();
                    if (awaitingCommandPrompt) {
                        System.out.print(TuiStyle.CLEAR_LINE);
                    }
                    // Protocol wire logs intentionally stay in the terminal's default color.
                    delegate.accept(wireLine);
                    if (awaitingCommandPrompt) {
                        System.out.print(formatPromptOnly());
                        System.out.flush();
                    }
                }
            });
        }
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
                    case "22", "ls", "ll" -> handleDirList(parts);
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
                    case "35", "cp" -> handleEntryCopy(parts);
                    case "36", "ginvite" -> handleGroupInvite(parts);
                    case "37", "myinvites" -> handleGroupInviteMine(parts);
                    case "38", "irespond" -> handleGroupInviteRespond(parts);
                    case "39", "icancel" -> handleGroupInviteCancel(parts);
                    case "40", "ginvites" -> handleGroupInviteList(parts);
                    case "clear", "cls" -> clearScreenManual();
                    case "pwd", "status" -> handleStatus();
                    case "help", "h", "?" -> printMenu();
                    case "0", "quit", "exit", "q" -> {
                        if (connection.isConnected()) {
                            connection.disconnect();
                        }
                        printLine(styleClientTag("[CLIENT]", true) + " Bye.");
                        return;
                    }
                    default -> printLine(styleClientTag("[CLIENT]", false)
                            + " Unknown option '" + trimmed + "'. Type 'help' for menu.");
                }
            }
        } finally {
            awaitingCommandPrompt = false;
            if (previousWireSink != null) {
                WireLogger.setSink(previousWireSink);
            }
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
            case "INVITE_RECEIVED" -> String.format(
                    "[NOTIFICATION] New invite #%d for group #%d (%s) from %s: \"%s\"",
                    payload.path("inviteId").asLong(),
                    payload.path("groupId").asLong(),
                    payload.path("groupName").asText(),
                    payload.path("inviterUsername").asText(),
                    payload.path("message").asText(""));
            case "INVITE_ACCEPTED" -> {
                clientState.invalidateGroupCache();
                if (!fromSync) {
                    scheduleGroupCacheRefresh();
                }
                yield String.format(
                        "[NOTIFICATION] Invite #%d for group #%d (%s) was ACCEPTED by %s.",
                        payload.path("inviteId").asLong(),
                        payload.path("groupId").asLong(),
                        payload.path("groupName").asText(),
                        payload.path("inviteeUsername").asText());
            }
            case "INVITE_REJECTED" -> String.format(
                    "[NOTIFICATION] Invite #%d for group #%d (%s) was REJECTED by %s.",
                    payload.path("inviteId").asLong(),
                    payload.path("groupId").asLong(),
                    payload.path("groupName").asText(),
                    payload.path("inviteeUsername").asText());
            case "INVITE_CANCELLED" -> String.format(
                    "[NOTIFICATION] Invite #%d for group #%d (%s) was cancelled.",
                    payload.path("inviteId").asLong(),
                    payload.path("groupId").asLong(),
                    payload.path("groupName").asText());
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
            case "GROUP_ENTRY_COPIED" -> {
                long gid = payload.path("groupId").asLong();
                String srcPath = payload.path("srcPath").asText();
                String copiedDestPath = payload.path("destPath").asText();
                clientState.invalidateDirectoryCache(gid);
                if (!fromSync) {
                    scheduleActiveDirectoryRefresh(gid);
                }
                String kind = payload.path("isDir").asBoolean(false) ? "folder" : "file";
                yield String.format(
                        "[NOTIFICATION] Group #%d %s copied '%s' -> '%s' by %s.",
                        gid, kind, srcPath, copiedDestPath, payload.path("byUser").asText());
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
        String rendered = styleNotification(eventName, formatted);
        if (fromSync) {
            printLine(rendered);
        } else {
            printAsyncLine(rendered);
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
            printLine(styleClientTag("[CLIENT]", true) + " Connected to "
                    + style.info(host + ":" + port)
                    + style.dim(" (v2 negotiated, maxUploadBytes=" + connection.maxUploadBytes() + ")"));
        } catch (IOException | IllegalArgumentException e) {
            printError("Connect failed: " + e.getMessage());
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
            password = promptPassword("Password (min 4 chars): ");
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
            printLine(styleClientTag("[CLIENT]", true) + " Account created. Use 'login' to sign in.");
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
            password = promptPassword("Password: ");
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
            oldPassword = promptPassword("Current password: ");
            if (oldPassword == null) {
                return;
            }
            newPassword = promptPassword("New password (min 4 chars): ");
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
                printTableHeaderLocked("Groups (" + filter + "): " + groups.size());
                if (groups.isEmpty()) {
                    printlnCountedLocked(style.dim(" (none)"));
                } else {
                    printlnCountedLocked(style.header(String.format(
                            " %-5s %-22s %-10s %-16s %s", "ID", "NAME", "ROLE", "ADMIN", "DESCRIPTION")));
                    for (JsonNode g : groups) {
                        String role = g.path("role").asText();
                        printlnCountedLocked(String.format(
                                " %-5d %-22s %s %-16s %s",
                                g.path("groupId").asLong(),
                                g.path("groupName").asText(),
                                TuiStyle.padCell(role, 10, style.formatRole(role)),
                                g.path("adminUsername").asText(),
                                style.dim(g.path("description").asText(""))));
                    }
                }
                printRuleLocked();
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
                printTableHeaderLocked("My Join Requests (" + requests.size() + ")");
                if (requests.isEmpty()) {
                    printlnCountedLocked(style.dim(" (none)"));
                } else {
                    printlnCountedLocked(style.header(String.format(
                            " %-7s %-8s %-20s %-10s %s",
                            "REQ_ID", "GROUP_ID", "GROUP_NAME", "STATUS", "MESSAGE")));
                    for (JsonNode r : requests) {
                        String reqStatus = r.path("status").asText();
                        printlnCountedLocked(String.format(
                                " %-7d %-8d %-20s %s %s",
                                r.path("joinRequestId").asLong(),
                                r.path("groupId").asLong(),
                                r.path("groupName").asText(),
                                TuiStyle.padCell(reqStatus, 10, style.formatStatus(reqStatus)),
                                style.dim(r.path("message").asText(""))));
                    }
                }
                printRuleLocked();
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
                printTableHeaderLocked("Join Requests for Group #" + groupId + " (" + requests.size() + ")");
                if (requests.isEmpty()) {
                    printlnCountedLocked(style.dim(" (no matching requests)"));
                } else {
                    printlnCountedLocked(style.header(String.format(
                            " %-7s %-8s %-14s %-18s %-10s %s",
                            "REQ_ID", "USER_ID", "USERNAME", "FULL_NAME", "STATUS", "MESSAGE")));
                    for (JsonNode r : requests) {
                        String reqStatus = r.path("status").asText();
                        printlnCountedLocked(String.format(
                                " %-7d %-8d %-14s %-18s %s %s",
                                r.path("joinRequestId").asLong(),
                                r.path("userId").asLong(),
                                r.path("username").asText(),
                                r.path("fullName").asText(),
                                TuiStyle.padCell(reqStatus, 10, style.formatStatus(reqStatus)),
                                style.dim(r.path("message").asText(""))));
                    }
                }
                printRuleLocked();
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

    private void handleGroupInvite(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId = resolvePositiveId(parts, 1, "Group ID: ");
        if (groupId < 0) {
            return;
        }
        String username;
        String message;
        if (parts.length >= 3) {
            username = parts[2];
            message = parts.length >= 4
                    ? String.join(" ", Arrays.copyOfRange(parts, 3, parts.length))
                    : "";
        } else {
            username = promptInput("Username to invite: ");
            if (username == null || username.isBlank()) {
                return;
            }
            message = promptInput("Invite message (optional): ");
            if (message == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        payload.put("username", username.trim());
        payload.put("message", message.trim());
        sendAndPrint("GROUP_INVITE", payload);
    }

    private void handleGroupInviteMine(String[] parts) {
        if (!requireConnected()) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        if (parts.length >= 2 && !parts[1].isBlank()) {
            payload.put("status", parts[1].trim().toUpperCase());
        }
        Envelope response = sendAndPrint("GROUP_INVITE_MINE", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode invites = response.payload().path("invites");
            synchronized (WireLogger.CONSOLE_LOCK) {
                printTableHeaderLocked("My Invites (" + invites.size() + ")");
                if (invites.isEmpty()) {
                    printlnCountedLocked(style.dim(" (none)"));
                } else {
                    printlnCountedLocked(style.header(String.format(
                            " %-9s %-8s %-20s %-18s %-10s %-16s %s",
                            "INVITE_ID", "GROUP_ID", "GROUP_NAME", "MESSAGE", "STATUS", "CREATED",
                            "RESPONDED")));
                    for (JsonNode r : invites) {
                        String invStatus = r.path("status").asText();
                        String created = TIME_FMT.format(Instant.ofEpochMilli(r.path("createdAt").asLong(0L)));
                        printlnCountedLocked(String.format(
                                " %-9d %-8d %-20s %s %s %s %s",
                                r.path("inviteId").asLong(),
                                r.path("groupId").asLong(),
                                r.path("groupName").asText(),
                                style.dim(r.path("message").asText("")),
                                TuiStyle.padCell(invStatus, 10, style.formatStatus(invStatus)),
                                TuiStyle.padCell(created, 16, style.dim(created)),
                                style.dim(formatTimestampOrNull(r.path("respondedAt")))));
                    }
                }
                printRuleLocked();
                System.out.flush();
            }
        }
    }

    private void handleGroupInviteRespond(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long inviteId = resolvePositiveId(parts, 1, "Invite ID: ");
        if (inviteId < 0) {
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
        payload.put("inviteId", inviteId);
        payload.put("decision", decision.trim().toUpperCase());
        Envelope resp = sendAndPrint("GROUP_INVITE_RESPOND", payload);
        if (resp != null && resp.isOk() && "ACCEPT".equals(decision.trim().toUpperCase())) {
            clientState.invalidateGroupCache();
        }
    }

    private void handleGroupInviteCancel(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long inviteId = resolvePositiveId(parts, 1, "Invite ID to cancel: ");
        if (inviteId < 0) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("inviteId", inviteId);
        sendAndPrint("GROUP_INVITE_CANCEL", payload);
    }

    private void handleGroupInviteList(String[] parts) throws IOException {
        if (!requireConnected()) {
            return;
        }
        long groupId;
        int statusIdx;
        if (parts.length >= 2) {
            groupId = resolvePositiveId(parts, 1, "Group ID: ");
            statusIdx = 2;
        } else if (clientState.activeGroupId() != null) {
            groupId = clientState.activeGroupId();
            statusIdx = 1;
        } else {
            groupId = resolvePositiveId(parts, 1, "Group ID: ");
            statusIdx = 2;
        }
        if (groupId < 0) {
            return;
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", groupId);
        if (parts.length > statusIdx && !parts[statusIdx].isBlank()) {
            payload.put("status", parts[statusIdx].trim().toUpperCase());
        }
        Envelope response = sendAndPrint("GROUP_INVITE_LIST", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode invites = response.payload().path("invites");
            synchronized (WireLogger.CONSOLE_LOCK) {
                printTableHeaderLocked("Invites for Group #" + groupId + " (" + invites.size() + ")");
                if (invites.isEmpty()) {
                    printlnCountedLocked(style.dim(" (no matching invites)"));
                } else {
                    printlnCountedLocked(style.header(String.format(
                            " %-9s %-8s %-14s %-18s %-14s %-10s %-16s %s",
                            "INVITE_ID", "USER_ID", "USERNAME", "FULL_NAME", "MESSAGE", "STATUS",
                            "CREATED", "RESPONDED")));
                    for (JsonNode r : invites) {
                        String invStatus = r.path("status").asText();
                        String created = TIME_FMT.format(Instant.ofEpochMilli(r.path("createdAt").asLong(0L)));
                        printlnCountedLocked(String.format(
                                " %-9d %-8d %-14s %-18s %s %s %s %s",
                                r.path("inviteId").asLong(),
                                r.path("inviteeUserId").asLong(),
                                r.path("username").asText(),
                                r.path("fullName").asText(),
                                style.dim(r.path("message").asText("")),
                                TuiStyle.padCell(invStatus, 10, style.formatStatus(invStatus)),
                                TuiStyle.padCell(created, 16, style.dim(created)),
                                style.dim(formatTimestampOrNull(r.path("respondedAt")))));
                    }
                }
                printRuleLocked();
                System.out.flush();
            }
        }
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
                printTableHeaderLocked("Group #" + groupId + " Members (" + members.size() + ")");
                printlnCountedLocked(style.header(String.format(
                        " %-8s %-18s %-22s %s", "USER_ID", "USERNAME", "FULL_NAME", "ROLE")));
                for (JsonNode m : members) {
                    String role = m.path("role").asText();
                    printlnCountedLocked(String.format(
                            " %-8d %-18s %-22s %s",
                            m.path("userId").asLong(),
                            m.path("username").asText(),
                            m.path("fullName").asText(),
                            style.formatRole(role)));
                }
                printRuleLocked();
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
            long sizeBytes = p.path("size").asLong();
            String sizeText = style.isEnabled() && !isDir
                    ? TuiStyle.formatBytes(sizeBytes) + style.dim(" (" + sizeBytes + " bytes)")
                    : sizeBytes + " bytes";
            synchronized (WireLogger.CONSOLE_LOCK) {
                printTableHeaderLocked("Entry Info: " + p.path("path").asText());
                printlnCountedLocked("   Type     : " + (isDir ? style.dir("DIR") : style.cmd("FILE")));
                printlnCountedLocked("   Size     : " + sizeText);
                printlnCountedLocked("   SHA-256  : " + style.dim(p.path("sha256").asText("")));
                printlnCountedLocked("   Author   : " + p.path("author").asText());
                printlnCountedLocked("   Modified : "
                        + TIME_FMT.format(Instant.ofEpochMilli(p.path("modifiedAt").asLong())));
                printRuleLocked();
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
                printTableHeaderLocked("Search Matches (" + matches.size() + ")");
                if (matches.isEmpty()) {
                    printlnCountedLocked(style.dim(" (no matches)"));
                } else {
                    printlnCountedLocked(style.header(String.format(
                            " %-5s %-16s %-6s %-10s %-12s %s",
                            "GID", "GROUP", "TYPE", "SIZE", "AUTHOR", "PATH")));
                    for (JsonNode m : matches) {
                        boolean isDir = m.path("isDir").asBoolean();
                        String typePlain = isDir ? "[DIR]" : "[FILE]";
                        String typeStyled = isDir ? style.dir(typePlain) : style.cmd(typePlain);
                        String sizePlain = isDir ? "-" : formatSizeCell(m.path("size").asLong());
                        String pathText = m.path("path").asText();
                        printlnCountedLocked(String.format(
                                " %-5d %-16s %s %-10s %-12s %s",
                                m.path("groupId").asLong(),
                                m.path("groupName").asText(),
                                TuiStyle.padCell(typePlain, 6, typeStyled),
                                sizePlain,
                                m.path("author").asText(),
                                isDir ? style.dir(pathText) : pathText));
                    }
                }
                printRuleLocked();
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
                    (sent, total) -> reportProgress("[UPLOAD]", sent, total, lastMilestone, false));
            if (res.ok()) {
                printLine(String.format(
                        "%s (%.2f ms) path=%s size=%s chunks=%d overwritten=%s %s",
                        styleClientTag("[CLIENT] UPLOAD OK", true),
                        res.elapsedMs(),
                        style.info(res.remotePath()),
                        formatSizeSummary(res.size()),
                        res.chunksSent(),
                        res.overwritten(),
                        style.dim("sha256=" + res.sha256())));
            } else {
                printLine(String.format(
                        "%s (%.2f ms) %s message=%s",
                        styleClientTag("[CLIENT] UPLOAD ERROR", false),
                        res.elapsedMs(),
                        style.error("code=" + res.errorCode()),
                        res.errorMessage()));
            }
        } catch (IOException e) {
            printError("Upload failed: " + e.getMessage());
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
            printLine(style.warn("[RESUME]") + " Found partial file ("
                    + Files.size(partPath) + " bytes), resuming download...");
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
                        (received, total) -> reportProgress("[DOWNLOAD]", received, total, lastMilestone, true),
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
                    (received, total) -> reportProgress("[DOWNLOAD]", received, total, lastMilestone, false));
            printLine(formatDownloadResult(res));
        } catch (IOException e) {
            printError("Download failed: " + e.getMessage());
        }
    }

    private String formatDownloadResult(TransferManager.DownloadResult res) {
        if (res.ok()) {
            return String.format(
                    "%s (%.2f ms) saved=%s size=%s resumedFrom=%d chunks=%d %s",
                    styleClientTag("[CLIENT] DOWNLOAD VERIFIED OK", true),
                    res.elapsedMs(),
                    style.info(res.localFile().toString()),
                    formatSizeSummary(res.size()),
                    res.resumedFromOffset(),
                    res.chunksReceived(),
                    style.dim("sha256=" + res.sha256()));
        }
        return String.format(
                "%s (%.2f ms) %s message=%s",
                styleClientTag("[CLIENT] DOWNLOAD ERROR", false),
                res.elapsedMs(),
                style.error("code=" + res.errorCode()),
                res.errorMessage());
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

    private void handleEntryCopy(String[] parts) throws IOException {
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

        Envelope resp = sendAndPrint("ENTRY_COPY", payload);
        if (resp != null && resp.isOk()) {
            clientState.invalidateDirectoryCache(clientState.activeGroupId());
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
            printLine(styleClientTag("[CLIENT]", true) + " EVENT_SYNC complete (synced=" + totalApplied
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
            printTableHeaderLocked("Recent Notifications (" + notes.size() + ") | lastEventId="
                    + clientState.lastEventId()
                    + " | Cached Groups=" + groups.size()
                    + (activeGid != null
                    ? " | Active Dir Cache (" + clientState.currentDirPath() + ")="
                    + (cachedDir == null ? "stale" : cachedDir.size() + " items")
                    : ""));
            if (notes.isEmpty()) {
                printlnCountedLocked(style.dim(" (no notifications received yet)"));
            } else {
                for (ClientState.NotificationEntry entry : notes) {
                    String ts = "[" + TIME_FMT.format(Instant.ofEpochMilli(entry.timestampMs())) + "]";
                    printlnCountedLocked(" " + style.dim(ts) + " "
                            + styleNotification("", entry.message()));
                }
            }
            printRuleLocked();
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

    private String renderProgressBar(int pct) {
        int filled = Math.max(0, Math.min(10, pct / 10));
        if (style.isEnabled()) {
            return "[" + style.ok("█".repeat(filled)) + style.dim("░".repeat(10 - filled)) + "]";
        }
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
                printTableHeaderLocked("Group #" + groupId + ":" + canonicalDir + " (" + entries.size() + " items)");
                if (entries.isEmpty()) {
                    printlnCountedLocked(style.dim(" (empty directory)"));
                } else {
                    printlnCountedLocked(style.header(String.format(
                            " %-6s %-12s %-14s %-17s %s", "TYPE", "SIZE", "AUTHOR", "MODIFIED", "NAME")));
                    for (JsonNode e : entries) {
                        boolean isDir = e.path("isDir").asBoolean();
                        String typePlain = isDir ? "[DIR]" : "[FILE]";
                        String typeStyled = isDir ? style.dir(typePlain) : style.cmd(typePlain);
                        String sizeStr = isDir ? "-" : formatSizeCell(e.path("size").asLong());
                        String mod = TIME_FMT.format(Instant.ofEpochMilli(e.path("modifiedAt").asLong()));
                        String name = e.path("name").asText();
                        printlnCountedLocked(String.format(
                                " %s %-12s %-14s %s %s",
                                TuiStyle.padCell(typePlain, 6, typeStyled),
                                sizeStr,
                                e.path("author").asText(),
                                TuiStyle.padCell(mod, 17, style.dim(mod)),
                                isDir ? style.dir(name) : name));
                    }
                }
                printRuleLocked();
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
            if (style.isEnabled() && isTableBackedCommand(cmd)) {
                printLine(styleClientTag("[CLIENT] " + cmd + " OK", true)
                        + style.dim(String.format(" (%.2f ms)", rttMs)));
                return;
            }
            printLine(styleClientTag("[CLIENT] " + cmd + " OK", true)
                    + style.dim(String.format(" (%.2f ms) payload=%s", rttMs, response.payload())));
        } else {
            printLine(styleClientTag("[CLIENT] " + cmd + " ERROR", false)
                    + style.dim(String.format(" (%.2f ms)", rttMs))
                    + " " + style.error("code=" + response.error().code())
                    + " message=" + response.error().message());
        }
    }

    private static boolean isTableBackedCommand(String cmd) {
        return switch (cmd) {
            case "GROUP_LIST", "GROUP_JOIN_MINE", "GROUP_JOIN_LIST",
                 "GROUP_INVITE_MINE", "GROUP_INVITE_LIST",
                 "GROUP_MEMBERS", "DIR_LIST", "ENTRY_INFO", "FILE_SEARCH" -> true;
            default -> false;
        };
    }

    private void printBanner() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            printBannerLocked();
            System.out.flush();
        }
    }

    private void printBannerLocked() {
        printlnCountedLocked(style.dim(BANNER_RULE));
        printlnCountedLocked(style.info(" File Sharing Client (TUI)")
                + style.dim(" | Protocol: v2 LTV over pure TCP"));
        printlnCountedLocked(style.dim(BANNER_RULE));
    }

    private void clearScreenManual() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            finishProgressLineLocked();
            if (style.isEnabled()) {
                System.out.print(TuiStyle.CLEAR_SCREEN);
            }
            printBannerLocked();
            System.out.flush();
        }
    }

    private void handleStatus() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            printTableHeaderLocked("Client Session Status");
            printlnCountedLocked("   State      : " + formatStatusLine());
            printlnCountedLocked("   Notifications: " + clientState.recentNotifications().size()
                    + " | lastEventId=" + clientState.lastEventId()
                    + " | Cached Groups=" + clientState.cachedGroups().size());
            printRuleLocked();
            System.out.flush();
        }
    }

    private void printMenu() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            printlnCountedLocked(style.header("Menu:"));
            printlnCountedLocked("  " + style.warn("[Connection & Auth]"));
            printlnCountedLocked("    " + menuItem("1", "connect [host] [port]", "2", "register [u] [p] [name]",
                    "3", "login [user] [pass]")
                    + style.dim("  (default " + defaultHost + ":" + defaultPort + ")"));
            printlnCountedLocked("    " + menuItem("4", "logout", "5", "passwd [old] [new]", "6", "ping")
                    + "   " + style.dim("7") + " " + style.cmd("disconnect"));
            printlnCountedLocked("  " + style.warn("[Groups & Membership]"));
            printlnCountedLocked("    " + menuItem("8", "groups [ALL|MY_GROUPS]", "9", "gcreate [name] [desc]",
                    "10", "gupdate <gid> <name>"));
            printlnCountedLocked("    " + menuItem("11", "gdelete <gid>", "12", "gjoin [gid] [msg]",
                    "13", "myrequests [status]"));
            printlnCountedLocked("    " + menuItem("14", "jcancel <reqId>", "15", "gpending [gid] [st]",
                    "16", "greview [reqId] [DEC]"));
            printlnCountedLocked("    " + menuItem("17", "gmembers [gid]", "18", "gleave [gid]",
                    "19", "kick <gid> <uid>"));
            printlnCountedLocked("    " + menuItem("20", "transferadmin <gid> <uid>", "21", "use <groupId>", "", ""));
            printlnCountedLocked("    " + menuItem("36", "ginvite <gid> <user> [msg]",
                    "37", "myinvites [status]", "38", "irespond <inviteId> [DEC]"));
            printlnCountedLocked("    " + menuItem("39", "icancel <inviteId>", "40", "ginvites [gid] [st]", "", ""));
            printlnCountedLocked("  " + style.warn("[Files & Transfers]"));
            printlnCountedLocked("    " + menuItem("22", "ls [path]", "23", "cd <path|..|/>",
                    "24", "mkdir <path> [--parents]"));
            printlnCountedLocked("    " + menuItem("25", "info <path>", "26", "search [q] [gid] [t] [a]",
                    "27", "upload <loc> [rem] [--overwrite]"));
            printlnCountedLocked("    " + menuItem("28", "download <rem> [loc] [--async]", "29", "dabort <transferId>",
                    "30", "rename <path> <newName>"));
            printlnCountedLocked("    " + menuItem("31", "mv <path> <destPath>", "32", "del <path> [recursive]",
                    "35", "cp <path> <destPath>"));
            printlnCountedLocked("  " + style.warn("[Sync & View]"));
            printlnCountedLocked("    " + menuItem("33", "sync [afterId] [limit]", "34", "events",
                    "0", "quit")
                    + "   " + style.cmd("help") + " | " + style.cmd("pwd") + " | " + style.cmd("clear"));
            System.out.flush();
        }
    }

    private String menuItem(String n1, String c1, String n2, String c2, String n3, String c3) {
        StringBuilder sb = new StringBuilder(96);
        sb.append(formatMenuEntry(n1, c1, 31));
        if (!c2.isEmpty()) {
            sb.append(formatMenuEntry(n2, c2, 27));
        }
        if (!c3.isEmpty()) {
            sb.append(formatMenuEntry(n3, c3, 0));
        }
        return sb.toString();
    }

    private String formatMenuEntry(String num, String cmdSpec, int totalWidth) {
        int spaceIdx = cmdSpec.indexOf(' ');
        String name = spaceIdx < 0 ? cmdSpec : cmdSpec.substring(0, spaceIdx);
        String args = spaceIdx < 0 ? "" : cmdSpec.substring(spaceIdx);
        String plain = String.format("%2s %s", num, cmdSpec);
        String styled = String.format("%s %s%s",
                style.dim(String.format("%2s", num)),
                style.cmd(name),
                style.dim(args));
        return totalWidth > 0 ? TuiStyle.padCell(plain, totalWidth, styled) : styled;
    }

    private String formatStatusLine() {
        ConnectionState st = connection.state();
        if (st == ConnectionState.DISCONNECTED) {
            return "[State: " + style.formatStatus("DISCONNECTED") + "]";
        }
        String endpoint = connection.host() + ":" + connection.port();
        if (clientState.isAuthenticated()) {
            StringBuilder sb = new StringBuilder();
            sb.append("[State: ").append(style.formatStatus(st.name())).append(' ')
                    .append(style.dim(endpoint))
                    .append(" | user=").append(style.info(clientState.username()))
                    .append(' ').append(style.dim("(id=" + clientState.userId() + ")"));
            if (clientState.activeGroupId() != null) {
                sb.append(" | group=").append(style.warn("#" + clientState.activeGroupId()))
                        .append(" dir=").append(style.dir(clientState.currentDirPath()));
            }
            sb.append(']');
            return sb.toString();
        }
        return "[State: " + style.formatStatus(st.name()) + " " + style.dim(endpoint)
                + " | " + style.dim("guest") + "]";
    }

    private String formatPromptOnly() {
        return style.info("client> ");
    }

    private void printStatusPrompt() {
        String status = formatStatusLine();
        synchronized (WireLogger.CONSOLE_LOCK) {
            finishProgressLineLocked();
            printlnCountedLocked(status);
            System.out.print(formatPromptOnly());
            System.out.flush();
        }
    }

    private String promptInput(String label) throws IOException {
        synchronized (WireLogger.CONSOLE_LOCK) {
            finishProgressLineLocked();
            System.out.print(style.bold(label));
            System.out.flush();
        }
        return reader.readLine();
    }

    private String promptPassword(String label) throws IOException {
        if (passwordMaskingAllowed) {
            Console console = System.console();
            if (console != null) {
                synchronized (WireLogger.CONSOLE_LOCK) {
                    finishProgressLineLocked();
                    System.out.print(style.bold(label));
                    System.out.flush();
                }
                char[] chars = console.readPassword();
                if (chars == null) {
                    return null;
                }
                String value = new String(chars);
                Arrays.fill(chars, '\0');
                return value;
            }
        }
        return promptInput(label);
    }

    private void reportProgress(String tag, long transferred, long total, int[] lastMilestone, boolean async) {
        int pct = total <= 0 ? 100 : (int) Math.min(100L, (transferred * 100L) / total);
        if (style.isEnabled() && !async) {
            int bucket = pct / 5;
            if (pct < 100 && bucket <= lastMilestone[0]) {
                return;
            }
            if (pct == 100 && lastMilestone[0] == 20) {
                return;
            }
            lastMilestone[0] = pct == 100 ? 20 : bucket;
            String bar = renderProgressBar(pct);
            String pctText = pct >= 100 ? style.ok(pct + "%") : style.info(pct + "%");
            String text = String.format("%s %s %s %s",
                    style.info(tag),
                    bar,
                    pctText,
                    style.dim("(" + TuiStyle.formatBytes(transferred) + " / " + TuiStyle.formatBytes(total) + ")"));
            synchronized (WireLogger.CONSOLE_LOCK) {
                if (activeProgressLine) {
                    System.out.print(TuiStyle.CLEAR_LINE + text);
                } else {
                    System.out.print(text);
                    activeProgressLine = true;
                }
                if (pct >= 100) {
                    System.out.println();
                    activeProgressLine = false;
                }
                System.out.flush();
            }
            return;
        }

        int bucket = pct / 25;
        if (bucket > lastMilestone[0]) {
            lastMilestone[0] = bucket;
            String line = String.format(
                    "%s %s %d%% (%d/%d bytes)",
                    style.info(tag), renderProgressBar(pct), pct, transferred, total);
            if (async) {
                printAsyncLine(line);
            } else {
                printLine(line);
            }
        }
    }

    private void printError(String message) {
        printLine(style.error("[CLIENT ERROR]") + " " + message);
    }

    private String styleClientTag(String tag, boolean ok) {
        return ok ? style.ok(tag) : style.error(tag);
    }

    private String styleNotification(String eventName, String plainMessage) {
        if (!style.isEnabled()) {
            return plainMessage;
        }
        String out = plainMessage;
        if (out.startsWith("[NOTIFICATION]")) {
            out = style.accent("[NOTIFICATION]") + out.substring("[NOTIFICATION]".length());
        } else if (out.startsWith("[EVENT <-]")) {
            out = style.info("[EVENT <-]") + out.substring("[EVENT <-]".length());
        }
        if ("JOIN_ACCEPTED".equals(eventName) || "INVITE_ACCEPTED".equals(eventName)) {
            out = out.replace("ACCEPTED", style.ok("ACCEPTED"));
        } else if ("JOIN_REJECTED".equals(eventName) || "INVITE_REJECTED".equals(eventName)) {
            out = out.replace("REJECTED", style.error("REJECTED"));
        } else if ("TRANSFER_FAILED".equals(eventName)) {
            out = out.replace("Transfer failed", style.error("Transfer failed"));
        } else if ("GROUP_DELETED".equals(eventName) || "GROUP_ENTRY_DELETED".equals(eventName)
                || "GROUP_MEMBER_REMOVED".equals(eventName)) {
            out = out.replace("deleted", style.warn("deleted"))
                    .replace("removed", style.warn("removed"));
        }
        return out;
    }

    private String formatSizeCell(long bytes) {
        return style.isEnabled() ? TuiStyle.formatBytes(bytes) : Long.toString(bytes);
    }

    private String formatTimestampOrNull(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "-";
        }
        return TIME_FMT.format(Instant.ofEpochMilli(node.asLong()));
    }

    private String formatSizeSummary(long bytes) {
        return style.isEnabled() ? TuiStyle.formatBytes(bytes) : Long.toString(bytes);
    }

    private void printTableHeaderLocked(String title) {
        finishProgressLineLocked();
        printRuleLocked();
        printlnCountedLocked(style.info(" " + title));
        printRuleLocked();
    }

    private void printRuleLocked() {
        printlnCountedLocked(style.dim(RULE_LINE));
    }

    private void printlnCountedLocked(String line) {
        System.out.println(line);
    }

    private void finishProgressLineLocked() {
        if (activeProgressLine) {
            System.out.println();
            activeProgressLine = false;
        }
    }

    private String applyFallbackPrefixStyle(String msg) {
        if (!style.isEnabled() || msg == null || msg.contains("\u001B")) {
            return msg;
        }
        if (msg.startsWith("[CLIENT ERROR]")) {
            return style.error("[CLIENT ERROR]") + msg.substring("[CLIENT ERROR]".length());
        }
        if (msg.startsWith("[CLIENT]")) {
            return style.info("[CLIENT]") + msg.substring("[CLIENT]".length());
        }
        return msg;
    }

    private void printLine(String msg) {
        String styledMsg = applyFallbackPrefixStyle(msg);
        synchronized (WireLogger.CONSOLE_LOCK) {
            finishProgressLineLocked();
            printlnCountedLocked(styledMsg);
            System.out.flush();
        }
    }

    private void printAsyncLine(String msg) {
        String styledMsg = applyFallbackPrefixStyle(msg);
        synchronized (WireLogger.CONSOLE_LOCK) {
            finishProgressLineLocked();
            if (awaitingCommandPrompt) {
                if (style.isEnabled()) {
                    System.out.print(TuiStyle.CLEAR_LINE);
                    printlnCountedLocked(styledMsg);
                    System.out.print(formatPromptOnly());
                } else {
                    System.out.println();
                    System.out.println(styledMsg);
                    System.out.print("client> ");
                }
            } else {
                printlnCountedLocked(styledMsg);
            }
            System.out.flush();
        }
    }

    private record Endpoint(String host, int port) {
    }
}
