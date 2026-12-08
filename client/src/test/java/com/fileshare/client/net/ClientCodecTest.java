package com.fileshare.client.net;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProtocolException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientCodecTest {

    @Test
    void connectionStateIncludesNegotiated() {
        assertEquals(ConnectionState.DISCONNECTED, ConnectionState.valueOf("DISCONNECTED"));
        assertEquals(ConnectionState.CONNECTED, ConnectionState.valueOf("CONNECTED"));
        assertEquals(ConnectionState.NEGOTIATED, ConnectionState.valueOf("NEGOTIATED"));
        assertEquals(ConnectionState.AUTHENTICATED, ConnectionState.valueOf("AUTHENTICATED"));
        assertEquals(4, ConnectionState.values().length);
    }

    @Test
    void ltvFrameUses24ByteBinarySubheaderAndEnforcesBounds() throws ProtocolException, IOException {
        assertEquals(24, LtvFrame.BINARY_SUBHEADER_BYTES);
        assertEquals(26, LtvFrame.MIN_BINARY_FRAME_LENGTH);

        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(0));
        assertDoesNotThrow(() -> LtvFrame.validateFrameLength(1));
        assertDoesNotThrow(() -> LtvFrame.validateFrameLength(LtvFrame.MAX_FRAME_LENGTH));
        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(LtvFrame.MAX_FRAME_LENGTH + 1));

        UUID transferId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] sample = new byte[]{0x00, (byte) 0xAB, (byte) 0xFE, 0x10};
        assertThrows(ProtocolException.class, () -> LtvFrame.binaryChunk(transferId, -1L, sample, 0, 1));
        assertThrows(ProtocolException.class, () -> LtvFrame.binaryChunk(transferId, 0L, sample, 0, 0));
        assertThrows(ProtocolException.class,
                () -> LtvFrame.binaryChunk(transferId, 0L, new byte[LtvFrame.MAX_CHUNK_LEN + 1], 0,
                        LtvFrame.MAX_CHUNK_LEN + 1));

        LtvFrame minFrame = LtvFrame.binaryChunk(transferId, 0L, new byte[]{0x42});
        assertEquals(26, minFrame.length());
        assertEquals(1, minFrame.chunkLen());

        LtvFrame chunk = LtvFrame.binaryChunk(transferId, 4096L, sample, 1, 3);
        assertEquals(28, chunk.length());
        assertEquals(transferId, chunk.transferId());
        assertEquals(4096L, chunk.offset());
        assertEquals(3, chunk.chunkLen());
        assertArrayEquals(new byte[]{(byte) 0xAB, (byte) 0xFE, 0x10}, chunk.chunkBytesCopy());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LtvCodec.writeFrame(out, chunk);
        byte[] wire = out.toByteArray();
        assertEquals(4 + 25 + 3, wire.length);
        ByteBuffer buf = ByteBuffer.wrap(wire);
        assertEquals(28, buf.getInt());
        assertEquals(LtvFrame.TYPE_BINARY_CHUNK, buf.get());
        assertEquals(transferId.getMostSignificantBits(), buf.getLong());
        assertEquals(transferId.getLeastSignificantBits(), buf.getLong());
        assertEquals(4096L, buf.getLong());
        byte[] data = new byte[3];
        buf.get(data);
        assertArrayEquals(new byte[]{(byte) 0xAB, (byte) 0xFE, 0x10}, data);
        assertFalse(buf.hasRemaining());

        assertThrows(ProtocolException.class, () -> LtvFrame.fromWire(LtvFrame.TYPE_BINARY_CHUNK, new byte[24]));
        assertThrows(ProtocolException.class,
                () -> LtvFrame.fromWire(LtvFrame.TYPE_BINARY_CHUNK, new byte[24 + 32_769]));
        ByteBuffer negOffset = ByteBuffer.allocate(25).putLong(1L).putLong(2L).putLong(-1L).put((byte) 0x01);
        assertThrows(ProtocolException.class,
                () -> LtvFrame.fromWire(LtvFrame.TYPE_BINARY_CHUNK, negOffset.array()));
    }

    @Test
    void ltvCodecHandlesFragmentationAndConcatenation() throws IOException {
        assertNull(LtvCodec.readFrame(new ByteArrayInputStream(new byte[0])));
        assertThrows(EOFException.class, () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00})));

        LtvFrame f1 = LtvFrame.json("{\"kind\":\"EVENT\",\"event\":\"PING\"}");
        UUID id = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        byte[] payload = "fragmented-chunk".getBytes(StandardCharsets.UTF_8);
        LtvFrame f2 = LtvFrame.binaryChunk(id, 64L, payload);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LtvCodec.writeFrame(out, f1);
        LtvCodec.writeFrame(out, f2);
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
        assertNull(LtvCodec.readFrame(oneByteStream));

        assertEquals(f1.jsonText(), d1.jsonText());
        assertEquals(id, d2.transferId());
        assertEquals(64L, d2.offset());
        assertEquals(payload.length, d2.chunkLen());
        assertArrayEquals(payload, d2.chunkBytesCopy());

        String wireLog = WireLogger.formatFrame("RX <-", "server", d2);
        assertTrue(wireLog.contains("len=" + (25 + payload.length)));
        assertTrue(wireLog.contains("chunkLen=" + payload.length));
    }

    @Test
    void envelopeAndJsonCodecV2RoundTripAndValidation() throws ProtocolException, JsonProcessingException {
        ObjectNode reqPayload = JsonCodec.newObject().put("username", "alice");
        Envelope req = Envelope.request("req-1", "AUTH_LOGIN", reqPayload);
        Envelope decReq = JsonCodec.fromFrame(JsonCodec.toFrame(req));
        assertEquals(Envelope.KIND_REQUEST, decReq.kind());
        assertEquals("req-1", decReq.reqId());
        assertEquals("AUTH_LOGIN", decReq.cmd());
        assertEquals("alice", decReq.payload().get("username").asText());

        Envelope okResp = Envelope.ok("req-1", JsonCodec.newObject().put("userId", 9));
        String okJson = JsonCodec.encode(okResp);
        JsonNode okTree = JsonCodec.mapper().readTree(okJson);
        assertFalse(okTree.has("v"));
        assertFalse(okTree.has("cmd"));
        assertFalse(okTree.has("ok"));
        Envelope decOk = JsonCodec.decode(okJson);
        assertTrue(decOk.isOk());
        assertNull(decOk.cmd());
        assertEquals(9, decOk.payload().get("userId").asInt());

        Envelope errResp = Envelope.error("req-2", "NOT_FOUND", "missing");
        String errJson = JsonCodec.encode(errResp);
        JsonNode errTree = JsonCodec.mapper().readTree(errJson);
        assertFalse(errTree.has("v"));
        assertFalse(errTree.has("cmd"));
        assertFalse(errTree.has("ok"));
        Envelope decErr = JsonCodec.decode(errJson);
        assertFalse(decErr.isOk());
        assertNotNull(decErr.error());
        assertEquals("NOT_FOUND", decErr.error().code());
        assertEquals("missing", decErr.error().message());

        Envelope persistedEv = Envelope.event(42L, "GROUP_FILE_ADDED", JsonCodec.newObject().put("groupId", 3));
        Envelope decPersistedEv = JsonCodec.decode(JsonCodec.encode(persistedEv));
        assertEquals(42L, decPersistedEv.eventId());
        assertEquals("GROUP_FILE_ADDED", decPersistedEv.event());

        Envelope ephemeralEv = Envelope.event("TRANSFER_FAILED", JsonCodec.newObject().put("reason", "io"));
        Envelope decEphemeralEv = JsonCodec.decode(JsonCodec.encode(ephemeralEv));
        assertNull(decEphemeralEv.eventId());
        assertEquals("TRANSFER_FAILED", decEphemeralEv.event());

        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"v\":1,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"PING\"}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"v\":2,\"kind\":\"REQUEST\",\"reqId\":\"r1\",\"cmd\":\"PING\"}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"ok\":true,\"payload\":{}}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"cmd\":\"PING\",\"payload\":{}}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"RESPONSE\",\"reqId\":\"r1\",\"payload\":{},\"error\":{\"code\":\"X\",\"message\":\"Y\"}}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"RESPONSE\",\"reqId\":\"r1\"}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"EVENT\",\"eventId\":0,\"event\":\"E\"}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"EVENT\",\"eventId\":-1,\"event\":\"E\"}"));
        assertThrows(ProtocolException.class,
                () -> JsonCodec.decode("{\"kind\":\"EVENT\",\"event\":\"E\",\"reqId\":\"r1\"}"));

        assertThrows(IllegalArgumentException.class, () -> Envelope.event(0L, "EV", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.event(-3L, "EV", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.request(" ", "CMD", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.error("r1", " ", "msg"));
        assertThrows(NullPointerException.class, () -> Envelope.error("r1", "CODE", null));
        assertThrows(IllegalArgumentException.class, () -> Envelope.event(" ", null));
    }
}
