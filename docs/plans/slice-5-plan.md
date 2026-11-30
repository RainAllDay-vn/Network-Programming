# Slice 5 Implementation Plan: Streamed Download (with Resume) & Concurrency Conflict Arbitration (UC6)

**Goal**: Deliver end-to-end **UC6 (Streamed File Download via `Type 0x01` Frames under Shared Group `ReadLock`, Resume from `.part` Offset, Client SHA-256 Verification, and `LOCK_CONFLICT` Arbitration)** matching [master-plan.md](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/plans/master-plan.md#L213-L227) and **Slides 11, 14, and 17** of [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex).

**Scope**:
- **Command & Frames**: `FILE_DOWNLOAD_INIT` (`groupId`, `filePath`, optional `offset` defaulting to `0`), Server $\to$ Client `Type 0x01` Binary Stream (`<= 32 KiB` chunks), no application ACK (Slide 11)
- **Concurrency (Slides 14 & 17)**: Shared group `ReadLock` acquired before replying `ok: true`, held across all `Type 0x01` writes, released immediately after last chunk or on socket error; concurrent downloads succeed while `WriteLock` (`DIR_CREATE`, etc.) gets `LOCK_CONFLICT`
- **Client Resume & Integrity**: Retains `.part` on interrupted transfers; resumes from `Files.size(partPath)` by hashing `0..offset` and appending incoming chunks; deletes `.part` and restarts from `0` if `offset > fileSize` (`INVALID_OFFSET`) or `HASH_MISMATCH`; atomically moves `.part` to final file upon SHA-256 verification

---

## Step-by-Step Implementation Plan (3 Steps)

### Step 1: Server `DownloadStreamer` & Pipeline Integration
1. **`DownloadStreamer.java`** (`com.fileshare.server.storage`):
   - `prepareDownload(String connId, long userId, long groupId, String filePath, long offset)`:
     - Rejects if connection has an active upload (`TRANSFER_IN_PROGRESS`).
     - Resolves file via `FileMetadataStore.getFileInfo(groupId, filePath)`.
     - Validates `0 <= offset <= fileInfo.size()` (`INVALID_OFFSET` otherwise).
     - Acquires shared `GroupLockManager.tryReadLock(groupId)` (`LOCK_CONFLICT` if write-locked).
     - Returns `PreparedDownload(transferId, groupId, path, diskPath, fileSize, sha256, offset, readLock)`.
   - `streamRemaining(PreparedDownload prep, ClientSession session)`:
     - Runs inside `try (LockLease ignored = prep.readLock())` so `ReadLock` is **always** released after final chunk write or socket failure.
     - Opens `SeekableByteChannel` / `InputStream`, skips/positions to `prep.offset()`, and writes `Type 0x01` frames (`<= 32_768` bytes) via `session.sendFrame(...)` (`[TX ->]` logged before each write). Sends 0 chunks if `offset == fileSize`.
     - Supports an optional `perChunkDelayMs` (default `0`) for deterministic concurrency conflict testing.
2. **Update `RbacGuard.java`, `RequestRouter.java`, `ClientSession.java`, `ServerMain.java`**:
   - Add `FILE_DOWNLOAD_INIT` to `AUTH_REQUIRED_COMMANDS`, `KNOWN_COMMANDS`, and `RbacGuard.requireGroupMember`.
   - Extend `RequestRouter.RouteResult` with an optional post-response `StreamTask` executed by `ClientSession` immediately after sending `FILE_DOWNLOAD_INIT` `RESPONSE ok=true` (`{transferId, fileSize, sha256, offset}`).
   - Add `UploadStagingManager.hasActiveUpload(String connId)` check.

---

### Step 2: Client Resume Queue, `TransferManager.downloadFile` & `ClientTui`
1. **Update `ServerConnection.java`**:
   - Add a race-free `BlockingQueue<LtvFrame>` slot (`beginBinaryReceive` / `endBinaryReceive`) so `Type 0x01` chunks arriving immediately after `FILE_DOWNLOAD_INIT` `RESPONSE` are buffered cleanly even before the caller wakes from `future.get()`, and wake up immediately with a sentinel/error on disconnect.
2. **Update `TransferManager.java`**:
   - Add `downloadFile(ServerConnection conn, long groupId, String remotePath, Path localDestFile, boolean resumeIfPartExists, ProgressListener listener)`:
     - Checks `.part` sibling (`<filename>.part`) to determine `offset` when `resumeIfPartExists == true`.
     - Registers `BlockingQueue` before `FILE_DOWNLOAD_INIT`.
     - If `INVALID_OFFSET` on resume (`offset > fileSize`), deletes stale `.part` and restarts once from `offset = 0`.
     - When `offset > 0`, hashes existing `0..offset` bytes in `.part`, appends incoming `Type 0x01` chunks sequentially while updating `MessageDigest("SHA-256")`.
     - On disconnect mid-stream: **retains `.part`** on disk and throws `IOException` so a subsequent call can resume.
     - On completion: verifies `receivedOffset == fileSize` and `actualSha256.equals(serverSha256)`. If `HASH_MISMATCH` on a resumed `.part`, deletes `.part` and retries once from `0` (or fails with `HASH_MISMATCH` on fresh download); on success, moves `.part` $\to$ `localDestFile`.
3. **Update `ClientTui.java`**:
   - Add `21 | download <remotePath> [localPath]` (defaults to `client/downloads/<filename>`), auto-detecting `.part` to resume, rendering progress bar (`[##########] 100%`) and `VERIFIED OK` SHA-256 status.

---

### Step 3: Slice 5 Verification Suite & Live TUI Demo
1. **Add `Slice5VerificationRunner.java`** (`server/src/test/java/com/fileshare/server/Slice5VerificationRunner.java`):
   - Test 1: Full multi-chunk (`100 KB`) & `0`-byte download round-trip with byte-for-byte & SHA-256 match.
   - Test 2: Two clients download simultaneously via shared `ReadLock`.
   - Test 3: Active throttled download holds `ReadLock` while Admin `DIR_CREATE` receives `LOCK_CONFLICT`; succeeds after download completes (Slide 17 arbitration).
   - Test 4: Interrupted download retains `.part`; resuming from partial offset (`~40 KB`) completes and verifies full-file SHA-256.
   - Test 5: Stale `.part` (`offset > fileSize` $\to$ `INVALID_OFFSET`) and corrupted `.part` (`HASH_MISMATCH`) self-heal cleanly when restarting from `0`.
   - Test 6: Non-member rejected (`FORBIDDEN_NOT_MEMBER`), missing file (`NOT_FOUND`), directory (`BAD_REQUEST`).
2. **Verify**: Run `mvn -o clean test-compile`, `Slice0`–`Slice5` suites, plus a live 2-process TUI upload + download + resume verification.

---

## Deliverable Checklist for Slice 5
- [ ] `DownloadStreamer` with shared `ReadLock` lifecycle and `offset`-based streaming
- [ ] `RequestRouter` + `ClientSession` post-response `Type 0x01` streaming for `FILE_DOWNLOAD_INIT`
- [ ] `ServerConnection` race-free binary chunk queue & `TransferManager.downloadFile` with `.part` resume
- [ ] `ClientTui` `21 | download` command with progress bar & SHA-256 verification
- [ ] Passing `Slice0`–`Slice5` verification suites and live 2-process TUI verification
