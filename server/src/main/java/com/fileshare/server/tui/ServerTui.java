package com.fileshare.server.tui;

import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.storage.ActivityLog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;

/**
 * Interactive console TUI for the File Sharing Server.
 *
 * <p>All terminal output is synchronized on {@link WireLogger#CONSOLE_LOCK} so live
 * TX/RX wire traces never interleave mid-line with operator tables or prompts.
 */
public final class ServerTui {

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private final TcpServer server;
    private final Path storageRoot;
    private final ActivityLog activity;
    private final BufferedReader reader;
    private final CountDownLatch stopLatch;

    public ServerTui(TcpServer server, Path storageRoot, ActivityLog activity, CountDownLatch stopLatch) {
        this(
                server,
                storageRoot,
                activity,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                stopLatch);
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            ActivityLog activity,
            BufferedReader reader,
            CountDownLatch stopLatch) {
        this.activity = Objects.requireNonNull(activity, "activity");
        this.server = Objects.requireNonNull(server, "server");
        this.storageRoot = Objects.requireNonNull(storageRoot, "storageRoot");
        this.reader = Objects.requireNonNull(reader, "reader");
        this.stopLatch = Objects.requireNonNull(stopLatch, "stopLatch");
    }

    public void run() throws IOException, InterruptedException {
        printBanner();
        printHelp();

        while (server.isRunning()) {
            printPrompt();
            String line = reader.readLine();
            if (line == null) {
                printLine("[SERVER TUI] Stdin closed; server continues running until shutdown signal.");
                stopLatch.await();
                break;
            }

            String cmd = line.trim();
            if (cmd.isEmpty()) {
                continue;
            }

            switch (cmd.toLowerCase()) {
                case "sessions", "s" -> printSessions();
                case "log", "l" -> printActivity();
                case "help", "h", "?" -> printHelp();
                case "quit", "exit", "q" -> {
                    printLine("[SERVER TUI] Shutting down server...");
                    server.close();
                    stopLatch.countDown();
                    return;
                }
                default -> printLine("[SERVER TUI] Unknown command '" + cmd + "'. Type 'help' for options.");
            }
        }
    }

    private void printBanner() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("============================================================================");
            System.out.println(" File Sharing Server (TUI) | Listening on 0.0.0.0:" + server.actualPort());
            System.out.println(" Storage: " + storageRoot + " | Protocol: v1 LTV Framing over TCP");
            System.out.println("============================================================================");
            System.out.flush();
        }
    }

    private void printHelp() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("Operator Commands:");
            System.out.println("  sessions (s)  - List active client connections");
            System.out.println("  log (l)       - Show the last 20 activity log entries");
            System.out.println("  help (h, ?)   - Show this command list");
            System.out.println("  quit (q)      - Disconnect all clients and stop server");
            System.out.flush();
        }
    }

    private void printSessions() {
        List<ClientSession> snapshot = server.registry().snapshot();
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("----------------------------------------------------------------------------");
            System.out.println(" Active Sessions (" + snapshot.size() + ")");
            System.out.println("----------------------------------------------------------------------------");
            if (snapshot.isEmpty()) {
                System.out.println(" (no active connections)");
            } else {
                System.out.printf(
                        " %-8s %-22s %-14s %-20s %-10s%n",
                        "CONN_ID", "REMOTE_ADDR", "STATE", "USER", "CONNECTED");
                for (ClientSession s : snapshot) {
                    String userCol = s.isAuthenticated()
                            ? s.username() + " (id=" + s.userId() + ")"
                            : "guest";
                    System.out.printf(
                            " %-8s %-22s %-14s %-20s %-10s%n",
                            s.connId(),
                            s.remoteAddress(),
                            s.state(),
                            userCol,
                            TS_FMT.format(s.connectedAt()));
                }
            }
            System.out.println("----------------------------------------------------------------------------");
            System.out.flush();
        }
    }

    private void printActivity() throws IOException {
        List<String> entries = activity.tail(20);
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("Activity log: " + activity.file());
            entries.forEach(System.out::println);
            System.out.flush();
        }
    }

    private void printPrompt() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.print("server> ");
            System.out.flush();
        }
    }

    private void printLine(String msg) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println(msg);
            System.out.flush();
        }
    }
}
