package com.fileshare.server.net;

import com.fileshare.server.pipeline.RequestRouter;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure TCP socket server accepting client connections and dispatching each to a {@link ClientSession} worker.
 */
public final class TcpServer implements AutoCloseable {

    private final int requestedPort;
    private final SessionRegistry registry;
    private final RequestRouter router;
    private final ExecutorService workerPool;
    private final ExecutorService downloadExecutor;

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile boolean running = false;

    public TcpServer(int port, SessionRegistry registry, RequestRouter router) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid TCP port: " + port);
        }
        this.requestedPort = port;
        this.registry = Objects.requireNonNull(registry, "registry");
        this.router = Objects.requireNonNull(router, "router");
        this.workerPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(false);
            return t;
        });
        AtomicInteger dlThreadSeq = new AtomicInteger(0);
        this.downloadExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "download-worker-" + dlThreadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    public void start() throws IOException {
        if (running) {
            return;
        }
        ServerSocket ss = new ServerSocket(requestedPort);
        this.serverSocket = ss;
        this.running = true;

        Thread acceptor = new Thread(this::acceptLoop, "server-acceptor");
        this.acceptThread = acceptor;
        acceptor.start();
    }

    public int actualPort() {
        ServerSocket ss = serverSocket;
        return ss != null ? ss.getLocalPort() : requestedPort;
    }

    public boolean isRunning() {
        return running;
    }

    public SessionRegistry registry() {
        return registry;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket clientSocket = serverSocket.accept();
                String connId = registry.nextConnectionId();
                ClientSession session = new ClientSession(connId, clientSocket, registry, router, downloadExecutor);
                workerPool.execute(session);
            } catch (SocketException e) {
                if (!running) {
                    break;
                }
            } catch (IOException e) {
                if (running) {
                    synchronized (WireLogger.CONSOLE_LOCK) {
                        System.err.println("[SERVER ERROR] Accept failed: " + e.getMessage());
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        if (!running) {
            return;
        }
        running = false;
        ServerSocket ss = serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        registry.closeAll();
        workerPool.shutdownNow();
        downloadExecutor.shutdownNow();
        try {
            workerPool.awaitTermination(2, TimeUnit.SECONDS);
            downloadExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Thread acceptor = acceptThread;
        if (acceptor != null && acceptor != Thread.currentThread()) {
            try {
                acceptor.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
