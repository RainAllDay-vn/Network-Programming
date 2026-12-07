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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
        assertEquals("JOIN_REQUEST_EXISTS", dupJoin.errorCode());

        GroupStore.CreateJoinRequestResult charlieReq =
                groups.createJoinRequest(charlie.userId(), alpha.groupId(), "Hi team");

        List<GroupStore.JoinRequestSummary> pending =
                groups.listPendingJoinRequests(alice.userId(), alpha.groupId());
        assertEquals(2, pending.size());

        GroupStore.ReviewResult acceptBob =
                groups.reviewJoinRequest(alice.userId(), bobReq.request().joinRequestId(), "ACCEPT");
        assertEquals(JoinRequestStatus.ACCEPTED, acceptBob.request().status());
        assertEquals(Optional.of(GroupRole.MEMBER), groups.getRole(alpha.groupId(), bob.userId()));

        GroupStore.GroupStoreException alreadyReviewed = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.reviewJoinRequest(alice.userId(), bobReq.request().joinRequestId(), "REJECT"));
        assertEquals("JOIN_REQUEST_ALREADY_REVIEWED", alreadyReviewed.errorCode());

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

    @Test
    void userStoreChangesPasswordRejectsWrongOldPasswordAndPersistsAcrossReload() throws Exception {
        UserStore store = new UserStore(tempDir);
        UserRecord alice = store.register("alice", "pass1234", "Alice Example");

        UserStore.UserStoreException wrongOld = assertThrows(
                UserStore.UserStoreException.class,
                () -> store.changePassword(alice.userId(), "wrongpass", "newPass567"));
        assertEquals("INVALID_CREDENTIALS", wrongOld.errorCode());

        UserStore.UserStoreException shortNew = assertThrows(
                UserStore.UserStoreException.class,
                () -> store.changePassword(alice.userId(), "pass1234", "123"));
        assertEquals("BAD_REQUEST", shortNew.errorCode());

        store.changePassword(alice.userId(), "pass1234", "newPass567");
        assertTrue(store.authenticate("alice", "pass1234").isEmpty());
        assertTrue(store.authenticate("alice", "newPass567").isPresent());

        UserStore reloaded = new UserStore(tempDir);
        assertTrue(reloaded.authenticate("alice", "pass1234").isEmpty());
        assertTrue(reloaded.authenticate("alice", "newPass567").isPresent());
    }

    @Test
    void groupStoreSupportsUpdateListMyJoinCancelKickTransferAdminAndDelete() throws Exception {
        UserStore users = new UserStore(tempDir);
        UserRecord alice = users.register("alice", "pass1234", "Alice Admin");
        UserRecord bob = users.register("bob", "pass1234", "Bob Member");
        UserRecord charlie = users.register("charlie", "pass1234", "Charlie Applicant");
        UserRecord dave = users.register("dave", "pass1234", "Dave Outsider");

        GroupStore groups = new GroupStore(tempDir, users);
        GroupRecord alpha = groups.createGroup(alice.userId(), "Team Alpha", "Initial desc");
        GroupRecord beta = groups.createGroup(bob.userId(), "Team Beta", "Other desc");

        GroupStore.CreateJoinRequestResult bobReq =
                groups.createJoinRequest(bob.userId(), alpha.groupId(), "Let Bob in");
        GroupStore.CreateJoinRequestResult charlieReq =
                groups.createJoinRequest(charlie.userId(), alpha.groupId(), "Let Charlie in");
        groups.reviewJoinRequest(alice.userId(), bobReq.request().joinRequestId(), "ACCEPT");

        // updateGroup RBAC, duplicate name, and success
        GroupStore.GroupStoreException nonAdminUpdate = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.updateGroup(bob.userId(), alpha.groupId(), "Hacked", "Desc"));
        assertEquals("FORBIDDEN_NOT_ADMIN", nonAdminUpdate.errorCode());

        GroupStore.GroupStoreException dupRename = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.updateGroup(alice.userId(), alpha.groupId(), "team beta", "Desc"));
        assertEquals("ALREADY_EXISTS", dupRename.errorCode());

        GroupRecord updatedAlpha = groups.updateGroup(alice.userId(), alpha.groupId(), "Team Alpha v2", "Updated desc");
        assertEquals("Team Alpha v2", updatedAlpha.groupName());
        assertEquals("Updated desc", updatedAlpha.description());

        List<GroupStore.GroupSummary> aliceGroups = groups.listGroups(alice.userId(), "MY_GROUPS");
        assertEquals(1, aliceGroups.size());
        assertEquals("Team Alpha v2", aliceGroups.get(0).name());
        assertEquals("alice", aliceGroups.get(0).adminUsername());

        // listMyJoinRequests & listJoinRequests
        List<GroupStore.JoinRequestSummary> bobMine = groups.listMyJoinRequests(bob.userId(), "ALL");
        assertEquals(1, bobMine.size());
        assertEquals(JoinRequestStatus.ACCEPTED, bobMine.get(0).status());
        assertNotNull(bobMine.get(0).reviewedAt());

        assertEquals(1, groups.listMyJoinRequests(charlie.userId(), "PENDING").size());
        assertTrue(groups.listMyJoinRequests(charlie.userId(), "ACCEPTED").isEmpty());
        assertEquals(2, groups.listJoinRequests(alice.userId(), alpha.groupId(), "ALL").size());
        assertEquals(1, groups.listJoinRequests(alice.userId(), alpha.groupId(), "PENDING").size());

        GroupStore.GroupStoreException nonAdminList = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.listJoinRequests(bob.userId(), alpha.groupId(), "ALL"));
        assertEquals("FORBIDDEN_NOT_ADMIN", nonAdminList.errorCode());

        // cancelJoinRequest
        GroupStore.GroupStoreException notOwnerCancel = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.cancelJoinRequest(bob.userId(), charlieReq.request().joinRequestId()));
        assertEquals("FORBIDDEN_NOT_OWNER", notOwnerCancel.errorCode());

        GroupStore.GroupStoreException alreadyReviewedCancel = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.cancelJoinRequest(bob.userId(), bobReq.request().joinRequestId()));
        assertEquals("JOIN_REQUEST_ALREADY_REVIEWED", alreadyReviewedCancel.errorCode());

        GroupStore.CancelJoinRequestResult cancelled =
                groups.cancelJoinRequest(charlie.userId(), charlieReq.request().joinRequestId());
        assertEquals(JoinRequestStatus.CANCELLED, cancelled.request().status());
        assertEquals(1, groups.listMyJoinRequests(charlie.userId(), "CANCELLED").size());

        GroupStore.GroupStoreException reviewCancelled = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.reviewJoinRequest(alice.userId(), charlieReq.request().joinRequestId(), "ACCEPT"));
        assertEquals("JOIN_REQUEST_ALREADY_REVIEWED", reviewCancelled.errorCode());

        // kickMember
        GroupStore.GroupStoreException nonAdminKick = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.kickMember(bob.userId(), alpha.groupId(), alice.userId()));
        assertEquals("FORBIDDEN_NOT_ADMIN", nonAdminKick.errorCode());

        GroupStore.GroupStoreException kickAdmin = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.kickMember(alice.userId(), alpha.groupId(), alice.userId()));
        assertEquals("CANNOT_KICK_ADMIN", kickAdmin.errorCode());

        GroupStore.GroupStoreException kickMissing = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.kickMember(alice.userId(), alpha.groupId(), dave.userId()));
        assertEquals("NOT_FOUND", kickMissing.errorCode());

        GroupStore.KickMemberResult kickBob = groups.kickMember(alice.userId(), alpha.groupId(), bob.userId());
        assertEquals(bob.userId(), kickBob.kickedUserId());
        assertTrue(groups.getRole(alpha.groupId(), bob.userId()).isEmpty());
        assertEquals(List.of(alice.userId()), kickBob.remainingMemberUserIds());

        // Re-join Bob and test transferAdmin -> former admin can leaveGroup
        GroupStore.CreateJoinRequestResult bobRejoin =
                groups.createJoinRequest(bob.userId(), alpha.groupId(), "Back again");
        groups.reviewJoinRequest(alice.userId(), bobRejoin.request().joinRequestId(), "ACCEPT");

        GroupStore.GroupStoreException selfTransfer = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.transferAdmin(alice.userId(), alpha.groupId(), alice.userId()));
        assertEquals("BAD_REQUEST", selfTransfer.errorCode());

        GroupStore.GroupStoreException outsiderTransfer = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.transferAdmin(alice.userId(), alpha.groupId(), dave.userId()));
        assertEquals("NOT_FOUND", outsiderTransfer.errorCode());

        GroupStore.TransferAdminResult transferred =
                groups.transferAdmin(alice.userId(), alpha.groupId(), bob.userId());
        assertEquals(alice.userId(), transferred.previousAdminUserId());
        assertEquals(bob.userId(), transferred.newAdminUserId());
        assertEquals(Optional.of(GroupRole.ADMIN), groups.getRole(alpha.groupId(), bob.userId()));
        assertEquals(Optional.of(GroupRole.MEMBER), groups.getRole(alpha.groupId(), alice.userId()));

        // Former admin can now leave
        groups.leaveGroup(alice.userId(), alpha.groupId());
        assertTrue(groups.getRole(alpha.groupId(), alice.userId()).isEmpty());

        // deleteGroup RBAC & full cleanup
        Path dummyDir = groups.groupDirectory(alpha.groupId()).resolve("nested");
        Files.createDirectories(dummyDir);
        Files.writeString(dummyDir.resolve("note.txt"), "hello", StandardCharsets.UTF_8);

        GroupStore.GroupStoreException nonAdminDelete = assertThrows(
                GroupStore.GroupStoreException.class,
                () -> groups.deleteGroup(alpha.groupId(), alice.userId()));
        assertEquals("FORBIDDEN_NOT_ADMIN", nonAdminDelete.errorCode());

        GroupStore.DeleteGroupResult deleted = groups.deleteGroup(alpha.groupId(), bob.userId());
        assertEquals(alpha.groupId(), deleted.groupId());
        assertEquals("Team Alpha v2", deleted.groupName());
        assertEquals(List.of(bob.userId()), deleted.affectedMemberUserIds());
        assertFalse(Files.exists(groups.groupDirectory(alpha.groupId())));
        assertTrue(groups.findGroup(alpha.groupId()).isEmpty());
        assertTrue(groups.listMemberUserIds(alpha.groupId()).isEmpty());
        assertTrue(groups.listMyJoinRequests(bob.userId(), "ALL").isEmpty());

        GroupStore reloaded = new GroupStore(tempDir, users);
        assertTrue(reloaded.findGroup(alpha.groupId()).isEmpty());
        assertTrue(reloaded.findGroup(beta.groupId()).isPresent());
        assertTrue(reloaded.listMyJoinRequests(bob.userId(), "ALL").isEmpty());
    }

    @Test
    void eventStorePersistsIsolatesPaginatesAndPrunesRingBufferAcrossReload() throws Exception {
        EventStore store = new EventStore(tempDir, 4);
        EventRecord e1 = store.recordEvent(1L, "JOIN_ACCEPTED", "{\"groupId\":1}");
        EventRecord e2 = store.recordEvent(2L, "JOIN_REQUESTED", "{\"groupId\":2}");
        EventRecord e3 = store.recordEvent(1L, "GROUP_UPDATED", "{\"groupId\":1}");
        EventRecord e4 = store.recordEvent(1L, "GROUP_ENTRY_ADDED", "{\"path\":\"/a.txt\"}");

        assertEquals(1L, e1.eventId());
        assertEquals(4L, e4.eventId());

        EventStore.SyncResult user2Sync = store.syncEvents(2L, 0L, 10);
        assertEquals(List.of(e2), user2Sync.events());
        assertEquals(e2.eventId(), user2Sync.latestEventId());
        assertFalse(user2Sync.hasMore());

        EventStore.SyncResult page1 = store.syncEvents(1L, 0L, 2);
        assertEquals(List.of(e1, e3), page1.events());
        assertEquals(e3.eventId(), page1.latestEventId());
        assertTrue(page1.hasMore());

        EventStore.SyncResult page2 = store.syncEvents(1L, page1.latestEventId(), 2);
        assertEquals(List.of(e4), page2.events());
        assertEquals(e4.eventId(), page2.latestEventId());
        assertFalse(page2.hasMore());

        EventStore.SyncResult emptyPage = store.syncEvents(1L, page2.latestEventId(), 2);
        assertTrue(emptyPage.events().isEmpty());
        assertEquals(e4.eventId(), emptyPage.latestEventId());
        assertFalse(emptyPage.hasMore());

        // Trigger ring-buffer pruning (maxEntries=4): recording e5 and e6 evicts e1 and e2
        EventRecord e5 = store.recordEvent(2L, "GROUP_DELETED", "{\"groupId\":2}");
        EventRecord e6 = store.recordEvent(1L, "GROUP_MEMBER_JOINED", "{\"userId\":3}");
        assertEquals(4, store.size());
        assertTrue(store.syncEvents(2L, 0L, 10).events().equals(List.of(e5)));

        EventStore reloaded = new EventStore(tempDir, 4);
        assertEquals(4, reloaded.size());
        EventStore.SyncResult reloadedUser1 = reloaded.syncEvents(1L, 0L, 10);
        assertEquals(List.of(e3, e4, e6), reloadedUser1.events());

        EventRecord e7 = reloaded.recordEvent(1L, "GROUP_UPDATED", "{\"groupId\":1}");
        assertEquals(e6.eventId() + 1L, e7.eventId());
        assertEquals(4, reloaded.size());
    }
}
