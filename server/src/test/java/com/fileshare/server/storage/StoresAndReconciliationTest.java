package com.fileshare.server.storage;

import com.fileshare.server.concurrency.GroupLockManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StoresAndReconciliationTest {

    @TempDir
    Path tempDir;

    @Test
    void userStoreRegistersAuthenticatesRejectsCaseInsensitiveDuplicatesAndReloads() throws Exception {
        UserStore store = new UserStore(tempDir);
        UserRecord alice = store.register("Alice_01", "pass1234", "Alice Example");
        assertEquals(1L, alice.userId());
        assertEquals("Alice_01", alice.username());

        UserStore.UserStoreException dupEx = assertThrows(
                UserStore.UserStoreException.class,
                () -> store.register("alice_01", "otherpass", "Another Alice"));
        assertEquals("USERNAME_TAKEN", dupEx.errorCode());

        assertTrue(store.authenticate("ALICE_01", "pass1234").isPresent());
        assertTrue(store.authenticate("alice_01", "wrongpass").isEmpty());
        assertTrue(store.authenticate("nonexistent", "pass1234").isEmpty());

        UserStore reloaded = new UserStore(tempDir);
        assertEquals(1, reloaded.count());
        Optional<UserRecord> found = reloaded.findByUsername("alice_01");
        assertTrue(found.isPresent());
        assertEquals(alice.userId(), found.get().userId());
        assertTrue(reloaded.authenticate("Alice_01", "pass1234").isPresent());

        UserRecord bob = reloaded.register("bob_02", "secret99", "Bob Example");
        assertEquals(2L, bob.userId());
    }

    @Test
    void groupStoreEnforcesCreationJoinReviewAndLeaveRules() throws Exception {
        UserStore users = new UserStore(tempDir);
        UserRecord alice = users.register("alice", "pass1234", "Alice Admin");
        UserRecord bob = users.register("bob", "pass1234", "Bob Member");
        UserRecord charlie = users.register("charlie", "pass1234", "Charlie Applicant");

        GroupStore groups = new GroupStore(tempDir, users);
        GroupRecord alpha = groups.createGroup(alice.userId(), "Team Alpha", "Core workspace");
        assertEquals(1L, alpha.groupId());
        assertEquals(Optional.of(GroupRole.ADMIN), groups.getRole(alpha.groupId(), alice.userId()));
        assertTrue(Files.isDirectory(groups.groupDirectory(alpha.groupId())));

        GroupStore.GroupStoreException dupGroup = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.createGroup(bob.userId(), "team alpha", "Duplicate name"));
        assertEquals("ALREADY_EXISTS", dupGroup.errorCode());

        GroupStore.GroupStoreException alreadyMember = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.createJoinRequest(alice.userId(), alpha.groupId(), "I am admin"));
        assertEquals("ALREADY_MEMBER", alreadyMember.errorCode());

        GroupStore.CreateJoinRequestResult bobReq =
                groups.createJoinRequest(bob.userId(), alpha.groupId(), "Please let me in");
        assertEquals(JoinRequestStatus.PENDING, bobReq.request().status());

        GroupStore.GroupStoreException dupJoin = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.createJoinRequest(bob.userId(), alpha.groupId(), "Second attempt"));
        assertEquals("ALREADY_EXISTS", dupJoin.errorCode());

        GroupStore.CreateJoinRequestResult charlieReq =
                groups.createJoinRequest(charlie.userId(), alpha.groupId(), "Hi team");

        List<GroupStore.JoinRequestSummary> pending =
                groups.listPendingJoinRequests(alice.userId(), alpha.groupId());
        assertEquals(2, pending.size());

        GroupStore.ReviewResult acceptBob =
                groups.reviewJoinRequest(alice.userId(), bobReq.request().joinRequestId(), "ACCEPT");
        assertEquals(JoinRequestStatus.ACCEPTED, acceptBob.request().status());
        assertEquals(Optional.of(GroupRole.MEMBER), groups.getRole(alpha.groupId(), bob.userId()));

        GroupStore.ReviewResult rejectCharlie =
                groups.reviewJoinRequest(alice.userId(), charlieReq.request().joinRequestId(), "REJECT");
        assertEquals(JoinRequestStatus.REJECTED, rejectCharlie.request().status());
        assertTrue(groups.getRole(alpha.groupId(), charlie.userId()).isEmpty());

        GroupStore.GroupStoreException adminLeaveWithMembers = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.leaveGroup(alice.userId(), alpha.groupId()));
        assertEquals("ADMIN_CANNOT_LEAVE", adminLeaveWithMembers.errorCode());

        groups.leaveGroup(bob.userId(), alpha.groupId());
        assertTrue(groups.getRole(alpha.groupId(), bob.userId()).isEmpty());

        // Admin cannot leave even when sole remaining member in current GroupStore implementation.
        GroupStore.GroupStoreException soleAdminLeave = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.leaveGroup(alice.userId(), alpha.groupId()));
        assertEquals("ADMIN_CANNOT_LEAVE", soleAdminLeave.errorCode());

        GroupStore reloaded = new GroupStore(tempDir, users);
        assertTrue(reloaded.findGroup(alpha.groupId()).isPresent());
        assertEquals(Optional.of(GroupRole.ADMIN), reloaded.getRole(alpha.groupId(), alice.userId()));
        assertTrue(reloaded.getRole(alpha.groupId(), bob.userId()).isEmpty());
    }

    @Test
    void fileMetadataStoreBlocksTraversalSupportsNestedDirsRenameDeleteAndStartupReconciliation() throws Exception {
        UserStore users = new UserStore(tempDir);
        UserRecord alice = users.register("alice", "pass1234", "Alice Admin");
        GroupStore groups = new GroupStore(tempDir, users);
        GroupRecord group = groups.createGroup(alice.userId(), "DocsGroup", "Files");
        long gid = group.groupId();

        FileMetadataStore fileStore = new FileMetadataStore(tempDir, groups);

        for (String badPath : List.of("../secret", "/docs/../../etc/passwd", "/a\0b", "/win\\path", "/./sub")) {
            FileMetadataStore.FileStoreException ex = assertThrows(
                    FileMetadataStore.FileStoreException.class,
                    () -> fileStore.resolveSafePath(gid, badPath));
            assertEquals("INVALID_PATH", ex.errorCode(), "Expected INVALID_PATH for " + badPath);
        }

        FileMetadataStore.CreateDirResult reports = fileStore.createDirectory(gid, "/", "reports", "alice");
        assertEquals("/reports", reports.relativePath());
        FileMetadataStore.CreateDirResult q1 = fileStore.createDirectory(gid, "/reports", "q1", "alice");
        assertEquals("/reports/q1", q1.relativePath());

        Path q1File = groups.groupDirectory(gid).resolve("reports").resolve("q1").resolve("summary.txt");
        byte[] summaryBytes = "quarterly numbers".getBytes(StandardCharsets.UTF_8);
        Files.write(q1File, summaryBytes);
        String sha = FileMetadataStore.computeSha256Hex(q1File);
        fileStore.putEntry(new FileEntryRecord(gid, "/reports/q1/summary.txt", false, summaryBytes.length, sha, "alice", 1000L));

        FileMetadataStore.RenameResult renamed = fileStore.renameDirectory(gid, "/reports", "archive");
        assertEquals("/reports", renamed.oldPath());
        assertEquals("/archive", renamed.newPath());
        assertTrue(Files.exists(groups.groupDirectory(gid).resolve("archive").resolve("q1").resolve("summary.txt")));

        FileEntryRecord movedFileInfo = fileStore.getFileInfo(gid, "/archive/q1/summary.txt");
        assertEquals(sha, movedFileInfo.sha256());
        assertEquals("alice", movedFileInfo.author());

        FileMetadataStore.FileStoreException nonRecursiveDelete = assertThrows(
                FileMetadataStore.FileStoreException.class,
                () -> fileStore.deleteDirectory(gid, "/archive", false));
        assertEquals("BAD_REQUEST", nonRecursiveDelete.errorCode());

        FileMetadataStore.DeleteResult deleted = fileStore.deleteDirectory(gid, "/archive", true);
        assertEquals("/archive", deleted.deletedPath());
        assertEquals(3, deleted.removedEntries());
        assertFalse(Files.exists(groups.groupDirectory(gid).resolve("archive")));

        // Seed orphaned metadata, stale db.tmp, stale staging .tmp, and an untracked file on disk before reboot reconciliation.
        fileStore.putEntry(new FileEntryRecord(gid, "/ghost.txt", false, 12L, "deadbeef", "alice", 2000L));
        Path staleDbTmp = tempDir.resolve("db").resolve("entries.csv.tmp");
        Files.writeString(staleDbTmp, "stale", StandardCharsets.UTF_8);
        Path staleUploadTmp = tempDir.resolve(".tmp").resolve("orphaned-upload.tmp");
        Files.createDirectories(staleUploadTmp.getParent());
        Files.writeString(staleUploadTmp, "partial", StandardCharsets.UTF_8);
        Path untrackedDiskFile = groups.groupDirectory(gid).resolve("recovered.bin");
        byte[] recoveredBytes = "disk-only".getBytes(StandardCharsets.UTF_8);
        Files.write(untrackedDiskFile, recoveredBytes);

        FileMetadataStore rebooted = new FileMetadataStore(tempDir, groups);
        FileMetadataStore.ReconciliationReport report = rebooted.lastReconciliationReport();
        assertEquals(1, report.purgedDbTmpFiles());
        assertEquals(1, report.prunedMetadata());
        assertEquals(1, report.recoveredDiskEntries());
        assertFalse(Files.exists(staleDbTmp));

        try (UploadStagingManager staging = new UploadStagingManager(
                tempDir, groups, rebooted, new GroupLockManager(), 0L, 0L)) {
            assertEquals(1, staging.purgedStartupTempCount());
            assertFalse(Files.exists(staleUploadTmp));
        }

        assertThrows(FileMetadataStore.FileStoreException.class, () -> rebooted.getFileInfo(gid, "/ghost.txt"));
        FileEntryRecord recoveredMeta = rebooted.getFileInfo(gid, "/recovered.bin");
        assertEquals("recovered", recoveredMeta.author());
        assertEquals(recoveredBytes.length, recoveredMeta.size());
        assertEquals(FileMetadataStore.computeSha256Hex(untrackedDiskFile), recoveredMeta.sha256());
    }
}
