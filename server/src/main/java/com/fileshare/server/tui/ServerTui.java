package com.fileshare.server.tui;

import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
    private final BufferedReader reader;
    private final CountDownLatch stopLatch;

    public ServerTui(TcpServer server, CountDownLatch stopLatch) {
        this(server, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)), stopLatch);
    }

    public ServerTui(TcpServer server, BufferedReader reader, CountDownLatch stopLatch) {
        this.server = Objects.requireNonNull(server, "server");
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
            System.out.println("====================================================================");
            System.out.println(" File Sharing Server (TUI) | Listening on 0.0.0.0:" + server.actualPort());
            System.out.println(" Protocol: v1 LTV Framing over pure TCP");
            System.out.println("====================================================================");
            System.out.flush();
        }
    }

    private void printHelp() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("Operator Commands:");
            System.out.println("  sessions (s)  - List active client connections");
            System.out.println("  help (h, ?)   - Show this command list");
            System.out.println("  quit (q)      - Disconnect all clients and stop server");
            System.out.flush();
        }
    }

    private void printSessions() {
        List<ClientSession> snapshot = server.registry().snapshot();
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("--------------------------------------------------------------------");
            System.out.println(" Active Sessions (" + snapshot.size() + ")");
            System.out.println("--------------------------------------------------------------------");
            if (snapshot.isEmpty()) {
                System.out.println(" (no active connections)");
            } else {
                System.out.printf(" %-8s %-24s %-15s %-10s%n", "CONN_ID", "REMOTE_ADDR", "STATE", "CONNECTED");
                for (ClientSession s : snapshot) {
                    System.out.printf(
                            " %-8s %-24s %-15s %-10s%n",
                            s.connId(),
                            s.remoteAddress(),
                            s.state(),
                            TS_FMT.format(s.connectedAt()));
                }
            }
            System.out.println("--------------------------------------------------------------------");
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
