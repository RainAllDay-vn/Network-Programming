package com.fileshare.server.concurrency;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathLockManagerTest {

    @Test
    void allowsConcurrentReadLocksOnSameAndSiblingPaths() throws Exception {
        PathLockManager manager = new PathLockManager();
        long groupId = 1L;

        Optional<PathLockManager.LockLease> read1 = manager.tryReadLock(groupId, "/a/1.txt");
        Optional<PathLockManager.LockLease> read2 = manager.tryReadLock(groupId, "/a/1.txt");
        Optional<PathLockManager.LockLease> readSibling = manager.tryReadLock(groupId, "/a/2.txt");

        assertTrue(read1.isPresent());
        assertTrue(read2.isPresent());
        assertTrue(readSibling.isPresent());

        assertEquals(
                List.of(
                        new PathLockManager.PathLockStatus(groupId, "/a/1.txt", 2, false),
                        new PathLockManager.PathLockStatus(groupId, "/a/2.txt", 1, false)),
                manager.snapshot());

        assertTrue(manager.tryWriteLock(groupId, "/a/1.txt", false).isEmpty());
        assertTrue(runInOtherThread(() -> manager.tryWriteLock(groupId, "/a/1.txt", false)).isEmpty());

        read1.get().close();
        assertEquals(
                List.of(
                        new PathLockManager.PathLockStatus(groupId, "/a/1.txt", 1, false),
                        new PathLockManager.PathLockStatus(groupId, "/a/2.txt", 1, false)),
                manager.snapshot());

        read2.get().close();
        readSibling.get().close();
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void writeLockOnUnrelatedPathSucceedsWithoutCrossFolderStarvation() {
        PathLockManager manager = new PathLockManager();
        long groupId = 1L;

        try (PathLockManager.LockLease readA = manager.tryReadLock(groupId, "/a/1.txt").orElseThrow();
             PathLockManager.LockLease writeB = manager.tryWriteLock(groupId, "/b/file.txt", false).orElseThrow();
             PathLockManager.LockLease writeSibling = manager.tryWriteLock(groupId, "/a/2.txt", false).orElseThrow()) {
            assertEquals(3, manager.snapshot().size());
        }
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void subtreeWriteLockConflictsWithDescendantReadLocks() {
        PathLockManager manager = new PathLockManager();
        long groupId = 1L;

        try (PathLockManager.LockLease read = manager.tryReadLock(groupId, "/a/1.txt").orElseThrow()) {
            assertTrue(manager.tryWriteLock(groupId, "/a", true).isEmpty());
            assertTrue(manager.tryWriteLock(groupId, "/", true).isEmpty());
            try (PathLockManager.LockLease siblingSubtree = manager.tryWriteLock(groupId, "/ab", true).orElseThrow()) {
                assertEquals(2, manager.snapshot().size());
            }
        }

        try (PathLockManager.LockLease subtreeWrite = manager.tryWriteLock(groupId, "/a", true).orElseThrow()) {
            assertEquals(List.of(new PathLockManager.PathLockStatus(groupId, "/a", 0, true)), manager.snapshot());
        }
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void ancestorWriteLockBlocksDescendantReadAndWriteLocks() {
        PathLockManager manager = new PathLockManager();
        long groupId = 1L;

        try (PathLockManager.LockLease dirWrite = manager.tryWriteLock(groupId, "/a", false).orElseThrow()) {
            assertTrue(manager.tryWriteLock(groupId, "/a/1.txt", false).isEmpty());
            assertTrue(manager.tryWriteLock(groupId, "/a/1.txt", true).isEmpty());
            assertTrue(manager.tryReadLock(groupId, "/a/1.txt").isEmpty());
            try (PathLockManager.LockLease prefixNeighbor = manager.tryWriteLock(groupId, "/ab/1.txt", false).orElseThrow()) {
                assertEquals(2, manager.snapshot().size());
            }
        }

        try (PathLockManager.LockLease fileWrite = manager.tryWriteLock(groupId, "/a/1.txt", false).orElseThrow()) {
            assertTrue(manager.tryWriteLock(groupId, "/a", false).isEmpty());
            assertTrue(manager.tryWriteLock(groupId, "/a", true).isEmpty());
        }
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void directoryReadLockAndDescendantWriteLockBlockEachOtherSymmetrically() {
        PathLockManager manager = new PathLockManager();
        long groupId = 1L;

        try (PathLockManager.LockLease fileWrite = manager.tryWriteLock(groupId, "/a/1.txt", false).orElseThrow()) {
            assertTrue(manager.tryReadLock(groupId, "/a").isEmpty());
            assertTrue(manager.tryReadLock(groupId, "/").isEmpty());
            try (PathLockManager.LockLease siblingRead = manager.tryReadLock(groupId, "/a/2.txt").orElseThrow();
                 PathLockManager.LockLease neighborDirRead = manager.tryReadLock(groupId, "/ab").orElseThrow()) {
                assertEquals(3, manager.snapshot().size());
            }
        }
        assertTrue(manager.snapshot().isEmpty());

        try (PathLockManager.LockLease dirRead = manager.tryReadLock(groupId, "/a").orElseThrow()) {
            assertTrue(manager.tryWriteLock(groupId, "/a/1.txt", false).isEmpty());
            assertTrue(manager.tryWriteLock(groupId, "/a/1.txt", true).isEmpty());
            try (PathLockManager.LockLease childRead = manager.tryReadLock(groupId, "/a/1.txt").orElseThrow();
                 PathLockManager.LockLease neighborWrite = manager.tryWriteLock(groupId, "/ab/1.txt", false).orElseThrow()) {
                assertEquals(3, manager.snapshot().size());
            }
        }
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void tryMoveWriteLockAtomicallyAcquiresAndReleasesBothPaths() {
        PathLockManager manager = new PathLockManager();
        long groupId = 1L;

        try (PathLockManager.LockLease srcReader = manager.tryReadLock(groupId, "/a/1.txt").orElseThrow()) {
            assertTrue(manager.tryMoveWriteLock(groupId, "/a", "/b/a").isEmpty());
            assertEquals(
                    List.of(new PathLockManager.PathLockStatus(groupId, "/a/1.txt", 1, false)),
                    manager.snapshot());
        }

        try (PathLockManager.LockLease dstLock = manager.tryReadLock(groupId, "/b/a").orElseThrow()) {
            assertTrue(manager.tryMoveWriteLock(groupId, "/a", "/b/a").isEmpty());
            assertEquals(
                    List.of(new PathLockManager.PathLockStatus(groupId, "/b/a", 1, false)),
                    manager.snapshot());
        }

        assertTrue(manager.tryMoveWriteLock(groupId, "/a", "/a/sub").isEmpty());
        assertTrue(manager.tryMoveWriteLock(groupId, "/a", "/a").isEmpty());
        assertTrue(manager.snapshot().isEmpty());

        PathLockManager.LockLease moveLease = manager.tryMoveWriteLock(groupId, "/a", "/b/a").orElseThrow();
        assertEquals(
                List.of(
                        new PathLockManager.PathLockStatus(groupId, "/a", 0, true),
                        new PathLockManager.PathLockStatus(groupId, "/b/a", 0, true)),
                manager.snapshot());
        assertTrue(manager.tryReadLock(groupId, "/a/1.txt").isEmpty());
        assertTrue(manager.tryWriteLock(groupId, "/b/a", false).isEmpty());

        moveLease.close();
        moveLease.close();
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void normalizesPathsAndIsolatesGroups() {
        PathLockManager manager = new PathLockManager();

        try (PathLockManager.LockLease read = manager.tryReadLock(1L, "a//1.txt/").orElseThrow();
             PathLockManager.LockLease otherGroupWrite = manager.tryWriteLock(2L, "/a/1.txt", false).orElseThrow()) {
            assertTrue(manager.tryWriteLock(1L, "/a/1.txt", false).isEmpty());
            List<PathLockManager.PathLockStatus> snapshot = manager.snapshot();
            assertEquals(2, snapshot.size());
            assertEquals(1L, snapshot.get(0).groupId());
            assertEquals("/a/1.txt", snapshot.get(0).path());
            assertFalse(snapshot.get(0).writeLocked());
            assertEquals(2L, snapshot.get(1).groupId());
            assertTrue(snapshot.get(1).writeLocked());
        }
        assertTrue(manager.snapshot().isEmpty());

        try (PathLockManager.LockLease rootWrite = manager.tryWriteLock(1L, "", true).orElseThrow()) {
            assertEquals(List.of(new PathLockManager.PathLockStatus(1L, "/", 0, true)), manager.snapshot());
        }
        assertTrue(manager.snapshot().isEmpty());
    }

    private static <T> T runInOtherThread(Callable<T> task) throws ExecutionException, InterruptedException {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(task).get();
        } finally {
            executor.shutdownNow();
        }
    }
}
