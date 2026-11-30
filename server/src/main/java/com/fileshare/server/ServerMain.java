package com.fileshare.server;

import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.pipeline.RequestRouter;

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

        synchronized (WireLogger.CONSOLE_LOCK) {
            System.out.println("============================================================");
            System.out.println(" File Sharing Server started on port " + server.actualPort());
            System.out.println(" Protocol: v1 LTV Framing over TCP | Press Ctrl+C to stop");
            System.out.println("============================================================");
            System.out.flush();
        }

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.close();
            shutdownLatch.countDown();
        }, "server-shutdown"));

        shutdownLatch.await();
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
