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
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Interactive console TUI for the File Sharing Client.
 *
 * <p>Synchronizes terminal rendering on {@link WireLogger#CONSOLE_LOCK} so mandatory
 * TX/RX wire traces and unsolicited push events print cleanly alongside prompts.
 */
public final class ClientTui {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final ServerConnection connection;
    private final ClientState clientState;
    private final TransferManager transferManager;
    private final String defaultHost;
    private final int defaultPort;
    private final BufferedReader reader;
    private final ExecutorService refreshExecutor;
    private volatile boolean awaitingCommandPrompt = false;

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
                    case "5", "ping" -> handlePing();
                    case "6", "unknown" -> handleUnknownCommand(parts);
                    case "7", "disconnect" -> handleDisconnect();
                    case "8", "groups" -> handleGroupList(parts);
                    case "9", "gcreate" -> handleGroupCreate(parts);
                    case "10", "gjoin" -> handleGroupJoinReq(parts);
                    case "11", "gpending" -> handleGroupPending(parts);
                    case "12", "greview" -> handleGroupReview(parts);
                    case "13", "gmembers" -> handleGroupMembers(parts);
                    case "14", "gleave" -> handleGroupLeave(parts);
                    case "15", "use" -> handleUseGroup(parts);
                    case "16", "ls" -> handleDirList(parts);
                    case "17", "cd" -> handleChangeDir(parts);
                    case "18", "mkdir" -> handleDirCreate(parts);
                    case "19", "info" -> handleFileInfo(parts);
                    case "20", "upload" -> handleUpload(parts);
                    case "21", "download" -> handleDownload(parts);
                    case "22", "frename" -> handleAdminRename(parts, false);
                    case "23", "drename" -> handleAdminRename(parts, true);
                    case "24", "fdelete" -> handleFileDelete(parts);
                    case "25", "ddelete" -> handleDirDelete(parts);
                    case "26", "events", "notif" -> handleEvents();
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
        }
    }

    private void handleServerEvent(Envelope env) {
        JsonNode p = env.payload();
        String eventName = env.event();
        String formatted = switch (eventName) {
            case "JOIN_REQUESTED" -> String.format(
                    "[NOTIFICATION] New join request #%d for group #%d (%s) from %s: \"%s\"",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("applicantUsername").asText(),
                    p.path("message").asText(""));
            case "JOIN_ACCEPTED" -> {
                clientState.invalidateGroupCache();
                scheduleGroupCacheRefresh();
                yield String.format(
                        "[NOTIFICATION] Your join request #%d for group #%d (%s) was ACCEPTED!",
                        p.path("joinRequestId").asLong(),
                        p.path("groupId").asLong(),
                        p.path("groupName").asText());
            }
            case "JOIN_REJECTED" -> {
                clientState.invalidateGroupCache();
                yield String.format(
                        "[NOTIFICATION] Your join request #%d for group #%d (%s) was REJECTED.",
                        p.path("joinRequestId").asLong(),
                        p.path("groupId").asLong(),
                        p.path("groupName").asText());
            }
            case "GROUP_DIR_CREATED" -> {
                long gid = p.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                scheduleActiveDirectoryRefresh(gid);
                yield String.format(
                        "[NOTIFICATION] Group #%d new folder '%s' created by %s.",
                        gid, p.path("path").asText(), p.path("byUser").asText());
            }
            case "GROUP_FILE_ADDED" -> {
                long gid = p.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                scheduleActiveDirectoryRefresh(gid);
                yield String.format(
                        "[NOTIFICATION] Group #%d new file '%s' (%d bytes) uploaded by %s.",
                        gid, p.path("path").asText(), p.path("size").asLong(), p.path("byUser").asText());
            }
            case "GROUP_FILE_RENAMED" -> {
                long gid = p.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                scheduleActiveDirectoryRefresh(gid);
                yield String.format(
                        "[NOTIFICATION] Group #%d file renamed '%s' -> '%s' by %s.",
                        gid, p.path("oldPath").asText(), p.path("newPath").asText(), p.path("byUser").asText());
            }
            case "GROUP_DIR_RENAMED" -> {
                long gid = p.path("groupId").asLong();
                String oldPath = p.path("oldPath").asText();
                String newPath = p.path("newPath").asText();
                clientState.applyDirRename(gid, oldPath, newPath);
                scheduleActiveDirectoryRefresh(gid);
                yield String.format(
                        "[NOTIFICATION] Group #%d folder renamed '%s' -> '%s' by %s.",
                        gid, oldPath, newPath, p.path("byUser").asText());
            }
            case "GROUP_FILE_DELETED" -> {
                long gid = p.path("groupId").asLong();
                clientState.invalidateDirectoryCache(gid);
                scheduleActiveDirectoryRefresh(gid);
                yield String.format(
                        "[NOTIFICATION] Group #%d file '%s' deleted by %s.",
                        gid, p.path("path").asText(), p.path("byUser").asText());
            }
            case "GROUP_DIR_DELETED" -> {
                long gid = p.path("groupId").asLong();
                String delPath = p.path("path").asText();
                clientState.applyDirDelete(gid, delPath);
                scheduleActiveDirectoryRefresh(gid);
                yield String.format(
                        "[NOTIFICATION] Group #%d folder '%s' deleted by %s.",
                        gid, delPath, p.path("byUser").asText());
            }
            default -> "[EVENT <-] " + eventName + " payload=" + p;
        };

        clientState.recordNotification(eventName, formatted);
        printAsyncLine(formatted);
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
                payload.put("dirPath", targetDir);
                Envelope response = connection.sendRequest("DIR_LIST", payload);
                if (response != null && response.isOk() && response.payload() != null) {
                    String canonical = response.payload().path("dirPath").asText(targetDir);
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
            printLine("[CLIENT] Connected to " + host + ":" + port);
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

    private void handlePing() {
        if (!requireConnected()) {
            return;
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("timestamp", System.currentTimeMillis());
        sendAndPrint("HEARTBEAT_PING", payload);
    }

    private void handleUnknownCommand(String[] parts) {
        if (!requireConnected()) {
            return;
        }
        String cmdName = parts.length >= 2 ? parts[1] : "NOOP_TEST";
        sendAndPrint(cmdName, JsonCodec.newObject());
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
                                g.path("name").asText(),
                                g.path("role").asText(),
                                g.path("adminName").asText(),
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
        Envelope response = sendAndPrint("GROUP_JOIN_LIST", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode requests = response.payload().path("requests");
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" Pending Join Requests for Group #" + groupId + " (" + requests.size() + ")");
                System.out.println("----------------------------------------------------------------------------");
                if (requests.isEmpty()) {
                    System.out.println(" (no pending requests)");
                } else {
                    System.out.printf(" %-7s %-8s %-16s %-20s %s%n", "REQ_ID", "USER_ID", "USERNAME", "FULL_NAME", "MESSAGE");
                    for (JsonNode r : requests) {
                        System.out.printf(
                                " %-7d %-8d %-16s %-20s %s%n",
                                r.path("joinRequestId").asLong(),
                                r.path("userId").asLong(),
                                r.path("username").asText(),
                                r.path("fullName").asText(),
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
            clientState.setCurrentDirPath(response.payload().path("dirPath").asText(targetPath));
        }
    }

    private void handleDirCreate(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String dirName;
        String parentPath = clientState.currentDirPath();
        if (parts.length >= 2) {
            dirName = parts[1];
            if (parts.length >= 3) {
                parentPath = resolveClientPath(parts[2], false);
            }
        } else {
            dirName = promptInput("New folder name: ");
            if (dirName == null) {
                return;
            }
        }

        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("parentPath", parentPath);
        payload.put("dirName", dirName.trim());
        sendAndPrint("DIR_CREATE", payload);
    }

    private void handleFileInfo(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawPath;
        if (parts.length >= 2) {
            rawPath = parts[1];
        } else {
            rawPath = promptInput("File path: ");
            if (rawPath == null) {
                return;
            }
        }
        String resolvedPath = resolveClientPath(rawPath.trim(), false);
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("filePath", resolvedPath);

        Envelope response = sendAndPrint("FILE_INFO", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode p = response.payload();
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println("----------------------------------------------------------------------------");
                System.out.println(" File Info: " + p.path("path").asText());
                System.out.println("   Size     : " + p.path("size").asLong() + " bytes");
                System.out.println("   SHA-256  : " + p.path("sha256").asText());
                System.out.println("   Author   : " + p.path("author").asText());
                System.out.println("   Modified : "
                        + TIME_FMT.format(Instant.ofEpochMilli(p.path("timestamp").asLong())));
                System.out.println("----------------------------------------------------------------------------");
                System.out.flush();
            }
        }
    }

    private void handleUpload(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawLocal;
        String rawRemote;
        if (parts.length >= 2) {
            rawLocal = parts[1];
            rawRemote = parts.length >= 3 ? parts[2] : "";
        } else {
            rawLocal = promptInput("Local file path: ");
            if (rawLocal == null || rawLocal.isBlank()) {
                return;
            }
            rawRemote = promptInput("Remote path in group (Enter = current dir + filename): ");
            if (rawRemote == null) {
                return;
            }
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
                        "[CLIENT] UPLOAD OK (%.2f ms) path=%s size=%d chunks=%d sha256=%s",
                        res.elapsedMs(), res.remotePath(), res.size(), res.chunksSent(), res.sha256()));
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
        String rawRemote;
        String rawLocal;
        if (parts.length >= 2) {
            rawRemote = parts[1];
            rawLocal = parts.length >= 3 ? parts[2] : "";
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
        String fileName = Path.of(remotePath).getFileName().toString();
        Path localDest;
        if (rawLocal.isBlank()) {
            localDest = Path.of("client", "downloads", fileName);
        } else {
            Path candidate = Path.of(rawLocal.trim());
            localDest = Files.isDirectory(candidate) ? candidate.resolve(fileName) : candidate;
        }
        localDest = localDest.toAbsolutePath().normalize();
        Path partPath = localDest.resolveSibling(localDest.getFileName().toString() + ".part");
        if (Files.exists(partPath)) {
            printLine("[RESUME] Found partial file (" + Files.size(partPath) + " bytes), resuming download...");
        }

        final int[] lastMilestone = {-1};
        try {
            TransferManager.DownloadResult res = transferManager.downloadFile(
                    connection,
                    clientState.activeGroupId(),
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
            if (res.ok()) {
                printLine(String.format(
                        "[CLIENT] DOWNLOAD VERIFIED OK (%.2f ms) saved=%s size=%d resumedFrom=%d chunks=%d sha256=%s",
                        res.elapsedMs(),
                        res.localFile(),
                        res.size(),
                        res.resumedFromOffset(),
                        res.chunksReceived(),
                        res.sha256()));
            } else {
                printLine(String.format(
                        "[CLIENT] DOWNLOAD ERROR (%.2f ms) code=%s message=%s",
                        res.elapsedMs(), res.errorCode(), res.errorMessage()));
            }
        } catch (IOException e) {
            printLine("[CLIENT ERROR] Download failed: " + e.getMessage());
        }
    }

    private void handleAdminRename(String[] parts, boolean isDir) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String label = isDir ? "folder" : "file";
        String rawPath;
        String newName;
        if (parts.length >= 3) {
            rawPath = parts[1];
            newName = parts[2];
        } else {
            rawPath = promptInput("Target " + label + " path: ");
            if (rawPath == null || rawPath.isBlank()) {
                return;
            }
            newName = promptInput("New " + label + " name: ");
            if (newName == null || newName.isBlank()) {
                return;
            }
        }

        String resolved = resolveClientPath(rawPath.trim(), false);
        String cmd = isDir ? "DIR_RENAME" : "FILE_RENAME";
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put(isDir ? "path" : "filePath", resolved);
        payload.put("newName", newName.trim());

        Envelope resp = sendAndPrint(cmd, payload);
        if (isDir && resp != null && resp.isOk() && resp.payload() != null) {
            String oldPath = resp.payload().path("oldPath").asText("");
            String updatedPath = resp.payload().path("newPath").asText("");
            clientState.applyDirRename(clientState.activeGroupId(), oldPath, updatedPath);
        } else if (resp != null && resp.isOk()) {
            clientState.invalidateDirectoryCache(clientState.activeGroupId());
        }
    }

    private void handleFileDelete(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawPath;
        if (parts.length >= 2) {
            rawPath = parts[1];
        } else {
            rawPath = promptInput("File path to delete: ");
            if (rawPath == null || rawPath.isBlank()) {
                return;
            }
        }
        ObjectNode payload = JsonCodec.newObject();
        payload.put("groupId", clientState.activeGroupId());
        payload.put("filePath", resolveClientPath(rawPath.trim(), false));
        sendAndPrint("FILE_DELETE", payload);
    }

    private void handleDirDelete(String[] parts) throws IOException {
        if (!requireActiveGroup()) {
            return;
        }
        String rawPath;
        boolean recursive = false;
        if (parts.length >= 2) {
            rawPath = parts[1];
            if (parts.length >= 3) {
                recursive = Boolean.parseBoolean(parts[2]);
            }
        } else {
            rawPath = promptInput("Folder path to delete: ");
            if (rawPath == null || rawPath.isBlank()) {
                return;
            }
            String recInput = promptInput("Recursive delete? [true/false, default false]: ");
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

        Envelope resp = sendAndPrint("DIR_DELETE", payload);
        if (resp != null && resp.isOk()) {
            clientState.applyDirDelete(clientState.activeGroupId(), resolved);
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
            System.out.println(" Recent Notifications (" + notes.size() + ") | Cached Groups="
                    + groups.size()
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
                    g.path("name").asText(),
                    g.path("description").asText(""),
                    g.path("role").asText(""),
                    g.path("adminName").asText("")));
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
                    e.path("modified").asLong(),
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
        payload.put("dirPath", dirPath);

        Envelope response = sendAndPrint("DIR_LIST", payload);
        if (response != null && response.isOk() && response.payload() != null) {
            JsonNode entries = response.payload().path("entries");
            String canonicalDir = response.payload().path("dirPath").asText(dirPath);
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
                        String mod = TIME_FMT.format(Instant.ofEpochMilli(e.path("modified").asLong()));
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
            printLine("[CLIENT] No active group selected. Run '15' or 'use <groupId>' first.");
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
            printResponseSummary(response, rttMs);
            return response;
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

    private void printResponseSummary(Envelope response, double rttMs) {
        if (response.isOk()) {
            printLine(String.format(
                    "[CLIENT] %s OK (%.2f ms) payload=%s",
                    response.cmd(),
                    rttMs,
                    response.payload()));
        } else {
            printLine(String.format(
                    "[CLIENT] %s ERROR (%.2f ms) code=%s message=%s",
                    response.cmd(),
                    rttMs,
                    response.error().code(),
                    response.error().message()));
        }
    }

    private void printBanner() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("============================================================================");
            System.out.println(" File Sharing Client (TUI) | Protocol: v1 LTV over pure TCP");
            System.out.println("============================================================================");
            System.out.flush();
        }
    }

    private void printMenu() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("Menu:");
            System.out.println("  1  | connect [host] [port]                - Connect (default "
                    + defaultHost + ":" + defaultPort + ")");
            System.out.println("  2  | register [user] [pass] [fullName]    - Register a new account");
            System.out.println("  3  | login [user] [pass]                  - Log in to account");
            System.out.println("  4  | logout                               - Log out of current session");
            System.out.println("  5  | ping                                 - Send HEARTBEAT_PING");
            System.out.println("  6  | unknown [cmd]                        - Test unsupported command error");
            System.out.println("  7  | disconnect                           - Close TCP connection");
            System.out.println("  8  | groups [ALL|MY_GROUPS]               - List sharing groups");
            System.out.println("  9  | gcreate [name] [description]         - Create a group (become Admin)");
            System.out.println("  10 | gjoin [groupId] [message]            - Request to join a group");
            System.out.println("  11 | gpending [groupId]                   - View pending requests (Admin)");
            System.out.println("  12 | greview [reqId] [ACCEPT|REJECT]      - Review join request (Admin)");
            System.out.println("  13 | gmembers [groupId]                   - List group members");
            System.out.println("  14 | gleave [groupId]                     - Leave a group");
            System.out.println("  15 | use <groupId>                        - Enter group workspace & list '/'");
            System.out.println("  16 | ls [dirPath]                         - List directory entries");
            System.out.println("  17 | cd <path|..|/>                       - Navigate directory");
            System.out.println("  18 | mkdir <dirName> [parentPath]         - Create subfolder");
            System.out.println("  19 | info <filePath>                      - Show file metadata & SHA-256");
            System.out.println("  20 | upload <localPath> [remotePath]      - Upload file via Type 0x01 chunks");
            System.out.println("  21 | download <remotePath> [localPath]    - Download & verify (auto-resumes .part)");
            System.out.println("  22 | frename <filePath> <newName>       - Rename file (Admin only)");
            System.out.println("  23 | drename <dirPath> <newName>        - Rename folder (Admin only)");
            System.out.println("  24 | fdelete <filePath>                 - Delete file (Admin only)");
            System.out.println("  25 | ddelete <dirPath> [true|false]     - Delete folder (Admin only)");
            System.out.println("  26 | events                             - Show recent notifications & cache state");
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
}
