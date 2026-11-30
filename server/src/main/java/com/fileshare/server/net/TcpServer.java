package com.fileshare.server.net;

import com.fileshare.server.pipeline.RequestRouter;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Pure TCP socket server accepting client connections and dispatching each to a {@link ClientSession} worker.
 */
public final class TcpServer implements AutoCloseable {

    private static final Duration DEFAULT_STALL_LIMIT = Duration.ofSeconds(60);

    private final int requestedPort;
    private final SessionRegistry registry;
    private final RequestRouter router;
    private final ExecutorService workerPool;

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile boolean running = false;
    private volatile Duration stallLimit = DEFAULT_STALL_LIMIT;
    private ScheduledExecutorService watchdog;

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

        watchdog = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "server-watchdog");
            thread.setDaemon(true);
            return thread;
        });
        watchdog.scheduleWithFixedDelay(
                () -> registry.snapshot().forEach(session -> session.expireStalled(stallLimit)),
                500, 500, TimeUnit.MILLISECONDS);
    }

    /** How long a transfer may make no progress before it is ended. */
    public void setStallLimit(Duration limit) {
        this.stallLimit = Objects.requireNonNull(limit, "limit");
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
                ClientSession session = new ClientSession(connId, clientSocket, registry, router);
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
        watchdog.shutdownNow();
        ServerSocket ss = serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        registry.closeAll();
        workerPool.shutdownNow();
        try {
            workerPool.awaitTermination(2, TimeUnit.SECONDS);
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
