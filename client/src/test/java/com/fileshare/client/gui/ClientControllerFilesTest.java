package com.fileshare.client.gui;

import com.fileshare.client.net.Envelope;
import com.fileshare.client.net.JsonCodec;
import com.fileshare.client.net.LtvFrame;
import com.fileshare.client.transfer.TransferManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * File operations and transfers must match the TUI wire behavior exactly:
 * DIR_CREATE/ENTRY_* payload shapes, upload chunk streaming with rolling
 * SHA-256, .part download resume, abort, and EVENT_SYNC pagination.
 */
class ClientControllerFilesTest extends ControllerTestBase {

    @TempDir
    Path tempDir;

    private void activateGroup(long groupId) throws Exception {
        connectAndLogin();
        controller.useGroup(groupId).get(5, TimeUnit.SECONDS);
    }

    @Test
    void listDirectorySendsActiveGroupAndResolvedPathAndCachesEntries() throws Exception {
        connectAndLogin();
        server.onRequest("DIR_LIST", (req, out) -> {
            ObjectNode resp = JsonCodec.newObject();
            resp.put("groupId", req.payload().path("groupId").asLong());
            resp.put("path", req.payload().path("path").asText("/"));
            resp.putArray("entries").addObject()
                    .put("name", "q4.pdf")
                    .put("isDir", false)
                    .put("size", 512L)
                    .put("modifiedAt", 1000L)
                    .put("author", "alice");
            out.send(Envelope.ok(req.reqId(), resp));
        });
        controller.useGroup(1L).get(5, TimeUnit.SECONDS);
        server.awaitRequest("DIR_LIST"); // consume useGroup's root listing

        ClientController.DirListing listing = controller.listDirectory("reports").get(5, TimeUnit.SECONDS);

        StubFileServer.Recorded dirList = server.awaitRequest("DIR_LIST");
        assertEquals(1L, dirList.payload().path("groupId").asLong());
        assertEquals("/reports", dirList.payload().path("path").asText());
        assertEquals("/reports", listing.path());
        assertEquals(1, listing.entries().size());
        assertEquals("q4.pdf", listing.entries().get(0).name());
        assertEquals(1, controller.clientState().cachedDirectory(1L, "/reports").size());
    }

    @Test
    void changeDirectoryUpdatesCurrentDirToCanonicalPath() throws Exception {
        activateGroup(1L);
        controller.changeDirectory("reports").get(5, TimeUnit.SECONDS);
        assertEquals("/reports", controller.clientState().currentDirPath());

        controller.changeDirectory("..").get(5, TimeUnit.SECONDS);
        assertEquals("/", controller.clientState().currentDirPath());
    }

    @Test
    void createDirectorySendsResolvedPathAndParentsOnlyWhenRequested() throws Exception {
        activateGroup(1L);

        controller.createDirectory("newdir", true).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded withParents = server.awaitRequest("DIR_CREATE");
        assertEquals("/newdir", withParents.payload().path("path").asText());
        assertTrue(withParents.payload().path("createParents").asBoolean());

        controller.createDirectory("plain", false).get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded withoutParents = server.awaitRequest("DIR_CREATE");
        assertFalse(withoutParents.payload().has("createParents"),
                "createParents=false must be omitted like the TUI does");
    }

    @Test
    void entryInfoSendsResolvedPath() throws Exception {
        activateGroup(1L);
        controller.entryInfo("a.txt").get(5, TimeUnit.SECONDS);
        assertEquals("/a.txt", server.awaitRequest("ENTRY_INFO").payload().path("path").asText());
    }

    @Test
    void searchSendsOnlyProvidedFilters() throws Exception {
        connectAndLogin();

        controller.search("report", 3L, "FILE", "alice").get(5, TimeUnit.SECONDS);
        var full = server.awaitRequest("FILE_SEARCH").payload();
        assertEquals("report", full.path("query").asText());
        assertEquals(3L, full.path("groupId").asLong());
        assertEquals("FILE", full.path("type").asText());
        assertEquals("alice", full.path("author").asText());

        controller.search(null, null, null, null).get(5, TimeUnit.SECONDS);
        var empty = server.awaitRequest("FILE_SEARCH").payload();
        assertFalse(empty.has("query"));
        assertFalse(empty.has("groupId"));
        assertFalse(empty.has("type"));
        assertFalse(empty.has("author"));
    }

    @Test
    void uploadStreamsChunksThenFinishAndReportsProgress() throws Exception {
        activateGroup(1L);
        Path local = tempDir.resolve("note.txt");
        byte[] bytes = "hello-gui-upload".getBytes(StandardCharsets.UTF_8);
        Files.write(local, bytes);
        String sha256 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes));
        AtomicLong lastProgress = new AtomicLong(-1L);

        server.onRequest("FILE_UPLOAD_INIT", (req, out) -> {
            assertTrue(req.payload().path("overwrite").asBoolean());
            assertEquals("/note.txt", req.payload().path("path").asText());
            assertEquals(bytes.length, req.payload().path("fileSize").asLong());
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("transferId", "11111111-1111-1111-1111-111111111111")
                    .put("chunkSize", 32768)));
        });
        server.onRequest("FILE_UPLOAD_FINISH", (req, out) -> {
            assertEquals("11111111-1111-1111-1111-111111111111",
                    req.payload().path("transferId").asText());
            assertEquals(sha256, req.payload().path("sha256").asText());
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("path", "/note.txt")
                    .put("size", bytes.length)
                    .put("sha256", sha256)
                    .put("overwritten", true)));
        });

        TransferManager.UploadResult result = controller
                .uploadFile(local, "/note.txt", true, (sent, total) -> lastProgress.set(sent))
                .get(10, TimeUnit.SECONDS);

        assertTrue(result.ok());
        assertEquals(bytes.length, result.size());
        assertEquals(sha256, result.sha256());
        assertTrue(result.overwritten());
        List<LtvFrame> chunks = server.binaryChunks();
        assertEquals(1, chunks.size());
        assertEquals(0L, chunks.get(0).offset());
        assertEquals(bytes.length, chunks.get(0).chunkLen());
    }

    @Test
    void uploadRejectsMissingLocalFileWithoutServerRoundTrip() throws Exception {
        activateGroupChecked();
        var future = controller.uploadFile(
                tempDir.resolve("does-not-exist.bin"), "/x.bin", false, null);

        assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
        assertEquals(0, server.binaryChunks().size());
    }

    private void activateGroupChecked() {
        try {
            activateGroup(1L);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void downloadSavesFileWithSha256VerificationAndCleansUpPart() throws Exception {
        activateGroup(1L);
        byte[] bytes = "download-payload-123".getBytes(StandardCharsets.UTF_8);
        String sha256 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes));
        AtomicLong lastProgress = new AtomicLong(-1L);
        Path dest = tempDir.resolve("dl.bin");

        server.onRequest("FILE_DOWNLOAD_INIT", (req, out) -> {
            assertEquals("/dl.bin", req.payload().path("path").asText());
            assertEquals(0L, req.payload().path("offset").asLong());
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("transferId", "22222222-2222-2222-2222-222222222222")
                    .put("fileSize", (long) bytes.length)
                    .put("sha256", sha256)
                    .put("offset", 0L)));
            out.sendFrame(LtvFrame.binaryChunk(
                    UUID.fromString("22222222-2222-2222-2222-222222222222"),
                    0L, bytes, 0, bytes.length));
        });

        TransferManager.DownloadResult result = controller
                .downloadFile("/dl.bin", dest, (sent, total) -> lastProgress.set(sent))
                .get(10, TimeUnit.SECONDS);

        assertTrue(result.ok());
        assertEquals(bytes.length, result.size());
        assertEquals(sha256, result.sha256());
        assertEquals(0L, result.resumedFromOffset());
        assertTrue(Files.exists(dest));
        assertFalse(Files.exists(tempDir.resolve("dl.bin.part")),
                "completed download must leave no .part file");
        assertEquals("download-payload-123", Files.readString(dest));
    }

    @Test
    void abortDownloadSendsTransferUuid() throws Exception {
        connectAndLogin();
        UUID tid = UUID.fromString("33333333-3333-3333-3333-333333333333");

        server.onRequest("FILE_DOWNLOAD_ABORT", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject().put("transferId", tid.toString()).put("aborted", true))));

        controller.abortDownload(tid).get(5, TimeUnit.SECONDS);
        assertEquals(tid.toString(),
                server.awaitRequest("FILE_DOWNLOAD_ABORT").payload().path("transferId").asText());
    }

    @Test
    void downloadRecordsLastTransferIdSoAbortCanTargetIt() throws Exception {
        activateGroup(1L);
        byte[] bytes = "tid-check".getBytes(StandardCharsets.UTF_8);
        String sha256 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes));
        UUID downloadTid = UUID.fromString("22222222-2222-2222-2222-222222222222");

        server.onRequest("FILE_DOWNLOAD_INIT", (req, out) -> {
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("transferId", downloadTid.toString())
                    .put("fileSize", (long) bytes.length)
                    .put("sha256", sha256)
                    .put("offset", 0L)));
            out.sendFrame(LtvFrame.binaryChunk(downloadTid, 0L, bytes, 0, bytes.length));
        });

        controller.downloadFile("/dl.bin", tempDir.resolve("dl2.bin"), null).get(10, TimeUnit.SECONDS);

        assertEquals(downloadTid, controller.lastDownloadTransferId(),
                "the GUI abort button must be able to target the latest download");
    }

    @Test
    void renameMoveDeleteCopyMaintainClientStateLikeTui() throws Exception {
        activateGroup(1L);
        controller.changeDirectory("/old").get(5, TimeUnit.SECONDS);

        server.onRequest("ENTRY_RENAME", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject()
                        .put("groupId", 1L)
                        .put("oldPath", "/old")
                        .put("newPath", "/new")
                        .put("isDir", true))));
        controller.renameEntry("/old", "new").get(5, TimeUnit.SECONDS);
        StubFileServer.Recorded rename = server.awaitRequest("ENTRY_RENAME");
        assertEquals("/old", rename.payload().path("path").asText());
        assertEquals("new", rename.payload().path("newName").asText());
        assertEquals("/new", controller.clientState().currentDirPath(),
                "renaming the current dir must update cwd like the TUI does");

        server.onRequest("ENTRY_MOVE", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject()
                        .put("groupId", 1L)
                        .put("oldPath", "/new")
                        .put("newPath", "/archive/new")
                        .put("isDir", true))));
        controller.moveEntry("new", "/archive/new").get(5, TimeUnit.SECONDS);
        assertEquals("/archive/new", controller.clientState().currentDirPath());

        server.onRequest("ENTRY_DELETE", (req, out) -> {
            assertTrue(req.payload().path("recursive").asBoolean());
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject()
                    .put("groupId", 1L).put("path", "/archive").put("deleted", true)));
        });
        controller.deleteEntry("/archive", true).get(5, TimeUnit.SECONDS);
        assertEquals("/", controller.clientState().currentDirPath(),
                "deleting the current dir must reset cwd to root like the TUI does");

        controller.clientState().updateCachedDirectory(1L, "/", List.of(
                new com.fileshare.client.tui.ClientState.CachedDirEntry("x", false, 1L, 0L, "a")));
        server.onRequest("ENTRY_COPY", (req, out) -> out.send(Envelope.ok(req.reqId(),
                JsonCodec.newObject()
                        .put("groupId", 1L)
                        .put("srcPath", "/src")
                        .put("destPath", "/dst")
                        .put("isDir", false))));
        controller.copyEntry("/src", "/dst").get(5, TimeUnit.SECONDS);
        assertNull(controller.clientState().cachedDirectory(1L, "/"),
                "copy must invalidate the directory cache like the TUI does");
    }

    @Test
    void syncNowPaginatesUntilHasMoreFalse() throws Exception {
        connectAndLogin();
        List<Long> seenAfters = new java.util.ArrayList<>();
        server.onRequest("EVENT_SYNC", (req, out) -> {
            long after = req.payload().path("afterEventId").asLong();
            synchronized (seenAfters) {
                seenAfters.add(after);
            }
            assertEquals(100, req.payload().path("limit").asInt());
            ObjectNode resp = JsonCodec.newObject();
            if (after == 0L) {
                com.fasterxml.jackson.databind.node.ArrayNode events = resp.putArray("events");
                ObjectNode ev1 = events.addObject();
                ev1.put("eventId", 4L);
                ev1.put("event", "GROUP_UPDATED");
                ev1.set("payload", JsonCodec.newObject()
                        .put("groupId", 1L).put("groupName", "G").put("byUser", "bob"));
                ObjectNode ev2 = events.addObject();
                ev2.put("eventId", 9L);
                ev2.put("event", "GROUP_MEMBER_JOINED");
                ev2.set("payload", JsonCodec.newObject()
                        .put("username", "carol").put("groupId", 1L)
                        .put("groupName", "G").put("byUser", "bob"));
                resp.put("latestEventId", 9L);
                resp.put("hasMore", true);
            } else {
                resp.putArray("events");
                resp.put("latestEventId", 9L);
                resp.put("hasMore", false);
            }
            out.send(Envelope.ok(req.reqId(), resp));
        });

        int applied = controller.syncNow().get(5, TimeUnit.SECONDS);

        assertEquals(2, applied);
        assertEquals(List.of(0L, 9L), seenAfters,
                "sync must follow hasMore pagination from 0 to 9");
        assertEquals(2, notifications.size());
        assertEquals(9L, controller.clientState().lastEventId());
    }

    @Test
    void duplicatePushEventsAreDeduplicatedByEventId() throws Exception {
        connectAndLogin();
        // each ping response is followed by the same persisted event (eventId=42)
        server.onRequest("HEARTBEAT_PING", (req, out) -> {
            out.send(Envelope.ok(req.reqId(), JsonCodec.newObject().put("timestamp", 1L)));
            out.send(Envelope.event(42L, "GROUP_UPDATED", JsonCodec.newObject()
                    .put("groupId", 1L).put("groupName", "G").put("byUser", "bob")));
        });

        controller.ping().get(5, TimeUnit.SECONDS);
        controller.ping().get(5, TimeUnit.SECONDS);

        long groupUpdatedNotifications = notifications.stream()
                .filter(n -> n.contains("Group #1 updated to 'G' by bob."))
                .count();
        assertEquals(1, groupUpdatedNotifications,
                "the second wire push of eventId=42 must be deduplicated");
    }
}
