package com.fileshare.server.transfer;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.storage.ActivityLog;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.UUID;

/**
 * Streams a file from the requested offset while holding the group's shared lock, then sends the
 * hash once in {@code FILE_DOWNLOAD_COMPLETE}.
 */
public final class Download implements FollowUp {

    private final ClientSession session;
    private final UUID id = UUID.randomUUID();
    private final FileChannel channel;
    private final GroupLockManager.Held lock;
    private final long size;
    private final long start;
    private final String sha256;
    private final String label;
    private final ActivityLog activity;
    private final String user;
    private long position;
    private boolean released;
    private boolean finished;

    public Download(ClientSession session, FileChannel channel, GroupLockManager.Held lock, long size,
            long start, String sha256, String label, ActivityLog activity) {
        this.session = session;
        this.user = session.username();
        this.channel = channel;
        this.lock = lock;
        this.size = size;
        this.start = start;
        this.position = start;
        this.sha256 = sha256;
        this.label = label;
        this.activity = activity;
    }

    public UUID id() {
        return id;
    }

    @Override
    public void run() throws IOException {
        session.sendingStarted();
        ByteBuffer buffer = ByteBuffer.allocate(LtvFrame.MAX_CHUNK_LEN);
        while (position < size) {
            buffer.clear().limit((int) Math.min(buffer.capacity(), size - position));
            int read;
            try {
                read = channel.read(buffer, position);
            } catch (IOException e) {
                read = -1;
            }
            if (read <= 0) {
                abort();
                return;
            }
            session.sendFrame(LtvFrame.binaryChunk(id, position, buffer.array(), 0, read));
            session.sendingProgressed();
            position += read;
        }
        // Released before the client learns of completion, so its next change cannot conflict.
        release();
        finished = true;
        activity.record(session.connId(), user, "DOWNLOAD_COMPLETE", "OK",
                label + " bytes=" + start + ".." + size);
        ObjectNode payload = JsonCodec.newObject().put("transferId", id.toString()).put("sha256", sha256);
        session.sendEnvelope(Envelope.event("FILE_DOWNLOAD_COMPLETE", payload));
    }

    private void abort() throws IOException {
        release();
        finished = true;
        activity.record(session.connId(), user, "DOWNLOAD_ABORTED", "INTERNAL_ERROR",
                label + " at=" + position);
        ObjectNode payload = JsonCodec.newObject()
                .put("transferId", id.toString())
                .put("code", "INTERNAL_ERROR")
                .put("message", "Cannot read the file.");
        session.sendEnvelope(Envelope.event("TRANSFER_ABORTED", payload));
    }

    @Override
    public void close() {
        session.sendingStopped();
        release();
        if (!finished) {
            finished = true;
            activity.record(session.connId(), user, "DOWNLOAD_INTERRUPTED", "CONNECTION_LOST",
                    label + " sent=" + position + "/" + size);
        }
    }

    /** Runs on the session thread, which is the thread that acquired the lock. */
    private void release() {
        if (!released) {
            released = true;
            lock.close();
            try {
                channel.close();
            } catch (IOException ignored) {
                // The file was only read.
            }
        }
    }
}
