package com.fileshare.server.concurrency;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * One read/write lock per group. Acquisition never waits: a busy lock is reported to the caller
 * so the client receives {@code LOCK_CONFLICT} and can retry.
 */
public final class GroupLockManager {

    private final ConcurrentHashMap<Long, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();

    /** A held lock; must be closed by the thread that acquired it. */
    public interface Held extends AutoCloseable {
        @Override
        void close();
    }

    /** Returns the shared lock, or {@code null} while a change is in progress. */
    public Held tryRead(long groupId) {
        return tryHold(lock(groupId).readLock());
    }

    /** Returns the exclusive lock, or {@code null} while anyone else holds the group. */
    public Held tryWrite(long groupId) {
        return tryHold(lock(groupId).writeLock());
    }

    private ReentrantReadWriteLock lock(long groupId) {
        return locks.computeIfAbsent(groupId, id -> new ReentrantReadWriteLock());
    }

    private static Held tryHold(Lock lock) {
        return lock.tryLock() ? lock::unlock : null;
    }
}
