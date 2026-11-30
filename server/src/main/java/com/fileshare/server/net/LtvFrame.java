package com.fileshare.server.net;

import java.net.ProtocolException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable representation of a Length-Type-Value (LTV) protocol frame.
 *
 * <pre>
 * +-------------------+---------------+---------------------------------------+
 * | Length N (4B BE)  | Type (1B)     | Payload (N - 1 bytes)                 |
 * +-------------------+---------------+---------------------------------------+
 * </pre>
 */
public final class LtvFrame {

    public static final int HEADER_BYTES = 5;
    public static final int MIN_FRAME_LENGTH = 1;
    public static final int MAX_FRAME_LENGTH = 1_048_576; // 1 MiB
    public static final byte TYPE_JSON = 0x00;
    public static final byte TYPE_BINARY_CHUNK = 0x01;

    public static final int BINARY_SUBHEADER_BYTES = 28; // 16B UUID + 8B Offset + 4B ChunkLen
    public static final int MIN_BINARY_FRAME_LENGTH = 1 + BINARY_SUBHEADER_BYTES + 1; // 30
    public static final int MAX_CHUNK_LEN = 32_768; // 32 KiB

    private final byte type;
    private final byte[] payload;

    // Parsed fields for TYPE_BINARY_CHUNK (null / -1 for TYPE_JSON)
    private final UUID transferId;
    private final long offset;
    private final int chunkLen;

    private LtvFrame(byte type, byte[] payload, UUID transferId, long offset, int chunkLen) {
        this.type = type;
        this.payload = payload;
        this.transferId = transferId;
        this.offset = offset;
        this.chunkLen = chunkLen;
    }

    /**
     * Creates a Type 0x00 JSON frame from UTF-8 text.
     */
    public static LtvFrame json(String jsonText) throws ProtocolException {
        Objects.requireNonNull(jsonText, "jsonText");
        return json(jsonText.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Creates a Type 0x00 JSON frame from raw UTF-8 bytes.
     */
    public static LtvFrame json(byte[] utf8Bytes) throws ProtocolException {
        Objects.requireNonNull(utf8Bytes, "utf8Bytes");
        validateFrameLength(1 + utf8Bytes.length);
        return new LtvFrame(TYPE_JSON, Arrays.copyOf(utf8Bytes, utf8Bytes.length), null, -1L, -1);
    }

    /**
     * Creates a Type 0x01 raw binary chunk frame from a buffer slice.
     */
    public static LtvFrame binaryChunk(UUID transferId, long offset, byte[] data, int dataOffset, int chunkLen)
            throws ProtocolException {
        Objects.requireNonNull(transferId, "transferId");
        Objects.requireNonNull(data, "data");
        if (offset < 0) {
            throw new ProtocolException("Binary chunk offset must be >= 0, got: " + offset);
        }
        if (chunkLen < 1 || chunkLen > MAX_CHUNK_LEN) {
            throw new ProtocolException("Binary chunkLen out of range [1, " + MAX_CHUNK_LEN + "]: " + chunkLen);
        }
        if (dataOffset < 0 || dataOffset + chunkLen > data.length) {
            throw new IllegalArgumentException("Slice bounds out of range for data buffer");
        }
        int frameLen = 1 + BINARY_SUBHEADER_BYTES + chunkLen;
        validateFrameLength(frameLen);

        byte[] payload = new byte[BINARY_SUBHEADER_BYTES + chunkLen];
        ByteBuffer buf = ByteBuffer.wrap(payload);
        buf.putLong(transferId.getMostSignificantBits());
        buf.putLong(transferId.getLeastSignificantBits());
        buf.putLong(offset);
        buf.putInt(chunkLen);
        buf.put(data, dataOffset, chunkLen);

        return new LtvFrame(TYPE_BINARY_CHUNK, payload, transferId, offset, chunkLen);
    }

    /**
     * Creates a Type 0x01 raw binary chunk frame from an entire byte array.
     */
    public static LtvFrame binaryChunk(UUID transferId, long offset, byte[] chunkBytes) throws ProtocolException {
        Objects.requireNonNull(chunkBytes, "chunkBytes");
        return binaryChunk(transferId, offset, chunkBytes, 0, chunkBytes.length);
    }

    /**
     * Reconstructs and validates a frame decoded from the wire.
     */
    static LtvFrame fromWire(byte type, byte[] payload) throws ProtocolException {
        Objects.requireNonNull(payload, "payload");
        validateFrameLength(1 + payload.length);

        if (type == TYPE_JSON) {
            return new LtvFrame(TYPE_JSON, payload, null, -1L, -1);
        }
        if (type == TYPE_BINARY_CHUNK) {
            if (payload.length < BINARY_SUBHEADER_BYTES + 1) {
                throw new ProtocolViolation("MALFORMED_CHUNK", "Type 0x01 payload too short: " + payload.length);
            }
            ByteBuffer buf = ByteBuffer.wrap(payload);
            long msb = buf.getLong();
            long lsb = buf.getLong();
            UUID transferId = new UUID(msb, lsb);
            long offset = buf.getLong();
            int chunkLen = buf.getInt();

            if (offset < 0) {
                throw new ProtocolViolation("MALFORMED_CHUNK", "Type 0x01 negative offset: " + offset);
            }
            if (chunkLen < 1 || chunkLen > MAX_CHUNK_LEN) {
                throw new ProtocolViolation("MALFORMED_CHUNK", "Type 0x01 chunkLen out of range [1, " + MAX_CHUNK_LEN + "]: " + chunkLen);
            }
            if (payload.length != BINARY_SUBHEADER_BYTES + chunkLen) {
                throw new ProtocolViolation(
                        "MALFORMED_CHUNK",
                        "Type 0x01 payload length mismatch: expected " + (BINARY_SUBHEADER_BYTES + chunkLen)
                                + ", got " + payload.length);
            }
            return new LtvFrame(TYPE_BINARY_CHUNK, payload, transferId, offset, chunkLen);
        }
        throw new ProtocolViolation("UNKNOWN_FRAME_TYPE", String.format("Unknown LTV frame type: 0x%02X", type));
    }

    public static void validateFrameLength(int length) throws ProtocolException {
        if (length < MIN_FRAME_LENGTH || length > MAX_FRAME_LENGTH) {
            throw new ProtocolViolation(
                    "INVALID_LENGTH",
                    "LTV length N out of bounds [" + MIN_FRAME_LENGTH + ", " + MAX_FRAME_LENGTH + "]: " + length);
        }
    }

    /**
     * Returns N = 1 + payloadLen.
     */
    public int length() {
        return 1 + payload.length;
    }

    public byte type() {
        return type;
    }

    public boolean isJson() {
        return type == TYPE_JSON;
    }

    public boolean isBinaryChunk() {
        return type == TYPE_BINARY_CHUNK;
    }

    /**
     * Returns a copy of the payload bytes (N - 1 bytes).
     */
    public byte[] payloadCopy() {
        return Arrays.copyOf(payload, payload.length);
    }

    /**
     * Package-private direct access for zero-copy serialization in LtvCodec.
     */
    byte[] rawPayload() {
        return payload;
    }

    public String jsonText() {
        if (type != TYPE_JSON) {
            throw new IllegalStateException("Not a Type 0x00 JSON frame");
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    public UUID transferId() {
        if (type != TYPE_BINARY_CHUNK) {
            throw new IllegalStateException("Not a Type 0x01 binary chunk frame");
        }
        return transferId;
    }

    public long offset() {
        if (type != TYPE_BINARY_CHUNK) {
            throw new IllegalStateException("Not a Type 0x01 binary chunk frame");
        }
        return offset;
    }

    public int chunkLen() {
        if (type != TYPE_BINARY_CHUNK) {
            throw new IllegalStateException("Not a Type 0x01 binary chunk frame");
        }
        return chunkLen;
    }

    public byte[] chunkBytesCopy() {
        if (type != TYPE_BINARY_CHUNK) {
            throw new IllegalStateException("Not a Type 0x01 binary chunk frame");
        }
        return Arrays.copyOfRange(payload, BINARY_SUBHEADER_BYTES, payload.length);
    }

    /**
     * Returns lowercase hex of up to maxBytes of the raw file chunk for wire logging.
     */
    public String chunkHeadHex(int maxBytes) {
        if (type != TYPE_BINARY_CHUNK) {
            throw new IllegalStateException("Not a Type 0x01 binary chunk frame");
        }
        int count = Math.min(Math.max(0, maxBytes), chunkLen);
        StringBuilder sb = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            int b = payload[BINARY_SUBHEADER_BYTES + i] & 0xFF;
            sb.append(Character.forDigit(b >>> 4, 16));
            sb.append(Character.forDigit(b & 0x0F, 16));
        }
        return sb.toString();
    }
}
