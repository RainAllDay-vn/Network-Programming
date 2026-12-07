package com.fileshare.server.concurrency;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hierarchical per-group virtual-path read/write lock manager.
 *
 * <p>Allows concurrent readers across paths and independent writers on non-overlapping paths,
 * while preventing ancestor/descendant conflicts and providing atomic two-path move locking.
 */
public final class PathLockManager {

    private final Object mutex = new Object();
    private final Map<Long, Map<String, LockState>> locksByGroup = new HashMap<>();

    /**
     * Attempts to acquire a non-blocking shared read lock on {@code canonicalPath} within {@code groupId}.
     */
    public Optional<LockLease> tryReadLock(long groupId, String canonicalPath) {
        String path = normalizePath(canonicalPath);
        synchronized (mutex) {
            Map<String, LockState> groupLocks = locksByGroup.get(groupId);
            if (groupLocks != null && !canAcquireRead(groupLocks, path)) {
                return Optional.empty();
            }
            incrementReader(groupId, path);
            return Optional.of(new LockLease(() -> releaseReaders(groupId, path)));
        }
    }

    /**
     * Attempts to acquire a non-blocking exclusive write lock on {@code canonicalPath} within {@code groupId}.
     *
     * @param subtree when {@code true}, also conflicts with active read/write locks on any strict descendant
     */
    public Optional<LockLease> tryWriteLock(long groupId, String canonicalPath, boolean subtree) {
        String path = normalizePath(canonicalPath);
        synchronized (mutex) {
            Map<String, LockState> groupLocks = locksByGroup.get(groupId);
            if (groupLocks != null && !canAcquireWrite(groupLocks, path, subtree)) {
                return Optional.empty();
            }
            incrementWriter(groupId, path);
            return Optional.of(new LockLease(() -> releaseWriters(groupId, List.of(path))));
        }
    }

    /**
     * Atomically attempts to lock both {@code sourcePath} (subtree) and {@code destPath} for a move operation.
     */
    public Optional<LockLease> tryMoveWriteLock(long groupId, String sourcePath, String destPath) {
        String src = normalizePath(sourcePath);
        String dst = normalizePath(destPath);
        if (pathsOverlap(src, dst)) {
            return Optional.empty();
        }
        synchronized (mutex) {
            Map<String, LockState> groupLocks = locksByGroup.get(groupId);
            if (groupLocks != null
                    && (!canAcquireWrite(groupLocks, src, true)
                    || !canAcquireWrite(groupLocks, dst, false))) {
                return Optional.empty();
            }
            incrementWriter(groupId, src);
            incrementWriter(groupId, dst);
            return Optional.of(new LockLease(() -> releaseWriters(groupId, List.of(src, dst))));
        }
    }

    /**
     * Returns a sorted snapshot of all currently held path locks.
     */
    public List<PathLockStatus> snapshot() {
        synchronized (mutex) {
            List<PathLockStatus> result = new ArrayList<>();
            for (Map.Entry<Long, Map<String, LockState>> groupEntry : locksByGroup.entrySet()) {
                long groupId = groupEntry.getKey();
                for (Map.Entry<String, LockState> pathEntry : groupEntry.getValue().entrySet()) {
                    LockState state = pathEntry.getValue();
                    if (state.readers > 0 || state.writers > 0) {
                        result.add(new PathLockStatus(
                                groupId, pathEntry.getKey(), state.readers, state.writers > 0));
                    }
                }
            }
            result.sort(Comparator.comparingLong(PathLockStatus::groupId).thenComparing(PathLockStatus::path));
            return result;
        }
    }

    private boolean canAcquireRead(Map<String, LockState> groupLocks, String path) {
        LockState self = groupLocks.get(path);
        if (self != null && self.writers > 0) {
            return false;
        }
        for (Map.Entry<String, LockState> entry : groupLocks.entrySet()) {
            String existingPath = entry.getKey();
            LockState state = entry.getValue();
            if ((isStrictAncestor(existingPath, path) || isStrictAncestor(path, existingPath))
                    && state.writers > 0) {
                return false;
            }
        }
        return true;
    }

    private boolean canAcquireWrite(Map<String, LockState> groupLocks, String path, boolean subtree) {
        LockState self = groupLocks.get(path);
        if (self != null && (self.readers > 0 || self.writers > 0)) {
            return false;
        }
        for (Map.Entry<String, LockState> entry : groupLocks.entrySet()) {
            String existingPath = entry.getKey();
            LockState state = entry.getValue();
            if (isStrictAncestor(existingPath, path) && (state.writers > 0 || state.readers > 0)) {
                return false;
            }
            if (isStrictAncestor(path, existingPath)) {
                if (state.writers > 0 || (subtree && state.readers > 0)) {
                    return false;
                }
            }
        }
        return true;
    }

    private void incrementReader(long groupId, String path) {
        LockState state = stateFor(groupId, path);
        state.readers++;
    }

    private void incrementWriter(long groupId, String path) {
        LockState state = stateFor(groupId, path);
        state.writers++;
    }

    private LockState stateFor(long groupId, String path) {
        return locksByGroup
                .computeIfAbsent(groupId, id -> new HashMap<>())
                .computeIfAbsent(path, p -> new LockState());
    }

    private void releaseReaders(long groupId, String path) {
        synchronized (mutex) {
            decrementAndCleanup(groupId, path, true);
        }
    }

    private void releaseWriters(long groupId, List<String> paths) {
        synchronized (mutex) {
            for (String path : paths) {
                decrementAndCleanup(groupId, path, false);
            }
        }
    }

    private void decrementAndCleanup(long groupId, String path, boolean reader) {
        Map<String, LockState> groupLocks = locksByGroup.get(groupId);
        if (groupLocks == null) {
            return;
        }
        LockState state = groupLocks.get(path);
        if (state == null) {
            return;
        }
        if (reader) {
            if (state.readers > 0) {
                state.readers--;
            }
        } else if (state.writers > 0) {
            state.writers--;
        }
        if (state.readers == 0 && state.writers == 0) {
            groupLocks.remove(path);
            if (groupLocks.isEmpty()) {
                locksByGroup.remove(groupId);
            }
        }
    }

    static String normalizePath(String rawPath) {
        Objects.requireNonNull(rawPath, "canonicalPath");
        String normalized = rawPath.trim().replace('\\', '/');
        while (normalized.contains("//")) {
            normalized = normalized.replace("//", "/");
        }
        if (normalized.isEmpty() || "/".equals(normalized)) {
            return "/";
        }
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        while (normalized.length() > 1 && normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static boolean pathsOverlap(String a, String b) {
        return a.equals(b) || isStrictAncestor(a, b) || isStrictAncestor(b, a);
    }

    private static boolean isStrictAncestor(String ancestor, String descendant) {
        if (ancestor.equals(descendant)) {
            return false;
        }
        if ("/".equals(ancestor)) {
            return descendant.length() > 1 && descendant.startsWith("/");
        }
        return descendant.startsWith(ancestor + "/");
    }

    private static final class LockState {
        int readers;
        int writers;
    }

    /**
     * Snapshot entry describing currently held locks on a canonical path within a group.
     */
    public record PathLockStatus(long groupId, String path, int activeReaders, boolean writeLocked) {
    }

    /**
     * Idempotent {@link AutoCloseable} handle releasing one or more held path locks.
     */
    public static final class LockLease implements AutoCloseable {
        private final Runnable releaseAction;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private LockLease(Runnable releaseAction) {
            this.releaseAction = Objects.requireNonNull(releaseAction, "releaseAction");
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                releaseAction.run();
            }
        }
    }
}
