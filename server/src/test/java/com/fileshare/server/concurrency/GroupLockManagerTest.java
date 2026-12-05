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

class GroupLockManagerTest {

    @Test
    void allowsConcurrentReadLocksAndBlocksWriteLockUntilAllReleased() throws Exception {
        GroupLockManager manager = new GroupLockManager();
        long groupId = 1L;

        Optional<GroupLockManager.LockLease> read1 = manager.tryReadLock(groupId);
        Optional<GroupLockManager.LockLease> read2 = manager.tryReadLock(groupId);

        assertTrue(read1.isPresent());
        assertTrue(read2.isPresent());

        List<GroupLockManager.GroupLockStatus> active = manager.snapshot();
        assertEquals(1, active.size());
        assertEquals(new GroupLockManager.GroupLockStatus(groupId, 2, false), active.get(0));

        assertTrue(manager.tryWriteLock(groupId).isEmpty());
        assertTrue(runInOtherThread(() -> manager.tryWriteLock(groupId)).isEmpty());

        read1.get().close();
        assertEquals(List.of(new GroupLockManager.GroupLockStatus(groupId, 1, false)), manager.snapshot());
        assertTrue(manager.tryWriteLock(groupId).isEmpty());

        read2.get().close();
        assertTrue(manager.snapshot().isEmpty());

        try (GroupLockManager.LockLease write = manager.tryWriteLock(groupId).orElseThrow()) {
            assertEquals(List.of(new GroupLockManager.GroupLockStatus(groupId, 0, true)), manager.snapshot());
        }
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void writeLockBlocksOtherThreadsFromReadAndWriteUntilClosed() throws Exception {
        GroupLockManager manager = new GroupLockManager();
        long groupId = 7L;

        GroupLockManager.LockLease writeLease = manager.tryWriteLock(groupId).orElseThrow();
        assertEquals(List.of(new GroupLockManager.GroupLockStatus(groupId, 0, true)), manager.snapshot());

        // ReentrantReadWriteLock blocks read/write acquisition from other threads while write-locked.
        assertTrue(runInOtherThread(() -> manager.tryReadLock(groupId)).isEmpty());
        assertTrue(runInOtherThread(() -> manager.tryWriteLock(groupId)).isEmpty());

        // Idempotent close() releases once and clears snapshot().
        writeLease.close();
        writeLease.close();
        assertTrue(manager.snapshot().isEmpty());

        Optional<GroupLockManager.LockLease> readAfterClose = runInOtherThread(() -> {
            Optional<GroupLockManager.LockLease> lease = manager.tryReadLock(groupId);
            lease.ifPresent(GroupLockManager.LockLease::close);
            return lease;
        });
        assertTrue(readAfterClose.isPresent());
        assertTrue(manager.snapshot().isEmpty());
    }

    @Test
    void locksAreIsolatedPerGroupId() {
        GroupLockManager manager = new GroupLockManager();

        try (GroupLockManager.LockLease g1Write = manager.tryWriteLock(1L).orElseThrow();
             GroupLockManager.LockLease g2Write = manager.tryWriteLock(2L).orElseThrow()) {
            List<GroupLockManager.GroupLockStatus> snapshot = manager.snapshot();
            assertEquals(2, snapshot.size());
            assertEquals(1L, snapshot.get(0).groupId());
            assertTrue(snapshot.get(0).writeLocked());
            assertEquals(2L, snapshot.get(1).groupId());
            assertTrue(snapshot.get(1).writeLocked());
            assertFalse(snapshot.get(0).activeReaders() > 0);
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
