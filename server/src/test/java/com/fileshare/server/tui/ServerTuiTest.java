package com.fileshare.server.tui;

import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.storage.EventStore;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerTuiTest {

    @TempDir
    Path tempDir;

    private PathLockManager lockManager;
    private UploadStagingManager uploadStagingManager;
    private TcpServer server;

    @BeforeEach
    void setUp() throws Exception {
        WireLogger.setSink(line -> {
        });
        UserStore userStore = new UserStore(tempDir);
        GroupStore groupStore = new GroupStore(tempDir, userStore);
        FileMetadataStore fileMetadataStore = new FileMetadataStore(tempDir, groupStore);
        EventStore eventStore = new EventStore(tempDir);
        lockManager = new PathLockManager();
        uploadStagingManager = new UploadStagingManager(
                tempDir,
                groupStore,
                fileMetadataStore,
                lockManager,
                UploadStagingManager.DEFAULT_MAX_UPLOAD_BYTES,
                0L,
                0L);
        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter(
                userStore, groupStore, fileMetadataStore, lockManager, uploadStagingManager, eventStore, registry);
        server = new TcpServer(0, registry, router);
        server.start();
    }

    @AfterEach
    void tearDown() {
        try {
            if (server != null) {
                server.close();
            }
        } finally {
            try {
                if (uploadStagingManager != null) {
                    uploadStagingManager.close();
                }
            } finally {
                WireLogger.resetSink();
            }
        }
    }

    @Test
    void interactiveCommandsPrintBannerTablesAndQuitClosesServerAndStopLatch() throws Exception {
        int port = server.actualPort();
        assertTrue(port > 0);
        assertTrue(server.isRunning());

        new com.fileshare.server.storage.AuditLogger(tempDir)
                .record(42L, "seeduser", "SEED_ACTION", "seed-target", 7L, "OK", "", "");

        CountDownLatch stopLatch = new CountDownLatch(1);
        BufferedReader reader = new BufferedReader(
                new StringReader("help\nsessions\nlocks\ntransfers\nlogs\nunknown\nquit\n"));
        ServerTui tui = new ServerTui(
                server, tempDir, lockManager, uploadStagingManager, reader, stopLatch);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            System.setOut(origOut);
        }

        assertFalse(server.isRunning());
        assertEquals(0L, stopLatch.getCount());

        String output = captured.toString(StandardCharsets.UTF_8);
        assertBannerShowsListeningEndpoint(output, port);
        assertTrue(output.contains("Protocol: v2 LTV Framing over TCP"));
        assertTrue(output.contains("Operator Commands:"));
        assertTrue(output.contains("Active Sessions (0)"));
        assertTrue(output.contains("Active Path Locks (0)"));
        assertTrue(output.contains("Active Staged Uploads (0)"));
        assertTrue(output.contains("Audit Log"), "'logs' must print the audit table header");
        assertTrue(output.contains("SEED_ACTION"), "Seeded action must appear in the audit table");
        assertTrue(output.contains("seeduser"), "Seeded actor must appear in the audit table");
        assertTrue(output.contains("logs (audit)"), "'help' must list the logs command");
        assertTrue(output.contains("Show last n activity log entries"));
        assertTrue(output.contains("[SERVER TUI] Unknown command 'unknown'."));
        assertTrue(output.contains("[SERVER TUI] Shutting down server..."));
    }

    @Test
    void logsCommandRejectsNonPositiveCountsAndEmptyLogPrintsMessage() throws Exception {
        CountDownLatch stopLatch = new CountDownLatch(1);
        BufferedReader reader = new BufferedReader(
                new StringReader("logs 0\nlogs -5\nlogs notanumber\naudit\nquit\n"));
        ServerTui tui = new ServerTui(
                server, tempDir, lockManager, uploadStagingManager, reader, stopLatch);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            System.setOut(origOut);
        }

        String output = captured.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Count must be a positive integer"));
        assertTrue(output.contains("Invalid count 'notanumber'"));
        assertTrue(output.contains("no audit entries"), "Empty audit log must print a clear message");
    }

    @Test
    void pathLockManagerPrintsPathLocksTable() throws Exception {
        PathLockManager pathLockManager = new PathLockManager();
        try (PathLockManager.LockLease readLease = pathLockManager.tryReadLock(1L, "/docs/readme.txt").orElseThrow();
             PathLockManager.LockLease writeLease = pathLockManager.tryWriteLock(2L, "/incoming/data.bin", false).orElseThrow()) {
            CountDownLatch stopLatch = new CountDownLatch(1);
            BufferedReader reader = new BufferedReader(new StringReader("locks\nquit\n"));
            ServerTui tui = new ServerTui(
                    server, tempDir, pathLockManager, uploadStagingManager, reader, stopLatch);

            PrintStream origOut = System.out;
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            try {
                System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
                tui.run();
            } finally {
                System.setOut(origOut);
            }

            String output = captured.toString(StandardCharsets.UTF_8);
            assertTrue(output.contains("Protocol: v2 LTV Framing over TCP"));
            assertTrue(output.contains("Active Path Locks (2)"));
            assertTrue(output.contains("/docs/readme.txt"));
            assertTrue(output.contains("/incoming/data.bin"));
        }
    }

    @Test
    void stdinEofAwaitsStopLatchUntilCountDown() throws Exception {
        int port = server.actualPort();
        CountDownLatch stopLatch = new CountDownLatch(1);
        BufferedReader reader = new BufferedReader(new StringReader(""));
        ServerTui tui = new ServerTui(
                server, tempDir, lockManager, uploadStagingManager, reader, stopLatch);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        AtomicReference<Throwable> threadError = new AtomicReference<>();

        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        Thread tuiThread = new Thread(() -> {
            try {
                tui.run();
            } catch (Throwable t) {
                threadError.set(t);
            }
        }, "server-tui-eof-test");

        try {
            tuiThread.start();

            long deadline = System.currentTimeMillis() + 2_000L;
            String output = "";
            while (System.currentTimeMillis() < deadline) {
                synchronized (WireLogger.CONSOLE_LOCK) {
                    output = captured.toString(StandardCharsets.UTF_8);
                }
                if (output.contains("Stdin closed; server continues running until shutdown signal.")) {
                    break;
                }
                Thread.sleep(15L);
            }

            assertBannerShowsListeningEndpoint(output, port);
            assertTrue(output.contains("Stdin closed; server continues running until shutdown signal."));
            assertTrue(tuiThread.isAlive());
            assertTrue(server.isRunning());

            stopLatch.countDown();
            tuiThread.join(2_000L);

            assertFalse(tuiThread.isAlive());
            assertNull(threadError.get());
        } finally {
            stopLatch.countDown();
            tuiThread.join(2_000L);
            System.setOut(origOut);
        }
    }

    @Test
    void ansiStyledModeHighlightsStatusLeavesWireLogsUncoloredAndSupportsManualClear() throws Exception {
        List<String> observedWireLines = new ArrayList<>();
        WireLogger.setSink(line -> {
            observedWireLines.add(line);
            System.out.println(line);
        });

        CountDownLatch stopLatch = new CountDownLatch(1);
        BufferedReader reader = new BufferedReader(
                new StringReader("status\nlocks\nsessions\nhelp\nclear\nquit\n"));
        ServerTui tui = new ServerTui(
                server, tempDir, lockManager, uploadStagingManager, reader, stopLatch, new TuiStyle(true));

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            WireLogger.logTx("test-peer", JsonCodec.toFrame(Envelope.ok("req-1", JsonCodec.newObject())));
            tui.run();
        } finally {
            System.setOut(origOut);
        }

        String output = captured.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains(TuiStyle.BRIGHT_CYAN));
        assertTrue(output.contains("Server Status"));
        int clearCount = output.split(Pattern.quote(TuiStyle.CLEAR_SCREEN), -1).length - 1;
        assertEquals(1, clearCount, "Only manual 'clear' should emit CLEAR_SCREEN; got " + clearCount);

        assertFalse(observedWireLines.isEmpty());
        for (String wireLine : observedWireLines) {
            assertFalse(wireLine.contains("\u001B["), "Wire log must stay default color: " + wireLine);
        }
    }

    /**
     * Banner must show the effective listening endpoint ("&lt;host&gt;:&lt;port&gt;") with the
     * actual bound port, whether the host renders as 0.0.0.0 or a LAN address.
     */
    private static void assertBannerShowsListeningEndpoint(String output, int port) {
        boolean found = Pattern.compile("Listening on \\S*:" + port + "(\\D|$)").matcher(output).find();
        assertTrue(found, "Banner must show effective endpoint with actual port " + port + "\n" + output);
    }
}
