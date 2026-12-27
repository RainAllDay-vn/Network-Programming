package com.fileshare.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerMainCliTest {
    @Test
    void defaultsMatchProductionConstants() {
        assertEquals(0L, ServerMain.parseChunkDelayMs(new String[0]));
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
        assertEquals(75L, ServerMain.parseChunkDelayMs(args));
        assertEquals(200L, ServerMain.parseUploadIdleTimeoutMs(args));
        assertEquals(50L, ServerMain.parseUploadWatchdogIntervalMs(args));
        assertEquals(2048L, ServerMain.parseMaxUploadBytes(args));
        assertEquals(0L, ServerMain.parseChunkDelayMs(new String[]{"--download-chunk-delay-ms", "-5"}));
        assertEquals(0L, ServerMain.parseUploadIdleTimeoutMs(new String[]{"--upload-idle-timeout-ms", "-1"}));
        assertEquals(0L, ServerMain.parseMaxUploadBytes(new String[]{"--max-upload-bytes", "-10"}));
    }

    @Test
    void chunkDelayAcceptsNewFlagAndLegacyAlias() {
        assertEquals(3000L, ServerMain.parseChunkDelayMs(new String[]{"--chunk-delay-ms", "3000"}));
        assertEquals(75L, ServerMain.parseChunkDelayMs(new String[]{"--download-chunk-delay-ms", "75"}));
        assertEquals(3000L, ServerMain.parseChunkDelayMs(new String[]{
                "--download-chunk-delay-ms", "75", "--chunk-delay-ms", "3000"}));
        assertEquals(3000L, ServerMain.parseChunkDelayMs(new String[]{
                "--chunk-delay-ms", "3000", "--download-chunk-delay-ms", "75"}));
    }

    @Test
    void usableLanAddressesExcludeLoopbackLinkLocalAndAnyLocal() throws Exception {
        for (ServerMain.AddressCandidate candidate : ServerMain.usableLanAddresses()) {
            InetAddress addr = candidate.address();
            assertFalse(addr.isLoopbackAddress(), "loopback leaked: " + addr);
            assertFalse(addr.isAnyLocalAddress(), "wildcard leaked: " + addr);
            assertFalse(addr.isMulticastAddress(), "multicast leaked: " + addr);
            assertFalse(addr.isLinkLocalAddress(), "link-local leaked: " + addr);
            assertFalse(candidate.interfaceName().isBlank(), "candidate missing interface name");
        }
    }

    @Test
    void printListenInfoAlwaysShowsListeningLineAndHandlesEmptyCandidates() {
        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            ServerMain.printListenInfo(9090);
        } finally {
            System.setOut(originalOut);
        }
        String output = captured.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("Listening on 0.0.0.0:9090"), output);
        assertTrue(
                output.contains("Connect from another machine using one of:")
                        || output.contains("No non-loopback IP candidates found"),
                output);
    }
}
