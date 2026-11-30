package com.fileshare.client.tui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.ConnectionState;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Interactive console TUI for the File Sharing Client.
 *
 * <p>Synchronizes terminal rendering on {@link WireLogger#CONSOLE_LOCK} so mandatory
 * TX/RX wire traces and unsolicited push events print cleanly alongside prompts.
 */
public final class ClientTui {

    private final ServerConnection connection;
    private final ClientState clientState;
    private final String defaultHost;
    private final int defaultPort;
    private final BufferedReader reader;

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
        this.defaultHost = Objects.requireNonNull(defaultHost, "defaultHost");
        this.defaultPort = defaultPort;
        this.reader = Objects.requireNonNull(reader, "reader");

        this.connection.setEventListener(this::handleServerEvent);
        this.connection.setDisconnectListener(reason -> {
            clientState.clear();
            printLine("[CLIENT] Disconnected from server (" + reason + ")");
        });
    }

    public void run() throws IOException {
        printBanner();
        printMenu();

        while (true) {
            printStatusPrompt();
            String line = reader.readLine();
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
    }

    private void handleServerEvent(Envelope env) {
        JsonNode p = env.payload();
        String eventName = env.event();
        switch (eventName) {
            case "JOIN_REQUESTED" -> printLine(String.format(
                    "[NOTIFICATION] New join request #%d for group #%d (%s) from %s: \"%s\"",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText(),
                    p.path("applicantUsername").asText(),
                    p.path("message").asText("")));
            case "JOIN_ACCEPTED" -> printLine(String.format(
                    "[NOTIFICATION] Your join request #%d for group #%d (%s) was ACCEPTED!",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText()));
            case "JOIN_REJECTED" -> printLine(String.format(
                    "[NOTIFICATION] Your join request #%d for group #%d (%s) was REJECTED.",
                    p.path("joinRequestId").asLong(),
                    p.path("groupId").asLong(),
                    p.path("groupName").asText()));
            default -> printLine("[EVENT <-] " + eventName + " payload=" + p);
        }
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
        sendAndPrint("GROUP_LEAVE", payload);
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
            status = "[State: " + st + " " + connection.host() + ":" + connection.port()
                    + " | user=" + clientState.username() + " (id=" + clientState.userId() + ")]";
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
}
