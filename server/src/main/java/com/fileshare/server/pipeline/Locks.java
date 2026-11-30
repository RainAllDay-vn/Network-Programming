package com.fileshare.server.pipeline;

import com.fileshare.server.concurrency.GroupLockManager;

/** Turns a busy group lock into the {@code LOCK_CONFLICT} error. */
final class Locks {

    private final GroupLockManager manager;

    Locks(GroupLockManager manager) {
        this.manager = manager;
    }

    GroupLockManager.Held read(long groupId) throws ApiException {
        return require(manager.tryRead(groupId));
    }

    GroupLockManager.Held write(long groupId) throws ApiException {
        return require(manager.tryWrite(groupId));
    }

    private static GroupLockManager.Held require(GroupLockManager.Held held) throws ApiException {
        if (held == null) {
            throw new ApiException("LOCK_CONFLICT", "Resource is busy. Retry later.");
        }
        return held;
    }
}
