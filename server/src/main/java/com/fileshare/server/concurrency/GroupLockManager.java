package com.fileshare.server.concurrency;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Per-group {@link ReentrantReadWriteLock} manager (Slides 5, 14 & 17 of Slide_HUST.tex).
 *
 * <p>Allows concurrent shared readers while enforcing exclusive write access per group.
 */
public final class GroupLockManager {

    private final ConcurrentHashMap<Long, ReentrantReadWriteLock> groupLocks = new ConcurrentHashMap<>();

    public Optional<LockLease> tryReadLock(long groupId) {
        ReentrantReadWriteLock rw = lockFor(groupId);
        Lock readLock = rw.readLock();
        if (!readLock.tryLock()) {
            return Optional.empty();
        }
        return Optional.of(new LockLease(readLock));
    }

    public Optional<LockLease> tryWriteLock(long groupId) {
        ReentrantReadWriteLock rw = lockFor(groupId);
        Lock writeLock = rw.writeLock();
        if (!writeLock.tryLock()) {
            return Optional.empty();
        }
        return Optional.of(new LockLease(writeLock));
    }

    public List<GroupLockStatus> snapshot() {
        List<GroupLockStatus> result = new ArrayList<>();
        for (Map.Entry<Long, ReentrantReadWriteLock> entry : groupLocks.entrySet()) {
            ReentrantReadWriteLock rw = entry.getValue();
            int readCount = rw.getReadLockCount();
            boolean writeLocked = rw.isWriteLocked();
            if (readCount > 0 || writeLocked) {
                result.add(new GroupLockStatus(entry.getKey(), readCount, writeLocked));
            }
        }
        result.sort(Comparator.comparingLong(GroupLockStatus::groupId));
        return result;
    }

    private ReentrantReadWriteLock lockFor(long groupId) {
        return groupLocks.computeIfAbsent(groupId, id -> new ReentrantReadWriteLock());
    }

    public record GroupLockStatus(long groupId, int activeReaders, boolean writeLocked) {
    }

    /**
     * Idempotent {@link AutoCloseable} handle releasing a held read or write lock.
     */
    public static final class LockLease implements AutoCloseable {
        private final Lock lock;
        private final AtomicBoolean released = new AtomicBoolean(false);

        private LockLease(Lock lock) {
            this.lock = Objects.requireNonNull(lock, "lock");
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                lock.unlock();
            }
        }
    }
}
