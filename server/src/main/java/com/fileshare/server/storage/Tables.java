package com.fileshare.server.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** Reads a CSV table and checks its shape. */
final class Tables {

    private Tables() {
    }

    static List<List<String>> read(Path file, List<String> header) throws IOException {
        List<List<String>> rows = CsvCodec.readTable(file);
        if (!rows.isEmpty() && header.equals(rows.get(0))) {
            rows = rows.subList(1, rows.size());
        }
        for (List<String> row : rows) {
            if (row.size() != header.size()) {
                throw new IOException("Corrupted table " + file.getFileName() + ": expected "
                        + header.size() + " columns, got " + row.size());
            }
        }
        return rows;
    }
}
