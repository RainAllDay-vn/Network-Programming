package com.fileshare.server.storage;

/**
 * Immutable group join request record persisted in {@code join_requests.csv}.
 */
public record JoinRequestRecord(
        long joinRequestId,
        long groupId,
        long userId,
        String message,
        JoinRequestStatus status,
        long createdAt,
        Long reviewedAt,
        Long reviewedByUserId) {
}
