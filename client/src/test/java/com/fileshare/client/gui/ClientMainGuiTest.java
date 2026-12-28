package com.fileshare.client.gui;

import com.fileshare.client.ClientMain;
import org.junit.jupiter.api.Test;

import java.awt.GraphicsEnvironment;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code --gui} must be a first-class launch mode on the existing entry point.
 * In a headless environment (CI, SSH without display) it must fail gracefully
 * with a hint pointing at the TUI instead of silently starting the terminal UI.
 */
class ClientMainGuiTest {

    @Test
    void guiFlagInHeadlessEnvironmentPrintsFallbackHintAndDoesNotStartTui() throws Exception {
        assumeTrue(GraphicsEnvironment.isHeadless(),
                "graphical environment detected; headless behavior covered by CI");

        PrintStream origOut = System.out;
        InputStream origIn = System.in;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            System.setIn(new ByteArrayInputStream(new byte[0]));
            ClientMain.main(new String[]{"--gui"});
        } finally {
            System.setOut(origOut);
            System.setIn(origIn);
        }

        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("--gui"), "the hint must mention the --gui flag");
        assertTrue(out.contains("TUI"), "the hint must point at the TUI fallback");
        assertFalse(out.contains("File Sharing Client (TUI)"),
                "--gui must not silently fall back to the terminal TUI");
    }
}
