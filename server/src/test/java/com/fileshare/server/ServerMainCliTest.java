package com.fileshare.server;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerMainCliTest {
    @Test
    void defaultsMatchProductionConstants() {
        assertEquals(0L, ServerMain.parseDownloadChunkDelayMs(new String[0]));
        assertEquals(30_000L, ServerMain.parseUploadIdleTimeoutMs(new String[0]));
        assertEquals(5_000L, ServerMain.parseUploadWatchdogIntervalMs(new String[0]));
        assertEquals(104_857_600L, ServerMain.DEFAULT_MAX_UPLOAD_BYTES);
        assertEquals(104_857_600L, ServerMain.parseMaxUploadBytes(new String[0]));
    }

    @Test
    void parsesCustomTimingFlagsAndClampsNegativeDelay() {
        String[] args = {
                "--download-chunk-delay-ms", "75",
                "--upload-idle-timeout-ms", "200",
                "--upload-watchdog-interval-ms", "50",
                "--max-upload-bytes", "2048"
        };
        assertEquals(75L, ServerMain.parseDownloadChunkDelayMs(args));
        assertEquals(200L, ServerMain.parseUploadIdleTimeoutMs(args));
        assertEquals(50L, ServerMain.parseUploadWatchdogIntervalMs(args));
        assertEquals(2048L, ServerMain.parseMaxUploadBytes(args));
        assertEquals(0L, ServerMain.parseDownloadChunkDelayMs(new String[]{"--download-chunk-delay-ms", "-5"}));
        assertEquals(0L, ServerMain.parseUploadIdleTimeoutMs(new String[]{"--upload-idle-timeout-ms", "-1"}));
        assertEquals(0L, ServerMain.parseMaxUploadBytes(new String[]{"--max-upload-bytes", "-10"}));
    }
}
