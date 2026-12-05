package com.fileshare.server.net;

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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LtvFramingAndCodecTest {

    @Test
    void validateFrameLengthEnforcesInclusiveBounds() {
        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(-1));
        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(0));
        assertDoesNotThrow(() -> LtvFrame.validateFrameLength(1));
        assertDoesNotThrow(() -> LtvFrame.validateFrameLength(1_048_576));
        assertThrows(ProtocolException.class, () -> LtvFrame.validateFrameLength(1_048_577));
    }

    @Test
    void jsonFactoryValidatesMaxPayloadAndAccessors() throws ProtocolException {
        LtvFrame emptyJson = LtvFrame.json(new byte[0]);
        assertEquals(1, emptyJson.length());
        assertTrue(emptyJson.isJson());
        assertFalse(emptyJson.isBinaryChunk());
        assertEquals("", emptyJson.jsonText());
        assertThrows(IllegalStateException.class, emptyJson::transferId);
        assertThrows(IllegalStateException.class, emptyJson::offset);
        assertThrows(IllegalStateException.class, emptyJson::chunkLen);
        assertThrows(IllegalStateException.class, emptyJson::chunkBytesCopy);
        assertThrows(IllegalStateException.class, () -> emptyJson.chunkHeadHex(8));

        byte[] maxJsonPayload = new byte[LtvFrame.MAX_FRAME_LENGTH - 1];
        LtvFrame maxFrame = LtvFrame.json(maxJsonPayload);
        assertEquals(LtvFrame.MAX_FRAME_LENGTH, maxFrame.length());

        byte[] oversizedJsonPayload = new byte[LtvFrame.MAX_FRAME_LENGTH];
        assertThrows(ProtocolException.class, () -> LtvFrame.json(oversizedJsonPayload));
    }

    @Test
    void binaryChunkEnforcesBoundsAndExtractsFields() throws ProtocolException {
        UUID transferId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] singleByte = new byte[]{0x42};

        assertThrows(ProtocolException.class,
                () -> LtvFrame.binaryChunk(transferId, -1L, singleByte, 0, 1));
        assertThrows(ProtocolException.class,
                () -> LtvFrame.binaryChunk(transferId, 0L, singleByte, 0, 0));
        assertThrows(ProtocolException.class,
                () -> LtvFrame.binaryChunk(transferId, 0L, new byte[32_769], 0, 32_769));
        assertThrows(IllegalArgumentException.class,
                () -> LtvFrame.binaryChunk(transferId, 0L, singleByte, -1, 1));
        assertThrows(IllegalArgumentException.class,
                () -> LtvFrame.binaryChunk(transferId, 0L, singleByte, 1, 1));

        LtvFrame minBinary = LtvFrame.binaryChunk(transferId, 0L, singleByte);
        assertEquals(LtvFrame.MIN_BINARY_FRAME_LENGTH, minBinary.length());
        assertTrue(minBinary.isBinaryChunk());
        assertFalse(minBinary.isJson());
        assertThrows(IllegalStateException.class, minBinary::jsonText);

        byte[] maxChunk = new byte[LtvFrame.MAX_CHUNK_LEN];
        maxChunk[0] = (byte) 0xAB;
        maxChunk[maxChunk.length - 1] = (byte) 0xCD;
        LtvFrame maxBinary = LtvFrame.binaryChunk(transferId, 65_536L, maxChunk, 0, maxChunk.length);
        assertEquals(transferId, maxBinary.transferId());
        assertEquals(65_536L, maxBinary.offset());
        assertEquals(LtvFrame.MAX_CHUNK_LEN, maxBinary.chunkLen());
        assertArrayEquals(maxChunk, maxBinary.chunkBytesCopy());
    }

    @Test
    void chunkHeadHexFormatsLowercasePrefix() throws ProtocolException {
        UUID transferId = UUID.randomUUID();
        byte[] data = new byte[]{0x00, (byte) 0xAB, (byte) 0xFF, 0x10};
        LtvFrame frame = LtvFrame.binaryChunk(transferId, 0L, data);

        assertEquals("", frame.chunkHeadHex(0));
        assertEquals("", frame.chunkHeadHex(-3));
        assertEquals("00ab", frame.chunkHeadHex(2));
        assertEquals("00abff10", frame.chunkHeadHex(16));
    }

    @Test
    void readFrameReturnsNullOnCleanEof() throws IOException {
        assertNull(LtvCodec.readFrame(new ByteArrayInputStream(new byte[0])));
    }

    @Test
    void readFrameThrowsEofExceptionOnTruncatedHeaderTypeOrPayload() {
        assertThrows(EOFException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00})));
        assertThrows(EOFException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00, 0x05})));
        assertThrows(EOFException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(new byte[]{0x00, 0x00, 0x00, 0x05})));

        byte[] truncatedPayload = new byte[]{0x00, 0x00, 0x00, 0x05, LtvFrame.TYPE_JSON, '{', '"'};
        assertThrows(EOFException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(truncatedPayload)));
    }

    @Test
    void readFrameRejectsUnknownTypeAndOutOfRangeLengths() {
        byte[] unknownType = new byte[]{0x00, 0x00, 0x00, 0x02, 0x02, 0x7F};
        assertThrows(ProtocolException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(unknownType)));

        byte[] zeroLen = new byte[]{0x00, 0x00, 0x00, 0x00, LtvFrame.TYPE_JSON};
        assertThrows(ProtocolException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(zeroLen)));

        byte[] tooLargeLen = ByteBuffer.allocate(5).putInt(LtvFrame.MAX_FRAME_LENGTH + 1).put(LtvFrame.TYPE_JSON).array();
        assertThrows(ProtocolException.class,
                () -> LtvCodec.readFrame(new ByteArrayInputStream(tooLargeLen)));
    }

    @Test
    void writeAndReadConcatenatedAndFragmentedFrames() throws IOException {
        LtvFrame first = LtvFrame.json("{\"v\":1,\"kind\":\"EVENT\",\"event\":\"PING\"}");
        UUID transferId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        byte[] chunkBytes = "binary-payload-slice".getBytes(StandardCharsets.UTF_8);
        LtvFrame second = LtvFrame.binaryChunk(transferId, 128L, chunkBytes);
        LtvFrame third = LtvFrame.json("{\"ok\":true}");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        LtvCodec.writeFrame(out, first);
        LtvCodec.writeFrame(out, second);
        LtvCodec.writeFrame(out, third);

        byte[] wire = out.toByteArray();
        InputStream oneByteAtATime = new InputStream() {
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

        LtvFrame decoded1 = LtvCodec.readFrame(oneByteAtATime);
        LtvFrame decoded2 = LtvCodec.readFrame(oneByteAtATime);
        LtvFrame decoded3 = LtvCodec.readFrame(oneByteAtATime);
        LtvFrame eof = LtvCodec.readFrame(oneByteAtATime);

        assertTrue(decoded1.isJson());
        assertEquals(first.jsonText(), decoded1.jsonText());

        assertTrue(decoded2.isBinaryChunk());
        assertEquals(transferId, decoded2.transferId());
        assertEquals(128L, decoded2.offset());
        assertEquals(chunkBytes.length, decoded2.chunkLen());
        assertArrayEquals(chunkBytes, decoded2.chunkBytesCopy());

        assertTrue(decoded3.isJson());
        assertEquals(third.jsonText(), decoded3.jsonText());

        assertNull(eof);
    }
}
