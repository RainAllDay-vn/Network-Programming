package com.fileshare.server.net;

import com.fileshare.common.PayloadTracer;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Mandatory wire-level tracer for all outgoing (TX) and incoming (RX) LTV frames.
 *
 * <p>Every sender logs before flushing bytes to the socket and every receiver logs
 * immediately after decoding a frame. Exactly one line is emitted per frame: the payload
 * section is rendered by {@link PayloadTracer}'s shared formatters, so secrets are redacted,
 * control characters are escaped, and JSON display is bounded even in default logs. When
 * payload tracing is enabled (JVM property {@code fileshare.trace.payload} or
 * {@link PayloadTracer#configure}), the same single line additionally carries the configured
 * detail (e.g. complete chunk hex dumps). Sink failures never propagate to the transport.
 */
public final class WireLogger {

    public static final Object CONSOLE_LOCK = new Object();
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private static volatile Consumer<String> sink = WireLogger::defaultPrint;

    private WireLogger() {
    }

    /**
     * Replaces the log output sink (e.g., for TUI prompt coordination or testing).
     */
    public static void setSink(Consumer<String> customSink) {
        sink = Objects.requireNonNull(customSink, "customSink");
    }

    public static void resetSink() {
        sink = WireLogger::defaultPrint;
    }

    /**
     * Returns the currently active log sink.
     */
    public static Consumer<String> currentSink() {
        return sink;
    }

    public static void logTx(String peerLabel, LtvFrame frame) {
        Objects.requireNonNull(frame, "frame");
        emit(formatFrame("TX ->", peerLabel, frame));
    }

    public static void logRx(String peerLabel, LtvFrame frame) {
        Objects.requireNonNull(frame, "frame");
        emit(formatFrame("RX <-", peerLabel, frame));
    }

    public static void logClose(String peerLabel, String reason) {
        String peer = normalizePeer(peerLabel);
        String msg = "[" + LocalTime.now().format(TIME_FMT) + "] [WIRE CLOSE] [" + peer + "] reason=" + reason;
        emit(msg);
    }

    static String formatFrame(String direction, String peerLabel, LtvFrame frame) {
        String ts = LocalTime.now().format(TIME_FMT);
        String peer = normalizePeer(peerLabel);
        StringBuilder sb = new StringBuilder(160);
        sb.append('[').append(ts).append("] [").append(direction).append("] [").append(peer).append("] ")
                .append("len=").append(frame.length())
                .append(" type=0x").append(String.format("%02X", frame.type()))
                .append(' ').append(PayloadTracer.formatPayloadSection(
                        frame.type(), frame.rawPayload(), PayloadTracer.activeConfig()));
        return sb.toString();
    }

    private static String normalizePeer(String peerLabel) {
        return (peerLabel == null || peerLabel.isBlank()) ? "unknown" : peerLabel;
    }

    private static void emit(String line) {
        try {
            sink.accept(line);
        } catch (RuntimeException ignored) {
            // A broken log sink must never break the frame send/receive path.
        }
    }

    private static void defaultPrint(String line) {
        synchronized (CONSOLE_LOCK) {
            System.out.println(line);
            System.out.flush();
        }
    }
}
