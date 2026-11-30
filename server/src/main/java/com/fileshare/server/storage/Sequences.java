package com.fileshare.server.storage;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent id counters ({@code sequences.csv}). An id is never handed out twice, even after
 * the record that used it is deleted or the server restarts.
 */
public final class Sequences {

    private static final List<String> HEADER = List.of("name", "last");

    private final Path file;
    private final Map<String, Long> last = new HashMap<>();

    public Sequences(Path storageRoot) throws IOException {
        this.file = storageRoot.resolve("db").resolve("sequences.csv");
        for (List<String> row : Tables.read(file, HEADER)) {
            last.put(row.get(0), Long.parseLong(row.get(1)));
        }
    }

    public synchronized long next(String name) throws IOException {
        long value = last.getOrDefault(name, 0L) + 1;
        Long previous = last.put(name, value);
        try {
            List<List<String>> rows = new ArrayList<>();
            last.forEach((key, id) -> rows.add(List.of(key, Long.toString(id))));
            CsvCodec.writeTableAtomically(file, HEADER, rows);
        } catch (IOException e) {
            if (previous == null) {
                last.remove(name);
            } else {
                last.put(name, previous);
            }
            throw e;
        }
        return value;
    }
}
