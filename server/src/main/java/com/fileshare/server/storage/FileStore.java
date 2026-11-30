package com.fileshare.server.storage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Group folders on disk ({@code groups/<groupId>/...}) plus their metadata.
 *
 * <p>The caller holds the group lock for the whole operation; this class only keeps its own maps
 * consistent across groups. Content is prepared under {@code .tmp} and published with an atomic
 * rename. A failed metadata write undoes the rename.
 */
public final class FileStore {

    private static final List<String> HEADER = List.of(
            "fileId", "groupId", "parentId", "name", "isDir", "size", "sha256", "authorId", "modified");

    private record Folder(long groupId, long parentId) {
    }

    private final Path table;
    private final Path groupsDir;
    private final Path tmpDir;
    private final Path orphanDir;
    private final Sequences ids;
    private final Map<Long, Entry> entries = new TreeMap<>();
    private final Map<Folder, Map<String, Long>> children = new HashMap<>();

    public FileStore(Path storageRoot, Sequences ids) throws IOException {
        this.table = storageRoot.resolve("db").resolve("files.csv");
        this.groupsDir = storageRoot.resolve("groups");
        this.tmpDir = storageRoot.resolve(".tmp");
        this.orphanDir = storageRoot.resolve(".orphans");
        this.ids = ids;
        Files.createDirectories(groupsDir);
        load();
        recover();
    }

    // ---- queries

    public synchronized Optional<Entry> find(long groupId, GroupPath path) {
        Entry current = Entry.root(groupId);
        for (String name : path.names()) {
            if (!current.directory()) {
                return Optional.empty();
            }
            Entry next = childIgnoringCase(current, name).orElse(null);
            if (next == null || !next.name().equals(name)) {
                return Optional.empty();
            }
            current = next;
        }
        return Optional.of(current);
    }

    /** The item that would collide with {@code name} inside {@code folder}. */
    public synchronized Optional<Entry> childIgnoringCase(Entry folder, String name) {
        Map<String, Long> names = children.get(new Folder(folder.groupId(), folder.fileId()));
        Long id = names == null ? null : names.get(GroupPath.fold(name));
        return Optional.ofNullable(id).map(entries::get);
    }

    /** Folder content, folders first and then by name. */
    public synchronized List<Entry> list(Entry folder) {
        Map<String, Long> names = children.getOrDefault(
                new Folder(folder.groupId(), folder.fileId()), Collections.emptyMap());
        return names.values().stream()
                .map(entries::get)
                .sorted(Comparator.comparing((Entry e) -> !e.directory()).thenComparing(e -> GroupPath.fold(e.name())))
                .toList();
    }

    /** The item and everything below it, parents before children. */
    public synchronized List<Entry> subtree(Entry top) {
        List<Entry> found = new ArrayList<>();
        Deque<Entry> queue = new ArrayDeque<>();
        queue.add(top);
        while (!queue.isEmpty()) {
            Entry next = queue.removeFirst();
            found.add(next);
            if (next.directory()) {
                queue.addAll(list(next));
            }
        }
        return found;
    }

    public Path diskPath(long groupId, GroupPath path) {
        Path result = groupsDir.resolve(Long.toString(groupId));
        for (String name : path.names()) {
            result = result.resolve(name);
        }
        return result;
    }

    /** A fresh private location for content that is not published yet. */
    public Path newTemporary(String prefix) throws IOException {
        Files.createDirectories(tmpDir);
        return tmpDir.resolve(prefix + "-" + UUID.randomUUID() + ".tmp");
    }

    public long usableSpace() throws IOException {
        return Files.getFileStore(groupsDir).getUsableSpace();
    }

    // ---- changes

    public Entry createFolder(Entry parent, GroupPath path, long authorId) throws IOException {
        Path disk = diskPath(parent.groupId(), path);
        Files.createDirectories(disk.getParent());
        Files.createDirectory(disk);
        Entry entry = new Entry(ids.next("file"), parent.groupId(), parent.fileId(), path.name(), true, 0, "",
                authorId, System.currentTimeMillis());
        commit(() -> put(entry), () -> Files.delete(disk));
        return entry;
    }

    /** Moves a verified staging file into place and records it. */
    public Entry publish(Entry parent, GroupPath path, Path staged, long size, String sha256, long authorId)
            throws IOException {
        Path disk = diskPath(parent.groupId(), path);
        Files.createDirectories(disk.getParent());
        Entry entry = new Entry(ids.next("file"), parent.groupId(), parent.fileId(), path.name(), false, size,
                sha256, authorId, System.currentTimeMillis());
        Files.move(staged, disk, StandardCopyOption.ATOMIC_MOVE);
        commit(() -> put(entry), () -> Files.delete(disk));
        return entry;
    }

    /** Renames or moves within one group. */
    public Entry relocate(Entry entry, GroupPath from, Entry newParent, GroupPath to) throws IOException {
        Path source = diskPath(entry.groupId(), from);
        Path target = diskPath(entry.groupId(), to);
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        Entry moved = entry.at(newParent.fileId(), to.name());
        commit(() -> {
            drop(entry);
            put(moved);
        }, () -> Files.move(target, source, StandardCopyOption.ATOMIC_MOVE));
        return moved;
    }

    /** Removes the item and its content; returns how many items disappeared. */
    public int delete(Entry entry, GroupPath path) throws IOException {
        List<Entry> doomed = subtree(entry);
        Path disk = diskPath(entry.groupId(), path);
        Path trash = newTemporary("deleted");
        Files.move(disk, trash, StandardCopyOption.ATOMIC_MOVE);
        commit(() -> {
            for (int i = doomed.size() - 1; i >= 0; i--) {
                drop(doomed.get(i));
            }
        }, () -> Files.move(trash, disk, StandardCopyOption.ATOMIC_MOVE));
        deleteTree(trash);
        return doomed.size();
    }

    /** Copies a file or folder; the copies get new ids. The first element is the new top item. */
    public List<Entry> copy(Entry source, GroupPath from, Entry newParent, GroupPath to, long authorId)
            throws IOException {
        List<Entry> originals = subtree(source);
        Path staged = newTemporary("copy");
        Path target = diskPath(source.groupId(), to);
        try {
            copyTree(diskPath(source.groupId(), from), staged);
            Map<Long, Long> newIds = new HashMap<>();
            List<Entry> copies = new ArrayList<>(originals.size());
            long now = System.currentTimeMillis();
            for (Entry original : originals) {
                long id = ids.next("file");
                newIds.put(original.fileId(), id);
                boolean top = copies.isEmpty();
                copies.add(new Entry(id, original.groupId(),
                        top ? newParent.fileId() : newIds.get(original.parentId()),
                        top ? to.name() : original.name(),
                        original.directory(), original.size(), original.sha256(), authorId, now));
            }
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
            commit(() -> copies.forEach(this::put), () -> deleteTree(target));
            return copies;
        } finally {
            deleteTree(staged);
        }
    }

    // ---- persistence

    private interface Undo {
        void run() throws IOException;
    }

    private synchronized void commit(Runnable change, Undo undo) throws IOException {
        change.run();
        try {
            save();
        } catch (IOException e) {
            try {
                undo.run();
                load();
            } catch (IOException recovery) {
                e.addSuppressed(recovery);
            }
            throw e;
        }
    }

    private void put(Entry entry) {
        entries.put(entry.fileId(), entry);
        children.computeIfAbsent(new Folder(entry.groupId(), entry.parentId()), key -> new HashMap<>())
                .put(GroupPath.fold(entry.name()), entry.fileId());
    }

    private void drop(Entry entry) {
        entries.remove(entry.fileId());
        Folder folder = new Folder(entry.groupId(), entry.parentId());
        Map<String, Long> names = children.get(folder);
        if (names != null) {
            names.remove(GroupPath.fold(entry.name()), entry.fileId());
            if (names.isEmpty()) {
                children.remove(folder);
            }
        }
    }

    private synchronized void load() throws IOException {
        entries.clear();
        children.clear();
        for (List<String> r : Tables.read(table, HEADER)) {
            put(new Entry(Long.parseLong(r.get(0)), Long.parseLong(r.get(1)), Long.parseLong(r.get(2)), r.get(3),
                    Boolean.parseBoolean(r.get(4)), Long.parseLong(r.get(5)), r.get(6), Long.parseLong(r.get(7)),
                    Long.parseLong(r.get(8))));
        }
    }

    private void save() throws IOException {
        CsvCodec.writeTableAtomically(table, HEADER, entries.values().stream()
                .map(e -> List.of(Long.toString(e.fileId()), Long.toString(e.groupId()), Long.toString(e.parentId()),
                        e.name(), Boolean.toString(e.directory()), Long.toString(e.size()), e.sha256(),
                        Long.toString(e.authorId()), Long.toString(e.modified())))
                .toList());
    }

    // ---- startup recovery

    /**
     * Discards unfinished transfers, forgets records whose content is gone, and sets aside content
     * that was never recorded (for example a crash between rename and metadata write).
     */
    private synchronized void recover() throws IOException {
        deleteTree(tmpDir);
        List<Entry> confirmed = new ArrayList<>();
        try (var folders = Files.list(groupsDir)) {
            for (Path folder : folders.filter(Files::isDirectory).toList()) {
                String id = folder.getFileName().toString();
                if (id.matches("\\d+")) {
                    scan(folder, Entry.root(Long.parseLong(id)), confirmed);
                }
            }
        }
        if (confirmed.size() != entries.size()) {
            entries.clear();
            children.clear();
            confirmed.forEach(this::put);
            save();
        }
    }

    private void scan(Path directory, Entry folder, List<Entry> confirmed) throws IOException {
        List<Path> items;
        try (var stream = Files.list(directory)) {
            items = stream.toList();
        }
        for (Path item : items) {
            String name = GroupPath.normalize(item.getFileName().toString());
            Entry entry = childIgnoringCase(folder, name).filter(e -> e.name().equals(name)).orElse(null);
            boolean isDirectory = Files.isDirectory(item, LinkOption.NOFOLLOW_LINKS);
            if (entry == null || entry.directory() != isDirectory) {
                Files.createDirectories(orphanDir);
                Files.move(item, orphanDir.resolve(UUID.randomUUID() + "-" + folder.groupId()));
                continue;
            }
            confirmed.add(entry);
            if (isDirectory) {
                scan(item, entry, confirmed);
            }
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectory(target.resolve(source.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, source.equals(file) ? target : target.resolve(source.relativize(file)));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Best-effort recursive delete; a leftover is removed at the next startup. */
    private static void deleteTree(Path top) {
        if (!Files.exists(top, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var walk = Files.walk(top)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            System.err.println("[SERVER ERROR] Cannot remove " + top + ": " + e.getMessage());
        }
    }
}
