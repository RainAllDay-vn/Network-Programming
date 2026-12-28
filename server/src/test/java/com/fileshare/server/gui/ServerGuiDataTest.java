package com.fileshare.server.gui;

import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ConnectionState;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerGuiDataTest {

    @TempDir
    Path tempDir;

    private PathLockManager lockManager;
    private UploadStagingManager uploadStagingManager;
    private TcpServer server;
    private UserStore userStore;
    private GroupStore groupStore;
    private UserRecord alice;
    private com.fileshare.server.storage.GroupRecord group;

    @BeforeEach
    void setUp() throws Exception {
        WireLogger.setSink(line -> {
        });
        userStore = new UserStore(tempDir);
        groupStore = new GroupStore(tempDir, userStore);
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
    }

    @AfterEach
    void tearDown() {
        try {
            server.close();
        } finally {
            try {
                uploadStagingManager.close();
            } finally {
                WireLogger.resetSink();
            }
        }
    }

    @Test
    void sessionRowsListRealConnectionsAndDeriveGuestLabel() throws Exception {
        int port = server.actualPort();
        try (Socket client = new Socket("127.0.0.1", port)) {
            List<com.fileshare.server.net.ClientSession> snapshot = awaitRegisteredSession(2_000L);
            assertEquals(1, snapshot.size());

            ServerGuiData data = new ServerGuiData(server, tempDir, lockManager, uploadStagingManager);
            List<ServerGuiData.SessionRow> rows = data.sessionRows();

            assertEquals(1, rows.size());
            ServerGuiData.SessionRow row = rows.get(0);
            assertEquals(snapshot.get(0).connId(), row.connId());
            assertTrue(row.remoteAddress().contains("127.0.0.1"), row.remoteAddress());
            assertEquals(ConnectionState.CONNECTED, row.state());
            assertEquals("guest", row.userLabel());
        }
    }

    @Test
    void sessionRowsDeriveAuthenticatedUserLabelWithId() throws Exception {
        int port = server.actualPort();
        try (Socket client = new Socket("127.0.0.1", port)) {
            com.fileshare.server.net.ClientSession session = awaitRegisteredSession(2_000L).get(0);
            session.markNegotiated();
            session.bindUser(7L, "bob", "Bob B");

            ServerGuiData data = new ServerGuiData(server, tempDir, lockManager, uploadStagingManager);
            List<ServerGuiData.SessionRow> rows = data.sessionRows();

            assertEquals(1, rows.size());
            assertEquals("bob (id=7)", rows.get(0).userLabel());
        }
    }

    @Test
    void lockRowsMirrorPathLockManagerSnapshot() throws Exception {
        try (PathLockManager.LockLease readLease = lockManager.tryReadLock(1L, "/docs/readme.txt").orElseThrow();
             PathLockManager.LockLease writeLease =
                     lockManager.tryWriteLock(2L, "/incoming/data.bin", false).orElseThrow()) {
            ServerGuiData data = new ServerGuiData(server, tempDir, lockManager, uploadStagingManager);
            List<ServerGuiData.LockRow> rows = data.lockRows();

            assertEquals(2, rows.size());
            ServerGuiData.LockRow read = rows.stream()
                    .filter(r -> r.path().equals("/docs/readme.txt")).findFirst().orElseThrow();
            assertEquals(1L, read.groupId());
            assertEquals(1, read.activeReaders());
            assertEquals(false, read.writeLocked());

            ServerGuiData.LockRow write = rows.stream()
                    .filter(r -> r.path().equals("/incoming/data.bin")).findFirst().orElseThrow();
            assertEquals(2L, write.groupId());
            assertEquals(0, write.activeReaders());
            assertEquals(true, write.writeLocked());
        }
    }

    @Test
    void transferRowsMirrorActiveStagedUploads() throws Exception {
        uploadStagingManager.initUpload(
                "conn-x", alice.userId(), alice.username(), group.groupId(), "/report.bin", 1234L, false);
        byte[] chunk = new byte[512];
        uploadStagingManager.ingestChunk(
                "conn-x",
                uploadStagingManager.activeUploads().get(0).transferId(),
                0L,
                chunk);

        ServerGuiData data = new ServerGuiData(server, tempDir, lockManager, uploadStagingManager);
        List<ServerGuiData.TransferRow> rows = data.transferRows();

        assertEquals(1, rows.size());
        ServerGuiData.TransferRow row = rows.get(0);
        assertEquals(ServerGuiData.TransferDirection.UPLOAD, row.direction());
        assertEquals(41, row.percent());
        assertEquals("conn-x", row.connId());
        assertEquals("alice", row.username());
        assertEquals(group.groupId(), row.groupId());
        assertEquals("/report.bin", row.relativePath());
        assertEquals(512L, row.transferredBytes());
        assertEquals(1234L, row.fileSize());
        assertTrue(row.idleMs() >= 0L);
        assertNotNull(row.transferId(), "transfer id must mirror the staged upload");
    }

    @Test
    void transferRowsIncludeRunningDownloadsUntilTheyEnd() throws Exception {
        try (Socket client = new Socket("127.0.0.1", server.actualPort())) {
            awaitRegisteredSession(2_000L);
            var session = server.registry().snapshot().get(0);
            java.util.UUID transferId = java.util.UUID.randomUUID();
            session.reportDownloadProgress(new com.fileshare.server.net.ClientSession.DownloadProgress(
                    transferId, group.groupId(), "/big.bin", 50L, 200L, System.currentTimeMillis()));

            ServerGuiData data = new ServerGuiData(server, tempDir, lockManager, uploadStagingManager);
            List<ServerGuiData.TransferRow> rows = data.transferRows();
            assertEquals(1, rows.size());
            assertEquals(ServerGuiData.TransferDirection.DOWNLOAD, rows.get(0).direction());
            assertEquals(transferId, rows.get(0).transferId());
            assertEquals("/big.bin", rows.get(0).relativePath());
            assertEquals(25, rows.get(0).percent());

            session.reportDownloadProgress(null);
            assertTrue(data.transferRows().isEmpty());
        }
    }

    @Test
    void statusSummaryAggregatesCountsAndEndpointPort() throws Exception {
        try (Socket client = new Socket("127.0.0.1", server.actualPort())) {
            awaitRegisteredSession(2_000L);
            lockManager.tryWriteLock(group.groupId(), "/incoming/data.bin", false).orElseThrow();
            uploadStagingManager.initUpload(
                    "conn-x", alice.userId(), alice.username(), group.groupId(), "/report.bin", 1234L, false);

            ServerGuiData data = new ServerGuiData(server, tempDir, lockManager, uploadStagingManager);
            ServerGuiData.StatusSummary summary = data.statusSummary();

            int port = server.actualPort();
            assertTrue(summary.endpoint().endsWith(":" + port),
                    "endpoint must end with the actual bound port, was: " + summary.endpoint());
            assertEquals(tempDir.toString(), summary.storage());
            assertEquals(1, summary.sessions());
            assertEquals(1, summary.locks());
            assertEquals(1, summary.uploads());
        }
    }

    @Test
    void statusSummaryToleratesNullManagersWithZeroCounts() {
        ServerGuiData data = new ServerGuiData(server, tempDir, null, null);
        ServerGuiData.StatusSummary summary = data.statusSummary();

        assertEquals(0, summary.sessions());
        assertEquals(0, summary.locks());
        assertEquals(0, summary.uploads());
        assertTrue(data.lockRows().isEmpty());
        assertTrue(data.transferRows().isEmpty());
    }

    @Test
    void auditRowsMapEntriesAndDeriveActorLabels() throws Exception {
        AuditLogger auditLogger = new AuditLogger(tempDir);
        auditLogger.record(42L, "seeduser", "FIRST_ACTION", "target-one", 7L, "OK", "", "");
        auditLogger.record(9L, "", "SECOND_ACTION", "target-two", 7L, "DENIED", "AUTH_DENIED", "no");

        ServerGuiData data = new ServerGuiData(server, tempDir, lockManager, uploadStagingManager);

        List<ServerGuiData.AuditRow> rows = data.auditRows(20);
        assertEquals(2, rows.size());
        assertEquals("seeduser (#42)", rows.get(0).actorLabel());
        assertEquals("FIRST_ACTION", rows.get(0).action());
        assertEquals("#9", rows.get(1).actorLabel());
        assertEquals("SECOND_ACTION", rows.get(1).action());
        assertEquals("DENIED", rows.get(1).outcome());
        assertEquals("AUTH_DENIED", rows.get(1).errorCode());

        List<ServerGuiData.AuditRow> limited = data.auditRows(1);
        assertEquals(1, limited.size());
        assertEquals("SECOND_ACTION", limited.get(0).action(), "limit must keep the newest entries");
    }

    @Test
    void parseAuditLimitDefaultsToTwentyWhenBlank() {
        assertEquals(20, ServerGuiData.parseAuditLimit("").value());
        assertEquals(20, ServerGuiData.parseAuditLimit("   ").value());
        assertEquals(20, ServerGuiData.parseAuditLimit(null).value());
        assertNull(ServerGuiData.parseAuditLimit("").error());
    }

    @Test
    void parseAuditLimitRejectsNonNumericInput() {
        ServerGuiData.AuditLimit result = ServerGuiData.parseAuditLimit("notanumber");
        assertNull(result.value());
        assertEquals("Invalid count 'notanumber'. Usage: logs (audit) [n]", result.error());
    }

    @Test
    void parseAuditLimitRejectsNonPositiveCounts() {
        ServerGuiData.AuditLimit zero = ServerGuiData.parseAuditLimit("0");
        assertNull(zero.value());
        assertEquals("Count must be a positive integer. Usage: logs (audit) [n]", zero.error());

        ServerGuiData.AuditLimit negative = ServerGuiData.parseAuditLimit("-5");
        assertNull(negative.value());
        assertEquals("Count must be a positive integer. Usage: logs (audit) [n]", negative.error());

        assertEquals(5, ServerGuiData.parseAuditLimit("5").value());
    }

    private List<com.fileshare.server.net.ClientSession> awaitRegisteredSession(long timeoutMs)
            throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        List<com.fileshare.server.net.ClientSession> snapshot = server.registry().snapshot();
        while (snapshot.isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L);
            snapshot = server.registry().snapshot();
        }
        return snapshot;
    }
}
