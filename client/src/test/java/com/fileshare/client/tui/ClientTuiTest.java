package com.fileshare.client.tui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.LtvCodec;
import com.fileshare.client.net.LtvFrame;
import com.fileshare.client.net.ServerConnection;
import com.fileshare.client.net.WireLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientTuiTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        WireLogger.setSink(line -> {
        });
    }

    @AfterEach
    void tearDown() {
        WireLogger.resetSink();
    }

    @Test
    void handlesHelpEventsInvalidUsageWhenDisconnectedAndCleanQuit() throws Exception {
        String commands = String.join("\n",
                "help",
                "events",
                "connect 127.0.0.1 notaport",
                "connect 127.0.0.1 70000",
                "register alice secret Alice",
                "cd /docs",
                "unknown",
                "boguscmd",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);
        tui.clientState().recordNotification("JOIN_ACCEPTED", "[NOTIFICATION] Joined #1");

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                System.setOut(origOut);
            }
        }

        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("File Sharing Client (TUI) | Protocol: v2 LTV over pure TCP"));
        assertTrue(out.contains("Menu:"));
        assertFalse(out.contains("6  | unknown"));
        assertTrue(out.contains("events"));
        assertTrue(out.contains("search"));
        assertTrue(out.contains("myrequests"));
        assertTrue(out.contains("jcancel"));
        assertTrue(out.contains("kick"));
        assertTrue(out.contains("transferadmin"));
        assertTrue(out.contains("gupdate"));
        assertTrue(out.contains("gdelete"));
        assertTrue(out.contains("mv"));
        assertTrue(out.contains("passwd"));
        assertTrue(out.contains("sync"));
        assertTrue(out.contains("dabort"));
        assertTrue(out.contains("Recent Notifications (1) | lastEventId=0 | Cached Groups=0"));
        assertTrue(out.contains("[NOTIFICATION] Joined #1"));
        assertTrue(out.contains("[CLIENT ERROR] Invalid port: notaport"));
        assertTrue(out.contains("[CLIENT ERROR] port must be between 1 and 65535."));
        assertTrue(out.contains("[CLIENT] Not connected. Run '1' or 'connect' first."));
        assertTrue(out.contains("[CLIENT] Unknown option 'unknown'. Type 'help' for menu."));
        assertTrue(out.contains("[CLIENT] Unknown option 'boguscmd'. Type 'help' for menu."));
        assertTrue(out.contains("[CLIENT] Bye."));
        assertFalse(out.contains("\u001B["), "Non-TTY plain mode must not emit ANSI escape sequences");
        assertFalse(conn.isConnected());
    }

    @Test
    void handlesCdWithoutActiveGroupWhenConnectedAndCleanQuitDisconnects() throws Exception {
        ServerSocket ss = new ServerSocket(0);
        int port = ss.getLocalPort();
        CompletableFuture<Void> acceptedAndClosed = new CompletableFuture<>();
        Thread acceptThread = new Thread(() -> {
            try (Socket sock = ss.accept()) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();
                Envelope helloReq = JsonCodec.fromFrame(LtvCodec.readFrame(in));
                ObjectNode helloOk = JsonCodec.newObject()
                        .put("protocolVersion", 2)
                        .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                        .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                        .put("maxUploadBytes", 104_857_600L);
                LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(helloReq.reqId(), helloOk)));
                while (in.read() != -1) {
                    // discard until EOF
                }
                acceptedAndClosed.complete(null);
            } catch (Throwable t) {
                acceptedAndClosed.completeExceptionally(t);
            }
        }, "client-tui-stub-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();

        String commands = String.join("\n",
                "connect 127.0.0.1 " + port,
                "cd /reports",
                "events",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                try {
                    ss.close();
                } finally {
                    System.setOut(origOut);
                }
            }
        }

        acceptedAndClosed.get(5, TimeUnit.SECONDS);
        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("[CLIENT] Connected to 127.0.0.1:" + port));
        assertTrue(out.contains("use <groupId>"));
        assertTrue(out.contains("(no notifications received yet)"));
        assertTrue(out.contains("[CLIENT] Bye."));
        assertFalse(out.contains("\u001B["), "Non-TTY plain mode must not emit ANSI escape sequences");
        assertFalse(conn.isConnected());
    }

    @Test
    void executesV2CommandsAutoEventSyncOnLoginAndAsyncDownloadWithAbort() throws Exception {
        Path uploadFile = tempDir.resolve("note.txt");
        byte[] uploadBytes = "hello-v2-client".getBytes(StandardCharsets.UTF_8);
        Files.write(uploadFile, uploadBytes);
        String uploadSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(uploadBytes));
        Path downloadDest = tempDir.resolve("dl.bin");

        UUID uploadTid = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID downloadTid = UUID.fromString("22222222-2222-2222-2222-222222222222");

        List<String> receivedCmds = new ArrayList<>();
        ServerSocket ss = new ServerSocket(0);
        int port = ss.getLocalPort();
        CompletableFuture<Void> serverDone = new CompletableFuture<>();

        Thread serverThread = new Thread(() -> {
            try (Socket sock = ss.accept()) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();

                LtvFrame frame;
                while ((frame = LtvCodec.readFrame(in)) != null) {
                    if (frame.isBinaryChunk()) {
                        continue;
                    }
                    Envelope req = JsonCodec.fromFrame(frame);
                    receivedCmds.add(req.cmd());
                    JsonNode p = req.payload();

                    switch (req.cmd()) {
                        case "HELLO" -> {
                            ObjectNode resp = JsonCodec.newObject()
                                    .put("protocolVersion", 2)
                                    .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                                    .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                                    .put("maxUploadBytes", 104_857_600L);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "AUTH_LOGIN" -> {
                            ObjectNode resp = JsonCodec.newObject()
                                    .put("userId", 10L)
                                    .put("username", "alice")
                                    .put("fullName", "Alice Example");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "EVENT_SYNC" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            ArrayNode arr = resp.putArray("events");
                            if (p.path("afterEventId").asLong() == 0L) {
                                ObjectNode ev = arr.addObject();
                                ev.put("eventId", 5L);
                                ev.put("event", "GROUP_FILE_ADDED");
                                ev.set("payload", JsonCodec.newObject()
                                        .put("groupId", 1L)
                                        .put("path", "/missed.txt")
                                        .put("byUser", "bob")
                                        .put("size", 42L)
                                        .put("sha256", "abc")
                                        .put("overwritten", false));
                                ev.put("createdAt", 1000L);
                                resp.put("latestEventId", 5L);
                            } else {
                                resp.put("latestEventId", p.path("afterEventId").asLong());
                            }
                            resp.put("hasMore", false);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "AUTH_CHANGE_PASSWORD" -> {
                            assertEquals("oldp", p.path("oldPassword").asText());
                            assertEquals("newp", p.path("newPassword").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(
                                    Envelope.ok(req.reqId(), JsonCodec.newObject().put("changed", true))));
                        }
                        case "GROUP_UPDATE" -> {
                            assertEquals(1L, p.path("groupId").asLong());
                            assertEquals("RenamedGroup", p.path("groupName").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L)
                                    .put("groupName", "RenamedGroup")
                                    .put("description", "Updated"))));
                        }
                        case "GROUP_JOIN_MINE" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            ArrayNode reqs = resp.putArray("requests");
                            reqs.addObject()
                                    .put("joinRequestId", 77L)
                                    .put("groupId", 2L)
                                    .put("groupName", "Beta")
                                    .put("message", "hi")
                                    .put("status", "PENDING")
                                    .put("createdAt", 1000L);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "GROUP_JOIN_CANCEL" -> {
                            assertEquals(77L, p.path("joinRequestId").asLong());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("joinRequestId", 77L)
                                    .put("groupId", 2L)
                                    .put("status", "CANCELLED"))));
                        }
                        case "GROUP_KICK" -> {
                            assertEquals(1L, p.path("groupId").asLong());
                            assertEquals(20L, p.path("targetUserId").asLong());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L).put("userId", 20L).put("removed", true))));
                        }
                        case "GROUP_TRANSFER_ADMIN" -> {
                            assertEquals(1L, p.path("groupId").asLong());
                            assertEquals(21L, p.path("targetUserId").asLong());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L).put("previousAdminUserId", 10L).put("newAdminUserId", 21L))));
                        }
                        case "DIR_LIST" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            resp.put("groupId", p.path("groupId").asLong());
                            resp.put("path", p.path("path").asText("/"));
                            resp.putArray("entries");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "FILE_SEARCH" -> {
                            assertEquals("report", p.path("query").asText());
                            ObjectNode resp = JsonCodec.newObject();
                            ArrayNode matches = resp.putArray("matches");
                            matches.addObject()
                                    .put("groupId", 1L)
                                    .put("groupName", "RenamedGroup")
                                    .put("path", "/report.pdf")
                                    .put("isDir", false)
                                    .put("size", 512L)
                                    .put("sha256", "deadbeef")
                                    .put("author", "alice")
                                    .put("modifiedAt", 2000L);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "ENTRY_INFO" -> {
                            assertEquals("/report.pdf", p.path("path").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L)
                                    .put("path", "/report.pdf")
                                    .put("isDir", false)
                                    .put("size", 512L)
                                    .put("sha256", "deadbeef")
                                    .put("author", "alice")
                                    .put("modifiedAt", 2000L))));
                        }
                        case "ENTRY_RENAME" -> {
                            assertEquals("/report.pdf", p.path("path").asText());
                            assertEquals("summary.pdf", p.path("newName").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L)
                                    .put("oldPath", "/report.pdf")
                                    .put("newPath", "/summary.pdf")
                                    .put("isDir", false)
                                    .put("modifiedAt", 2100L))));
                        }
                        case "ENTRY_MOVE" -> {
                            assertEquals("/summary.pdf", p.path("path").asText());
                            assertEquals("/archive/summary.pdf", p.path("destPath").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L)
                                    .put("oldPath", "/summary.pdf")
                                    .put("newPath", "/archive/summary.pdf")
                                    .put("isDir", false)
                                    .put("modifiedAt", 2200L))));
                        }
                        case "ENTRY_DELETE" -> {
                            assertEquals("/archive/summary.pdf", p.path("path").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L)
                                    .put("path", "/archive/summary.pdf")
                                    .put("isDir", false)
                                    .put("deleted", true)
                                    .put("removedEntries", 1))));
                        }
                        case "FILE_UPLOAD_INIT" -> {
                            assertTrue(p.path("overwrite").asBoolean());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("transferId", uploadTid.toString())
                                    .put("chunkSize", 32768))));
                        }
                        case "FILE_UPLOAD_FINISH" -> {
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L)
                                    .put("path", "/note.txt")
                                    .put("size", uploadBytes.length)
                                    .put("sha256", uploadSha)
                                    .put("author", "alice")
                                    .put("modifiedAt", 2300L)
                                    .put("overwritten", true))));
                        }
                        case "FILE_DOWNLOAD_INIT" -> {
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("transferId", downloadTid.toString())
                                    .put("fileSize", 10_000L)
                                    .put("sha256", "0000")
                                    .put("offset", 0L))));
                            // Send one chunk, then wait for FILE_DOWNLOAD_ABORT instead of completing.
                            LtvCodec.writeFrame(out, LtvFrame.binaryChunk(downloadTid, 0L, new byte[256]));
                        }
                        case "FILE_DOWNLOAD_ABORT" -> {
                            assertEquals(downloadTid.toString(), p.path("transferId").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("transferId", downloadTid.toString())
                                    .put("aborted", true))));
                        }
                        case "GROUP_DELETE" -> {
                            assertEquals(1L, p.path("groupId").asLong());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 1L).put("deleted", true))));
                        }
                        default -> LtvCodec.writeFrame(out, JsonCodec.toFrame(
                                Envelope.error(req.reqId(), "UNKNOWN_COMMAND", "Unexpected: " + req.cmd())));
                    }
                }
                serverDone.complete(null);
            } catch (Throwable t) {
                serverDone.completeExceptionally(t);
            }
        }, "client-tui-v2-stub");
        serverThread.setDaemon(true);
        serverThread.start();

        String commands = String.join("\n",
                "connect 127.0.0.1 " + port,
                "login alice secret",
                "passwd oldp newp",
                "gupdate 1 RenamedGroup Updated",
                "myrequests",
                "jcancel 77",
                "kick 1 20",
                "transferadmin 1 21",
                "use 1",
                "search report",
                "info /report.pdf",
                "rename /report.pdf summary.pdf",
                "mv /summary.pdf /archive/summary.pdf",
                "del /archive/summary.pdf false",
                "upload " + uploadFile + " /note.txt --overwrite",
                "download /",
                "download /big.bin " + downloadDest + " --async",
                "dabort " + downloadTid,
                "sync",
                "gdelete 1",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                try {
                    ss.close();
                } finally {
                    System.setOut(origOut);
                }
            }
        }

        serverDone.get(5, TimeUnit.SECONDS);
        String out = captured.toString(StandardCharsets.UTF_8);

        assertTrue(receivedCmds.contains("HELLO"));
        assertTrue(receivedCmds.contains("AUTH_LOGIN"));
        assertTrue(receivedCmds.contains("EVENT_SYNC"));
        assertTrue(receivedCmds.contains("AUTH_CHANGE_PASSWORD"));
        assertTrue(receivedCmds.contains("GROUP_UPDATE"));
        assertTrue(receivedCmds.contains("GROUP_JOIN_MINE"));
        assertTrue(receivedCmds.contains("GROUP_JOIN_CANCEL"));
        assertTrue(receivedCmds.contains("GROUP_KICK"));
        assertTrue(receivedCmds.contains("GROUP_TRANSFER_ADMIN"));
        assertTrue(receivedCmds.contains("FILE_SEARCH"));
        assertTrue(receivedCmds.contains("ENTRY_INFO"));
        assertTrue(receivedCmds.contains("ENTRY_RENAME"));
        assertTrue(receivedCmds.contains("ENTRY_MOVE"));
        assertTrue(receivedCmds.contains("ENTRY_DELETE"));
        assertTrue(receivedCmds.contains("FILE_UPLOAD_INIT"));
        assertTrue(receivedCmds.contains("FILE_UPLOAD_FINISH"));
        assertTrue(receivedCmds.contains("FILE_DOWNLOAD_INIT"));
        assertTrue(receivedCmds.contains("FILE_DOWNLOAD_ABORT"));
        assertTrue(receivedCmds.contains("GROUP_DELETE"));

        assertTrue(out.contains("/missed.txt"));
        assertTrue(out.contains("[CLIENT ERROR] Cannot infer local filename for directory path '/'"));
        assertTrue(out.contains("overwritten=true"));
        assertTrue(out.contains(downloadTid.toString()));
        assertTrue(out.contains("TRANSFER_ABORTED"));
        assertEquals(5L, tui.clientState().lastEventId());
    }

    @Test
    void reconnectToSameEndpointPreservesWatermarkAndDifferentEndpointResetsWatermarks() throws Exception {
        List<Long> syncAfterIds = new ArrayList<>();
        ServerSocket ssA = new ServerSocket(0);
        ServerSocket ssB = new ServerSocket(0);
        int portA = ssA.getLocalPort();
        int portB = ssB.getLocalPort();
        CompletableFuture<Void> serverADone = new CompletableFuture<>();
        CompletableFuture<Void> serverBDone = new CompletableFuture<>();

        Thread threadA = new Thread(() -> {
            try {
                for (int connIdx = 0; connIdx < 2; connIdx++) {
                    final int idx = connIdx;
                    try (Socket sock = ssA.accept()) {
                        serveEndpointLoop(sock, syncAfterIds, idx == 0 ? 5L : 0L);
                    }
                }
                serverADone.complete(null);
            } catch (Throwable t) {
                serverADone.completeExceptionally(t);
            }
        }, "tui-endpoint-A");
        threadA.setDaemon(true);
        threadA.start();

        Thread threadB = new Thread(() -> {
            try (Socket sock = ssB.accept()) {
                serveEndpointLoop(sock, syncAfterIds, 0L);
                serverBDone.complete(null);
            } catch (Throwable t) {
                serverBDone.completeExceptionally(t);
            }
        }, "tui-endpoint-B");
        threadB.setDaemon(true);
        threadB.start();

        String commands = String.join("\n",
                "connect 127.0.0.1 " + portA,
                "login alice secret",
                "disconnect",
                "connect 127.0.0.1 " + portA,
                "login alice secret",
                "disconnect",
                "connect 127.0.0.1 " + portB,
                "login alice secret",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                try {
                    ssA.close();
                    ssB.close();
                } finally {
                    System.setOut(origOut);
                }
            }
        }

        serverADone.get(5, TimeUnit.SECONDS);
        serverBDone.get(5, TimeUnit.SECONDS);
        assertEquals(List.of(0L, 5L, 0L), syncAfterIds);
        assertEquals(0L, tui.clientState().lastEventId());
    }

    private static void serveEndpointLoop(Socket sock, List<Long> syncAfterIds, long seededEventId) throws IOException {
        InputStream in = sock.getInputStream();
        OutputStream out = sock.getOutputStream();
        LtvFrame frame;
        while ((frame = LtvCodec.readFrame(in)) != null) {
            if (frame.isBinaryChunk()) {
                continue;
            }
            Envelope req = JsonCodec.fromFrame(frame);
            JsonNode p = req.payload();
            switch (req.cmd()) {
                case "HELLO" -> {
                    ObjectNode resp = JsonCodec.newObject()
                            .put("protocolVersion", 2)
                            .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                            .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                            .put("maxUploadBytes", 104_857_600L);
                    LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                }
                case "AUTH_LOGIN" -> {
                    ObjectNode resp = JsonCodec.newObject()
                            .put("userId", 10L)
                            .put("username", "alice")
                            .put("fullName", "Alice Example");
                    LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                }
                case "EVENT_SYNC" -> {
                    long after = p.path("afterEventId").asLong();
                    synchronized (syncAfterIds) {
                        syncAfterIds.add(after);
                    }
                    ObjectNode resp = JsonCodec.newObject();
                    ArrayNode arr = resp.putArray("events");
                    if (seededEventId > 0L && after < seededEventId) {
                        ObjectNode ev = arr.addObject();
                        ev.put("eventId", seededEventId);
                        ev.put("event", "GROUP_FILE_ADDED");
                        ev.set("payload", JsonCodec.newObject()
                                .put("groupId", 1L)
                                .put("path", "/missed.txt")
                                .put("byUser", "bob")
                                .put("size", 42L)
                                .put("sha256", "abc")
                                .put("overwritten", false));
                        ev.put("createdAt", 1000L);
                        resp.put("latestEventId", seededEventId);
                    } else {
                        resp.put("latestEventId", after);
                    }
                    resp.put("hasMore", false);
                    LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                }
                default -> LtvCodec.writeFrame(out, JsonCodec.toFrame(
                        Envelope.error(req.reqId(), "UNKNOWN_COMMAND", "Unexpected: " + req.cmd())));
            }
        }
    }

    @Test
    void ansiStyledModeHighlightsImportantPartsLeavesWireLogsUncoloredAndPreservesScrollback() throws Exception {
        ServerSocket ss = new ServerSocket(0);
        int port = ss.getLocalPort();
        List<Long> syncIds = new ArrayList<>();
        Thread serverThread = new Thread(() -> {
            try (Socket sock = ss.accept()) {
                serveEndpointLoop(sock, syncIds, 0L);
            } catch (IOException ignored) {
            }
        }, "tui-ansi-server");
        serverThread.setDaemon(true);
        serverThread.start();

        List<String> observedWireLines = new ArrayList<>();
        WireLogger.setSink(line -> {
            observedWireLines.add(line);
            System.out.println(line);
        });

        String commands = String.join("\n",
                "connect 127.0.0.1 " + port,
                "login alice secret",
                "status",
                "help",
                "clear",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", port, reader, new TuiStyle(true), false);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                ss.close();
                serverThread.join(2_000L);
                System.setOut(origOut);
            }
        }

        String out = captured.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains(TuiStyle.BRIGHT_GREEN));
        assertTrue(out.contains(TuiStyle.BRIGHT_CYAN));
        assertTrue(out.contains("Client Session Status"));

        int clearCount = out.split(java.util.regex.Pattern.quote(TuiStyle.CLEAR_SCREEN), -1).length - 1;
        assertEquals(1, clearCount, "Only manual 'clear' should emit CLEAR_SCREEN; got " + clearCount);

        assertFalse(observedWireLines.isEmpty());
        for (String wireLine : observedWireLines) {
            assertFalse(wireLine.contains("\u001B["), "Wire log must stay default color: " + wireLine);
        }
    }

    @Test
    void sendsEntryCopyAndInviteCommandsWithExactPayloadsAndRendersInviteTables() throws Exception {
        List<String> receivedCmds = new ArrayList<>();
        int[] sentInviteCount = {0};
        ServerSocket ss = new ServerSocket(0);
        int port = ss.getLocalPort();
        CompletableFuture<Void> serverDone = new CompletableFuture<>();

        Thread serverThread = new Thread(() -> {
            try (Socket sock = ss.accept()) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();

                LtvFrame frame;
                while ((frame = LtvCodec.readFrame(in)) != null) {
                    if (frame.isBinaryChunk()) {
                        continue;
                    }
                    Envelope req = JsonCodec.fromFrame(frame);
                    receivedCmds.add(req.cmd());
                    JsonNode p = req.payload();

                    switch (req.cmd()) {
                        case "HELLO" -> {
                            ObjectNode resp = JsonCodec.newObject()
                                    .put("protocolVersion", 2)
                                    .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                                    .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                                    .put("maxUploadBytes", 104_857_600L);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "AUTH_LOGIN" -> {
                            ObjectNode resp = JsonCodec.newObject()
                                    .put("userId", 10L)
                                    .put("username", "alice")
                                    .put("fullName", "Alice Example");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "EVENT_SYNC" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            resp.putArray("events");
                            resp.put("latestEventId", p.path("afterEventId").asLong());
                            resp.put("hasMore", false);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "DIR_LIST" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            resp.put("groupId", p.path("groupId").asLong());
                            resp.put("path", p.path("path").asText("/"));
                            resp.putArray("entries");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "ENTRY_COPY" -> {
                            assertEquals(3L, p.path("groupId").asLong());
                            assertEquals("/summary.pdf", p.path("path").asText());
                            assertEquals("/copy.txt", p.path("destPath").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("groupId", 3L)
                                    .put("srcPath", "/summary.pdf")
                                    .put("destPath", "/copy.txt")
                                    .put("isDir", false)
                                    .put("size", 11L)
                                    .put("sha256", "aa"))));
                        }
                        case "GROUP_INVITE" -> {
                            assertEquals(3L, p.path("groupId").asLong());
                            assertEquals("bob", p.path("username").asText());
                            if (p.path("message").asText().isEmpty()) {
                                sentInviteCount[0]++;
                            } else {
                                assertEquals("Welcome aboard", p.path("message").asText());
                            }
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("inviteId", 5L)
                                    .put("groupId", 3L)
                                    .put("username", "bob")
                                    .put("status", "PENDING"))));
                        }
                        case "GROUP_INVITE_MINE" -> {
                            if (p.has("status")) {
                                assertEquals("PENDING", p.path("status").asText());
                            }
                            ObjectNode resp = JsonCodec.newObject();
                            ArrayNode invites = resp.putArray("invites");
                            invites.addObject()
                                    .put("inviteId", 5L)
                                    .put("groupId", 3L)
                                    .put("groupName", "Gamma")
                                    .put("message", "Welcome")
                                    .put("status", "PENDING")
                                    .put("createdAt", 1000L)
                                    .putNull("respondedAt");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "GROUP_INVITE_RESPOND" -> {
                            assertEquals(5L, p.path("inviteId").asLong());
                            assertEquals("ACCEPT", p.path("decision").asText());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("inviteId", 5L)
                                    .put("groupId", 3L)
                                    .put("status", "ACCEPTED"))));
                        }
                        case "GROUP_INVITE_CANCEL" -> {
                            assertEquals(5L, p.path("inviteId").asLong());
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), JsonCodec.newObject()
                                    .put("inviteId", 5L)
                                    .put("groupId", 3L)
                                    .put("status", "CANCELLED"))));
                        }
                        case "GROUP_INVITE_LIST" -> {
                            assertEquals(3L, p.path("groupId").asLong());
                            if (p.has("status")) {
                                assertEquals("ALL", p.path("status").asText());
                            }
                            ObjectNode resp = JsonCodec.newObject();
                            ArrayNode invites = resp.putArray("invites");
                            invites.addObject()
                                    .put("inviteId", 6L)
                                    .put("inviteeUserId", 11L)
                                    .put("username", "carol")
                                    .put("fullName", "Carol Example")
                                    .put("message", "Please join")
                                    .put("status", "PENDING")
                                    .put("createdAt", 2000L)
                                    .put("respondedAt", 3000L);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        default -> LtvCodec.writeFrame(out, JsonCodec.toFrame(
                                Envelope.error(req.reqId(), "UNKNOWN_COMMAND", "Unexpected: " + req.cmd())));
                    }
                }
                serverDone.complete(null);
            } catch (Throwable t) {
                serverDone.completeExceptionally(t);
            }
        }, "client-tui-copy-invite-stub");
        serverThread.setDaemon(true);
        serverThread.start();

        String commands = String.join("\n",
                "connect 127.0.0.1 " + port,
                "login alice secret",
                "use 3",
                "ginvite 3 bob Welcome aboard",
                "ginvite 3 bob",
                "myinvites",
                "myinvites PENDING",
                "irespond 5 ACCEPT",
                "icancel 5",
                "ginvites",
                "ginvites 3 ALL",
                "cp /summary.pdf /copy.txt",
                "help",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                try {
                    ss.close();
                } finally {
                    System.setOut(origOut);
                }
            }
        }

        serverDone.get(5, TimeUnit.SECONDS);
        String out = captured.toString(StandardCharsets.UTF_8);

        assertTrue(receivedCmds.contains("ENTRY_COPY"));
        assertTrue(receivedCmds.contains("GROUP_INVITE"));
        assertTrue(receivedCmds.contains("GROUP_INVITE_MINE"));
        assertTrue(receivedCmds.contains("GROUP_INVITE_RESPOND"));
        assertTrue(receivedCmds.contains("GROUP_INVITE_CANCEL"));
        assertTrue(receivedCmds.contains("GROUP_INVITE_LIST"));
        assertEquals(1, sentInviteCount[0], "bare 'ginvite 3 bob' must send empty message exactly once");

        assertTrue(out.contains("My Invites (1)"));
        assertTrue(out.contains("Invites for Group #3 (1)"));
        assertTrue(out.contains("Gamma"));
        assertTrue(out.contains("Carol Example"));

        assertTrue(out.contains("cp <path> <destPath>"));
        assertTrue(out.contains("ginvite <gid> <user> [msg]"));
        assertTrue(out.contains("myinvites [status]"));
        assertTrue(out.contains("irespond <inviteId> [DEC]"));
        assertTrue(out.contains("icancel <inviteId>"));
        assertTrue(out.contains("ginvites [gid] [st]"));
        assertFalse(out.contains("Unknown option"), "All new commands must be recognized: " + out);
    }

    @Test
    void rendersCopyAndInviteNotificationsAndInvalidatesCachesOnSync() throws Exception {
        ServerSocket ss = new ServerSocket(0);
        int port = ss.getLocalPort();
        CompletableFuture<Void> serverDone = new CompletableFuture<>();

        Thread serverThread = new Thread(() -> {
            try (Socket sock = ss.accept()) {
                InputStream in = sock.getInputStream();
                OutputStream out = sock.getOutputStream();

                LtvFrame frame;
                while ((frame = LtvCodec.readFrame(in)) != null) {
                    if (frame.isBinaryChunk()) {
                        continue;
                    }
                    Envelope req = JsonCodec.fromFrame(frame);
                    JsonNode p = req.payload();

                    switch (req.cmd()) {
                        case "HELLO" -> {
                            ObjectNode resp = JsonCodec.newObject()
                                    .put("protocolVersion", 2)
                                    .put("maxFrameBytes", LtvFrame.MAX_FRAME_LENGTH)
                                    .put("maxChunkBytes", LtvFrame.MAX_CHUNK_LEN)
                                    .put("maxUploadBytes", 104_857_600L);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "AUTH_LOGIN" -> {
                            ObjectNode resp = JsonCodec.newObject()
                                    .put("userId", 10L)
                                    .put("username", "alice")
                                    .put("fullName", "Alice Example");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "EVENT_SYNC" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            ArrayNode arr = resp.putArray("events");
                            if (p.path("afterEventId").asLong() == 0L) {
                                resp.put("latestEventId", 5L);
                            } else {
                                ObjectNode evCopied = arr.addObject();
                                evCopied.put("eventId", 6L);
                                evCopied.put("event", "GROUP_ENTRY_COPIED");
                                evCopied.set("payload", JsonCodec.newObject()
                                        .put("groupId", 3L)
                                        .put("srcPath", "/summary.pdf")
                                        .put("destPath", "/copy.txt")
                                        .put("isDir", false)
                                        .put("size", 11L)
                                        .put("sha256", "aa")
                                        .put("byUser", "bob"));

                                ObjectNode evReceived = arr.addObject();
                                evReceived.put("eventId", 7L);
                                evReceived.put("event", "INVITE_RECEIVED");
                                evReceived.set("payload", JsonCodec.newObject()
                                        .put("inviteId", 5L)
                                        .put("groupId", 3L)
                                        .put("groupName", "Gamma")
                                        .put("inviterUsername", "bob")
                                        .put("message", "Welcome"));

                                ObjectNode evAccepted = arr.addObject();
                                evAccepted.put("eventId", 8L);
                                evAccepted.put("event", "INVITE_ACCEPTED");
                                evAccepted.set("payload", JsonCodec.newObject()
                                        .put("inviteId", 5L)
                                        .put("groupId", 3L)
                                        .put("groupName", "Gamma")
                                        .put("inviteeUserId", 11L)
                                        .put("inviteeUsername", "carol"));

                                ObjectNode evRejected = arr.addObject();
                                evRejected.put("eventId", 9L);
                                evRejected.put("event", "INVITE_REJECTED");
                                evRejected.set("payload", JsonCodec.newObject()
                                        .put("inviteId", 6L)
                                        .put("groupId", 3L)
                                        .put("groupName", "Gamma")
                                        .put("inviteeUserId", 12L)
                                        .put("inviteeUsername", "dave"));

                                ObjectNode evCancelled = arr.addObject();
                                evCancelled.put("eventId", 10L);
                                evCancelled.put("event", "INVITE_CANCELLED");
                                evCancelled.set("payload", JsonCodec.newObject()
                                        .put("inviteId", 7L)
                                        .put("groupId", 3L)
                                        .put("groupName", "Gamma"));

                                resp.put("latestEventId", 10L);
                            }
                            resp.put("hasMore", false);
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "GROUP_LIST" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            ArrayNode groups = resp.putArray("groups");
                            groups.addObject()
                                    .put("groupId", 3L)
                                    .put("groupName", "Gamma")
                                    .put("description", "Third")
                                    .put("role", "ADMIN")
                                    .put("adminUsername", "alice");
                            groups.addObject()
                                    .put("groupId", 4L)
                                    .put("groupName", "Delta")
                                    .put("description", "Fourth")
                                    .put("role", "MEMBER")
                                    .put("adminUsername", "bob");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        case "DIR_LIST" -> {
                            ObjectNode resp = JsonCodec.newObject();
                            resp.put("groupId", p.path("groupId").asLong());
                            resp.put("path", p.path("path").asText("/"));
                            ArrayNode entries = resp.putArray("entries");
                            entries.addObject()
                                    .put("name", "summary.pdf")
                                    .put("isDir", false)
                                    .put("size", 11L)
                                    .put("modifiedAt", 1000L)
                                    .put("author", "alice");
                            LtvCodec.writeFrame(out, JsonCodec.toFrame(Envelope.ok(req.reqId(), resp)));
                        }
                        default -> LtvCodec.writeFrame(out, JsonCodec.toFrame(
                                Envelope.error(req.reqId(), "UNKNOWN_COMMAND", "Unexpected: " + req.cmd())));
                    }
                }
                serverDone.complete(null);
            } catch (Throwable t) {
                serverDone.completeExceptionally(t);
            }
        }, "client-tui-invite-events-stub");
        serverThread.setDaemon(true);
        serverThread.start();

        String commands = String.join("\n",
                "connect 127.0.0.1 " + port,
                "login alice secret",
                "groups",
                "use 3",
                "sync",
                "quit") + "\n";

        BufferedReader reader = new BufferedReader(new StringReader(commands));
        ServerConnection conn = new ServerConnection();
        ClientTui tui = new ClientTui(conn, "127.0.0.1", 0, reader);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            tui.run();
        } finally {
            try {
                conn.close();
            } finally {
                try {
                    ss.close();
                } finally {
                    System.setOut(origOut);
                }
            }
        }

        serverDone.get(5, TimeUnit.SECONDS);
        String out = captured.toString(StandardCharsets.UTF_8);

        assertTrue(out.contains("[NOTIFICATION] Group #3 file copied '/summary.pdf' -> '/copy.txt' by bob."));
        assertTrue(out.contains("[NOTIFICATION] New invite #5 for group #3 (Gamma) from bob: \"Welcome\""));
        assertTrue(out.contains("[NOTIFICATION] Invite #5 for group #3 (Gamma) was ACCEPTED by carol."));
        assertTrue(out.contains("[NOTIFICATION] Invite #6 for group #3 (Gamma) was REJECTED by dave."));
        assertTrue(out.contains("[NOTIFICATION] Invite #7 for group #3 (Gamma) was cancelled."));

        assertTrue(tui.clientState().cachedGroups().isEmpty(),
                "INVITE_ACCEPTED must invalidate the group cache");
        assertNull(tui.clientState().cachedDirectory(3L, "/"),
                "GROUP_ENTRY_COPIED must invalidate the directory cache");
        assertEquals(10L, tui.clientState().lastEventId());
    }
}
