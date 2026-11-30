# Slice 7 Implementation Plan: Real-Time Notifications, Startup Recovery & Protocol Stress Testing (UC9)

**Goal**: Harden the File Sharing System end-to-end against crashes, stalled transfers, TCP framing edge cases, RBAC boundaries, and concurrent access, while delivering non-blocking live notifications and automatic workspace cache refresh in the Client TUI — matching [master-plan.md](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/plans/master-plan.md#L246-L258) and **Slides 11–14, 16–17** of [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex).

---

## Step-by-Step Implementation Plan (3 Steps)

### Step 1: Startup Reconciliation & Stalled Upload Watchdog (Server)
1. **Startup Reconciliation in [FileMetadataStore.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/storage/FileMetadataStore.java)**:
   - On initialization (after loading `entries.csv`), run `reconcileStartupState()` returning a `ReconciliationReport(int purgedDbTmpFiles, int prunedMetadata, int recoveredDiskEntries)`:
     - Delete any orphaned `*.tmp` files in `<storageRoot>/db/`.
     - Prune stale `entries.csv` records whose target group no longer exists, whose disk path is missing, or whose file/directory kind mismatches disk.
     - Walk existing `/storage/groups/{groupId}/` directories to index any committed files/folders missing from `entries.csv` (computing file SHA-256, author `"recovered"`).
     - Atomically persist `entries.csv` if any reconciliation repair occurred.
2. **Stalled Upload Watchdog in [UploadSession.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/storage/UploadSession.java) & [UploadStagingManager.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/storage/UploadStagingManager.java)**:
   - Track `lastActivityMillis` in `UploadSession` (initialized at `FILE_UPLOAD_INIT`, refreshed on every `appendChunk`).
   - Purge any orphaned temp files in `<storageRoot>/.tmp/` on `UploadStagingManager` construction (`purgeOrphanedTempFiles()`).
   - Add a background daemon `ScheduledExecutorService` reaper in `UploadStagingManager` (default idle timeout `30_000 ms`, configurable via overloaded constructor for fast tests) that aborts stalled `UploadSession`s, deletes `.upload_*.tmp`, and implements `AutoCloseable`.
3. **Lifecycle & Operator Visibility in [ServerMain.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/ServerMain.java) & [ServerTui.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/tui/ServerTui.java)**:
   - Close `UploadStagingManager` cleanly on server shutdown (`ServerTui` quit + shutdown hook) and add a `transfers` (`t`) command to inspect active staged uploads.

---

### Step 2: Live Event Feed, Non-Blocking Prompt & Cache Auto-Refresh (Client)
1. **Update [ClientState.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/client/src/main/java/com/fileshare/client/tui/ClientState.java)**:
   - Maintain thread-safe caches for `cachedGroups` and `cachedDirEntries` (by `groupId` -> `dirPath`), plus a bounded ring buffer of `recentNotifications`.
   - Add path adjustment helpers (`applyDirRename`, `applyDirDelete`) so `currentDirPath` updates automatically if another admin renames or removes a currently browsed directory.
2. **Update [ClientTui.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/client/src/main/java/com/fileshare/client/tui/ClientTui.java)**:
   - Record caches on `GROUP_LIST`, `GROUP_CREATE`, and `DIR_LIST`.
   - Keep `client-reader` completely non-blocking during `handleServerEvent`: print `[NOTIFICATION]` cleanly under `WireLogger.CONSOLE_LOCK` (reprinting `client> ` cleanly when sitting at the top-level command prompt), update/invalidate local caches and `currentDirPath`, and trigger background silent cache refreshes on a daemon `ExecutorService` (`refreshExecutor`, closed cleanly on exit).
   - Add an `events` (`notif`) command to view recent notifications and cached state summary.

---

### Step 3: Protocol Edge-Case, Concurrency & Recovery Verification (`Slice7VerificationRunner`)
1. **Create [Slice7VerificationRunner.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/test/java/com/fileshare/server/Slice7VerificationRunner.java)** using pure `java.net.Socket`:
   - **Test 1**: 1-byte-at-a-time TCP split-header/split-payload fragmentation + concatenated multi-frame writes.
   - **Test 2**: Invalid LTV frame bounds (`N = 0`, `N = 1_048_577`, unknown type `0x7F`) trigger clean server disconnect.
   - **Test 3**: Full RBAC matrix verification across Guest, Non-Member, Member, and Admin.
   - **Test 4**: Slide 17 concurrent downloads (`ReadLock`) blocking Admin `DIR_DELETE` with `LOCK_CONFLICT`, succeeding after release with zero leaked locks.
   - **Test 5**: Mid-upload socket disconnect cleanup + `UploadStagingManager` watchdog timeout reaping stalled upload `.tmp` files and leaving zero ghost entries.
   - **Test 6**: Startup reconciliation purging `.tmp/` + stale `db/*.tmp`, pruning phantom `entries.csv` entries, and recovering unindexed committed disk files.
   - **Test 7**: `ClientTui` live non-blocking event feed + automatic `DIR_LIST` cache refresh and `currentDirPath` adjustment on remote admin events.
2. **Full Regression & Live TUI Demo**: Run `mvn -o clean test-compile`, `Slice0`–`Slice7` verification runners, `ClientDownloadResumeRunner`, and a live multi-process startup-recovery + notification TUI demo.

---

## Deliverable Checklist for Slice 7
- [x] Startup reconciliation (`FileMetadataStore` & `UploadStagingManager`)
- [x] Stalled upload watchdog + clean lifecycle shutdown (`UploadSession`, `UploadStagingManager`, `ServerMain`, `ServerTui`)
- [x] Non-blocking live event feed & auto-refreshing workspace cache (`ClientState`, `ClientTui`)
- [x] Passing `Slice0`–`Slice7` suites, `ClientLiveEventFeedRunner`, `ClientDownloadResumeRunner`, and live recovery/TUI demo
