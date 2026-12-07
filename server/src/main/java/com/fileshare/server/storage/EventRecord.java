package com.fileshare.server.storage;

/**
 * Immutable targeted notification record persisted in {@code events.csv}.
 */
public record EventRecord(
        long eventId,
        long targetUserId,
        String eventName,
        String payloadJson,
        long createdAt) {
}
