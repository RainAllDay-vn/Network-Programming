package com.fileshare.server.transfer;

import com.fileshare.server.storage.GroupPath;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * One upload being received into a private staging file. Bytes are written and hashed as they
 * arrive, so memory use does not depend on the file size.
 */
public final class Upload {

    private final UUID id = UUID.randomUUID();
    private final long groupId;
    private final long userId;
    private final GroupPath path;
    private final long fileSize;
    private final Path staging;
    private final FileChannel channel;
    private final Sha256 hash = new Sha256();
    private long received;
    private String computed;
    private volatile long lastActivity = System.nanoTime();

    public Upload(long groupId, long userId, GroupPath path, long fileSize, Path staging) throws IOException {
        this.groupId = groupId;
        this.userId = userId;
        this.path = path;
        this.fileSize = fileSize;
        this.staging = staging;
        this.channel = FileChannel.open(staging, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    public UUID id() {
        return id;
    }

    public long groupId() {
        return groupId;
    }

    public long userId() {
        return userId;
    }

    public GroupPath path() {
        return path;
    }

    public long fileSize() {
        return fileSize;
    }

    public long received() {
        return received;
    }

    public Path staging() {
        return staging;
    }

    /** Restarts the stall timer. */
    void touch() {
        lastActivity = System.nanoTime();
    }

    public long idleNanos() {
        return System.nanoTime() - lastActivity;
    }

    /** Appends a chunk; returns the abort code if the chunk is unacceptable, otherwise {@code null}. */
    String append(long offset, byte[] data) {
        if (offset != received) {
            return "OFFSET_MISMATCH";
        }
        if (data.length > fileSize - received) {
            return "SIZE_EXCEEDED";
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
        } catch (IOException e) {
            return String.valueOf(e.getMessage()).contains("No space left") ? "STORAGE_FULL" : "INTERNAL_ERROR";
        }
        hash.update(data, data.length);
        received += data.length;
        lastActivity = System.nanoTime();
        return null;
    }

    /** SHA-256 of everything received; call after the last chunk. Repeatable. */
    public String sha256() {
        if (computed == null) {
            computed = hash.hex();
        }
        return computed;
    }

    /** Flushes the staging file to disk before it is published. */
    public void seal() throws IOException {
        if (channel.isOpen()) {
            channel.force(true);
            channel.close();
        }
    }

    public void discard() {
        try {
            channel.close();
            Files.deleteIfExists(staging);
        } catch (IOException e) {
            System.err.println("[SERVER ERROR] Cannot discard " + staging + ": " + e.getMessage());
        }
    }
}
