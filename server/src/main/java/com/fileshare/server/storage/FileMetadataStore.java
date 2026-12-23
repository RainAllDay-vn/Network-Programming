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
import java.util.Locale;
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
            throw new FileStoreException("TYPE_MISMATCH", "Path is a file, not a directory: " + resolved.virtualPath());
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

                long size = isDir ? 0L : (meta != null && !meta.isDir() ? meta.size() : Files.size(child));
                String sha256 = isDir
                        ? ""
                        : (meta != null && !meta.isDir() && meta.sha256() != null && !meta.sha256().isEmpty()
                                ? meta.sha256()
                                : computeSha256Hex(child));
                long modifiedAt = meta != null ? meta.modifiedAt() : Files.getLastModifiedTime(child).toMillis();
                String author = meta != null ? meta.author() : "unknown";
                result.add(new DirectoryEntry(name, isDir, size, sha256, author, modifiedAt));
            }
        } catch (IOException e) {
            throw new FileStoreException("INTERNAL_ERROR", "Failed to list directory: " + e.getMessage());
        }

        result.sort(Comparator
                .comparing((DirectoryEntry e) -> e.isDir() ? 0 : 1)
                .thenComparing(DirectoryEntry::name, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    /**
     * Creates a directory at {@code rawPath}, optionally creating missing ancestor directories top-down.
     */
    public List<CreateDirResult> createDirectory(
            long groupId, String rawPath, boolean createParents, String author) throws FileStoreException {
        ResolvedPath target = resolveSafePath(groupId, rawPath);
        if ("/".equals(target.virtualPath())) {
            throw new FileStoreException("INVALID_PATH", "Cannot create root directory '/'.");
        }
        validateVirtualPathSegments(target.virtualPath());

        List<String> chainPaths = ancestorAndTargetPaths(target.virtualPath());
        synchronized (lock) {
            List<ResolvedPath> toCreate = new ArrayList<>();
            for (int i = 0; i < chainPaths.size() - 1; i++) {
                ResolvedPath anc = resolveSafePath(groupId, chainPaths.get(i));
                if (Files.exists(anc.diskPath())) {
                    if (!Files.isDirectory(anc.diskPath())) {
                        throw new FileStoreException(
                                "TYPE_MISMATCH", "Ancestor path is a file, not a directory: " + anc.virtualPath());
                    }
                } else {
                    if (!createParents) {
                        throw new FileStoreException(
                                "NOT_FOUND",
                                "Parent directory not found: " + parentVirtualPath(target.virtualPath()));
                    }
                    toCreate.add(anc);
                }
            }

            if (Files.exists(target.diskPath())) {
                throw new FileStoreException("ALREADY_EXISTS", "Entry already exists: " + target.virtualPath());
            }
            toCreate.add(target);

            List<Path> createdOnDisk = new ArrayList<>(toCreate.size());
            try {
                for (ResolvedPath dir : toCreate) {
                    Files.createDirectory(dir.diskPath());
                    createdOnDisk.add(dir.diskPath());
                }
            } catch (IOException e) {
                deletePathsReverseQuietly(createdOnDisk);
                throw new FileStoreException("INTERNAL_ERROR", "Failed to create directory: " + e.getMessage());
            }

            long now = System.currentTimeMillis();
            Map<String, FileEntryRecord> groupMap =
                    entriesByGroup.computeIfAbsent(groupId, id -> new HashMap<>());
            List<CreateDirResult> results = new ArrayList<>(toCreate.size());
            for (ResolvedPath dir : toCreate) {
                String dirName = dir.diskPath().getFileName().toString();
                FileEntryRecord record = new FileEntryRecord(groupId, dir.virtualPath(), true, 0L, "", author, now);
                groupMap.put(dir.virtualPath(), record);
                results.add(new CreateDirResult(dir.virtualPath(), dirName, record));
            }

            try {
                persistLocked();
            } catch (IOException e) {
                for (ResolvedPath dir : toCreate) {
                    groupMap.remove(dir.virtualPath());
                }
                deletePathsReverseQuietly(createdOnDisk);
                throw new FileStoreException("INTERNAL_ERROR", "Failed to persist directory metadata: " + e.getMessage());
            }
            return results;
        }
    }

    /**
     * Returns metadata for either a file or directory (including {@code "/"}).
     */
    public FileEntryRecord getEntryInfo(long groupId, String rawPath) throws FileStoreException {
        ResolvedPath resolved = resolveSafePath(groupId, rawPath);
        if (!Files.exists(resolved.diskPath())) {
            throw new FileStoreException("NOT_FOUND", "Entry not found: " + resolved.virtualPath());
        }
        boolean isDir = Files.isDirectory(resolved.diskPath());

        synchronized (lock) {
            FileEntryRecord meta = entriesByGroup
                    .getOrDefault(groupId, Map.of())
                    .get(resolved.virtualPath());
            if (meta != null && meta.isDir() == isDir) {
                if (isDir && (!meta.sha256().isEmpty() || meta.size() != 0L)) {
                    return new FileEntryRecord(
                            groupId, resolved.virtualPath(), true, 0L, "", meta.author(), meta.modifiedAt());
                }
                return meta;
            }
        }

        try {
            long modified = Files.getLastModifiedTime(resolved.diskPath()).toMillis();
            if (isDir) {
                return new FileEntryRecord(groupId, resolved.virtualPath(), true, 0L, "", "unknown", modified);
            }
            return buildDiskFileRecord(groupId, resolved.virtualPath(), resolved.diskPath(), modified);
        } catch (IOException e) {
            throw new FileStoreException("INTERNAL_ERROR", "Failed to inspect entry: " + e.getMessage());
        }
    }

    public RenameResult renameFile(long groupId, String rawFilePath, String rawNewName) throws FileStoreException {
        return renameEntry(groupId, rawFilePath, rawNewName, "FILE");
    }

    public RenameResult renameDirectory(long groupId, String rawDirPath, String rawNewName) throws FileStoreException {
        return renameEntry(groupId, rawDirPath, rawNewName, "DIR");
    }

    /**
     * Renames a file or directory within its current parent directory, enforcing optional {@code expectedType}
     * ({@code "ANY"}, {@code "FILE"}, or {@code "DIR"}).
     */
    public RenameResult renameEntry(long groupId, String rawPath, String rawNewName, String expectedType)
            throws FileStoreException {
        String normalizedType = (expectedType == null || expectedType.isBlank())
                ? "ANY"
                : expectedType.trim().toUpperCase(Locale.ROOT);
        if (!"ANY".equals(normalizedType) && !"FILE".equals(normalizedType) && !"DIR".equals(normalizedType)) {
            throw new FileStoreException("BAD_REQUEST", "expectedType must be ANY, FILE, or DIR.");
        }

        String newName = validateSegmentName(rawNewName, "newName");
        ResolvedPath source = resolveSafePath(groupId, rawPath);
        if ("/".equals(source.virtualPath())) {
            throw new FileStoreException("INVALID_PATH", "Cannot rename group root '/'.");
        }

        String newVirtual = childVirtualPath(parentVirtualPath(source.virtualPath()), newName);
        ResolvedPath dest = resolveSafePath(groupId, newVirtual);

        synchronized (lock) {
            if (!Files.exists(source.diskPath())) {
                throw new FileStoreException("NOT_FOUND", "Entry not found: " + source.virtualPath());
            }
            boolean actualDir = Files.isDirectory(source.diskPath());
            if ("FILE".equals(normalizedType) && actualDir) {
                throw new FileStoreException(
                        "TYPE_MISMATCH", "Path is a directory, not a file: " + source.virtualPath());
            }
            if ("DIR".equals(normalizedType) && !actualDir) {
                throw new FileStoreException(
                        "TYPE_MISMATCH", "Path is a file, not a directory: " + source.virtualPath());
            }
            if (Files.exists(dest.diskPath())) {
                throw new FileStoreException("ALREADY_EXISTS", "Target already exists: " + newVirtual);
            }

            MoveResult moved = executeMoveLocked(groupId, source, dest, actualDir);
            return new RenameResult(moved.oldPath(), moved.newPath(), moved.isDir(), moved.modifiedAt());
        }
    }

    /**
     * Moves a file or directory (including its descendants) to {@code rawDestPath}.
     */
    public MoveResult moveEntry(long groupId, String rawPath, String rawDestPath) throws FileStoreException {
        ResolvedPath source = resolveSafePath(groupId, rawPath);
        ResolvedPath dest = resolveSafePath(groupId, rawDestPath);
        if ("/".equals(source.virtualPath()) || "/".equals(dest.virtualPath())) {
            throw new FileStoreException("INVALID_PATH", "Cannot move group root '/'.");
        }
        validateVirtualPathSegments(dest.virtualPath());
        if (dest.virtualPath().startsWith(source.virtualPath() + "/")) {
            throw new FileStoreException(
                    "INVALID_PATH", "Cannot move an entry into its own descendant: " + dest.virtualPath());
        }

        String destParentVirtual = parentVirtualPath(dest.virtualPath());
        ResolvedPath destParent = resolveSafePath(groupId, destParentVirtual);

        synchronized (lock) {
            if (!Files.exists(source.diskPath())) {
                throw new FileStoreException("NOT_FOUND", "Entry not found: " + source.virtualPath());
            }
            if (!Files.exists(destParent.diskPath())) {
                throw new FileStoreException(
                        "NOT_FOUND", "Destination parent directory not found: " + destParentVirtual);
            }
            if (!Files.isDirectory(destParent.diskPath())) {
                throw new FileStoreException(
                        "TYPE_MISMATCH", "Destination parent is a file, not a directory: " + destParentVirtual);
            }
            if (Files.exists(dest.diskPath())) {
                throw new FileStoreException("ALREADY_EXISTS", "Destination already exists: " + dest.virtualPath());
            }

            boolean isDir = Files.isDirectory(source.diskPath());
            return executeMoveLocked(groupId, source, dest, isDir);
        }
    }

    public CopyResult copyEntry(long groupId, String rawSrcPath, String rawDestPath, String copierUsername)
            throws FileStoreException {
        ResolvedPath source = resolveSafePath(groupId, rawSrcPath);
        ResolvedPath dest = resolveSafePath(groupId, rawDestPath);
        if ("/".equals(source.virtualPath()) || "/".equals(dest.virtualPath())) {
            throw new FileStoreException("INVALID_PATH", "Cannot copy group root '/'.");
        }
        validateVirtualPathSegments(dest.virtualPath());
        if (dest.virtualPath().startsWith(source.virtualPath() + "/")) {
            throw new FileStoreException(
                    "INVALID_PATH", "Cannot copy an entry into its own descendant: " + dest.virtualPath());
        }

        String destParentVirtual = parentVirtualPath(dest.virtualPath());
        ResolvedPath destParent = resolveSafePath(groupId, destParentVirtual);

        synchronized (lock) {
            if (!Files.exists(source.diskPath())) {
                throw new FileStoreException("NOT_FOUND", "Entry not found: " + source.virtualPath());
            }
            if (!Files.exists(destParent.diskPath())) {
                throw new FileStoreException(
                        "NOT_FOUND", "Destination parent directory not found: " + destParentVirtual);
            }
            if (!Files.isDirectory(destParent.diskPath())) {
                throw new FileStoreException(
                        "TYPE_MISMATCH", "Destination parent is a file, not a directory: " + destParentVirtual);
            }
            if (Files.exists(dest.diskPath())) {
                throw new FileStoreException("ALREADY_EXISTS", "Destination already exists: " + dest.virtualPath());
            }

            boolean isDir = Files.isDirectory(source.diskPath());
            return executeCopyLocked(groupId, source, dest, isDir, copierUsername);
        }
    }

    /**
     * Searches indexed entries across {@code allowedGroups} using a synchronized in-memory snapshot
     * without acquiring path locks.
     */
    public List<SearchMatch> searchEntries(
            List<GroupRecord> allowedGroups, String query, String typeFilter, String authorFilter)
            throws FileStoreException {
        String normalizedType = (typeFilter == null || typeFilter.isBlank())
                ? "ALL"
                : typeFilter.trim().toUpperCase(Locale.ROOT);
        if (!"ALL".equals(normalizedType) && !"FILE".equals(normalizedType) && !"DIR".equals(normalizedType)) {
            throw new FileStoreException("BAD_REQUEST", "typeFilter must be ALL, FILE, or DIR.");
        }

        String normalizedQuery = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String normalizedAuthor = authorFilter == null ? "" : authorFilter.trim();
        if (normalizedQuery.isEmpty() && normalizedAuthor.isEmpty() && "ALL".equals(normalizedType)) {
            throw new FileStoreException(
                    "BAD_REQUEST", "FILE_SEARCH requires 'query', 'author', or non-ALL 'type'.");
        }
        if (allowedGroups == null || allowedGroups.isEmpty()) {
            return List.of();
        }

        record GroupSnapshot(GroupRecord group, List<FileEntryRecord> entries) {
        }
        List<GroupSnapshot> snapshots = new ArrayList<>(allowedGroups.size());
        synchronized (lock) {
            for (GroupRecord group : allowedGroups) {
                Map<String, FileEntryRecord> groupMap = entriesByGroup.get(group.groupId());
                if (groupMap != null && !groupMap.isEmpty()) {
                    snapshots.add(new GroupSnapshot(group, List.copyOf(groupMap.values())));
                }
            }
        }

        List<SearchMatch> matches = new ArrayList<>();
        for (GroupSnapshot snapshot : snapshots) {
            GroupRecord group = snapshot.group();
            for (FileEntryRecord rec : snapshot.entries()) {
                if ("FILE".equals(normalizedType) && rec.isDir()) {
                    continue;
                }
                if ("DIR".equals(normalizedType) && !rec.isDir()) {
                    continue;
                }
                if (!normalizedQuery.isEmpty()
                        && !rec.relativePath().toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
                    continue;
                }
                if (!normalizedAuthor.isEmpty()
                        && (rec.author() == null || !rec.author().equalsIgnoreCase(normalizedAuthor))) {
                    continue;
                }
                String sha256 = rec.isDir() ? "" : (rec.sha256() == null ? "" : rec.sha256());
                long size = rec.isDir() ? 0L : rec.size();
                matches.add(new SearchMatch(
                        group.groupId(),
                        group.groupName(),
                        rec.relativePath(),
                        rec.isDir(),
                        size,
                        sha256,
                        rec.author(),
                        rec.modifiedAt()));
            }
        }

        matches.sort(Comparator.comparingLong(SearchMatch::groupId)
                .thenComparing(SearchMatch::path, String.CASE_INSENSITIVE_ORDER));
        return matches;
    }

    /**
     * Deletes a file or directory (optionally recursively).
     */
    public DeleteResult deleteEntry(long groupId, String rawPath, boolean recursive) throws FileStoreException {
        ResolvedPath resolved = resolveSafePath(groupId, rawPath);
        if ("/".equals(resolved.virtualPath())) {
            throw new FileStoreException("INVALID_PATH", "Cannot rename or delete group root '/'.");
        }
        synchronized (lock) {
            if (!Files.exists(resolved.diskPath())) {
                throw new FileStoreException("NOT_FOUND", "Entry not found: " + resolved.virtualPath());
            }
            if (Files.isDirectory(resolved.diskPath())) {
                return deleteDirectoryLocked(groupId, resolved, recursive);
            }
            return deleteFileLocked(groupId, resolved);
        }
    }

    public DeleteResult deleteFile(long groupId, String rawFilePath) throws FileStoreException {
        ResolvedPath resolved = resolveNonRootTarget(groupId, rawFilePath, false);
        synchronized (lock) {
            return deleteFileLocked(groupId, resolved);
        }
    }

    public DeleteResult deleteDirectory(long groupId, String rawDirPath, boolean recursive)
            throws FileStoreException {
        ResolvedPath resolved = resolveNonRootTarget(groupId, rawDirPath, true);
        synchronized (lock) {
            return deleteDirectoryLocked(groupId, resolved, recursive);
        }
    }

    private DeleteResult deleteFileLocked(long groupId, ResolvedPath resolved) throws FileStoreException {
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
        return new DeleteResult(resolved.virtualPath(), false, 1);
    }

    private DeleteResult deleteDirectoryLocked(long groupId, ResolvedPath resolved, boolean recursive)
            throws FileStoreException {
        boolean hasChildren;
        try (Stream<Path> children = Files.list(resolved.diskPath())) {
            hasChildren = children.findAny().isPresent();
        } catch (IOException e) {
            throw new FileStoreException("INTERNAL_ERROR", "Failed to inspect directory: " + e.getMessage());
        }
        if (hasChildren && !recursive) {
            throw new FileStoreException(
                    "DIR_NOT_EMPTY",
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
        return new DeleteResult(resolved.virtualPath(), true, Math.max(1, removedCount));
    }

    private MoveResult executeMoveLocked(long groupId, ResolvedPath source, ResolvedPath dest, boolean isDir)
            throws FileStoreException {
        try {
            moveAtomically(source.diskPath(), dest.diskPath());
        } catch (IOException e) {
            throw new FileStoreException("INTERNAL_ERROR", "Failed to move entry: " + e.getMessage());
        }

        long now = System.currentTimeMillis();
        Map<String, FileEntryRecord> groupMap =
                entriesByGroup.computeIfAbsent(groupId, id -> new HashMap<>());
        Map<String, FileEntryRecord> previousSnapshot = new HashMap<>(groupMap);

        if (!isDir) {
            FileEntryRecord oldMeta = groupMap.remove(source.virtualPath());
            FileEntryRecord updated = oldMeta != null
                    ? new FileEntryRecord(
                            groupId, dest.virtualPath(), false, oldMeta.size(), oldMeta.sha256(), oldMeta.author(), now)
                    : buildDiskFileRecord(groupId, dest.virtualPath(), dest.diskPath(), now);
            groupMap.put(dest.virtualPath(), updated);
        } else {
            String oldPrefix = source.virtualPath() + "/";
            String newPrefix = dest.virtualPath() + "/";
            List<String> matchingKeys = new ArrayList<>();
            for (String key : groupMap.keySet()) {
                if (key.equals(source.virtualPath()) || key.startsWith(oldPrefix)) {
                    matchingKeys.add(key);
                }
            }
            for (String key : matchingKeys) {
                FileEntryRecord oldRec = groupMap.remove(key);
                String updatedPath = key.equals(source.virtualPath())
                        ? dest.virtualPath()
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
            if (!groupMap.containsKey(dest.virtualPath())) {
                groupMap.put(dest.virtualPath(), new FileEntryRecord(groupId, dest.virtualPath(), true, 0L, "", "unknown", now));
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
            throw new FileStoreException("INTERNAL_ERROR", "Failed to persist move metadata: " + e.getMessage());
        }
        return new MoveResult(source.virtualPath(), dest.virtualPath(), isDir, now);
    }

    private CopyResult executeCopyLocked(
            long groupId, ResolvedPath source, ResolvedPath dest, boolean isDir, String copierUsername)
            throws FileStoreException {
        long now = System.currentTimeMillis();
        Map<String, FileEntryRecord> groupMap =
                entriesByGroup.computeIfAbsent(groupId, id -> new HashMap<>());
        Map<String, FileEntryRecord> previousSnapshot = new HashMap<>(groupMap);
        List<Path> createdOnDisk = new ArrayList<>();
        List<CopiedEntry> copiedDescendants = new ArrayList<>();

        try {
            if (isDir) {
                Files.createDirectory(dest.diskPath());
                createdOnDisk.add(dest.diskPath());
                try (Stream<Path> walk = Files.walk(source.diskPath())) {
                    List<Path> children = walk
                            .filter(p -> !p.equals(source.diskPath()))
                            .sorted()
                            .toList();
                    for (Path child : children) {
                        Path relative = source.diskPath().relativize(child);
                        StringBuilder destVirtual = new StringBuilder(dest.virtualPath());
                        for (int i = 0; i < relative.getNameCount(); i++) {
                            destVirtual.append('/').append(relative.getName(i));
                        }
                        String destChildVirtual = destVirtual.toString();
                        String sourceChildVirtual =
                                source.virtualPath() + destChildVirtual.substring(dest.virtualPath().length());
                        Path newDisk = dest.diskPath().resolve(relative);
                        boolean childIsDir = Files.isDirectory(child);
                        if (childIsDir) {
                            Files.createDirectory(newDisk);
                        } else {
                            Files.copy(child, newDisk);
                        }
                        createdOnDisk.add(newDisk);
                        copiedDescendants.add(new CopiedEntry(
                                sourceChildVirtual, destChildVirtual, child, newDisk, childIsDir));
                    }
                }
            } else {
                Files.copy(source.diskPath(), dest.diskPath());
                createdOnDisk.add(dest.diskPath());
            }
        } catch (IOException e) {
            deletePathsReverseQuietly(createdOnDisk);
            throw new FileStoreException("INTERNAL_ERROR", "Failed to copy entry: " + e.getMessage());
        }

        Map<String, FileEntryRecord> newRecords = new java.util.LinkedHashMap<>();
        try {
            if (isDir) {
                newRecords.put(dest.virtualPath(), new FileEntryRecord(
                        groupId, dest.virtualPath(), true, 0L, "", copierUsername, now));
                for (CopiedEntry copied : copiedDescendants) {
                    FileEntryRecord sourceRecord = groupMap.get(copied.sourceVirtual());
                    if (copied.isDir()) {
                        long modifiedAt = sourceRecord != null
                                ? sourceRecord.modifiedAt()
                                : Files.getLastModifiedTime(copied.sourceDisk()).toMillis();
                        String author = sourceRecord != null ? sourceRecord.author() : "unknown";
                        newRecords.put(copied.destVirtual(), new FileEntryRecord(
                                groupId, copied.destVirtual(), true, 0L, "", author, modifiedAt));
                    } else {
                        FileEntryRecord base = sourceRecord != null && !sourceRecord.isDir()
                                ? sourceRecord
                                : buildDiskFileRecord(
                                        groupId,
                                        copied.destVirtual(),
                                        copied.newDisk(),
                                        Files.getLastModifiedTime(copied.sourceDisk()).toMillis());
                        newRecords.put(copied.destVirtual(), new FileEntryRecord(
                                groupId,
                                copied.destVirtual(),
                                false,
                                base.size(),
                                base.sha256(),
                                base.author(),
                                base.modifiedAt()));
                    }
                }
            } else {
                FileEntryRecord sourceRecord = groupMap.get(source.virtualPath());
                FileEntryRecord base = sourceRecord != null && !sourceRecord.isDir()
                        ? sourceRecord
                        : buildDiskFileRecord(groupId, dest.virtualPath(), dest.diskPath(), now);
                newRecords.put(dest.virtualPath(), new FileEntryRecord(
                        groupId, dest.virtualPath(), false, base.size(), base.sha256(), copierUsername, now));
            }
        } catch (IOException e) {
            deletePathsReverseQuietly(createdOnDisk);
            throw new FileStoreException("INTERNAL_ERROR", "Failed to inspect copied entry: " + e.getMessage());
        } catch (FileStoreException e) {
            deletePathsReverseQuietly(createdOnDisk);
            throw e;
        }

        groupMap.putAll(newRecords);
        try {
            persistLocked();
        } catch (IOException e) {
            groupMap.clear();
            groupMap.putAll(previousSnapshot);
            deletePathsReverseQuietly(createdOnDisk);
            throw new FileStoreException("INTERNAL_ERROR", "Failed to persist copy metadata: " + e.getMessage());
        }

        FileEntryRecord rootRecord = newRecords.get(dest.virtualPath());
        return new CopyResult(source.virtualPath(), dest.virtualPath(), isDir, rootRecord.size(), rootRecord.sha256(), now);
    }

    private record CopiedEntry(
            String sourceVirtual, String destVirtual, Path sourceDisk, Path newDisk, boolean isDir) {
    }

    private ResolvedPath resolveNonRootTarget(long groupId, String rawPath, boolean expectDir)
            throws FileStoreException {
        ResolvedPath resolved = resolveSafePath(groupId, rawPath);
        if ("/".equals(resolved.virtualPath())) {
            throw new FileStoreException("INVALID_PATH", "Cannot rename or delete group root '/'.");
        }
        if (!Files.exists(resolved.diskPath())) {
            throw new FileStoreException(
                    "NOT_FOUND", (expectDir ? "Directory" : "File") + " not found: " + resolved.virtualPath());
        }
        boolean actualDir = Files.isDirectory(resolved.diskPath());
        if (expectDir != actualDir) {
            throw new FileStoreException(
                    "TYPE_MISMATCH",
                    expectDir
                            ? "Path is a file, not a directory: " + resolved.virtualPath()
                            : "Path is a directory, not a file: " + resolved.virtualPath());
        }
        return resolved;
    }

    private static void validateVirtualPathSegments(String virtualPath) throws FileStoreException {
        if ("/".equals(virtualPath)) {
            return;
        }
        String[] segments = virtualPath.substring(1).split("/");
        for (String seg : segments) {
            if (seg.trim().isEmpty() || seg.length() > MAX_NAME_LEN) {
                throw new FileStoreException(
                        "INVALID_PATH", "path segment must be 1-" + MAX_NAME_LEN + " characters.");
            }
        }
    }

    private static List<String> ancestorAndTargetPaths(String virtualPath) {
        String[] segments = virtualPath.substring(1).split("/");
        List<String> paths = new ArrayList<>(segments.length);
        StringBuilder current = new StringBuilder();
        for (String seg : segments) {
            current.append('/').append(seg);
            paths.add(current.toString());
        }
        return paths;
    }

    private static void deletePathsReverseQuietly(List<Path> createdPaths) {
        for (int i = createdPaths.size() - 1; i >= 0; i--) {
            try {
                Files.deleteIfExists(createdPaths.get(i));
            } catch (IOException ignored) {
            }
        }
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

    public static String parentVirtualPath(String virtualPath) {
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
     * Removes all indexed metadata for a deleted group and persists {@code entries.csv}.
     */
    public void purgeGroupEntries(long groupId) throws IOException {
        synchronized (lock) {
            Map<String, FileEntryRecord> removed = entriesByGroup.remove(groupId);
            if (removed == null) {
                return;
            }
            try {
                persistLocked();
            } catch (IOException e) {
                entriesByGroup.put(groupId, removed);
                throw e;
            }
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

    public static String childVirtualPath(String parentVirtualPath, String childName) {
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

    public record DirectoryEntry(
            String name, boolean isDir, long size, String sha256, String author, long modifiedAt) {
    }

    public record CreateDirResult(String relativePath, String dirName, FileEntryRecord record) {
    }

    public record RenameResult(String oldPath, String newPath, boolean isDir, long modifiedAt) {
    }

    public record MoveResult(String oldPath, String newPath, boolean isDir, long modifiedAt) {
    }

    public record CopyResult(String srcPath, String destPath, boolean isDir, long size, String sha256, long modifiedAt) {
    }

    public record DeleteResult(String deletedPath, boolean isDir, int removedEntries) {
    }

    public record SearchMatch(
            long groupId,
            String groupName,
            String path,
            boolean isDir,
            long size,
            String sha256,
            String author,
            long modifiedAt) {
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
