package com.fileshare.client.tui;

import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientTuiTest {

    @BeforeEach
    void setUp() {
        WireLogger.setSink(line -> {
        });
    }

    @AfterEach
    void tearDown() {
        WireLogger.resetSink();
    }

    @Test
    void handlesHelpEventsInvalidUsageWhenDisconnectedAndCleanQuit() throws Exception {
        String commands = String.join("\n",
                "help",
                "events",
                "connect 127.0.0.1 notaport",
                "connect 127.0.0.1 70000",
                "register alice secret Alice",
                "cd /docs",
                "boguscmd",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);
        tui.clientState().recordNotification("JOIN_ACCEPTED", "[NOTIFICATION] Joined #1");

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                System.setOut(origOut);
            }
        }

        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("File Sharing Client (TUI) | Protocol: v1 LTV over pure TCP"));
        assertTrue(out.contains("Menu:"));
        assertTrue(out.contains("26 | events"));
        assertTrue(out.contains("Recent Notifications (1) | Cached Groups=0"));
        assertTrue(out.contains("[NOTIFICATION] Joined #1"));
        assertTrue(out.contains("[CLIENT ERROR] Invalid port: notaport"));
        assertTrue(out.contains("[CLIENT ERROR] port must be between 1 and 65535."));
        assertTrue(out.contains("[CLIENT] Not connected. Run '1' or 'connect' first."));
        assertTrue(out.contains("[CLIENT] Unknown option 'boguscmd'. Type 'help' for menu."));
        assertTrue(out.contains("[CLIENT] Bye."));
        assertFalse(conn.isConnected());
    }

    @Test
    void handlesCdWithoutActiveGroupWhenConnectedAndCleanQuitDisconnects() throws Exception {
        ServerSocket ss = new ServerSocket(0);
        int port = ss.getLocalPort();
        CompletableFuture<Void> acceptedAndClosed = new CompletableFuture<>();
        Thread acceptThread = new Thread(() -> {
            try (Socket sock = ss.accept()) {
                // Keep socket open until client sends EOF via quit -> disconnect.
                while (sock.getInputStream().read() != -1) {
                    // discard
                }
                acceptedAndClosed.complete(null);
            } catch (Throwable t) {
                acceptedAndClosed.completeExceptionally(t);
            }
        }, "client-tui-stub-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        String commands = String.join("\n",
                "connect 127.0.0.1 " + port,
                "cd /reports",
                "events",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                try {
                    ss.close();
                } finally {
                    System.setOut(origOut);
                }
            }
        }

        acceptedAndClosed.get(5, TimeUnit.SECONDS);
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("[CLIENT] Connected to 127.0.0.1:" + port));
        assertTrue(out.contains("[CLIENT] No active group selected. Run '15' or 'use <groupId>' first."));
        assertTrue(out.contains("(no notifications received yet)"));
        assertTrue(out.contains("[CLIENT] Bye."));
        assertFalse(conn.isConnected());
    }
}
