package com.fileshare.server.net;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Mandatory wire-level tracer for all outgoing (TX) and incoming (RX) bytes.
 *
 * <p>Every sender logs the exact byte array before writing it to the socket. Every receiver logs
 * the bytes as read, before any validation, so rejected data is printed too. Nothing is truncated:
 * each entry carries the whole message in hex, and JSON frames also show the payload bytes
 * unchanged (written as raw bytes, independent of the console charset).
 */
public final class WireLogger {

    public static final Object CONSOLE_LOCK = new Object();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private static volatile Consumer<String> sink = null;

    private WireLogger() {
    }

    /**
     * Replaces the log output sink (e.g., for TUI prompt coordination or testing).
     */
    public static void setSink(Consumer<String> customSink) {
        sink = Objects.requireNonNull(customSink, "customSink");
    }

    public static void resetSink() {
        sink = null;
    }

    /**
     * Logs one outgoing message; {@code wire} is the exact array about to be written.
     */
    public static void logTx(String peerLabel, byte[] wire) {
        emit(format("TX ->", peerLabel, wire));
    }

    /**
     * Logs received bytes: normally one whole frame, otherwise whatever arrived of a broken one.
     */
    public static void logRx(String peerLabel, byte[] wire) {
        emit(format("RX <-", peerLabel, wire));
    }

    public static void logClose(String peerLabel, String reason) {
        String peer = normalizePeer(peerLabel);
        String msg = "[" + LocalTime.now().format(TIME_FMT) + "] [WIRE CLOSE] [" + peer + "] reason=" + reason;
        emit(msg.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] format(String direction, String peerLabel, byte[] wire) {
        Objects.requireNonNull(wire, "wire");
        StringBuilder head = new StringBuilder(200);
        head.append('[').append(LocalTime.now().format(TIME_FMT)).append("] [").append(direction)
                .append("] [").append(normalizePeer(peerLabel)).append("] bytes=").append(wire.length);

        int jsonFrom = -1;
        boolean wholeFrame = wire.length >= LtvFrame.HEADER_BYTES
                && ByteBuffer.wrap(wire).getInt() == wire.length - 4;
        if (wholeFrame) {
            byte type = wire[4];
            head.append(" len=").append(wire.length - 4).append(" type=0x").append(String.format("%02X", type));
            if (type == LtvFrame.TYPE_JSON) {
                jsonFrom = LtvFrame.HEADER_BYTES;
                head.append(" json=");
            } else if (type == LtvFrame.TYPE_BINARY_CHUNK
                    && wire.length >= LtvFrame.HEADER_BYTES + LtvFrame.BINARY_SUBHEADER_BYTES) {
                ByteBuffer b = ByteBuffer.wrap(wire, LtvFrame.HEADER_BYTES, LtvFrame.BINARY_SUBHEADER_BYTES);
                head.append(" uuid=").append(new java.util.UUID(b.getLong(), b.getLong()))
                        .append(" offset=").append(b.getLong())
                        .append(" chunkLen=").append(b.getInt());
            }
        } else {
            head.append(" (incomplete or invalid frame)");
        }

        ByteArrayOutputStream entry = new ByteArrayOutputStream(wire.length * 3 + 256);
        entry.writeBytes(head.toString().getBytes(StandardCharsets.UTF_8));
        if (jsonFrom >= 0) {
            entry.write(wire, jsonFrom, wire.length - jsonFrom);
        }
        entry.writeBytes(("\n    hex=" + HexFormat.of().formatHex(wire)).getBytes(StandardCharsets.US_ASCII));
        return entry.toByteArray();
    }

    private static String normalizePeer(String peerLabel) {
        return (peerLabel == null || peerLabel.isBlank()) ? "unknown" : peerLabel;
    }

    private static void emit(byte[] entry) {
        Consumer<String> custom = sink;
        if (custom != null) {
            custom.accept(new String(entry, StandardCharsets.UTF_8));
            return;
        }
        synchronized (CONSOLE_LOCK) {
            System.out.write(entry, 0, entry.length);
            System.out.println();
            System.out.flush();
        }
    }
}
