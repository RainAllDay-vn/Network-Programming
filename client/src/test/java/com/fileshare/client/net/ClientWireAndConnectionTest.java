package com.fileshare.client.net;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientWireAndConnectionTest {

    private ServerSocket serverSocket;
    private ServerConnection connection;
    private ExecutorService stubExecutor;

    @BeforeEach
    void setUp() {
        WireLogger.setSink(line -> {
        });
        stubExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "client-wire-test-stub");
            t.setDaemon(true);
            return t;
        });
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (connection != null) {
                connection.close();
            }
        } finally {
            try {
                if (serverSocket != null) {
                    serverSocket.close();
                }
            } finally {
                try {
                    if (stubExecutor != null) {
                        stubExecutor.shutdownNow();
                        stubExecutor.awaitTermination(2, TimeUnit.SECONDS);
                    }
                } finally {
                    WireLogger.resetSink();
                }
            }
        }
    }

    private static void respondHello(InputStream in, OutputStream out, long maxUploadBytes) throws IOException {
        Envelope helloReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
        assertEquals("HELLO", helloReq.cmd());
        assertEquals(ServerConnection.PROTOCOL_VERSION, helloReq.payload().path("protocolVersion").asInt());
        ObjectNode helloResp = JsonCodec.newObject()
                .put("protocolVersion", ServerConnection.PROTOCOL_VERSION)
                .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                .put("maxUploadBytes", maxUploadBytes);
        LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(helloReq.reqId(), helloResp)));
    }

    @Test
    void ltvFrameValidatesBoundsAndAccessors() throws ProtocolException {
        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(-1));
        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(0));
        assertDoesNotThrow(() -> LtvFrame.validateFrameLength(1));
        assertDoesNotThrow(() -> LtvFrame.validateFrameLength(LtvFrame.MAX_FRAME_LENGTH));
        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(LtvFrame.MAX_FRAME_LENGTH + 1));

        LtvFrame emptyJson = LtvFrame.json(new byte[0]);
        assertEquals(1, emptyJson.length());
        assertTrue(emptyJson.isJson());
        assertFalse(emptyJson.isBinaryChunk());
        assertEquals("", emptyJson.jsonText());
        assertThrows(IllegalStateException.class, emptyJson::transferId);
        assertThrows(IllegalStateException.class, emptyJson::offset);
        assertThrows(IllegalStateException.class, emptyJson::chunkLen);
        assertThrows(IllegalStateException.class, emptyJson::chunkBytesCopy);
        assertThrows(IllegalStateException.class, () -> emptyJson.chunkHeadHex(4));

        assertThrows(ProtocolException.class, () -> LtvFrame.json(new byte[LtvFrame.MAX_FRAME_LENGTH]));

        UUID transferId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] sample = new byte[]{0x00, (byte) 0xAB, (byte) 0xFE, 0x10};
        assertThrows(ProtocolException.class, () -> LtvFrame.binaryChunk(transferId, -1L, sample, 0, 1));
        assertThrows(ProtocolException.class, () -> LtvFrame.binaryChunk(transferId, 0L, sample, 0, 0));
        assertThrows(ProtocolException.class,
                () -> LtvFrame.binaryChunk(transferId, 0L, new byte[LtvFrame.MAX_CHUNK_LEN + 1], 0,
                        LtvFrame.MAX_CHUNK_LEN + 1));
        assertThrows(IllegalArgumentException.class, () -> LtvFrame.binaryChunk(transferId, 0L, sample, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> LtvFrame.binaryChunk(transferId, 0L, sample, 2, 3));

        LtvFrame chunk = LtvFrame.binaryChunk(transferId, 4096L, sample, 1, 3);
        assertTrue(chunk.isBinaryChunk());
        assertFalse(chunk.isJson());
        assertThrows(IllegalStateException.class, chunk::jsonText);
        assertEquals(transferId, chunk.transferId());
        assertEquals(4096L, chunk.offset());
        assertEquals(3, chunk.chunkLen());
        assertArrayEquals(new byte[]{(byte) 0xAB, (byte) 0xFE, 0x10}, chunk.chunkBytesCopy());
        assertEquals("abfe", chunk.chunkHeadHex(2));
        assertEquals("abfe10", chunk.chunkHeadHex(16));
        assertEquals("", chunk.chunkHeadHex(0));

        assertThrows(ProtocolException.class, () -> LtvFrame.fromWire((byte) 0x09, new byte[0]));
        assertThrows(ProtocolException.class, () -> LtvFrame.fromWire(LtvFrame.TYPE_BINARY_CHUNK, new byte[24]));
    }

    @Test
    void ltvCodecHandlesFragmentationConcatenationEofAndInvalidHeaders() throws IOException {
        assertNull(LtvCodec.readFrame(new ByteArrayInputStream(new byte[0])));

        assertThrows(EOFException.class, () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00})));
        assertThrows(EOFException.class, () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00, 0x02})));
        assertThrows(EOFException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00, 0x00, 0x02})));
        assertThrows(EOFException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00, 0x00, 0x05, LtvFrame.TYPE_JSON, '{'})));

        assertThrows(ProtocolException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00, 0x00, 0x00, LtvFrame.TYPE_JSON})));
        assertThrows(ProtocolException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00, 0x00, 0x02, 0x7F, 0x01})));
        byte[] tooLarge = ByteBuffer.allocate(5).putInt(LtvFrame.MAX_FRAME_LENGTH + 1).put(LtvFrame.TYPE_JSON).array();
        assertThrows(ProtocolException.class, () -> LtvCodec.readFrame(new ByteArrayInputStream(tooLarge)));

        LtvFrame f1 = LtvFrame.json("{\"kind\":\"EVENT\",\"event\":\"PING\"}");
        UUID id = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        byte[] payload = "fragmented-chunk".getBytes(StandardCharsets.UTF_8);
        LtvFrame f2 = LtvFrame.binaryChunk(id, 64L, payload);
        LtvFrame f3 = LtvFrame.json("{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"payload\":{}}");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LtvCodec.writeFrame(out, f1);
        LtvCodec.writeFrame(out, f2);
        LtvCodec.writeFrame(out, f3);
        byte[] wire = out.toByteArray();

        InputStream oneByteStream = new InputStream() {
            private int idx = 0;

            @Override
            public int read() {
                return idx < wire.length ? (wire[idx++] & 0xFF) : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (idx >= wire.length) {
                    return -1;
                }
                if (len <= 0) {
                    return 0;
                }
                b[off] = wire[idx++];
                return 1;
            }
        };

        LtvFrame d1 = LtvCodec.readFrame(oneByteStream);
        LtvFrame d2 = LtvCodec.readFrame(oneByteStream);
        LtvFrame d3 = LtvCodec.readFrame(oneByteStream);
        assertNull(LtvCodec.readFrame(oneByteStream));

        assertEquals(f1.jsonText(), d1.jsonText());
        assertEquals(id, d2.transferId());
        assertEquals(64L, d2.offset());
        assertArrayEquals(payload, d2.chunkBytesCopy());
        assertEquals(f3.jsonText(), d3.jsonText());
    }

    @Test
    void envelopeAndJsonCodecRoundTripAndValidate() throws ProtocolException {
        ObjectNode reqPayload = JsonCodec.newObject().put("username", "alice");
        Envelope req = Envelope.request("req-1", "AUTH_LOGIN", reqPayload);
        Envelope decReq = JsonCodec.fromFrame(JsonCodec.toFrame(req));
        assertEquals(Envelope.KIND_REQUEST, decReq.kind());
        assertEquals("req-1", decReq.reqId());
        assertEquals("AUTH_LOGIN", decReq.cmd());
        assertEquals("alice", decReq.payload().get("username").asText());

        Envelope okResp = Envelope.ok("req-1", JsonCodec.newObject().put("userId", 9));
        Envelope decOk = JsonCodec.decode(JsonCodec.encode(okResp));
        assertTrue(decOk.isOk());
        assertNull(decOk.cmd());
        assertEquals(9, decOk.payload().get("userId").asInt());

        Envelope errResp = Envelope.error("req-2", "INVALID_CREDENTIALS", "Bad password");
        Envelope decErr = JsonCodec.decode(JsonCodec.encode(errResp));
        assertFalse(decErr.isOk());
        assertNotNull(decErr.error());
        assertEquals("INVALID_CREDENTIALS", decErr.error().code());
        assertEquals("Bad password", decErr.error().message());

        Envelope ev = Envelope.event(15L, "JOIN_ACCEPTED", JsonCodec.newObject().put("groupId", 3));
        Envelope decEv = JsonCodec.decode(JsonCodec.encode(ev));
        assertEquals(Envelope.KIND_EVENT, decEv.kind());
        assertEquals(15L, decEv.eventId());
        assertEquals("JOIN_ACCEPTED", decEv.event());
        assertEquals(3, decEv.payload().get("groupId").asInt());

        assertThrows(ProtocolException.class, () -> JsonCodec.decode(null));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("  "));
        assertThrows(ProtocolException.class, () -> JsonCodec.decode("{bad"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"v\":2,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"PING\"}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"PING\",\"extra\":1}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"PING\",\"ok\":true}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"PING\",\"payload\":{}}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"EVENT\",\"event\":\"E\",\"reqId\":\"r1\"}"));

        LtvFrame binaryFrame = LtvFrame.binaryChunk(UUID.randomUUID(), 0L, new byte[]{1, 2, 3});
        assertThrows(ProtocolException.class, () -> JsonCodec.fromFrame(binaryFrame));

        assertThrows(IllegalArgumentException.class, () -> Envelope.request(" ", "CMD", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.error("r1", " ", "msg"));
        assertThrows(NullPointerException.class, () -> Envelope.error("r1", "CODE", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.event(" ", null));
    }

    @Test
    void serverConnectionValidatesConnectArgumentsAndDisconnectedState() {
        connection = new ServerConnection();
        assertEquals(ConnectionState.DISCONNECTED, connection.state());
        assertFalse(connection.isConnected());

        assertThrows(NullPointerException.class, () -> connection.connect(null, 8080));
        assertThrows(IllegalArgumentException.class, () -> connection.connect("  ", 8080));
        assertThrows(IllegalArgumentException.class, () -> connection.connect("127.0.0.1", 0));
        assertThrows(IllegalArgumentException.class, () -> connection.connect("127.0.0.1", 65536));
        assertThrows(IOException.class, () -> connection.sendRequest("HEARTBEAT_PING", JsonCodec.newObject()));
    }

    @Test
    void serverConnectionAutoHandshakesAndFailsWhenHelloRejected() throws Exception {
        serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        stubExecutor.execute(() -> {
            try (Socket clientSock = serverSocket.accept()) {
                Envelope helloReq = JsonCodec.fromFrame(LtvCodec.readFrame(clientSock.getInputStream()));
                LtvCodec.writeFrame(clientSock.getOutputStream(), JsonCodec.toFrame(
                        Envelope.error(helloReq.reqId(), "UNSUPPORTED_VERSION", "Only v2 supported")));
                serverDone.complete(null);
            } catch (Throwable t) {
                serverDone.completeExceptionally(t);
            }
        });

        connection = new ServerConnection();
        IOException ex = assertThrows(IOException.class, () -> connection.connect("127.0.0.1", port));
        assertTrue(ex.getMessage().contains("UNSUPPORTED_VERSION"));
        assertEquals(ConnectionState.DISCONNECTED, connection.state());
        assertFalse(connection.isConnected());
        serverDone.get(5, TimeUnit.SECONDS);
    }

    @Test
    void serverConnectionCorrelatesResponsesAcrossEventsRoutesBinaryAndTransferFailed()
            throws Exception {
        serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();

        CountDownLatch sendBinaryTrigger = new CountDownLatch(1);
        CountDownLatch sendTransferFailedTrigger = new CountDownLatch(1);
        CountDownLatch closeServerTrigger = new CountDownLatch(1);
        UUID transferId = UUID.fromString("22222222-3333-4444-5555-666666666666");
        byte[] expectedChunk = "hello-binary-chunk".getBytes(StandardCharsets.UTF_8);

        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        stubExecutor.execute(() -> {
            try (Socket clientSock = serverSocket.accept()) {
                InputStream in = clientSock.getInputStream();
                OutputStream out = clientSock.getOutputStream();

                respondHello(in, out, 104_857_600L);

                LtvFrame reqFrame = LtvCodec.readFrame(in);
                Envelope req = JsonCodec.fromFrame(reqFrame);

                // Push unsolicited persisted EVENT before sending the correlated RESPONSE.
                Envelope event = Envelope.event(101L, "GROUP_FILE_ADDED",
                        JsonCodec.newObject().put("groupId", 10L).put("path", "/a.txt"));
                LtvCodec.writeFrame(out, JsonCodec.toFrame(event));

                Envelope resp = Envelope.ok(req.reqId(), JsonCodec.newObject().put("echo", "pong"));
                LtvCodec.writeFrame(out, JsonCodec.toFrame(resp));

                assertTrue(sendBinaryTrigger.await(5, TimeUnit.SECONDS));
                LtvCodec.writeFrame(out, LtvFrame.binaryChunk(transferId, 128L, expectedChunk));

                assertTrue(sendTransferFailedTrigger.await(5, TimeUnit.SECONDS));
                Envelope failedEv = Envelope.event("TRANSFER_FAILED", JsonCodec.newObject()
                        .put("transferId", transferId.toString())
                        .put("direction", "DOWNLOAD")
                        .put("code", "INTERNAL_ERROR")
                        .put("message", "Disk read error"));
                LtvCodec.writeFrame(out, JsonCodec.toFrame(failedEv));

                assertTrue(closeServerTrigger.await(5, TimeUnit.SECONDS));
                serverDone.complete(null);
            } catch (Throwable t) {
                serverDone.completeExceptionally(t);
            }
        });

        connection = new ServerConnection();
        CompletableFuture<Envelope> receivedEvent = new CompletableFuture<>();
        CompletableFuture<Envelope> transferFailureConsumed = new CompletableFuture<>();
        List<LtvFrame> listenerChunks = new ArrayList<>();
        CompletableFuture<LtvFrame> listenerChunkFuture = new CompletableFuture<>();
        CompletableFuture<String> disconnectReason = new CompletableFuture<>();

        connection.setEventListener(ev -> {
            if ("GROUP_FILE_ADDED".equals(ev.event())) {
                receivedEvent.complete(ev);
            }
        });
        connection.setBinaryChunkListener(frame -> {
            listenerChunks.add(frame);
            listenerChunkFuture.complete(frame);
        });
        connection.setDisconnectListener(disconnectReason::complete);

        connection.connect("127.0.0.1", port);
        assertTrue(connection.isConnected());
        assertEquals(ConnectionState.NEGOTIATED, connection.state());
        assertEquals(104_857_600L, connection.maxUploadBytes());
        assertEquals("127.0.0.1", connection.host());
        assertEquals(port, connection.port());
        assertThrows(IllegalStateException.class, () -> connection.connect("127.0.0.1", port));

        connection.setAuthenticated(true);
        assertEquals(ConnectionState.AUTHENTICATED, connection.state());
        connection.setAuthenticated(false);
        assertEquals(ConnectionState.NEGOTIATED, connection.state());
        connection.setAuthenticated(true);

        Envelope response = connection.sendRequest("HEARTBEAT_PING", JsonCodec.newObject(), Duration.ofSeconds(5));
        assertTrue(response.isOk());
        assertNull(response.cmd());
        assertEquals("pong", response.payload().path("echo").asText());

        Envelope event = receivedEvent.get(5, TimeUnit.SECONDS);
        assertEquals("GROUP_FILE_ADDED", event.event());
        assertEquals(101L, event.eventId());
        assertEquals(10L, event.payload().path("groupId").asLong());

        try (ServerConnection.BinaryChunkInbox inbox = connection.openBinaryInbox();
             AutoCloseable ignored = connection.registerTransferFailureConsumer(transferFailureConsumed::complete)) {
            sendBinaryTrigger.countDown();
            LtvFrame inboxFrame = inbox.pollChunk(Duration.ofSeconds(5));
            assertEquals(transferId, inboxFrame.transferId());
            assertEquals(128L, inboxFrame.offset());
            assertArrayEquals(expectedChunk, inboxFrame.chunkBytesCopy());

            LtvFrame callbackFrame = listenerChunkFuture.get(5, TimeUnit.SECONDS);
            assertEquals(1, listenerChunks.size());
            assertEquals(transferId, callbackFrame.transferId());
            assertArrayEquals(expectedChunk, callbackFrame.chunkBytesCopy());

            sendTransferFailedTrigger.countDown();
            ServerConnection.TransferFailedException tfe = assertThrows(
                    ServerConnection.TransferFailedException.class,
                    () -> inbox.pollChunk(Duration.ofSeconds(5)));
            assertEquals("INTERNAL_ERROR", tfe.code());
            assertEquals("Disk read error", tfe.message());
            assertEquals(transferId, tfe.transferId());

            Envelope consumed = transferFailureConsumed.get(5, TimeUnit.SECONDS);
            assertEquals("TRANSFER_FAILED", consumed.event());
            assertEquals("INTERNAL_ERROR", consumed.payload().path("code").asText());
        }

        closeServerTrigger.countDown();
        serverDone.get(5, TimeUnit.SECONDS);

        String reason = disconnectReason.get(5, TimeUnit.SECONDS);
        assertEquals("server EOF", reason);
        assertFalse(connection.isConnected());
        assertEquals(ConnectionState.DISCONNECTED, connection.state());
        assertThrows(IOException.class, () -> connection.sendFrame(LtvFrame.json("{\"kind\":\"EVENT\",\"event\":\"X\"}")));
    }

    @Test
    void serverConnectionSendFrameAfterAbruptCloseThrowsIoExceptionNotNpe() throws Exception {
        serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        CompletableFuture<Void> serverClosed = new CompletableFuture<>();
        stubExecutor.execute(() -> {
            try (Socket sock = serverSocket.accept()) {
                respondHello(sock.getInputStream(), sock.getOutputStream(), 1024L);
                serverClosed.complete(null);
            } catch (Throwable t) {
                serverClosed.completeExceptionally(t);
            }
        });

        connection = new ServerConnection();
        CountDownLatch disconnected = new CountDownLatch(1);
        connection.setDisconnectListener(r -> disconnected.countDown());
        connection.connect("127.0.0.1", port);

        serverClosed.get(5, TimeUnit.SECONDS);
        assertTrue(disconnected.await(5, TimeUnit.SECONDS));
        assertThrows(IOException.class, () -> connection.sendFrame(LtvFrame.json("{\"kind\":\"EVENT\",\"event\":\"X\"}")));
    }

    @Test
    void connectRawLeavesConnectionInConnectedStateBeforeHello() throws Exception {
        serverSocket = new ServerSocket(0);
        int port = serverSocket.getLocalPort();
        CompletableFuture<Void> serverDone = new CompletableFuture<>();
        CountDownLatch hold = new CountDownLatch(1);
        stubExecutor.execute(() -> {
            try (Socket sock = serverSocket.accept()) {
                hold.await(5, TimeUnit.SECONDS);
                serverDone.complete(null);
            } catch (Throwable t) {
                serverDone.completeExceptionally(t);
            }
        });

        connection = new ServerConnection();
        connection.connectRaw("127.0.0.1", port);
        assertEquals(ConnectionState.CONNECTED, connection.state());
        hold.countDown();
        serverDone.get(5, TimeUnit.SECONDS);
    }
}
