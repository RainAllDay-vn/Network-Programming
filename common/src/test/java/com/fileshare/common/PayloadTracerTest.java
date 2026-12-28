package com.fileshare.common;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the opt-in protocol payload tracer.
 *
 * <p>Expected values are hand-derived literals built from the test fixtures,
 * independent of the production formatting code.
 */
class PayloadTracerTest {

    private final List<String> lines = new ArrayList<>();

    @AfterEach
    void resetTracer() {
        PayloadTracer.disable();
        PayloadTracer.resetSink();
    }

    private void captureOutput() {
        PayloadTracer.setSink(lines::add);
    }

    @Test
    void tracerDisabledByDefaultEmitsNothing() {
        assertFalse(PayloadTracer.isEnabled());
        captureOutput();
        byte[] payload = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"LIST_GROUPS\"}"
                .getBytes(StandardCharsets.UTF_8);
        PayloadTracer.traceTx("server 127.0.0.1:9090", LtvProtocol.TYPE_JSON, payload);
        assertEquals(List.of(), lines);
    }

    @Test
    void enabledTracerReportsDirectionPeerTypeLengthAndExactJsonPayload() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        String json = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"LIST_GROUPS\"}";
        byte[] payload = json.getBytes(StandardCharsets.UTF_8);

        PayloadTracer.traceTx("server 127.0.0.1:9090", LtvProtocol.TYPE_JSON, payload);
        PayloadTracer.traceRx("server 127.0.0.1:9090", LtvProtocol.TYPE_JSON, payload);

        assertEquals(2, lines.size());
        String tx = lines.get(0);
        String rx = lines.get(1);

        assertTrue(tx.startsWith("["), tx);
        assertTrue(tx.contains("[PAYLOAD TX ->] [server 127.0.0.1:9090]"), tx);
        assertTrue(tx.contains("type=0x00"), tx);
        assertTrue(tx.contains("len=" + (1 + json.length())), tx);
        assertTrue(tx.contains("json=" + json), tx);

        assertTrue(rx.contains("[PAYLOAD RX <-] [server 127.0.0.1:9090]"), rx);
        assertTrue(rx.contains("json=" + json), rx);
    }

    @Test
    void secretFieldsAreRedactedInJsonPayloads() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        String json = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\","
                + "\"payload\":{\"username\":\"alice\",\"password\":\"hunter2\"}}";

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, json.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("json={\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"AUTH_LOGIN\","
                + "\"payload\":{\"username\":\"alice\",\"password\":\"[REDACTED]\"}}"), line);
        assertFalse(line.contains("hunter2"), line);
    }

    @Test
    void secretRedactionIsCaseInsensitiveAndRecursive() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        String json = "{\"payload\":{\"user\":{\"Password\":\"s3cret\","
                + "\"prefs\":{\"api_token\":\"tk-1\",\"client_secret\":\"cs-9\"}}},"
                + "\"OLD_PASSWORD\":\"old-one\"}";

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, json.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("json={\"payload\":{\"user\":{\"Password\":\"[REDACTED]\","
                + "\"prefs\":{\"api_token\":\"[REDACTED]\",\"client_secret\":\"[REDACTED]\"}}},"
                + "\"OLD_PASSWORD\":\"[REDACTED]\"}"), line);
        assertFalse(line.contains("s3cret"), line);
        assertFalse(line.contains("tk-1"), line);
        assertFalse(line.contains("cs-9"), line);
        assertFalse(line.contains("old-one"), line);
    }

    @Test
    void binaryChunkSummaryIncludesTransferIdOffsetChunkLenAndHeadHexWithoutFullDump() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        UUID transferId = new UUID(0x123456789ABCDEF0L, 0x0FEDCBA987654321L);
        byte[] data = "hello binary chunk data here!".getBytes(StandardCharsets.US_ASCII);
        byte[] payload = binaryPayload(transferId, 1024L, data);

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_BINARY_CHUNK, payload);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("type=0x01"), line);
        assertTrue(line.contains("len=" + (1 + 24 + data.length)), line);
        assertTrue(line.contains("transferId=12345678-9abc-def0-0fed-cba987654321"), line);
        assertTrue(line.contains("offset=1024"), line);
        assertTrue(line.contains("chunkLen=" + data.length), line);
        assertTrue(line.contains("headHex=68656c6c6f2062696e61727920636875"), line);
        assertFalse(line.contains("6e6b"), line);
        assertFalse(line.contains("|"), line);
    }

    @Test
    void binaryChunkHexDumpShownOnlyWhenExplicitlyEnabled() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults().withBinaryHexDump(true));
        UUID transferId = new UUID(0x123456789ABCDEF0L, 0x0FEDCBA987654321L);
        byte[] data = "hello binary chunk data here!".getBytes(StandardCharsets.US_ASCII);
        byte[] payload = binaryPayload(transferId, 1024L, data);

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_BINARY_CHUNK, payload);

        assertEquals(1, lines.size());
        String emitted = lines.get(0);
        assertTrue(emitted.contains("type=0x01"), emitted);
        assertTrue(emitted.contains("transferId=12345678-9abc-def0-0fed-cba987654321"), emitted);
        assertFalse(emitted.contains("headHex="), emitted);
        assertTrue(emitted.contains(
                "  00000000  68 65 6c 6c 6f 20 62 69  6e 61 72 79 20 63 68 75  |hello binary chu|\n"
                        + "  00000010  6e 6b 20 64 61 74 61 20  68 65 72 65 21           |nk data here!   |"),
                emitted);
    }

    @Test
    void hexDumpTruncatesToConfiguredMaxBytesWithMarker() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults()
                .withBinaryHexDump(true)
                .withMaxBinaryDumpBytes(16));
        UUID transferId = new UUID(0x123456789ABCDEF0L, 0x0FEDCBA987654321L);
        byte[] data = "0123456789abcdefghij".getBytes(StandardCharsets.US_ASCII);
        byte[] full = "klmnopqrstuvwxyzAB".getBytes(StandardCharsets.US_ASCII);
        byte[] tail = "CD".getBytes(StandardCharsets.US_ASCII);
        byte[] data40 = new byte[data.length + full.length + tail.length];
        System.arraycopy(data, 0, data40, 0, data.length);
        System.arraycopy(full, 0, data40, data.length, full.length);
        System.arraycopy(tail, 0, data40, data.length + full.length, tail.length);
        byte[] payload = binaryPayload(transferId, 0L, data40);

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_BINARY_CHUNK, payload);

        assertEquals(1, lines.size());
        String emitted = lines.get(0);
        assertTrue(emitted.contains("chunkLen=" + data40.length), emitted);
        assertTrue(emitted.contains(
                "  00000000  30 31 32 33 34 35 36 37  38 39 61 62 63 64 65 66  |0123456789abcdef|"),
                emitted);
        assertTrue(emitted.contains("  ...(+24 bytes truncated)"), emitted);
        assertFalse(emitted.contains("00000010"), emitted);
    }

    @Test
    void longJsonPayloadTruncatedToConfiguredCharsWithMarker() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults().withMaxJsonChars(50));
        String json = "{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"LIST_GROUPS\","
                + "\"note\":\"" + "x".repeat(200) + "\"}";

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, json.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, lines.size());
        String line = lines.get(0);
        String expected = "json=" + json.substring(0, 50)
                + "...(+" + (json.length() - 50) + " chars truncated)";
        assertTrue(line.contains(expected), line);
        assertFalse(line.contains(json), line);
    }

    @Test
    void malformedJsonEmitsPlaceholderWithoutRawContent() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        byte[] payload = "{\"kind\":\"REQU\nEST\",\"password\":\"hunter2\"".getBytes(StandardCharsets.UTF_8);

        PayloadTracer.traceRx("server", LtvProtocol.TYPE_JSON, payload);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("json-raw=<unparseable: 39 bytes>"), line);
        assertFalse(line.contains("REQU"), line);
        assertFalse(line.contains("hunter2"), line);
        assertFalse(line.contains("\n"), line);
        assertFalse(line.contains("{"), line);
    }

    @Test
    void unknownFrameTypeSummarizedWithRawHeadHex() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        byte[] payload = new byte[] {0x01, 0x02, 0x03, 0x04};

        PayloadTracer.traceTx("server", (byte) 0x7F, payload);

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("type=0x7F"), line);
        assertTrue(line.contains("len=5"), line);
        assertTrue(line.contains("rawHeadHex=01020304"), line);
    }

    @Test
    void controlCharsInJsonValuesAreEscapedOnDisplay() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        String rawC1 = String.valueOf((char) 0x85);
        String json = "{\"note\":\"before" + rawC1 + "after\"}";

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, json.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("json={\"note\":\"before\\u0085after\"}"), line);
        assertFalse(line.contains(rawC1), line);
    }

    @Test
    void controlCharsEscapedAlsoInRedactedJsonOutput() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        String rawC1 = String.valueOf((char) 0x9B);
        String json = "{\"password\":\"hunter2\",\"note\":\"a" + rawC1 + "b\"}";

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, json.getBytes(StandardCharsets.UTF_8));

        assertEquals(1, lines.size());
        String line = lines.get(0);
        assertTrue(line.contains("json={\"password\":\"[REDACTED]\",\"note\":\"a\\u009Bb\"}"), line);
        assertFalse(line.contains(rawC1), line);
        assertFalse(line.contains("hunter2"), line);
    }

    @Test
    void throwingSinkDoesNotPropagateToTransport() {
        PayloadTracer.setSink(line -> {
            throw new IllegalStateException("sink exploded");
        });
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        byte[] payload = "{\"cmd\":\"LIST_GROUPS\"}".getBytes(StandardCharsets.UTF_8);

        assertDoesNotThrow(() -> PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, payload));
        assertDoesNotThrow(() -> PayloadTracer.traceRx("server", LtvProtocol.TYPE_JSON, payload));
    }

    @Test
    void sharedFormattersProduceTheSamePayloadSectionsAsTraceLines() {
        PayloadTraceConfig defaults = PayloadTraceConfig.defaults();
        String json = "{\"cmd\":\"AUTH_LOGIN\",\"payload\":{\"password\":\"hunter2\"}}";
        assertEquals("json={\"cmd\":\"AUTH_LOGIN\",\"payload\":{\"password\":\"[REDACTED]\"}}",
                PayloadTracer.formatJsonPayload(json.getBytes(StandardCharsets.UTF_8), defaults));

        assertEquals("json-raw=<unparseable: 4 bytes>",
                PayloadTracer.formatJsonPayload("{bad".getBytes(StandardCharsets.UTF_8), defaults));

        UUID transferId = new UUID(0x123456789ABCDEF0L, 0x0FEDCBA987654321L);
        byte[] data = new byte[] {0x0A, (byte) 0xBC, 0x12};
        assertEquals("transferId=12345678-9abc-def0-0fed-cba987654321 offset=512 chunkLen=3 headHex=0abc12",
                PayloadTracer.formatBinaryPayload(binaryPayload(transferId, 512L, data), defaults));

        assertEquals("rawHeadHex=01020304",
                PayloadTracer.formatUnknownPayload(new byte[] {1, 2, 3, 4}, defaults));

        // Shared formatters stay usable while tracing is globally disabled.
        assertFalse(PayloadTracer.isEnabled());
    }

    @Test
    void disableStopsEmissionAfterEnable() {
        captureOutput();
        PayloadTracer.configure(PayloadTraceConfig.defaults());
        byte[] payload = "{\"cmd\":\"X\"}".getBytes(StandardCharsets.UTF_8);
        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, payload);
        assertEquals(1, lines.size());

        PayloadTracer.disable();
        assertFalse(PayloadTracer.isEnabled());
        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, payload);
        assertEquals(1, lines.size());
    }

    @Test
    void invalidConfigLimitsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> PayloadTraceConfig.defaults().withMaxBinaryDumpBytes(-1));
        assertThrows(IllegalArgumentException.class,
                () -> PayloadTraceConfig.defaults().withMaxJsonChars(0));
    }

    private static byte[] binaryPayload(UUID transferId, long offset, byte[] data) {
        ByteBuffer buf = ByteBuffer.allocate(LtvProtocol.BINARY_SUBHEADER_BYTES + data.length);
        buf.putLong(transferId.getMostSignificantBits());
        buf.putLong(transferId.getLeastSignificantBits());
        buf.putLong(offset);
        buf.put(data);
        return buf.array();
    }
}
