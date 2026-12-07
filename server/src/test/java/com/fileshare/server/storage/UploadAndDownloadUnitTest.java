package com.fileshare.server.storage;

import com.fileshare.server.concurrency.GroupLockManager;
import com.fileshare.server.net.WireLogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UploadAndDownloadUnitTest {

    @TempDir
    Path tempDir;

    private GroupLockManager lockManager;
    private UploadStagingManager uploadStagingManager;
    private DownloadStreamer downloadStreamer;
    private UserRecord alice;
    private GroupRecord group;

    @BeforeEach
    void setUp() throws Exception {
        WireLogger.setSink(line -> {
        });
        UserStore userStore = new UserStore(tempDir);
        GroupStore groupStore = new GroupStore(tempDir, userStore);
        FileMetadataStore fileMetadataStore = new FileMetadataStore(tempDir, groupStore);
        lockManager = new GroupLockManager();
        uploadStagingManager = new UploadStagingManager(
                tempDir, groupStore, fileMetadataStore, lockManager, 0L, 0L);
        downloadStreamer = new DownloadStreamer(
                fileMetadataStore, lockManager, uploadStagingManager, 0L);

        alice = userStore.register("alice", "pass1234", "Alice Admin");
        group = groupStore.createGroup(alice.userId(), "Alpha", "Test workspace");
    }

    @AfterEach
    void tearDown() {
        try {
            uploadStagingManager.close();
        } finally {
            WireLogger.resetSink();
        }
    }

    @Test
    void watchdogCleansUpStalledStagingTempFileAfterIdleTimeout() throws Exception {
        UserStore users = new UserStore(tempDir);
        GroupStore groups = new GroupStore(tempDir, users);
        FileMetadataStore files = new FileMetadataStore(tempDir, groups);

        String capturedLog = "";
        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try (UploadStagingManager watchdogManager =
                     new UploadStagingManager(tempDir, groups, files, lockManager, 150L, 40L)) {
            UploadSession session = watchdogManager.initUpload(
                    "conn-stalled", alice.userId(), alice.username(), group.groupId(), "/stalled.bin", 1024L);
            assertTrue(Files.exists(session.stagingPath()));
            assertTrue(watchdogManager.hasActiveUpload("conn-stalled"));

            long deadline = System.currentTimeMillis() + 2_000L;
            while (System.currentTimeMillis() < deadline) {
                synchronized (WireLogger.CONSOLE_LOCK) {
                    capturedLog = captured.toString(StandardCharsets.UTF_8);
                }
                if (!watchdogManager.hasActiveUpload("conn-stalled")
                        && Files.notExists(session.stagingPath())
                        && capturedLog.contains("[WATCHDOG] Aborted stalled upload")) {
                    break;
                }
                Thread.sleep(25L);
            }

            assertFalse(watchdogManager.hasActiveUpload("conn-stalled"));
            assertTrue(Files.notExists(session.stagingPath()));
            assertTrue(watchdogManager.activeUploads().isEmpty());
        } finally {
            System.setOut(origOut);
        }

        assertTrue(capturedLog.contains("[WATCHDOG] Aborted stalled upload"));
    }

    @Test
    void abortConnectionTransfersCleansUpActiveSessionAndTempFile() throws Exception {
        UploadSession session = uploadStagingManager.initUpload(
                "conn-abort", alice.userId(), alice.username(), group.groupId(), "/abort.bin", 16L);
        assertTrue(uploadStagingManager.hasActiveUpload("conn-abort"));
        assertTrue(Files.exists(session.stagingPath()));

        uploadStagingManager.abortConnectionTransfers("conn-abort");

        assertFalse(uploadStagingManager.hasActiveUpload("conn-abort"));
        assertTrue(Files.notExists(session.stagingPath()));
        assertTrue(uploadStagingManager.activeUploads().isEmpty());
    }

    @Test
    void finishUploadRollsBackOnHashMismatchAndSizeMismatch() throws Exception {
        byte[] payload = "hello-world".getBytes(StandardCharsets.UTF_8);
        UploadSession hashSession = uploadStagingManager.initUpload(
                "conn-hash", alice.userId(), alice.username(), group.groupId(), "/bad-hash.txt", payload.length);
        uploadStagingManager.ingestChunk("conn-hash", hashSession.transferId(), 0L, payload);

        FileMetadataStore.FileStoreException hashEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.finishUpload(
                        "conn-hash", hashSession.transferId(), "0".repeat(64)));
        assertEquals("HASH_MISMATCH", hashEx.errorCode());
        assertFalse(uploadStagingManager.hasActiveUpload("conn-hash"));
        assertTrue(Files.notExists(hashSession.stagingPath()));
        assertTrue(Files.notExists(hashSession.destDiskPath()));

        UploadSession sizeSession = uploadStagingManager.initUpload(
                "conn-size", alice.userId(), alice.username(), group.groupId(), "/bad-size.txt", 20L);
        uploadStagingManager.ingestChunk("conn-size", sizeSession.transferId(), 0L, payload);

        FileMetadataStore.FileStoreException sizeEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.finishUpload(
                        "conn-size", sizeSession.transferId(), sha256Hex(payload)));
        assertEquals("SIZE_MISMATCH", sizeEx.errorCode());
        assertFalse(uploadStagingManager.hasActiveUpload("conn-size"));
        assertTrue(Files.notExists(sizeSession.stagingPath()));
        assertTrue(Files.notExists(sizeSession.destDiskPath()));
    }

    @Test
    void ingestChunkRejectsInvalidOffset() throws Exception {
        UploadSession session = uploadStagingManager.initUpload(
                "conn-offset", alice.userId(), alice.username(), group.groupId(), "/offset.bin", 10L);

        FileMetadataStore.FileStoreException initialBadOffset = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.ingestChunk("conn-offset", session.transferId(), 3L, new byte[]{1, 2}));
        assertEquals("INVALID_OFFSET", initialBadOffset.errorCode());

        uploadStagingManager.ingestChunk("conn-offset", session.transferId(), 0L, new byte[]{1, 2, 3});

        FileMetadataStore.FileStoreException gapOffset = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.ingestChunk("conn-offset", session.transferId(), 2L, new byte[]{4}));
        assertEquals("INVALID_OFFSET", gapOffset.errorCode());
    }

    @Test
    void downloadStreamerRejectsInvalidOffsetsActiveUploadAndWriteLockConflict() throws Exception {
        byte[] fileBytes = "download-sample-bytes".getBytes(StandardCharsets.UTF_8);
        commitFile("conn-seed", "/sample.txt", fileBytes);

        FileMetadataStore.FileStoreException negOffset = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> downloadStreamer.prepareDownload("dl-neg", group.groupId(), "/sample.txt", -1L));
        assertEquals("INVALID_OFFSET", negOffset.errorCode());

        FileMetadataStore.FileStoreException pastEnd = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> downloadStreamer.prepareDownload(
                        "dl-eof", group.groupId(), "/sample.txt", fileBytes.length + 1L));
        assertEquals("INVALID_OFFSET", pastEnd.errorCode());
        assertTrue(lockManager.snapshot().isEmpty());

        uploadStagingManager.initUpload(
                "conn-busy", alice.userId(), alice.username(), group.groupId(), "/in-flight.txt", 32L);
        FileMetadataStore.FileStoreException busyEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> downloadStreamer.prepareDownload("conn-busy", group.groupId(), "/sample.txt", 0L));
        assertEquals("TRANSFER_IN_PROGRESS", busyEx.errorCode());

        try (GroupLockManager.LockLease writeLock = lockManager.tryWriteLock(group.groupId()).orElseThrow()) {
            assertEquals(1, lockManager.snapshot().size());
            FileMetadataStore.FileStoreException lockEx = runInOtherThread(() -> assertThrows(
                    FileMetadataStore.FileStoreException.class,
                    () -> downloadStreamer.prepareDownload("dl-locked", group.groupId(), "/sample.txt", 0L)));
            assertEquals("LOCK_CONFLICT", lockEx.errorCode());
        }
    }

    @Test
    void downloadStreamerReleasesReadLockWhenPrepareDownloadThrowsNotFound() {
        FileMetadataStore.FileStoreException ex = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> downloadStreamer.prepareDownload("dl-missing", group.groupId(), "/missing.txt", 0L));
        assertEquals("NOT_FOUND", ex.errorCode());
        assertTrue(lockManager.snapshot().isEmpty());

        try (GroupLockManager.LockLease writeLock = lockManager.tryWriteLock(group.groupId()).orElseThrow()) {
            assertEquals(1, lockManager.snapshot().size());
            assertTrue(lockManager.snapshot().get(0).writeLocked());
        }
        assertTrue(lockManager.snapshot().isEmpty());
    }

    private void commitFile(String connId, String virtualPath, byte[] data) throws Exception {
        UploadSession up = uploadStagingManager.initUpload(
                connId, alice.userId(), alice.username(), group.groupId(), virtualPath, data.length);
        if (data.length > 0) {
            uploadStagingManager.ingestChunk(connId, up.transferId(), 0L, data);
        }
        uploadStagingManager.finishUpload(connId, up.transferId(), sha256Hex(data));
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(bytes));
    }

    private static <T> T runInOtherThread(Callable<T> task) throws ExecutionException, InterruptedException {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            return executor.submit(task).get();
        } finally {
            executor.shutdownNow();
        }
    }
}
