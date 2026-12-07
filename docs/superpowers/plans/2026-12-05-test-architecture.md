# Test Architecture Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a 3-tier test architecture combining Maven/JUnit 5 unit tests (`mvn test`), a language-isolated Python raw-byte TCP wire protocol suite (`tests/protocol`), and a Python E2E functional suite driving real `ServerMain` and `ClientMain` TUI processes (`tests/e2e`).

**Architecture:** Tier 1 runs inside `server` and `client` using JUnit 5 (`5.11.4`) and Maven Surefire (`3.5.4`). Tiers 2 and 3 live in `tests/` using Python `3.12` + `pytest`, completely isolated from Java's codec/envelope classes: `tests/protocol/wire.py` crafts and parses raw LTV frames (`>IB` + payload) over raw TCP sockets, while `tests/e2e/tui_driver.py` drives compiled `ServerMain` and `ClientMain` subprocesses against ephemeral ports (`--port 0`) and isolated temp directories.

**Tech Stack:** Java 21, Maven 3, JUnit Jupiter `5.11.4`, Maven Surefire `3.5.4`, Jackson `2.18.2`, Python `3.12`, `pytest`.

**Spec:** [2026-12-05-test-architecture-design.md](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/superpowers/specs/2026-12-05-test-architecture-design.md)

## Global Constraints

- Java 21, Maven (`pom.xml`, `server/pom.xml`, `client/pom.xml`), Jackson `2.18.2`; Python `3.12` + `pytest` for Tiers 2 and 3.
- `ServerMain` keeps default production values (`--download-chunk-delay-ms 0`, `--upload-idle-timeout-ms 30000`, `--upload-watchdog-interval-ms 5000`) when flags are omitted.
- Python protocol tests (`tests/protocol/`) must use only Python stdlib `socket`/`struct`/`json`/`hashlib`/`uuid` — zero imports from or invocations of Java `LtvCodec`, `LtvFrame`, `JsonCodec`, or `Envelope`.
- Wire protocol constants: outer frame `4B Big-Endian int32 N` (`1 <= N <= 1_048_576`) + `1B type` (`0x00` JSON, `0x01` Binary Chunk) + `(N - 1)B` payload; Type `0x01` subheader `16B transferId UUID` + `8B BE int64 offset >= 0` + `4B BE int32 chunkLen` (`1 <= chunkLen <= 32_768`) + `chunkLen` raw bytes.
- No test may read or mutate `server/storage/`; all tests must use isolated temp directories and `--port 0`.
- No fixed `sleep()` synchronization for readiness or async state checks; wait on `Listening on 0.0.0.0:<port>`, `client> ` prompts, or received wire frames.

## Review Focus

1. Negative or invalid CLI numeric flags passed to `ServerMain` (`--download-chunk-delay-ms -5`, `--upload-idle-timeout-ms -1`) -> clamped safely to `>= 0` (or throws clear `IllegalArgumentException`) without corrupting server startup (tested in Task 1 `ServerMainCliTest`).
2. `wire.expect_eof()` encountering abrupt TCP RST (`ConnectionResetError`) vs clean FIN (`b""`) after the server rejects malformed outer frames (`N=0`, `N=1_048_577`, unknown type) -> both recognized cleanly as server-initiated disconnect within timeout (tested in Task 5 `test_framing_raw.py`).
3. `ClientTuiDriver` receiving async `[EVENT ...]` lines (`printAsyncLine`) interleaved while sitting idle at `client> ` -> prompt re-emitted cleanly and `wait_for_output()` / subsequent `send_command()` do not lose or misalign output (tested in Task 9 `test_e2e_admin_and_live_feed.py`).
4. `FileMetadataStore` startup reconciliation when `.tmp` staging artifacts or `db.tmp` files exist alongside `entries.csv` and disk files -> `.tmp` purged and metadata synced cleanly without data loss (tested in Task 2 `FileMetadataStoreTest` and Task 8 `test_recovery_raw.py`).
5. `TransferManager.downloadFile` when a local `.part` file exists and the server responds with `LOCK_CONFLICT` or `INVALID_OFFSET` -> destination file is not corrupted, `.part` self-heals on `HASH_MISMATCH` / `INVALID_OFFSET`, and `LOCK_CONFLICT` returns structured failure (tested in Task 4 `TransferManagerTest` and Task 9 `test_e2e_files_and_resume.py`).

---

### Task 1: Maven JUnit 5 + Surefire Setup & `ServerMain` Timing CLI Flags

**Files:**
- Modify: `pom.xml:19-63`
- Modify: `server/pom.xml:16-37`
- Modify: `client/pom.xml:16-37`
- Modify: `server/src/main/java/com/fileshare/server/ServerMain.java:29-87`
- Test: `server/src/test/java/com/fileshare/server/ServerMainCliTest.java`

**Interfaces:**
- Produces in `pom.xml`: JUnit BOM `5.11.4` and `maven-surefire-plugin` `3.5.4` for `server` and `client`.
- Produces in `ServerMain.java`:
  - `static long parseDownloadChunkDelayMs(String[] args)` (flag `--download-chunk-delay-ms`, default `0L`, clamped `>= 0L`)
  - `static long parseUploadIdleTimeoutMs(String[] args)` (flag `--upload-idle-timeout-ms`, default `UploadStagingManager.DEFAULT_IDLE_TIMEOUT_MS`)
  - `static long parseUploadWatchdogIntervalMs(String[] args)` (flag `--upload-watchdog-interval-ms`, default `UploadStagingManager.DEFAULT_WATCHDOG_INTERVAL_MS`)

- [ ] **Step 1: Configure JUnit 5 and Maven Surefire in `pom.xml`, `server/pom.xml`, and `client/pom.xml`**
  Add `org.junit:junit-bom` (`5.11.4`, `type=pom`, `scope=import`) to `<dependencyManagement>` and `maven-surefire-plugin` (`3.5.4`) to `<pluginManagement>` in `pom.xml`. Add `org.junit.jupiter:junit-jupiter` (`scope=test`) to `server/pom.xml` and `client/pom.xml`.

- [ ] **Step 2: Write failing `ServerMainCliTest.java`**
```java
package com.fileshare.server;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerMainCliTest {
    @Test
    void defaultsMatchProductionConstants() {
        assertEquals(0L, ServerMain.parseDownloadChunkDelayMs(new String[0]));
        assertEquals(30_000L, ServerMain.parseUploadIdleTimeoutMs(new String[0]));
        assertEquals(5_000L, ServerMain.parseUploadWatchdogIntervalMs(new String[0]));
    }

    @Test
    void parsesCustomTimingFlagsAndClampsNegativeDelay() {
        String[] args = {"--download-chunk-delay-ms", "75", "--upload-idle-timeout-ms", "200", "--upload-watchdog-interval-ms", "50"};
        assertEquals(75L, ServerMain.parseDownloadChunkDelayMs(args));
        assertEquals(200L, ServerMain.parseUploadIdleTimeoutMs(args));
        assertEquals(50L, ServerMain.parseUploadWatchdogIntervalMs(args));
        assertEquals(0L, ServerMain.parseDownloadChunkDelayMs(new String[]{"--download-chunk-delay-ms", "-5"}));
        assertEquals(0L, ServerMain.parseUploadIdleTimeoutMs(new String[]{"--upload-idle-timeout-ms", "-1"}));
    }
}
```

- [ ] **Step 3: Run `mvn -o -pl server test -Dtest=ServerMainCliTest` to verify compilation fails (methods not yet defined)**
  Expected: `COMPILATION ERROR` mentioning missing `parseDownloadChunkDelayMs`, `parseUploadIdleTimeoutMs`, `parseUploadWatchdogIntervalMs`.

- [ ] **Step 4: Implement CLI flag parsing in `ServerMain.java`**
  Add `parseLongArg(String[] args, String flag, long defaultValue)` (returning `Math.max(0L, parsed)`), expose the three package-private static helpers, and pass them into `new UploadStagingManager(storageRoot, groupStore, fileMetadataStore, lockManager, idleTimeoutMs, watchdogIntervalMs)` and `new DownloadStreamer(fileMetadataStore, lockManager, uploadStagingManager, chunkDelayMs)`.

- [ ] **Step 5: Run `mvn -o test` and verify `ServerMainCliTest` runs and passes**
  Expected: `Tests run: 2, Failures: 0, Errors: 0`, `BUILD SUCCESS`.

- [ ] **Step 6: Commit**
```bash
git add pom.xml server/pom.xml client/pom.xml server/src/main/java/com/fileshare/server/ServerMain.java server/src/test/java/com/fileshare/server/ServerMainCliTest.java
git commit -m "build: wire JUnit 5 + Surefire and add ServerMain test-timing CLI flags"
```

---

### Task 2: Server Tier 1 Unit Tests — Framing, Codecs, Security, Locks, & Storage

**Files:**
- Create: `server/src/test/java/com/fileshare/server/net/LtvFramingAndCodecTest.java`
- Create: `server/src/test/java/com/fileshare/server/net/EnvelopeAndJsonCodecTest.java`
- Create: `server/src/test/java/com/fileshare/server/net/SessionRegistryTest.java`
- Create: `server/src/test/java/com/fileshare/server/storage/CsvCodecAndPasswordHasherTest.java`
- Create: `server/src/test/java/com/fileshare/server/concurrency/GroupLockManagerTest.java`
- Create: `server/src/test/java/com/fileshare/server/storage/StoresAndReconciliationTest.java`

**Interfaces:**
- Consumes existing classes in `com.fileshare.server.net`, `com.fileshare.server.storage`, `com.fileshare.server.concurrency`.
- Produces self-contained JUnit 5 `@Test` suites using `@TempDir Path tempDir`.

- [ ] **Step 1: Write unit tests for net codecs and registry (`LtvFramingAndCodecTest`, `EnvelopeAndJsonCodecTest`, `SessionRegistryTest`)**
  Cover:
  - `LtvFrame.validateFrameLength` boundaries (`0`, `1`, `1_048_576`, `1_048_577`), `binaryChunk` bounds (`offset < 0`, `chunkLen = 0`, `32_769`), `chunkHeadHex`.
  - `LtvCodec.readFrame` / `writeFrame` via `ByteArrayInputStream`/`ByteArrayOutputStream`: clean EOF (`null`), truncated 4B header / type byte / payload (`EOFException`), unknown frame type (`ProtocolException`), concatenated frames.
  - `JsonCodec.decode` / `encode`: `v != 1`, unknown JSON fields rejected, forbidden cross-kind fields (`REQUEST` with `ok`/`error`, `EVENT` with `reqId`/`cmd`), error `RESPONSE` missing `error.code`.
  - `SessionRegistry`: monotonic `conn#N`, `findByUserId` across multiple concurrent sessions of one user, `unregister`, `closeAll`.

- [ ] **Step 2: Write unit tests for `CsvCodecAndPasswordHasherTest` and `GroupLockManagerTest`**
  Cover:
  - `CsvCodec.formatRow` / `parse` / `writeTableAtomically` / `readTable` with commas, quotes, newlines, and `null` fields.
  - `PasswordHasher.generateSaltHex`, `hashPasswordHex`, `verify` (valid, wrong password, tampered hash).
  - `GroupLockManager`: multiple concurrent `tryReadLock` leases (`activeReaders == 2`), `tryWriteLock` returns empty while read-locked, `tryReadLock` returns empty while write-locked, lease `close()` restores availability and clears `status()`.

- [ ] **Step 3: Write unit tests for `StoresAndReconciliationTest` (`UserStore`, `GroupStore`, `FileMetadataStore`)**
  Cover:
  - `UserStore`: register, case-insensitive duplicate `USERNAME_TAKEN`, authenticate valid/invalid, reload from same `@TempDir`.
  - `GroupStore`: create group (auto `ADMIN`), `GROUP_NAME_TAKEN`, join request duplicate/already-member guards, accept/reject review, admin-cannot-leave-with-members vs sole-admin deletion/leave rule.
  - `FileMetadataStore`: path traversal (`..`, NUL, backslash) -> `INVALID_PATH`, nested `DIR_CREATE`, descendant `DIR_RENAME` & recursive `DIR_DELETE`, startup reconciliation purging stale `.tmp`/`db.tmp` and pruning orphaned entries vs recovering untracked disk files.

- [ ] **Step 4: Run `mvn -o -pl server test` and verify all new tests pass**
  Expected: All test classes in Task 2 run with `Failures: 0, Errors: 0`.

- [ ] **Step 5: Commit**
```bash
git add server/src/test/java/com/fileshare/server/
git commit -m "test(server): add JUnit 5 unit tests for codecs, security, locks, and storage"
```

---

### Task 3: Server Tier 1 Unit Tests — Pipeline, Staging/Streaming, & `ServerTui`

**Files:**
- Create: `server/src/test/java/com/fileshare/server/pipeline/RbacGuardAndRouterTest.java`
- Create: `server/src/test/java/com/fileshare/server/storage/UploadAndDownloadUnitTest.java`
- Create: `server/src/test/java/com/fileshare/server/tui/ServerTuiTest.java`

**Interfaces:**
- Consumes `RbacGuard`, `RequestRouter`, `UploadStagingManager`, `DownloadStreamer`, `ServerTui`, `TcpServer`.

- [ ] **Step 1: Write `RbacGuardAndRouterTest`**
  Cover:
  - Non-`REQUEST` envelope routed directly -> `BAD_REQUEST`.
  - `UNKNOWN_COMMAND` -> `ok: false, error.code = "UNKNOWN_COMMAND"`.
  - Unauthenticated command -> `UNAUTHENTICATED`; `AUTH_LOGIN` / `AUTH_REGISTER` while authenticated -> `ALREADY_AUTHENTICATED`.
  - `requireGroupMember` (`NOT_FOUND`, `FORBIDDEN_NOT_MEMBER`) and `requireGroupAdmin` (`FORBIDDEN_NOT_ADMIN`).
  - `RequestRouter.handleBinaryChunk` as guest (`BAD_REQUEST`) vs authenticated without active upload (`INVALID_TRANSFER`).
  - `WriteLock` `LOCK_CONFLICT` during `FILE_UPLOAD_FINISH` commit when a `ReadLock` is held on the target group.

- [ ] **Step 2: Write `UploadAndDownloadUnitTest`**
  Cover:
  - `UploadStagingManager` with custom short `idleTimeoutMs = 150L, watchdogIntervalMs = 40L`: staged `.tmp` cleaned up automatically when stalled; `abortConnectionTransfers` cleanup; `HASH_MISMATCH` and `SIZE_MISMATCH` rollback; `INVALID_OFFSET` rejection.
  - `DownloadStreamer` with `perChunkDelayMs = 0L`: `offset < 0` -> `INVALID_OFFSET`, `offset > fileSize` -> `INVALID_OFFSET`, `TRANSFER_IN_PROGRESS` when upload active, `LOCK_CONFLICT` when group write-locked, and `ReadLock` released cleanly if `prepareDownload` throws `NOT_FOUND`.

- [ ] **Step 3: Write `ServerTuiTest`**
  Use `TcpServer(0, ...)` (closed cleanly in `@AfterEach`), `BufferedReader(new StringReader("help\nsessions\nlocks\ntransfers\nunknown\nquit\n"))`, and a captured `PrintStream` (restoring `System.out` in `finally`): assert banner contains `Listening on 0.0.0.0:<port>`, `quit` closes `server` (`!server.isRunning()`) and counts down `stopLatch`. Also test stdin EOF (`new StringReader("")`) awaiting `stopLatch` until `stopLatch.countDown()`.

- [ ] **Step 4: Run `mvn -o -pl server test` and verify all server unit tests pass**
  Expected: `Failures: 0, Errors: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**
```bash
git add server/src/test/java/com/fileshare/server/
git commit -m "test(server): add JUnit 5 unit tests for RBAC, router, transfers, and ServerTui"
```

---

### Task 4: Client Tier 1 Unit Tests — Codecs, `ServerConnection`, `ClientState`, `TransferManager`, & `ClientTui`

**Files:**
- Create: `client/src/test/java/com/fileshare/client/net/ClientWireAndConnectionTest.java`
- Create: `client/src/test/java/com/fileshare/client/tui/ClientStateTest.java`
- Create: `client/src/test/java/com/fileshare/client/transfer/TransferManagerTest.java`
- Create: `client/src/test/java/com/fileshare/client/tui/ClientTuiTest.java`

**Interfaces:**
- Consumes `com.fileshare.client.net.*`, `ClientState`, `TransferManager`, `ClientTui`.

- [ ] **Step 1: Write `ClientWireAndConnectionTest`**
  Cover:
  - Client-side `LtvFrame`, `LtvCodec`, `JsonCodec`, `Envelope` round-trips and bounds/EOF validation.
  - `ServerConnection` against an in-JVM `ServerSocket(0)` stub: `connect`, `sendRequest` correlating `reqId` even when an unsolicited `EVENT` arrives before the `RESPONSE`, `setEventListener` invocation, `BinaryChunkInbox` routing of `0x01` frames, and `setDisconnectListener` invocation on server EOF.

- [ ] **Step 2: Write `ClientStateTest`**
  Cover:
  - `setAuthenticated` / `clear`, `setActiveGroup` resets `currentDirPath` to `"/"`, `normalizePath`, `cacheDirectory` / `cachedDirectory`, `handleDirRenamed` updates `currentDirPath` & migrates descendant cached paths, `handleDirDeleted` resets `currentDirPath` to `"/"` and evicts deleted subtree caches, `recordNotification` caps ring buffer and formats entries.

- [ ] **Step 3: Write `TransferManagerTest`**
  Against an in-JVM `ServerSocket(0)` stub + `@TempDir`:
  - `uploadFile`: multi-chunk upload + `FILE_UPLOAD_FINISH` SHA-256 match, non-existent local file error, `FILE_UPLOAD_INIT` rejection, server error mid-upload/finish.
  - `downloadFile`: fresh download, pre-seeded valid `.part` resumes from offset, stale oversized `.part` recovers on `INVALID_OFFSET` and restarts from `0`, corrupted `.part` recovers on `HASH_MISMATCH` without corrupting target file, `LOCK_CONFLICT` returns `ok() == false` with `errorCode == "LOCK_CONFLICT"`.

- [ ] **Step 4: Write `ClientTuiTest`**
  Drive `ClientTui(conn, "127.0.0.1", 0, new BufferedReader(new StringReader(...)))` capturing `System.out` (with `finally` restore): verify `help`, `events`, invalid usage messages (`connect`, `register`, `cd` without active group), and clean `quit`.

- [ ] **Step 5: Run `mvn -o test` across both `server` and `client`**
  Expected: All unit tests in both modules run and pass (`Failures: 0, Errors: 0`, `BUILD SUCCESS`).

- [ ] **Step 6: Commit**
```bash
git add client/src/test/java/com/fileshare/client/
git commit -m "test(client): add JUnit 5 unit tests for wire, connection, state, transfers, and TUI"
```

---

### Task 5: Python `pytest` Harness, Raw Wire Driver (`wire.py`), & Black-Box Framing Tests

**Files:**
- Create: `tests/requirements.txt`
- Create: `tests/pytest.ini`
- Create: `tests/conftest.py`
- Create: `tests/protocol/wire.py`
- Create: `tests/protocol/test_framing_raw.py`

**Interfaces:**
- Produces in `tests/conftest.py`:
  - `built_classpath` (session fixture -> `tuple[str, str]` for `(server_cp, client_cp)`)
  - `server_factory` (function fixture -> callable `start_server(storage_dir=None, chunk_delay_ms=None, idle_timeout_ms=None, watchdog_interval_ms=None) -> ServerHandle(host, port, storage_dir, process, stop)`)
- Produces in `tests/protocol/wire.py`:
  - `RawFrame(declared_length: int, frame_type: int, raw_payload: bytes, raw_bytes: bytes)`
  - `BinaryChunk(transfer_id: uuid.UUID, offset: int, chunk_len: int, data: bytes)`
  - `pack_frame(frame_type: int, payload: bytes, length_override: int | None = None) -> bytes`
  - `pack_json_frame(obj_or_bytes: dict | str | bytes, length_override: int | None = None, type_override: int = 0x00) -> bytes`
  - `pack_binary_chunk(transfer_id: uuid.UUID, offset: int, data: bytes, chunk_len_override: int | None = None, length_override: int | None = None) -> bytes`
  - `RawWireClient` (`connect`, `close`, `send_raw`, `send_fragmented`, `send_concatenated`, `recv_raw_frame`, `parse_json_envelope`, `parse_binary_chunk`, `request`, `expect_eof`)

- [ ] **Step 1: Set up `tests/requirements.txt` and `tests/pytest.ini`**
  - `tests/requirements.txt`: `pytest>=8.0`
  - `tests/pytest.ini`: configure `testpaths = protocol e2e` and markers `protocol: black-box raw-byte wire protocol tests`, `e2e: end-to-end TUI/process functional tests`.
  - Install into a local virtualenv (`python3 -m venv tests/.venv && tests/.venv/bin/pip install -r tests/requirements.txt`).

- [ ] **Step 2: Implement `tests/conftest.py` and `tests/protocol/wire.py`**
  - `built_classpath` resolves `server/target/classes`, `client/target/classes`, and Jackson `2.18.2` JARs from `~/.m2/repository` (running `mvn -o compile -q` if classes are missing).
  - `server_factory` spawns `ServerMain --port 0 --storage <tmp_path>` (+ optional `--download-chunk-delay-ms`, `--upload-idle-timeout-ms`, `--upload-watchdog-interval-ms`), waits for regex `Listening on 0\.0\.0\.0:(\d+)`, guarantees process termination in `finally`, and dumps stdout/stderr on failure.
  - `wire.py` implements exact big-endian `struct` encoding/decoding (`>IB`, `>qI`) and raw socket helpers.

- [ ] **Step 3: Write `tests/protocol/test_framing_raw.py` (marked `@pytest.mark.protocol`)**
  Cover:
  - `HEARTBEAT_PING` raw wire byte check: verify exact 4B BE length prefix `N == 1 + len(raw_payload)`, `frame_type == 0x00`, JSON keys `v == 1`, `kind == "REQUEST"/"RESPONSE"`, `ok == True`, `payload.pong == True`.
  - 1-byte fragmentation (`send_fragmented(..., [1] * len(frame))`) across length header, type byte, and JSON payload.
  - Concatenated frames (`send_concatenated` with 3 `HEARTBEAT_PING` frames in a single `sendall`).
  - Server disconnect on malformed outer frames & invalid envelopes (`expect_eof` handles both FIN and RST): `N = 0`, `N = 1_048_577`, `N = 0xFFFFFFFF`, `type = 0x02` and `0x7F`, truncated 2-byte header + `SHUT_WR`, truncated payload + `SHUT_WR`, invalid UTF-8 `b"\xff\xfe"` in `0x00`, broken JSON `b"{bad"`, unknown property `{"v":1,"kind":"REQUEST","reqId":"r1","cmd":"HEARTBEAT_PING","extra":1}`, `v = 2`, `kind = "RESPONSE"` sent by client. Verify a parallel healthy socket stays unaffected.
  - Valid `REQUEST` with unknown `cmd` (`"NOOP_TEST"`) returns `RESPONSE` (`ok=False, error.code="UNKNOWN_COMMAND"`) and keeps socket open.
  - Unexpected `0x01` frame with valid 28B subheader + 4B data returns `BAD_REQUEST` while unauthenticated and keeps socket open; malformed `0x01` layouts (`payload < 29B`, `chunkLen = 0`, `chunkLen = 32_769`, `chunkLen != len(payload) - 28`, negative `offset`) trigger server disconnect (`expect_eof`).

- [ ] **Step 4: Run `tests/.venv/bin/pytest -v tests/protocol/test_framing_raw.py`**
  Expected: All framing tests PASS against live `ServerMain`.

- [ ] **Step 5: Commit**
```bash
git add tests/requirements.txt tests/pytest.ini tests/conftest.py tests/protocol/wire.py tests/protocol/test_framing_raw.py
git commit -m "test(protocol): add pytest server harness, raw wire driver, and framing tests"
```

---

### Task 6: Python Tier 2 Black-Box Auth FSM & Groups/RBAC/Events Tests

**Files:**
- Create: `tests/protocol/test_auth_fsm_raw.py`
- Create: `tests/protocol/test_groups_rbac_raw.py`

**Interfaces:**
- Consumes `server_factory` (`tests/conftest.py`) and `RawWireClient` (`tests/protocol/wire.py`).

- [ ] **Step 1: Write `tests/protocol/test_auth_fsm_raw.py` (marked `@pytest.mark.protocol`)**
  Cover:
  - Happy path `AUTH_REGISTER` + `AUTH_LOGIN` + `AUTH_LOGOUT` + re-login as second user, verifying exact envelope fields (`reqId`, `cmd`, `ok`, `error` omitted on success, `payload` omitted on error).
  - Case-insensitive duplicate registration (`USERNAME_TAKEN`).
  - Bad password (`INVALID_CREDENTIALS`) keeps socket in `CONNECTED` state so subsequent valid login succeeds.
  - State-machine guards: `GROUP_LIST` / `DIR_LIST` / `AUTH_LOGOUT` before login -> `UNAUTHENTICATED`; `AUTH_REGISTER` / `AUTH_LOGIN` while logged in -> `ALREADY_AUTHENTICATED`.

- [ ] **Step 2: Write `tests/protocol/test_groups_rbac_raw.py` (marked `@pytest.mark.protocol`)**
  Cover:
  - `GROUP_CREATE`, `GROUP_LIST` (`ALL` vs `MY_GROUPS`), `GROUP_JOIN_REQ`, `GROUP_JOIN_LIST`, `GROUP_JOIN_REVIEW` (`ACCEPT` / `REJECT`), `GROUP_MEMBERS`, `GROUP_LEAVE`.
  - Full 4-tier RBAC matrix across Guest (`UNAUTHENTICATED`), Non-member (`FORBIDDEN_NOT_MEMBER`), Regular Member (`FORBIDDEN_NOT_ADMIN` on review/rename/delete), Admin.
  - Real-time unsolicited `0x00` `kind == "EVENT"` raw frames on secondary connected sockets: `JOIN_REQUESTED` pushed to admin, `JOIN_ACCEPTED` and `JOIN_REJECTED` pushed to requester; verify `reqId` and `cmd` keys are absent from `EVENT` JSON bytes.

- [ ] **Step 3: Run `tests/.venv/bin/pytest -v tests/protocol/test_auth_fsm_raw.py tests/protocol/test_groups_rbac_raw.py`**
  Expected: All tests PASS.

- [ ] **Step 4: Commit**
```bash
git add tests/protocol/test_auth_fsm_raw.py tests/protocol/test_groups_rbac_raw.py
git commit -m "test(protocol): add black-box auth FSM and groups/RBAC/events wire tests"
```

---

### Task 7: Python Tier 2 Black-Box Directory, Binary Transfer (`0x01`), & `LOCK_CONFLICT` Tests

**Files:**
- Create: `tests/protocol/test_files_transfers_raw.py`

**Interfaces:**
- Consumes `server_factory(..., chunk_delay_ms=...)` and `RawWireClient` (`pack_binary_chunk`, `parse_binary_chunk`, `send_fragmented`, `send_concatenated`).

- [ ] **Step 1: Write `tests/protocol/test_files_transfers_raw.py` (marked `@pytest.mark.protocol`)**
  Cover:
  - `DIR_CREATE` (root & nested), `DIR_LIST`, `FILE_INFO`, path traversal probes (`../etc/passwd`, `/a/\x00b`, empty segments) -> `INVALID_PATH`.
  - Raw `0x01` upload wire protocol: `FILE_UPLOAD_INIT` (`chunkSize == 32768`, `nextOffset == 0`), sending multi-chunk (>64KB) and `0`-byte uploads via raw `0x01` frames (including 1-byte fragmented `0x01` and concatenated `INIT + chunks + FINISH`), verifying `GROUP_FILE_ADDED` event frame and exact bytes/SHA-256 on subsequent download.
  - Upload error paths on raw wire: unexpected `0x01` while authenticated with no active upload -> `INVALID_TRANSFER`; duplicate target -> `ALREADY_EXISTS`; second `FILE_UPLOAD_INIT` on same socket -> `TRANSFER_IN_PROGRESS`; gap `offset` -> `INVALID_OFFSET`; `SIZE_MISMATCH`; `HASH_MISMATCH`; `FILE_UPLOAD_ABORT`.
  - Raw `0x01` download wire protocol: `FILE_DOWNLOAD_INIT` (`offset=0`, mid-file `offset=35000`, `offset=fileSize` -> 0 chunks, `0`-byte file -> 0 chunks, `offset > fileSize` -> `INVALID_OFFSET`, `offset = -1` -> `INVALID_OFFSET`), verifying every received `0x01` frame's exact `16B` UUID bytes, ascending `offset`, `1 <= chunkLen <= 32768`, and reassembled payload SHA-256.
  - Admin rename/delete (`FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE` with `recursive: false` vs `true`) + broadcast `GROUP_*` event frames.
  - Deterministic `LOCK_CONFLICT` using `server_factory(chunk_delay_ms=80)`: Socket A initiates download of a ~160KB file (`ReadLock` held across chunk stream) while Socket B sends `DIR_DELETE` (and `FILE_RENAME`) -> Socket B receives `LOCK_CONFLICT`; after Socket A drains all `0x01` chunks, Socket B retries and succeeds. Also verify concurrent parallel downloads succeed under shared `ReadLock`.

- [ ] **Step 2: Run `tests/.venv/bin/pytest -v tests/protocol/test_files_transfers_raw.py`**
  Expected: All tests PASS.

- [ ] **Step 3: Commit**
```bash
git add tests/protocol/test_files_transfers_raw.py
git commit -m "test(protocol): add black-box directory, 0x01 transfer, and LOCK_CONFLICT wire tests"
```

---

### Task 8: Python Tier 2 Black-Box Disconnect Cleanup, Restart Persistence, & Fast Watchdog Tests

**Files:**
- Create: `tests/protocol/test_recovery_raw.py`

**Interfaces:**
- Consumes `server_factory(..., idle_timeout_ms=..., watchdog_interval_ms=...)` and `RawWireClient`.

- [ ] **Step 1: Write `tests/protocol/test_recovery_raw.py` (marked `@pytest.mark.protocol`)**
  Cover:
  - Mid-upload abrupt socket close (`sock.close()` after sending partial `0x01` chunks): verify `.tmp` staging file is removed and `DIR_LIST` shows no ghost file.
  - Fast watchdog expiration: spawn server with `idle_timeout_ms=200, watchdog_interval_ms=50`, send `FILE_UPLOAD_INIT` + partial `0x01` chunk, wait until watchdog removes `.tmp` (polling filesystem under 2s deadline), then send `FILE_UPLOAD_FINISH` -> verify `INVALID_TRANSFER` and zero `.tmp`/ghost files.
  - Restart durability & startup reconciliation: register users, create group/dirs, upload file, plant orphaned `.tmp` staging file and `db.tmp` inside `<storage>`, stop server, start new `ServerMain` on same `--storage` (new `--port 0`), verify orphaned temp files were purged, accounts/groups/files remain intact, and file downloads match SHA-256.

- [ ] **Step 2: Run `tests/.venv/bin/pytest -v tests/protocol/test_recovery_raw.py`**
  Expected: All recovery tests PASS quickly (<5s).

- [ ] **Step 3: Commit**
```bash
git add tests/protocol/test_recovery_raw.py
git commit -m "test(protocol): add black-box disconnect cleanup, restart persistence, and watchdog tests"
```

---

### Task 9: Python Tier 3 `ClientTuiDriver` & E2E Functional Test Suite

**Files:**
- Create: `tests/e2e/tui_driver.py`
- Create: `tests/e2e/test_e2e_auth_and_groups.py`
- Create: `tests/e2e/test_e2e_files_and_resume.py`
- Create: `tests/e2e/test_e2e_admin_and_live_feed.py`
- Create: `tests/e2e/test_e2e_restart_persistence.py`

**Interfaces:**
- Consumes `server_factory` and `built_classpath` from `tests/conftest.py`.
- Produces `ClientTuiDriver` in `tests/e2e/tui_driver.py`:
  - `start()`, `wait_for_prompt(timeout: float = 5.0) -> str`, `send_command(cmd: str, timeout: float = 5.0) -> str`, `wait_for_output(pattern: str, timeout: float = 5.0) -> str`, `quit(timeout: float = 5.0) -> int`, `close()`.

- [ ] **Step 1: Implement `tests/e2e/tui_driver.py`**
  Spawns `java -cp <client_cp> com.fileshare.client.ClientMain --host 127.0.0.1 --port <port>` inside an isolated `cwd=work_dir` using `subprocess.Popen` with UTF-8 pipes and a background reader thread accumulating all stdout chunks into a condition-variable-guarded buffer so `wait_for_prompt()` detects `client> ` prompts reliably without losing interleaved `[EVENT ...]` lines.

- [ ] **Step 2: Write `tests/e2e/test_e2e_auth_and_groups.py` (marked `@pytest.mark.e2e`)**
  Drives two `ClientTuiDriver` instances (`alice`, `bob`) through: `connect`, `register`, wrong-password `login` failure, valid `login`, `ping`, `logout`, re-login, `gcreate`, `groups`, `gjoin`, `gpending`, `greview ... REJECT` / `ACCEPT`, live `[EVENT] JOIN_ACCEPTED` / `JOIN_REJECTED`, `gmembers`, `gleave`, and `quit`.

- [ ] **Step 3: Write `tests/e2e/test_e2e_files_and_resume.py` (marked `@pytest.mark.e2e`)**
  Drives `ClientTuiDriver` through: `use`, `mkdir` (nested), `cd`, `ls`, `info`, `upload` (`0B`, `77_777B`, `100KB` files from Alice's `work_dir`), `download` to Bob's `work_dir` verifying byte-for-byte equality, and `.part` download resume scenarios (valid pre-seeded `.part`, stale oversized `.part` recovery, corrupted `.part` `HASH_MISMATCH` self-healing).

- [ ] **Step 4: Write `tests/e2e/test_e2e_admin_and_live_feed.py` (marked `@pytest.mark.e2e`)**
  Verifies non-admin member receives permission errors on `frename`/`drename`/`fdelete`/`ddelete`, admin performs each cleanly, and Bob sitting idle at `client> ` inside `/docs` receives async notifications on Alice's upload/rename/delete, automatically updating Bob's `[State: ... dir=/archive]` -> `dir=/`, refreshing `ls` cache, and displaying history on `events`.

- [ ] **Step 5: Write `tests/e2e/test_e2e_restart_persistence.py` (marked `@pytest.mark.e2e`)**
  Drives `ClientTuiDriver` to register, create group/dir, and upload a file; stops `ServerMain`; starts a fresh `ServerMain` on the same `--storage` directory; connects a new `ClientTuiDriver`, logs in, downloads the file, and verifies exact file bytes.

- [ ] **Step 6: Run `tests/.venv/bin/pytest -v tests/e2e/`**
  Expected: All E2E tests PASS.

- [ ] **Step 7: Commit**
```bash
git add tests/e2e/
git commit -m "test(e2e): add ClientTuiDriver and end-to-end functional test suite"
```

---

### Task 10: Parity Audit, Legacy Runner Retirement, & Full Verification

**Files:**
- Delete (after parity check): `server/src/test/java/com/fileshare/server/Slice0VerificationRunner.java` through `Slice7VerificationRunner.java`
- Delete (after parity check): `client/src/test/java/com/fileshare/client/ClientDownloadResumeRunner.java`, `client/src/test/java/com/fileshare/client/ClientLiveEventFeedRunner.java`

- [ ] **Step 1: Cross-check parity against every check in the 10 legacy runners**
  Verify each check in `Slice0`–`Slice7VerificationRunner`, `ClientDownloadResumeRunner`, and `ClientLiveEventFeedRunner` is explicitly covered in Tiers 1–3; add any missing case before deleting legacy files.

- [ ] **Step 2: Remove the 10 legacy manual `main()` runners**
  Delete those 10 files so `server/src/test` and `client/src/test` contain only JUnit 5 `*Test.java` suites.

- [ ] **Step 3: Run the complete verification flow from clean build**
```bash
mvn -o clean test
tests/.venv/bin/pytest -v
git status
```
  Expected: `mvn -o clean test` builds and passes all server & client unit tests (`0` failures/errors); `pytest -v` passes all `protocol` and `e2e` tests; `server/storage/` shows zero test artifacts in `git status`.

- [ ] **Step 4: Commit**
```bash
git add -A server/src/test client/src/test
git commit -m "chore(test): retire legacy manual verification runners after JUnit/pytest parity"
```

---

## Self-Review Summary

- **Spec coverage:** Every requirement in [2026-12-05-test-architecture-design.md](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/superpowers/specs/2026-12-05-test-architecture-design.md) maps directly to Tasks 1–10 (JUnit 5 + Surefire in Task 1, server unit tests in Tasks 2–3, client unit tests in Task 4, raw-byte protocol suite + `ServerMain` timing flags in Tasks 1 & 5–8, E2E TUI process suite in Task 9, legacy runner retirement in Task 10).
- **Type & interface consistency:** `ServerMain` flag names (`--download-chunk-delay-ms`, `--upload-idle-timeout-ms`, `--upload-watchdog-interval-ms`), `conftest.py` (`server_factory`), `wire.py` (`RawWireClient`, `pack_frame`, `pack_binary_chunk`, `parse_binary_chunk`), and `tui_driver.py` (`ClientTuiDriver`) match across all tasks.
- **Review Focus coverage:** All 5 failure modes in Review Focus map to concrete tests in Tasks 1, 2, 4, 5, 8, and 9.
