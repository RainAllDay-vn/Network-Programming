package com.fileshare.client;

import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.transfer.TransferManager;
import com.fileshare.client.tui.ClientState;
import com.fileshare.client.tui.ClientTui;

import java.io.BufferedReader;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * Verifies Slice 7 (UC9) ClientTui non-blocking live push event feed, notification history,
 * automatic workspace cache refresh, and automatic {@code currentDirPath} tracking on rename/delete.
 */
public final class ClientLiveEventFeedRunner {

    private ClientLiveEventFeedRunner() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: ClientLiveEventFeedRunner <host> <port>");
        }
        String host = args[0];
        int port = Integer.parseInt(args[1]);

        Path workDir = Files.createTempDirectory("client-live-feed-");
        try {
            // Bob runs ClientTui connected to a piped Stdin (simulating user idle at active 'client> ' prompt)
            PipedWriter tuiInWriter = new PipedWriter();
            PipedReader tuiInReader = new PipedReader(tuiInWriter);
            ServerConnection bobConn = new ServerConnection();
            ClientTui bobTui = new ClientTui(bobConn, host, port, new BufferedReader(tuiInReader));

            Thread tuiThread = new Thread(() -> {
                try {
                    bobTui.run();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "bob-tui-runner");
            tuiThread.start();

            try (ServerConnection aliceConn = new ServerConnection()) {
                aliceConn.connect(host, port);
                assertTrue(aliceConn.sendRequest("AUTH_REGISTER", JsonCodec.newObject()
                        .put("username", "alice_live").put("password", "pass1234").put("fullName", "Alice"))
                        .isOk(), "Register Alice");
                assertTrue(aliceConn.sendRequest("AUTH_LOGIN", JsonCodec.newObject()
                        .put("username", "alice_live").put("password", "pass1234")).isOk(), "Login Alice");
                long gid = aliceConn.sendRequest("GROUP_CREATE", JsonCodec.newObject()
                        .put("groupName", "LiveFeedGrp").put("description", "UC9")).payload().path("groupId").asLong();
                assertTrue(aliceConn.sendRequest("DIR_CREATE", JsonCodec.newObject()
                        .put("groupId", gid).put("parentPath", "/").put("dirName", "docs")).isOk(), "Create /docs");

                // Drive Bob's TUI via piped stdin commands while reader blocks at prompt after 'cd /docs'
                tuiInWriter.write("connect " + host + " " + port + "\n");
                tuiInWriter.write("register bob_live pass1234 Bob\n");
                tuiInWriter.write("login bob_live pass1234\n");
                tuiInWriter.write("gjoin " + gid + " hello\n");
                tuiInWriter.flush();

                // Wait until Alice receives JOIN_REQUESTED or sees join request in GROUP_JOIN_LIST
                long joinReqId = waitForPendingJoinRequest(aliceConn, gid);
                assertTrue(aliceConn.sendRequest("GROUP_JOIN_REVIEW", JsonCodec.newObject()
                        .put("joinRequestId", joinReqId).put("decision", "ACCEPT")).isOk(), "Accept Bob");

                // Wait until Bob receives JOIN_ACCEPTED
                waitUntil(() -> bobTui.clientState().recentNotifications().stream()
                        .anyMatch(n -> "JOIN_ACCEPTED".equals(n.eventName())), 5000);

                tuiInWriter.write("use " + gid + "\n");
                tuiInWriter.write("cd /docs\n");
                tuiInWriter.flush();

                waitUntil(() -> "/docs".equals(bobTui.clientState().currentDirPath())
                        && bobTui.clientState().cachedDirectory(gid, "/docs") != null, 5000);

                // While Bob sits idle at 'client> ' prompt inside /docs:
                // 1) Alice uploads /docs/note.txt -> Bob receives GROUP_FILE_ADDED & refreshes cached /docs entries
                Path sample = workDir.resolve("note.txt");
                Files.writeString(sample, "live notification content", StandardCharsets.UTF_8);
                assertTrue(new TransferManager().uploadFile(aliceConn, gid, sample, "/docs/note.txt", null).ok(),
                        "Alice uploads /docs/note.txt");

                waitUntil(() -> {
                    List<ClientState.CachedDirEntry> cached = bobTui.clientState().cachedDirectory(gid, "/docs");
                    return cached != null && cached.stream().anyMatch(e -> "note.txt".equals(e.name()));
                }, 5000);

                // 2) Alice renames /docs -> /archive -> Bob receives GROUP_DIR_RENAMED & auto-updates currentDirPath
                assertTrue(aliceConn.sendRequest("DIR_RENAME", JsonCodec.newObject()
                        .put("groupId", gid).put("path", "/docs").put("newName", "archive")).isOk(),
                        "Alice renames /docs -> /archive");
                waitUntil(() -> "/archive".equals(bobTui.clientState().currentDirPath())
                        && bobTui.clientState().cachedDirectory(gid, "/archive") != null, 5000);

                // 3) Alice deletes /archive -> Bob receives GROUP_DIR_DELETED & auto-resets currentDirPath to '/'
                assertTrue(aliceConn.sendRequest("DIR_DELETE", JsonCodec.newObject()
                        .put("groupId", gid).put("path", "/archive").put("recursive", true)).isOk(),
                        "Alice deletes /archive");
                waitUntil(() -> "/".equals(bobTui.clientState().currentDirPath())
                        && bobTui.clientState().recentNotifications().stream()
                        .anyMatch(n -> "GROUP_DIR_DELETED".equals(n.eventName())), 5000);

                // Verify 'events' command & clean quit even after notifications printed asynchronously at prompt
                tuiInWriter.write("events\n");
                tuiInWriter.write("quit\n");
                tuiInWriter.flush();
                tuiThread.join(5000);
                assertTrue(!tuiThread.isAlive(), "ClientTui exited cleanly");
                System.out.println("=== CLIENT LIVE EVENT FEED TEST PASSED ===");
            }
        } finally {
            deleteRecursively(workDir);
        }
    }

    private static long waitForPendingJoinRequest(ServerConnection aliceConn, long gid) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Envelope list = aliceConn.sendRequest("GROUP_JOIN_LIST", JsonCodec.newObject().put("groupId", gid));
            if (list.isOk() && list.payload() != null && list.payload().path("requests").size() > 0) {
                return list.payload().path("requests").get(0).path("joinRequestId").asLong();
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Timed out waiting for Bob's join request");
    }

    @FunctionalInterface
    private interface Check {
        boolean ok();
    }

    private static void waitUntil(Check check, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (check.ok()) {
                return;
            }
            Thread.sleep(30);
        }
        throw new AssertionError("Condition not met within " + timeoutMs + " ms");
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void deleteRecursively(Path root) throws Exception {
        if (!Files.exists(root)) {
            return;
        }
        try (var walk = Files.walk(root)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
