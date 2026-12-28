package com.fileshare.server.gui;

import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.storage.AuditLogger;
import com.fileshare.server.storage.EventStore;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import javax.swing.table.TableModel;
import java.awt.GraphicsEnvironment;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Graphical smoke tests for the Swing operator console.
 *
 * <p>Skipped on headless machines; run under {@code xvfb-run} for a real display.
 * Each test builds the frame against a live server runtime (real TCP server, stores
 * and staging manager) and drives the same methods the buttons invoke.
 */
class ServerGuiSmokeTest {

    @TempDir
    Path tempDir;

    private TcpServer server;
    private PathLockManager lockManager;
    private UploadStagingManager uploadStagingManager;
    private UserRecord alice;
    private com.fileshare.server.storage.GroupRecord group;
    private Consumer<String> terminalSentinel;
    private List<String> terminalLines;
    private ServerGui gui;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless(), "requires a display (xvfb-run)");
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
        alice = userStore.register("alice", "pass1234", "Alice Admin");
        group = groupStore.createGroup(alice.userId(), "Alpha", "Test workspace");

        terminalLines = new ArrayList<>();
        terminalSentinel = terminalLines::add;
        WireLogger.setSink(terminalSentinel);

        CountDownLatch stopLatch = new CountDownLatch(1);
        SwingUtilities.invokeAndWait(() -> {
            gui = new ServerGui(
                    server, tempDir, lockManager, uploadStagingManager, stopLatch, 50);
            gui.show();
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (gui != null) {
                SwingUtilities.invokeAndWait(gui::requestQuit);
                gui.awaitShutdown(5_000L);
            }
        } finally {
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
    }

    @Test
    void frameShowsBannerParityTabsAndHelpTab() {
        assertTrue(gui.frame().isVisible());
        assertEquals(JFrame.DISPOSE_ON_CLOSE, gui.frame().getDefaultCloseOperation());

        String banner = gui.bannerEndpointLabel().getText();
        assertTrue(banner.contains("Listening on "), banner);
        assertTrue(banner.endsWith(":" + server.actualPort()), banner);

        assertTrue(gui.bannerStorageLabel().getText().contains("Protocol: v2 LTV Framing over TCP"));
        assertTrue(gui.frame().getTitle().contains("File Sharing Server"));

        List<String> tabs = gui.tabTitles();
        assertEquals(
                List.of("Sessions", "Locks", "Transfers", "Audit Log", "Status", "Console", "Help"),
                tabs);
    }

    @Test
    void applySnapshotPopulatesTablesFromLiveRuntime() throws Exception {
        try (Socket client = new Socket("127.0.0.1", server.actualPort())) {
            awaitRegisteredSession();
            lockManager.tryWriteLock(group.groupId(), "/incoming/data.bin", false).orElseThrow();
            uploadStagingManager.initUpload(
                    "conn-x", alice.userId(), alice.username(), group.groupId(), "/report.bin", 1234L, false);
            uploadStagingManager.ingestChunk(
                    "conn-x", uploadStagingManager.activeUploads().get(0).transferId(), 0L, new byte[512]);
            new AuditLogger(tempDir).record(42L, "seeduser", "SEED_ACTION", "seed-target", 7L, "OK", "", "");

            SwingUtilities.invokeAndWait(() -> gui.applySnapshot(gui.fetchSnapshot(20)));
            pumpEdt();

            assertEquals(1, gui.sessionsTable().getModel().getRowCount());
            TableModel sessions = gui.sessionsTable().getModel();
            assertEquals("guest", sessions.getValueAt(0, 3));

            assertEquals(1, gui.locksTable().getModel().getRowCount());
            assertEquals("/incoming/data.bin", gui.locksTable().getModel().getValueAt(0, 1));
            assertEquals(true, gui.locksTable().getModel().getValueAt(0, 3));

            assertEquals(1, gui.transfersTable().getModel().getRowCount());
            TableModel transfers = gui.transfersTable().getModel();
            assertEquals("alice", transfers.getValueAt(0, 2));
            assertEquals("41% (512 B/1.2 KB)", transfers.getValueAt(0, 1));

            TableModel audit = gui.auditTable().getModel();
            assertEquals(1, audit.getRowCount());
            assertEquals("SEED_ACTION", audit.getValueAt(0, 2));
            assertEquals("seeduser (#42)", audit.getValueAt(0, 1));

            String status = gui.statusText().getText();
            assertTrue(status.contains("sessions=1"), status);
            assertTrue(status.contains("locks=1"), status);
            assertTrue(status.contains("uploads=1"), status);
        }
    }

    @Test
    void statusViewEscapesArbitraryStoragePathCharacters() throws Exception {
        Path hostileStorage = tempDir.resolve("store<b>&\"x");
        java.nio.file.Files.createDirectories(hostileStorage);
        CountDownLatch localStopLatch = new CountDownLatch(1);
        ServerGui[] hostileHolder = new ServerGui[1];
        SwingUtilities.invokeAndWait(() -> hostileHolder[0] = new ServerGui(
                server, hostileStorage, lockManager, uploadStagingManager, localStopLatch, 50_000));
        ServerGui hostileGui = hostileHolder[0];

        SwingUtilities.invokeAndWait(() -> hostileGui.applySnapshot(hostileGui.fetchSnapshot(20)));
        pumpEdt();

        String status = hostileGui.statusText().getText();
        assertTrue(status.contains("Storage"), status);
        assertFalse(status.contains("<b>"), "raw HTML from the storage path must not reach the status label: " + status);
        assertTrue(status.contains("&lt;b&gt;&amp;"), status);
        SwingUtilities.invokeAndWait(hostileGui::requestQuit);
        hostileGui.awaitShutdown(5_000L);
    }

    @Test
    void refreshCapturesValidAuditLimitOnEdtAndIgnoresLaterFieldEdits() throws Exception {
        AuditLogger auditLogger = new AuditLogger(tempDir);
        auditLogger.record(1L, "u1", "A_ONE", "t1", 1L, "OK", "", "");
        auditLogger.record(2L, "u2", "A_TWO", "t2", 1L, "OK", "", "");
        auditLogger.record(3L, "u3", "A_THREE", "t3", 1L, "OK", "", "");
        GatedAuditLimitDocument gatedDoc = new GatedAuditLimitDocument();
        SwingUtilities.invokeAndWait(() -> {
            gui.auditLimitField().setDocument(gatedDoc);
            try {
                gatedDoc.insertString(0, "2", null);
            } catch (javax.swing.text.BadLocationException e) {
                throw new IllegalStateException(e);
            }
            gui.refreshAsync();
        });
        boolean workerRereadField = gatedDoc.backgroundReadArrived.await(1, java.util.concurrent.TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(() -> gui.auditLimitField().setText("garbage"));
        if (workerRereadField) {
            gatedDoc.releaseBackgroundRead.countDown();
        }
        pumpUntil(() -> gui.auditTable().getModel().getRowCount() > 0
                || gui.messageLabel().getText().startsWith("Refresh failed"), 2_000L);

        assertEquals(2, gui.auditTable().getModel().getRowCount(),
                "background fetch must use the limit captured on the EDT while the field was valid");
        assertFalse(gui.messageLabel().getText().startsWith("Refresh failed"),
                "a later invalid field edit must not break the in-flight refresh: " + gui.messageLabel().getText());
    }

    /**
     * Test utility: parks the second getText() call (the background worker's re-read in the
     * buggy implementation) until released, so the field can be poisoned deterministically
     * in between. The first read (EDT validation) is never gated.
     */
    private static final class GatedAuditLimitDocument extends javax.swing.text.PlainDocument {
        final java.util.concurrent.CountDownLatch backgroundReadArrived = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch releaseBackgroundRead = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public String getText(int offs, int len) throws javax.swing.text.BadLocationException {
            if (reads.incrementAndGet() == 2) {
                backgroundReadArrived.countDown();
                try {
                    releaseBackgroundRead.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new javax.swing.text.BadLocationException("interrupted while gated", offs);
                }
            }
            return super.getText(offs, len);
        }
    }

    @Test
    void staleSnapshotMustNotOverwriteNewerRefresh() throws Exception {
        GatedServerGuiData gatedData =
                new GatedServerGuiData(server, tempDir, lockManager, uploadStagingManager);
        CountDownLatch localStopLatch = new CountDownLatch(1);
        ServerGui[] holder = new ServerGui[1];
        SwingUtilities.invokeAndWait(() -> holder[0] = new ServerGui(
                server, tempDir, lockManager, uploadStagingManager, localStopLatch, 50_000, gatedData));
        ServerGui gatedGui = holder[0];

        SwingUtilities.invokeAndWait(gatedGui::refreshAsync);
        assertTrue(gatedData.firstFetchArrived.await(2, java.util.concurrent.TimeUnit.SECONDS),
                "first refresh must be parked inside the fetch");
        try (Socket client = new Socket("127.0.0.1", server.actualPort())) {
            awaitRegisteredSession();
            SwingUtilities.invokeAndWait(gatedGui::refreshAsync);
            pumpUntil(() -> gatedGui.sessionsTable().getModel().getRowCount() == 1, 2_000L);
            assertEquals(1, gatedGui.sessionsTable().getModel().getRowCount(),
                    "newer refresh (with the client session) must be applied first");

            gatedData.releaseFirstFetch.countDown();
            pumpUntil(() -> gatedGui.sessionsTable().getModel().getRowCount() == 0, 1_500L);

            assertEquals(1, gatedGui.sessionsTable().getModel().getRowCount(),
                    "the stale pre-client snapshot must not overwrite the newer refresh");
        }
        SwingUtilities.invokeAndWait(gatedGui::requestQuit);
        gatedGui.awaitShutdown(5_000L);
    }

    /**
     * Test utility: parks the first {@code fetchAll} after the snapshot data was captured
     * but before it is returned, so its completion can be delayed behind a newer refresh.
     */
    private static final class GatedServerGuiData extends ServerGuiData {
        final java.util.concurrent.CountDownLatch firstFetchArrived = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch releaseFirstFetch = new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.atomic.AtomicInteger fetches = new java.util.concurrent.atomic.AtomicInteger();

        GatedServerGuiData(TcpServer server, Path storageRoot, PathLockManager locks,
                           UploadStagingManager staging) {
            super(server, storageRoot, locks, staging);
        }

        @Override
        public ServerGuiData.Snapshot fetchAll(int auditLimit) {
            ServerGuiData.Snapshot snapshot = super.fetchAll(auditLimit);
            if (fetches.incrementAndGet() == 1) {
                firstFetchArrived.countDown();
                try {
                    releaseFirstFetch.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while gated", e);
                }
            }
            return snapshot;
        }
    }

    @Test
    void auditLimitFieldValidationSurfacesTuiParityError() throws Exception {
        SwingUtilities.invokeAndWait(() -> gui.auditLimitField().setText("notanumber"));
        SwingUtilities.invokeLater(gui::refreshAsync);
        pumpUntil(() -> gui.messageLabel().getText().contains("Invalid count 'notanumber'"), 2_000L);
        assertTrue(gui.messageLabel().getText().contains("Invalid count 'notanumber'"));
    }

    @Test
    void consoleMirrorAndTerminalWireLogBothRedactCredentials() throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode payload = JsonCodec.newObject();
        payload.put("username", "alice");
        payload.put("password", "s3cret-pass");
        WireLogger.logTx("test-peer", JsonCodec.toFrame(Envelope.request("req-1", "AUTH_LOGIN", payload)));

        SwingUtilities.invokeAndWait(gui::drainConsole);
        pumpEdt();

        String consoleText = gui.consoleText();
        assertTrue(consoleText.contains("\"password\":\"***\""), consoleText);
        assertFalse(consoleText.contains("s3cret-pass"), "secret must not appear in the GUI console");
        assertEquals(1, terminalLines.size(), "the terminal TX/RX wire line must stay visible");
        assertTrue(terminalLines.get(0).contains("TX ->"), terminalLines.get(0));
        assertTrue(terminalLines.get(0).contains("AUTH_LOGIN"), terminalLines.get(0));
        assertTrue(terminalLines.get(0).contains("\"password\":\"[REDACTED]\""),
                "the terminal wire log must redact the credential too: " + terminalLines.get(0));
        assertFalse(terminalLines.get(0).contains("s3cret-pass"),
                "secret must not appear on the terminal either");
    }

    @Test
    void startAutoRefreshMustRunOnEventDispatchThread() throws Exception {
        java.util.concurrent.atomic.AtomicReference<Throwable> thrown =
                new java.util.concurrent.atomic.AtomicReference<>();
        Thread offEdt = new Thread(() -> {
            try {
                gui.startAutoRefresh();
            } catch (Throwable t) {
                thrown.set(t);
            }
        }, "off-edt-start-auto-refresh");
        offEdt.start();
        offEdt.join(2_000L);
        assertFalse(offEdt.isAlive());
        assertInstanceOf(IllegalStateException.class, thrown.get(),
                "startAutoRefresh must refuse to run off the EDT");
    }

    @Test
    void autoRefreshPicksUpNewSessionsWithoutManualRefresh() throws Exception {
        SwingUtilities.invokeAndWait(gui::startAutoRefresh);
        try (Socket client = new Socket("127.0.0.1", server.actualPort())) {
            awaitRegisteredSession();
            pumpUntil(() -> gui.sessionsTable().getModel().getRowCount() == 1, 5_000L);
            assertEquals(1, gui.sessionsTable().getModel().getRowCount());
        }
    }

    @Test
    void requestQuitStopsServerClosesStagingCountsLatchAndRestoresSink() throws Exception {
        SwingUtilities.invokeAndWait(gui::requestQuit);

        assertTrue(gui.awaitShutdown(5_000L), "shutdown must finish promptly");
        assertEquals(0L, gui.stopLatch().getCount());
        assertFalse(server.isRunning());
        SwingUtilities.invokeAndWait(() -> assertFalse(gui.frame().isVisible()));
        WireLogger.logClose("post-quit-peer", "probe");
        assertEquals(1, terminalLines.size(),
                "wire sink must be restored to the pre-GUI sink after quit");
        assertTrue(terminalLines.get(0).contains("post-quit-peer"));
    }

    private void awaitRegisteredSession() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000L;
        List<com.fileshare.server.net.ClientSession> snapshot = server.registry().snapshot();
        while (snapshot.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L);
            snapshot = server.registry().snapshot();
        }
        assertFalse(snapshot.isEmpty(), "client session must be registered");
    }

    private static void pumpEdt() throws Exception {
        for (int i = 0; i < 5; i++) {
            SwingUtilities.invokeAndWait(() -> {
            });
            Thread.sleep(10L);
        }
    }

    private static void pumpUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            SwingUtilities.invokeAndWait(() -> {
            });
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20L);
        }
        SwingUtilities.invokeAndWait(() -> {
        });
    }
}
