package com.fileshare.server.storage;

/**
 * Metadata of a file or folder, persisted in {@code files.csv}. {@code parentId} 0 is the group
 * root. The content of a published file never changes and a {@code fileId} is never reused, so
 * equal ids mean equal bytes.
 */
public record Entry(
        long fileId,
        long groupId,
        long parentId,
        String name,
        boolean directory,
        long size,
        String sha256,
        long authorId,
        long modified) {

    /** The group root, which has no record of its own. */
    static Entry root(long groupId) {
        return new Entry(0, groupId, 0, "", true, 0, "", 0, 0);
    }

    Entry at(long newParentId, String newName) {
        return new Entry(fileId, groupId, newParentId, newName, directory, size, sha256, authorId,
                System.currentTimeMillis());
    }
}
