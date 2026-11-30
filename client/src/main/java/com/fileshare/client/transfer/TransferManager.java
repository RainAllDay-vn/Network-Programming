package com.fileshare.client.transfer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.LtvFrame;
import com.fileshare.client.net.ServerConnection;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Uploads and downloads files in 32 KiB chunks without holding them in memory.
 *
 * <p>Chunks and transfer events arrive on the connection's reader thread and are handed to the
 * calling thread through a bounded queue, so a slow disk slows the TCP stream down.
 */
public final class TransferManager {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration FINISH_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration SILENCE_LIMIT = Duration.ofSeconds(60);
    private static final int LOCK_RETRIES = 30;
    private static final int QUEUE_CAPACITY = 64;

    private final ServerConnection connection;
    private final TransferListener listener;
    private volatile BlockingQueue<Object> inbox;

    public TransferManager(ServerConnection connection, TransferListener listener) {
        this.connection = connection;
        this.listener = listener;
        connection.setBinaryChunkListener(this::deliver);
    }

    /** Receives server events; only transfer events are kept. */
    public void onEvent(Envelope event) {
        if ("FILE_DOWNLOAD_COMPLETE".equals(event.event()) || "TRANSFER_ABORTED".equals(event.event())) {
            deliver(event);
        }
    }

    private void deliver(Object message) {
        BlockingQueue<Object> queue = inbox;
        if (queue == null) {
            return;
        }
        try {
            while (inbox == queue && connection.isConnected()) {
                if (queue.offer(message, 100, TimeUnit.MILLISECONDS)) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- upload

    public void upload(long groupId, Path source, String remotePath) throws IOException {
        if (!Files.isRegularFile(source)) {
            throw new TransferException("LOCAL", "Not a local file: " + source);
        }
        long size = Files.size(source);
        BlockingQueue<Object> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        inbox = queue;
        try (InputStream in = Files.newInputStream(source)) {
            JsonNode init = request("FILE_UPLOAD_INIT", JsonCodec.newObject()
                    .put("groupId", groupId).put("path", remotePath).put("fileSize", size), REQUEST_TIMEOUT);
            UUID transferId = UUID.fromString(init.path("transferId").asText());
            String sha256 = sendChunks(in, size, transferId, queue);
            finish(transferId, sha256);
            listener.report("Upload complete: " + remotePath + " (" + size + " bytes)");
        } finally {
            inbox = null;
        }
    }

    private String sendChunks(InputStream in, long size, UUID transferId, BlockingQueue<Object> queue)
            throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[LtvFrame.MAX_CHUNK_LEN];
        long sent = 0;
        int reported = 0;
        while (sent < size) {
            int wanted = (int) Math.min(buffer.length, size - sent);
            int read;
            try {
                read = in.readNBytes(buffer, 0, wanted);
            } catch (IOException e) {
                abort(transferId);
                throw e;
            }
            if (read < wanted) {
                abort(transferId);
                throw new TransferException("LOCAL", "The local file became shorter while uploading.");
            }
            requireNotAborted(queue, transferId);
            digest.update(buffer, 0, read);
            connection.sendFrame(LtvFrame.binaryChunk(transferId, sent, buffer, 0, read));
            sent += read;
            reported = progress("Uploaded", sent, size, reported);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /** Sends the hash. A busy group keeps the staged upload on the server, so only this is resent. */
    private void finish(UUID transferId, String sha256) throws IOException {
        ObjectNode payload = JsonCodec.newObject().put("transferId", transferId.toString()).put("sha256", sha256);
        for (int attempt = 1; ; attempt++) {
            try {
                request("FILE_UPLOAD_FINISH", payload, FINISH_TIMEOUT);
                return;
            } catch (TransferException e) {
                if (!e.code().equals("LOCK_CONFLICT")) {
                    throw e;
                }
                if (attempt >= LOCK_RETRIES) {
                    abort(transferId);
                    throw e;
                }
                listener.report("Group is busy, retrying in 1 second (" + attempt + "/" + LOCK_RETRIES + ")");
                pause();
            }
        }
    }

    private void requireNotAborted(BlockingQueue<Object> queue, UUID transferId) throws TransferException {
        for (Object message = queue.poll(); message != null; message = queue.poll()) {
            if (message instanceof Envelope event && transferId.toString()
                    .equals(event.payload().path("transferId").asText())) {
                throw new TransferException(event.payload().path("code").asText(),
                        "Server aborted the upload: " + event.payload().path("message").asText());
            }
        }
    }

    private void abort(UUID transferId) throws IOException {
        request("FILE_UPLOAD_ABORT", JsonCodec.newObject().put("transferId", transferId.toString()),
                REQUEST_TIMEOUT);
    }

    // ---- download

    /**
     * Downloads into {@code folder}, continuing from a partial file left by an interrupted
     * download of the same remote file.
     *
     * @return the saved file
     */
    public Path download(long groupId, String remotePath, Path folder) throws IOException {
        String name = remotePath.substring(remotePath.lastIndexOf('/') + 1);
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.contains("\\")) {
            throw new TransferException("LOCAL", "Not a file path: " + remotePath);
        }
        Files.createDirectories(folder);
        String key = HexFormat.of().formatHex(
                sha256().digest(remotePath.getBytes(StandardCharsets.UTF_8)), 0, 6);
        String stem = name.getBytes(StandardCharsets.UTF_8).length > 180 ? "download" : name;
        Path part = folder.resolve(stem + ".g" + groupId + "-" + key + ".part");
        Path meta = folder.resolve(part.getFileName() + ".meta");

        try (FileChannel channel = FileChannel.open(part,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            lock(channel);
            Path saved = receive(groupId, remotePath, channel, part, meta);
            Path target = moveWithoutOverwrite(part, saved.resolveSibling(name));
            Files.deleteIfExists(meta);
            listener.report("Download complete and SHA-256 verified: " + target);
            return target;
        } catch (TransferException e) {
            // Keep the partial file only while it can still be resumed.
            if (e.code().equals("NOT_FOUND") || e.code().equals("HASH_MISMATCH")
                    || (Files.exists(part) && Files.size(part) == 0)) {
                Files.deleteIfExists(part);
                Files.deleteIfExists(meta);
            }
            throw e;
        }
    }

    private Path receive(long groupId, String remotePath, FileChannel channel, Path part, Path meta)
            throws IOException {
        ObjectNode saved = readMeta(meta);
        long offset = 0;
        if (saved != null && saved.path("groupId").asLong() == groupId
                && saved.path("filePath").asText().equals(remotePath)
                && channel.size() <= saved.path("fileSize").asLong()) {
            offset = channel.size();
        }

        BlockingQueue<Object> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        inbox = queue;
        try {
            JsonNode init;
            try {
                init = startDownload(groupId, remotePath, offset, saved);
            } catch (TransferException e) {
                if (offset == 0 || !(e.code().equals("FILE_CHANGED") || e.code().equals("INVALID_OFFSET"))) {
                    throw e;
                }
                listener.report("The file changed on the server; downloading from the beginning.");
                offset = 0;
                init = startDownload(groupId, remotePath, 0, null);
            }
            long size = init.path("fileSize").asLong();
            UUID transferId = UUID.fromString(init.path("transferId").asText());

            channel.truncate(offset);
            Files.writeString(meta, JsonCodec.newObject()
                    .put("groupId", groupId)
                    .put("filePath", remotePath)
                    .put("fileId", init.path("fileId").asLong())
                    .put("fileSize", size)
                    .toString());
            MessageDigest digest = sha256();
            if (offset > 0) {
                listener.report("Resuming at byte " + offset + " of " + size);
                hashExisting(channel, offset, digest);
            }
            try {
                String expected = consume(queue, transferId, channel, offset, size, digest);
                if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) {
                    throw new TransferException("HASH_MISMATCH",
                            "SHA-256 does not match. The partial file was deleted; download again.");
                }
            } catch (TransferException e) {
                throw e;
            } catch (IOException e) {
                // A local write failure: stop the stream the server is still sending.
                connection.disconnect();
                throw e;
            }
            channel.force(true);
            return part;
        } finally {
            inbox = null;
        }
    }

    private JsonNode startDownload(long groupId, String remotePath, long offset, ObjectNode saved)
            throws IOException {
        ObjectNode payload = JsonCodec.newObject()
                .put("groupId", groupId).put("filePath", remotePath).put("offset", offset);
        if (offset > 0) {
            payload.put("fileId", saved.path("fileId").asLong());
        }
        return request("FILE_DOWNLOAD_INIT", payload, REQUEST_TIMEOUT);
    }

    /** Writes chunks until the completion event and returns the hash it carries. */
    private String consume(BlockingQueue<Object> queue, UUID transferId, FileChannel channel, long offset,
            long size, MessageDigest digest) throws IOException {
        long position = offset;
        long lastMessage = System.nanoTime();
        int reported = size == 0 ? 100 : (int) (position * 10 / size) * 10;
        while (true) {
            Object message;
            try {
                message = queue.poll(200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Download interrupted");
            }
            if (message == null) {
                if (!connection.isConnected() || System.nanoTime() - lastMessage > SILENCE_LIMIT.toNanos()) {
                    connection.disconnect();
                    throw new TransferException("INTERRUPTED", "Download interrupted at byte " + position
                            + " of " + size + ". Reconnect, log in and run the same command to resume.");
                }
                continue;
            }
            lastMessage = System.nanoTime();
            if (message instanceof LtvFrame chunk && chunk.transferId().equals(transferId)) {
                if (chunk.offset() != position || chunk.chunkLen() > size - position) {
                    connection.disconnect();
                    throw new TransferException("OFFSET_MISMATCH", "Unexpected chunk offset " + chunk.offset());
                }
                byte[] data = chunk.chunkBytesCopy();
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) {
                    channel.write(buffer, position + buffer.position());
                }
                digest.update(data);
                position += data.length;
                reported = progress("Downloaded", position, size, reported);
            } else if (message instanceof Envelope event
                    && transferId.toString().equals(event.payload().path("transferId").asText())) {
                if ("TRANSFER_ABORTED".equals(event.event())) {
                    throw new TransferException(event.payload().path("code").asText(),
                            "Server aborted the download: " + event.payload().path("message").asText());
                }
                if (position != size) {
                    throw new TransferException("SIZE_MISMATCH",
                            "Received " + position + " of " + size + " bytes. Download again to resume.");
                }
                return event.payload().path("sha256").asText();
            }
        }
    }

    // ---- helpers

    private JsonNode request(String cmd, ObjectNode payload, Duration timeout) throws IOException {
        Envelope response = connection.sendRequest(cmd, payload, timeout);
        if (!response.isOk()) {
            throw new TransferException(response.error().code(),
                    cmd + " failed: " + response.error().code() + " - " + response.error().message());
        }
        return response.payload();
    }

    private int progress(String verb, long done, long total, int lastReported) {
        int percent = (int) (done * 10 / total) * 10;
        if (percent > lastReported) {
            listener.report(verb + " " + percent + "% (" + done + "/" + total + " bytes)");
            return percent;
        }
        return lastReported;
    }

    private static void lock(FileChannel channel) throws IOException {
        try {
            if (channel.tryLock() != null) {
                return;
            }
        } catch (OverlappingFileLockException ignored) {
            // Held by this process.
        }
        throw new TransferException("LOCAL", "Another client is downloading into the same partial file.");
    }

    private static ObjectNode readMeta(Path meta) {
        try {
            return Files.exists(meta) && JsonCodec.mapper().readTree(Files.readString(meta)) instanceof ObjectNode node
                    ? node
                    : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static void hashExisting(FileChannel channel, long length, MessageDigest digest) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(1 << 16);
        long position = 0;
        while (position < length) {
            buffer.clear().limit((int) Math.min(buffer.capacity(), length - position));
            int read = channel.read(buffer, position);
            if (read < 0) {
                throw new IOException("Partial file ended unexpectedly");
            }
            digest.update(buffer.array(), 0, read);
            position += read;
        }
    }

    /** Never replaces an existing local file: adds " (1)", " (2)" and so on. */
    private static Path moveWithoutOverwrite(Path source, Path wanted) throws IOException {
        String name = wanted.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        Path target = wanted;
        for (int i = 1; ; i++) {
            try {
                return Files.move(source, target);
            } catch (FileAlreadyExistsException e) {
                target = wanted.resolveSibling(stem + " (" + i + ")" + extension);
            }
        }
    }

    private static void pause() throws IOException {
        try {
            Thread.sleep(1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted");
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
