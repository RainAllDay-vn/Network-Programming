package com.fileshare.server.storage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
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

    private final Path storageRoot;
    private final Path dbDir;
    private final Path entriesCsvPath;
    private final GroupStore groupStore;
    private final Object lock = new Object();
    private final Map<Long, Map<String, FileEntryRecord>> entriesByGroup = new HashMap<>();
    private volatile ReconciliationReport lastReconciliationReport = new ReconciliationReport(0, 0, 0);

    public FileMetadataStore(Path storageRoot, GroupStore groupStore) throws IOException {
        this.storageRoot = Objects.requireNonNull(storageRoot, "storageRoot").toAbsolutePath().normalize();
        this.groupStore = Objects.requireNonNull(groupStore, "groupStore");

        this.dbDir = this.storageRoot.resolve("db");
        Files.createDirectories(this.dbDir);
        this.entriesCsvPath = dbDir.resolve("entries.csv");
        loadFromDisk();
        this.lastReconciliationReport = reconcileStartupState();
    }

    public ReconciliationReport lastReconciliationReport() {
        return lastReconciliationReport;
    }

    /**
     * Reconciles {@code db/*.tmp}, {@code entries.csv}, and committed files under {@code groups/} on boot
     * (Slide 13 of Slide_HUST.tex).
     */
    public ReconciliationReport reconcileStartupState() throws IOException {
        int purgedDbTmp = purgeOrphanedDbTempFiles();
        int pruned = 0;
        int recovered = 0;

        synchronized (lock) {
            for (Iterator<Map.Entry<Long, Map<String, FileEntryRecord>>> groupIt =
                         entriesByGroup.entrySet().iterator();
                 groupIt.hasNext(); ) {
                Map.Entry<Long, Map<String, FileEntryRecord>> groupEntry = groupIt.next();
                long groupId = groupEntry.getKey();
                boolean groupExists = groupStore.findGroup(groupId).isPresent()
                        && Files.isDirectory(groupStore.groupDirectory(groupId));
                if (!groupExists) {
                    pruned += groupEntry.getValue().size();
                    groupIt.remove();
                    continue;
                }

                Map<String, FileEntryRecord> groupMap = groupEntry.getValue();
                for (Iterator<Map.Entry<String, FileEntryRecord>> entryIt = groupMap.entrySet().iterator();
                     entryIt.hasNext(); ) {
                    Map.Entry<String, FileEntryRecord> entry = entryIt.next();
                    String virtualPath = entry.getKey();
                    FileEntryRecord meta = entry.getValue();
                    try {
                        Path diskPath = resolveSafePath(groupId, virtualPath).diskPath();
                        if (!Files.exists(diskPath) || Files.isDirectory(diskPath) != meta.isDir()) {
                            entryIt.remove();
                            pruned++;
                        }
                    } catch (FileStoreException e) {
                        entryIt.remove();
                        pruned++;
                    }
                }
                if (groupMap.isEmpty()) {
                    groupIt.remove();
                }
            }

            Path groupsRoot = storageRoot.resolve("groups");
            if (Files.isDirectory(groupsRoot)) {
                List<Path> groupDirs;
                try (Stream<Path> s = Files.list(groupsRoot)) {
                    groupDirs = s.filter(Files::isDirectory).toList();
                }
                for (Path groupDir : groupDirs) {
                    long groupId;
                    try {
                        groupId = Long.parseLong(groupDir.getFileName().toString());
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                    if (groupStore.findGroup(groupId).isEmpty()) {
                        continue;
                    }

                    Path normalizedRoot = groupDir.toAbsolutePath().normalize();
                    List<Path> diskEntries;
                    try (Stream<Path> walk = Files.walk(normalizedRoot)) {
                        diskEntries = walk.filter(p -> !p.equals(normalizedRoot)).toList();
                    }

                    Map<String, FileEntryRecord> groupMap =
                            entriesByGroup.computeIfAbsent(groupId, id -> new HashMap<>());
                    for (Path diskPath : diskEntries) {
                        Path rel = normalizedRoot.relativize(diskPath);
                        StringBuilder vp = new StringBuilder();
                        for (int i = 0; i < rel.getNameCount(); i++) {
                            vp.append('/').append(rel.getName(i));
                        }
                        String virtualPath = vp.toString();
                        boolean isDir = Files.isDirectory(diskPath);
                        FileEntryRecord existing = groupMap.get(virtualPath);
                        if (existing != null && existing.isDir() == isDir) {
                            continue;
                        }
                        long size = isDir ? 0L : Files.size(diskPath);
                        String sha256 = isDir ? "" : computeSha256Hex(diskPath);
                        long modified = Files.getLastModifiedTime(diskPath).toMillis();
                        groupMap.put(virtualPath, new FileEntryRecord(
                                groupId, virtualPath, isDir, size, sha256, "recovered", modified));
                        recovered++;
                    }
                }
            }

            if (pruned > 0 || recovered > 0) {
                persistLocked();
            }
        }

        ReconciliationReport report = new ReconciliationReport(purgedDbTmp, pruned, recovered);
        this.lastReconciliationReport = report;
        return report;
    }

    private int purgeOrphanedDbTempFiles() throws IOException {
        if (!Files.isDirectory(dbDir)) {
            return 0;
        }
        int count = 0;
        try (Stream<Path> s = Files.list(dbDir)) {
            for (Path p : s.toList()) {
                String name = p.getFileName().toString();
                if (Files.isRegularFile(p) && name.endsWith(".tmp")) {
                    Files.deleteIfExists(p);
                    count++;
                }
            }
        }
        return count;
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

    public RenameResult renameFile(long groupId, String rawFilePath, String rawNewName) throws FileStoreException {
        return renameEntry(groupId, rawFilePath, rawNewName, false);
    }

    public RenameResult renameDirectory(long groupId, String rawDirPath, String rawNewName) throws FileStoreException {
        return renameEntry(groupId, rawDirPath, rawNewName, true);
    }

    public DeleteResult deleteFile(long groupId, String rawFilePath) throws FileStoreException {
        ResolvedPath resolved = resolveNonRootTarget(groupId, rawFilePath, false);
        synchronized (lock) {
            try {
                Files.delete(resolved.diskPath());
            } catch (IOException e) {
                throw new FileStoreException("INTERNAL_ERROR", "Failed to delete file: " + e.getMessage());
            }
            Map<String, FileEntryRecord> groupMap = entriesByGroup.get(groupId);
            if (groupMap != null) {
                FileEntryRecord removed = groupMap.remove(resolved.virtualPath());
                try {
                    persistLocked();
                } catch (IOException e) {
                    if (removed != null) {
                        groupMap.put(resolved.virtualPath(), removed);
                    }
                    throw new FileStoreException(
                            "INTERNAL_ERROR", "Deleted file on disk but failed persisting metadata: " + e.getMessage());
                }
            }
            return new DeleteResult(resolved.virtualPath(), 1);
        }
    }

    public DeleteResult deleteDirectory(long groupId, String rawDirPath, boolean recursive)
            throws FileStoreException {
        ResolvedPath resolved = resolveNonRootTarget(groupId, rawDirPath, true);

        synchronized (lock) {
            boolean hasChildren;
            try (Stream<Path> children = Files.list(resolved.diskPath())) {
                hasChildren = children.findAny().isPresent();
            } catch (IOException e) {
                throw new FileStoreException("INTERNAL_ERROR", "Failed to inspect directory: " + e.getMessage());
            }
            if (hasChildren && !recursive) {
                throw new FileStoreException(
                        "BAD_REQUEST",
                        "Directory is not empty; set recursive=true to delete.");
            }

            try (Stream<Path> walk = Files.walk(resolved.diskPath())) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            } catch (IOException e) {
                throw new FileStoreException("INTERNAL_ERROR", "Failed to delete directory: " + e.getMessage());
            }

            String prefix = resolved.virtualPath() + "/";
            int removedCount = 0;
            Map<String, FileEntryRecord> groupMap = entriesByGroup.get(groupId);
            if (groupMap != null) {
                Map<String, FileEntryRecord> snapshot = new HashMap<>(groupMap);
                for (String pathKey : new ArrayList<>(groupMap.keySet())) {
                    if (pathKey.equals(resolved.virtualPath()) || pathKey.startsWith(prefix)) {
                        groupMap.remove(pathKey);
                        removedCount++;
                    }
                }
                try {
                    persistLocked();
                } catch (IOException e) {
                    groupMap.clear();
                    groupMap.putAll(snapshot);
                    throw new FileStoreException(
                            "INTERNAL_ERROR",
                            "Deleted directory on disk but failed persisting metadata: " + e.getMessage());
                }
            }
            return new DeleteResult(resolved.virtualPath(), Math.max(1, removedCount));
        }
    }

    private RenameResult renameEntry(long groupId, String rawPath, String rawNewName, boolean expectDir)
            throws FileStoreException {
        String newName = validateSegmentName(rawNewName, "newName");
        ResolvedPath source = resolveNonRootTarget(groupId, rawPath, expectDir);

        String parentVirtual = parentVirtualPath(source.virtualPath());
        String newVirtual = childVirtualPath(parentVirtual, newName);
        ResolvedPath dest = resolveSafePath(groupId, newVirtual);

        synchronized (lock) {
            if (Files.exists(dest.diskPath())) {
                throw new FileStoreException("ALREADY_EXISTS", "Target already exists: " + newVirtual);
            }
            try {
                moveAtomically(source.diskPath(), dest.diskPath());
            } catch (IOException e) {
                throw new FileStoreException("INTERNAL_ERROR", "Failed to rename entry: " + e.getMessage());
            }

            long now = System.currentTimeMillis();
            Map<String, FileEntryRecord> groupMap =
                    entriesByGroup.computeIfAbsent(groupId, id -> new HashMap<>());
            Map<String, FileEntryRecord> previousSnapshot = new HashMap<>(groupMap);

            if (!expectDir) {
                FileEntryRecord oldMeta = groupMap.remove(source.virtualPath());
                FileEntryRecord updated = oldMeta != null
                        ? new FileEntryRecord(
                                groupId, newVirtual, false, oldMeta.size(), oldMeta.sha256(), oldMeta.author(), now)
                        : buildDiskFileRecord(groupId, newVirtual, dest.diskPath(), now);
                groupMap.put(newVirtual, updated);
            } else {
                String oldPrefix = source.virtualPath() + "/";
                String newPrefix = newVirtual + "/";
                List<String> matchingKeys = new ArrayList<>();
                for (String key : groupMap.keySet()) {
                    if (key.equals(source.virtualPath()) || key.startsWith(oldPrefix)) {
                        matchingKeys.add(key);
                    }
                }
                for (String key : matchingKeys) {
                    FileEntryRecord oldRec = groupMap.remove(key);
                    String updatedPath = key.equals(source.virtualPath())
                            ? newVirtual
                            : newPrefix + key.substring(oldPrefix.length());
                    long updatedTime = key.equals(source.virtualPath()) ? now : oldRec.modifiedAt();
                    groupMap.put(updatedPath, new FileEntryRecord(
                            groupId,
                            updatedPath,
                            oldRec.isDir(),
                            oldRec.size(),
                            oldRec.sha256(),
                            oldRec.author(),
                            updatedTime));
                }
                if (!groupMap.containsKey(newVirtual)) {
                    groupMap.put(newVirtual, new FileEntryRecord(groupId, newVirtual, true, 0L, "", "unknown", now));
                }
            }

            try {
                persistLocked();
            } catch (IOException e) {
                groupMap.clear();
                groupMap.putAll(previousSnapshot);
                try {
                    moveAtomically(dest.diskPath(), source.diskPath());
                } catch (IOException ignoredRollback) {
                }
                throw new FileStoreException("INTERNAL_ERROR", "Failed to persist rename metadata: " + e.getMessage());
            }
            return new RenameResult(source.virtualPath(), newVirtual, now);
        }
    }

    private ResolvedPath resolveNonRootTarget(long groupId, String rawPath, boolean expectDir)
            throws FileStoreException {
        ResolvedPath resolved = resolveSafePath(groupId, rawPath);
        if ("/".equals(resolved.virtualPath())) {
            throw new FileStoreException("BAD_REQUEST", "Cannot rename or delete group root '/'.");
        }
        if (!Files.exists(resolved.diskPath())) {
            throw new FileStoreException(
                    "NOT_FOUND", (expectDir ? "Directory" : "File") + " not found: " + resolved.virtualPath());
        }
        boolean actualDir = Files.isDirectory(resolved.diskPath());
        if (expectDir != actualDir) {
            throw new FileStoreException(
                    "BAD_REQUEST",
                    expectDir
                            ? "Path is a file, not a directory: " + resolved.virtualPath()
                            : "Path is a directory, not a file: " + resolved.virtualPath());
        }
        return resolved;
    }

    private static FileEntryRecord buildDiskFileRecord(long groupId, String virtualPath, Path diskPath, long modified)
            throws FileStoreException {
        try {
            long size = Files.size(diskPath);
            String sha = computeSha256Hex(diskPath);
            return new FileEntryRecord(groupId, virtualPath, false, size, sha, "unknown", modified);
        } catch (IOException e) {
            throw new FileStoreException("INTERNAL_ERROR", "Failed reading file attributes: " + e.getMessage());
        }
    }

    private static String parentVirtualPath(String virtualPath) {
        int lastSlash = virtualPath.lastIndexOf('/');
        return lastSlash <= 0 ? "/" : virtualPath.substring(0, lastSlash);
    }

    private static void moveAtomically(Path src, Path dest) throws IOException {
        try {
            Files.move(src, dest, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dest);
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

    public record RenameResult(String oldPath, String newPath, long modifiedAt) {
    }

    public record DeleteResult(String deletedPath, int removedEntries) {
    }

    public record ReconciliationReport(int purgedDbTmpFiles, int prunedMetadata, int recoveredDiskEntries) {
        public boolean hasChanges() {
            return purgedDbTmpFiles > 0 || prunedMetadata > 0 || recoveredDiskEntries > 0;
        }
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
