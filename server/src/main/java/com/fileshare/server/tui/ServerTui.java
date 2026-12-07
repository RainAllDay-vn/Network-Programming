package com.fileshare.server.tui;

import com.fileshare.server.concurrency.GroupLockManager;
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

    private final TcpServer server;
    private final Path storageRoot;
    private final GroupLockManager lockManager;
    private final PathLockManager pathLockManager;
    private final UploadStagingManager uploadStagingManager;
    private final BufferedReader reader;
    private final CountDownLatch stopLatch;

    public ServerTui(TcpServer server, Path storageRoot, CountDownLatch stopLatch) {
        this(server, storageRoot, (GroupLockManager) null, (UploadStagingManager) null, stopLatch);
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            GroupLockManager lockManager,
            CountDownLatch stopLatch) {
        this(server, storageRoot, lockManager, (UploadStagingManager) null, stopLatch);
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
            GroupLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            CountDownLatch stopLatch) {
        this(
                server,
                storageRoot,
                lockManager,
                uploadStagingManager,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                stopLatch);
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
            GroupLockManager lockManager,
            BufferedReader reader,
            CountDownLatch stopLatch) {
        this(server, storageRoot, lockManager, null, reader, stopLatch);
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
            GroupLockManager lockManager,
            UploadStagingManager uploadStagingManager,
            BufferedReader reader,
            CountDownLatch stopLatch) {
        this(server, storageRoot, lockManager, null, uploadStagingManager, reader, stopLatch);
    }

    public ServerTui(
            TcpServer server,
            Path storageRoot,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager,
            BufferedReader reader,
            CountDownLatch stopLatch) {
        this(server, storageRoot, null, pathLockManager, uploadStagingManager, reader, stopLatch);
    }

    private ServerTui(
            TcpServer server,
            Path storageRoot,
            GroupLockManager lockManager,
            PathLockManager pathLockManager,
            UploadStagingManager uploadStagingManager,
            BufferedReader reader,
            CountDownLatch stopLatch) {
        this.server = Objects.requireNonNull(server, "server");
        this.storageRoot = Objects.requireNonNull(storageRoot, "storageRoot");
        this.lockManager = lockManager;
        this.pathLockManager = pathLockManager;
        this.uploadStagingManager = uploadStagingManager;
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
                case "locks", "l" -> printLocks();
                case "transfers", "t" -> printTransfers();
                case "help", "h", "?" -> printHelp();
                case "quit", "exit", "q" -> {
                    printLine("[SERVER TUI] Shutting down server...");
                    server.close();
                    if (uploadStagingManager != null) {
                        uploadStagingManager.close();
                    }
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
            System.out.println(" Storage: " + storageRoot + " | Protocol: v2 LTV Framing over TCP");
            System.out.println("============================================================================");
            System.out.flush();
        }
    }

    private void printHelp() {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("Operator Commands:");
            System.out.println("  sessions (s)  - List active client connections");
            System.out.println("  locks (l)     - Show active "
                    + (pathLockManager != null ? "path" : "group")
                    + " read/write locks");
            System.out.println("  transfers (t) - Show active staged uploads");
            System.out.println("  help (h, ?)   - Show this command list");
            System.out.println("  quit (q)      - Disconnect all clients and stop server");
            System.out.flush();
        }
    }

    private void printTransfers() {
        List<UploadStagingManager.ActiveUploadSummary> active =
                uploadStagingManager == null ? List.of() : uploadStagingManager.activeUploads();
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("----------------------------------------------------------------------------");
            System.out.println(" Active Staged Uploads (" + active.size() + ")");
            System.out.println("----------------------------------------------------------------------------");
            if (active.isEmpty()) {
                System.out.println(" (no active uploads)");
            } else {
                for (UploadStagingManager.ActiveUploadSummary u : active) {
                    System.out.printf(
                            " conn=%-7s user=%-12s group=#%-3d %s (%d/%d bytes, idle=%d ms)%n",
                            u.connId(),
                            u.username(),
                            u.groupId(),
                            u.relativePath(),
                            u.receivedBytes(),
                            u.declaredFileSize(),
                            u.idleMs());
                }
            }
            System.out.println("----------------------------------------------------------------------------");
            System.out.flush();
        }
    }

    private void printLocks() {
        if (pathLockManager != null) {
            printLockTable(
                    "Active Path Locks",
                    pathLockManager.snapshot(),
                    st -> System.out.printf(
                            " groupId=%-6d path=%-28s readers=%-4d writeLocked=%s%n",
                            st.groupId(), st.path(), st.activeReaders(), st.writeLocked()));
            return;
        }
        printLockTable(
                "Active Group Locks",
                lockManager == null ? List.of() : lockManager.snapshot(),
                st -> System.out.printf(
                        " groupId=%-6d readers=%-4d writeLocked=%s%n",
                        st.groupId(), st.activeReaders(), st.writeLocked()));
    }

    private <T> void printLockTable(String title, List<T> entries, Consumer<T> rowPrinter) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("----------------------------------------------------------------------------");
            System.out.println(" " + title + " (" + entries.size() + ")");
            System.out.println("----------------------------------------------------------------------------");
            if (entries.isEmpty()) {
                System.out.println(" (no locks held)");
            } else {
                for (T entry : entries) {
                    rowPrinter.accept(entry);
                }
            }
            System.out.println("----------------------------------------------------------------------------");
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
