package com.fileshare.server.storage;

import com.fileshare.server.concurrency.PathLockManager;
import com.fileshare.server.net.ClientSession;
import com.fileshare.server.net.Envelope;
import com.fileshare.server.net.LtvCodec;
import com.fileshare.server.net.LtvFrame;
import com.fileshare.server.net.SessionRegistry;
import com.fileshare.server.net.WireLogger;
import com.fileshare.server.pipeline.RequestRouter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UploadAndDownloadUnitTest {

    @TempDir
    Path tempDir;

    private UserStore userStore;
    private GroupStore groupStore;
    private FileMetadataStore fileMetadataStore;
    private PathLockManager lockManager;
    private UploadStagingManager uploadStagingManager;
    private DownloadStreamer downloadStreamer;
    private UserRecord alice;
    private GroupRecord group;

    @BeforeEach
    void setUp() throws Exception {
        WireLogger.setSink(line -> {
        });
        userStore = new UserStore(tempDir);
        groupStore = new GroupStore(tempDir, userStore);
        fileMetadataStore = new FileMetadataStore(tempDir, groupStore);
        lockManager = new PathLockManager();
        uploadStagingManager = new UploadStagingManager(
                tempDir,
                groupStore,
                fileMetadataStore,
                lockManager,
                UploadStagingManager.DEFAULT_MAX_UPLOAD_BYTES,
                0L,
                0L);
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
    void watchdogCleansUpStalledStagingTempFileAndEmitsTransferFailedAfterIdleTimeout() throws Exception {
        UserStore users = new UserStore(tempDir);
        GroupStore groups = new GroupStore(tempDir, users);
        FileMetadataStore files = new FileMetadataStore(tempDir, groups);
        List<RecordedEvent> emittedEvents = new CopyOnWriteArrayList<>();

        String capturedLog = "";
        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try (UploadStagingManager watchdogManager = new UploadStagingManager(
                tempDir,
                groups,
                files,
                lockManager,
                UploadStagingManager.DEFAULT_MAX_UPLOAD_BYTES,
                150L,
                40L,
                (connId, event) -> emittedEvents.add(new RecordedEvent(connId, event)))) {
            UploadSession session = watchdogManager.initUpload(
                    "conn-stalled", alice.userId(), alice.username(), group.groupId(), "/stalled.bin", 1024L, false);
            assertTrue(Files.exists(session.stagingPath()));
            assertTrue(watchdogManager.hasActiveUpload("conn-stalled"));

            long deadline = System.currentTimeMillis() + 2_000L;
            while (System.currentTimeMillis() < deadline) {
                synchronized (WireLogger.CONSOLE_LOCK) {
                    capturedLog = captured.toString(StandardCharsets.UTF_8);
                }
                if (!watchdogManager.hasActiveUpload("conn-stalled")
                        && Files.notExists(session.stagingPath())
                        && !emittedEvents.isEmpty()
                        && capturedLog.contains("[WATCHDOG] Aborted stalled upload")) {
                    break;
                }
                Thread.sleep(25L);
            }

            assertFalse(watchdogManager.hasActiveUpload("conn-stalled"));
            assertTrue(Files.notExists(session.stagingPath()));
            assertTrue(watchdogManager.activeUploads().isEmpty());
            assertEquals(1, emittedEvents.size());
            RecordedEvent ev = emittedEvents.get(0);
            assertEquals("conn-stalled", ev.connId());
            assertEquals(Envelope.KIND_EVENT, ev.event().kind());
            assertEquals("TRANSFER_FAILED", ev.event().event());
            assertNull(ev.event().eventId());
            assertEquals(session.transferId().toString(), ev.event().payload().get("transferId").asText());
            assertEquals("UPLOAD", ev.event().payload().get("direction").asText());
            assertEquals("TRANSFER_TIMEOUT", ev.event().payload().get("code").asText());
            assertFalse(ev.event().payload().get("message").asText().isBlank());
        } finally {
            System.setOut(origOut);
        }

        assertTrue(capturedLog.contains("[WATCHDOG] Aborted stalled upload"));
    }

    @Test
    void abortConnectionTransfersCleansUpActiveSessionAndTempFile() throws Exception {
        UploadSession session = uploadStagingManager.initUpload(
                "conn-abort", alice.userId(), alice.username(), group.groupId(), "/abort.bin", 16L, false);
        assertTrue(uploadStagingManager.hasActiveUpload("conn-abort"));
        assertTrue(Files.exists(session.stagingPath()));

        uploadStagingManager.abortConnectionTransfers("conn-abort");

        assertFalse(uploadStagingManager.hasActiveUpload("conn-abort"));
        assertTrue(Files.notExists(session.stagingPath()));
        assertTrue(uploadStagingManager.activeUploads().isEmpty());
    }

    @Test
    void finishUploadPreservesStagedFileOnLockConflictAndSucceedsOnRetry() throws Exception {
        byte[] payload = "retry-after-lock-conflict".getBytes(StandardCharsets.UTF_8);
        String expectedSha = sha256Hex(payload);
        UploadSession session = uploadStagingManager.initUpload(
                "conn-retry", alice.userId(), alice.username(), group.groupId(), "/retry.txt", payload.length, false);
        uploadStagingManager.ingestChunk("conn-retry", session.transferId(), 0L, payload);

        try (PathLockManager.LockLease readLock =
                     lockManager.tryReadLock(group.groupId(), "/retry.txt").orElseThrow()) {
            FileMetadataStore.FileStoreException conflict = assertThrows(
                    FileMetadataStore.FileStoreException.class,
                    () -> uploadStagingManager.finishUpload("conn-retry", session.transferId(), expectedSha));
            assertEquals("LOCK_CONFLICT", conflict.errorCode());
            assertTrue(Files.exists(session.stagingPath()));
            assertTrue(uploadStagingManager.hasActiveUpload("conn-retry"));
            assertEquals(1, uploadStagingManager.activeUploads().size());
            assertTrue(Files.notExists(session.destDiskPath()));
        }

        UploadStagingManager.FinishResult result =
                uploadStagingManager.finishUpload("conn-retry", session.transferId(), expectedSha);
        assertFalse(result.overwritten());
        assertEquals("/retry.txt", result.record().relativePath());
        assertEquals(payload.length, result.record().size());
        assertEquals(expectedSha, result.record().sha256());
        assertFalse(uploadStagingManager.hasActiveUpload("conn-retry"));
        assertTrue(uploadStagingManager.activeUploads().isEmpty());
        assertTrue(Files.notExists(session.stagingPath()));
        assertArrayEquals(payload, Files.readAllBytes(session.destDiskPath()));

        // Verify abortUpload also cleans up a finalized session preserved after LOCK_CONFLICT
        UploadSession abortAfterConflict = uploadStagingManager.initUpload(
                "conn-retry-abort", alice.userId(), alice.username(), group.groupId(), "/retry-abort.txt", payload.length, false);
        uploadStagingManager.ingestChunk("conn-retry-abort", abortAfterConflict.transferId(), 0L, payload);
        try (PathLockManager.LockLease readLock =
                     lockManager.tryReadLock(group.groupId(), "/retry-abort.txt").orElseThrow()) {
            FileMetadataStore.FileStoreException conflict = assertThrows(
                    FileMetadataStore.FileStoreException.class,
                    () -> uploadStagingManager.finishUpload("conn-retry-abort", abortAfterConflict.transferId(), expectedSha));
            assertEquals("LOCK_CONFLICT", conflict.errorCode());
            assertTrue(Files.exists(abortAfterConflict.stagingPath()));
        }
        uploadStagingManager.abortUpload("conn-retry-abort", abortAfterConflict.transferId());
        assertFalse(uploadStagingManager.hasActiveUpload("conn-retry-abort"));
        assertTrue(Files.notExists(abortAfterConflict.stagingPath()));
    }

    @Test
    void finishUploadRollsBackOnHashMismatchAndSizeMismatch() throws Exception {
        byte[] payload = "hello-world".getBytes(StandardCharsets.UTF_8);
        UploadSession hashSession = uploadStagingManager.initUpload(
                "conn-hash", alice.userId(), alice.username(), group.groupId(), "/bad-hash.txt", payload.length, false);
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
                "conn-size", alice.userId(), alice.username(), group.groupId(), "/bad-size.txt", 20L, false);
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
    void initUploadAndFinishSupportOverwriteAndRejectDirectoryWithTypeMismatch() throws Exception {
        byte[] v1 = "initial-v1".getBytes(StandardCharsets.UTF_8);
        UploadStagingManager.FinishResult initial = commitFile("conn-v1", "/doc.txt", v1, false);
        assertFalse(initial.overwritten());

        FileMetadataStore.FileStoreException dupEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.initUpload(
                        "conn-dup", alice.userId(), alice.username(), group.groupId(), "/doc.txt", 4L, false));
        assertEquals("ALREADY_EXISTS", dupEx.errorCode());

        byte[] v2 = "updated-v2-payload".getBytes(StandardCharsets.UTF_8);
        UploadStagingManager.FinishResult replaced = commitFile("conn-v2", "/doc.txt", v2, true);
        assertTrue(replaced.overwritten());
        assertEquals(v2.length, replaced.record().size());
        assertEquals(sha256Hex(v2), replaced.record().sha256());
        assertArrayEquals(v2, Files.readAllBytes(fileMetadataStore.resolveSafePath(group.groupId(), "/doc.txt").diskPath()));

        fileMetadataStore.createDirectory(group.groupId(), "/folder", false, alice.username());
        FileMetadataStore.FileStoreException dirOverwriteEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.initUpload(
                        "conn-dir", alice.userId(), alice.username(), group.groupId(), "/folder", 4L, true));
        assertEquals("TYPE_MISMATCH", dirOverwriteEx.errorCode());

        FileMetadataStore.FileStoreException dirNoOverwriteEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.initUpload(
                        "conn-dir-2", alice.userId(), alice.username(), group.groupId(), "/folder", 4L, false));
        assertEquals("TYPE_MISMATCH", dirNoOverwriteEx.errorCode());

        // Finish-time race: target created as directory after initUpload(overwrite=true)
        UploadSession raceDir = uploadStagingManager.initUpload(
                "conn-race-dir", alice.userId(), alice.username(), group.groupId(), "/race-dir", v1.length, true);
        uploadStagingManager.ingestChunk("conn-race-dir", raceDir.transferId(), 0L, v1);
        fileMetadataStore.createDirectory(group.groupId(), "/race-dir", false, alice.username());
        FileMetadataStore.FileStoreException finishDirEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.finishUpload("conn-race-dir", raceDir.transferId(), sha256Hex(v1)));
        assertEquals("TYPE_MISMATCH", finishDirEx.errorCode());
        assertFalse(uploadStagingManager.hasActiveUpload("conn-race-dir"));
        assertTrue(Files.notExists(raceDir.stagingPath()));
    }

    @Test
    void initUploadRejectsFileSizeExceedingMaxUploadBytes() throws Exception {
        try (UploadStagingManager cappedManager = new UploadStagingManager(
                tempDir, groupStore, fileMetadataStore, lockManager, 64L, 0L, 0L)) {
            FileMetadataStore.FileStoreException tooLarge = assertThrows(
                    FileMetadataStore.FileStoreException.class,
                    () -> cappedManager.initUpload(
                            "conn-big", alice.userId(), alice.username(), group.groupId(), "/big.bin", 65L, false));
            assertEquals("FILE_TOO_LARGE", tooLarge.errorCode());
            assertFalse(cappedManager.hasActiveUpload("conn-big"));

            UploadSession atLimit = cappedManager.initUpload(
                    "conn-ok", alice.userId(), alice.username(), group.groupId(), "/limit.bin", 64L, false);
            assertTrue(cappedManager.hasActiveUpload("conn-ok"));
            assertTrue(Files.exists(atLimit.stagingPath()));
        }
    }

    @Test
    void abortGroupUserUploadsEmitsTransferFailedAndCleansUpMatchingGroupUserOnly() throws Exception {
        UserRecord bob = userStore.register("bob", "pass1234", "Bob Member");
        GroupStore.CreateJoinRequestResult joinReq = groupStore.createJoinRequest(bob.userId(), group.groupId(), "hi");
        groupStore.reviewJoinRequest(alice.userId(), joinReq.request().joinRequestId(), "ACCEPT");
        GroupRecord otherGroup = groupStore.createGroup(alice.userId(), "Beta", "Second group");

        List<RecordedEvent> events = new CopyOnWriteArrayList<>();
        uploadStagingManager.setSessionEventEmitter((connId, env) -> events.add(new RecordedEvent(connId, env)));

        UploadSession aliceAlpha = uploadStagingManager.initUpload(
                "conn-a1", alice.userId(), alice.username(), group.groupId(), "/a1.bin", 16L, false);
        UploadSession bobAlpha = uploadStagingManager.initUpload(
                "conn-b1", bob.userId(), bob.username(), group.groupId(), "/b1.bin", 16L, false);
        UploadSession aliceBeta = uploadStagingManager.initUpload(
                "conn-a2", alice.userId(), alice.username(), otherGroup.groupId(), "/a2.bin", 16L, false);

        assertTrue(uploadStagingManager.hasActiveUploadInGroup(group.groupId()));
        int aborted = uploadStagingManager.abortGroupUserUploads(
                group.groupId(), alice.userId(), "TRANSFER_ABORTED", "Kicked from group");
        assertEquals(1, aborted);

        assertFalse(uploadStagingManager.hasActiveUpload("conn-a1"));
        assertTrue(Files.notExists(aliceAlpha.stagingPath()));
        assertTrue(uploadStagingManager.hasActiveUpload("conn-b1"));
        assertTrue(Files.exists(bobAlpha.stagingPath()));
        assertTrue(uploadStagingManager.hasActiveUpload("conn-a2"));
        assertTrue(Files.exists(aliceBeta.stagingPath()));
        assertTrue(uploadStagingManager.hasActiveUploadInGroup(group.groupId()));

        assertEquals(1, events.size());
        RecordedEvent ev = events.get(0);
        assertEquals("conn-a1", ev.connId());
        assertEquals("TRANSFER_FAILED", ev.event().event());
        assertEquals(aliceAlpha.transferId().toString(), ev.event().payload().get("transferId").asText());
        assertEquals("UPLOAD", ev.event().payload().get("direction").asText());
        assertEquals("TRANSFER_ABORTED", ev.event().payload().get("code").asText());
        assertEquals("Kicked from group", ev.event().payload().get("message").asText());
    }

    @Test
    void abortGroupUserUploadsDoesNotAbortCommittedSessionAndPreventsLateFinishCommit() throws Exception {
        byte[] payload = "race-guard-payload".getBytes(StandardCharsets.UTF_8);
        String expectedSha = sha256Hex(payload);
        List<RecordedEvent> events = new CopyOnWriteArrayList<>();
        uploadStagingManager.setSessionEventEmitter((connId, env) -> events.add(new RecordedEvent(connId, env)));

        // Case 1: Session commits while abortGroupUserUploads waits on session monitor
        UploadSession committingSession = uploadStagingManager.initUpload(
                "conn-commit-race", alice.userId(), alice.username(), group.groupId(), "/committed-race.txt", payload.length, false);
        uploadStagingManager.ingestChunk("conn-commit-race", committingSession.transferId(), 0L, payload);

        CountDownLatch monitorEntered = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> abortFuture;
            synchronized (committingSession) {
                abortFuture = executor.submit(() -> uploadStagingManager.abortGroupUserUploads(
                        group.groupId(), alice.userId(), "TRANSFER_ABORTED", "Kicked during commit"));
                monitorEntered.countDown();
                Thread.sleep(40L);
                committingSession.markCommitted();
            }
            assertEquals(0, abortFuture.get(2, TimeUnit.SECONDS));
            assertTrue(events.isEmpty());
            assertTrue(uploadStagingManager.hasActiveUpload("conn-commit-race"));
        } finally {
            executor.shutdownNow();
        }
        uploadStagingManager.abortConnectionTransfers("conn-commit-race");
        assertTrue(events.isEmpty());

        // Case 2: Aborted session cannot subsequently be committed by finishUpload
        UploadSession abortedSession = uploadStagingManager.initUpload(
                "conn-abort-before-finish", alice.userId(), alice.username(), group.groupId(), "/aborted-late.txt", payload.length, false);
        uploadStagingManager.ingestChunk("conn-abort-before-finish", abortedSession.transferId(), 0L, payload);

        int aborted = uploadStagingManager.abortGroupUserUploads(
                group.groupId(), alice.userId(), "TRANSFER_ABORTED", "Kicked before finish");
        assertEquals(1, aborted);
        assertEquals(1, events.size());

        FileMetadataStore.FileStoreException lateFinish = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> uploadStagingManager.finishUpload(
                        "conn-abort-before-finish", abortedSession.transferId(), expectedSha));
        assertEquals("INVALID_TRANSFER", lateFinish.errorCode());
        assertTrue(Files.notExists(abortedSession.destDiskPath()));
        assertTrue(Files.notExists(abortedSession.stagingPath()));
    }

    @Test
    void ingestChunkRejectsInvalidOffset() throws Exception {
        UploadSession session = uploadStagingManager.initUpload(
                "conn-offset", alice.userId(), alice.username(), group.groupId(), "/offset.bin", 10L, false);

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
        commitFile("conn-seed", "/sample.txt", fileBytes, false);
        commitFile("conn-seed-2", "/other.txt", fileBytes, false);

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
                "conn-busy", alice.userId(), alice.username(), group.groupId(), "/in-flight.txt", 32L, false);
        FileMetadataStore.FileStoreException busyEx = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> downloadStreamer.prepareDownload("conn-busy", group.groupId(), "/sample.txt", 0L));
        assertEquals("TRANSFER_IN_PROGRESS", busyEx.errorCode());

        try (PathLockManager.LockLease writeLock =
                     lockManager.tryWriteLock(group.groupId(), "/sample.txt", false).orElseThrow()) {
            assertEquals(1, lockManager.snapshot().size());
            FileMetadataStore.FileStoreException lockEx = runInOtherThread(() -> assertThrows(
                    FileMetadataStore.FileStoreException.class,
                    () -> downloadStreamer.prepareDownload("dl-locked", group.groupId(), "/sample.txt", 0L)));
            assertEquals("LOCK_CONFLICT", lockEx.errorCode());

            // Unrelated sibling path in the same group is NOT blocked by /sample.txt write lock
            try (DownloadStreamer.PreparedDownload otherPrep = runInOtherThread(() ->
                    downloadStreamer.prepareDownload("dl-other", group.groupId(), "/other.txt", 0L))) {
                assertEquals("/other.txt", otherPrep.relativePath());
            }
        }
        assertTrue(lockManager.snapshot().isEmpty());
    }

    @Test
    void downloadStreamerReleasesReadLockWhenPrepareDownloadThrowsNotFound() {
        FileMetadataStore.FileStoreException ex = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> downloadStreamer.prepareDownload("dl-missing", group.groupId(), "/missing.txt", 0L));
        assertEquals("NOT_FOUND", ex.errorCode());
        assertTrue(lockManager.snapshot().isEmpty());

        try (PathLockManager.LockLease writeLock =
                     lockManager.tryWriteLock(group.groupId(), "/missing.txt", false).orElseThrow()) {
            assertEquals(1, lockManager.snapshot().size());
            assertTrue(lockManager.snapshot().get(0).writeLocked());
        }
        assertTrue(lockManager.snapshot().isEmpty());
    }

    @Test
    void downloadStreamerStopsEarlyOnAbortFlagAndReleasesReadLock() throws Exception {
        byte[] bigPayload = new byte[DownloadStreamer.CHUNK_SIZE * 4 + 123];
        Arrays.fill(bigPayload, (byte) 'Z');
        commitFile("conn-big-seed", "/big.bin", bigPayload, false);

        DownloadStreamer slowStreamer = new DownloadStreamer(
                fileMetadataStore, lockManager, uploadStagingManager, 40L);

        SessionRegistry registry = new SessionRegistry();
        EventStore eventStore = new EventStore(tempDir);
        RequestRouter dummyRouter = new RequestRouter(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                eventStore,
                registry);

        try (ServerSocket ss = new ServerSocket(0);
             Socket clientSide = new Socket("127.0.0.1", ss.getLocalPort());
             Socket serverSide = ss.accept()) {
            clientSide.setSoTimeout(3_000);
            ClientSession session = new ClientSession("conn-dl-abort", serverSide, registry, dummyRouter);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<?> sessionFuture = executor.submit(session);
                long regDeadline = System.currentTimeMillis() + 2_000L;
                while (registry.count() == 0 && System.currentTimeMillis() < regDeadline) {
                    Thread.sleep(10L);
                }
                assertEquals(1, registry.count());

                DownloadStreamer.PreparedDownload prep = slowStreamer.prepareDownload(
                        "conn-dl-abort", group.groupId(), "/big.bin", 0L);
                assertEquals(1, lockManager.snapshot().size());

                AtomicBoolean abortedFlag = new AtomicBoolean(false);
                Future<?> streamFuture = executor.submit(() -> {
                    slowStreamer.streamChunks(prep, session, abortedFlag);
                    return null;
                });

                LtvFrame firstChunk = LtvCodec.readFrame(clientSide.getInputStream());
                assertTrue(firstChunk.isBinaryChunk());
                assertEquals(prep.transferId(), firstChunk.transferId());
                assertEquals(0L, firstChunk.offset());

                abortedFlag.set(true);
                streamFuture.get(2, TimeUnit.SECONDS);

                assertTrue(lockManager.snapshot().isEmpty());
                session.close();
                sessionFuture.get(2, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
                registry.closeAll();
            }
        }
    }

    @Test
    void clientSessionClearsInterruptFlagBeforeReusingSharedDownloadExecutor() throws Exception {
        byte[] bigPayload = new byte[DownloadStreamer.CHUNK_SIZE * 4];
        Arrays.fill(bigPayload, (byte) 'K');
        commitFile("conn-seed-pool", "/pooled.bin", bigPayload, false);

        byte[] smallPayload = "clean-second-download".getBytes(StandardCharsets.UTF_8);
        commitFile("conn-seed-small", "/small.txt", smallPayload, false);

        DownloadStreamer slowStreamer = new DownloadStreamer(
                fileMetadataStore, lockManager, uploadStagingManager, 40L);
        SessionRegistry registry = new SessionRegistry();
        EventStore eventStore = new EventStore(tempDir);
        RequestRouter dummyRouter = new RequestRouter(
                userStore,
                groupStore,
                fileMetadataStore,
                lockManager,
                uploadStagingManager,
                eventStore,
                registry);

        ExecutorService sharedSingleThreadPool = Executors.newSingleThreadExecutor();
        ExecutorService sessionExecutor = Executors.newFixedThreadPool(2);
        try (ServerSocket ss1 = new ServerSocket(0);
             Socket client1 = new Socket("127.0.0.1", ss1.getLocalPort());
             Socket server1 = ss1.accept();
             ServerSocket ss2 = new ServerSocket(0);
             Socket client2 = new Socket("127.0.0.1", ss2.getLocalPort());
             Socket server2 = ss2.accept()) {
            client1.setSoTimeout(3_000);
            client2.setSoTimeout(3_000);

            ClientSession session1 = new ClientSession("conn-pool-1", server1, registry, dummyRouter, sharedSingleThreadPool);
            ClientSession session2 = new ClientSession("conn-pool-2", server2, registry, dummyRouter, sharedSingleThreadPool);
            Future<?> sf1 = sessionExecutor.submit(session1);
            Future<?> sf2 = sessionExecutor.submit(session2);
            long deadline = System.currentTimeMillis() + 2_000L;
            while (registry.count() < 2 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals(2, registry.count());

            DownloadStreamer.PreparedDownload prep1 = slowStreamer.prepareDownload(
                    "conn-pool-1", group.groupId(), "/pooled.bin", 0L);
            session1.startAsyncDownload(prep1.transferId(), group.groupId(),
                    aborted -> slowStreamer.streamChunks(prep1, session1, aborted));

            LtvFrame firstChunk = LtvCodec.readFrame(client1.getInputStream());
            assertTrue(firstChunk.isBinaryChunk());
            assertTrue(session1.abortDownload(prep1.transferId()));

            // Reuse the exact same single worker thread for a second download.
            DownloadStreamer.PreparedDownload prep2 = downloadStreamer.prepareDownload(
                    "conn-pool-2", group.groupId(), "/small.txt", 0L);
            AtomicBoolean workerInterruptedOnEntry = new AtomicBoolean(true);
            CountDownLatch secondDone = new CountDownLatch(1);
            session2.startAsyncDownload(prep2.transferId(), group.groupId(), aborted -> {
                workerInterruptedOnEntry.set(Thread.currentThread().isInterrupted());
                downloadStreamer.streamChunks(prep2, session2, aborted);
                secondDone.countDown();
            });

            LtvFrame secondChunk = LtvCodec.readFrame(client2.getInputStream());
            assertTrue(secondChunk.isBinaryChunk());
            assertArrayEquals(smallPayload, secondChunk.chunkBytesCopy());
            assertTrue(secondDone.await(2, TimeUnit.SECONDS));
            assertFalse(workerInterruptedOnEntry.get());

            session1.close();
            session2.close();
            sf1.get(2, TimeUnit.SECONDS);
            sf2.get(2, TimeUnit.SECONDS);
        } finally {
            sharedSingleThreadPool.shutdownNow();
            sessionExecutor.shutdownNow();
            registry.closeAll();
        }
    }

    private UploadStagingManager.FinishResult commitFile(
            String connId, String virtualPath, byte[] data, boolean overwrite) throws Exception {
        UploadSession up = uploadStagingManager.initUpload(
                connId, alice.userId(), alice.username(), group.groupId(), virtualPath, data.length, overwrite);
        if (data.length > 0) {
            uploadStagingManager.ingestChunk(connId, up.transferId(), 0L, data);
        }
        return uploadStagingManager.finishUpload(connId, up.transferId(), sha256Hex(data));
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

    private record RecordedEvent(String connId, Envelope event) {
    }
}
