package com.fileshare.server.net;

import com.fileshare.server.concurrency.PathLockManager;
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

import java.io.IOException;
import java.net.Socket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionRegistryTest {

    @TempDir
    Path tempDir;

    private UploadStagingManager uploadManager;
    private RequestRouter router;
    private SessionRegistry registry;

    @BeforeEach
    void setUp() throws IOException {
        WireLogger.setSink(line -> {
        });
        UserStore userStore = new UserStore(tempDir);
        GroupStore groupStore = new GroupStore(tempDir, userStore);
        FileMetadataStore fileStore = new FileMetadataStore(tempDir, groupStore);
        EventStore eventStore = new EventStore(tempDir);
        PathLockManager lockManager = new PathLockManager();
        registry = new SessionRegistry();
        uploadManager = new UploadStagingManager(
                tempDir, groupStore, fileStore, lockManager, UploadStagingManager.DEFAULT_MAX_UPLOAD_BYTES, 0L, 0L);
        router = new RequestRouter(userStore, groupStore, fileStore, lockManager, uploadManager, eventStore, registry);
    }

    @AfterEach
    void tearDown() {
        try {
            registry.closeAll();
        } finally {
            uploadManager.close();
            WireLogger.resetSink();
        }
    }

    @Test
    void generatesMonotonicConnectionIds() {
        assertEquals("conn#1", registry.nextConnectionId());
        assertEquals("conn#2", registry.nextConnectionId());
        assertEquals("conn#3", registry.nextConnectionId());
    }

    @Test
    void findByUserIdReturnsAllConcurrentAuthenticatedSessionsForUser() {
        ClientSession s1 = newSession();
        ClientSession s2 = newSession();
        ClientSession s3 = newSession();
        ClientSession unauth = newSession();

        registry.register(s1);
        registry.register(s2);
        registry.register(s3);
        registry.register(unauth);

        s1.bindUser(10L, "alice", "Alice");
        s2.bindUser(10L, "alice", "Alice");
        s3.bindUser(20L, "bob", "Bob");

        List<ClientSession> aliceSessions = registry.findByUserId(10L);
        assertEquals(2, aliceSessions.size());
        assertEquals(java.util.Set.of(s1.connId(), s2.connId()),
                aliceSessions.stream().map(ClientSession::connId).collect(java.util.stream.Collectors.toSet()));

        List<ClientSession> bobSessions = registry.findByUserId(20L);
        assertEquals(1, bobSessions.size());
        assertEquals(s3.connId(), bobSessions.get(0).connId());

        assertTrue(registry.findByUserId(999L).isEmpty());
        assertEquals(s1.connId(), registry.findByConnId(s1.connId()).orElseThrow().connId());
        assertTrue(registry.findByConnId("missing-conn").isEmpty());
    }

    @Test
    void unregisterRemovesMatchingSessionOnly() {
        ClientSession s1 = newSession();
        ClientSession s2 = newSession();
        s1.bindUser(5L, "alice", "Alice");
        s2.bindUser(5L, "alice", "Alice");

        registry.register(s1);
        registry.register(s2);
        assertEquals(2, registry.count());

        ClientSession imposter = new ClientSession(s1.connId(), new Socket(), registry, router);
        registry.unregister(imposter);
        assertEquals(2, registry.count());

        registry.unregister(s1);
        assertEquals(1, registry.count());
        List<ClientSession> remaining = registry.findByUserId(5L);
        assertEquals(1, remaining.size());
        assertEquals(s2.connId(), remaining.get(0).connId());
    }

    @Test
    void closeAllDisconnectsClearsAuthAndEmptiesRegistry() {
        ClientSession s1 = newSession();
        ClientSession s2 = newSession();
        s1.bindUser(1L, "alice", "Alice");
        s2.bindUser(2L, "bob", "Bob");

        registry.register(s1);
        registry.register(s2);
        assertEquals(2, registry.count());

        registry.closeAll();

        assertEquals(0, registry.count());
        assertTrue(registry.snapshot().isEmpty());
        assertTrue(registry.findByUserId(1L).isEmpty());
        assertEquals(ConnectionState.DISCONNECTED, s1.state());
        assertEquals(ConnectionState.DISCONNECTED, s2.state());
        assertFalse(s1.isAuthenticated());
        assertFalse(s2.isAuthenticated());
    }

    @Test
    void tcpServerLogsRxBeforeTxAndUnregistersSessionOnDisconnect() throws Exception {
        List<String> logs = new CopyOnWriteArrayList<>();
        WireLogger.setSink(logs::add);

        try (TcpServer server = new TcpServer(0, registry, router)) {
            server.start();
            try (Socket sock = new Socket("127.0.0.1", server.actualPort())) {
                sock.setSoTimeout(3000);
                LtvFrame req = JsonCodec.toFrame(Envelope.request(
                        "r-wire-order",
                        "HEARTBEAT_PING",
                        JsonCodec.newObject().put("timestamp", 1700000000123L)));
                LtvCodec.writeFrame(sock.getOutputStream(), req);

                Envelope resp = JsonCodec.fromFrame(LtvCodec.readFrame(sock.getInputStream()));
                assertTrue(resp.isOk());
                assertEquals("r-wire-order", resp.reqId());
            }

            long deadline = System.currentTimeMillis() + 2_000L;
            while (registry.count() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertEquals(0, registry.count());
        }

        int rxIdx = -1;
        int txIdx = -1;
        for (int i = 0; i < logs.size(); i++) {
            String line = logs.get(i);
            if (line.contains("[RX <-]") && line.contains("\"reqId\":\"r-wire-order\"")) {
                rxIdx = i;
            } else if (line.contains("[TX ->]") && line.contains("\"reqId\":\"r-wire-order\"")) {
                txIdx = i;
            }
        }
        assertTrue(rxIdx >= 0 && txIdx > rxIdx, "Server must log RX before TX for r-wire-order");
    }

    private ClientSession newSession() {
        return new ClientSession(registry.nextConnectionId(), new Socket(), registry, router);
    }
}
