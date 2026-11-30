package com.fileshare.server.storage;

/**
 * Immutable account record persisted in {@code users.csv}.
 */
public record UserRecord(
        long userId,
        String username,
        String fullName,
        String saltHex,
        String passwordHashHex,
        long createdAt) {
}
