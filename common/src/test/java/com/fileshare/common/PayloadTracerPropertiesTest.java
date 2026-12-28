package com.fileshare.common;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for enabling the payload tracer through JVM system properties
 * ({@code -Dfileshare.trace.payload=true} and knobs), the no-code-change launch path.
 */
class PayloadTracerPropertiesTest {

    private static final String PROP_ENABLED = "fileshare.trace.payload";
    private static final String PROP_HEXDUMP = "fileshare.trace.payload.hexdump";
    private static final String PROP_MAX_DUMP_BYTES = "fileshare.trace.payload.max-dump-bytes";
    private static final String PROP_MAX_JSON_CHARS = "fileshare.trace.payload.max-json-chars";

    private final List<String> lines = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        System.clearProperty(PROP_ENABLED);
        System.clearProperty(PROP_HEXDUMP);
        System.clearProperty(PROP_MAX_DUMP_BYTES);
        System.clearProperty(PROP_MAX_JSON_CHARS);
        PayloadTracer.disable();
        PayloadTracer.resetSink();
    }

    private static byte[] binaryPayload(UUID transferId, long offset, int chunkLen) {
        byte[] payload = new byte[LtvProtocol.BINARY_SUBHEADER_BYTES + chunkLen];
        ByteBuffer buf = ByteBuffer.wrap(payload);
        buf.putLong(transferId.getMostSignificantBits());
        buf.putLong(transferId.getLeastSignificantBits());
        buf.putLong(offset);
        for (int i = 0; i < chunkLen; i++) {
            payload[LtvProtocol.BINARY_SUBHEADER_BYTES + i] = (byte) (0x20 + (i % 0x5F));
        }
        return payload;
    }

    @Test
    void masterPropertyEnablesTracingWithDefaults() {
        System.setProperty(PROP_ENABLED, "true");

        PayloadTracer.configureFromSystemProperties();

        assertTrue(PayloadTracer.isEnabled());
        assertEquals(PayloadTraceConfig.defaults(), PayloadTracer.activeConfig());
    }

    @Test
    void absentOrFalseMasterPropertyKeepsTracingDisabled() {
        System.setProperty(PROP_ENABLED, "false");
        PayloadTracer.configureFromSystemProperties();
        assertFalse(PayloadTracer.isEnabled());

        System.clearProperty(PROP_ENABLED);
        PayloadTracer.configureFromSystemProperties();
        assertFalse(PayloadTracer.isEnabled());
    }

    @Test
    void hexdumpPropertyProducesFullDumpWhenMaxDumpBytesIsUnlimited() {
        System.setProperty(PROP_ENABLED, "true");
        System.setProperty(PROP_HEXDUMP, "true");
        // -1 is the documented "complete dump" sentinel for the property parser.
        System.setProperty(PROP_MAX_DUMP_BYTES, "-1");
        PayloadTracer.setSink(lines::add);
        PayloadTracer.configureFromSystemProperties();

        UUID transferId = new UUID(0x123456789ABCDEF0L, 0x0FEDCBA987654321L);
        byte[] payload = binaryPayload(transferId, 0L, 300);

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_BINARY_CHUNK, payload);

        assertEquals(1, lines.size());
        String emitted = lines.get(0);
        // 300 bytes = 18 full rows (288) + one 12-byte row: dump covers the whole chunk.
        assertTrue(emitted.contains("  00000120  23 24 25 26 27 28 29 2a  2b 2c 2d 2e"), emitted);
        assertTrue(emitted.contains("|#$%&'()*+,-.    |"), emitted);
        assertFalse(emitted.contains("bytes truncated)"), emitted);
        assertFalse(emitted.contains("headHex="), emitted);
    }

    @Test
    void dumpBytesCapStillTruncatesWithoutTheSentinel() {
        System.setProperty(PROP_ENABLED, "true");
        System.setProperty(PROP_HEXDUMP, "true");
        System.setProperty(PROP_MAX_DUMP_BYTES, "16");
        PayloadTracer.setSink(lines::add);
        PayloadTracer.configureFromSystemProperties();

        UUID transferId = new UUID(0x123456789ABCDEF0L, 0x0FEDCBA987654321L);
        byte[] payload = binaryPayload(transferId, 0L, 300);

        PayloadTracer.traceTx("server", LtvProtocol.TYPE_BINARY_CHUNK, payload);

        assertEquals(1, lines.size());
        String emitted = lines.get(0);
        assertTrue(emitted.contains("  ...(+284 bytes truncated)"), emitted);
        assertFalse(emitted.contains("00000010"), emitted);
    }

    @Test
    void maxJsonCharsPropertyIsApplied() {
        System.setProperty(PROP_ENABLED, "true");
        System.setProperty(PROP_MAX_JSON_CHARS, "10");
        PayloadTracer.setSink(lines::add);
        PayloadTracer.configureFromSystemProperties();

        byte[] payload = "{\"cmd\":\"LIST_GROUPS\",\"note\":\"xxxxxxxxxx\"}".getBytes(StandardCharsets.UTF_8);
        PayloadTracer.traceTx("server", LtvProtocol.TYPE_JSON, payload);

        assertEquals(1, lines.size());
        assertTrue(lines.get(0).contains("json={\"cmd\":\"LI...(+31 chars truncated)"), lines.get(0));
    }

    @Test
    void invalidPropertyValuesFallBackToDefaultsAndStillEnable() {
        System.setProperty(PROP_ENABLED, "true");
        System.setProperty(PROP_HEXDUMP, "not-a-boolean");
        System.setProperty(PROP_MAX_DUMP_BYTES, "garbage");
        System.setProperty(PROP_MAX_JSON_CHARS, "-5");
        PayloadTracer.configureFromSystemProperties();

        assertTrue(PayloadTracer.isEnabled());
        assertEquals(PayloadTraceConfig.defaults(), PayloadTracer.activeConfig());
    }

    @Test
    void knobsAreIgnoredWhileMasterSwitchIsOff() {
        System.setProperty(PROP_HEXDUMP, "true");
        System.setProperty(PROP_MAX_DUMP_BYTES, "-1");

        PayloadTracer.configureFromSystemProperties();

        assertFalse(PayloadTracer.isEnabled());
    }
}
