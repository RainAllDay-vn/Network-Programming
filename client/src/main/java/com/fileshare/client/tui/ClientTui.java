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

        this.connection.setEventListener(env -> printLine(
                "[EVENT <-] " + env.event() + " payload=" + env.payload()));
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
                port = parsePortOrInvalid(parts[2]);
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
                port = parsePortOrInvalid(portInput.trim());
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

        try {
            long startNanos = System.nanoTime();
            Envelope response = connection.sendRequest("AUTH_REGISTER", payload);
            double rttMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            printResponseSummary(response, rttMs);
            if (response.isOk()) {
                printLine("[CLIENT] Account created. Use 'login' to sign in.");
            }
        } catch (IOException e) {
            printLine("[CLIENT ERROR] AUTH_REGISTER failed: " + e.getMessage());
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

        try {
            long startNanos = System.nanoTime();
            Envelope response = connection.sendRequest("AUTH_LOGIN", payload);
            double rttMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            printResponseSummary(response, rttMs);
            if (response.isOk() && response.payload() != null) {
                JsonNode p = response.payload();
                long userId = p.path("userId").asLong(-1L);
                String respUser = p.path("username").asText(username.trim());
                String respFullName = p.path("fullName").asText("");
                clientState.setUser(userId, respUser, respFullName);
                connection.setAuthenticated(true);
            }
        } catch (IOException e) {
            printLine("[CLIENT ERROR] AUTH_LOGIN failed: " + e.getMessage());
        }
    }

    private void handleLogout() {
        if (!requireConnected()) {
            return;
        }
        try {
            long startNanos = System.nanoTime();
            Envelope response = connection.sendRequest("AUTH_LOGOUT", JsonCodec.newObject());
            double rttMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            printResponseSummary(response, rttMs);
            if (response.isOk()) {
                clientState.clear();
                connection.setAuthenticated(false);
            }
        } catch (IOException e) {
            printLine("[CLIENT ERROR] AUTH_LOGOUT failed: " + e.getMessage());
        }
    }

    private void handlePing() {
        if (!requireConnected()) {
            return;
        }
        try {
            long startNanos = System.nanoTime();
            ObjectNode payload = JsonCodec.newObject();
            payload.put("timestamp", System.currentTimeMillis());

            Envelope response = connection.sendRequest("HEARTBEAT_PING", payload);
            double rttMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            printResponseSummary(response, rttMs);
        } catch (IOException e) {
            printLine("[CLIENT ERROR] HEARTBEAT_PING failed: " + e.getMessage());
        }
    }

    private void handleUnknownCommand(String[] parts) {
        if (!requireConnected()) {
            return;
        }
        String cmdName = parts.length >= 2 ? parts[1] : "NOOP_TEST";
        try {
            long startNanos = System.nanoTime();
            Envelope response = connection.sendRequest(cmdName, JsonCodec.newObject());
            double rttMs = (System.nanoTime() - startNanos) / 1_000_000.0;
            printResponseSummary(response, rttMs);
        } catch (IOException e) {
            printLine("[CLIENT ERROR] Request failed: " + e.getMessage());
        }
    }

    private void handleDisconnect() {
        if (!connection.isConnected()) {
            printLine("[CLIENT] Not currently connected.");
            return;
        }
        connection.disconnect();
    }

    private boolean requireConnected() {
        if (!connection.isConnected()) {
            printLine("[CLIENT] Not connected. Run '1' or 'connect' first.");
            return false;
        }
        return true;
    }

    private int parsePortOrInvalid(String rawPort) {
        try {
            int p = Integer.parseInt(rawPort);
            if (p < 1 || p > 65535) {
                printLine("[CLIENT ERROR] Port must be between 1 and 65535.");
                return -1;
            }
            return p;
        } catch (NumberFormatException e) {
            printLine("[CLIENT ERROR] Invalid port number: " + rawPort);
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
            System.out.println("  1 | connect [host] [port]                - Connect (default "
                    + defaultHost + ":" + defaultPort + ")");
            System.out.println("  2 | register [user] [pass] [fullName]    - Register a new account");
            System.out.println("  3 | login [user] [pass]                  - Log in to account");
            System.out.println("  4 | logout                               - Log out of current session");
            System.out.println("  5 | ping                                 - Send HEARTBEAT_PING");
            System.out.println("  6 | unknown [cmd]                        - Test unsupported command error");
            System.out.println("  7 | disconnect                           - Close TCP connection");
            System.out.println("  help                                     - Show this menu");
            System.out.println("  0 | quit                                 - Exit client");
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
