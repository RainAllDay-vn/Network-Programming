package com.fileshare.server.storage;

/**
 * Immutable directory/file metadata entry persisted in {@code entries.csv}.
 */
public record FileEntryRecord(
        long groupId,
        String relativePath,
        boolean isDir,
        long size,
        String sha256,
        String author,
        long modifiedAt) {
}
