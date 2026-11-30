package com.fileshare.server.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Group-isolated directory/file storage and CSV-backed metadata repository
 * ({@code <storageDir>/db/entries.csv}).
 */
public final class FileMetadataStore {

    private static final List<String> HEADER = List.of(
            "groupId", "relativePath", "isDir", "size", "sha256", "author", "modifiedAt");
    private static final int MAX_NAME_LEN = 128;

    private final Path entriesCsvPath;
    private final GroupStore groupStore;
    private final Object lock = new Object();
    private final Map<Long, Map<String, FileEntryRecord>> entriesByGroup = new HashMap<>();

    public FileMetadataStore(Path storageRoot, GroupStore groupStore) throws IOException {
        Objects.requireNonNull(storageRoot, "storageRoot");
        this.groupStore = Objects.requireNonNull(groupStore, "groupStore");

        Path dbDir = storageRoot.resolve("db");
        Files.createDirectories(dbDir);
        this.entriesCsvPath = dbDir.resolve("entries.csv");
        loadFromDisk();
    }

    public List<DirectoryEntry> listDirectory(long groupId, String rawDirPath) throws FileStoreException {
        ResolvedPath resolved = resolveSafePath(groupId, rawDirPath);
        if (!Files.exists(resolved.diskPath())) {
            throw new FileStoreException("NOT_FOUND", "Directory not found: " + resolved.virtualPath());
        }
        if (!Files.isDirectory(resolved.diskPath())) {
            throw new FileStoreException("BAD_REQUEST", "Path is a file, not a directory: " + resolved.virtualPath());
        }

        List<DirectoryEntry> result = new ArrayList<>();
        try (Stream<Path> children = Files.list(resolved.diskPath())) {
            for (Path child : children.toList()) {
                String name = child.getFileName().toString();
                String childVirtual = childVirtualPath(resolved.virtualPath(), name);
                boolean isDir = Files.isDirectory(child);

                FileEntryRecord meta;
                synchronized (lock) {
                    meta = entriesByGroup
                            .getOrDefault(groupId, Map.of())
                            .get(childVirtual);
                }

                long size = isDir ? 0L : (meta != null ? meta.size() : Files.size(child));
                long modified = meta != null ? meta.modifiedAt() : Files.getLastModifiedTime(child).toMillis();
                String author = meta != null ? meta.author() : "unknown";
                result.add(new DirectoryEntry(name, isDir, size, modified, author));
            }
        } catch (IOException e) {
            throw new FileStoreException("INTERNAL_ERROR", "Failed to list directory: " + e.getMessage());
        }

        result.sort(Comparator
                .comparing((DirectoryEntry e) -> e.isDir() ? 0 : 1)
                .thenComparing(DirectoryEntry::name, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    public CreateDirResult createDirectory(long groupId, String rawParentPath, String rawDirName, String author)
            throws FileStoreException {
        String dirName = validateSegmentName(rawDirName, "dirName");
        ResolvedPath parent = resolveSafePath(groupId, rawParentPath);
        if (!Files.exists(parent.diskPath())) {
            throw new FileStoreException("NOT_FOUND", "Parent directory not found: " + parent.virtualPath());
        }
        if (!Files.isDirectory(parent.diskPath())) {
            throw new FileStoreException("BAD_REQUEST", "Parent path is not a directory: " + parent.virtualPath());
        }

        String childVirtual = childVirtualPath(parent.virtualPath(), dirName);
        ResolvedPath target = resolveSafePath(groupId, childVirtual);

        synchronized (lock) {
            if (Files.exists(target.diskPath())) {
                throw new FileStoreException("ALREADY_EXISTS", "Entry already exists: " + childVirtual);
            }
            try {
                Files.createDirectory(target.diskPath());
            } catch (IOException e) {
                throw new FileStoreException("INTERNAL_ERROR", "Failed to create directory: " + e.getMessage());
            }

            long now = System.currentTimeMillis();
            FileEntryRecord record = new FileEntryRecord(groupId, childVirtual, true, 0L, "", author, now);
            Map<String, FileEntryRecord> groupMap =
                    entriesByGroup.computeIfAbsent(groupId, id -> new HashMap<>());
            groupMap.put(childVirtual, record);

            try {
                persistLocked();
            } catch (IOException e) {
                groupMap.remove(childVirtual);
                try {
                    Files.deleteIfExists(target.diskPath());
                } catch (IOException ignored) {
                }
                throw new FileStoreException("INTERNAL_ERROR", "Failed to persist directory metadata: " + e.getMessage());
            }
            return new CreateDirResult(childVirtual, dirName, record);
        }
    }

    public FileEntryRecord getFileInfo(long groupId, String rawFilePath) throws FileStoreException {
        ResolvedPath resolved = resolveSafePath(groupId, rawFilePath);
        if ("/".equals(resolved.virtualPath())) {
            throw new FileStoreException("BAD_REQUEST", "Root '/' is a directory, not a file.");
        }
        if (!Files.exists(resolved.diskPath())) {
            throw new FileStoreException("NOT_FOUND", "File not found: " + resolved.virtualPath());
        }
        if (Files.isDirectory(resolved.diskPath())) {
            throw new FileStoreException("BAD_REQUEST", "Path is a directory, not a file: " + resolved.virtualPath());
        }

        synchronized (lock) {
            FileEntryRecord meta = entriesByGroup
                    .getOrDefault(groupId, Map.of())
                    .get(resolved.virtualPath());
            if (meta != null && !meta.isDir()) {
                return meta;
            }
        }

        try {
            long size = Files.size(resolved.diskPath());
            long modified = Files.getLastModifiedTime(resolved.diskPath()).toMillis();
            String sha256 = computeSha256Hex(resolved.diskPath());
            return new FileEntryRecord(groupId, resolved.virtualPath(), false, size, sha256, "unknown", modified);
        } catch (IOException e) {
            throw new FileStoreException("INTERNAL_ERROR", "Failed to inspect file: " + e.getMessage());
        }
    }

    /**
     * Records or updates metadata for an entry on disk (used when indexing/committing files).
     */
    public void putEntry(FileEntryRecord record) throws IOException {
        Objects.requireNonNull(record, "record");
        synchronized (lock) {
            Map<String, FileEntryRecord> groupMap =
                    entriesByGroup.computeIfAbsent(record.groupId(), id -> new HashMap<>());
            FileEntryRecord prev = groupMap.put(record.relativePath(), record);
            try {
                persistLocked();
            } catch (IOException e) {
                if (prev == null) {
                    groupMap.remove(record.relativePath());
                } else {
                    groupMap.put(record.relativePath(), prev);
                }
                throw e;
            }
        }
    }

    /**
     * Canonicalizes a virtual path inside {@code <storageDir>/groups/{groupId}/} and blocks traversal.
     */
    public ResolvedPath resolveSafePath(long groupId, String rawPath) throws FileStoreException {
        if (rawPath == null) {
            throw new FileStoreException("INVALID_PATH", "Path must not be null.");
        }
        String trimmed = rawPath.trim();
        if (trimmed.indexOf('\0') >= 0 || trimmed.indexOf('\\') >= 0) {
            throw new FileStoreException("INVALID_PATH", "Path contains illegal characters.");
        }
        if (trimmed.isEmpty()) {
            trimmed = "/";
        }

        String[] rawSegments = trimmed.split("/");
        List<String> cleanSegments = new ArrayList<>();
        for (String seg : rawSegments) {
            if (seg.isEmpty()) {
                continue;
            }
            if (".".equals(seg) || "..".equals(seg)) {
                throw new FileStoreException("INVALID_PATH", "Path traversal segment is not allowed: " + seg);
            }
            cleanSegments.add(seg);
        }

        Path groupRoot = groupStore.groupDirectory(groupId).toAbsolutePath().normalize();
        Path target = groupRoot;
        for (String seg : cleanSegments) {
            target = target.resolve(seg);
        }
        target = target.normalize();

        if (!target.startsWith(groupRoot)) {
            throw new FileStoreException("INVALID_PATH", "Path escapes group workspace root.");
        }

        String virtualPath = cleanSegments.isEmpty() ? "/" : "/" + String.join("/", cleanSegments);
        return new ResolvedPath(virtualPath, target);
    }

    public static String validateSegmentName(String rawName, String fieldName) throws FileStoreException {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty() || name.length() > MAX_NAME_LEN) {
            throw new FileStoreException(
                    "INVALID_PATH",
                    fieldName + " must be 1-" + MAX_NAME_LEN + " characters.");
        }
        if (".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0
                || name.indexOf('\0') >= 0) {
            throw new FileStoreException("INVALID_PATH", "Invalid " + fieldName + ": " + name);
        }
        return name;
    }

    public static String computeSha256Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        byte[] buf = new byte[32_768];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String childVirtualPath(String parentVirtualPath, String childName) {
        return "/".equals(parentVirtualPath)
                ? "/" + childName
                : parentVirtualPath + "/" + childName;
    }

    private void loadFromDisk() throws IOException {
        List<List<String>> rows = CsvCodec.readTable(entriesCsvPath);
        if (rows.isEmpty()) {
            return;
        }
        int start = HEADER.equals(rows.get(0)) ? 1 : 0;
        synchronized (lock) {
            for (int i = start; i < rows.size(); i++) {
                List<String> row = rows.get(i);
                if (row.size() != HEADER.size()) {
                    throw new IOException("Corrupted entries.csv row " + (i + 1));
                }
                long groupId = Long.parseLong(row.get(0));
                String relativePath = row.get(1);
                boolean isDir = Boolean.parseBoolean(row.get(2));
                long size = Long.parseLong(row.get(3));
                String sha256 = row.get(4);
                String author = row.get(5);
                long modifiedAt = Long.parseLong(row.get(6));

                entriesByGroup
                        .computeIfAbsent(groupId, id -> new HashMap<>())
                        .put(relativePath, new FileEntryRecord(
                                groupId, relativePath, isDir, size, sha256, author, modifiedAt));
            }
        }
    }

    private void persistLocked() throws IOException {
        List<FileEntryRecord> all = new ArrayList<>();
        for (Map<String, FileEntryRecord> groupMap : entriesByGroup.values()) {
            all.addAll(groupMap.values());
        }
        all.sort(Comparator.comparingLong(FileEntryRecord::groupId)
                .thenComparing(FileEntryRecord::relativePath));

        List<List<String>> rows = new ArrayList<>(all.size());
        for (FileEntryRecord r : all) {
            rows.add(List.of(
                    Long.toString(r.groupId()),
                    r.relativePath(),
                    Boolean.toString(r.isDir()),
                    Long.toString(r.size()),
                    r.sha256(),
                    r.author(),
                    Long.toString(r.modifiedAt())));
        }
        CsvCodec.writeTableAtomically(entriesCsvPath, HEADER, rows);
    }

    public record ResolvedPath(String virtualPath, Path diskPath) {
    }

    public record DirectoryEntry(String name, boolean isDir, long size, long modified, String author) {
    }

    public record CreateDirResult(String relativePath, String dirName, FileEntryRecord record) {
    }

    public static final class FileStoreException extends Exception {
        private final String errorCode;

        public FileStoreException(String errorCode, String message) {
            super(message);
            this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
        }

        public String errorCode() {
            return errorCode;
        }
    }
}
