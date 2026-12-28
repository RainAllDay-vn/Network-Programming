package com.fileshare.server;

import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.SwingUtilities;
import java.awt.GraphicsEnvironment;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
class ServerMainCliTest {

    @TempDir
    static Path tempDir;

    @Test
    void guiFlagIsOffByDefaultAndOnWithDashDashGui() {
        assertFalse(ServerMain.parseGuiFlag(new String[0]));
        assertFalse(ServerMain.parseGuiFlag(new String[]{"--port", "9090", "--storage", "s"}));
        assertTrue(ServerMain.parseGuiFlag(new String[]{"--gui"}));
        assertTrue(ServerMain.parseGuiFlag(new String[]{"--gui", "--port", "9191", "--no-color"}));
        assertTrue(ServerMain.parseGuiFlag(new String[]{"--port", "9191", "--gui"}));
    }

    @Test
    void guiFlagWithoutDisplayFallsBackToTerminalTuiAndQuitsCleanly() throws Exception {
        Assumptions.assumeTrue(GraphicsEnvironment.isHeadless(), "run where no display is available");

        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        InputStream originalIn = System.in;
        System.setIn(new ByteArrayInputStream("quit\n".getBytes(StandardCharsets.UTF_8)));
        AtomicReference<Throwable> mainError = new AtomicReference<>();
        Thread mainThread = new Thread(() -> {
            try {
                ServerMain.main(new String[]{"--gui", "--port", "0", "--storage", tempDir.toString()});
            } catch (Throwable t) {
                mainError.set(t);
            }
        }, "server-main-gui-fallback");
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            mainThread.start();
            mainThread.join(15_000L);
        } finally {
            System.setOut(originalOut);
            System.setIn(originalIn);
        }

        assertNull(mainError.get(), () -> String.valueOf(mainError.get()));
        assertFalse(mainThread.isAlive(), "main must return after the TUI quit command");
        String output = captured.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("falling back to terminal TUI"), output);
        assertTrue(output.contains("[SERVER TUI] Shutting down server..."), output);
    }

    @Test
    void defaultsMatchProductionConstants() {
        assertEquals(0L, ServerMain.parseChunkDelayMs(new String[0]));
        assertEquals(30_000L, ServerMain.parseUploadIdleTimeoutMs(new String[0]));
        assertEquals(5_000L, ServerMain.parseUploadWatchdogIntervalMs(new String[0]));
        assertEquals(104_857_600L, ServerMain.DEFAULT_MAX_UPLOAD_BYTES);
        assertEquals(104_857_600L, ServerMain.parseMaxUploadBytes(new String[0]));
    }

    @Test
    void parsesCustomTimingFlagsAndClampsNegativeDelay() {
        String[] args = {
                "--download-chunk-delay-ms", "75",
                "--upload-idle-timeout-ms", "200",
                "--upload-watchdog-interval-ms", "50",
                "--max-upload-bytes", "2048"
        };
        assertEquals(75L, ServerMain.parseChunkDelayMs(args));
        assertEquals(200L, ServerMain.parseUploadIdleTimeoutMs(args));
        assertEquals(50L, ServerMain.parseUploadWatchdogIntervalMs(args));
        assertEquals(2048L, ServerMain.parseMaxUploadBytes(args));
        assertEquals(0L, ServerMain.parseChunkDelayMs(new String[]{"--download-chunk-delay-ms", "-5"}));
        assertEquals(0L, ServerMain.parseUploadIdleTimeoutMs(new String[]{"--upload-idle-timeout-ms", "-1"}));
        assertEquals(0L, ServerMain.parseMaxUploadBytes(new String[]{"--max-upload-bytes", "-10"}));
    }

    @Test
    void chunkDelayAcceptsNewFlagAndLegacyAlias() {
        assertEquals(3000L, ServerMain.parseChunkDelayMs(new String[]{"--chunk-delay-ms", "3000"}));
        assertEquals(75L, ServerMain.parseChunkDelayMs(new String[]{"--download-chunk-delay-ms", "75"}));
        assertEquals(3000L, ServerMain.parseChunkDelayMs(new String[]{
                "--download-chunk-delay-ms", "75", "--chunk-delay-ms", "3000"}));
        assertEquals(3000L, ServerMain.parseChunkDelayMs(new String[]{
                "--chunk-delay-ms", "3000", "--download-chunk-delay-ms", "75"}));
    }

    @Test
    void usableLanAddressesExcludeLoopbackLinkLocalAndAnyLocal() throws Exception {
        for (ServerMain.AddressCandidate candidate : ServerMain.usableLanAddresses()) {
            InetAddress addr = candidate.address();
            assertFalse(addr.isLoopbackAddress(), "loopback leaked: " + addr);
            assertFalse(addr.isAnyLocalAddress(), "wildcard leaked: " + addr);
            assertFalse(addr.isMulticastAddress(), "multicast leaked: " + addr);
            assertFalse(addr.isLinkLocalAddress(), "link-local leaked: " + addr);
            assertFalse(candidate.interfaceName().isBlank(), "candidate missing interface name");
        }
    }

    @Test
    void physicalAdapterSortsBeforeVirtualAdapter() throws Exception {
        var wsl = new ServerMain.AddressCandidate(
                InetAddress.getByName("172.25.224.1"), "ethernet_32776", true);
        var wifi = new ServerMain.AddressCandidate(
                InetAddress.getByName("192.168.102.246"), "wireless_32768", false);
        assertEquals(List.of(wifi, wsl),
                java.util.stream.Stream.of(wsl, wifi).sorted(ServerMain.CANDIDATE_ORDER).toList());
    }

    @Test
    void isVirtualAdapterRecognisesHostOnlyAdapters() {
        assertTrue(ServerMain.isVirtualAdapter("ethernet_32776", "Hyper-V Virtual Ethernet Adapter"));
        assertTrue(ServerMain.isVirtualAdapter("docker0", "docker0"));
        assertFalse(ServerMain.isVirtualAdapter("wireless_32768", "Intel(R) Wi-Fi 6E AX211 160MHz"));
        assertFalse(ServerMain.isVirtualAdapter("wlan1", "Microsoft Wi-Fi Direct Virtual Adapter"),
                "the Windows mobile hotspot adapter is reachable by other machines");
        assertFalse(ServerMain.isVirtualAdapter("en0", null));
    }

    @Test
    void printListenInfoAlwaysShowsListeningLineAndHandlesEmptyCandidates() {
        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            ServerMain.printListenInfo(9090);
        } finally {
            System.setOut(originalOut);
        }
        String output = captured.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Listening on 0.0.0.0:9090"), output);
        assertTrue(
                output.contains("Connect from another machine using one of:")
                        || output.contains("No non-loopback IP candidates found"),
                output);
    }

    @Test
    void isDisplayUnavailableClassifiesDisplayFailureCauses() {
        assertTrue(ServerMain.isDisplayUnavailable(new java.awt.HeadlessException("no display")));
        assertTrue(ServerMain.isDisplayUnavailable(
                new java.awt.AWTError("Can't connect to X11 window server using ':9999'")));
        assertTrue(ServerMain.isDisplayUnavailable(
                new InternalError("Can't connect to X11 window server using ':0'")));
        assertTrue(ServerMain.isDisplayUnavailable(new IllegalStateException(
                "Failed to start the operator GUI",
                new java.lang.reflect.InvocationTargetException(
                        new java.awt.AWTError("Can't connect to X11 window server")))));
        assertFalse(ServerMain.isDisplayUnavailable(new IllegalStateException("real gui bug")));
        assertFalse(ServerMain.isDisplayUnavailable(new NullPointerException()));
        assertFalse(ServerMain.isDisplayUnavailable(null));
    }

    @Test
    void guiFlagWithUnavailableXDisplayFallsBackToTerminalTuiAndQuitsCleanly() throws Exception {
        Path storage = tempDir.resolve("broken-x-storage");
        java.nio.file.Files.createDirectories(storage);
        String javaBin = java.nio.file.Paths.get(
                System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder builder = new ProcessBuilder(
                javaBin,
                "-Djava.awt.headless=false",
                "-cp", System.getProperty("java.class.path"),
                "com.fileshare.server.ServerMain",
                "--gui", "--port", "0", "--storage", storage.toString());
        builder.environment().put("DISPLAY", "nosuchhost.invalid:0");
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        java.io.ByteArrayOutputStream stdout = new java.io.ByteArrayOutputStream();
        Thread outputDrainer = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                stdout.write(in.readAllBytes());
            } catch (java.io.IOException ignored) {
            }
        }, "subprocess-stdout-drainer");
        outputDrainer.start();
        try (java.io.OutputStream stdin = process.getOutputStream()) {
            stdin.write("quit\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        }
        if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly();
            outputDrainer.join(5_000L);
            String hungOutput = stdout.toString(StandardCharsets.UTF_8);
            fail("subprocess did not exit after quit command; output was:\n" + hungOutput);
        }
        outputDrainer.join(5_000L);
        String output = stdout.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("falling back to terminal TUI"),
                "broken X display must trigger the TUI fallback notice, output was:\n" + output);
        assertTrue(output.contains("[SERVER TUI] Shutting down server..."),
                "server must shut down cleanly via the TUI quit command, output was:\n" + output);
        assertEquals(0, process.exitValue(), "process must exit cleanly, output was:\n" + output);
    }

    @Test
    void runGuiOperatorConsoleStartsAutoRefreshOnEdtAndReturnsOnWindowClose() throws Exception {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless(), "requires a display (xvfb-run)");
        java.nio.file.Files.createDirectories(tempDir);
        WireLogger.setSink(line -> {
        });
        com.fileshare.server.storage.UserStore userStore = new com.fileshare.server.storage.UserStore(tempDir);
        com.fileshare.server.storage.GroupStore groupStore =
                new com.fileshare.server.storage.GroupStore(tempDir, userStore);
        com.fileshare.server.storage.FileMetadataStore fileMetadataStore =
                new com.fileshare.server.storage.FileMetadataStore(tempDir, groupStore);
        com.fileshare.server.storage.EventStore eventStore = new com.fileshare.server.storage.EventStore(tempDir);
        com.fileshare.server.concurrency.PathLockManager lockManager =
                new com.fileshare.server.concurrency.PathLockManager();
        com.fileshare.server.storage.UploadStagingManager staging =
                new com.fileshare.server.storage.UploadStagingManager(
                        tempDir, groupStore, fileMetadataStore, lockManager,
                        com.fileshare.server.storage.UploadStagingManager.DEFAULT_MAX_UPLOAD_BYTES, 0L, 0L);
        com.fileshare.server.net.SessionRegistry registry = new com.fileshare.server.net.SessionRegistry();
        com.fileshare.server.pipeline.RequestRouter router = new com.fileshare.server.pipeline.RequestRouter(
                userStore, groupStore, fileMetadataStore, lockManager, staging, eventStore, registry);
        TcpServer server = new TcpServer(0, registry, router);
        server.start();
        CountDownLatch stopLatch = new CountDownLatch(1);
        AtomicReference<Throwable> runnerFailure = new AtomicReference<>();
        Thread runner = new Thread(() -> {
            try {
                ServerMain.runGuiOperatorConsole(server, tempDir, lockManager, staging, stopLatch);
            } catch (Throwable t) {
                runnerFailure.set(t);
            }
        }, "gui-console-runner");
        runner.start();
        try {
            javax.swing.JFrame[] frameHolder = new javax.swing.JFrame[1];
            long deadline = System.currentTimeMillis() + 5_000L;
            while (frameHolder[0] == null && System.currentTimeMillis() < deadline
                    && runnerFailure.get() == null) {
                for (java.awt.Window w : java.awt.Window.getWindows()) {
                    if (w instanceof javax.swing.JFrame f
                            && f.isShowing()
                            && String.valueOf(f.getTitle()).contains("File Sharing Server (GUI)")) {
                        frameHolder[0] = f;
                    }
                }
                Thread.sleep(20L);
            }
            javax.swing.JFrame frame = frameHolder[0];
            assertTrue(frame != null || runnerFailure.get() != null,
                    "operator console frame must appear");
            if (frame != null) {
                try (Socket client = new Socket("127.0.0.1", server.actualPort())) {
                    javax.swing.JTable sessions = awaitSessionsTable(frame);
                    long populateDeadline = System.currentTimeMillis() + 5_000L;
                    while (sessions.getModel().getRowCount() == 0
                            && System.currentTimeMillis() < populateDeadline
                            && runnerFailure.get() == null) {
                        Thread.sleep(20L);
                    }
                    assertNull(runnerFailure.get(),
                            () -> "runGuiOperatorConsole failed: " + runnerFailure.get());
                    assertTrue(sessions.getModel().getRowCount() >= 1,
                            "auto refresh started by runGuiOperatorConsole must populate the sessions table");
                }
                SwingUtilities.invokeAndWait(() ->
                        frame.dispatchEvent(new java.awt.event.WindowEvent(
                                frame, java.awt.event.WindowEvent.WINDOW_CLOSING)));
                runner.join(10_000L);
                assertNull(runnerFailure.get(),
                        () -> "runGuiOperatorConsole failed: " + runnerFailure.get());
                assertFalse(runner.isAlive(), "runGuiOperatorConsole must return after window close");
                assertEquals(0L, stopLatch.getCount());
                assertFalse(server.isRunning());
            } else {
                assertNull(runnerFailure.get(), () -> "runGuiOperatorConsole failed: " + runnerFailure.get());
            }
        } finally {
            for (java.awt.Window w : java.awt.Window.getWindows()) {
                SwingUtilities.invokeAndWait(w::dispose);
            }
            server.close();
            staging.close();
            WireLogger.resetSink();
        }
    }

    private static javax.swing.JTable awaitSessionsTable(javax.swing.JFrame frame) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000L;
        while (System.currentTimeMillis() < deadline) {
            javax.swing.JTabbedPane[] tabs = new javax.swing.JTabbedPane[1];
            SwingUtilities.invokeAndWait(() -> findTabbedPane(frame.getContentPane(), tabs));
            if (tabs[0] != null && tabs[0].getComponentAt(0) instanceof javax.swing.JScrollPane scroll
                    && scroll.getViewport().getView() instanceof javax.swing.JTable table) {
                return table;
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("sessions tab not found in the operator console frame");
    }

    private static void findTabbedPane(java.awt.Component component, javax.swing.JTabbedPane[] out) {
        if (component instanceof javax.swing.JTabbedPane tabs) {
            out[0] = tabs;
            return;
        }
        if (component instanceof java.awt.Container container) {
            for (java.awt.Component child : container.getComponents()) {
                findTabbedPane(child, out);
                if (out[0] != null) {
                    return;
                }
            }
        }
    }
}
