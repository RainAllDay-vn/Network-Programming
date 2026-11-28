package com.fileshare.client.net;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProtocolException;
import java.util.Objects;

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
     * Encodes and flushes a single LTV frame onto the output stream.
     */
    public static void writeFrame(OutputStream out, LtvFrame frame) throws IOException {
        Objects.requireNonNull(out, "out");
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

        out.write(wireBytes);
        out.flush();
    }

    /**
     * Reads one complete LTV frame from the input stream.
     *
     * @return the decoded {@link LtvFrame}, or {@code null} on clean EOF before the first header byte.
     * @throws EOFException      if EOF occurs mid-frame.
     * @throws ProtocolException if length N is outside [1, 1_048_576] or frame type/layout is invalid.
     */
    public static LtvFrame readFrame(InputStream in) throws IOException {
        Objects.requireNonNull(in, "in");

        int b0 = in.read();
        if (b0 == -1) {
            return null; // Clean stream close between frames
        }

        byte[] remainingLen = new byte[3];
        readFully(in, remainingLen, 0, 3, "Truncated LTV 4-byte length header");

        int length = ((b0 & 0xFF) << 24)
                | ((remainingLen[0] & 0xFF) << 16)
                | ((remainingLen[1] & 0xFF) << 8)
                | (remainingLen[2] & 0xFF);

        LtvFrame.validateFrameLength(length);

        int typeInt = in.read();
        if (typeInt == -1) {
            throw new EOFException("Truncated LTV frame type byte");
        }
        byte type = (byte) typeInt;
        if (type != LtvFrame.TYPE_JSON && type != LtvFrame.TYPE_BINARY_CHUNK) {
            throw new ProtocolException(String.format("Unknown LTV frame type: 0x%02X", type));
        }

        byte[] payload = new byte[length - 1];
        if (payload.length > 0) {
            readFully(in, payload, 0, payload.length, "Truncated LTV payload");
        }

        return LtvFrame.fromWire(type, payload);
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len, String eofMessage) throws IOException {
        int totalRead = 0;
        while (totalRead < len) {
            int n = in.read(buf, off + totalRead, len - totalRead);
            if (n == -1) {
                throw new EOFException(eofMessage + " (expected " + len + " bytes, got " + totalRead + ")");
            }
            totalRead += n;
        }
    }
}
