package com.fileshare.common;

/**
 * Immutable configuration for {@link PayloadTracer}.
 *
 * <p>Defaults: binary hex dump off, at most 256 dumped bytes per chunk, at most 2048 JSON
 * characters per frame. Values are validated: {@code maxBinaryDumpBytes >= 0},
 * {@code maxJsonChars >= 1}.
 */
public record PayloadTraceConfig(
        boolean includeBinaryHexDump,
        int maxBinaryDumpBytes,
        int maxJsonChars) {

    public PayloadTraceConfig {
        if (maxBinaryDumpBytes < 0) {
            throw new IllegalArgumentException("maxBinaryDumpBytes must be >= 0: " + maxBinaryDumpBytes);
        }
        if (maxJsonChars < 1) {
            throw new IllegalArgumentException("maxJsonChars must be >= 1: " + maxJsonChars);
        }
    }

    public static PayloadTraceConfig defaults() {
        return new PayloadTraceConfig(false, 256, 2048);
    }

    public PayloadTraceConfig withBinaryHexDump(boolean include) {
        return new PayloadTraceConfig(include, maxBinaryDumpBytes, maxJsonChars);
    }

    public PayloadTraceConfig withMaxBinaryDumpBytes(int maxBytes) {
        return new PayloadTraceConfig(includeBinaryHexDump, maxBytes, maxJsonChars);
    }

    public PayloadTraceConfig withMaxJsonChars(int maxChars) {
        return new PayloadTraceConfig(includeBinaryHexDump, maxBinaryDumpBytes, maxChars);
    }
}
