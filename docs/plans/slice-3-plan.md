# Slice 3 Implementation Plan: Workspace Navigation, Subfolders & Group Locking (UC4 & UC7)

**Goal**: Deliver end-to-end **UC4 & UC7 (Hierarchical Directory Browsing, Subfolder Creation, File Metadata Lookup, Path Isolation & Per-Group Read/Write Locking)** over the Slice 2 foundation, matching **Slides 3, 5, 10, and 14** of [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex).

**Scope**:
- **Commands (`.tex` Slide 10)**: `DIR_LIST`, `DIR_CREATE`, `FILE_INFO`
- **Concurrency (`.tex` Slides 5 & 14)**: `GroupLockManager` (`ReentrantReadWriteLock` per `groupId`, shared ReadLock for `DIR_LIST`/`FILE_INFO`, non-blocking `tryWriteLock` for `DIR_CREATE` returning `LOCK_CONFLICT` on contention)
- **Storage & Security**: Strict path canonicalization inside `<storageDir>/groups/{groupId}/` (`INVALID_PATH` on `..` or root escape) + CSV-backed `FileMetadataStore` (`<storageDir>/db/entries.csv`) tracking author, size, SHA-256, and timestamp

---

## Step-by-Step Implementation Plan (3 Steps)

### Step 1: `GroupLockManager`, Path Guard & CSV-Backed `FileMetadataStore` (Server)
1. **`GroupLockManager.java`** (`com.fileshare.server.concurrency`):
   - Maintains one `ReentrantReadWriteLock` per `groupId` (`ConcurrentHashMap<Long, ReentrantReadWriteLock>`).
   - `tryReadLock(long groupId)` / `tryWriteLock(long groupId)` returning an `AutoCloseable` lock lease (`Optional<LockLease>`), plus `snapshot()` for `ServerTui` diagnostics.
2. **`FileEntryRecord.java` & `FileMetadataStore.java`** (`com.fileshare.server.storage`):
   - Persists `<storageDir>/db/entries.csv` (`groupId,relativePath,isDir,size,sha256,author,modifiedAt`) via `CsvCodec`.
   - **`Path Guard`**: canonicalizes virtual group paths (`"/"`, `"/reports"`, `"/reports/2026"`), rejecting backslashes, null bytes, `..` traversal, or any resolved `Path` outside `<storageDir>/groups/{groupId}/` with `INVALID_PATH`.
   - `listDirectory(long groupId, String dirPath)`: validates existing directory, returns sorted entries `[name, isDir, size, modified, author]` (directories first, then files alphabetically).
   - `createDirectory(long groupId, String parentPath, String dirName, String authorUsername)`: validates single-segment `dirName`, checks parent exists and is a directory, rejects duplicates (`ALREADY_EXISTS`), creates folder on disk, persists metadata row.
   - `getFileInfo(long groupId, String filePath)`: validates existing regular file (`NOT_FOUND` if missing, `BAD_REQUEST` if directory), returns `{name, path, size, sha256, author, timestamp}`.

---

### Step 2: Member RBAC, Locking & Command Handlers (`RequestRouter` & `ServerMain`)
1. **Extend `RbacGuard.java` & `RequestRouter.java`**:
   - Require `session.isAuthenticated()` (`UNAUTHENTICATED`) and approved group membership (`FORBIDDEN_NOT_MEMBER` via `GroupStore.getRole(groupId, userId)`) for `DIR_LIST`, `DIR_CREATE`, `FILE_INFO`.
   - Acquire group `ReadLock` for `DIR_LIST` / `FILE_INFO` and exclusive `WriteLock` (`tryLock`) for `DIR_CREATE` (returning `LOCK_CONFLICT` if contended).
   - Optionally push `GROUP_DIR_CREATED` event to other online members of the group when `DIR_CREATE` succeeds.
2. **Wire `GroupLockManager` & `FileMetadataStore` in `ServerMain.java`** (and update `ServerTui` `locks` command if helpful for operator inspection).

---

### Step 3: Client TUI Workspace Browser & End-to-End Verification
1. **Update `ClientState.java` & `ClientTui.java`**:
   - Track active workspace context (`Long activeGroupId`, `String currentDirPath` defaulting to `"/"`), cleared on `logout` / `disconnect` / `gleave`.
   - Add workspace commands:
     - `use <groupId>` / `cd <path|..|/>` (sets active group or navigates path and lists contents)
     - `ls [dirPath]` (`DIR_LIST` — formatted table `[DIR]/[FILE]`, `SIZE`, `AUTHOR`, `MODIFIED`, `NAME`)
     - `mkdir <dirName> [parentPath]` (`DIR_CREATE`)
     - `info <filePath>` (`FILE_INFO`)
   - Update prompt status bar to show active workspace when selected (e.g. `group=#1 dir=/reports`).
2. **Add `Slice3VerificationRunner.java`** (`server/src/test/java/com/fileshare/server/Slice3VerificationRunner.java`):
   - Test 1: `DIR_CREATE` nested subfolders (`/reports`, `/reports/2026`), `DIR_LIST` returns `[name, isDir, size, modified, author]`, duplicate rejected (`ALREADY_EXISTS`).
   - Test 2: Non-member & guest denied (`FORBIDDEN_NOT_MEMBER`, `UNAUTHENTICATED`).
   - Test 3: Path traversal attempts (`../secret`, `/reports/../../etc/passwd`, `bad\name`) rejected with `INVALID_PATH`.
   - Test 4: `FILE_INFO` returns `size`, `sha256`, `author`, `timestamp` (verified with a seeded test file & metadata entry) and rejects missing/dir paths.
   - Test 5: `GroupLockManager` concurrency: held `ReadLock` allows concurrent `DIR_LIST` (`ReadLock`) while `DIR_CREATE` (`WriteLock`) returns `LOCK_CONFLICT`; succeeds once `ReadLock` is released.
   - Test 6: CSV persistence (`entries.csv`) preserved across server restart.
3. **Verify**:
   - Run `mvn -o clean test-compile`, `Slice0VerificationRunner`, `Slice1VerificationRunner`, `Slice2VerificationRunner`, `Slice3VerificationRunner`, plus a live 2-process TUI run.

---

## Deliverable Checklist for Slice 3
- [x] `GroupLockManager` (`ReentrantReadWriteLock` per group)
- [x] `FileEntryRecord` + `FileMetadataStore` (`entries.csv`) + path traversal guard
- [x] `RbacGuard` + `RequestRouter` handlers for `DIR_LIST`, `DIR_CREATE`, `FILE_INFO`
- [x] `ClientState` + `ClientTui` workspace navigation (`use`, `ls`, `cd`, `mkdir`, `info`)
- [x] Passing `Slice0`–`Slice3` verification suites and live TUI verification
