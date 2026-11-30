package com.fileshare.server.storage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Pure-Java RFC-4180 CSV parser, formatter, and atomic file table writer.
 */
public final class CsvCodec {

    private CsvCodec() {
    }

    public static String formatRow(List<String> fields) {
        Objects.requireNonNull(fields, "fields");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(escapeField(fields.get(i)));
        }
        return sb.toString();
    }

    public static String escapeField(String value) {
        if (value == null) {
            return "";
        }
        boolean needsQuotes = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ',' || c == '"' || c == '\n' || c == '\r') {
                needsQuotes = true;
                break;
            }
        }
        if (!needsQuotes) {
            return value;
        }
        StringBuilder sb = new StringBuilder(value.length() + 4);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                sb.append("\"\"");
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /**
     * Parses all CSV rows from UTF-8 content, handling quoted commas, escaped quotes, and embedded newlines.
     */
    public static List<List<String>> parse(String content) {
        List<List<String>> rows = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return rows;
        }

        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean fieldHasContent = false;

        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
                continue;
            }

            if (c == '"' && !fieldHasContent) {
                inQuotes = true;
                fieldHasContent = true;
            } else if (c == ',') {
                currentRow.add(field.toString());
                field.setLength(0);
                fieldHasContent = false;
            } else if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < content.length() && content.charAt(i + 1) == '\n') {
                    i++;
                }
                if (!currentRow.isEmpty() || fieldHasContent || field.length() > 0) {
                    currentRow.add(field.toString());
                    rows.add(currentRow);
                    currentRow = new ArrayList<>();
                    field.setLength(0);
                    fieldHasContent = false;
                }
            } else {
                field.append(c);
                fieldHasContent = true;
            }
        }

        if (inQuotes) {
            throw new IllegalArgumentException("Unterminated quoted field in CSV content");
        }
        if (!currentRow.isEmpty() || fieldHasContent || field.length() > 0) {
            currentRow.add(field.toString());
            rows.add(currentRow);
        }
        return rows;
    }

    public static List<List<String>> readTable(Path csvPath) throws IOException {
        Objects.requireNonNull(csvPath, "csvPath");
        if (!Files.exists(csvPath)) {
            return List.of();
        }
        String content = Files.readString(csvPath, StandardCharsets.UTF_8);
        return parse(content);
    }

    /**
     * Writes header and rows to a sibling {@code .tmp} file and atomically replaces {@code csvPath}.
     */
    public static void writeTableAtomically(Path csvPath, List<String> header, List<List<String>> rows)
            throws IOException {
        Objects.requireNonNull(csvPath, "csvPath");
        Objects.requireNonNull(header, "header");
        Objects.requireNonNull(rows, "rows");

        Path parent = csvPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        StringBuilder out = new StringBuilder();
        out.append(formatRow(header)).append('\n');
        for (List<String> row : rows) {
            out.append(formatRow(row)).append('\n');
        }

        Path tmpPath = csvPath.resolveSibling(csvPath.getFileName().toString() + ".tmp");
        Files.writeString(tmpPath, out.toString(), StandardCharsets.UTF_8);

        try {
            Files.move(tmpPath, csvPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmpPath, csvPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
