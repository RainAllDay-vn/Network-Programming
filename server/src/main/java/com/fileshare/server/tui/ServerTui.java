package com.fileshare.server.tui;

import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.storage.UploadStagingManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/**
 * Interactive console TUI for the File Sharing Server.
 *
 * <p>All terminal output is synchronized on {@link WireLogger#CONSOLE_LOCK} so live
 * TX/RX wire traces never interleave mid-line with operator tables or prompts.
 */
public final class ServerTui {

    private static final DateTimeFormatter TS_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final String RULE_LINE =
            "----------------------------------------------------------------------------";
    private static final String BANNER_RULE =
            "============================================================================";

    private final TcpServer server;
    private final Path storageRoot;
    private final PathLockManager pathLockManager;
    private final UploadStagingManager uploadStagingManager;
    private final BufferedReader reader;
    private final CountDownLatch stopLatch;
    private final TuiStyle style;
    private volatile boolean awaitingPrompt = false;

    public ServerTui(TcpServer server, Path storageRoot, CountDownLatch stopLatch) {
        this(server, storageRoot, null, (UploadStagingManager) null, stopLatch);
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            CountDownLatch stopLatch) {
        this(server, storageRoot, pathLockManager, (UploadStagingManager) null, stopLatch);
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager,
            CountDownLatch stopLatch) {
        this(
                server,
                storageRoot,
                pathLockManager,
                uploadStagingManager,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                stopLatch);
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            BufferedReader reader,
            CountDownLatch stopLatch) {
        this(server, storageRoot, pathLockManager, null, reader, stopLatch);
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager,
            BufferedReader reader,
            CountDownLatch stopLatch) {
        this(
                server,
                storageRoot,
                pathLockManager,
                uploadStagingManager,
                reader,
                stopLatch,
                TuiStyle.detectDefault());
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager,
            BufferedReader reader,
            CountDownLatch stopLatch,
            TuiStyle style) {
        this.server = Objects.requireNonNull(server, "server");
        this.storageRoot = Objects.requireNonNull(storageRoot, "storageRoot");
        this.pathLockManager = pathLockManager;
        this.uploadStagingManager = uploadStagingManager;
        this.reader = Objects.requireNonNull(reader, "reader");
        this.stopLatch = Objects.requireNonNull(stopLatch, "stopLatch");
        this.style = Objects.requireNonNull(style, "style");
    }

    public void run() throws IOException, InterruptedException {
        Consumer<String> previousWireSink = null;
        if (style.isEnabled()) {
            previousWireSink = WireLogger.currentSink();
            Consumer<String> delegate = previousWireSink;
            WireLogger.setSink(wireLine -> {
                synchronized (WireLogger.CONSOLE_LOCK) {
                    if (awaitingPrompt) {
                        System.out.print(TuiStyle.CLEAR_LINE);
                    }
                    // Protocol wire logs intentionally stay in the terminal's default color.
                    delegate.accept(wireLine);
                    if (awaitingPrompt) {
                        System.out.print(formatPromptOnly());
                        System.out.flush();
                    }
                }
            });
        }
        printBanner();
        printHelp();

        try {
            while (server.isRunning()) {
                printPrompt();
                awaitingPrompt = true;
                String line = reader.readLine();
                awaitingPrompt = false;
                if (line == null) {
                    printLine(style.warn("[SERVER TUI]")
                            + " Stdin closed; server continues running until shutdown signal.");
                    stopLatch.await();
                    break;
                }

                String cmd = line.trim();
                if (cmd.isEmpty()) {
                    continue;
                }

                String[] parts = cmd.split("\\s+");
                String action = parts[0].toLowerCase(Locale.ROOT);

                switch (action) {
                    case "sessions", "s" -> printSessions();
                    case "locks", "l" -> printLocks();
                    case "transfers", "t" -> printTransfers();
                    case "status", "stats" -> printStatus();
                    case "clear", "cls" -> clearScreenManual();
                    case "help", "h", "?" -> printHelp();
                    case "quit", "exit", "q" -> {
                        printLine(style.warn("[SERVER TUI]") + " Shutting down server...");
                        server.close();
                        if (uploadStagingManager != null) {
                            uploadStagingManager.close();
                        }
                        stopLatch.countDown();
                        return;
                    }
                    default -> printLine(style.error("[SERVER TUI]")
                            + " Unknown command '" + cmd + "'. Type 'help' for options.");
                }
            }
        } finally {
            awaitingPrompt = false;
            if (previousWireSink != null) {
                WireLogger.setSink(previousWireSink);
            }
        }
    }

    private void printBanner() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            printBannerLocked();
            System.out.flush();
        }
    }

    private void printBannerLocked() {
        printlnCountedLocked(style.dim(BANNER_RULE));
        printlnCountedLocked(style.info(" File Sharing Server (TUI)")
                + style.dim(" | Listening on ") + style.ok("0.0.0.0:" + server.actualPort()));
        printlnCountedLocked(style.dim(" Storage: " + storageRoot + " | Protocol: v2 LTV Framing over TCP"));
        printlnCountedLocked(style.dim(BANNER_RULE));
    }

    private void clearScreenManual() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            if (style.isEnabled()) {
                System.out.print(TuiStyle.CLEAR_SCREEN);
            }
            printBannerLocked();
            System.out.flush();
        }
    }

    private void printStatus() {
        int sessions = server.registry().snapshot().size();
        int locks = pathLockManager == null ? 0 : pathLockManager.snapshot().size();
        int uploads = uploadStagingManager == null ? 0 : uploadStagingManager.activeUploads().size();
        synchronized (WireLogger.CONSOLE_LOCK) {
            printTableHeaderLocked("Server Status");
            printlnCountedLocked("   Port       : " + style.ok("0.0.0.0:" + server.actualPort()));
            printlnCountedLocked("   Storage    : " + style.dim(storageRoot.toString()));
            printlnCountedLocked("   Counts     : sessions=" + sessions + ", locks=" + locks + ", uploads=" + uploads);
            printRuleLocked();
            System.out.flush();
        }
    }

    private void printHelp() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            printlnCountedLocked(style.header("Operator Commands:"));
            printlnCountedLocked("  " + style.cmd("sessions (s)") + style.dim("    - List active client connections"));
            printlnCountedLocked("  " + style.cmd("locks (l)") + style.dim("       - Show active path read/write locks"));
            printlnCountedLocked("  " + style.cmd("transfers (t)") + style.dim("   - Show active staged uploads"));
            printlnCountedLocked("  " + style.cmd("status") + style.dim("          - Show server summary"));
            printlnCountedLocked("  " + style.cmd("clear (cls)") + style.dim("     - Clear screen"));
            printlnCountedLocked("  " + style.cmd("help (h, ?)") + style.dim("     - Show this command list"));
            printlnCountedLocked("  " + style.cmd("quit (q)") + style.dim("        - Disconnect all clients and stop server"));
            System.out.flush();
        }
    }

    private void printTransfers() {
        List<UploadStagingManager.ActiveUploadSummary> active =
                uploadStagingManager == null ? List.of() : uploadStagingManager.activeUploads();
        synchronized (WireLogger.CONSOLE_LOCK) {
            printTableHeaderLocked("Active Staged Uploads (" + active.size() + ")");
            if (active.isEmpty()) {
                printlnCountedLocked(style.dim(" (no active uploads)"));
            } else {
                for (UploadStagingManager.ActiveUploadSummary u : active) {
                    String progress = style.isEnabled()
                            ? TuiStyle.formatBytes(u.receivedBytes()) + "/" + TuiStyle.formatBytes(u.declaredFileSize())
                            : u.receivedBytes() + "/" + u.declaredFileSize() + " bytes";
                    printlnCountedLocked(String.format(
                            " conn=%-7s user=%-12s group=#%-3d %s (%s, idle=%d ms)",
                            style.info(u.connId()),
                            u.username(),
                            u.groupId(),
                            u.relativePath(),
                            progress,
                            u.idleMs()));
                }
            }
            printRuleLocked();
            System.out.flush();
        }
    }

    private void printLocks() {
        printLockTable(
                "Active Path Locks",
                pathLockManager == null ? List.of() : pathLockManager.snapshot(),
                st -> {
                    String writeBadge = st.writeLocked() ? style.warn("true") : style.dim("false");
                    String readers = st.activeReaders() > 0
                            ? style.info(Integer.toString(st.activeReaders()))
                            : style.dim("0");
                    printlnCountedLocked(String.format(
                            " groupId=%-6d path=%-28s readers=%s writeLocked=%s",
                            st.groupId(),
                            st.path(),
                            TuiStyle.padCell(Integer.toString(st.activeReaders()), 4, readers),
                            writeBadge));
                });
    }

    private <T> void printLockTable(String title, List<T> entries, Consumer<T> rowPrinter) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            printTableHeaderLocked(title + " (" + entries.size() + ")");
            if (entries.isEmpty()) {
                printlnCountedLocked(style.dim(" (no locks held)"));
            } else {
                for (T entry : entries) {
                    rowPrinter.accept(entry);
                }
            }
            printRuleLocked();
            System.out.flush();
        }
    }

    private void printSessions() {
        List<ClientSession> snapshot = server.registry().snapshot();
        synchronized (WireLogger.CONSOLE_LOCK) {
            printTableHeaderLocked("Active Sessions (" + snapshot.size() + ")");
            if (snapshot.isEmpty()) {
                printlnCountedLocked(style.dim(" (no active connections)"));
            } else {
                printlnCountedLocked(style.header(String.format(
                        " %-8s %-22s %-14s %-20s %-10s",
                        "CONN_ID", "REMOTE_ADDR", "STATE", "USER", "CONNECTED")));
                for (ClientSession s : snapshot) {
                    String stateStr = s.state().name();
                    String userPlain = s.isAuthenticated()
                            ? s.username() + " (id=" + s.userId() + ")"
                            : "guest";
                    String userStyled = s.isAuthenticated() ? style.info(userPlain) : style.dim(userPlain);
                    printlnCountedLocked(String.format(
                            " %-8s %-22s %s %s %-10s",
                            s.connId(),
                            s.remoteAddress(),
                            TuiStyle.padCell(stateStr, 14, style.formatSessionState(stateStr)),
                            TuiStyle.padCell(userPlain, 20, userStyled),
                            style.dim(TS_FMT.format(s.connectedAt()))));
                }
            }
            printRuleLocked();
            System.out.flush();
        }
    }

    private String formatPromptOnly() {
        if (!style.isEnabled()) {
            return "server> ";
        }
        int sessions = server.registry().snapshot().size();
        int locks = pathLockManager == null ? 0 : pathLockManager.snapshot().size();
        int uploads = uploadStagingManager == null ? 0 : uploadStagingManager.activeUploads().size();
        return style.dim("[s=" + sessions + " l=" + locks + " u=" + uploads + "] ")
                + style.info("server> ");
    }

    private void printPrompt() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.print(formatPromptOnly());
            System.out.flush();
        }
    }

    private void printTableHeaderLocked(String title) {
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

    private void printLine(String msg) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            printlnCountedLocked(msg);
            System.out.flush();
        }
    }
}
