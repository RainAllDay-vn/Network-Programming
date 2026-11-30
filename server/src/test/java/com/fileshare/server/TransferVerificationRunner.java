package com.fileshare.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.JsonCodec;
import com.fileshare.server.net.LtvFrame;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Random;
import java.util.UUID;

import static com.fileshare.server.TestSupport.check;
import static com.fileshare.server.TestSupport.equal;
import static com.fileshare.server.TestSupport.json;
import static com.fileshare.server.TestSupport.test;

/**
 * Chunked upload, resumable download, group locking, cleanup and operations on real files.
 */
public final class TransferVerificationRunner {

    private static final int LARGE = 32 * 1024 * 1024 + 17;

    private TransferVerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        TestSupport.suite("TRANSFER", storage -> {
            try (var server = new TestSupport.Server(storage);
                 var alice = server.user("alice");
                 var bob = server.user("bob");
                 var eve = server.user("eve")) {
                alice.ok("GROUP_CREATE", json("groupName", "Team"));
                long invite = alice.ok("GROUP_INVITE", json("groupId", 1, "username", "bob")).get("inviteId").asLong();
                bob.ok("GROUP_INVITE_REVIEW", json("inviteId", invite, "decision", "ACCEPT"));
                Path root = storage.resolve("groups/1");
                byte[] data = random(1_000_123);
                byte[] large = random(LARGE);

                test("multi-chunk upload is published only after verification", () -> {
                    UUID id = init(bob, "/a.bin", data.length);
                    bob.fails("TRANSFER_IN_PROGRESS", "FILE_UPLOAD_INIT", upload("/b.bin", 1));
                    bob.fails("TRANSFER_IN_PROGRESS", "FILE_DOWNLOAD_INIT", json("groupId", 1, "filePath", "/a.bin"));
                    chunks(bob, id, data, 0);
                    check(!Files.exists(root.resolve("a.bin")), "not visible before FINISH");
                    JsonNode done = finish(bob, id, sha(data));
                    equal((long) data.length, done.get("size").asLong(), "size");
                    check(!done.has("sha256"), "hash must not be echoed");
                    check(Arrays.equals(data, Files.readAllBytes(root.resolve("a.bin"))), "bytes");
                    equal("bob", alice.event("GROUP_FILE_ADDED").get("byUser").asText(), "event");
                    check(!bob.ok("FILE_INFO", json("groupId", 1, "filePath", "/a.bin")).has("sha256"), "no hash in info");
                });
                test("empty file and large file", () -> {
                    finish(bob, init(bob, "/empty", 0), sha(new byte[0]));
                    equal(0L, Files.size(root.resolve("empty")), "empty");
                    UUID id = init(bob, "/large.bin", large.length);
                    chunks(bob, id, large, 0);
                    finish(bob, id, sha(large));
                    check(Arrays.equals(large, Files.readAllBytes(root.resolve("large.bin"))), "large bytes");
                });
                test("upload init errors", () -> {
                    eve.fails("FORBIDDEN_NOT_MEMBER", "FILE_UPLOAD_INIT", upload("/x", 1));
                    bob.fails("ALREADY_EXISTS", "FILE_UPLOAD_INIT", upload("/A.BIN", 1));
                    bob.fails("NOT_FOUND", "FILE_UPLOAD_INIT", upload("/missing/x", 1));
                    bob.fails("NOT_A_DIRECTORY", "FILE_UPLOAD_INIT", upload("/a.bin/x", 1));
                    bob.fails("INVALID_PATH", "FILE_UPLOAD_INIT", upload("/../x", 1));
                    bob.fails("BAD_REQUEST", "FILE_UPLOAD_INIT", upload("/x", -1));
                    bob.fails("STORAGE_FULL", "FILE_UPLOAD_INIT", upload("/x", Long.MAX_VALUE));
                });
                test("verification failures discard the staging file", () -> {
                    UUID id = init(bob, "/bad", 10);
                    chunks(bob, id, random(10), 0);
                    bob.fails("HASH_MISMATCH", "FILE_UPLOAD_FINISH", json("transferId", id.toString(), "sha256", "0".repeat(64)));
                    bob.fails("TRANSFER_NOT_FOUND", "FILE_UPLOAD_FINISH", json("transferId", id.toString(), "sha256", "0".repeat(64)));
                    id = init(bob, "/bad", 10);
                    bob.fails("SIZE_MISMATCH", "FILE_UPLOAD_FINISH", json("transferId", id.toString(), "sha256", "0".repeat(64)));
                    id = init(bob, "/bad", 10);
                    bob.ok("FILE_UPLOAD_ABORT", json("transferId", id.toString()));
                    bob.fails("TRANSFER_NOT_FOUND", "FILE_UPLOAD_ABORT", json("transferId", id.toString()));
                    check(!Files.exists(root.resolve("bad")), "never published");
                    equal(0L, staged(storage), "staging files");
                });
                test("bad chunks abort once with TRANSFER_ABORTED", () -> {
                    UUID id = init(bob, "/bad", 10);
                    bob.send(LtvFrame.binaryChunk(id, 5, new byte[5]));
                    equal("OFFSET_MISMATCH", bob.event("TRANSFER_ABORTED").get("code").asText(), "offset");
                    bob.send(LtvFrame.binaryChunk(id, 0, new byte[5]));
                    // The ignored chunk produced nothing, so the next message is this response.
                    equal("pong", bob.ok("HEARTBEAT_PING", json()).has("pong") ? "pong" : "", "ping");
                    UUID second = init(bob, "/bad", 10);
                    bob.send(LtvFrame.binaryChunk(second, 0, new byte[11]));
                    equal("SIZE_EXCEEDED", bob.event("TRANSFER_ABORTED").get("code").asText(), "size");
                    equal(0L, staged(storage), "staging files");
                });
                test("disconnect, logout and stall discard an upload", () -> {
                    try (var carol = server.user("carol")) {
                        long id = carol.ok("GROUP_JOIN_REQ", json("groupId", 1)).get("joinRequestId").asLong();
                        alice.ok("GROUP_JOIN_REVIEW", json("joinRequestId", id, "decision", "ACCEPT"));
                        init(carol, "/c", 10);
                    }
                    waitFor(() -> staged(storage) == 0);
                    init(bob, "/c", 10);
                    bob.ok("AUTH_LOGOUT", json());
                    equal(0L, staged(storage), "after logout");
                    bob.ok("AUTH_LOGIN", json("username", "bob", "password", "pass1234"));
                    server.tcp.setStallLimit(Duration.ofSeconds(1));
                    init(bob, "/c", 10);
                    equal("TRANSFER_TIMEOUT", bob.event("TRANSFER_ABORTED").get("code").asText(), "timeout");
                    equal(0L, staged(storage), "after timeout");
                    server.tcp.setStallLimit(Duration.ofSeconds(60));
                });
                test("destination taken during upload", () -> {
                    UUID first = init(bob, "/race", 1);
                    UUID other = init(alice, "/race", 1);
                    chunks(alice, other, new byte[] {1}, 0);
                    finish(alice, other, sha(new byte[] {1}));
                    chunks(bob, first, new byte[] {2}, 0);
                    bob.fails("ALREADY_EXISTS", "FILE_UPLOAD_FINISH", json("transferId", first.toString(), "sha256", sha(new byte[] {2})));
                });
                long fileId = bob.ok("FILE_INFO", json("groupId", 1, "filePath", "/a.bin")).get("fileId").asLong();
                test("download sends the hash once, after the data", () -> {
                    JsonNode init = bob.ok("FILE_DOWNLOAD_INIT", json("groupId", 1, "filePath", "/a.bin"));
                    check(!init.has("sha256"), "no hash in the init response");
                    check(Arrays.equals(data, receive(bob, init, sha(data))), "content");
                });
                test("download resumes from an offset", () -> {
                    int offset = 500_000;
                    JsonNode init = bob.ok("FILE_DOWNLOAD_INIT", resume("/a.bin", offset, fileId));
                    equal((long) offset, init.get("offset").asLong(), "offset");
                    check(Arrays.equals(Arrays.copyOfRange(data, offset, data.length), receive(bob, init, sha(data))), "tail");
                    JsonNode done = bob.ok("FILE_DOWNLOAD_INIT", resume("/a.bin", data.length, fileId));
                    equal(0, receive(bob, done, sha(data)).length, "nothing left");
                });
                test("resume errors", () -> {
                    bob.fails("INVALID_OFFSET", "FILE_DOWNLOAD_INIT", resume("/a.bin", data.length + 1, fileId));
                    bob.fails("FILE_CHANGED", "FILE_DOWNLOAD_INIT", resume("/a.bin", 10, fileId + 999));
                    bob.fails("BAD_REQUEST", "FILE_DOWNLOAD_INIT", json("groupId", 1, "filePath", "/a.bin", "offset", 10));
                    bob.fails("NOT_FOUND", "FILE_DOWNLOAD_INIT", resume("/gone", 10, fileId));
                    eve.fails("FORBIDDEN_NOT_MEMBER", "FILE_DOWNLOAD_INIT", json("groupId", 1, "filePath", "/a.bin"));
                });
                test("changes during a download report LOCK_CONFLICT until it ends", () -> {
                    UUID pending = init(bob, "/during", 1);
                    chunks(bob, pending, new byte[] {7}, 0);
                    var finishPayload = json("transferId", pending.toString(), "sha256", sha(new byte[] {7}));
                    long bobId = bob.ok("ACCOUNT_INFO", json()).get("userId").asLong();
                    try (var reader = server.connect()) {
                        reader.ok("AUTH_LOGIN", json("username", "bob", "password", "pass1234"));
                        // The reader stops consuming, so the server is still streaming.
                        reader.ok("FILE_DOWNLOAD_INIT", json("groupId", 1, "filePath", "/large.bin"));
                        alice.fails("LOCK_CONFLICT", "FILE_DELETE", json("groupId", 1, "filePath", "/large.bin"));
                        alice.fails("LOCK_CONFLICT", "GROUP_KICK", json("groupId", 1, "userId", bobId));
                        bob.fails("LOCK_CONFLICT", "FILE_UPLOAD_FINISH", finishPayload);
                        alice.ok("DIR_LIST", json("groupId", 1, "dirPath", "/"));
                    }
                    waitFor(() -> bob.call("FILE_UPLOAD_FINISH", finishPayload).isOk());
                });
                test("a download that stops progressing is cut off", () -> {
                    server.tcp.setStallLimit(Duration.ofSeconds(1));
                    try (var reader = server.connect()) {
                        reader.ok("AUTH_LOGIN", json("username", "bob", "password", "pass1234"));
                        reader.ok("FILE_DOWNLOAD_INIT", json("groupId", 1, "filePath", "/large.bin"));
                        waitFor(() -> alice.call("DIR_CREATE", json("groupId", 1, "parentPath", "/", "dirName", "free")).isOk());
                    }
                    server.tcp.setStallLimit(Duration.ofSeconds(60));
                });
                test("file copy, rename, move and delete", () -> {
                    long copy = bob.ok("FILE_COPY", move("/a.bin", "/free/a.bin")).get("fileId").asLong();
                    check(copy != fileId, "copy has a new id");
                    check(Arrays.equals(data, receive(bob, bob.ok("FILE_DOWNLOAD_INIT",
                            json("groupId", 1, "filePath", "/free/a.bin")), sha(data))), "copied content");
                    bob.fails("ALREADY_EXISTS", "FILE_COPY", move("/a.bin", "/free/a.bin"));
                    bob.fails("NOT_A_FILE", "FILE_COPY", move("/free", "/free2"));
                    bob.fails("FORBIDDEN_NOT_ADMIN", "FILE_DELETE", json("groupId", 1, "filePath", "/a.bin"));
                    alice.ok("FILE_RENAME", json("groupId", 1, "filePath", "/a.bin", "newName", "A.bin"));
                    check(Files.list(root).anyMatch(p -> p.getFileName().toString().equals("A.bin")), "case change");
                    alice.ok("FILE_MOVE", move("/A.bin", "/free/moved.bin"));
                    equal(fileId, alice.ok("FILE_INFO", json("groupId", 1, "filePath", "/free/moved.bin")).get("fileId").asLong(), "same id");
                    alice.ok("FILE_DELETE", json("groupId", 1, "filePath", "/free/moved.bin"));
                    alice.fails("NOT_FOUND", "FILE_INFO", json("groupId", 1, "filePath", "/free/moved.bin"));
                    finish(bob, init(bob, "/free/moved.bin", 0), sha(new byte[0]));
                    check(bob.ok("FILE_INFO", json("groupId", 1, "filePath", "/free/moved.bin")).get("fileId").asLong() > copy, "ids never reused");
                });
                test("a removed member cannot publish an upload", () -> {
                    UUID id = init(bob, "/late", 1);
                    chunks(bob, id, new byte[] {1}, 0);
                    long bobId = bob.ok("ACCOUNT_INFO", json()).get("userId").asLong();
                    alice.ok("GROUP_KICK", json("groupId", 1, "userId", bobId));
                    bob.fails("FORBIDDEN_NOT_MEMBER", "FILE_UPLOAD_FINISH", json("transferId", id.toString(), "sha256", sha(new byte[] {1})));
                    equal(0L, staged(storage), "staging files");
                });
            }
        });
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode upload(String path, long size) {
        return json("groupId", 1, "path", path, "fileSize", size);
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode resume(String path, long offset, long fileId) {
        return json("groupId", 1, "filePath", path, "offset", offset, "fileId", fileId);
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode move(String from, String to) {
        return json("groupId", 1, "sourcePath", from, "destPath", to);
    }

    private static UUID init(TestSupport.Client client, String path, long size) throws IOException {
        return UUID.fromString(client.ok("FILE_UPLOAD_INIT", upload(path, size)).get("transferId").asText());
    }

    private static void chunks(TestSupport.Client client, UUID id, byte[] data, int from) throws IOException {
        for (int offset = from; offset < data.length; offset += LtvFrame.MAX_CHUNK_LEN) {
            int length = Math.min(LtvFrame.MAX_CHUNK_LEN, data.length - offset);
            client.send(LtvFrame.binaryChunk(id, offset, data, offset, length));
        }
    }

    private static JsonNode finish(TestSupport.Client client, UUID id, String sha256) throws IOException {
        return client.ok("FILE_UPLOAD_FINISH", json("transferId", id.toString(), "sha256", sha256));
    }

    /** Reads chunks until the completion event and checks the hash it carries. */
    private static byte[] receive(TestSupport.Client client, JsonNode init, String sha256) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long expected = init.get("offset").asLong();
        while (true) {
            LtvFrame frame = client.read();
            if (frame.isBinaryChunk()) {
                equal(expected, frame.offset(), "chunk offset");
                out.writeBytes(frame.chunkBytesCopy());
                expected += frame.chunkLen();
            } else {
                Envelope event = JsonCodec.fromFrame(frame);
                if ("FILE_DOWNLOAD_COMPLETE".equals(event.event())) {
                    equal(sha256, event.payload().get("sha256").asText(), "sha256");
                    equal(init.get("fileSize").asLong(), expected, "received size");
                    return out.toByteArray();
                }
            }
        }
    }

    private static byte[] random(int size) {
        byte[] data = new byte[size];
        new Random(size).nextBytes(data);
        return data;
    }

    private static String sha(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long staged(Path storage) throws IOException {
        Path tmp = storage.resolve(".tmp");
        if (!Files.exists(tmp)) {
            return 0;
        }
        try (var files = Files.list(tmp)) {
            return files.count();
        }
    }

    private interface Condition {
        boolean holds() throws IOException;
    }

    private static void waitFor(Condition condition) throws Exception {
        for (int i = 0; i < 100; i++) {
            if (condition.holds()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("condition not reached");
    }
}
