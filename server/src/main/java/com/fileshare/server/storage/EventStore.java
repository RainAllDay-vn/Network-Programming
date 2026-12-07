package com.fileshare.server.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

/**
 * Atomic CSV-backed ring-buffer repository for targeted user events
 * ({@code <storageDir>/db/events.csv}) supporting cursor-based {@code EVENT_SYNC}.
 */
public final class EventStore {

    public static final int DEFAULT_MAX_ENTRIES = 1_000;

    private static final List<String> HEADER = List.of(
            "eventId", "targetUserId", "eventName", "payloadJson", "createdAt");

    private final Path eventsCsvPath;
    private final int maxEntries;
    private final Object lock = new Object();
    private final Deque<EventRecord> events = new ArrayDeque<>();
    private long nextEventId = 1L;

    public EventStore(Path storageRoot) throws IOException {
        this(storageRoot, DEFAULT_MAX_ENTRIES);
    }

    public EventStore(Path storageRoot, int maxEntries) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive: " + maxEntries);
        }
        this.maxEntries = maxEntries;
        Path dbDir = storageRoot.resolve("db");
        Files.createDirectories(dbDir);
        this.eventsCsvPath = dbDir.resolve("events.csv");
        loadFromDisk();
    }

    /**
     * Records a targeted event for {@code targetUserId}, pruning oldest entries beyond {@code maxEntries},
     * and persists the ring buffer atomically.
     */
    public EventRecord recordEvent(long targetUserId, String eventName, String payloadJson) {
        if (eventName == null || eventName.isBlank()) {
            throw new IllegalArgumentException("eventName must not be blank");
        }
        String safePayload = payloadJson == null ? "{}" : payloadJson;

        synchronized (lock) {
            long assignedId = nextEventId++;
            EventRecord record = new EventRecord(
                    assignedId,
                    targetUserId,
                    eventName.trim(),
                    safePayload,
                    System.currentTimeMillis());

            List<EventRecord> evicted = new ArrayList<>();
            events.addLast(record);
            while (events.size() > maxEntries) {
                evicted.add(events.removeFirst());
            }

            try {
                persistLocked();
            } catch (IOException e) {
                events.removeLast();
                for (int i = evicted.size() - 1; i >= 0; i--) {
                    events.addFirst(evicted.get(i));
                }
                nextEventId--;
                throw new UncheckedIOException("Failed to persist events.csv: " + e.getMessage(), e);
            }
            return record;
        }
    }

    /**
     * Returns up to {@code limit} oldest-first events for {@code userId} with {@code eventId > afterEventId}.
     */
    public SyncResult syncEvents(long userId, long afterEventId, int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive: " + limit);
        }

        synchronized (lock) {
            List<EventRecord> page = new ArrayList<>(Math.min(limit, events.size()));
            boolean hasMore = false;
            for (EventRecord record : events) {
                if (record.targetUserId() == userId && record.eventId() > afterEventId) {
                    if (page.size() < limit) {
                        page.add(record);
                    } else {
                        hasMore = true;
                        break;
                    }
                }
            }
            long latestEventId = page.isEmpty() ? afterEventId : page.get(page.size() - 1).eventId();
            return new SyncResult(List.copyOf(page), latestEventId, hasMore);
        }
    }

    public int size() {
        synchronized (lock) {
            return events.size();
        }
    }

    public long nextEventId() {
        synchronized (lock) {
            return nextEventId;
        }
    }

    public Path csvPath() {
        return eventsCsvPath;
    }

    private void loadFromDisk() throws IOException {
        List<List<String>> rows = CsvCodec.readTable(eventsCsvPath);
        if (rows.isEmpty()) {
            return;
        }
        int startIdx = HEADER.equals(rows.get(0)) ? 1 : 0;

        synchronized (lock) {
            List<EventRecord> loaded = new ArrayList<>(Math.max(0, rows.size() - startIdx));
            long maxId = 0L;
            for (int i = startIdx; i < rows.size(); i++) {
                List<String> row = rows.get(i);
                if (row.size() != HEADER.size()) {
                    throw new IOException(
                            "Corrupted events.csv row " + (i + 1) + ": expected "
                                    + HEADER.size() + " columns, got " + row.size());
                }
                long eventId = Long.parseLong(row.get(0));
                long targetUserId = Long.parseLong(row.get(1));
                String eventName = row.get(2);
                String payloadJson = row.get(3);
                long createdAt = Long.parseLong(row.get(4));

                loaded.add(new EventRecord(eventId, targetUserId, eventName, payloadJson, createdAt));
                if (eventId > maxId) {
                    maxId = eventId;
                }
            }
            loaded.sort(Comparator.comparingLong(EventRecord::eventId));
            int keepFrom = Math.max(0, loaded.size() - maxEntries);
            events.clear();
            for (int i = keepFrom; i < loaded.size(); i++) {
                events.addLast(loaded.get(i));
            }
            nextEventId = maxId + 1L;
        }
    }

    private void persistLocked() throws IOException {
        List<List<String>> rows = new ArrayList<>(events.size());
        for (EventRecord e : events) {
            rows.add(List.of(
                    Long.toString(e.eventId()),
                    Long.toString(e.targetUserId()),
                    e.eventName(),
                    e.payloadJson(),
                    Long.toString(e.createdAt())));
        }
        CsvCodec.writeTableAtomically(eventsCsvPath, HEADER, rows);
    }

    public record SyncResult(
            List<EventRecord> events,
            long latestEventId,
            boolean hasMore) {
    }
}
