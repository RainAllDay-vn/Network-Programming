package com.fileshare.server.pipeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.storage.ActivityLog;
import com.fileshare.server.storage.Entry;
import com.fileshare.server.storage.FileStore;
import com.fileshare.server.storage.GroupPath;
import com.fileshare.server.transfer.Download;
import com.fileshare.server.transfer.Upload;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Chunked upload into staging with verification before publishing, and resumable download.
 */
final class TransferCommands {

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");

    private final FileStore store;
    private final Access access;
    private final Locks locks;
    private final Paths paths;
    private final Notifier notifier;
    private final ActivityLog activity;

    TransferCommands(FileStore store, Access access, Locks locks, Paths paths, Notifier notifier,
            ActivityLog activity) {
        this.store = store;
        this.access = access;
        this.locks = locks;
        this.paths = paths;
        this.notifier = notifier;
        this.activity = activity;
    }

    void register(RequestRouter router) {
        router.add("FILE_UPLOAD_INIT", this::startUpload);
        router.add("FILE_UPLOAD_FINISH", this::finishUpload);
        router.add("FILE_UPLOAD_ABORT", this::abortUpload);
        router.add("FILE_DOWNLOAD_INIT", this::startDownload);
    }

    private ObjectNode startUpload(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        long fileSize = payload.size("fileSize");
        access.member(groupId, session.userId());
        GroupPath path = paths.readItem(payload, "path");
        Entry parent = paths.folder(groupId, path.parent());
        paths.requireFree(parent, path.name(), null);
        requireIdle(session);
        paths.requireSpace(fileSize);
        Upload upload;
        try {
            upload = new Upload(groupId, session.userId(), path, fileSize, store.newTemporary("upload"));
        } catch (IOException e) {
            throw failure(e);
        }
        session.beginUpload(upload);
        return JsonCodec.newObject()
                .put("transferId", upload.id().toString())
                .put("chunkSize", LtvFrame.MAX_CHUNK_LEN)
                .put("nextOffset", 0);
    }

    private ObjectNode finishUpload(ClientSession session, Payload payload) throws ApiException {
        UUID transferId = transferId(payload);
        String sha256 = payload.text("sha256", 64, 64);
        if (!SHA256.matcher(sha256).matches()) {
            throw new ApiException("BAD_REQUEST", "Field 'sha256' is missing or invalid.");
        }
        Upload upload = take(session, transferId);
        boolean keep = false;
        try {
            if (upload.received() != upload.fileSize()) {
                throw new ApiException("SIZE_MISMATCH", "Received size does not match fileSize.");
            }
            if (!upload.sha256().equals(sha256)) {
                throw new ApiException("HASH_MISMATCH", "SHA-256 verification failed.");
            }
            long groupId = upload.groupId();
            Entry file;
            try (GroupLockManager.Held ignored = locks.write(groupId)) {
                // Permissions and destination may have changed while the bytes were arriving.
                access.member(groupId, session.userId());
                Entry parent = paths.destinationFolder(groupId, upload.path());
                paths.requireFree(parent, upload.path().name(), null);
                upload.seal();
                file = store.publish(parent, upload.path(), upload.staging(), upload.fileSize(), sha256,
                        session.userId());
            } catch (ApiException e) {
                keep = e.code().equals("LOCK_CONFLICT");
                throw e;
            } catch (IOException e) {
                throw failure(e);
            }
            notifier.group(groupId, session, "GROUP_FILE_ADDED", JsonCodec.newObject()
                    .put("groupId", groupId)
                    .put("path", upload.path().toString())
                    .put("byUser", session.username()));
            return JsonCodec.newObject()
                    .put("fileId", file.fileId())
                    .put("path", upload.path().toString())
                    .put("size", file.size());
        } finally {
            if (keep) {
                session.beginUpload(upload);
            } else {
                upload.discard();
            }
        }
    }

    private ObjectNode abortUpload(ClientSession session, Payload payload) throws ApiException {
        UUID transferId = transferId(payload);
        take(session, transferId).discard();
        return JsonCodec.newObject().put("transferId", transferId.toString()).put("aborted", true);
    }

    private ObjectNode startDownload(ClientSession session, Payload payload) throws ApiException {
        long groupId = payload.id("groupId");
        long offset = payload.optionalInteger("offset", 0, Long.MAX_VALUE, 0);
        Long expected = offset > 0 || payload.has("fileId") ? payload.id("fileId") : null;
        access.member(groupId, session.userId());
        GroupPath path = paths.readItem(payload, "filePath");
        requireIdle(session);

        GroupLockManager.Held lock = locks.read(groupId);
        boolean streaming = false;
        try {
            access.member(groupId, session.userId());
            Entry file = paths.file(groupId, path);
            if (expected != null && expected != file.fileId()) {
                throw new ApiException("FILE_CHANGED", "File changed. Restart download.");
            }
            if (offset > file.size()) {
                throw new ApiException("INVALID_OFFSET", "Offset is beyond end of file.");
            }
            FileChannel channel = FileChannel.open(store.diskPath(groupId, path), StandardOpenOption.READ);
            Download download = new Download(session, channel, lock, file.size(), offset, file.sha256(),
                    "group=" + groupId + " path=" + path, activity);
            session.continueWith(download);
            streaming = true;
            return JsonCodec.newObject()
                    .put("transferId", download.id().toString())
                    .put("fileId", file.fileId())
                    .put("fileSize", file.size())
                    .put("offset", offset)
                    .put("chunkSize", LtvFrame.MAX_CHUNK_LEN);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            if (!streaming) {
                lock.close();
            }
        }
    }

    private static void requireIdle(ClientSession session) throws ApiException {
        if (session.hasUpload()) {
            throw new ApiException("TRANSFER_IN_PROGRESS", "Another transfer is active.");
        }
    }

    private static UUID transferId(Payload payload) throws ApiException {
        String text = payload.text("transferId", 36, 36);
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new ApiException("BAD_REQUEST", "Field 'transferId' is missing or invalid.");
        }
    }

    private static Upload take(ClientSession session, UUID transferId) throws ApiException {
        Upload upload = session.takeUpload(transferId);
        if (upload == null) {
            throw new ApiException("TRANSFER_NOT_FOUND", "Transfer does not exist.");
        }
        return upload;
    }

    private static ApiException failure(IOException e) {
        if (Paths.isDiskFull(e)) {
            return Paths.storageFull();
        }
        throw new UncheckedIOException(e);
    }
}
