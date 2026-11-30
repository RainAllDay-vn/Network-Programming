# Master Implementation Plan — Group File Sharing System

This master plan translates the protocol and architecture specification in [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex) into a concrete, **vertical-slice** implementation roadmap in **Java (JDK 25 / JDK 17+ compatible)** using **primitive Java for all networking, framing, concurrency, hashing, and TUI**, with **Jackson** (`jackson-databind` 2.18.2) for JSON serialization/parsing.

---

## 1. Non-Negotiable Constraints & Design Alignment

| Constraint | Implementation Approach | Alignment with `Slide_HUST.tex` |
| :--- | :--- | :--- |
| **Primitive Java Networking & Concurrency** | Only standard JDK primitives (`java.net.*`, `java.io.*`, `java.nio.*`, `java.util.concurrent.*`, `MessageDigest`) for sockets, LTV framing, locks, hashing, and TUI. **Only exception**: Jackson (`jackson-databind` 2.18.2) for JSON. | Keeps socket I/O (`ServerSocket`/`Socket`), locking (`ReentrantReadWriteLock`), hashing (`MessageDigest`), and concurrency (`ExecutorService`) 100% primitive. |
| **JSON Serialization / Parsing** | **Jackson** (`com.fasterxml.jackson.core:jackson-databind:2.18.2` via Maven `pom.xml`, already cached locally). | Encodes/decodes exact Type `0x00` Request / Response / Event JSON envelopes and nested payloads. |
| **Persistence (CSV-Backed Store)** | Pure-Java transactional CSV-backed store (`./storage/db/*.csv` using a primitive RFC-4180 CSV helper + atomic `.tmp` + `Files.move(..., ATOMIC_MOVE)`) with in-memory synchronized indexes. | Preserves the exact relational entities (`users`, `groups`, `memberships`, `join_requests`, `files`) and startup reconciliation from Slides 4, 5, and 13 without external JDBC drivers. |
| **Two Modules (`client` & `server`)** | Strictly two runnable modules: `server/` and `client/` (built via Maven multi-module `pom.xml` with independent protocol/frame classes in each module). | Keeps `client` and `server` cleanly separated while managing the Jackson dependency. |
| **Mandatory TX / RX Wire Tracing** | **Both** Client and Server wrap all socket I/O in a `WireLogger` / `FrameTransport` that prints: <br>1. **Before sending**: `[TX ->] [conn/peer] len=N type=0x00|0x01 ...` <br>2. **Upon receiving**: `[RX <-] [conn/peer] len=N type=0x00|0x01 ...` | Covers every JSON control/event frame (full JSON printed) and every binary `0x01` chunk frame (UUID, offset, chunkLen, and hex preview of first 16 bytes so 32 KiB raw data does not flood the terminal). |
| **Terminal UI (TUI)** | Pure ANSI/console TUI for both Server (dashboard + live wire log) and Client (workspace state bar + menu/command prompt + live TX/RX & Push Event log). | Designed with thread-safe `System.out` synchronization and line/menu-driven input so TX/RX logs and async `EVENT` frames never corrupt user input. |
| **Vertical Slice Delivery** | Built slice-by-slice by Use Case (`UC1` $\to$ `UC9`), where every slice is runnable end-to-end across Client TUI $\leftrightarrow$ TCP Wire $\leftrightarrow$ Server Pipeline $\leftrightarrow$ Storage. | Each slice produces a testable, demo-ready milestone. |

> [!NOTE]
> **Confirmed Architecture Decisions**
> 1. **JSON Library**: `jackson-databind` (`2.18.2`) via Maven.
> 2. **Persistence**: CSV-backed atomic file store (`./storage/db/*.csv`) with pure-Java RFC-4180 CSV codec and in-memory synchronized indexes.
> 3. **Transport**: Pure TCP (`java.net.ServerSocket` / `java.net.Socket`) first; optional `javax.net.ssl` TLS wrapper can be layered in later without changing LTV framing.
> 4. **Module Independence**: `client/` and `server/` each contain their own `LtvFrame`, `LtvCodec`, `JsonCodec`, and `WireLogger` classes so the two modules remain strictly decoupled.

---

## 2. Faithful Protocol & Architecture Specification (From `.tex`)

### 2.1 Transport & LTV Framing (Slides 6–7)
Every message on the single persistent TCP connection uses the **5-byte fixed header**:

```text
+-------------------+---------------+---------------------------------------+
| Length N (4B BE)  | Type (1B)     | Payload (N - 1 bytes)                 |
+-------------------+---------------+---------------------------------------+
|<------- 5-byte Header ----------->|
                    |<-------------- Length N bytes ----------------------->|
```

- **Bounds check**: `1 <= N <= 1_048_576` (1 MiB). If `N < 1` or `N > 1_048_576`, or unknown `Type`, log the invalid frame and immediately **close the TCP connection**.
- **`Type = 0x00`**: UTF-8 JSON Control / Event Message (`Payload` = UTF-8 JSON string of `N - 1` bytes).
- **`Type = 0x01`**: Raw Binary File Chunk (`N = 29 + ChunkLen`):
  - `Transfer UUID` (`16B`, Big-Endian MSB + LSB)
  - `Offset` (`8B`, Big-Endian `long`, starts at `0`, must match next expected byte)
  - `ChunkLen` (`4B`, Big-Endian `int`, `1 <= ChunkLen <= 32768`)
  - `Raw File Bytes` (`ChunkLen` bytes)

### 2.2 JSON Envelope Schema (Slide 8)
- **Client Request**:
  ```json
  {"v":1,"kind":"REQUEST","reqId":"r17","cmd":"FILE_UPLOAD_INIT","payload":{...}}
  ```
- **Server Response (Success)**:
  ```json
  {"v":1,"kind":"RESPONSE","reqId":"r17","cmd":"FILE_UPLOAD_INIT","ok":true,"payload":{...}}
  ```
- **Server Response (Error)**:
  ```json
  {"v":1,"kind":"RESPONSE","reqId":"r18","cmd":"DIR_DELETE","ok":false,"error":{"code":"FORBIDDEN_NOT_ADMIN","message":"Only Group Admin can delete."}}
  ```
- **Server Push Event (Unsolicited)**:
  ```json
  {"v":1,"kind":"EVENT","event":"GROUP_FILE_ADDED","payload":{...}}
  ```

### 2.3 Two-Module Directory Structure

```text
Network-Programming/
├── pom.xml                                  # Maven aggregator (2 modules: server, client) + JSON dependency
├── server/
│   ├── pom.xml
│   ├── src/main/java/com/fileshare/server/
│   │   ├── ServerMain.java                  # Entry point, ServerSocket accept loop, startup recovery
│   │   ├── net/
│   │   │   ├── LtvFrame.java                # 5-byte header + 0x00 / 0x01 representation
│   │   │   ├── LtvCodec.java                # Exact byte-stream reader/writer + bounds validation
│   │   │   ├── JsonCodec.java               # Envelope/payload serialization via JSON library
│   │   │   ├── WireLogger.java              # Mandatory [TX ->] and [RX <-] formatted tracer
│   │   │   └── ClientSession.java           # Per-socket worker, serialized outbound writer, state
│   │   ├── pipeline/
│   │   │   ├── RequestRouter.java           # 5-stage pipeline: Decode -> Validate -> Auth -> Lock -> Execute
│   │   │   └── RbacGuard.java               # Dynamic (userId, groupId, role) & path traversal check
│   │   ├── concurrency/
│   │   │   └── GroupLockManager.java        # Per-group ReentrantReadWriteLock (tryWriteLock -> LOCK_CONFLICT)
│   │   ├── storage/
│   │   │   ├── MetadataStore.java           # Atomic CSV-backed store (users, groups, memberships, joinReqs, files)
│   │   │   └── FileStorageEngine.java       # /storage/groups/{groupId}/ + /storage/.tmp/ staging & SHA-256
│   │   └── tui/
│   │       └── ServerTui.java               # Console dashboard: active sessions, locks, live TX/RX logs, admin CLI
│   └── storage/                             # Runtime data (gitignored): db/, groups/, .tmp/
│
└── client/
    ├── pom.xml
    └── src/main/java/com/fileshare/client/
        ├── ClientMain.java                  # Entry point & dependency wiring
        ├── net/
        │   ├── LtvFrame.java                # Matching LTV frame model
        │   ├── LtvCodec.java                # Exact byte-stream reader/writer
        │   ├── JsonCodec.java               # Envelope/payload serialization via JSON library
        │   ├── WireLogger.java              # Mandatory [TX ->] and [RX <-] formatted tracer
        │   └── ServerConnection.java        # Socket manager, async ReaderThread, reqId->CompletableFuture map
        ├── transfer/
        │   └── TransferManager.java         # Client-side SHA-256 computation, 32 KiB chunk streaming, download verification
        └── tui/
            └── ClientTui.java               # Interactive TUI: auth/group/dir/transfer menus, event feed, TX/RX trace view
```

### 2.4 Wire Tracing Contract (Both Modules)
Every network interaction follows a strict **4-point visibility rule** across Sender and Receiver:

```text
[Client Action]
  1. Client prints:  [CLIENT TX ->] type=0x00 len=112 json={"v":1,"kind":"REQUEST",...}
  2. Server prints:  [SERVER RX <-] [conn#1 127.0.0.1:54312] type=0x00 len=112 json={...}
  3. Server prints:  [SERVER TX ->] [conn#1 user=alice] type=0x00 len=94 json={"v":1,"kind":"RESPONSE",...}
  4. Client prints:  [CLIENT RX <-] type=0x00 len=94 json={"v":1,"kind":"RESPONSE",...}
```

For `Type 0x01` binary chunks:
```text
[CLIENT TX ->] type=0x01 len=32797 uuid=9b1deb4d-... offset=0 chunkLen=32768 shaPreview=255044462d312e37...
[SERVER RX <-] [conn#1 user=alice] type=0x01 len=32797 uuid=9b1deb4d-... offset=0 chunkLen=32768
```
- The outbound socket write lock guarantees **no two frames ever interleave** on the wire or in the TX log.

---

## 3. Vertical Slice Development Plan (By Use Case)

Each slice builds vertically from **Client TUI $\to$ Wire Codec + TX/RX Logging $\to$ Server Pipeline $\to$ Storage/Locking $\to$ End-to-End Verification**.

### Slice 0: Transport Core, JSON Codec, Wire Tracer & TUI Skeleton
- **Goal**: Establish the raw TCP connection, 5-byte LTV framing, Maven + JSON library envelope codec, synchronized TX/RX logging on both sides, and `HEARTBEAT_PING`.
- **Commands**: `HEARTBEAT_PING` (`timestamp` $\to$ `pong`).
- **Deliverables**:
  - `LtvCodec` (handles partial TCP reads via `readFully` loop and concatenated frames cleanly; disconnects on `N < 1` or `N > 1_048_576`).
  - `JsonCodec` (wrapper around the chosen JSON library for `REQUEST`, `RESPONSE`, and `EVENT` envelopes).
  - `WireLogger` (`[TX ->]` before flush, `[RX <-]` immediately after frame decode on both modules).
  - `ClientSession` (dedicated outbound serialization lock) & `ServerConnection` (background reader thread dispatching `RESPONSE` by `reqId` and `EVENT` to event listener).
  - `ServerTui` & `ClientTui` basic loops (`connect`, `ping`, `exit`).
- **Verification**:
  - Client sends `HEARTBEAT_PING`; verify all 4 TX/RX prints appear.
  - Fragmented frame test (send 5-byte header in two `write` calls) and oversized frame test (`N = 2_000_000` closes socket).

---

### Slice 1 (UC1): Identity, Authentication & Connection Lifecycle
- **Goal**: Register accounts, log in/out, bind user identity to the TCP connection, and enforce the Connection Lifecycle state machine (`DISCONNECTED` $\to$ `CONNECTED` $\to$ `AUTHENTICATED`).
- **Commands**: `AUTH_REGISTER`, `AUTH_LOGIN`, `AUTH_LOGOUT`.
- **Key `.tex` Rules**:
  - Salted password hashes stored on server (`SecureRandom` 16B salt + `SHA-256` in pure Java).
  - `AUTH_REGISTER` / `AUTH_LOGIN` allowed **only** while unauthenticated; failed login leaves connection `CONNECTED` (unauthenticated).
  - Protected commands return `UNAUTHENTICATED` when not logged in.
  - `AUTH_LOGOUT` returns connection to `CONNECTED` and cleans up session state.
- **TUI UX**:
  - Client TUI shows `[Disconnected]` / `[Connected: guest]` / `[Authenticated: username (id)]` header and Auth menu (`Register`, `Login`, `Logout`).
- **Verification**: Register two users (`alice`, `bob`), verify duplicate username rejection, bad password rejection, successful login/logout, and full TX/RX trace.

---

### Slice 2 (UC2 & UC3): Group Lifecycle, Join Requests & Admin Review
- **Goal**: Create groups (auto-assigning creator as `ADMIN`), discover groups, submit join requests, and allow Group Admins to accept/reject applicants with real-time notifications.
- **Commands**: `GROUP_CREATE`, `GROUP_LIST` (`"ALL"` | `"MY_GROUPS"`), `GROUP_JOIN_REQ`, `GROUP_JOIN_REVIEW` (`"ACCEPT"` | `"REJECT"`), `GROUP_MEMBERS`, `GROUP_LEAVE`.
- **Server Push Events**:
  - `JOIN_REQUESTED` pushed to online Group Admin when `GROUP_JOIN_REQ` is submitted (Slide 15).
  - `JOIN_ACCEPTED` pushed to applicant when approved (Slide 15); `JOIN_REJECTED` when rejected.
- **Key `.tex` Rules**:
  - `GROUP_CREATE` creates `/storage/groups/{groupId}/` directory and records creator as `ADMIN`.
  - Only `Non-Member` can call `GROUP_JOIN_REQ`; duplicate pending requests rejected.
  - Only `Group Admin` can call `GROUP_JOIN_REVIEW`; non-admin receives `FORBIDDEN_NOT_ADMIN`.
  - `GROUP_LEAVE` revokes membership; **Admin cannot abandon group** (`ADMIN_CANNOT_LEAVE`).
- **TUI UX**:
  - Client TUI Group Lobby screen: list all/my groups with roles, create group, request join, pending join requests inbox (for Admins), member roster view.
- **Verification**: Multi-client demo (Alice creates Group 1, Bob requests join $\to$ Alice receives `EVENT: JOIN_REQUESTED` in real time $\to$ Alice accepts $\to$ Bob receives `EVENT: JOIN_ACCEPTED` and sees Group 1 in `MY_GROUPS`).

---

### Slice 3 (UC4 & UC7): Workspace Navigation, Subfolders & Group Locking
- **Goal**: Browse hierarchical group folders, inspect file metadata, create subfolders, and enforce group isolation + `ReentrantReadWriteLock`.
- **Commands**: `DIR_LIST`, `DIR_CREATE`, `FILE_INFO`.
- **Key `.tex` Rules**:
  - Strict path canonicalization inside `/storage/groups/{groupId}/` — any `..` escape or path outside group root is rejected (`INVALID_PATH`).
  - Only approved group members (`MEMBER` or `ADMIN`) can execute `DIR_LIST`, `DIR_CREATE`, `FILE_INFO`.
  - `DIR_CREATE` rejects duplicate directory names (`ALREADY_EXISTS`) and acquires group write lock.
  - `DIR_LIST` acquires group read lock and returns `[name, isDir, size, modified, author]`.
- **TUI UX**:
  - Client TUI Workspace Browser: shows current group & path (e.g., `Group #1:/reports`), tabular directory listing (`[DIR]`/`[FILE]`, size, author, modified), `cd <dir>` / `cd ..`, `mkdir <name>`, `info <file>`.
- **Verification**: Member creates nested subfolders `/reports/2026`, lists directory, non-member gets `FORBIDDEN_NOT_MEMBER`, path traversal `../../etc/passwd` rejected.

---

### Slice 4 (UC5): Chunked Upload, `.tmp` Staging & Atomic Commit
- **Goal**: Upload local files via `Type 0x01` binary frames (`<= 32 KiB` per chunk) into staging, verify byte size + rolling SHA-256, and atomically publish into the group repository.
- **Commands**: `FILE_UPLOAD_INIT`, `Type 0x01` Chunk (Client $\to$ Server), `FILE_UPLOAD_FINISH`, `FILE_UPLOAD_ABORT`.
- **Server Push Event**: `GROUP_FILE_ADDED` broadcast to online members of the group upon commit (Slide 8).
- **Key `.tex` Rules (Slides 11, 13, 16)**:
  - Upload is **new items only; no overwrite** (Slide 3: reject if target path already exists).
  - `FILE_UPLOAD_INIT` (`groupId`, `path`, `fileSize`) allocates `/storage/.tmp/.upload_{transferId}.tmp`, enforces **1 active transfer per connection** (`v1`), returns `transferId`, `chunkSize: 32768`, `nextOffset: 0` (no upfront hash required).
  - Each `Type 0x01` chunk validates: active transfer ownership, `offset == nextOffset`, `1 <= chunkLen <= 32768`, `nextOffset + chunkLen <= declaredFileSize`. Client computes rolling SHA-256 while reading/streaming chunks; server appends bytes and updates its streaming `MessageDigest("SHA-256")`.
  - `FILE_UPLOAD_FINISH` (`transferId`, `sha256`) sends the client's final SHA-256 once after all chunks are transmitted; server verifies `receivedBytes == fileSize` and `computedSha256.equals(sha256)`. Then under **group write lock**, rechecks permissions and destination absence, performs atomic move (`Files.move(..., ATOMIC_MOVE)`) into `/storage/groups/{groupId}/...`, persists file metadata, and broadcasts `GROUP_FILE_ADDED`.
  - `FILE_UPLOAD_ABORT`, verification failure, stalled transfer timeout, or **socket disconnect** transitions to `ABORTED` and deletes the `.tmp` file immediately.
- **TUI UX**:
  - Client TUI upload prompt (local file path $\to$ remote group path), live progress bar (`[####------] 40%`), plus TX/RX summary for init, each `0x01` chunk, and finish.
- **Verification**:
  - Upload small text file and multi-megabyte binary file (> 32 KiB, multiple chunks).
  - Corrupt hash test (`HASH_MISMATCH` $\to$ `.tmp` deleted, file absent from `DIR_LIST`).
  - Mid-transfer client disconnect (`kill` / close socket $\to$ server cleans up `.tmp` file).

---

### Slice 5 (UC6): Streamed Download (with Resume) & Concurrency Conflict Arbitration
- **Goal**: Stream files from server to client using `Type 0x01` frames under a shared group ReadLock (supporting resume from a partial `.part` offset), verify integrity on client, and demonstrate `LOCK_CONFLICT` with concurrent writes.
- **Commands**: `FILE_DOWNLOAD_INIT`, `Type 0x01` Stream (Server $\to$ Client).
- **Key `.tex` Rules (Slides 11, 14, 17)**:
  - `FILE_DOWNLOAD_INIT` (`groupId`, `filePath`, optional `offset` defaulting to `0`) checks membership, validates `0 <= offset <= fileSize` (`INVALID_OFFSET` otherwise), acquires **group shared ReadLock**, replies with `transferId`, `fileSize`, `sha256`, `offset`, and immediately streams `Type 0x01` chunks (`32 KiB`) from `offset` to EOF (0 chunks if `offset == fileSize`).
  - Server releases ReadLock immediately after the last chunk write completes or on socket failure.
  - Client retains partial `.part` files on disconnect; on resume (`offset = Files.size(partPath)`), hashes existing bytes `0..offset` from `.part`, appends incoming `Type 0x01` chunks while updating SHA-256, and renames `.part` to the final file only when total bytes and full-file `sha256` verify (deleting `.part` to restart from `0` if `offset > fileSize` or `HASH_MISMATCH`, no application ACK sent per Slide 11).
  - **Concurrency Arbitration (Slide 17)**: While a ReadLock is held by a downloading client, a write command (`DIR_CREATE` / Slice 6 `DIR_DELETE` / `FILE_DELETE` / `FILE_RENAME` / `DIR_RENAME`) using `writeLock.tryLock()` immediately fails with `LOCK_CONFLICT`.
- **TUI UX**:
  - Client TUI download prompt (`remoteFilePath`, `localSaveDir`, auto-detect or confirm resuming existing `.part` file), progress bar, SHA-256 verification status (`VERIFIED OK`).
- **Verification**:
  - Two clients download simultaneously (both succeed concurrently via shared ReadLock).
  - Interrupted download leaves `.part`; resuming from non-zero `offset` completes and passes full-file SHA-256 verification.
  - Downloaded file SHA-256 matches original byte-for-byte.

---

### Slice 6 (UC8): Administrative Protection (Rename & Delete)
- **Goal**: Implement exclusive Admin-only rename and delete operations on files and directories, guarded by RBAC and group write locks.
- **Commands**: `FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE`.
- **Server Push Events**: Broadcast change events (`GROUP_FILE_RENAMED`, `GROUP_FILE_DELETED`, `GROUP_DIR_RENAMED`, `GROUP_DIR_DELETED`) to group members.
- **Key `.tex` Rules (Slides 3, 10, 14, 17)**:
  - Non-admin group member attempting any of the 4 commands is rejected with `FORBIDDEN_NOT_ADMIN` before touching locks or disk.
  - Admin must acquire group exclusive **WriteLock** (`tryLock`). If an active download holds a ReadLock, return `LOCK_CONFLICT` (matching Slide 17 sequence diagram!).
  - `DIR_DELETE` supports `recursive` flag (reject non-empty dir if `recursive == false`).
  - Updates both filesystem and metadata store atomically.
- **Verification**:
  - Member tries `FILE_DELETE` $\to$ `FORBIDDEN_NOT_ADMIN`.
  - Admin tries `DIR_DELETE` during throttled/active download $\to$ `LOCK_CONFLICT`.
  - Admin runs `FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE(recursive=true)` after download finishes $\to$ succeeds and notifies members.

---

### Slice 7 (UC9): Real-Time Notifications, Startup Recovery & Protocol Stress Testing
- **Goal**: Harden the system end-to-end against edge cases defined in the `.tex` specification.
- **Scope**:
  - **Server Startup Reconciliation (Slide 13)**: On boot, purge orphaned `/storage/.tmp/*.tmp` staging files and reconcile any partially committed metadata/disk state.
  - **Stalled Transfer Watchdog (Slide 12)**: Background reaper or socket `SO_TIMEOUT` / deadline check that aborts stalled uploads and releases orphaned locks.
  - **Live Event Feed (UC9)**: Ensure Client TUI displays unsolicited `EVENT` notifications cleanly without blocking active prompts, and auto-refreshes cached group/directory state when notified.
  - **Protocol Edge-Case & Concurrency Test Suite** (pure-Java test runner using `java.net.Socket` directly, no JUnit required):
    1. Split-header / 1-byte-at-a-time TCP fragmentation test + concatenated multi-frame test.
    2. Invalid frame bounds (`N = 0`, `N = 1_048_577`) triggers server disconnect.
    3. Full RBAC matrix verification across Guest / Non-Member / Member / Admin.
    4. Active download vs. Admin `DIR_DELETE` $\to$ `LOCK_CONFLICT` reproduction.
    5. Mid-upload disconnect $\to$ zero ghost files left in group listing or `.tmp/`.

---

## 4. Command & Error Code Reference Matrix

| Category | Command | Allowed Role | Lock Type | Slice |
| :--- | :--- | :--- | :--- | :---: |
| **System** | `HEARTBEAT_PING` | Any connected | None | 0 |
| **Auth** | `AUTH_REGISTER`, `AUTH_LOGIN` | Unauthenticated | None | 1 |
| **Auth** | `AUTH_LOGOUT` | Authenticated | None | 1 |
| **Group** | `GROUP_CREATE`, `GROUP_LIST` | Authenticated | None | 2 |
| **Group** | `GROUP_JOIN_REQ` | Non-Member | None | 2 |
| **Group** | `GROUP_JOIN_REVIEW` | Group Admin | None | 2 |
| **Group** | `GROUP_MEMBERS`, `GROUP_LEAVE` | Member / Admin | None | 2 |
| **Directory** | `DIR_LIST`, `FILE_INFO` | Member / Admin | ReadLock | 3 |
| **Directory** | `DIR_CREATE` | Member / Admin | WriteLock | 3 |
| **Transfer** | `FILE_UPLOAD_INIT`, `0x01`, `FINISH`, `ABORT` | Member / Admin | WriteLock (on commit) | 4 |
| **Transfer** | `FILE_DOWNLOAD_INIT`, `0x01` Stream | Member / Admin | ReadLock (until stream ends) | 5 |
| **Admin** | `FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE` | **Group Admin Only** | WriteLock (`tryLock`) | 6 |

Standardized `error.code` values:
- From `.tex`: `FORBIDDEN_NOT_ADMIN`, `LOCK_CONFLICT`
- Supporting codes: `BAD_REQUEST`, `UNAUTHENTICATED`, `ALREADY_AUTHENTICATED`, `INVALID_CREDENTIALS`, `USERNAME_TAKEN`, `FORBIDDEN_NOT_MEMBER`, `ALREADY_MEMBER`, `ADMIN_CANNOT_LEAVE`, `NOT_FOUND`, `ALREADY_EXISTS`, `INVALID_PATH`, `TRANSFER_IN_PROGRESS`, `INVALID_TRANSFER`, `INVALID_OFFSET`, `SIZE_MISMATCH`, `HASH_MISMATCH`, `INTERNAL_ERROR`.

---

## 5. How We Will Proceed Step-by-Step

1. **Execute Slice 0** first and run it live with two terminals (Server TUI + Client TUI) to verify TX/RX wire printing, LTV framing, and Jackson JSON encoding/decoding over pure TCP.
2. **Iterate Slice 1 $\to$ Slice 7** one vertical slice at a time—completing code, TX/RX verification, and edge-case tests for each slice before starting the next.
