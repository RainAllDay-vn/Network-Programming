# Slice 1 Implementation Plan: Identity, Authentication & Connection Lifecycle (UC1)

**Goal**: Deliver end-to-end **UC1 (Register, Login, Logout)** over the Slice 0 TCP + LTV + Jackson foundation, staying faithful to **Slides 3, 5, 9, and 12** of [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex) and [master-plan.md](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/plans/master-plan.md).

**Scope**:
- **Commands**: `AUTH_REGISTER`, `AUTH_LOGIN`, `AUTH_LOGOUT` (plus `HEARTBEAT_PING` in any connected state)
- **Server Persistence**: Atomic CSV-backed `UserStore` (`<storageDir>/db/users.csv`) with a pure-Java RFC-4180 `CsvCodec` and salted SHA-256 password hashing (`SecureRandom` + `MessageDigest`)
- **Server State & Session Binding**: `CONNECTED` $\leftrightarrow$ `AUTHENTICATED` transitions, `userId`/`username` binding on `ClientSession`, lookup by `userId` in `SessionRegistry`
- **Client & Server TUI**: Auth prompts/commands on Client TUI, user info in Client status bar and Server `sessions` table, full TX/RX wire tracing
- **Verification**: Pure-Java UC1 + state-machine integration test suite + 2-terminal live verification

---

## Step-by-Step Implementation Plan

### Step 1: Implement Password Hashing, CSV Codec & CSV-Backed `UserStore` (Server)
Create `com.fileshare.server.storage` components using pure JDK `java.security.*` + `java.nio.file.*`:
1. **`CsvCodec.java`**:
   - Pure-Java RFC-4180 CSV line formatter and parser (handles quoted fields containing commas, quotes `""`, or newlines) so `UserStore` and future stores (`groups.csv`, `memberships.csv`, `join_requests.csv`, `files.csv`) share one helper without external CSV libraries.
2. **`PasswordHasher.java`**:
   - Generates a random 16-byte salt using `java.security.SecureRandom`.
   - Computes `SHA-256(salt || utf8(password))` via `MessageDigest.getInstance("SHA-256")`.
   - Verifies candidate passwords using constant-time `MessageDigest.isEqual(...)`.
3. **`UserRecord.java`**:
   - Fields: `userId` (`long`), `username` (`String`), `fullName` (`String`), `saltHex` (`String`), `passwordHashHex` (`String`), `createdAt` (`long`).
4. **`UserStore.java`** (atomic CSV-backed persistence in `<storageDir>/db/users.csv` with header `userId,username,fullName,saltHex,passwordHashHex,createdAt`):
   - On startup, creates `<storageDir>/db/` if missing and loads existing `users.csv` into synchronized in-memory maps (`byId`, `byNormalizedUsername`) plus `nextUserId`.
   - `register(username, rawPassword, fullName)`:
     - Validates username (`3..32` chars, `[a-zA-Z0-9_.-]+`), non-blank `fullName`, non-empty `password` (`>= 4` chars).
     - Atomically checks uniqueness (case-insensitive username check), hashes password with new random salt, assigns `userId`, writes header + rows to `users.csv.tmp`, and commits with `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` (falling back to `REPLACE_EXISTING` only if filesystem lacks `ATOMIC_MOVE`).
   - `authenticate(username, rawPassword)`:
     - Looks up user and verifies salted SHA-256 hash; returns `Optional<UserRecord>`.
   - `findById(long userId)` for session/group lookups in later slices.

---

### Step 2: Upgrade `ClientSession` & `SessionRegistry` for User Binding
Update `com.fileshare.server.net`:
1. **`ClientSession.java`**:
   - Add session identity fields (`volatile Long userId`, `volatile String username`, `volatile String fullName`).
   - `bindUser(long userId, String username, String fullName)`: sets user fields and transitions `state = ConnectionState.AUTHENTICATED`.
   - `clearUser()`: clears user fields and transitions `state = ConnectionState.CONNECTED` (if not disconnected).
   - Update `peerLabel()` to include `user=<username>` when authenticated (e.g., `conn#1 /127.0.0.1:54321 user=alice`) so Server TX/RX wire logs identify the active user.
   - Ensure `closeWithReason(...)` clears user binding on disconnect/EOF.
2. **`SessionRegistry.java`**:
   - Add `findByUserId(long userId)` returning active sessions for a given user (prepares for Slice 2 push events like `JOIN_REQUESTED` / `JOIN_ACCEPTED`).

---

### Step 3: Implement Auth Command Handlers & RBAC State Guards (`RequestRouter`)
Update `com.fileshare.server.pipeline` and `ServerMain`:
1. **`RbacGuard.java`** (initial auth-lifecycle gate, extensible for groups in Slice 2+):
   - Enforces **Slide 3 & Slide 12** rules:
     - `AUTH_REGISTER`, `AUTH_LOGIN`: allowed **only** when `session.state() == ConnectionState.CONNECTED` (unauthenticated). If already `AUTHENTICATED`, return `ALREADY_AUTHENTICATED`.
     - `AUTH_LOGOUT`: allowed **only** when `session.state() == ConnectionState.AUTHENTICATED`. If unauthenticated, return `UNAUTHENTICATED`.
     - `HEARTBEAT_PING`: allowed in both `CONNECTED` and `AUTHENTICATED` (`Any connected`).
2. **`RequestRouter.java`**:
   - Wire `UserStore` into `RequestRouter`.
   - **`AUTH_REGISTER`**:
     - Reads `username`, `password`, `fullName` from `payload`.
     - Missing/invalid inputs $\to$ `BAD_REQUEST`.
     - Duplicate username $\to$ `USERNAME_TAKEN`.
     - Success $\to$ `RESPONSE ok=true` with `{"userId": ..., "username": ..., "fullName": ...}` (connection stays `CONNECTED` until `AUTH_LOGIN`, matching Slide 9 & Slide 12).
   - **`AUTH_LOGIN`**:
     - Reads `username`, `password` from `payload`.
     - Missing/blank inputs $\to$ `BAD_REQUEST`.
     - Invalid credentials $\to$ `INVALID_CREDENTIALS` (connection stays `CONNECTED`, per Slide 12).
     - Success $\to$ calls `session.bindUser(...)` (`AUTHENTICATED`), returns `RESPONSE ok=true` with `{"userId": ..., "username": ..., "fullName": ...}`.
   - **`AUTH_LOGOUT`**:
     - Calls `session.clearUser()` (`CONNECTED`), returns `RESPONSE ok=true` with `{"loggedOut": true}`.
3. **`ServerMain.java`**:
   - Add optional `--storage <path>` CLI argument (default `server/storage`).
   - Instantiate `UserStore` at startup and pass into `RequestRouter`.

---

### Step 4: Update `ServerTui` & `ClientTui` for Authentication Flows
1. **`ServerTui.java`**:
   - Expand `sessions` table to show `CONN_ID`, `REMOTE_ADDR`, `STATE`, `USER`, `CONNECTED` (showing `guest` when unauthenticated or `alice (id=1)` when authenticated).
   - Display storage path in startup banner.
2. **`ClientState` / `ClientTui.java`**:
   - Track local session info (`Long userId`, `String username`, `String fullName`), resetting it automatically inside `disconnectListener` and on `AUTH_LOGOUT` / `disconnect`.
   - Update `ServerConnection.setAuthenticated(true/false)` upon `AUTH_LOGIN` success and `AUTH_LOGOUT` success.
   - Update status bar before each prompt:
     - `[State: DISCONNECTED]`
     - `[State: CONNECTED 127.0.0.1:9090 | guest]`
     - `[State: AUTHENTICATED 127.0.0.1:9090 | user=alice (id=1)]`
   - Add interactive menu options & inline commands:
     - `register [username] [password] [fullName]` (prompts if omitted)
     - `login [username] [password]` (prompts if omitted)
     - `logout`
   - Keep `connect`, `ping`, `unknown`, `disconnect`, `help`, `quit` working cleanly, with mandatory TX/RX wire traces printed on both sides.

---

### Step 5: Verify Slice 1 End-to-End & State Machine Edge Cases
1. **Compile**: Run `mvn -o clean test-compile`.
2. **Add `Slice1VerificationRunner.java`** (`server/src/test/java/com/fileshare/server/Slice1VerificationRunner.java`) using a temp directory for `<storageDir>`:
   - **Test 1 — Register & Login happy path**: Register `alice`, verify `userId > 0`, login `alice`, verify `state == AUTHENTICATED` and `session.userId() == 1`.
   - **Test 2 — Duplicate username**: Second `AUTH_REGISTER` for `alice` (and `ALICE`) returns `ok: false`, `error.code == "USERNAME_TAKEN"`.
   - **Test 3 — Invalid login keeps connection unauthenticated**: Wrong password returns `INVALID_CREDENTIALS`, and `HEARTBEAT_PING` still works while a subsequent valid `AUTH_LOGIN` succeeds on the same socket.
   - **Test 4 — State-machine RBAC guards**:
     - `AUTH_LOGOUT` before login $\to$ `UNAUTHENTICATED`.
     - `AUTH_LOGIN` or `AUTH_REGISTER` while already `AUTHENTICATED` $\to$ `ALREADY_AUTHENTICATED`.
   - **Test 5 — Logout & re-login**: `AUTH_LOGOUT` returns `ok: true`, clears session (`CONNECTED`), allows logging in as `bob` on the same connection.
   - **Test 6 — Persistence across server restart**: Stop `TcpServer` + recreate `UserStore` from the same `<storageDir>`, start a new `TcpServer`, and verify `alice` can log in immediately from persisted `users.csv`.
3. **Interactive Two-Process Demo**:
   - Run `ServerMain --port 19091 --storage <tmp>` and `ClientMain` executing `connect` $\to$ `register` $\to$ `login` $\to$ `ping` $\to$ `logout` $\to$ `disconnect` $\to$ `quit`, plus Server `sessions` before/after login, confirming all TX/RX traces and clean exit (`0`).

---

## Deliverable Checklist for Slice 1
- [x] `CsvCodec`, `PasswordHasher`, `UserRecord`, `UserStore` with atomic `users.csv` persistence
- [x] `ClientSession` user binding (`CONNECTED` $\leftrightarrow$ `AUTHENTICATED`) and `SessionRegistry.findByUserId`
- [x] `RbacGuard` + `RequestRouter` handling `AUTH_REGISTER`, `AUTH_LOGIN`, `AUTH_LOGOUT`
- [x] `ServerTui` session table showing bound user identity
- [x] `ClientTui` interactive `register`, `login`, `logout` flows and updated status bar
- [x] Passing `Slice0VerificationRunner`, `Slice1VerificationRunner`, and 2-process TUI verification
