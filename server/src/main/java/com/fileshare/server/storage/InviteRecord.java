package com.fileshare.server.storage;

/**
 * Immutable group invite record persisted in {@code invites.csv}.
 */
public record InviteRecord(
        long inviteId,
        long groupId,
        long inviteeUserId,
        String message,
        InviteStatus status,
        long createdAt,
        Long respondedAt,
        Long respondedByUserId) {
}
