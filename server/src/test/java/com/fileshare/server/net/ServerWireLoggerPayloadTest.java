package com.fileshare.server.net;

import com.fileshare.common.PayloadTraceConfig;
import com.fileshare.common.PayloadTracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.ProtocolException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Payload-level behavior of the server {@link WireLogger}: secrets redacted even from default
 * logs (the server RX path sees {@code AUTH_LOGIN} requests), bounded JSON, shared payload
 * formatting when tracing is enabled (single line per frame, direction-labeled hex dumps for
 * served download chunks), and sink failures isolated from session threads.
 */
class ServerWireLoggerPayloadTest {

    private final List<String> lines = new ArrayList<>();

    @BeforeEach
    void setUp() {
        WireLogger.setSink(lines::add);
    }

    @AfterEach
    void tearDown() {
        PayloadTracer.disable();
        WireLogger.resetSink();
    }

    @Test
    void defaultLogRxRedactsPasswordsFromClientLoginRequests() throws ProtocolException {
        assertFalse(PayloadTracer.isEnabled());
        LtvFrame frame = LtvFrame.json(
                "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\","
                        + "\"payload\":{\"username\":\"alice\",\"password\":\"hunter2\"}}");

        WireLogger.logRx("conn#1 /127.0.0.1:51000", frame);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("[RX <-] [conn#1 /127.0.0.1:51000]"), line);
        assertTrue(line.contains("json={\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\","
                + "\"payload\":{\"username\":\"alice\",\"password\":\"[REDACTED]\"}}"), line);
        assertFalse(line.contains("hunter2"), line);
    }

    @Test
    void defaultLogTxCapsVeryLongJson() throws ProtocolException {
        String json = "{\"note\":\"" + "y".repeat(3000) + "\"}";
        WireLogger.logTx("conn#1", LtvFrame.json(json));

        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("...(+" + (json.length() - 2048) + " chars truncated)"),
                lines.get(0));
    }

    @Test
    void tracedDownloadChunkTxEmitsSingleLineWithDirectionLabeledHexDump() throws ProtocolException {
        PayloadTracer.configure(PayloadTraceConfig.defaults().withBinaryHexDump(true));
        UUID transferId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] data = "hello-chunk-data".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        WireLogger.logTx("conn#1 /127.0.0.1:51000 user=alice", LtvFrame.binaryChunk(transferId, 0L, data));

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("[TX ->] [conn#1 /127.0.0.1:51000 user=alice]"), line);
        assertTrue(line.contains("transferId=11111111-2222-3333-4444-555555555555"), line);
        assertTrue(line.contains(
                "  00000000  68 65 6c 6c 6f 2d 63 68  75 6e 6b 2d 64 61 74 61  |hello-chunk-data|"),
                line);
        assertFalse(line.contains("headHex="), line);
    }

    @Test
    void throwingSinkDoesNotBreakSessionFrameLogging() throws ProtocolException {
        WireLogger.setSink(line -> {
            throw new IllegalStateException("sink exploded");
        });
        LtvFrame frame = LtvFrame.json("{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"HEARTBEAT_PING\"}");

        assertDoesNotThrow(() -> WireLogger.logTx("conn#1", frame));
        assertDoesNotThrow(() -> WireLogger.logRx("conn#1", frame));
        assertDoesNotThrow(() -> WireLogger.logClose("conn#1", "test"));
    }
}
