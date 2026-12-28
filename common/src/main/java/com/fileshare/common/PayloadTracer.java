package com.fileshare.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Opt-in protocol payload tracer for LTV frames, shared by terminal and GUI modes.
 *
 * <p><b>Disabled by default:</b> {@link #traceTx} and {@link #traceRx} return immediately
 * after a single volatile read until {@link #configure(PayloadTraceConfig)} is called, so
 * there is no default overhead. Call sites should additionally guard with
 * {@link #isEnabled()} to avoid extracting payload bytes when tracing is off.
 *
 * <p><b>Enabling via JVM properties:</b> at class initialization and via
 * {@link #configureFromSystemProperties()}, tracing is enabled when
 * {@code -Dfileshare.trace.payload=true} is set; the {@link #PROP_HEX_DUMP},
 * {@link #PROP_MAX_DUMP_BYTES} ({@code -1} = complete dump) and {@link #PROP_MAX_JSON_CHARS}
 * knobs tune the detail level. Invalid values fall back to defaults. The client/server
 * {@code WireLogger}s reuse {@link #formatPayloadSection} with {@link #activeConfig()}, so the
 * same redaction/escaping/caps apply to the single per-frame wire log even when this tracer's
 * own {@code traceTx}/{@code traceRx} lines are not used.
 *
 * <p><b>Output format</b> (one sink call per frame; hex dumps are embedded newlines):
 * <pre>
 * [HH:mm:ss.SSS] [PAYLOAD TX -&gt;] [peer] type=0x00 len=42 json={"kind":"REQUEST",...}
 * [HH:mm:ss.SSS] [PAYLOAD RX &lt;-] [peer] type=0x01 len=54 transferId=... offset=1024 chunkLen=29
 *   00000000  68 65 6c 6c 6f 20 62 69  6e 61 72 79 20 63 68 75  |hello binary chu|
 * </pre>
 *
 * <p><b>Redaction:</b> JSON payloads whose tree contains any key matching (case-insensitive)
 * {@code password}, {@code token}, or {@code secret} are re-serialized with every matching
 * value replaced by {@code [REDACTED]}. Secrets in binary chunk data or unparseable JSON
 * cannot be detected or redacted.
 *
 * <p><b>Limits:</b> JSON text is truncated to {@link PayloadTraceConfig#maxJsonChars}
 * characters; hex dumps cover at most {@link PayloadTraceConfig#maxBinaryDumpBytes} bytes
 * of chunk data. Re-serialized JSON is key-order-preserving but is not guaranteed
 * byte-identical to the wire text (duplicate keys collapse to the last value).
 */
public final class PayloadTracer {

    /** Monitor used by the default sink; applications may share it to serialize console output. */
    public static final Object CONSOLE_LOCK = new Object();

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final String REDACTED = "[REDACTED]";
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    private static volatile Consumer<String> sink = PayloadTracer::defaultPrint;
    private static volatile PayloadTraceConfig config;

    private PayloadTracer() {
    }

    /**
     * Returns {@code true} when tracing is enabled.
     */
    public static boolean isEnabled() {
        return config != null;
    }

    /**
     * Returns the active configuration; {@link PayloadTraceConfig#defaults()} while tracing is
     * disabled, so shared formatters always have valid limits.
     */
    public static PayloadTraceConfig activeConfig() {
        PayloadTraceConfig current = config;
        return current != null ? current : PayloadTraceConfig.defaults();
    }

    /** Master switch: {@code -Dfileshare.trace.payload=true} enables payload tracing. */
    public static final String PROP_ENABLED = "fileshare.trace.payload";
    /** {@code -Dfileshare.trace.payload.hexdump=true} replaces the chunk headHex with a hex dump. */
    public static final String PROP_HEX_DUMP = "fileshare.trace.payload.hexdump";
    /**
     * {@code -Dfileshare.trace.payload.max-dump-bytes=N} caps dumped chunk bytes;
     * {@code -1} means a complete dump of every chunk.
     */
    public static final String PROP_MAX_DUMP_BYTES = "fileshare.trace.payload.max-dump-bytes";
    /** {@code -Dfileshare.trace.payload.max-json-chars=N} caps displayed JSON characters. */
    public static final String PROP_MAX_JSON_CHARS = "fileshare.trace.payload.max-json-chars";

    static {
        configureFromSystemProperties();
    }

    /**
     * Configures the tracer from JVM system properties, so terminal and GUI entry modes can
     * enable payload tracing without code or launcher changes: {@code java
     * -Dfileshare.trace.payload=true ...}. Invalid or out-of-range knob values fall back to
     * their defaults instead of failing application startup.
     */
    public static void configureFromSystemProperties() {
        if (Boolean.parseBoolean(System.getProperty(PROP_ENABLED, "false"))) {
            configure(configFromSystemProperties());
        } else {
            disable();
        }
    }

    private static PayloadTraceConfig configFromSystemProperties() {
        boolean hexDump = Boolean.parseBoolean(System.getProperty(PROP_HEX_DUMP, "false"));
        int maxDumpBytes = parseIntProp(PROP_MAX_DUMP_BYTES, 256);
        if (maxDumpBytes == -1) {
            maxDumpBytes = Integer.MAX_VALUE;
        } else if (maxDumpBytes < 0) {
            maxDumpBytes = 256;
        }
        int maxJsonChars = parseIntProp(PROP_MAX_JSON_CHARS, 2048);
        if (maxJsonChars < 1) {
            maxJsonChars = 2048;
        }
        return new PayloadTraceConfig(hexDump, maxDumpBytes, maxJsonChars);
    }

    private static int parseIntProp(String key, int defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * Enables tracing with the given configuration; {@code null} is rejected, use {@link #disable()}.
     */
    public static void configure(PayloadTraceConfig newConfig) {
        config = Objects.requireNonNull(newConfig, "newConfig");
    }

    /**
     * Disables tracing; subsequent trace calls do nothing.
     */
    public static void disable() {
        config = null;
    }

    /**
     * Replaces the output sink (e.g., a Swing text pane or a test capture list).
     */
    public static void setSink(Consumer<String> customSink) {
        sink = Objects.requireNonNull(customSink, "customSink");
    }

    /**
     * Restores the default console sink.
     */
    public static void resetSink() {
        sink = PayloadTracer::defaultPrint;
    }

    /**
     * Traces one outgoing frame payload (N - 1 bytes, without the type byte).
     */
    public static void traceTx(String peer, byte frameType, byte[] payload) {
        emit("TX ->", peer, frameType, payload);
    }

    /**
     * Traces one incoming frame payload (N - 1 bytes, without the type byte).
     */
    public static void traceRx(String peer, byte frameType, byte[] payload) {
        emit("RX <-", peer, frameType, payload);
    }

    private static void emit(String direction, String peer, byte frameType, byte[] payload) {
        PayloadTraceConfig current = config;
        if (current == null) {
            return;
        }
        byte[] safePayload = payload != null ? payload : new byte[0];
        String line;
        try {
            line = formatLine(direction, peer, frameType, safePayload, current);
        } catch (RuntimeException e) {
            line = "[" + LocalTime.now().format(TIME_FMT) + "] [PAYLOAD " + direction + "] ["
                    + normalizePeer(peer) + "] type=0x" + String.format("%02X", frameType)
                    + " len=" + (1 + safePayload.length) + " <trace-format-error>";
        }
        try {
            sink.accept(line);
        } catch (RuntimeException ignored) {
            // A broken log sink must never break the frame send/receive path.
        }
    }

    private static String formatLine(
            String direction, String peer, byte frameType, byte[] payload, PayloadTraceConfig cfg) {
        StringBuilder sb = new StringBuilder(160);
        sb.append('[').append(LocalTime.now().format(TIME_FMT)).append("] [PAYLOAD ").append(direction)
                .append("] [").append(normalizePeer(peer)).append("] ")
                .append("type=0x").append(String.format("%02X", frameType))
                .append(" len=").append(1 + payload.length);
        sb.append(' ').append(formatPayloadSection(frameType, payload, cfg));
        return sb.toString();
    }

    /**
     * Formats the payload section of one frame log line (no leading space). Shared by
     * {@code traceTx}/{@code traceRx} and the client/server {@code WireLogger}s so every
     * renderer redacts, escapes, and truncates identically.
     */
    public static String formatPayloadSection(byte frameType, byte[] payload, PayloadTraceConfig cfg) {
        if (frameType == LtvProtocol.TYPE_JSON) {
            return formatJsonPayload(payload, cfg);
        }
        if (frameType == LtvProtocol.TYPE_BINARY_CHUNK) {
            return formatBinaryPayload(payload, cfg);
        }
        return formatUnknownPayload(payload, cfg);
    }

    /**
     * Formats a Type 0x00 payload as {@code json=...} (secret values redacted, control
     * characters escaped, truncated to the configured cap). Unparseable JSON never shows
     * content: {@code json-raw=<unparseable: N bytes>}.
     */
    public static String formatJsonPayload(byte[] payload, PayloadTraceConfig cfg) {
        String raw = new String(payload, StandardCharsets.UTF_8);
        JsonNode tree;
        try {
            tree = JSON_MAPPER.readTree(raw);
        } catch (JsonProcessingException e) {
            // Unparseable JSON cannot be scanned for secrets, so its content is never shown.
            return "json-raw=<unparseable: " + payload.length + " bytes>";
        }
        if (containsSecretKey(tree)) {
            redactSecrets(tree);
            raw = tree.toString();
        }
        return "json=" + escapeControlChars(truncateChars(raw, cfg.maxJsonChars()));
    }

    /**
     * Formats a Type 0x01 payload as {@code transferId=... offset=... chunkLen=...} plus either
     * a 16-byte {@code headHex=} summary or a full hex dump (config-dependent). Returns an empty
     * string for payloads too short to contain the binary subheader.
     */
    public static String formatBinaryPayload(byte[] payload, PayloadTraceConfig cfg) {
        if (payload.length < LtvProtocol.BINARY_SUBHEADER_BYTES) {
            return "";
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        long msb = buf.getLong();
        long lsb = buf.getLong();
        long offset = buf.getLong();
        int chunkLen = payload.length - LtvProtocol.BINARY_SUBHEADER_BYTES;
        UUID transferId = new UUID(msb, lsb);
        StringBuilder sb = new StringBuilder(96);
        sb.append("transferId=").append(transferId)
                .append(" offset=").append(offset)
                .append(" chunkLen=").append(chunkLen);
        if (cfg.includeBinaryHexDump()) {
            appendHexDump(sb, payload, chunkLen, cfg);
        } else {
            int head = Math.min(16, chunkLen);
            sb.append(" headHex=").append(hex(payload, LtvProtocol.BINARY_SUBHEADER_BYTES, head));
        }
        return sb.toString();
    }

    /**
     * Formats an unknown frame type payload as {@code rawHeadHex=...} (first 16 bytes).
     */
    public static String formatUnknownPayload(byte[] payload, PayloadTraceConfig cfg) {
        int head = Math.min(16, payload.length);
        return "rawHeadHex=" + hex(payload, 0, head);
    }

    private static String truncateChars(String text, int maxChars) {
        if (text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...(+" + (text.length() - maxChars) + " chars truncated)";
    }

    private static void appendHexDump(StringBuilder sb, byte[] payload, int chunkLen, PayloadTraceConfig cfg) {
        int dumpCount = Math.min(cfg.maxBinaryDumpBytes(), chunkLen);
        int dataStart = LtvProtocol.BINARY_SUBHEADER_BYTES;
        for (int rowStart = 0; rowStart < dumpCount; rowStart += 16) {
            int rowLen = Math.min(16, dumpCount - rowStart);
            sb.append('\n').append("  ").append(String.format("%08x", rowStart)).append("  ");
            for (int i = 0; i < 16; i++) {
                if (i == 8) {
                    sb.append(' ');
                }
                if (i < rowLen) {
                    sb.append(hex(payload, dataStart + rowStart + i, 1));
                } else {
                    sb.append("  ");
                }
                sb.append(' ');
            }
            sb.append(' ').append('|');
            for (int i = 0; i < rowLen; i++) {
                char c = (char) (payload[dataStart + rowStart + i] & 0xFF);
                sb.append(c >= 0x20 && c < 0x7F ? c : '.');
            }
            for (int i = rowLen; i < 16; i++) {
                sb.append(' ');
            }
            sb.append('|');
        }
        if (dumpCount < chunkLen) {
            sb.append('\n').append("  ...(+").append(chunkLen - dumpCount).append(" bytes truncated)");
        }
    }

    private static String hex(byte[] bytes, int offset, int count) {
        StringBuilder sb = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            int b = bytes[offset + i] & 0xFF;
            sb.append(Character.forDigit(b >>> 4, 16));
            sb.append(Character.forDigit(b & 0x0F, 16));
        }
        return sb.toString();
    }

    private static String escapeControlChars(String text) {
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20 || (c >= 0x7F && c <= 0x9F)) {
                        sb.append(String.format("\\u%04X", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static boolean containsSecretKey(JsonNode node) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSecretKey(field.getKey())) {
                    return true;
                }
                if (containsSecretKey(field.getValue())) {
                    return true;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                if (containsSecretKey(child)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void redactSecrets(JsonNode node) {
        if (node.isObject()) {
            ObjectNode obj = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSecretKey(field.getKey())) {
                    field.setValue(JSON_MAPPER.getNodeFactory().textNode(REDACTED));
                } else {
                    redactSecrets(field.getValue());
                }
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                redactSecrets(child);
            }
        }
    }

    private static boolean isSecretKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.contains("password") || lower.contains("token") || lower.contains("secret");
    }

    private static String normalizePeer(String peerLabel) {
        return (peerLabel == null || peerLabel.isBlank()) ? "unknown" : peerLabel;
    }

    private static void defaultPrint(String line) {
        synchronized (CONSOLE_LOCK) {
            System.out.println(line);
            System.out.flush();
        }
    }
}
