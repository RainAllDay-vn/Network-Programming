package com.fileshare.server.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Append-only audit trail ({@code <storageDir>/logs/activity.log}), one tab-separated line per
 * action: time, connection, user, action, result, details.
 */
public final class ActivityLog {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final int MAX_DETAIL = 1000;

    private final Path file;

    public ActivityLog(Path storageRoot) throws IOException {
        Path dir = storageRoot.resolve("logs");
        Files.createDirectories(dir);
        this.file = dir.resolve("activity.log");
    }

    public Path file() {
        return file;
    }

    /** Never fails the caller: a logging problem is reported on stderr only. */
    public synchronized void record(String connId, String user, String action, String result, String details) {
        String line = String.join("\t",
                LocalDateTime.now().format(TIME),
                clean(connId),
                user == null ? "guest" : clean(user),
                clean(action),
                clean(result),
                clean(details)) + "\n";
        try {
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            System.err.println("[SERVER ERROR] Cannot write activity log: " + e.getMessage());
        }
    }

    public synchronized List<String> tail(int count) throws IOException {
        if (!Files.exists(file)) {
            return List.of();
        }
        Deque<String> last = new ArrayDeque<>(count);
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            lines.forEach(line -> {
                if (last.size() == count) {
                    last.removeFirst();
                }
                last.addLast(line);
            });
        }
        return new ArrayList<>(last);
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        String flat = value.replaceAll("[\\p{Cntrl}]", " ");
        return flat.length() > MAX_DETAIL ? flat.substring(0, MAX_DETAIL) + "..." : flat;
    }
}
