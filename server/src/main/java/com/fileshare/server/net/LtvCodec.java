package com.fileshare.server.net;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Big-Endian TCP byte-stream encoder and decoder for LTV frames.
 *
 * <p>Handles partial TCP reads (fragmentation) and adjacent frames (concatenation),
 * and rejects out-of-range length headers or unknown types with {@link ProtocolException}.
 */
public final class LtvCodec {

    private LtvCodec() {
    }

    /**
     * Serializes a frame into the exact bytes that go on the wire.
     */
    public static byte[] encode(LtvFrame frame) throws IOException {
        Objects.requireNonNull(frame, "frame");

        int length = frame.length();
        LtvFrame.validateFrameLength(length);
        byte[] payload = frame.rawPayload();

        byte[] wireBytes = new byte[4 + length];
        wireBytes[0] = (byte) (length >>> 24);
        wireBytes[1] = (byte) (length >>> 16);
        wireBytes[2] = (byte) (length >>> 8);
        wireBytes[3] = (byte) length;
        wireBytes[4] = frame.type();
        if (payload.length > 0) {
            System.arraycopy(payload, 0, wireBytes, 5, payload.length);
        }
        return wireBytes;
    }

    /**
     * Encodes and flushes a single LTV frame onto the output stream.
     */
    public static void writeFrame(OutputStream out, LtvFrame frame) throws IOException {
        Objects.requireNonNull(out, "out");
        out.write(encode(frame));
        out.flush();
    }

    public static LtvFrame readFrame(InputStream in) throws IOException {
        return readFrame(in, bytes -> { });
    }

    /**
     * Reads one complete LTV frame from the input stream.
     *
     * @param received gets every byte consumed, exactly once, before the frame is validated; on a
     *                 failure it gets the bytes read up to that point.
     * @return the decoded {@link LtvFrame}, or {@code null} on clean EOF before the first header byte.
     * @throws EOFException      if EOF occurs mid-frame.
     * @throws ProtocolViolation if length N is outside [1, 1_048_576] or frame type/layout is invalid.
     */
    public static LtvFrame readFrame(InputStream in, Consumer<byte[]> received) throws IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(received, "received");

        int b0 = in.read();
        if (b0 == -1) {
            return null; // Clean stream close between frames
        }

        ByteArrayOutputStream seen = new ByteArrayOutputStream(64);
        seen.write(b0);
        byte type;
        byte[] payload;
        try {
            byte[] remainingLen = new byte[3];
            readFully(in, remainingLen, seen, "Truncated LTV 4-byte length header");

            int length = ((b0 & 0xFF) << 24)
                    | ((remainingLen[0] & 0xFF) << 16)
                    | ((remainingLen[1] & 0xFF) << 8)
                    | (remainingLen[2] & 0xFF);

            LtvFrame.validateFrameLength(length);

            int typeInt = in.read();
            if (typeInt == -1) {
                throw new EOFException("Truncated LTV frame type byte");
            }
            seen.write(typeInt);
            type = (byte) typeInt;
            if (type != LtvFrame.TYPE_JSON && type != LtvFrame.TYPE_BINARY_CHUNK) {
                throw new ProtocolViolation(
                        "UNKNOWN_FRAME_TYPE", String.format("Unknown LTV frame type: 0x%02X", type));
            }

            payload = new byte[length - 1];
            readFully(in, payload, seen, "Truncated LTV payload");
        } finally {
            received.accept(seen.toByteArray());
        }

        return LtvFrame.fromWire(type, payload);
    }

    private static void readFully(InputStream in, byte[] buf, ByteArrayOutputStream seen, String eofMessage)
            throws IOException {
        int totalRead = 0;
        while (totalRead < buf.length) {
            int n = in.read(buf, totalRead, buf.length - totalRead);
            if (n == -1) {
                throw new EOFException(eofMessage + " (expected " + buf.length + " bytes, got " + totalRead + ")");
            }
            seen.write(buf, totalRead, n);
            totalRead += n;
        }
    }
}
