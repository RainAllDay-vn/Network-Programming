package com.fileshare.server.transfer;

import java.time.Duration;
import java.util.UUID;

/**
 * The single upload a connection may have. Chunks arrive on the session thread while the stall
 * watchdog runs on another, so every access is synchronized.
 */
public final class UploadSlot {

    /** An upload that ended abnormally and why. */
    public record Aborted(UUID transferId, String code) {
    }

    private Upload upload;

    public synchronized boolean isBusy() {
        return upload != null;
    }

    public synchronized void put(Upload next) {
        if (upload != null) {
            throw new IllegalStateException("An upload is already active");
        }
        next.touch();
        upload = next;
    }

    /** Removes and returns the upload with this id, or {@code null}. */
    public synchronized Upload take(UUID transferId) {
        if (upload == null || !upload.id().equals(transferId)) {
            return null;
        }
        Upload taken = upload;
        upload = null;
        return taken;
    }

    /** True if this chunk belongs to the active upload. */
    public synchronized boolean owns(UUID transferId) {
        return upload != null && upload.id().equals(transferId);
    }

    /** Appends a chunk; a bad chunk ends the upload. */
    public synchronized Aborted append(UUID transferId, long offset, byte[] data) {
        if (!owns(transferId)) {
            return new Aborted(transferId, "TRANSFER_NOT_FOUND");
        }
        String problem = upload.append(offset, data);
        return problem == null ? null : end(problem);
    }

    public synchronized Aborted expire(Duration limit) {
        return upload != null && upload.idleNanos() > limit.toNanos() ? end("TRANSFER_TIMEOUT") : null;
    }

    public synchronized void discard() {
        if (upload != null) {
            upload.discard();
            upload = null;
        }
    }

    private Aborted end(String code) {
        Aborted aborted = new Aborted(upload.id(), code);
        discard();
        return aborted;
    }
}
