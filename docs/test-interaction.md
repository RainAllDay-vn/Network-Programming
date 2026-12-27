# Unified Demo & Interaction Test Script — Group File Sharing System (D1–D10, 30 pts)

This document covers **how to test all functionality end-to-end with real input**, strictly aligned to the 18 verbatim README requirements (30 points). Environment preparation (build, temp dirs, demo files, server/client launch) and final teardown are defined once in **[docs/test-setup.md](test-setup.md)** — this file contains no setup or teardown commands.

## Standing Assumptions

- The server is already running and reachable at `<SERVER_IP>:9090` (storage root `<DEMO_TMP_A>/server-storage`, so `logs [n]` / `db/audit.csv` are available on the server TUI), and one client TUI per actor (started with `--no-color`) is open at the prompt in `DISCONNECTED` state. See [docs/test-setup.md](test-setup.md).
- Actors: `A` = alice (T1, group admin), `B` = bob (T2), `C` = carol (T3), `D` = dave (T4), `S` = server operator terminal A0. Ids (alice=1 … dave=4, group `cs310-project`=1, conn#1–#4 = T1–T4) assume the guide's connect/registration/gcreate order on a fresh storage.
- Execute the D1.1 `connect` and D2.1 `register` steps **strictly sequentially** (one terminal at a time, in T1→T4 order) so the ids above match: connections become `conn#1–#4` and registrations become `userId 1–4` in the expected order.
- Client TUIs silently issue background `GROUP_LIST`/`DIR_LIST` cache-refresh requests when a push notification arrives; these are legitimate (≈18 extra `db/audit.csv` rows over the session) but are not enumerated step-by-step — expect them interleaved in `logs` output.
- Passwords: `alicepass`, `bobpass`, `carolpass`, `davepass` (D2.4 changes bob's only temporarily and reverts it, so every later stage uses these exact values).
- Client log: the client writes no log file; its only log output is the mandatory wire traces on the same console — `[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=<n> type=0x00 json={"kind":"REQUEST","reqId":"r<k>","cmd":"<CMD>","payload":{…}}` and the mirrored `[RX <-]` line (`"kind":"RESPONSE"` or `"kind":"EVENT"`), binary frames `… type=0x01 uuid=<TRANSFER_ID> offset=<n> chunkLen=32768 headHex=<32 hex chars>`, and `[HH:mm:ss.SSS] [WIRE CLOSE] [server <SERVER_IP>:9090] reason=<reason>`. Tables cite these as `TX+RX <CMD>`, `0x01 ×<k>`, `RX EVENT <NAME>`; `none` = local-only message, no wire traffic.
- Server log: live console (A0) prints the same frame format with peer `[conn#<n> /<MACHINE_B_IP>:<port>]` (gains ` user=<name>` after login) plus `[WIRE CLOSE] [conn#<n> …] reason=client EOF|server shutdown|…`. Audit rows (view with `logs [n]`, persisted in `<DEMO_TMP_A>/server-storage/db/audit.csv`; one row per request, `HELLO`/`HEARTBEAT_PING` skipped) are cited as `ACTION / target / group=<g> / OUTCOME[ / CODE]` with actor `<user> (#<id>)` (`#0` before login or on failed login); `OUTCOME` = `OK`, `DENIED` (`HANDSHAKE_REQUIRED`, `UNAUTHENTICATED`, `FORBIDDEN_NOT_MEMBER`, `FORBIDDEN_NOT_ADMIN`, `UNKNOWN_COMMAND`), otherwise `ERROR`. `—` in the Server Log column = no new audit row (event delivery only).

---

## Unified Rubric & Demo Flow Table

| Stage | Demo Focus | README requirement(s) covered (points) | Points |
|---|---|---|---|
| D1 | Server I/O & Protocol Handshake | *Implement socket input/output mechanisms on the server* (2) | **2 pts** |
| D2 | Accounts, Auth & Sessions | *Account registration and management* (2) + *Login and session management* (2) | **4 pts** |
| D3 | Create & List Sharing Group | *Create a sharing group* (1) + *List group names* (1) | **2 pts** |
| D4 | Folders, Uploads, Browse & Download | *List folder contents* (2) + *Upload/Download files* (2) | **4 pts** |
| D5 | Membership: Join Requests, Invites & Roster | *Request to join a group and approval* (2) + *Invite members to join a group and approval* (2) + *List group members* (1) | **5 pts** |
| D6 | Access Control (RBAC) | *Access control* (2) | **2 pts** |
| D7 | Streaming & Large File Transfers | *Handle data streaming processing* (1) + *Handle large file sizes* (2) | **3 pts** |
| D8 | File & Folder Operations | *File operations (rename, delete, copy, move)* (2) + *Folder operations (create, rename, delete, copy, move)* (3) | **5 pts** |
| D9 | Remove & Leave Group | *Remove members from a group* (1) + *Leave a group* (1) | **2 pts** |
| D10 | Activity Logging & Ops Persistence | *Log activity* (1) | **1 pt** |
| — | **Total** | **18/18 README requirements** | **30/30 pts** |

Execute the stages **strictly in order D1 → D10** on a fresh server; every precondition is established by an earlier step (forward-valid only).

---

## D1. Server I/O & Protocol Handshake (2 pts)

> README requirement: *Implement socket input/output mechanisms on the server* (2 pts) — demonstrated by the framed Type 0x00/0x01 socket I/O (wire traces) of the HELLO handshake and guarded requests.

### D1.1 Connect & HELLO handshake, unauthenticated guard, framed socket I/O

**Requirement(s):** *Implement socket input/output mechanisms on the server* (2 pts)

**Assumes:** server running; all four client TUIs open in `DISCONNECTED` state.

#### 1. Testing Steps
1. `A: ping`
2. `A: connect <SERVER_IP> 9090`
3. `A: groups`
4. `B, C, D: connect <SERVER_IP> 9090` (one connect per TUI, in that order)

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] Not connected. Run '1' or 'connect' first.` | none | none |
| 2 | `[CLIENT] Connected to <SERVER_IP>:9090 (v2 negotiated, maxUploadBytes=104857600)` then `[State: NEGOTIATED <SERVER_IP>:9090 \| guest]` | `[HH:mm:ss.SSS] [TX ->] [server <SERVER_IP>:9090] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO","payload":{"protocolVersion":2}}` + `[RX <-] … len=138 type=0x00 json={"kind":"RESPONSE","reqId":"r1","payload":{"protocolVersion":2,"maxFrameBytes":1048576,"maxChunkBytes":32768,"maxUploadBytes":104857600}}` | `[RX <-] [conn#<n> /<MACHINE_B_IP>:<port>] len=78 type=0x00 json={"kind":"REQUEST","reqId":"r1","cmd":"HELLO",…}` + mirrored `[TX ->]` RESPONSE; no audit row (`HELLO` skipped) |
| 3 | `[CLIENT] GROUP_LIST ERROR (<t> ms) code=UNAUTHENTICATED message=Authentication required before calling GROUP_LIST.` | TX+RX `GROUP_LIST` | audit `GROUP_LIST / — / group=0 / DENIED / UNAUTHENTICATED` (actor `#0`) |
| 4 | per T2/T3/T4 terminal: same as step 2 (`Connected to <SERVER_IP>:9090 (v2 negotiated, …)` + `[State: NEGOTIATED … \| guest]`) | TX+RX `HELLO` ×3 | mirrored `RX <-`/`TX ->` HELLO traces on new `conn#2` (B), `conn#3` (C), `conn#4` (D); no audit row (`HELLO` skipped) |

---

## D2. Accounts, Auth & Sessions (4 pts)

> README requirements: *Account registration and management* (2 pts) + *Login and session management* (2 pts)

### D2.1 Register accounts + duplicate check

**Requirement(s):** *Account registration and management* (2 pts)

**Assumes:** all four clients connected & negotiated (D1.1); no account registered yet.

#### 1. Testing Steps
1. `A: register alice alicepass Alice Nguyen`
2. `B: register bob bobpass Bob Tran` ; `C: register carol carolpass Carol Pham` ; `D: register dave davepass Dave Le`
3. `A: register alice otherpass Alice Again`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] AUTH_REGISTER OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}` + `[CLIENT] Account created. Use 'login' to sign in.` | TX+RX `AUTH_REGISTER` | audit `AUTH_REGISTER / alice / group=0 / OK` (actor `alice (#0)`) |
| 2 | same shape per user: `payload={"userId":2,…,"fullName":"Bob Tran"}` / `userId:3` Carol Pham / `userId:4` Dave Le | TX+RX `AUTH_REGISTER` ×3 | audit `AUTH_REGISTER / <username> / group=0 / OK` ×3 |
| 3 | `[CLIENT] AUTH_REGISTER ERROR (<t> ms) code=USERNAME_TAKEN message=Username already taken: alice` (no "Account created" line) | TX+RX `AUTH_REGISTER` | audit `AUTH_REGISTER / alice / group=0 / ERROR / USERNAME_TAKEN` (actor `alice (#0)`) |

### D2.2 Login, wrong-password denial & session state

**Requirement(s):** *Login and session management* (2 pts)

**Assumes:** accounts from D2.1 exist; clients connected, not logged in.

#### 1. Testing Steps
1. `A: login alice wrongpass`
2. `A: login alice alicepass`
3. `B: login bob bobpass` ; `C: login carol carolpass` ; `D: login dave davepass`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] AUTH_LOGIN ERROR (<t> ms) code=INVALID_CREDENTIALS message=Invalid username or password.` (state stays `\| guest`) | TX+RX `AUTH_LOGIN` | audit `AUTH_LOGIN / alice / group=0 / ERROR / INVALID_CREDENTIALS` (actor `alice (#0)`) |
| 2 | `[CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}` then `[State: AUTHENTICATED <SERVER_IP>:9090 \| user=alice (id=1)]` | TX+RX `AUTH_LOGIN` + TX+RX `EVENT_SYNC` (silent replay) | audit `AUTH_LOGIN / alice / group=0 / OK` + `EVENT_SYNC / — / group=0 / OK` |
| 3 | same per user (`user=bob (id=2)` etc.) | TX+RX `AUTH_LOGIN` ×3 (+ silent `EVENT_SYNC` each) | audit `AUTH_LOGIN / <username> / group=0 / OK` ×3 |

### D2.3 Heartbeat ping

**Requirement(s):** `[0 pts — bonus / supports Login and session management]` (keep-alive over the same session)

**Assumes:** clients connected (allowed before or after login); A logged in.

#### 1. Testing Steps
1. `A: ping`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] HEARTBEAT_PING OK (<t> ms) payload={"pong":true,"timestamp":<client ms>,"serverTime":<server ms>}` | TX+RX `HEARTBEAT_PING` | wire traces only; no audit row (`HEARTBEAT_PING` skipped) |

### D2.4 Change password (bob) & revert to original

**Requirement(s):** *Account registration and management* (2 pts — account management: password change; *Login and session management* 2 pts — re-login proof)

**Assumes:** B logged in as `bob` with the original password `bobpass` (D2.2); the session survives a password change. The password is **reverted at the end of this sub-section**, so every later stage keeps using `bobpass`.

#### 1. Testing Steps
1. `B: passwd bobpass bobpass2`
2. `B: logout`
3. `B: login bob bobpass`
4. `B: login bob bobpass2`
5. `B: passwd bobpass2 bobpass`
6. `B: logout`
7. `B: login bob bobpass`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] AUTH_CHANGE_PASSWORD OK (<t> ms) payload={"changed":true}` | TX+RX `AUTH_CHANGE_PASSWORD` | audit `AUTH_CHANGE_PASSWORD / — / group=0 / OK` (actor `bob (#2)`) |
| 2 | `[CLIENT] AUTH_LOGOUT OK (<t> ms) payload={"loggedOut":true}` + `[State: NEGOTIATED <SERVER_IP>:9090 \| guest]` | TX+RX `AUTH_LOGOUT` | audit `AUTH_LOGOUT / — / group=0 / OK` |
| 3 | `[CLIENT] AUTH_LOGIN ERROR (<t> ms) code=INVALID_CREDENTIALS message=Invalid username or password.` (state stays `\| guest`) | TX+RX `AUTH_LOGIN` | audit `AUTH_LOGIN / bob / group=0 / ERROR / INVALID_CREDENTIALS` (actor `bob (#0)`) |
| 4 | `[CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":2,"username":"bob","fullName":"Bob Tran"}` + `[State: AUTHENTICATED <SERVER_IP>:9090 \| user=bob (id=2)]` | TX+RX `AUTH_LOGIN` + TX+RX `EVENT_SYNC` (silent) | audit `AUTH_LOGIN / bob / group=0 / OK` + `EVENT_SYNC / — / group=0 / OK` |
| 5 | `[CLIENT] AUTH_CHANGE_PASSWORD OK (<t> ms) payload={"changed":true}` | TX+RX `AUTH_CHANGE_PASSWORD` | audit `AUTH_CHANGE_PASSWORD / — / group=0 / OK` (actor `bob (#2)`) |
| 6 | `[CLIENT] AUTH_LOGOUT OK (<t> ms) payload={"loggedOut":true}` + `[State: NEGOTIATED <SERVER_IP>:9090 \| guest]` | TX+RX `AUTH_LOGOUT` | audit `AUTH_LOGOUT / — / group=0 / OK` |
| 7 | `[CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":2,"username":"bob","fullName":"Bob Tran"}` + `[State: AUTHENTICATED <SERVER_IP>:9090 \| user=bob (id=2)]` | TX+RX `AUTH_LOGIN` + TX+RX `EVENT_SYNC` (silent) | audit `AUTH_LOGIN / bob / group=0 / OK` + `EVENT_SYNC / — / group=0 / OK` |

### D2.5 Logout guard & re-login session check

**Requirement(s):** *Login and session management* (2 pts — logout state guard and session restoration)

**Assumes:** A logged in (D2.2); no group exists yet, so no events have been recorded (the login-time `EVENT_SYNC` round-trip stays silent).

#### 1. Testing Steps
1. `A: logout`
2. `A: groups`
3. `A: login alice alicepass`
4. `A: groups`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] AUTH_LOGOUT OK (<t> ms) payload={"loggedOut":true}` + `[State: NEGOTIATED <SERVER_IP>:9090 \| guest]` | TX+RX `AUTH_LOGOUT` | audit `AUTH_LOGOUT / — / group=0 / OK` |
| 2 | `[CLIENT] GROUP_LIST ERROR (<t> ms) code=UNAUTHENTICATED message=Authentication required before calling GROUP_LIST.` | TX+RX `GROUP_LIST` | audit `GROUP_LIST / — / group=0 / DENIED / UNAUTHENTICATED` (actor `#0`) |
| 3 | `[CLIENT] AUTH_LOGIN OK (<t> ms) payload={"userId":1,"username":"alice","fullName":"Alice Nguyen"}` + `[State: AUTHENTICATED <SERVER_IP>:9090 \| user=alice (id=1)]`; no replayed `[NOTIFICATION]` lines and no `EVENT_SYNC complete` line (0 events recorded so far — round-trip silent) | TX+RX `AUTH_LOGIN` + TX+RX `EVENT_SYNC` (silent) | audit `AUTH_LOGIN / alice / group=0 / OK` + `EVENT_SYNC / — / group=0 / OK` |
| 4 | table ` Groups (ALL): 0` + dim ` (none)` — session works again after re-login | TX+RX `GROUP_LIST` | audit `GROUP_LIST / — / group=0 / OK` |

---

## D3. Create & List Sharing Group (2 pts)

> README requirements: *Create a sharing group* (1 pt) + *List group names* (1 pt)

### D3.1 Create sharing group & list group names

**Requirement(s):** *Create a sharing group* (1 pt) + *List group names* (1 pt)

**Assumes:** A (and B for step 3) logged in (D2.2/D2.4); no group created yet.

#### 1. Testing Steps
1. `A: gcreate cs310-project Term project shared files`
2. `A: groups`
3. `B: groups`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] GROUP_CREATE OK (<t> ms) payload={"groupId":1,"groupName":"cs310-project","description":"Term project shared files","adminUserId":1,"adminUsername":"alice","role":"ADMIN"}` | TX+RX `GROUP_CREATE` | audit `GROUP_CREATE / cs310-project / group=0 / OK` |
| 2 | table ` Groups (ALL): 1` — header `ID NAME ROLE ADMIN DESCRIPTION`, row `1  cs310-project  ADMIN  alice  Term project shared files` | TX+RX `GROUP_LIST` | audit `GROUP_LIST / — / group=0 / OK` |
| 3 | same table with row `1  cs310-project  NONE  alice  Term project shared files` (not a member yet) | TX+RX `GROUP_LIST` | audit `GROUP_LIST / — / group=0 / OK` (actor `bob (#2)`) |

---

## D4. Folders, Uploads, Browse & Download (4 pts)

> README requirements: *List folder contents* (2 pts) + *Upload/Download files* (2 pts) (+ the *create* part of *Folder operations*, credited in D8.2)

### D4.1 Create folders (mkdir)

**Requirement(s):** *Folder operations (create, rename, delete, copy, move)* (3 pts — the **create** part here; rename/delete/copy/move exercised in D8.2)

**Assumes:** A logged in with group #1 existing and A as admin (D3.1); `/archive` does not exist yet.

#### 1. Testing Steps
1. `A: use 1`
2. `A: mkdir reports`
3. `A: mkdir notes`
4. `A: mkdir archive/snapshots`
5. `A: mkdir archive/snapshots --parents`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[…]}` + table ` Group #1:/ (<n> items)`; prompt state gains `\| group=#1 dir=/` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / OK` |
| 2 | `[CLIENT] DIR_CREATE OK (<t> ms) payload={"groupId":1,"path":"/reports","author":"alice","modifiedAt":<ms>}` | TX+RX `DIR_CREATE` | audit `DIR_CREATE / /reports / group=1 / OK` |
| 3 | `payload={"groupId":1,"path":"/notes",…}` | TX+RX `DIR_CREATE` | audit `DIR_CREATE / /notes / group=1 / OK` |
| 4 | `[CLIENT] DIR_CREATE ERROR (<t> ms) code=NOT_FOUND message=Parent directory not found: /archive` | TX+RX `DIR_CREATE` | audit `DIR_CREATE / /archive/snapshots / group=1 / ERROR / NOT_FOUND` |
| 5 | `payload={"groupId":1,"path":"/archive/snapshots","author":"alice","modifiedAt":<ms>}` | TX+RX `DIR_CREATE` | audit `DIR_CREATE / /archive/snapshots / group=1 / OK` |

### D4.2 Upload file & overwrite rules

**Requirement(s):** *Upload/Download files* (2 pts)

**Assumes:** A logged in with `use 1` active and `/notes` existing (D4.1); local files created on Machine B via `printf 'hello from Machine B\nline two\n' > "$DEMO_TMP_B/demo-files/hello.txt"` and `printf 'readme v1\n' > "$DEMO_TMP_B/demo-files/README.txt"`.

#### 1. Testing Steps
1. `A: upload <DEMO_TMP_B>/demo-files/hello.txt notes/hello.txt`
2. `A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt`
3. `A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt`
4. `A: upload <DEMO_TMP_B>/demo-files/README.txt notes/README.txt --overwrite`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[UPLOAD] [##########] 100% (30/30 bytes)` + `[CLIENT] UPLOAD OK (<t> ms) path=/notes/hello.txt size=30 chunks=1 overwritten=false sha256=<SHA256_HELLO>` | TX+RX `FILE_UPLOAD_INIT`, `0x01 ×1` (up), TX+RX `FILE_UPLOAD_FINISH` | A0: `[RX <-] … type=0x01 uuid=… offset=0 chunkLen=30 headHex=…`; audit `FILE_UPLOAD_INIT / /notes/hello.txt / group=1 / OK` + `FILE_UPLOAD_FINISH / <transferId> / group=0 / OK` |
| 2 | `[CLIENT] UPLOAD OK (<t> ms) path=/notes/README.txt size=10 chunks=1 overwritten=false sha256=<SHA256_README>` | same as step 1 (10 bytes) | audit `FILE_UPLOAD_INIT / /notes/README.txt / group=1 / OK` + `FILE_UPLOAD_FINISH … OK` |
| 3 | `[CLIENT] UPLOAD ERROR (<t> ms) code=ALREADY_EXISTS message=Target path already exists (overwrite not allowed): /notes/README.txt` | TX+RX `FILE_UPLOAD_INIT` (fails at init) | audit `FILE_UPLOAD_INIT / /notes/README.txt / group=1 / ERROR / ALREADY_EXISTS` |
| 4 | `[CLIENT] UPLOAD OK (<t> ms) path=/notes/README.txt size=10 chunks=1 overwritten=true sha256=<SHA256_README>` | same as step 1 | audit `FILE_UPLOAD_INIT … OK` + `FILE_UPLOAD_FINISH … OK` |

### D4.3 Enter workspace & browse folders (use, ls, cd, info)

**Requirement(s):** *List folder contents* (2 pts)

**Assumes:** A logged in with group #1 existing and A as admin (workspace re-entry); `/notes/hello.txt` (30 bytes) and `/notes/README.txt` (10 bytes, the `--overwrite` survivor) exist in group #1 (uploaded in D4.2).

#### 1. Testing Steps
1. `A: use 1`
2. `A: ls notes`
3. `A: cd notes`
4. `A: cd ..`
5. `A: info notes/hello.txt`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[…]}` + table ` Group #1:/ (<n> items)`; prompt state gains `\| group=#1 dir=/` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / OK` |
| 2 | table ` Group #1:/notes (2 items)` — header `TYPE SIZE AUTHOR MODIFIED NAME`, rows sorted dirs-first then case-insensitive by name: `[FILE] 30  alice  <ts>  hello.txt`, `[FILE] 10  alice  <ts>  README.txt` | TX+RX `DIR_LIST` | audit `DIR_LIST / /notes / group=1 / OK` |
| 3 | same table; state `dir=/notes` | TX+RX `DIR_LIST` | audit `DIR_LIST / /notes / group=1 / OK` |
| 4 | root table; state `dir=/` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / OK` |
| 5 | block ` Entry Info: /notes/hello.txt` with `Type: FILE`, `Size: 30 bytes`, `SHA-256: <SHA256_HELLO>`, `Author: alice`, `Modified: <ts>` | TX+RX `ENTRY_INFO` | audit `ENTRY_INFO / /notes/hello.txt / group=1 / OK` |

### D4.4 Download file with SHA-256 verification

**Requirement(s):** *Upload/Download files* (2 pts)

**Assumes:** A is a member of group #1; `/notes/hello.txt` exists (D4.2); `<DEMO_TMP_B>/downloads/hello_down.txt` does not exist.

#### 1. Testing Steps
1. `A: download notes/hello.txt <DEMO_TMP_B>/downloads/hello_down.txt`
2. `B: sha256sum "$DEMO_TMP_B/demo-files/hello.txt" "$DEMO_TMP_B/downloads/hello_down.txt"`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[DOWNLOAD] [##########] 100% (30/30 bytes)` + `[CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=<DEMO_TMP_B>/downloads/hello_down.txt size=30 resumedFrom=0 chunks=1 sha256=<SHA256_HELLO>` | TX+RX `FILE_DOWNLOAD_INIT`, `0x01 ×1` (down) | A0: `[TX ->] … type=0x01 uuid=… offset=0 chunkLen=30 headHex=…`; audit `FILE_DOWNLOAD_INIT / /notes/hello.txt / group=1 / OK` |
| 2 | both digests equal `<SHA256_HELLO>` | none | none |

### D4.5 Search files

**Requirement(s):** `[0 pts — bonus / supports List folder contents]`

**Assumes:** A is a member of group #1 with existing entries `/notes`, `/reports`, `/archive`, `/archive/snapshots`, `/notes/hello.txt`, `/notes/README.txt` (D4.1–D4.2); search matches the query as a case-insensitive substring of the full entry path and runs before `big.bin` is uploaded (D7.1).

#### 1. Testing Steps
1. `A: search hello`
2. `A: search --type DIR --group 1`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | table ` Search Matches (1)` — header `GID GROUP TYPE SIZE AUTHOR PATH`, row `1  cs310-project  [FILE] 30  alice  /notes/hello.txt` | TX+RX `FILE_SEARCH` | audit `FILE_SEARCH / — / group=0 / OK` |
| 2 | table ` Search Matches (4)` rows sorted by path: `1  cs310-project  [DIR]  -  alice  /archive`, `1  cs310-project  [DIR]  -  alice  /archive/snapshots`, `1  cs310-project  [DIR]  -  alice  /notes`, `1  cs310-project  [DIR]  -  alice  /reports` | TX+RX `FILE_SEARCH` | audit `FILE_SEARCH / group:1 / group=1 / OK` |

---

## D5. Membership: Join Requests, Invites & Roster (5 pts)

> README requirements: *Request to join a group and approval* (2 pts) + *Invite members to join a group and approval* (2 pts) + *List group members* (1 pt)

### D5.1 Join requests: request, list, cancel, review/approve

**Requirement(s):** *Request to join a group and approval* (2 pts)

**Assumes:** group #1 exists (admin A); B and D registered, logged in, not members (D3.1 showed B's role `NONE`).

#### 1. Testing Steps
1. `B: gjoin 1 Hi I am Bob`
2. `D: gjoin 1 let me in please`
3. `A` observes pushes
4. `B: myrequests`
5. `A: gpending 1`
6. `A: greview 2 REJECT`
7. `A: greview 1 ACCEPT`
8. `B` and `D` observe pushes
9. `D: gjoin 1 second try`
10. `D: jcancel 3`
11. `D: myrequests`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] GROUP_JOIN_REQ OK (<t> ms) payload={"joinRequestId":1,"groupId":1,"status":"PENDING"}` | TX+RX `GROUP_JOIN_REQ` | audit `GROUP_JOIN_REQ / group:1 / group=1 / OK`; A0 `[TX ->]` EVENT to alice |
| 2 | `payload={"joinRequestId":2,"groupId":1,"status":"PENDING"}` | TX+RX `GROUP_JOIN_REQ` | audit `GROUP_JOIN_REQ / group:1 / group=1 / OK`; EVENT to alice |
| 3 | on A: `[NOTIFICATION] New join request #1 for group #1 (cs310-project) from bob: "Hi I am Bob"` and `[NOTIFICATION] New join request #2 for group #1 (cs310-project) from dave: "let me in please"` | RX EVENT `JOIN_REQUESTED` ×2 | — |
| 4 | table ` My Join Requests (1)` — header `REQ_ID GROUP_ID GROUP_NAME STATUS MESSAGE`, row `1  1  cs310-project  PENDING  Hi I am Bob` | TX+RX `GROUP_JOIN_MINE` | audit `GROUP_JOIN_MINE / — / group=0 / OK` |
| 5 | table ` Join Requests for Group #1 (2)` — header `REQ_ID USER_ID USERNAME FULL_NAME STATUS MESSAGE`, rows `1  2  bob  Bob Tran  PENDING  Hi I am Bob`, `2  4  dave  Dave Le  PENDING  let me in please` | TX+RX `GROUP_JOIN_LIST` | audit `GROUP_JOIN_LIST / group:1 / group=1 / OK` |
| 6 | `[CLIENT] GROUP_JOIN_REVIEW OK (<t> ms) payload={"joinRequestId":2,"groupId":1,"userId":4,"status":"REJECTED"}` | TX+RX `GROUP_JOIN_REVIEW` | audit `GROUP_JOIN_REVIEW / joinRequest:2 / group=0 / OK` |
| 7 | `payload={"joinRequestId":1,"groupId":1,"userId":2,"status":"ACCEPTED"}`; then push on A: `[NOTIFICATION] User bob joined group #1 (cs310-project) (approved by alice).` | TX+RX `GROUP_JOIN_REVIEW` + RX EVENT `GROUP_MEMBER_JOINED` | audit `GROUP_JOIN_REVIEW / joinRequest:1 / group=0 / OK` |
| 8 | on B: `[NOTIFICATION] Your join request #1 for group #1 (cs310-project) was ACCEPTED!`; on D: `[NOTIFICATION] Your join request #2 for group #1 (cs310-project) was REJECTED.` | RX EVENT `JOIN_ACCEPTED` / `JOIN_REJECTED` | — |
| 9 | `payload={"joinRequestId":3,"groupId":1,"status":"PENDING"}` | TX+RX `GROUP_JOIN_REQ` | audit `GROUP_JOIN_REQ / group:1 / group=1 / OK`; EVENT to alice |
| 10 | `[CLIENT] GROUP_JOIN_CANCEL OK (<t> ms) payload={"joinRequestId":3,"groupId":1,"status":"CANCELLED"}`; push on A: `[NOTIFICATION] Join request #3 for group #1 (cs310-project) was cancelled by dave.` | TX+RX `GROUP_JOIN_CANCEL` + RX EVENT `JOIN_CANCELLED` (on A) | audit `GROUP_JOIN_CANCEL / joinRequest:3 / group=0 / OK` |
| 11 | table ` My Join Requests (2)` — rows `2  1  cs310-project  REJECTED  let me in please`, `3  1  cs310-project  CANCELLED  second try` (no filter defaults to ALL) | TX+RX `GROUP_JOIN_MINE` | audit `GROUP_JOIN_MINE / — / group=0 / OK` |

### D5.2 Invites: create, list, cancel, respond/accept

**Requirement(s):** *Invite members to join a group and approval* (2 pts)

**Assumes:** group #1 exists (admin A); C and D registered, logged in, not members; B already a member (D5.1) to observe the join push.

#### 1. Testing Steps
1. `A: ginvite 1 carol Join us Carol`
2. `A: ginvite 1 dave Actually dave too`
3. `A: ginvites 1`
4. `D` observes push
5. `A: icancel 2`
6. `D` observes push
7. `C: myinvites`
8. `C: irespond 1 ACCEPT`
9. `C: use 1`
10. `A` observes pushes

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] GROUP_INVITE OK (<t> ms) payload={"inviteId":1,"groupId":1,"inviteeUserId":3,"inviteeUsername":"carol","status":"PENDING"}` | TX+RX `GROUP_INVITE` | audit `GROUP_INVITE / carol / group=1 / OK` |
| 2 | `payload={"inviteId":2,…,"inviteeUsername":"dave","status":"PENDING"}` | TX+RX `GROUP_INVITE` | audit `GROUP_INVITE / dave / group=1 / OK` |
| 3 | table ` Invites for Group #1 (2)` — header `INVITE_ID USER_ID USERNAME FULL_NAME MESSAGE STATUS CREATED RESPONDED`, rows `1  3  carol  Carol Pham  Join us Carol  PENDING  <ts>  -`, `2  4  dave  Dave Le  Actually dave too  PENDING  <ts>  -` | TX+RX `GROUP_INVITE_LIST` | audit `GROUP_INVITE_LIST / group:1 / group=1 / OK` |
| 4 | on D: `[NOTIFICATION] New invite #2 for group #1 (cs310-project) from alice: "Actually dave too"` | RX EVENT `INVITE_RECEIVED` | — |
| 5 | `[CLIENT] GROUP_INVITE_CANCEL OK (<t> ms) payload={"inviteId":2,"groupId":1,"inviteeUserId":4,"status":"CANCELLED"}` | TX+RX `GROUP_INVITE_CANCEL` | audit `GROUP_INVITE_CANCEL / — / group=0 / OK` |
| 6 | on D: `[NOTIFICATION] Invite #2 for group #1 (cs310-project) was cancelled.` | RX EVENT `INVITE_CANCELLED` | — |
| 7 | on C first the push `[NOTIFICATION] New invite #1 for group #1 (cs310-project) from alice: "Join us Carol"`, then table ` My Invites (1)` — header `INVITE_ID GROUP_ID GROUP_NAME MESSAGE STATUS CREATED RESPONDED`, row `1  1  cs310-project  Join us Carol  PENDING  <ts>  -` | RX EVENT `INVITE_RECEIVED`; TX+RX `GROUP_INVITE_MINE` | audit `GROUP_INVITE_MINE / — / group=0 / OK` |
| 8 | `[CLIENT] GROUP_INVITE_RESPOND OK (<t> ms) payload={"inviteId":1,"groupId":1,"userId":3,"status":"ACCEPTED"}` | TX+RX `GROUP_INVITE_RESPOND` | audit `GROUP_INVITE_RESPOND / — / group=0 / OK` |
| 9 | `[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[…]}` + root table; state gains `group=#1` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / OK` |
| 10 | on A: `[NOTIFICATION] Invite #1 for group #1 (cs310-project) was ACCEPTED by carol.` + `[NOTIFICATION] User carol joined group #1 (cs310-project) (approved by carol).`; on B (recipients = group members minus carol): `[NOTIFICATION] User carol joined group #1 (cs310-project) (approved by carol).` | on A: RX EVENT `INVITE_ACCEPTED` + `GROUP_MEMBER_JOINED`; on B: RX EVENT `GROUP_MEMBER_JOINED` | — |

### D5.3 Group members roster

**Requirement(s):** *List group members* (1 pt)

**Assumes:** A logged in; group #1 has members alice (ADMIN), bob (joined via request, D5.1), carol (joined via invite, D5.2).

#### 1. Testing Steps
1. `A: gmembers 1`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | table ` Group #1 Members (3)` — header `USER_ID USERNAME FULL_NAME ROLE`, rows `1  alice  Alice Nguyen  ADMIN`, `2  bob  Bob Tran  MEMBER`, `3  carol  Carol Pham  MEMBER` | TX+RX `GROUP_MEMBERS` | audit `GROUP_MEMBERS / group:1 / group=1 / OK` |

---

## D6. Access Control (RBAC) (2 pts)

> README requirement: *Access control* (2 pts)

### D6.1 RBAC — non-member denials (dave)

**Requirement(s):** *Access control* (2 pts)

**Assumes:** D registered and logged in, **not** a member of group #1 (request rejected and re-request cancelled in D5.1; invite cancelled in D5.2).

#### 1. Testing Steps
1. `D: use 1`
2. `D: gupdate 1 hax`
3. `D: gdelete 1`
4. `D: gpending 1`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] DIR_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 1 can perform DIR_LIST.` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / DENIED / FORBIDDEN_NOT_MEMBER` (actor `dave (#4)`) |
| 2 | `[CLIENT] GROUP_UPDATE ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_UPDATE.` | TX+RX `GROUP_UPDATE` | audit `GROUP_UPDATE / hax / group=1 / DENIED / FORBIDDEN_NOT_ADMIN` |
| 3 | `[CLIENT] GROUP_DELETE ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_DELETE.` | TX+RX `GROUP_DELETE` | audit `GROUP_DELETE / group:1 / group=1 / DENIED / FORBIDDEN_NOT_ADMIN` |
| 4 | `[CLIENT] GROUP_JOIN_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_JOIN_LIST.` | TX+RX `GROUP_JOIN_LIST` | audit `GROUP_JOIN_LIST / group:1 / group=1 / DENIED / FORBIDDEN_NOT_ADMIN` |

### D6.2 RBAC — member vs admin (denials + member upload)

**Requirement(s):** *Access control* (2 pts)

**Assumes:** B is a MEMBER of group #1 (not admin, joined in D5.1); `/reports` exists in group #1 (D4.1); local file created via `printf 'bob was here\n' > "$DEMO_TMP_B/demo-files/bob-note.txt"`.

#### 1. Testing Steps
1. `B: use 1`
2. `B: upload <DEMO_TMP_B>/demo-files/bob-note.txt notes/bob-note.txt`
3. `A` and `C` observe push
4. `B: gupdate 1 newname`
5. `B: kick 1 1`
6. `B: ginvites 1`
7. `B: cp notes/bob-note.txt reports/bob-note-backup.txt`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] DIR_LIST OK (<t> ms) payload={"groupId":1,"path":"/","entries":[…]}` + root table (member read works); state gains `group=#1 dir=/` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / OK` |
| 2 | `[UPLOAD] [##########] 100% (13/13 bytes)` + `[CLIENT] UPLOAD OK (<t> ms) path=/notes/bob-note.txt size=13 chunks=1 overwritten=false sha256=<SHA256_BOBNOTE>` | TX+RX `FILE_UPLOAD_INIT`, `0x01 ×1`, TX+RX `FILE_UPLOAD_FINISH` | audit `FILE_UPLOAD_INIT / /notes/bob-note.txt / group=1 / OK` + `FILE_UPLOAD_FINISH … OK` |
| 3 | on A and C: `[NOTIFICATION] Group #1 file '/notes/bob-note.txt' (13 bytes) uploaded by bob.` | RX EVENT `GROUP_FILE_ADDED` | — |
| 4 | `[CLIENT] GROUP_UPDATE ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_UPDATE.` | TX+RX `GROUP_UPDATE` | audit `GROUP_UPDATE / newname / group=1 / DENIED / FORBIDDEN_NOT_ADMIN` |
| 5 | `[CLIENT] GROUP_KICK ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_KICK.` | TX+RX `GROUP_KICK` | audit `GROUP_KICK / user:1 / group=1 / DENIED / FORBIDDEN_NOT_ADMIN` |
| 6 | `[CLIENT] GROUP_INVITE_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform GROUP_INVITE_LIST.` | TX+RX `GROUP_INVITE_LIST` | audit `GROUP_INVITE_LIST / group:1 / group=1 / DENIED / FORBIDDEN_NOT_ADMIN` |
| 7 | `[CLIENT] ENTRY_COPY ERROR (<t> ms) code=FORBIDDEN_NOT_ADMIN message=Only Group Admin can perform ENTRY_COPY.` | TX+RX `ENTRY_COPY` | audit `ENTRY_COPY / /notes/bob-note.txt / group=1 / DENIED / FORBIDDEN_NOT_ADMIN` |

---

## D7. Streaming & Large File Transfers (3 pts)

> README requirements: *Handle data streaming processing* (1 pt) + *Handle large file sizes* (2 pts)

### D7.1 Large streamed upload with progress

**Requirement(s):** *Handle data streaming processing* (1 pt) + *Handle large file sizes* (2 pts)

**Assumes:** A logged in with `use 1` active (D4.1); `<DEMO_TMP_B>/demo-files/big.bin` (64 MiB) already created in [docs/test-setup.md](test-setup.md) §3; B and C are members (D5.1/D5.2) to observe the push.

#### 1. Testing Steps
1. `B: sha256sum <DEMO_TMP_B>/demo-files/big.bin` (re-check it matches the `<SHA256_BIG>` noted in test-setup.md §3 — the 64 MiB file is already created there)
2. `A: upload <DEMO_TMP_B>/demo-files/big.bin big.bin`
3. `S: transfers` (while step 2 runs)
4. `S: status` (while step 2 runs)
5. `B` and `C` observe push

> Uploads are **not** throttled by `--download-chunk-delay-ms` (that flag paces download streaming only), so on fast loopback a 64 MiB upload completes in <1 s and steps 3–4 can miss it in flight — if the upload already finished, re-run step 2 with `--overwrite` and issue `transfers`/`status` immediately.

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | digest printed and identical to the `<SHA256_BIG>` already noted in test-setup.md §3 (the 64 MiB file itself was created there) | none | none |
| 2 | `[UPLOAD] [----------] 0% (32768/67108864 bytes)`, `[##--------] 25% (16777216/67108864 bytes)`, `[#####-----] 50% (33554432/67108864 bytes)`, `[#######---] 75% (50331648/67108864 bytes)`, `[##########] 100% (67108864/67108864 bytes)` + `[CLIENT] UPLOAD OK (<t> ms) path=/big.bin size=67108864 chunks=2048 overwritten=false sha256=<SHA256_BIG>` | TX+RX `FILE_UPLOAD_INIT`, `0x01 ×2048`, TX+RX `FILE_UPLOAD_FINISH` | A0: `[RX <-] [conn#<n> … user=alice] type=0x01 uuid=… offset=… chunkLen=32768 headHex=…` ×2048; audit `FILE_UPLOAD_INIT / /big.bin / group=1 / OK` + `FILE_UPLOAD_FINISH / <transferId> / group=0 / OK` |
| 3 | ` Active Staged Uploads (1)` + row ` conn=conn#<n>  user=alice        group=#1   /big.bin (<received>/67108864 bytes, idle=<n> ms)` | none (operator local view) | none |
| 4 | ` Counts     : sessions=4, locks=0, uploads=1` (uploads=0 after finish) | none | none |
| 5 | on B and C: `[NOTIFICATION] Group #1 file '/big.bin' (67108864 bytes) uploaded by alice.` | RX EVENT `GROUP_FILE_ADDED` | — |

### D7.2 Concurrent downloads with byte/SHA-256 verification

**Requirement(s):** *Handle large file sizes* (2 pts; also supports *Handle data streaming processing*)

**Assumes:** `/big.bin` exists in group #1 (D7.1); B and C are members with an active workspace (`use 1` from D6.2/D5.2); destinations do not exist.

#### 1. Testing Steps
1. `B: download big.bin <DEMO_TMP_B>/downloads/big_down_bob.bin`
2. `C: download big.bin <DEMO_TMP_B>/downloads/big_down_carol.bin` (at roughly the same time)
3. `B: sha256sum "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin" "$DEMO_TMP_B/downloads/big_down_carol.bin"` then `cmp "$DEMO_TMP_B/demo-files/big.bin" "$DEMO_TMP_B/downloads/big_down_bob.bin" && echo IDENTICAL`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | independent progress bars, ends `[CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=<DEMO_TMP_B>/downloads/big_down_bob.bin size=67108864 resumedFrom=0 chunks=2048 sha256=<SHA256_BIG>` | TX+RX `FILE_DOWNLOAD_INIT`, `0x01 ×2048` (down) | A0: `[TX ->] … type=0x01 uuid=… offset=… chunkLen=32768 headHex=…` ×2048; audit `FILE_DOWNLOAD_INIT / /big.bin / group=1 / OK` |
| 2 | same on C (`saved=…big_down_carol.bin`) | same as step 1 | mirrored `0x01` stream + audit `FILE_DOWNLOAD_INIT … OK` |
| 3 | all three digests equal `<SHA256_BIG>`; `IDENTICAL` printed | none | none |

### D7.3 Async download abort & `.part` resume

**Requirement(s):** *Handle large file sizes* (2 pts — partial-transfer resume); `[0 pts — bonus / supports Handle data streaming processing]`

**Assumes:** `/big.bin` exists in group #1; A is a member with an active workspace (`use 1`); `<DEMO_TMP_B>/downloads/big_abort.bin` does not exist.

#### 1. Testing Steps
1. `A: download big.bin <DEMO_TMP_B>/downloads/big_abort.bin --async`
2. `A: dabort <TRANSFER_ID>`
3. `A: download big.bin <DEMO_TMP_B>/downloads/big_abort.bin`
4. `A: sha256sum "$DEMO_TMP_B/downloads/big_abort.bin" "$DEMO_TMP_B/demo-files/big.bin"`

> Note: the reported `resumedFrom` offset (and remaining chunk count) depends on abort timing relative to the next 32 KiB chunk — the values below assume the abort landed at the 25% (16777216-byte) milestone; other offsets are equally valid as long as step 4's digests match.

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] Async download started transferId=<TRANSFER_ID> path=/big.bin dest=<DEMO_TMP_B>/downloads/big_abort.bin` + `[DOWNLOAD] [----------] 0% (32768/67108864 bytes)`, `[##--------] 25% (16777216/67108864 bytes)` | TX+RX `FILE_DOWNLOAD_INIT`, `0x01` (down) | audit `FILE_DOWNLOAD_INIT / /big.bin / group=1 / OK` |
| 2 | `[CLIENT] FILE_DOWNLOAD_ABORT OK (<t> ms) payload={"transferId":"<TRANSFER_ID>","aborted":true}` then `[CLIENT] DOWNLOAD ERROR (<t> ms) code=TRANSFER_ABORTED message=Download aborted by client.`; partial file survives as `<DEMO_TMP_B>/downloads/big_abort.bin.part` | TX+RX `FILE_DOWNLOAD_ABORT` | audit `FILE_DOWNLOAD_ABORT / <transferId> / group=0 / OK` |
| 3 | `[RESUME] Found partial file (16777216 bytes), resuming download...` + milestones 25%→50%→75%→100% + `[CLIENT] DOWNLOAD VERIFIED OK (<t> ms) saved=<DEMO_TMP_B>/downloads/big_abort.bin size=67108864 resumedFrom=16777216 chunks=1536 sha256=<SHA256_BIG>` | TX+RX `FILE_DOWNLOAD_INIT` (offset=16777216), `0x01 ×1536` | audit `FILE_DOWNLOAD_INIT / /big.bin / group=1 / OK` |
| 4 | both digests equal `<SHA256_BIG>` | none | none |

---

## D8. File & Folder Operations (5 pts)

> README requirements: *File operations (rename, delete, copy, move)* (2 pts) + *Folder operations (create, rename, delete, copy, move)* (3 pts — create was exercised in D4.1)

### D8.1 File operations: rename, move, copy, delete

**Requirement(s):** *File operations (rename, delete, copy, move)* (2 pts)

**Assumes:** A is admin of group #1 with an active workspace (`use 1`); `/notes/hello.txt` exists (D4.2); B and C are members (observers).

#### 1. Testing Steps
1. `A: rename notes/hello.txt hello-v1.txt`
2. `A: mv notes/hello-v1.txt reports/hello-v1.txt`
3. `A: cp reports/hello-v1.txt notes/hello-copy.txt`
4. `A: del notes/hello-copy.txt false`
5. `B` and `C` observe pushes

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] ENTRY_RENAME OK (<t> ms) payload={"groupId":1,"oldPath":"/notes/hello.txt","newPath":"/notes/hello-v1.txt","isDir":false,…}` | TX+RX `ENTRY_RENAME` | audit `ENTRY_RENAME / /notes/hello.txt / group=1 / OK` |
| 2 | `payload={"groupId":1,"oldPath":"/notes/hello-v1.txt","newPath":"/reports/hello-v1.txt","isDir":false,…}` | TX+RX `ENTRY_MOVE` | audit `ENTRY_MOVE / /notes/hello-v1.txt / group=1 / OK` |
| 3 | `payload={"groupId":1,"srcPath":"/reports/hello-v1.txt","destPath":"/notes/hello-copy.txt","isDir":false,"size":30,"sha256":"<SHA256_HELLO>",…}` | TX+RX `ENTRY_COPY` | audit `ENTRY_COPY / /reports/hello-v1.txt / group=1 / OK` |
| 4 | `payload={"groupId":1,"path":"/notes/hello-copy.txt","isDir":false,"deleted":true,"removedEntries":1}` | TX+RX `ENTRY_DELETE` | audit `ENTRY_DELETE / /notes/hello-copy.txt / group=1 / OK` |
| 5 | on B and C: `[NOTIFICATION] Group #1 file renamed '/notes/hello.txt' -> '/notes/hello-v1.txt' by alice.`, `… file moved '/notes/hello-v1.txt' -> '/reports/hello-v1.txt' by alice.`, `… file copied '/reports/hello-v1.txt' -> '/notes/hello-copy.txt' by alice.`, `… file '/notes/hello-copy.txt' deleted by alice.` | RX EVENT `GROUP_ENTRY_RENAMED`/`GROUP_ENTRY_MOVED`/`GROUP_ENTRY_COPIED`/`GROUP_ENTRY_DELETED` | — |

### D8.2 Folder operations: rename, move, copy, guarded recursive delete

**Requirement(s):** *Folder operations (create, rename, delete, copy, move)* (3 pts; **create** was demonstrated in D4.1 via `mkdir`)

**Assumes:** A is admin; `/reports/hello-v1.txt` exists (D8.1); `/archive/snapshots` exists (D4.1); B/C online as observers.

#### 1. Testing Steps
1. `A: rename reports reports-2026`
2. `A: mv reports-2026 archive/reports-2026`
3. `A: ls archive/reports-2026`
4. `A: cp archive/reports-2026 reports-restore`
5. `A: ls reports-restore`
6. `A: del reports-restore true`
7. `A: del archive false`
8. `A: del archive true`
9. `B` and `C` observe pushes

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] ENTRY_RENAME OK (<t> ms) payload={"groupId":1,"oldPath":"/reports","newPath":"/reports-2026","isDir":true,…}` | TX+RX `ENTRY_RENAME` | audit `ENTRY_RENAME / /reports / group=1 / OK` |
| 2 | `payload={"groupId":1,"oldPath":"/reports-2026","newPath":"/archive/reports-2026","isDir":true,…}` | TX+RX `ENTRY_MOVE` | audit `ENTRY_MOVE / /reports-2026 / group=1 / OK` |
| 3 | table ` Group #1:/archive/reports-2026 (1 items)` row `[FILE] 30  alice  <ts>  hello-v1.txt` | TX+RX `DIR_LIST` | audit `DIR_LIST / /archive/reports-2026 / group=1 / OK` |
| 4 | `[CLIENT] ENTRY_COPY OK (<t> ms) payload={"groupId":1,"srcPath":"/archive/reports-2026","destPath":"/reports-restore","isDir":true,…}` | TX+RX `ENTRY_COPY` | audit `ENTRY_COPY / /archive/reports-2026 / group=1 / OK` |
| 5 | table ` Group #1:/reports-restore (1 items)` with the same `[FILE] 30 … hello-v1.txt` row | TX+RX `DIR_LIST` | audit `DIR_LIST / /reports-restore / group=1 / OK` |
| 6 | `payload={"groupId":1,"path":"/reports-restore","isDir":true,"deleted":true,"removedEntries":2}` | TX+RX `ENTRY_DELETE` | audit `ENTRY_DELETE / /reports-restore / group=1 / OK` |
| 7 | `[CLIENT] ENTRY_DELETE ERROR (<t> ms) code=DIR_NOT_EMPTY message=Directory is not empty; set recursive=true to delete.` | TX+RX `ENTRY_DELETE` | audit `ENTRY_DELETE / /archive / group=1 / ERROR / DIR_NOT_EMPTY` |
| 8 | `payload={"groupId":1,"path":"/archive","isDir":true,"deleted":true,"removedEntries":4}` | TX+RX `ENTRY_DELETE` | audit `ENTRY_DELETE / /archive / group=1 / OK` |
| 9 | on B and C: `… folder renamed '/reports' -> '/reports-2026' by alice.`, `… folder moved '/reports-2026' -> '/archive/reports-2026' by alice.`, `… folder copied '/archive/reports-2026' -> '/reports-restore' by alice.`, `… folder '/reports-restore' deleted by alice.` (and for `/archive`) | RX EVENT `GROUP_ENTRY_*` | — |

---

## D9. Remove & Leave Group (2 pts)

> README requirements: *Remove members from a group* (1 pt) + *Leave a group* (1 pt)

### D9.1 Kick member (carol)

**Requirement(s):** *Remove members from a group* (1 pt)

**Assumes:** C (id=3) is a member of group #1 with an active workspace (`use 1` from D5.2); A is admin; B still a member (receives the remaining-members push).

#### 1. Testing Steps
1. `A: kick 1 3`
2. `C` observes push
3. `C: ls`
4. `C: use 1`
5. `A` and `B` observe push

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] GROUP_KICK OK (<t> ms) payload={"groupId":1,"userId":3,"removed":true}` | TX+RX `GROUP_KICK` | audit `GROUP_KICK / user:3 / group=1 / OK` |
| 2 | on C: `[NOTIFICATION] User carol was removed from group #1 (cs310-project) by alice.` (workspace cleared immediately) | RX EVENT `GROUP_MEMBER_REMOVED` | — |
| 3 | `[CLIENT] No active group selected. Run '21' or 'use <groupId>' first.` | none | none |
| 4 | `[CLIENT] DIR_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 1 can perform DIR_LIST.` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / DENIED / FORBIDDEN_NOT_MEMBER` (actor `carol (#3)`) |
| 5 | on A and B: `[NOTIFICATION] User carol was removed from group #1 (cs310-project) by alice.` (recipients = kicked carol + remaining members alice, bob; C's copy is the step 2 push) | RX EVENT `GROUP_MEMBER_REMOVED` | — |

### D9.2 Leave group (bob) + admin-cannot-leave check

**Requirement(s):** *Leave a group* (1 pt)

**Assumes:** B is a member of group #1 with an active workspace (`use 1` from D6.2); A is the group admin; after step 1 the only remaining member is alice.

#### 1. Testing Steps
1. `B: gleave 1`
2. `A` observes push
3. `B: use 1`
4. `A: gleave 1`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[CLIENT] GROUP_LEAVE OK (<t> ms) payload={"groupId":1,"left":true}` (state loses `group=#1`) | TX+RX `GROUP_LEAVE` | audit `GROUP_LEAVE / group:1 / group=1 / OK` |
| 2 | on A: `[NOTIFICATION] User bob left group #1 (cs310-project).` | RX EVENT `GROUP_MEMBER_LEFT` | — |
| 3 | `[CLIENT] DIR_LIST ERROR (<t> ms) code=FORBIDDEN_NOT_MEMBER message=Only approved members of group 1 can perform DIR_LIST.` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / DENIED / FORBIDDEN_NOT_MEMBER` (actor `bob (#2)`) |
| 4 | `[CLIENT] GROUP_LEAVE ERROR (<t> ms) code=ADMIN_CANNOT_LEAVE message=Group Admin cannot leave their own group.` | TX+RX `GROUP_LEAVE` | audit `GROUP_LEAVE / group:1 / group=1 / ERROR / ADMIN_CANNOT_LEAVE` |

---

## D10. Activity Logging & Ops Persistence (1 pt)

> README requirement: *Log activity* (1 pt) (+ operator diagnostics and restart replay as 0-pt supports)

### D10.1 Activity audit log (`logs [n]` + `db/audit.csv`)

**Requirement(s):** *Log activity* (1 pt)

**Assumes:** prior stages produced OK/DENIED/ERROR requests (≈100+ rows); S on Machine A with access to `<DEMO_TMP_A>/server-storage/db/audit.csv`.

#### 1. Testing Steps
1. `S: logs 200`
2. `S: head -3 "$DEMO_TMP_A/server-storage/db/audit.csv"`

(The session accumulates ≈132 audit rows: the explicitly enumerated steps plus ≈18 legitimate implicit `GROUP_LIST`/`DIR_LIST` cache-refresh requests that client TUIs silently issue in the background when a push notification arrives. Requesting 200 ensures the full history — including the D6.1/D6.2 `DENIED` rows — is shown in the terminal output.)

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | table ` Audit Log (last <m> of 200)` — header `TIME ACTOR ACTION TARGET GROUP OUTCOME CODE DETAIL`; in-window rows include `bob (#2)  GROUP_KICK  user:1  1  DENIED  FORBIDDEN_NOT_ADMIN  Only Group Admin can perform GROUP_KICK.` (D6.2), `dave (#4)  DIR_LIST  /  1  DENIED  FORBIDDEN_NOT_MEMBER  Only approved members of group 1 can perform DIR_LIST.` (D6.1), `alice (#1)  ENTRY_COPY  /reports/hello-v1.txt  1  OK` (D8.1), `alice (#1)  ENTRY_DELETE  /archive  1  ERROR  DIR_NOT_EMPTY  Directory is not empty; set recursive=true to delete.` (D8.2), `alice (#1)  GROUP_LEAVE  group:1  1  ERROR  ADMIN_CANNOT_LEAVE  Group Admin cannot leave their own group.` (D9.2) — proving `OK`/`DENIED`/`ERROR` rows; no `HELLO`/`HEARTBEAT_PING` rows | none | none (operator local view of `db/audit.csv`) |
| 2 | line 1 = `timestamp,actorUserId,actorUsername,action,target,groupId,outcome,errorCode,detail`; lines 2–3 = the two earliest records (the D1.1 `GROUP_LIST … DENIED UNAUTHENTICATED` row and the D2.1 `AUTH_REGISTER alice … OK` row) in the same field order | none | none |

### D10.2 Operator views (sessions, status, locks, transfers)

**Requirement(s):** `[0 pts — operator diagnostics]`

**Assumes:** all four clients connected and authenticated (sessions persist even though carol was kicked and bob left the group in D9); no transfer in flight (idle counts).

#### 1. Testing Steps
1. `S: sessions`
2. `S: status`
3. `S: locks`
4. `S: transfers`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | table ` Active Sessions (4)` — header `CONN_ID REMOTE_ADDR STATE USER CONNECTED`, rows `conn#1  /<MACHINE_B_IP>:<port>  AUTHENTICATED  alice (id=1)  <HH:mm:ss>` … `conn#4 … dave (id=4)` | none | none |
| 2 | block ` Server Status`: `Port       : 0.0.0.0:9090`, `Storage    : <DEMO_TMP_A>/server-storage`, `Counts     : sessions=4, locks=0, uploads=0` | none | none |
| 3 | ` Active Path Locks (0)` + ` (no locks held)`; during concurrent file ops rows appear as ` groupId=<g>     path=/big.bin                   readers=<n>    writeLocked=false` | none | none |
| 4 | ` Active Staged Uploads (0)` + ` (no active uploads)`; during an upload one row per staged upload (D7.1 step 3) | none | none |

### D10.3 Restart persistence & `EVENT_SYNC` replay

**Requirement(s):** `[0 pts — supports Login and session management]` (persistence of accounts, group, metadata, events, audit CSV across restart)

**Assumes:** server running with dedicated storage root `<DEMO_TMP_A>/server-storage`; group #1 holds `/notes` (with `README.txt`, `bob-note.txt`) and `/big.bin` after D8 deletions; events accumulated; S on Machine A.

#### 1. Testing Steps
1. `S: quit`
2. all client terminals observe
3. `S` restarts the server with the identical `--storage` root (same procedure used for the original start — see [docs/test-setup.md](test-setup.md))
4. `A: connect <SERVER_IP> 9090`
5. `A: login alice alicepass`
6. `A: use 1`
7. `A: ls`
8. `A: sync 0`
9. `A: events`
10. `S: logs 12`

#### 2. Expected Results

| Step | Client Screen | Client Log | Server Log / `db/audit.csv` |
|---|---|---|---|
| 1 | `[SERVER TUI] Shutting down server...` | none | A0: `[WIRE CLOSE] [conn#<n> … user=<name>] reason=server shutdown` per connection |
| 2 | each TUI prints `[CLIENT] Disconnected from server (server EOF)` | `[WIRE CLOSE] [server <SERVER_IP>:9090] reason=server EOF` | — |
| 3 | same startup banner as the original run; `Storage:` line unchanged; `[RECOVERY] Startup reconciliation: purgedStagingTmp=… purgedDbTmp=… prunedMeta=… recoveredDisk=…` only if a previous run was interrupted mid-transfer | none | — |
| 4 | `[CLIENT] Connected to <SERVER_IP>:9090 (v2 negotiated, maxUploadBytes=104857600)` | TX+RX `HELLO` | connection arrives as a new `conn#<n>`; no audit row |
| 5 | `AUTH_LOGIN OK … payload={"userId":1,…}` | TX+RX `AUTH_LOGIN` (+ silent `EVENT_SYNC`) | audit `AUTH_LOGIN / alice / group=0 / OK` |
| 6 | DIR_LIST OK + table; state `group=#1 dir=/` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / OK` |
| 7 | table ` Group #1:/ (2 items)` rows `[DIR]  -  alice  <ts>  notes` and `[FILE] 67108864  alice  <ts>  big.bin` | TX+RX `DIR_LIST` | audit `DIR_LIST / / / group=1 / OK` |
| 8 | `[CLIENT] EVENT_SYNC complete (synced=<N>, lastEventId=<LAST_EVENT_ID>)` (already-seen notifications are not re-printed) | TX+RX `EVENT_SYNC` | audit `EVENT_SYNC / — / group=0 / OK` |
| 9 | block ` Recent Notifications (<k>) \| lastEventId=<LAST_EVENT_ID> \| Cached Groups=<n> \| …` listing timestamped `[NOTIFICATION]` history rows (e.g. `[2026-12-23 17:22] [NOTIFICATION] New join request #1 for group #1 …`) | none | none (local view) |
| 10 | table ` Audit Log (last <m> of 12)` showing rows from **before** the restart | none | none (proves `db/audit.csv` and all CSV databases persisted) |

> End of demo. Final teardown (quit clients, stop the server, remove temp dirs) is **not** part of this document — perform it exactly as specified in [docs/test-setup.md](test-setup.md) § Teardown.
