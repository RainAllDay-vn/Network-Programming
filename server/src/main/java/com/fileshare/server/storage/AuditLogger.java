package com.fileshare.server.storage;

import com.fileshare.server.net.WireLogger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Append-only CSV activity log at {@code <storageRoot>/db/audit.csv}.
 *
 * <p>Every row records who did what, to what target, in which group, with what outcome.
 * Logging never throws: I/O failures are reported to stderr and swallowed so a broken
 * audit sink can never take down request handling.
 */
public final class AuditLogger {

    public static final String CSV_HEADER =
            "timestamp,actorUserId,actorUsername,action,target,groupId,outcome,errorCode,detail";

    /**
     * No-op instance for legacy constructors that predate activity logging.
     */
    public static final AuditLogger DISABLED = new AuditLogger(true);

    private final boolean disabled;
    private final Path auditFile;

    public AuditLogger(Path storageRoot) {
        this.auditFile = storageRoot == null ? null : auditFilePath(storageRoot);
        this.disabled = false;
        if (auditFile != null) {
            initFile();
        }
    }

    private AuditLogger(boolean disabled) {
        this.disabled = disabled;
        this.auditFile = null;
    }

    private static Path auditFilePath(Path storageRoot) {
        return storageRoot.resolve("db").resolve("audit.csv");
    }

    private void initFile() {
        try {
            if (auditFile.getParent() != null) {
                Files.createDirectories(auditFile.getParent());
            }
            if (!Files.exists(auditFile)) {
                Files.writeString(
                        auditFile,
                        CSV_HEADER + "\n",
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE);
            }
        } catch (IOException e) {
            warn("Failed to initialize audit log " + auditFile + ": " + e.getMessage());
        }
    }

    /**
     * Appends one audit row. Never throws.
     */
    public synchronized void record(
            long actorUserId,
            String actorUsername,
            String action,
            String target,
            long groupId,
            String outcome,
            String errorCode,
            String detail) {
        if (disabled) {
            return;
        }
        List<String> fields = List.of(
                Long.toString(System.currentTimeMillis()),
                Long.toString(actorUserId),
                normalize(actorUsername),
                normalize(action),
                normalize(target),
                Long.toString(groupId),
                normalize(outcome),
                normalize(errorCode),
                normalize(detail));
        try {
            Files.writeString(
                    auditFile,
                    CsvCodec.formatRow(fields) + "\n",
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException e) {
            warn("Failed to append audit log entry: " + e.getMessage());
        }
    }

    /**
     * Returns up to the last {@code limit} entries in chronological order.
     * Missing file, {@code limit <= 0}, and malformed rows yield fewer or zero entries, never an exception.
     */
    public static List<AuditEntry> readLast(Path storageRoot, int limit) {
        if (storageRoot == null || limit <= 0) {
            return List.of();
        }
        Path file = auditFilePath(storageRoot);
        if (!Files.exists(file)) {
            return List.of();
        }
        String content;
        try {
            content = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
        List<List<String>> rows;
        try {
            rows = CsvCodec.parse(content);
        } catch (IllegalArgumentException malformed) {
            return List.of();
        }
        List<AuditEntry> entries = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) { // row 0 is the header
            AuditEntry entry = parseEntry(rows.get(i));
            if (entry != null) {
                entries.add(entry);
            }
        }
        int from = Math.max(0, entries.size() - limit);
        return List.copyOf(entries.subList(from, entries.size()));
    }

    private static AuditEntry parseEntry(List<String> row) {
        if (row.size() < 9) {
            return null;
        }
        try {
            return new AuditEntry(
                    Long.parseLong(row.get(0)),
                    Long.parseLong(row.get(1)),
                    row.get(2),
                    row.get(3),
                    row.get(4),
                    Long.parseLong(row.get(5)),
                    row.get(6),
                    row.get(7),
                    row.get(8));
        } catch (NumberFormatException malformed) {
            return null;
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value;
    }

    private static void warn(String message) {
        synchronized (WireLogger.CONSOLE_LOCK) {
            System.err.println("[WARN] " + message);
        }
    }

    public record AuditEntry(
            long timestamp,
            long actorUserId,
            String actorUsername,
            String action,
            String target,
            long groupId,
            String outcome,
            String errorCode,
            String detail) {
    }
}
