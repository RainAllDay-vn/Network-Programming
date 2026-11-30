# Slice 4 Implementation Plan: Chunked Upload, `.tmp` Staging & Atomic Commit (UC5)

**Goal**: Deliver end-to-end **UC5 (Staged Chunked File Upload via `Type 0x01` Binary Frames, Streaming SHA-256 Verification, Atomic Commit & Disconnect Rollback)** aligned with [master-plan.md](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/plans/master-plan.md) (updated `FILE_UPLOAD_FINISH` SHA-256 flow) and **Slides 3, 7, 8, 11, 13, and 16** of [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex).

**Scope**:
- **Commands & Frames**: `FILE_UPLOAD_INIT` (`groupId`, `path`, `fileSize`), `Type 0x01` Binary Chunk (`<= 32 KiB`), `FILE_UPLOAD_FINISH` (`transferId`, `sha256`), `FILE_UPLOAD_ABORT` (`transferId`)
- **Server Push Event (Slide 8)**: `GROUP_FILE_ADDED` (`groupId`, `path`, `byUser`, `size`, `sha256`) broadcast to online group members on commit
- **Key Invariants**:
  - New items only; **no overwrite** (`ALREADY_EXISTS`)
  - **1 active transfer per connection** (`TRANSFER_IN_PROGRESS`)
  - Rolling `MessageDigest("SHA-256")` computed on both Client (while streaming chunks) and Server (while receiving chunks), compared once at `FILE_UPLOAD_FINISH`
  - Staging file `/storage/.tmp/.upload_{transferId}.tmp` deleted immediately on `ABORT`, verification failure, lock/commit failure, or socket disconnect

---

## Step-by-Step Implementation Plan (3 Steps)

### Step 1: Server Upload Staging Engine & Session Cleanup (`UploadStagingManager`)
1. **`UploadSession.java` & `UploadStagingManager.java`** (`com.fileshare.server.storage`):
   - Manages `/storage/.tmp/` staging files (`Files.createDirectories(tmpDir)` on startup).
   - Tracks active upload per `connId` (enforcing **1 active transfer per connection** in v1 $\to$ `TRANSFER_IN_PROGRESS`).
   - `initUpload(connId, userId, username, groupId, rawPath, fileSize)`:
     - Validates `fileSize >= 0`, canonicalizes target path via `FileMetadataStore.resolveSafePath(groupId, rawPath)` (rejects `"/"` and traversal), verifies parent directory exists (`NOT_FOUND` / `BAD_REQUEST`) and target does **not** already exist (`ALREADY_EXISTS`).
     - Allocates `UUID transferId`, creates `/storage/.tmp/.upload_{transferId}.tmp`, initializes streaming `OutputStream` and `MessageDigest("SHA-256")`, returns `{transferId, chunkSize: 32768, nextOffset: 0}`.
   - `ingestChunk(connId, UUID transferId, long offset, byte[] data)`:
     - Validates active upload exists and matches `connId` and `transferId` (`INVALID_TRANSFER`).
     - Validates `offset == nextOffset` (`INVALID_OFFSET`) and `nextOffset + data.length <= fileSize` (`SIZE_MISMATCH`).
     - Appends bytes to staging `.tmp` file, updates rolling `MessageDigest`, advances `nextOffset`.
   - `finishUpload(connId, UUID transferId, String clientSha256, GroupStore, GroupLockManager, FileMetadataStore)`:
     - Validates active transfer ownership and `receivedBytes == fileSize` (`SIZE_MISMATCH`).
     - Finalizes server SHA-256 hex digest and compares (case-insensitive 64-hex) against `clientSha256` (`HASH_MISMATCH` $\to$ aborts & deletes `.tmp`).
     - Acquires group exclusive **WriteLock** (`tryWriteLock(groupId)` $\to$ `LOCK_CONFLICT` if contended), rechecks membership and destination absence, performs atomic move (`Files.move(tmp, dest, ATOMIC_MOVE)` with fallback if unsupported), persists `FileEntryRecord` in `entries.csv`, and cleans up active upload state.
   - `abortUpload(connId, UUID transferId)` and `abortConnectionTransfers(connId)` (called from `ClientSession` `finally` block on EOF/reset/shutdown) delete the `.tmp` file immediately.

---

### Step 2: Server Pipeline Wiring (`RbacGuard`, `RequestRouter`, `ClientSession`, `ServerMain`)
1. **Update `RbacGuard.java` & `RequestRouter.java`**:
   - Add `FILE_UPLOAD_INIT`, `FILE_UPLOAD_FINISH`, `FILE_UPLOAD_ABORT` to `AUTH_REQUIRED_COMMANDS` and `KNOWN_COMMANDS`.
   - `FILE_UPLOAD_INIT`: checks `requireGroupMember`, calls `stagingManager.initUpload(...)`, returns `{transferId, chunkSize: 32768, nextOffset: 0}`.
   - `FILE_UPLOAD_FINISH`: validates `transferId` + `sha256` (64 hex chars), commits via `stagingManager.finishUpload(...)`, returns `{groupId, path, size, sha256, author, modified}` and broadcasts `EVENT: GROUP_FILE_ADDED` to other online group members.
   - `FILE_UPLOAD_ABORT`: calls `stagingManager.abortUpload(...)`, returns `{transferId, aborted: true}`.
2. **Update `ClientSession.java`**:
   - Route incoming `Type 0x01` frames to `router.handleBinaryChunk(this, frame)` (returning `Envelope` response only on error like `INVALID_TRANSFER` / `INVALID_OFFSET` / `SIZE_MISMATCH` — no per-chunk ACK on success, keeping streaming fast).
   - Call `router.onSessionClosed(this)` inside `closeWithReason(...)` so any abrupt client disconnect immediately deletes the `.tmp` staging file.
3. **Update `ServerMain.java`** and existing verification runners to pass `UploadStagingManager`.

---

### Step 3: Client `TransferManager`, TUI Upload & End-to-End Verification
1. **Create `TransferManager.java`** (`com.fileshare.client.transfer`):
   - `uploadFile(ServerConnection conn, long groupId, Path localFile, String remotePath, UploadProgressListener listener)`:
     - Validates local regular file exists and computes `fileSize = Files.size(localFile)`.
     - Sends `FILE_UPLOAD_INIT` (`groupId`, `path`, `fileSize`).
     - Streams file in `chunkSize` (`32_768` bytes) `Type 0x01` frames (`LtvFrame.binaryChunk(transferId, offset, buf, 0, n)`) while updating a streaming `MessageDigest("SHA-256")` and reporting progress.
     - Sends `FILE_UPLOAD_FINISH` (`transferId`, `sha256`) once all chunks are sent (if streaming fails mid-way while still connected, sends `FILE_UPLOAD_ABORT`).
2. **Update `ClientTui.java`**:
   - Add `20 | upload <localPath> [remotePath]` (uses current workspace group & directory if `remotePath` is relative or omitted), renders progress summary + `GROUP_FILE_ADDED` push notification.
3. **Add `Slice4VerificationRunner.java`** (`server/src/test/java/com/fileshare/server/Slice4VerificationRunner.java`):
   - Test 1: Multi-chunk binary upload (`> 100 KiB`, multiple 32 KiB `Type 0x01` frames) commits atomically, passes SHA-256, appears in `DIR_LIST` & `FILE_INFO`, and pushes `GROUP_FILE_ADDED` to online member; also test `0`-byte upload.
   - Test 2: No overwrite (`ALREADY_EXISTS`) and 1-active-transfer-per-connection (`TRANSFER_IN_PROGRESS`).
   - Test 3: `HASH_MISMATCH` and `SIZE_MISMATCH` on `FILE_UPLOAD_FINISH` delete `.tmp` and leave no ghost file in group folder or `DIR_LIST`.
   - Test 4: `INVALID_OFFSET` on out-of-order `Type 0x01` chunk and `FILE_UPLOAD_ABORT` cleanup.
   - Test 5: Mid-upload TCP disconnect deletes `.tmp` file automatically (`storage/.tmp` is empty after disconnect).
   - Test 6: Non-member rejected (`FORBIDDEN_NOT_MEMBER`) and `LOCK_CONFLICT` on finish while ReadLock is held.
4. **Verify**: Run `mvn -o clean test-compile`, `Slice0`–`Slice4` verification suites, and a live 2-process TUI upload test (`ClientMain` $\to$ `ServerMain`).

---

## Deliverable Checklist for Slice 4
- [x] `UploadSession` & `UploadStagingManager` (`.tmp` staging, rolling SHA-256, atomic commit, disconnect cleanup)
- [x] `RequestRouter` + `ClientSession` handling `FILE_UPLOAD_INIT`, `Type 0x01` chunks, `FILE_UPLOAD_FINISH`, `FILE_UPLOAD_ABORT`, and `GROUP_FILE_ADDED`
- [x] Client `TransferManager` + `ClientTui` `upload` command & notification handling
- [x] Passing `Slice0`–`Slice4` verification suites and live 2-process TUI upload verification
