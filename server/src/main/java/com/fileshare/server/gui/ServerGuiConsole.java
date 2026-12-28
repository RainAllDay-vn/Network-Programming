package com.fileshare.server.gui;

import com.fileshare.server.net.WireLogger;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * GUI-side mirror of the terminal wire log.
 *
 * <p>Installs itself as a {@link WireLogger} sink that still delegates every line to the
 * previously installed sink (so terminal logging is untouched), buffers the last
 * {@code maxLines} lines for the Swing console tab, and redacts credential field values
 * from the mirrored copy so passwords never appear in the GUI log.
 */
public final class ServerGuiConsole implements AutoCloseable {

    private static final Pattern CREDENTIAL_FIELD = Pattern.compile(
            "(?i)(\"(?:[^\"\\\\]|\\\\.)*password\"\\s*:\\s*\")(?:[^\"\\\\]|\\\\.)*(\")");
    private static final String REDACTED = "$1***$2";

    private final int maxLines;
    private final Deque<String> buffer = new ArrayDeque<>();
    private final Consumer<String> previousSink;
    private final Consumer<String> chainedSink;

    public ServerGuiConsole(int maxLines) {
        if (maxLines <= 0) {
            throw new IllegalArgumentException("maxLines must be positive: " + maxLines);
        }
        this.maxLines = maxLines;
        this.previousSink = WireLogger.currentSink();
        this.chainedSink = line -> {
            previousSink.accept(line);
            synchronized (buffer) {
                buffer.addLast(redactCredentials(line));
                while (buffer.size() > maxLines) {
                    buffer.removeFirst();
                }
            }
        };
        WireLogger.setSink(chainedSink);
    }

    /**
     * Returns and clears the wire lines buffered since the last drain, oldest first.
     */
    public List<String> drain() {
        synchronized (buffer) {
            List<String> drained = new ArrayList<>(buffer);
            buffer.clear();
            return drained;
        }
    }

    @Override
    public void close() {
        if (WireLogger.currentSink() == chainedSink) {
            WireLogger.setSink(previousSink);
        }
    }

    /**
     * Masks the value of any JSON field whose name contains "password" (any case),
     * so wire traces of AUTH_LOGIN / AUTH_REGISTER / AUTH_CHANGE_PASSWORD never
     * expose credentials.
     */
    public static String redactCredentials(String line) {
        if (line == null || line.isEmpty()) {
            return line;
        }
        return CREDENTIAL_FIELD.matcher(line).replaceAll(REDACTED);
    }
}
