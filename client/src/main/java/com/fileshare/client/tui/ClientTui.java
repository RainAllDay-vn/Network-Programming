package com.fileshare.client.tui;

import com.fileshare.client.net.ConnectionState;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;
import com.fileshare.client.transfer.TransferManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
    private final Console console;
    private final Map<String, Command> commands = new HashMap<>();
    private final List<String> menu = new ArrayList<>();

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

        TransferManager transfers = new TransferManager(connection, message -> printLine("[TRANSFER] " + message));
        this.connection.setEventListener(env -> {
            printLine("[EVENT <-] " + env.event() + " payload=" + env.payload());
            transfers.onEvent(env);
        });
        this.connection.setDisconnectListener(reason -> {
            clientState.clear();
            printLine("[CLIENT] Disconnected from server (" + reason + ")");
        });

        this.console = new Console(connection, reader);
        section("Connection");
        add("connect [host] [port]", "Connect (default " + defaultHost + ":" + defaultPort + ")",
                this::handleConnect, "1");
        add("disconnect", "Close TCP connection", args -> handleDisconnect(), "7");
        add("unknown [cmd]", "Test unsupported command error", this::handleUnknownCommand, "6");
        new AccountCommands(console, clientState).register(this);
        new GroupCommands(console, clientState).register(this);
        new FileCommands(console, clientState).register(this);
        new TransferCommands(console, clientState, transfers).register(this);
    }

    void section(String title) {
        menu.add(title + ":");
    }

    /** Registers a command under the first word of {@code usage} and any aliases. */
    void add(String usage, String help, Command command, String... aliases) {
        commands.put(usage.split(" ")[0], command);
        for (String alias : aliases) {
            commands.put(alias, command);
        }
        String key = aliases.length > 0 ? aliases[0] + " | " : "    ";
        menu.add(String.format("  %s%-38s %s", key, usage, help));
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

            try {
                String[] parts = CommandLine.split(trimmed);
                String action = parts[0].toLowerCase(Locale.ROOT);
                if (action.equals("help") || action.equals("h") || action.equals("?")) {
                    printMenu();
                    continue;
                }
                if (action.equals("0") || action.equals("quit") || action.equals("exit") || action.equals("q")) {
                    break;
                }
                Command command = commands.get(action);
                if (command == null) {
                    printLine("[CLIENT] Unknown option '" + trimmed + "'. Type 'help' for menu.");
                } else {
                    command.run(parts);
                }
            } catch (IOException | UncheckedIOException | IllegalArgumentException e) {
                printLine("[CLIENT ERROR] " + e.getMessage());
            }
        }
        if (connection.isConnected()) {
            connection.disconnect();
        }
        printLine("[CLIENT] Bye.");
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

    private void handleUnknownCommand(String[] parts) throws IOException {
        console.call(parts.length >= 2 ? parts[1] : "NOOP_TEST", Console.payload());
    }

    private void handleDisconnect() {
        if (!connection.isConnected()) {
            printLine("[CLIENT] Not currently connected.");
            return;
        }
        connection.disconnect();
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
            System.out.println("Menu (quote arguments that contain spaces):");
            menu.forEach(System.out::println);
            System.out.println("  help                                         Show this menu");
            System.out.println("  0 | quit                                     Exit client");
            System.out.flush();
        }
    }

    private void printStatusPrompt() {
        ConnectionState st = connection.state();
        final String status;
        if (st == ConnectionState.DISCONNECTED) {
            status = "[State: DISCONNECTED]";
        } else if (clientState.isAuthenticated()) {
            String place = clientState.groupId() == 0
                    ? ""
                    : " | group #" + clientState.groupId() + ":" + clientState.directory();
            status = "[State: " + st + " " + connection.host() + ":" + connection.port()
                    + " | user=" + clientState.username() + " (id=" + clientState.userId() + ")" + place + "]";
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
