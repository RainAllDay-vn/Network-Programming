package com.fileshare.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.storage.FileMetadataStore;
import com.fileshare.server.storage.GroupStore;
import com.fileshare.server.storage.UploadStagingManager;
import com.fileshare.server.storage.UserStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * Pure-Java verification suite for Slice 0 wire framing, JSON envelopes,
 * fragmentation/concatenation, bounds checks, and HEARTBEAT_PING.
 */
public final class Slice0VerificationRunner {

    private Slice0VerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        List<String> capturedLogs = new CopyOnWriteArrayList<>();
        WireLogger.setSink(line -> {
            capturedLogs.add(line);
            synchronized (WireLogger.CONSOLE_LOCK) {
                System.out.println(line);
            }
        });

        Path tempStorage = Files.createTempDirectory("slice0-verify-");
        UserStore userStore = new UserStore(tempStorage);
        GroupStore groupStore = new GroupStore(tempStorage, userStore);
        FileMetadataStore fileStore = new FileMetadataStore(tempStorage, groupStore);
        GroupLockManager lockManager = new GroupLockManager();
        UploadStagingManager uploadManager =
                new UploadStagingManager(tempStorage, groupStore, fileStore, lockManager);
        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter(userStore, groupStore, fileStore, lockManager, uploadManager);

        try (TcpServer server = new TcpServer(0, registry, router)) {
            server.start();
            int port = server.actualPort();
            System.out.println("=== Running Slice 0 Verification on port " + port + " ===");

            testHeartbeatPingAndWireOrder(port, capturedLogs);
            testTcpFragmentationOneByteAtATime(port);
            testTcpConcatenationMultipleFrames(port);
            testInvalidLengthZeroClosesConnection(port);
            testInvalidLengthOversizedClosesConnection(port);
            testUnknownFrameTypeClosesConnection(port);
            testUnknownCommandReturnsErrorEnvelope(port);
            testUnexpectedBinaryChunkReturnsBadRequest(port);

            waitForZeroSessions(registry);
            System.out.println("=== ALL 8 SLICE 0 TESTS PASSED ===");
        } finally {
            WireLogger.resetSink();
            deleteRecursively(tempStorage);
        }
    }

    private static void testHeartbeatPingAndWireOrder(int port, List<String> logs) throws Exception {
        logs.clear();
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            ObjectNode reqPayload = JsonCodec.newObject();
            reqPayload.put("timestamp", 1700000000123L);
            LtvFrame reqFrame = JsonCodec.toFrame(Envelope.request("r1", "HEARTBEAT_PING", reqPayload));

            LtvCodec.writeFrame(s.getOutputStream(), reqFrame);
            LtvFrame respFrame = LtvCodec.readFrame(s.getInputStream());
            assertNotNull(respFrame, "Expected response frame");

            Envelope resp = JsonCodec.fromFrame(respFrame);
            assertEquals(1, resp.v(), "Envelope version");
            assertEquals(Envelope.KIND_RESPONSE, resp.kind(), "Envelope kind");
            assertEquals("r1", resp.reqId(), "reqId");
            assertEquals("HEARTBEAT_PING", resp.cmd(), "cmd");
            assertTrue(resp.isOk(), "Expected ok=true");
            assertTrue(resp.error() == null, "Expected null error");
            assertTrue(resp.payload().get("pong").asBoolean(), "Expected pong=true");
            assertEquals(1700000000123L, resp.payload().get("timestamp").asLong(), "Echoed timestamp");
            assertTrue(resp.payload().get("serverTime").asLong() > 0, "Positive serverTime");
        }

        int rxIdx = indexOfLogContaining(logs, "[RX <-]", "\"reqId\":\"r1\"");
        int txIdx = indexOfLogContaining(logs, "[TX ->]", "\"reqId\":\"r1\"");
        assertTrue(rxIdx >= 0 && txIdx > rxIdx, "Server must log RX before TX for r1");
        System.out.println("[PASS] Test 1: HEARTBEAT_PING round-trip & wire order");
    }

    private static void testTcpFragmentationOneByteAtATime(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            s.setTcpNoDelay(true);

            ObjectNode reqPayload = JsonCodec.newObject();
            reqPayload.put("timestamp", 42L);
            byte[] wireBytes = toRawWireBytes(JsonCodec.toFrame(Envelope.request("r-frag", "HEARTBEAT_PING", reqPayload)));

            OutputStream out = s.getOutputStream();
            for (int i = 0; i < wireBytes.length; i++) {
                out.write(wireBytes, i, 1);
                out.flush();
                if (i < 6) {
                    Thread.sleep(2);
                }
            }

            LtvFrame respFrame = LtvCodec.readFrame(s.getInputStream());
            assertNotNull(respFrame, "Expected response after fragmented send");
            Envelope resp = JsonCodec.fromFrame(respFrame);
            assertEquals("r-frag", resp.reqId(), "Fragmented reqId");
            assertTrue(resp.isOk(), "Fragmented response ok");
            assertEquals(42L, resp.payload().get("timestamp").asLong(), "Fragmented timestamp");
        }
        System.out.println("[PASS] Test 2: TCP fragmentation (1 byte at a time)");
    }

    private static void testTcpConcatenationMultipleFrames(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);

            byte[] f1 = toRawWireBytes(JsonCodec.toFrame(
                    Envelope.request("r-cat-1", "HEARTBEAT_PING", JsonCodec.newObject().put("timestamp", 101L))));
            byte[] f2 = toRawWireBytes(JsonCodec.toFrame(
                    Envelope.request("r-cat-2", "HEARTBEAT_PING", JsonCodec.newObject().put("timestamp", 202L))));

            byte[] combined = new byte[f1.length + f2.length];
            System.arraycopy(f1, 0, combined, 0, f1.length);
            System.arraycopy(f2, 0, combined, f1.length, f2.length);

            OutputStream out = s.getOutputStream();
            out.write(combined);
            out.flush();

            InputStream in = s.getInputStream();
            Envelope r1 = JsonCodec.fromFrame(LtvCodec.readFrame(in));
            Envelope r2 = JsonCodec.fromFrame(LtvCodec.readFrame(in));

            assertEquals("r-cat-1", r1.reqId(), "First concatenated reqId");
            assertEquals(101L, r1.payload().get("timestamp").asLong(), "First concatenated timestamp");
            assertEquals("r-cat-2", r2.reqId(), "Second concatenated reqId");
            assertEquals(202L, r2.payload().get("timestamp").asLong(), "Second concatenated timestamp");
        }
        System.out.println("[PASS] Test 3: TCP concatenation (2 frames in single write)");
    }

    private static void testInvalidLengthZeroClosesConnection(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{0, 0, 0, 0}); // N = 0 (< 1)
            out.flush();
            assertExpectServerClosed(s.getInputStream(), "N=0");
        }
        System.out.println("[PASS] Test 4: Invalid LTV length N=0 closes connection");
    }

    private static void testInvalidLengthOversizedClosesConnection(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            int badLen = LtvFrame.MAX_FRAME_LENGTH + 1; // 1_048_577
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{
                    (byte) (badLen >>> 24),
                    (byte) (badLen >>> 16),
                    (byte) (badLen >>> 8),
                    (byte) badLen,
                    0x00
            });
            out.flush();
            assertExpectServerClosed(s.getInputStream(), "N=1_048_577");
        }
        System.out.println("[PASS] Test 5: Oversized LTV length N=1,048,577 closes connection");
    }

    private static void testUnknownFrameTypeClosesConnection(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{0, 0, 0, 5, 0x02, 1, 2, 3, 4}); // Type 0x02 invalid
            out.flush();
            assertExpectServerClosed(s.getInputStream(), "Type=0x02");
        }
        System.out.println("[PASS] Test 6: Unknown frame type 0x02 closes connection");
    }

    private static void testUnknownCommandReturnsErrorEnvelope(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            LtvFrame req = JsonCodec.toFrame(Envelope.request("r-err", "NOOP_TEST", JsonCodec.newObject()));
            LtvCodec.writeFrame(s.getOutputStream(), req);

            Envelope resp = JsonCodec.fromFrame(LtvCodec.readFrame(s.getInputStream()));
            assertEquals("r-err", resp.reqId(), "Error reqId");
            assertEquals("NOOP_TEST", resp.cmd(), "Error cmd");
            assertTrue(!resp.isOk(), "Expected ok=false");
            assertNotNull(resp.error(), "Expected error object");
            assertEquals("UNKNOWN_COMMAND", resp.error().code(), "Error code");
        }
        System.out.println("[PASS] Test 7: Unsupported command returns structured error envelope");
    }

    private static void testUnexpectedBinaryChunkReturnsBadRequest(int port) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            LtvFrame bin = LtvFrame.binaryChunk(UUID.randomUUID(), 0L, new byte[]{10, 20, 30, 40});
            LtvCodec.writeFrame(s.getOutputStream(), bin);

            Envelope resp = JsonCodec.fromFrame(LtvCodec.readFrame(s.getInputStream()));
            assertTrue(!resp.isOk(), "Expected ok=false for unexpected binary chunk");
            assertEquals("BAD_REQUEST", resp.error().code(), "Expected BAD_REQUEST");
        }
        System.out.println("[PASS] Test 8: Unexpected Type 0x01 returns BAD_REQUEST");
    }

    private static byte[] toRawWireBytes(LtvFrame frame) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        LtvCodec.writeFrame(baos, frame);
        return baos.toByteArray();
    }

    private static void assertExpectServerClosed(InputStream in, String label) throws IOException {
        try {
            int b = in.read();
            assertEquals(-1, b, "Expected server to close socket on " + label);
        } catch (IOException expectedOnClose) {
            // Connection reset by peer also confirms server closed the socket immediately.
        }
    }

    private static void waitForZeroSessions(SessionRegistry registry) throws InterruptedException {
        for (int i = 0; i < 40; i++) {
            if (registry.count() == 0) {
                return;
            }
            Thread.sleep(25);
        }
        assertEquals(0, registry.count(), "Expected all sessions unregistered after disconnect");
    }

    private static int indexOfLogContaining(List<String> logs, String part1, String part2) {
        for (int i = 0; i < logs.size(); i++) {
            String line = logs.get(i);
            if (line.contains(part1) && line.contains(part2)) {
                return i;
            }
        }
        return -1;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    private static void assertNotNull(Object obj, String msg) {
        if (obj == null) {
            throw new AssertionError("Expected non-null: " + msg);
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " -> expected=" + expected + ", actual=" + actual);
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
