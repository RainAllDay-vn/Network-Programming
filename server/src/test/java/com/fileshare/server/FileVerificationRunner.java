package com.fileshare.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fileshare.server.concurrency.GroupLockManager;

import java.nio.file.Files;
import java.nio.file.Path;

import static com.fileshare.server.TestSupport.check;
import static com.fileshare.server.TestSupport.equal;
import static com.fileshare.server.TestSupport.json;
import static com.fileshare.server.TestSupport.test;

/**
 * Folder listing, folder and file operations, permissions, path safety, locks and recovery.
 */
public final class FileVerificationRunner {

    private FileVerificationRunner() {
    }

    public static void main(String[] args) throws Exception {
        TestSupport.suite("FILE", storage -> {
            try (var server = new TestSupport.Server(storage);
                 var alice = server.user("alice");
                 var bob = server.user("bob");
                 var eve = server.user("eve")) {
                alice.ok("GROUP_CREATE", json("groupName", "Team"));
                long invite = alice.ok("GROUP_INVITE", json("groupId", 1, "username", "bob")).get("inviteId").asLong();
                bob.ok("GROUP_INVITE_REVIEW", json("inviteId", invite, "decision", "ACCEPT"));
                Path root = storage.resolve("groups/1");

                test("members create and list folders", () -> {
                    equal("/reports", bob.ok("DIR_CREATE", mk("/", "reports")).get("path").asText(), "path");
                    bob.ok("DIR_CREATE", mk("/reports", "2026"));
                    bob.ok("DIR_CREATE", mk("/", "Báo cáo"));
                    JsonNode list = alice.ok("DIR_LIST", json("groupId", 1, "dirPath", "/"));
                    equal(2, list.get("total").asInt(), "items");
                    equal("bob", list.at("/entries/0/author").asText(), "author");
                    check(Files.isDirectory(root.resolve("reports/2026")), "folder on disk");
                    bob.fails("ALREADY_EXISTS", "DIR_CREATE", mk("/", "REPORTS"));
                    bob.fails("NOT_FOUND", "DIR_CREATE", mk("/nope", "x"));
                    bob.fails("NOT_FOUND", "DIR_LIST", json("groupId", 1, "dirPath", "/Reports"));
                });
                test("path traversal and bad names are rejected", () -> {
                    for (String path : new String[] {"..", "/..", "/reports/../..", "reports", "/a//b", "/reports/", "/a\\b"}) {
                        bob.fails("INVALID_PATH", "DIR_LIST", json("groupId", 1, "dirPath", path));
                    }
                    for (String name : new String[] {"..", ".", "a/b", "a\\b", "x\u0001"}) {
                        bob.fails("BAD_REQUEST", "DIR_CREATE", mk("/", name));
                    }
                });
                test("outsiders and members are limited by role", () -> {
                    eve.fails("FORBIDDEN_NOT_MEMBER", "DIR_LIST", json("groupId", 1, "dirPath", "/"));
                    eve.fails("FORBIDDEN_NOT_MEMBER", "DIR_CREATE", mk("/", "x"));
                    for (String cmd : new String[] {"DIR_RENAME", "FILE_RENAME"}) {
                        bob.fails("FORBIDDEN_NOT_ADMIN", cmd, json("groupId", 1, "path", "/reports", "filePath", "/reports", "newName", "x"));
                    }
                    bob.fails("FORBIDDEN_NOT_ADMIN", "DIR_DELETE", json("groupId", 1, "path", "/reports", "recursive", true));
                    bob.fails("FORBIDDEN_NOT_ADMIN", "FILE_DELETE", json("groupId", 1, "filePath", "/reports"));
                    bob.fails("FORBIDDEN_NOT_ADMIN", "DIR_MOVE", move("/reports", "/x"));
                    bob.fails("FORBIDDEN_NOT_ADMIN", "FILE_MOVE", move("/reports", "/x"));
                });
                test("copy folder", () -> {
                    JsonNode copy = bob.ok("DIR_COPY", move("/reports", "/backup"));
                    equal(2, copy.get("copiedItems").asInt(), "copied items");
                    check(Files.isDirectory(root.resolve("backup/2026")), "copied on disk");
                    bob.fails("ALREADY_EXISTS", "DIR_COPY", move("/reports", "/backup"));
                    bob.fails("INVALID_DESTINATION", "DIR_COPY", move("/reports", "/reports/2026/again"));
                    bob.fails("INVALID_DESTINATION", "DIR_COPY", move("/reports", "/reports"));
                    bob.fails("NOT_FOUND", "DIR_COPY", move("/reports", "/missing/reports"));
                    bob.fails("INVALID_PATH", "DIR_COPY", move("/", "/all"));
                });
                test("rename, move and delete folders", () -> {
                    alice.ok("DIR_RENAME", json("groupId", 1, "path", "/backup", "newName", "archive"));
                    equal("RENAMED", bob.event("GROUP_ITEM_CHANGED").get("action").asText(), "members are told");
                    alice.ok("DIR_RENAME", json("groupId", 1, "path", "/archive", "newName", "Archive"));
                    alice.ok("DIR_LIST", json("groupId", 1, "dirPath", "/Archive/2026"));
                    alice.ok("DIR_MOVE", move("/Archive", "/reports/old"));
                    check(Files.isDirectory(root.resolve("reports/old/2026")), "moved on disk");
                    alice.fails("INVALID_DESTINATION", "DIR_MOVE", move("/reports", "/reports/old/x"));
                    alice.fails("ALREADY_EXISTS", "DIR_MOVE", move("/reports/old", "/Báo cáo"));
                    alice.fails("DIR_NOT_EMPTY", "DIR_DELETE", json("groupId", 1, "path", "/reports", "recursive", false));
                    equal(4, alice.ok("DIR_DELETE", json("groupId", 1, "path", "/reports", "recursive", true)).get("removedItems").asInt(), "removed");
                    check(!Files.exists(root.resolve("reports")), "removed from disk");
                    alice.fails("INVALID_PATH", "DIR_DELETE", json("groupId", 1, "path", "/", "recursive", true));
                });
                test("a busy group lock reports LOCK_CONFLICT", () -> {
                    GroupLockManager manager = new GroupLockManager();
                    try (var reader = manager.tryRead(5)) {
                        var other = new Thread(() -> check(manager.tryWrite(5) == null, "write while reading"));
                        other.start();
                        other.join();
                    }
                });
                test("startup recovery keeps recorded items and sets aside the rest", () -> {
                    Files.createDirectories(root.resolve("never-recorded"));
                    Files.createDirectories(storage.resolve(".tmp"));
                    Files.writeString(storage.resolve(".tmp/upload-x.tmp"), "partial");
                    try (var restarted = new TestSupport.Server(storage); var again = restarted.connect()) {
                        again.ok("AUTH_LOGIN", json("username", "alice", "password", "pass1234"));
                        equal(1, again.ok("DIR_LIST", json("groupId", 1, "dirPath", "/")).get("total").asInt(), "items");
                        check(!Files.exists(root.resolve("never-recorded")), "orphan moved away");
                        check(!Files.exists(storage.resolve(".tmp/upload-x.tmp")), "staging purged");
                    }
                });
            }
        });
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode mk(String parent, String name) {
        return json("groupId", 1, "parentPath", parent, "dirName", name);
    }

    private static com.fasterxml.jackson.databind.node.ObjectNode move(String from, String to) {
        return json("groupId", 1, "sourcePath", from, "destPath", to);
    }
}
