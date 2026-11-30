package com.fileshare.server.storage;

/** Links a user to a group, persisted in {@code memberships.csv}. */
public record Membership(long groupId, long userId, Role role, long joinedAt) {
}
