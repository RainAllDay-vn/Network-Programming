package com.fileshare.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.TcpServer;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.pipeline.RequestRouter;
import com.fileshare.server.storage.UserStore;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.stream.Stream;

/**
 * In-process server and a minimal blocking protocol client shared by the verification runners.
 */
final class TestSupport {

    private static int passed;

    private TestSupport() {
    }

    static final class Server implements AutoCloseable {
        final Path storage;
        final TcpServer tcp;
        final RequestRouter router;

        Server(Path storage) throws IOException {
            this.storage = storage;
            SessionRegistry registry = new SessionRegistry();
            this.router = new RequestRouter(storage, new UserStore(storage), registry);
            this.tcp = new TcpServer(0, registry, router);
            tcp.start();
        }

        Client connect() throws IOException {
            return new Client(tcp.actualPort());
        }

        /** Connects and logs in a user, registering the account first. */
        Client user(String name) throws IOException {
            Client client = connect();
            client.call("AUTH_REGISTER", json("username", name, "password", "pass1234", "fullName", name + " Test"));
            client.ok("AUTH_LOGIN", json("username", name, "password", "pass1234"));
            return client;
        }

        @Override
        public void close() {
            tcp.close();
        }
    }

    static final class Client implements AutoCloseable {
        final Socket socket;
        private final BufferedInputStream in;
        private final Deque<Envelope> events = new ArrayDeque<>();
        private int sequence;

        Client(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(10_000);
            in = new BufferedInputStream(socket.getInputStream());
        }

        void send(LtvFrame frame) throws IOException {
            LtvCodec.writeFrame(socket.getOutputStream(), frame);
        }

        LtvFrame read() throws IOException {
            LtvFrame frame = LtvCodec.readFrame(in);
            check(frame != null, "server closed the connection");
            return frame;
        }

        Envelope call(String cmd, ObjectNode payload) throws IOException {
            String reqId = "t" + (++sequence);
            send(JsonCodec.toFrame(Envelope.request(reqId, cmd, payload)));
            while (true) {
                Envelope message = JsonCodec.fromFrame(read());
                if (Envelope.KIND_EVENT.equals(message.kind())) {
                    events.add(message);
                } else {
                    equal(reqId, message.reqId(), cmd + " reqId");
                    return message;
                }
            }
        }

        JsonNode ok(String cmd, ObjectNode payload) throws IOException {
            Envelope response = call(cmd, payload);
            check(response.isOk(), cmd + " failed: " + (response.error() == null ? "" : response.error().code()));
            return response.payload();
        }

        void fails(String code, String cmd, ObjectNode payload) throws IOException {
            Envelope response = call(cmd, payload);
            check(!response.isOk(), cmd + " should fail with " + code);
            equal(code, response.error().code(), cmd + " error code");
        }

        /** Returns the payload of the next event with this name. */
        JsonNode event(String name) throws IOException {
            while (true) {
                Envelope next = events.isEmpty() ? JsonCodec.fromFrame(read()) : events.poll();
                check(Envelope.KIND_EVENT.equals(next.kind()), "expected event " + name);
                if (name.equals(next.event())) {
                    return next.payload();
                }
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /** Builds a payload from name/value pairs. */
    static ObjectNode json(Object... pairs) {
        ObjectNode node = JsonCodec.newObject();
        for (int i = 0; i < pairs.length; i += 2) {
            node.set((String) pairs[i], JsonCodec.mapper().valueToTree(pairs[i + 1]));
        }
        return node;
    }

    interface Test {
        void run() throws Exception;
    }

    static void test(String name, Test body) throws Exception {
        body.run();
        System.out.println("[PASS] Test " + (++passed) + ": " + name);
    }

    static void suite(String name, Suite suite) throws Exception {
        WireLogger.setSink(line -> { });
        Path storage = Files.createTempDirectory("verify-");
        try {
            suite.run(storage);
            System.out.println("=== ALL " + passed + " " + name + " TESTS PASSED ===");
        } finally {
            WireLogger.resetSink();
            delete(storage);
        }
    }

    interface Suite {
        void run(Path storage) throws Exception;
    }

    static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static void equal(Object expected, Object actual, String message) {
        check(expected.equals(actual), message + " -> expected=" + expected + ", actual=" + actual);
    }

    static void delete(Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (Stream<Path> walk = Files.walk(directory)) {
                for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }
}
