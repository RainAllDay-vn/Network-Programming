package com.fileshare.server;

import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.tui.ServerTui;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;

/**
 * Entry point for the File Sharing Server module.
 */
public final class ServerMain {

    public static final int DEFAULT_PORT = 9090;

    private ServerMain() {
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        int port = parsePort(args);

        SessionRegistry registry = new SessionRegistry();
        RequestRouter router = new RequestRouter();
        TcpServer server = new TcpServer(port, registry, router);
        server.start();

        CountDownLatch stopLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            stopLatch.countDown();
        }, "server-shutdown"));

        ServerTui tui = new ServerTui(server, stopLatch);
        tui.run();
    }

    static int parsePort(String[] args) {
        int port = DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            }
        }
        return port;
    }
}
