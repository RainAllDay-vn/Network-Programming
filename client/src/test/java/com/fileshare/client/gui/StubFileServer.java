package com.fileshare.client.gui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.LtvCodec;
import com.fileshare.client.net.LtvFrame;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Scripted single/multi-connection TCP stub speaking the protocol v2 wire format.
 * Handlers are registered per command; unhandled commands get a standard error
 * envelope so unexpected traffic cannot hang a test unnoticed.
 */
final class StubFileServer implements AutoCloseable {

    interface SendApi {
        void send(Envelope envelope) throws IOException;

        void sendFrame(LtvFrame frame) throws IOException;
    }

    @FunctionalInterface
    interface Handler {
        void handle(Envelope req, SendApi send) throws IOException;
    }

    record Recorded(String cmd, JsonNode payload) {
    }

    private final ServerSocket serverSocket;
    private final Map<String, Handler> handlers = new ConcurrentHashMap<>();
    private final Map<String, BlockingQueue<Recorded>> receivedByCmd = new ConcurrentHashMap<>();
    private final Map<String, java.util.concurrent.atomic.AtomicLong> receivedCounts =
            new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> syncAfterIds = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<LtvFrame> binaryChunks = new ConcurrentLinkedQueue<>();
    private volatile long eventSeed = 0L;
    private volatile boolean running = true;
    private Thread acceptThread;

    StubFileServer() throws IOException {
        this.serverSocket = new ServerSocket(0);
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    void setEventSeed(long eventId) {
        this.eventSeed = eventId;
    }

    List<Long> syncAfterIds() {
        return List.copyOf(syncAfterIds);
    }

    List<LtvFrame> binaryChunks() {
        return List.copyOf(binaryChunks);
    }

    void onRequest(String cmd, Handler handler) {
        handlers.put(cmd, handler);
    }

    Recorded awaitRequest(String cmd) throws InterruptedException {
        Recorded recorded = receivedByCmd
                .computeIfAbsent(cmd, k -> new LinkedBlockingQueue<>())
                .poll(5, TimeUnit.SECONDS);
        if (recorded == null) {
            throw new AssertionError("Timed out waiting for request " + cmd
                    + "; received so far: " + receivedByCmd.values().stream()
                    .flatMap(BlockingQueue::stream).map(Recorded::cmd).toList());
        }
        return recorded;
    }

    /** Total number of requests received for {@code cmd}, independent of queue draining. */
    long receivedCount(String cmd) {
        java.util.concurrent.atomic.AtomicLong count = receivedCounts.get(cmd);
        return count == null ? 0L : count.get();
    }

    void start() {
        acceptThread = new Thread(this::acceptLoop, "stub-file-server-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void acceptLoop() {
        while (running) {
            try (Socket sock = serverSocket.accept()) {
                serve(sock);
            } catch (IOException ignored) {
                return;
            }
        }
    }

    private void serve(Socket sock) {
        try {
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            SendApi send = new SendApi() {
                @Override
                public void send(Envelope envelope) throws IOException {
                    LtvCodec.writeFrame(out, JsonCodec.toFrame(envelope));
                }

                @Override
                public void sendFrame(LtvFrame frame) throws IOException {
                    LtvCodec.writeFrame(out, frame);
                }
            };
            LtvFrame frame;
            while (running && (frame = LtvCodec.readFrame(in)) != null) {
                if (frame.isBinaryChunk()) {
                    binaryChunks.add(frame);
                    continue;
                }
                Envelope req = JsonCodec.fromFrame(frame);
                receivedCounts
                        .computeIfAbsent(req.cmd(), k -> new java.util.concurrent.atomic.AtomicLong())
                        .incrementAndGet();
                receivedByCmd
                        .computeIfAbsent(req.cmd(), k -> new LinkedBlockingQueue<>())
                        .add(new Recorded(req.cmd(), req.payload()));
                Handler handler = handlers.get(req.cmd());
                if (handler != null) {
                    handler.handle(req, send);
                } else {
                    respondDefault(req, send);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void respondDefault(Envelope req, SendApi send) throws IOException {
        if ("HELLO".equals(req.cmd())) {
            send.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("protocolVersion", 2)
                    .put("maxUploadBytes", 104_857_600L)));
            return;
        }
        if ("EVENT_SYNC".equals(req.cmd())) {
            send.send(Envelope.ok(req.reqId(), eventSyncResponse(req.payload())));
            return;
        }
        if ("AUTH_LOGIN".equals(req.cmd())) {
            send.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("userId", 10L)
                    .put("username", "alice")
                    .put("fullName", "Alice Example")));
            return;
        }
        if ("DIR_LIST".equals(req.cmd())) {
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", req.payload().path("groupId").asLong());
            resp.put("path", req.payload().path("path").asText("/"));
            resp.putArray("entries");
            send.send(Envelope.ok(req.reqId(), resp));
            return;
        }
        send.send(Envelope.error(req.reqId(), "UNKNOWN_COMMAND", "Unexpected: " + req.cmd()));
    }

    private ObjectNode eventSyncResponse(JsonNode reqPayload) {
        long after = reqPayload.path("afterEventId").asLong();
        syncAfterIds.add(after);
        ObjectNode resp = JsonCodec.newObject();
        ArrayNode events = resp.putArray("events");
        if (eventSeed > 0L && after < eventSeed) {
            ObjectNode ev = events.addObject();
            ev.put("eventId", eventSeed);
            ev.put("event", "GROUP_FILE_ADDED");
            ev.set("payload", JsonCodec.newObject()
                    .put("groupId", 1L)
                    .put("path", "/missed.txt")
                    .put("byUser", "bob")
                    .put("size", 42L)
                    .put("overwritten", false));
        }
        resp.put("latestEventId", Math.max(after, eventSeed));
        resp.put("hasMore", false);
        return resp;
    }

    @Override
    public void close() throws IOException {
        running = false;
        serverSocket.close();
        if (acceptThread != null) {
            acceptThread.interrupt();
        }
    }
}
