package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.storage.Entry;
import com.fileshare.server.storage.FileStore;
import com.fileshare.server.storage.GroupPath;
import com.fileshare.server.storage.UserRecord;
import com.fileshare.server.storage.UserStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

/**
 * Folder and file operations. Members may read, create and copy; only the group admin may rename,
 * move or delete. Reads take the shared group lock, changes the exclusive one.
 */
final class FileCommands {

    private final FileStore store;
    private final UserStore users;
    private final Access access;
    private final Locks locks;
    private final Paths paths;
    private final Notifier notifier;

    FileCommands(FileStore store, UserStore users, Access access, Locks locks, Paths paths, Notifier notifier) {
        this.store = store;
        this.users = users;
        this.access = access;
        this.locks = locks;
        this.paths = paths;
        this.notifier = notifier;
    }

    void register(RequestRouter router) {
        router.add("DIR_LIST", this::list);
        router.add("DIR_CREATE", this::createFolder);
        router.add("FILE_INFO", this::info);
        router.add("DIR_RENAME", (s, p) -> rename(s, p, true));
        router.add("FILE_RENAME", (s, p) -> rename(s, p, false));
        router.add("DIR_DELETE", (s, p) -> delete(s, p, true));
        router.add("FILE_DELETE", (s, p) -> delete(s, p, false));
        router.add("DIR_COPY", (s, p) -> copy(s, p, true));
        router.add("FILE_COPY", (s, p) -> copy(s, p, false));
        router.add("DIR_MOVE", (s, p) -> move(s, p, true));
        router.add("FILE_MOVE", (s, p) -> move(s, p, false));
    }

    private ObjectNode list(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        Page page = Page.from(payload);
        access.member(groupId, session.userId());
        GroupPath path = paths.read(payload, "dirPath");
        try (GroupLockManager.Held ignored = locks.read(groupId)) {
            return page.render("entries", store.list(paths.folder(groupId, path)), e -> JsonCodec.newObject()
                    .put("fileId", e.fileId())
                    .put("name", e.name())
                    .put("isDir", e.directory())
                    .put("size", e.size())
                    .put("modified", e.modified())
                    .put("author", author(e)));
        }
    }

    private ObjectNode info(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        access.member(groupId, session.userId());
        GroupPath path = paths.read(payload, "filePath");
        try (GroupLockManager.Held ignored = locks.read(groupId)) {
            Entry file = paths.file(groupId, path);
            // The hash is not part of the metadata response: it is sent only once, after a transfer.
            return JsonCodec.newObject()
                    .put("fileId", file.fileId())
                    .put("name", file.name())
                    .put("size", file.size())
                    .put("author", author(file))
                    .put("modified", file.modified());
        }
    }

    private ObjectNode createFolder(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        String name = Paths.name(payload, "dirName");
        access.member(groupId, session.userId());
        GroupPath parentPath = paths.read(payload, "parentPath");
        GroupPath path = parentPath.child(name);
        if (GroupPath.tooLong(path.toString())) {
            throw Paths.invalid();
        }
        Entry created;
        try (GroupLockManager.Held ignored = locks.write(groupId)) {
            access.member(groupId, session.userId());
            Entry parent = paths.folder(groupId, parentPath);
            paths.requireFree(parent, name, null);
            created = store.createFolder(parent, path, session.userId());
        } catch (IOException e) {
            throw failure(e);
        }
        changed(session, groupId, "CREATED", null, path);
        return item(created, path);
    }

    private ObjectNode rename(ClientSession session, Payload payload, boolean directory) throws ApiException {
        long groupId = payload.id("groupId");
        String newName = Paths.name(payload, "newName");
        access.admin(groupId, session.userId());
        GroupPath from = paths.readItem(payload, directory ? "path" : "filePath");
        GroupPath to = from.parent().child(newName);
        requireShortEnough(to);
        Entry renamed;
        try (GroupLockManager.Held ignored = locks.write(groupId)) {
            access.admin(groupId, session.userId());
            Entry entry = typed(groupId, from, directory);
            Entry parent = paths.folder(groupId, from.parent());
            paths.requireFree(parent, newName, entry);
            requireDescendantsFit(entry, to);
            renamed = store.relocate(entry, from, parent, to);
        } catch (IOException e) {
            throw failure(e);
        }
        changed(session, groupId, "RENAMED", from, to);
        return item(renamed, to);
    }

    private ObjectNode delete(ClientSession session, Payload payload, boolean directory) throws ApiException {
        long groupId = payload.id("groupId");
        boolean recursive = !directory || payload.bool("recursive");
        access.admin(groupId, session.userId());
        GroupPath path = paths.readItem(payload, directory ? "path" : "filePath");
        int removed;
        try (GroupLockManager.Held ignored = locks.write(groupId)) {
            access.admin(groupId, session.userId());
            Entry entry = typed(groupId, path, directory);
            if (!recursive && !store.list(entry).isEmpty()) {
                throw new ApiException("DIR_NOT_EMPTY", "Folder is not empty.");
            }
            removed = store.delete(entry, path);
        } catch (IOException e) {
            throw failure(e);
        }
        changed(session, groupId, "DELETED", null, path);
        ObjectNode result = JsonCodec.newObject().put("deleted", true);
        if (directory) {
            result.put("removedItems", removed);
        }
        return result;
    }

    private ObjectNode copy(ClientSession session, Payload payload, boolean directory) throws ApiException {
        long groupId = payload.id("groupId");
        access.member(groupId, session.userId());
        GroupPath from = paths.readItem(payload, "sourcePath");
        GroupPath to = paths.readItem(payload, "destPath");
        List<Entry> copies;
        try (GroupLockManager.Held ignored = locks.write(groupId)) {
            access.member(groupId, session.userId());
            Entry source = typed(groupId, from, directory);
            Entry parent = checkTarget(source, from, to, null);
            paths.requireSpace(store.subtree(source).stream().mapToLong(Entry::size).sum());
            copies = store.copy(source, from, parent, to, session.userId());
        } catch (IOException e) {
            throw failure(e);
        }
        changed(session, groupId, "COPIED", from, to);
        ObjectNode result = item(copies.get(0), to);
        if (directory) {
            result.put("copiedItems", copies.size());
        }
        return result;
    }

    private ObjectNode move(ClientSession session, Payload payload, boolean directory) throws ApiException {
        long groupId = payload.id("groupId");
        access.admin(groupId, session.userId());
        GroupPath from = paths.readItem(payload, "sourcePath");
        GroupPath to = paths.readItem(payload, "destPath");
        Entry moved;
        try (GroupLockManager.Held ignored = locks.write(groupId)) {
            access.admin(groupId, session.userId());
            Entry source = typed(groupId, from, directory);
            Entry parent = checkTarget(source, from, to, source);
            moved = store.relocate(source, from, parent, to);
        } catch (IOException e) {
            throw failure(e);
        }
        changed(session, groupId, "MOVED", from, to);
        return item(moved, to);
    }

    /** Validates the destination of a copy or move and returns its parent folder. */
    private Entry checkTarget(Entry source, GroupPath from, GroupPath to, Entry moving) throws ApiException {
        if (source.directory() && to.isWithin(from)) {
            // Moving a folder to the same place with different letter case is only a rename.
            boolean caseChange = moving != null && !to.equals(from) && to.names().size() == from.names().size();
            if (!caseChange) {
                throw new ApiException("INVALID_DESTINATION", "Destination is inside the source.");
            }
        }
        Entry parent = paths.destinationFolder(source.groupId(), to);
        paths.requireFree(parent, to.name(), moving);
        requireDescendantsFit(source, to);
        return parent;
    }

    private static void requireShortEnough(GroupPath path) throws ApiException {
        if (GroupPath.tooLong(path.toString())) {
            throw Paths.invalid();
        }
    }

    private void requireDescendantsFit(Entry top, GroupPath newTop) throws ApiException {
        requireShortEnough(newTop);
        if (top.directory()) {
            for (Entry child : store.list(top)) {
                requireDescendantsFit(child, newTop.child(child.name()));
            }
        }
    }

    private Entry typed(long groupId, GroupPath path, boolean directory) throws ApiException {
        return directory ? paths.folder(groupId, path) : paths.file(groupId, path);
    }

    private static ApiException failure(IOException e) throws ApiException {
        if (Paths.isDiskFull(e)) {
            return Paths.storageFull();
        }
        throw new UncheckedIOException(e);
    }

    private static ObjectNode item(Entry entry, GroupPath path) {
        return JsonCodec.newObject().put("fileId", entry.fileId()).put("path", path.toString());
    }

    private void changed(ClientSession session, long groupId, String action, GroupPath from, GroupPath to) {
        ObjectNode event = JsonCodec.newObject().put("groupId", groupId).put("action", action);
        if (from != null) {
            event.put("oldPath", from.toString());
        }
        event.put("path", to.toString()).put("byUser", session.username());
        notifier.group(groupId, session, "GROUP_ITEM_CHANGED", event);
    }

    private String author(Entry entry) {
        return users.findById(entry.authorId()).map(UserRecord::username).orElse("?");
    }
}
