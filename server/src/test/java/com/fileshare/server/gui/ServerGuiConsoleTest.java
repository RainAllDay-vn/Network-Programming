package com.fileshare.server.gui;

import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.WireLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerGuiConsoleTest {

    private List<String> terminalLines;

    @BeforeEach
    void setUp() {
        terminalLines = new ArrayList<>();
        WireLogger.setSink(terminalLines::add);
    }

    @AfterEach
    void tearDown() {
        WireLogger.resetSink();
    }

    private static LtvFrame loginRequestFrame(String username, String password) throws Exception {
        com.fasterxml.jackson.databind.node.ObjectNode payload = JsonCodec.newObject();
        payload.put("username", username);
        payload.put("password", password);
        return JsonCodec.toFrame(Envelope.request("req-1", "AUTH_LOGIN", payload));
    }

    @Test
    void mirrorBuffersWireLinesAndStillDelegatesToTerminalSink() throws Exception {
        try (ServerGuiConsole console = new ServerGuiConsole(100)) {
            WireLogger.logTx("test-peer", JsonCodec.toFrame(Envelope.ok("req-1", JsonCodec.newObject())));

            List<String> drained = console.drain();

            assertEquals(1, terminalLines.size(), "terminal sink must still receive every wire line");
            assertEquals(1, drained.size());
            assertTrue(drained.get(0).contains("[TX ->]"), drained.get(0));
            assertTrue(console.drain().isEmpty(), "drain must consume buffered lines");
        }
    }

    @Test
    void mirrorRedactsPasswordValuesBeforeBuffering() throws Exception {
        try (ServerGuiConsole console = new ServerGuiConsole(100)) {
            WireLogger.logTx("test-peer", loginRequestFrame("alice", "s3cret-pass"));

            List<String> drained = console.drain();

            assertEquals(1, drained.size());
            assertTrue(drained.get(0).contains("\"password\":\"***\""), drained.get(0));
            assertFalse(drained.get(0).contains("s3cret-pass"), "secret must not reach the GUI console");
            assertTrue(drained.get(0).contains("\"username\":\"alice\""), drained.get(0));
        }
    }

    @Test
    void mirrorKeepsOnlyTheLastMaxLines() {
        try (ServerGuiConsole console = new ServerGuiConsole(3)) {
            for (int i = 1; i <= 5; i++) {
                WireLogger.logClose("peer", "reason-" + i);
            }

            List<String> drained = console.drain();

            assertEquals(3, drained.size());
            assertTrue(drained.get(0).contains("reason-3"));
            assertTrue(drained.get(2).contains("reason-5"));
        }
    }

    @Test
    void closeRestoresTerminalSinkAndStopsBuffering() throws Exception {
        ServerGuiConsole console = new ServerGuiConsole(100);
        console.close();

        WireLogger.logTx("test-peer", JsonCodec.toFrame(Envelope.ok("req-2", JsonCodec.newObject())));

        assertEquals(1, terminalLines.size(), "terminal sink must be restored after close");
        assertTrue(console.drain().isEmpty(), "closed mirror must not buffer");
    }

    @Test
    void redactCredentialsLeavesPlainLinesUntouched() {
        String line = "[10:00:00.000] [TX ->] [c1] len=42 type=0x01 uuid=... offset=0 chunkLen=16";
        assertEquals(line, ServerGuiConsole.redactCredentials(line));
    }

    @Test
    void redactCredentialsMasksValuesContainingEscapedQuotes() {
        assertEquals(
                "{\"password\":\"***\"}",
                ServerGuiConsole.redactCredentials("{\"password\":\"say \\\"hi\\\" now\"}"));
        assertEquals(
                "{\"password\":\"***\"}",
                ServerGuiConsole.redactCredentials("{\"password\":\"a\\\\b\\\"c\\\"d\"}"));
        assertEquals(
                "{\"userPassword\":\"***\"}",
                ServerGuiConsole.redactCredentials("{\"userPassword\":\"x\\\"y\"}"));
    }

    @Test
    void redactCredentialsMasksPasswordWithWhitespaceVariants() {
        assertEquals(
                "{\"username\":\"a\",\"password\":\"***\"}",
                ServerGuiConsole.redactCredentials("{\"username\":\"a\",\"password\":\"top-secret\"}"));
        assertEquals(
                "{\"password\" : \"***\"}",
                ServerGuiConsole.redactCredentials("{\"password\" : \"x\"}"));
        assertEquals(
                "{\"Password\":\"***\"}",
                ServerGuiConsole.redactCredentials("{\"Password\":\"CaseTest\"}"));
        assertEquals(
                "{\"oldPassword\":\"***\",\"newPassword\":\"***\"}",
                ServerGuiConsole.redactCredentials(
                        "{\"oldPassword\":\"old-secret\",\"newPassword\":\"new-secret\"}"));
    }
}
