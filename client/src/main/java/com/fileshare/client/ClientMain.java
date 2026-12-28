package com.fileshare.client;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;
import com.fileshare.client.tui.ClientTui;

import java.io.IOException;

/**
 * Entry point for the File Sharing Client module.
 */
public final class ClientMain {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 9090;

    private ClientMain() {
    }

    public static void main(String[] args) throws IOException {
        String host = DEFAULT_HOST;
        int port = DEFAULT_PORT;
        boolean oneShotPing = false;
        boolean guiRequested = false;
        Boolean forceColor = null;

        for (int i = 0; i < args.length; i++) {
            if ("--host".equals(args[i]) && i + 1 < args.length) {
                host = args[++i];
            } else if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if ("--ping".equals(args[i])) {
                oneShotPing = true;
            } else if ("--gui".equals(args[i])) {
                guiRequested = true;
            } else if ("--no-color".equals(args[i])) {
                forceColor = Boolean.FALSE;
            } else if ("--color".equals(args[i])) {
                forceColor = Boolean.TRUE;
            }
        }

        if (guiRequested) {
            com.fileshare.client.gui.GuiLauncher.launch(host, port);
            return;
        }

        try (ServerConnection connection = new ServerConnection()) {
            if (oneShotPing) {
                connection.connect(host, port);
                ObjectNode payload = JsonCodec.newObject();
                payload.put("timestamp", System.currentTimeMillis());
                Envelope response = connection.sendRequest("HEARTBEAT_PING", payload);

                synchronized (WireLogger.CONSOLE_LOCK) {
                    if (response.isOk()) {
                        System.out.println("[CLIENT] HEARTBEAT_PING ok=true payload=" + response.payload());
                    } else {
                        System.out.println("[CLIENT] HEARTBEAT_PING ok=false error="
                                + response.error().code() + ": " + response.error().message());
                    }
                    System.out.flush();
                }
                return;
            }

            com.fileshare.client.tui.TuiStyle style = forceColor != null
                    ? new com.fileshare.client.tui.TuiStyle(forceColor)
                    : com.fileshare.client.tui.TuiStyle.detectDefault();
            ClientTui tui = new ClientTui(
                    connection,
                    host,
                    port,
                    new java.io.BufferedReader(
                            new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8)),
                    style,
                    System.console() != null);
            tui.run();
        }
    }
}
