# Slice 6 Implementation Plan: Administrative Protection — Rename & Delete (UC8)

**Goal**: Deliver end-to-end **UC8 (Exclusive Group Admin Rename & Delete for Files and Directories)** enforced by RBAC (`FORBIDDEN_NOT_ADMIN`) and per-group exclusive `WriteLock` (`LOCK_CONFLICT`), matching [master-plan.md](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/plans/master-plan.md#L230-L243) and **Slides 3, 8, 10, 14, and 17** of [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex).

**Scope**:
- **Commands (`.tex` Slide 10)**: `FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE` (`Admin Only`)
- **Server Push Events**: `GROUP_FILE_RENAMED`, `GROUP_DIR_RENAMED`, `GROUP_FILE_DELETED`, `GROUP_DIR_DELETED` broadcast to other online members
- **Concurrency & Safety**: `RbacGuard` checks `ADMIN` role *before* acquiring `WriteLock` (`tryWriteLock` $\to$ `LOCK_CONFLICT` during active downloads); root `"/"` protected against rename/delete; directory rename updates all descendant metadata paths in `entries.csv`

---

## Step-by-Step Implementation Plan (3 Steps)

### Step 1: Add Rename & Delete Operations to `FileMetadataStore` (Server Storage)
Update [FileMetadataStore.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/storage/FileMetadataStore.java):
1. **`renameFile(long groupId, String rawFilePath, String rawNewName)`**:
   - Reject `"/"`, validate `newName` via `validateSegmentName`, verify source exists and is a regular file, reject target collisions (`ALREADY_EXISTS`), move on disk, update `FileEntryRecord`, and persist `entries.csv` (rolling back move on persistence error).
2. **`renameDirectory(long groupId, String rawDirPath, String rawNewName)`**:
   - Reject `"/"`, validate `newName`, verify source exists and is a directory, reject target collisions (`ALREADY_EXISTS`), move directory on disk, rewrite the directory's entry **and all descendant `entries.csv` paths** matching `oldPath + "/..."`, and persist atomically.
3. **`deleteFile(long groupId, String rawFilePath)`**:
   - Reject `"/"`, verify regular file exists, delete from disk, remove entry from `entriesByGroup`, and persist `entries.csv`.
4. **`deleteDirectory(long groupId, String rawDirPath, boolean recursive)`**:
   - Reject `"/"`, verify directory exists. If non-empty and `!recursive`, reject with `BAD_REQUEST`. Otherwise delete directory tree bottom-up, prune directory + descendant metadata rows, and persist `entries.csv`.

---

### Step 2: Admin RBAC Guard, Handlers & Push Events (`RbacGuard` & `RequestRouter`)
1. **Update [RbacGuard.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/pipeline/RbacGuard.java)**:
   - Add `FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE` to `AUTH_REQUIRED_COMMANDS`.
   - Add `requireGroupAdmin(ClientSession, GroupStore, reqId, cmd, groupId)` returning `NOT_FOUND` if missing or `FORBIDDEN_NOT_ADMIN` if caller is not the group's `ADMIN`.
2. **Update [RequestRouter.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/pipeline/RequestRouter.java)**:
   - Route `FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE`:
     - Enforce `requireGroupAdmin` **first** (before touching locks or disk).
     - Acquire `lockManager.tryWriteLock(groupId)` (`LOCK_CONFLICT` if contended).
     - Execute via `FileMetadataStore` and broadcast `GROUP_FILE_RENAMED`, `GROUP_DIR_RENAMED`, `GROUP_FILE_DELETED`, or `GROUP_DIR_DELETED` to other online group members.

---

### Step 3: Client TUI Admin Commands & End-to-End Verification
1. **Update [ClientTui.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/client/src/main/java/com/fileshare/client/tui/ClientTui.java)**:
   - Add `22 | frename <filePath> <newName>`, `23 | drename <dirPath> <newName>`, `24 | fdelete <filePath>`, `25 | ddelete <dirPath> [recursive=true|false]`.
   - Reset `clientState.currentDirPath` to `"/"` if the admin renames/deletes the currently browsed folder (or update path cleanly).
   - Render `[NOTIFICATION]` messages for `GROUP_FILE_RENAMED`, `GROUP_DIR_RENAMED`, `GROUP_FILE_DELETED`, and `GROUP_DIR_DELETED`.
2. **Add `Slice6VerificationRunner.java`** (`server/src/test/java/com/fileshare/server/Slice6VerificationRunner.java`):
   - Test 1: Non-admin member attempting all 4 commands gets `FORBIDDEN_NOT_ADMIN`; guest gets `UNAUTHENTICATED`; non-member gets `FORBIDDEN_NOT_ADMIN`.
   - Test 2: Admin `FILE_RENAME` & `DIR_RENAME` succeed, preserve descendant metadata (`FILE_INFO` inside renamed dir), push `GROUP_FILE_RENAMED` / `GROUP_DIR_RENAMED`, and reject collisions (`ALREADY_EXISTS`).
   - Test 3: Admin `FILE_DELETE` & `DIR_DELETE` (`recursive=false` fails on non-empty dir; `recursive=true` deletes tree + metadata; root `"/"` protected), push `GROUP_FILE_DELETED` / `GROUP_DIR_DELETED`.
   - Test 4 (**Slide 17 Conflict Arbitration**): Throttled active download (`ReadLock`) causes Admin `DIR_DELETE` to receive `LOCK_CONFLICT` while download completes intact; `DIR_DELETE` succeeds after download releases `ReadLock`.
   - Test 5: Restart persistence — renamed & deleted state persists cleanly in `entries.csv`.
3. **Verify**: Run `mvn -o clean test-compile`, `Slice0`–`Slice6` suites, and a live 2-process TUI admin demo.

---

## Deliverable Checklist for Slice 6
- [ ] `FileMetadataStore` rename/delete methods with descendant metadata sync
- [ ] `RbacGuard.requireGroupAdmin` + `RequestRouter` handlers & push events for UC8
- [ ] `ClientTui` admin rename/delete commands & notification rendering
- [ ] Passing `Slice0`–`Slice6` verification suites and live 2-process TUI demo
