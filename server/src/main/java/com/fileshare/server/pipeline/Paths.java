package com.fileshare.server.pipeline;

import com.fileshare.server.storage.Entry;
import com.fileshare.server.storage.FileStore;
import com.fileshare.server.storage.GroupPath;

import java.io.IOException;
import java.io.UncheckedIOException;

/** Path checks and error mapping shared by the file and transfer commands. */
final class Paths {

    private final FileStore store;

    Paths(FileStore store) {
        this.store = store;
    }

    /** A path field: wrong type is {@code BAD_REQUEST}, a malformed path {@code INVALID_PATH}. */
    GroupPath read(Payload payload, String field) throws ApiException {
        return GroupPath.parse(payload.text(field, 1, 4096))
                .orElseThrow(() -> invalid());
    }

    /** Like {@link #read} but the group root is not allowed. */
    GroupPath readItem(Payload payload, String field) throws ApiException {
        GroupPath path = read(payload, field);
        if (path.isRoot()) {
            throw invalid();
        }
        return path;
    }

    /** A single new file or folder name. */
    static String name(Payload payload, String field) throws ApiException {
        String name = payload.text(field, 1, 255);
        if (!GroupPath.validName(name)) {
            throw new ApiException("BAD_REQUEST", "Field '" + field + "' is missing or invalid.");
        }
        return GroupPath.normalize(name);
    }

    static ApiException invalid() {
        return new ApiException("INVALID_PATH", "Path is not allowed.");
    }

    Entry existing(long groupId, GroupPath path) throws ApiException {
        return store.find(groupId, path)
                .orElseThrow(() -> new ApiException("NOT_FOUND", "Path does not exist."));
    }

    Entry folder(long groupId, GroupPath path) throws ApiException {
        Entry entry = existing(groupId, path);
        if (!entry.directory()) {
            throw new ApiException("NOT_A_DIRECTORY", "Path is not a folder.");
        }
        return entry;
    }

    Entry file(long groupId, GroupPath path) throws ApiException {
        Entry entry = existing(groupId, path);
        if (entry.directory()) {
            throw new ApiException("NOT_A_FILE", "Path is not a file.");
        }
        return entry;
    }

    /** The folder that will receive a new item; it must exist. */
    Entry destinationFolder(long groupId, GroupPath target) throws ApiException {
        return store.find(groupId, target.parent())
                .filter(Entry::directory)
                .orElseThrow(() -> new ApiException("NOT_FOUND", "Destination folder does not exist."));
    }

    /** Rejects a name already used in the folder, optionally ignoring the item being renamed. */
    void requireFree(Entry folder, String name, Entry ignored) throws ApiException {
        Entry other = store.childIgnoringCase(folder, name).orElse(null);
        boolean self = other != null && ignored != null && other.fileId() == ignored.fileId()
                && !other.name().equals(name);
        if (other != null && !self) {
            throw new ApiException("ALREADY_EXISTS", "An item with this name already exists.");
        }
    }

    void requireSpace(long bytes) throws ApiException {
        try {
            if (store.usableSpace() < bytes) {
                throw storageFull();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static ApiException storageFull() {
        return new ApiException("STORAGE_FULL", "Server storage is full.");
    }

    static boolean isDiskFull(IOException e) {
        return String.valueOf(e.getMessage()).contains("No space left");
    }
}
