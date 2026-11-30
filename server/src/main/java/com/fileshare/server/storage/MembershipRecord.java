package com.fileshare.server.storage;

/**
 * Immutable group membership record persisted in {@code memberships.csv}.
 */
public record MembershipRecord(
        long groupId,
        long userId,
        GroupRole role,
        long joinedAt) {
}
