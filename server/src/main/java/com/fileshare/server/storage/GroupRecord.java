package com.fileshare.server.storage;

/**
 * Immutable group metadata record persisted in {@code groups.csv}.
 */
public record GroupRecord(
        long groupId,
        String groupName,
        String description,
        long adminUserId,
        long createdAt) {
}
