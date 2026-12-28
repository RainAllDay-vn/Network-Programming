package com.fileshare.client.net;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.common.PayloadTraceConfig;
import com.fileshare.common.PayloadTracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Payload-level behavior of the client {@link WireLogger}: secrets redacted even from default
 * logs, bounded JSON, shared payload formatting when tracing is enabled (single line per frame,
 * hex dumps for binary chunks), and sink failures isolated from the transport.
 */
class WireLoggerPayloadTest {

    private ServerSocket serverSocket;
    private ServerConnection connection;
    private ExecutorService stubExecutor;
    private final List<String> lines = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        WireLogger.setSink(lines::add);
        stubExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "wire-payload-test-stub");
            t.setDaemon(true);
            return t;
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (connection != null) {
                connection.close();
            }
        } finally {
            try {
                if (serverSocket != null) {
                    serverSocket.close();
                }
            } finally {
                try {
                    if (stubExecutor != null) {
                        stubExecutor.shutdownNow();
                        stubExecutor.awaitTermination(2, TimeUnit.SECONDS);
                    }
                } finally {
                    PayloadTracer.disable();
                    WireLogger.resetSink();
                }
            }
        }
    }

    @Test
    void defaultLogTxRedactsPasswordsEvenWhenTracingDisabled() throws ProtocolException {
        assertFalse(PayloadTracer.isEnabled());
        LtvFrame frame = LtvFrame.json(
                "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\","
                        + "\"payload\":{\"username\":\"alice\",\"password\":\"hunter2\"}}");

        WireLogger.logTx("test-peer", frame);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.startsWith("["), line);
        assertTrue(line.contains("[TX ->] [test-peer]"), line);
        assertTrue(line.contains("type=0x00"), line);
        assertTrue(line.contains("json={\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\","
                + "\"payload\":{\"username\":\"alice\",\"password\":\"[REDACTED]\"}}"), line);
        assertFalse(line.contains("hunter2"), line);
    }

    @Test
    void defaultLogTxCapsVeryLongJson() throws ProtocolException {
        String json = "{\"note\":\"" + "x".repeat(3000) + "\"}";
        WireLogger.logTx("test-peer", LtvFrame.json(json));

        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("...(+" + (json.length() - 2048) + " chars truncated)"),
                lines.get(0));
    }

    @Test
    void defaultBinaryLogUsesTransferIdFieldAndHeadHexSummary() throws ProtocolException {
        UUID transferId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        LtvFrame frame = LtvFrame.binaryChunk(transferId, 512L, new byte[] {0x0A, (byte) 0xBC, 0x12});

        WireLogger.logTx("test-peer", frame);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("len=28"), line);
        assertTrue(line.contains("type=0x01"), line);
        assertTrue(line.contains("transferId=11111111-2222-3333-4444-555555555555"), line);
        assertTrue(line.contains("offset=512"), line);
        assertTrue(line.contains("chunkLen=3"), line);
        assertTrue(line.contains("headHex=0abc12"), line);
        assertFalse(line.contains("\n"), line);
    }

    @Test
    void tracingWithCompleteHexDumpAddsDirectionLabeledDumpToTheSingleFrameLine() throws ProtocolException {
        PayloadTracer.configure(PayloadTraceConfig.defaults()
                .withBinaryHexDump(true)
                .withMaxBinaryDumpBytes(Integer.MAX_VALUE));
        UUID transferId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] data = new byte[300];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) (0x20 + (i % 0x5F));
        }
        LtvFrame frame = LtvFrame.binaryChunk(transferId, 0L, data);

        WireLogger.logTx("test-peer", frame);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("[TX ->] [test-peer]"), line);
        assertTrue(line.contains("transferId=11111111-2222-3333-4444-555555555555"), line);
        assertTrue(line.contains("  00000000  20 21 22 23 24 25 26 27  28 29 2a 2b 2c 2d 2e 2f  | !\"#$%&'()*+,-./|"),
                line);
        assertTrue(line.contains("  00000120  23 24 25 26 27 28 29 2a  2b 2c 2d 2e"), line);
        assertFalse(line.contains("bytes truncated)"), line);
        assertFalse(line.contains("headHex="), line);
    }

    @Test
    void throwingSinkDoesNotBreakFrameLogging() throws ProtocolException {
        WireLogger.setSink(line -> {
            throw new IllegalStateException("sink exploded");
        });
        LtvFrame frame = LtvFrame.json("{\"cmd\":\"PING\"}");

        assertDoesNotThrow(() -> WireLogger.logTx("test-peer", frame));
        assertDoesNotThrow(() -> WireLogger.logRx("test-peer", frame));
        assertDoesNotThrow(() -> WireLogger.logClose("test-peer", "test"));
    }

    @Test
    void tracedConnectionLogsExactlyOneLinePerFrameWithRedactedTxAndDumpedRxChunks() throws Exception {
        PayloadTracer.configure(PayloadTraceConfig.defaults().withBinaryHexDump(true));

        serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        UUID transferId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] chunk = "hello-chunk-data".getBytes(StandardCharsets.US_ASCII);

        stubExecutor.submit(() -> {
            try (Socket socket = serverSocket.accept()) {
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();
                Envelope helloReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
                ObjectNode helloOk = JsonCodec.newObject()
                        .put("protocolVersion", ServerConnection.PROTOCOL_VERSION)
                        .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                        .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                        .put("maxUploadBytes", 1024L);
                LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(helloReq.reqId(), helloOk)));

                Envelope loginReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
                assertEquals("AUTH_LOGIN", loginReq.cmd());
                LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(loginReq.reqId(), JsonCodec.newObject())));
                LtvCodec.writeFrame(out, LtvFrame.binaryChunk(transferId, 0L, chunk));
            }
            return null;
        });

        connection = new ServerConnection();
        connection.connect("127.0.0.1", port);
        try (ServerConnection.BinaryChunkInbox inbox = connection.openBinaryInbox()) {
            ObjectNode login = JsonCodec.newObject()
                    .put("username", "alice")
                    .put("password", "hunter2");
            connection.sendRequest("AUTH_LOGIN", login);
            LtvFrame rxChunk = inbox.pollChunk(java.time.Duration.ofSeconds(5));
            assertNotNull(rxChunk);
        }

        List<String> txLogin = lines.stream().filter(l -> l.contains("[TX ->]") && l.contains("AUTH_LOGIN")).toList();
        assertEquals(1, txLogin.size(), "exactly one TX log line for the AUTH_LOGIN frame: " + txLogin);
        assertTrue(txLogin.get(0).contains("[REDACTED]"), txLogin.get(0));
        assertFalse(txLogin.get(0).contains("hunter2"), txLogin.get(0));

        List<String> rxChunk = lines.stream().filter(l -> l.contains("[RX <-]") && l.contains("transferId=")).toList();
        assertEquals(1, rxChunk.size(), "exactly one RX log line for the binary chunk frame: " + rxChunk);
        assertTrue(rxChunk.get(0).contains(
                "  00000000  68 65 6c 6c 6f 2d 63 68  75 6e 6b 2d 64 61 74 61  |hello-chunk-data|"),
                rxChunk.get(0));
        assertFalse(lines.stream().anyMatch(l -> l.contains("hunter2")),
                "no log line may contain the password: " + lines);
    }

}
