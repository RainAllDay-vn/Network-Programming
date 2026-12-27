## Pre-Demo Setup

### Machine A — server host (Shell A / terminal `A0`)

Run from the repo root. First-time build only (online, once per machine).

#### SETUP-A1 — Shell A — First-time build (once per machine)

**Shell A** (Machine A, repo root) · *Prerequisite — populates `~/.m2/repository`*

```text
mvn -q compile
```

#### SETUP-A2 — Shell A — Initialize the repo-local demo directory (`.tmp/`)

**Shell A** (Machine A, repo root) · *Prerequisite — clears and recreates `.tmp/` with `server-storage/`, the seed files in `demo-files/` and `downloads/`; prints the `hello.txt` / `big.bin` digests*

```text
./init-demo.sh
```

#### SETUP-A3 — S (`A0`) — Launch the server with repo-local storage + paced transfers

**S** (`A0`, Machine A) · *Prerequisite for all stages — `--chunk-delay-ms 3000` paces uploads AND downloads (3 s per 32 KiB chunk) so progress bars are observable*

```text
./run-server.sh --storage .tmp/server-storage --chunk-delay-ms 3000
```

Expected: banner `File Sharing Server (TUI) | Listening on 0.0.0.0:9090`, `Storage:
.tmp/server-storage`, and the `Connect from another machine using one of: …` line — pick the
LAN interface address Machine B can reach as `<SERVER_IP>`. Leave `A0` open for the whole demo.

### Machine B — client host (Shell B / terminals `T1`, `T2`)

Run from the repo root. First-time build only (online, once per machine).

#### SETUP-B1 — Shell B — First-time build (once per machine)

**Shell B** (Machine B, repo root) · *Prerequisite — client classes*

```text
mvn -q compile
```

#### SETUP-B2 — Shell B — Initialize the repo-local demo directory (`.tmp/`)

**Shell B** (Machine B, repo root) · *Prerequisite — clears and recreates `.tmp/` with the seed files `hello.txt` (30 B), `README.txt` (10 B), `bob-note.txt` (13 B) and `big.bin` (96 KiB, exactly 3 × 32 KiB chunks) in `demo-files/` plus an empty `downloads/`; prints the `hello.txt` / `big.bin` digests — note `<SHA256_BIG>`*

```text
./init-demo.sh
```

#### SETUP-B3 — A (`T1`) — Launch client TUI for alice

**A** (`T1`, Machine B) · *Prerequisite — opens in `DISCONNECTED` state; colored mode redraws progress bars in place (results.md shows the equivalent milestone lines)*

```text
./run-client.sh
```

#### SETUP-B4 — B (`T2`) — Launch client TUI for bob

**B** (`T2`, Machine B) · *Prerequisite — opens in `DISCONNECTED` state*

```text
./run-client.sh
```

Optional reachability check (Shell B, before D1):

**Shell B** (Machine B) · *Optional — prints `succeeded!` / `open`*

```text
nc -vz <SERVER_IP> 9090
```

**Stop here.** Do not connect, register, or log in yet — that is the scored walkthrough below.

---

## D0. Server Socket I/O — Cross-Cutting (2 pts)

> **No standalone commands.** README requirement *Implement socket input/output mechanisms on the
> server* (2 pts) is observed **continuously in the `A0` live wire log** (`[RX <-]` / `[TX ->]`)
> beneath every stage:
>
> - **Handshake & JSON control (`type=0x00`):** `HELLO` negotiation and `AUTH_*` / `GROUP_*` /
>   `DIR_*` / `ENTRY_*` requests on `conn#1`–`conn#2` (D1–D8), visible in both client logs and the
>   `A0` wire trace from D1.1.1 onward.
> - **Async server pushes (`0x00` EVENT):** join requests, invites, file changes, and membership
>   updates pushed over the open sockets (D4–D8) — watch them arrive on the *other* client's TUI.
> - **Binary chunk streaming (`type=0x01`):** upload/download chunks in D3.2/D3.4 and the 96 KiB
>   concurrent streaming in D6.

---

## D1. Accounts, Auth & Sessions (4 pts)

### D1.1 — Connect & register accounts

*Requirements: Account registration and management (2 pts). Preconditions: server running; `T1`/`T2` open in `DISCONNECTED` state; no accounts yet.*

#### D1.1.1 — Connect both clients to the server

**A** (`T1`) **first, then B** (`T2`) — same command pasted in each TUI · *Precondition for D1 — Account registration and management (2 pts)*

```text
connect <SERVER_IP> 9090
```

#### D1.1.2 — Register `alice`

**A** (`T1`) · *Account registration and management — 2 pts*

```text
register alice alicepass Alice Nguyen
```

#### D1.1.3 — Register `bob`

**B** (`T2`) · *Account registration and management — 2 pts*

```text
register bob bobpass Bob Tran
```

### D1.2 — Login (session established)

*Requirements: Login and session management (2 pts). Preconditions: accounts from D1.1 exist; clients connected, not logged in. The authenticated session established here persists across every later stage (D2–D9).*

#### D1.2.1 — Alice logs in (state becomes `user=alice (id=1)`)

**A** (`T1`) · *Login and session management — 2 pts*

```text
login alice alicepass
```

#### D1.2.2 — Bob logs in (state becomes `user=bob (id=2)`)

**B** (`T2`) · *Login and session management — 2 pts*

```text
login bob bobpass
```

---

## D2. Create & List Sharing Group (2 pts)

### D2.1 — Create sharing group & list group names

*Requirements: Create a sharing group (1 pt) + List group names (1 pt). Preconditions: A and B logged in (D1.2); no group created yet.*

#### D2.1.1 — Alice creates `cs310-project` (becomes ADMIN of group #1)

**A** (`T1`) · *Create a sharing group — 1 pt*

```text
gcreate cs310-project Term project shared files
```

#### D2.1.2 — Alice lists groups (role `ADMIN`)

**A** (`T1`) · *List group names — 1 pt*

```text
groups
```

#### D2.1.3 — Bob lists groups (role `NONE` — not a member yet; join precondition for D4.1)

**B** (`T2`) · *List group names — 1 pt*

```text
groups
```

---

## D3. Folders, Uploads, Browse & Download (4 pts)

### D3.1 — Create folders (mkdir)

*Requirements: Folder operations (create, rename, delete, copy, move) (3 pts — **create** here; rename/delete/copy/move in D7.2). Preconditions: A logged in, group #1 exists (D2.1).*

#### D3.1.1 — Select group #1 as active workspace

**A** (`T1`) · *Folder operations — create (3 pts) precondition*

```text
use 1
```

#### D3.1.2 — Create `/reports`

**A** (`T1`) · *Folder operations — create (3 pts)*

```text
mkdir reports
```

#### D3.1.3 — Create `/notes`

**A** (`T1`) · *Folder operations — create (3 pts)*

```text
mkdir notes
```

#### D3.1.4 — Create nested `/archive/snapshots` with `--parents` (creates `/archive` for D7.2)

**A** (`T1`) · *Folder operations — create (3 pts)*

```text
mkdir archive/snapshots --parents
```

#### D3.1.5 — Verify folder creation — list root (shows `archive`, `notes`, `reports`)

**A** (`T1`) · *Verification*

```text
ls
```

### D3.2 — Upload files

*Requirements: Upload/Download files (2 pts). Preconditions: `use 1` active, `/notes` exists (D3.1); `hello.txt` (30 B) and `README.txt` (10 B) exist in `.tmp/demo-files/` (SETUP-B2).*

#### D3.2.1 — Upload `hello.txt` (30 B, 1 chunk)

**A** (`T1`) · *Upload/Download files — 2 pts*

```text
upload .tmp/demo-files/hello.txt notes/hello.txt
```

#### D3.2.2 — Upload `README.txt` (10 B, 1 chunk)

**A** (`T1`) · *Upload/Download files — 2 pts*

```text
upload .tmp/demo-files/README.txt notes/README.txt
```

### D3.3 — Browse folders & inspect metadata (ls, cd, info)

*Requirements: List folder contents (2 pts). Preconditions: `use 1` active; `/notes/hello.txt` (30 B) and `/notes/README.txt` (10 B) exist (D3.2).*

#### D3.3.1 — List `/notes` from root

**A** (`T1`) · *List folder contents — 2 pts*

```text
ls notes
```

#### D3.3.2 — `cd` into `/notes` (state gains `dir=/notes`)

**A** (`T1`) · *List folder contents — 2 pts*

```text
cd notes
```

#### D3.3.3 — `cd ..` back to root (3 items: `archive`, `notes`, `reports`)

**A** (`T1`) · *List folder contents — 2 pts*

```text
cd ..
```

#### D3.3.4 — Inspect entry metadata (size, SHA-256, author)

**A** (`T1`) · *List folder contents — 2 pts*

```text
info notes/hello.txt
```

### D3.4 — Download file with SHA-256 verification

*Requirements: Upload/Download files (2 pts). Preconditions: A member of group #1; `/notes/hello.txt` exists (D3.2); `.tmp/downloads/hello_down.txt` does not exist.*

#### D3.4.1 — Download `hello.txt` to an explicit relative destination

**A** (`T1`) · *Upload/Download files — 2 pts*

```text
download notes/hello.txt .tmp/downloads/hello_down.txt
```

---

## D4. Membership: Join Requests, Invites & Roster (5 pts)

### D4.1 — Join requests: request, list, approve

*Requirements: Request to join a group and approval (2 pts). Preconditions: group #1 exists (admin A); B registered, logged in, not a member (D2.1.3 showed role `NONE`).*

#### D4.1.1 — Bob requests to join group #1 (push arrives on `T1`)

**B** (`T2`) · *Request to join a group and approval — 2 pts*

```text
gjoin 1 Hi I am Bob
```

#### D4.1.2 — Alice lists pending requests for group #1 (request #1 from bob)

**A** (`T1`) · *Request to join a group and approval — 2 pts*

```text
gpending 1
```

#### D4.1.3 — Alice accepts request #1 — bob becomes MEMBER (push + auto refresh on both sides)

**A** (`T1`) · *Request to join a group and approval — 2 pts*

```text
greview 1 ACCEPT
```

#### D4.1.4 — Alice lists members of group #1 (`alice` ADMIN, `bob` MEMBER)

**A** (`T1`) · *List group members — 1 pt*

```text
gmembers 1
```

### D4.2 — Invites: create, list, respond/accept

*Requirements: Invite members to join a group and approval (2 pts). Preconditions: B is already a member of group #1 (D4.1), so A creates a second group (`cs310-lab`, groupId=2) to invite B into.*

#### D4.2.1 — Alice creates second group `cs310-lab` (groupId=2)

**A** (`T1`) · *Invite members to join a group and approval — 2 pts (setup)*

```text
gcreate cs310-lab Lab shared workspace
```

#### D4.2.2 — Verify group #2 created — list groups

**A** (`T1`) · *Verification*

```text
groups
```

#### D4.2.3 — Alice invites bob to group #2 (push arrives on `T2`)

**A** (`T1`) · *Invite members to join a group and approval — 2 pts*

```text
ginvite 2 bob Join Lab too
```

#### D4.2.4 — Alice lists invites for group #2

**A** (`T1`) · *Invite members to join a group and approval — 2 pts*

```text
ginvites 2
```

#### D4.2.5 — Bob lists his invites (one `PENDING` — invite #1)

**B** (`T2`) · *Invite members to join a group and approval — 2 pts*

```text
myinvites
```

#### D4.2.6 — Bob accepts invite #1 (push + auto refresh on `T1`)

**B** (`T2`) · *Invite members to join a group and approval — 2 pts*

```text
irespond 1 ACCEPT
```

#### D4.2.7 — Verify invite accepted — list members of group #2 (bob MEMBER)

**A** (`T1`) · *Verification*

```text
gmembers 2
```

---

## D5. Access Control (RBAC) (2 pts)

### D5.1 — RBAC — non-member denial (bob on unjoined group #3)

*Requirements: Access control (2 pts). Preconditions: B logged in and **not** a member of group #3 created in step 1.*

#### D5.1.1 — Alice creates `private-vault` (groupId=3, bob not a member)

**A** (`T1`) · *Access control — 2 pts (setup)*

```text
gcreate private-vault Admin only
```

#### D5.1.2 — Verify group #3 created — list groups

**A** (`T1`) · *Verification*

```text
groups
```

#### D5.1.3 — Bob tries to browse group #3 (`FORBIDDEN_NOT_MEMBER`)

**B** (`T2`) · *Access control — 2 pts*

```text
use 3
```

### D5.2 — RBAC — member vs admin (member access + non-admin denial on group #1)

*Requirements: Access control (2 pts). Preconditions: B is MEMBER of group #1 (not admin, D4.1).*

#### D5.2.1 — Bob selects group #1 (member read works; state gains `group=#1` — also B's workspace for D6.2.2)

**B** (`T2`) · *Access control — 2 pts (member allowed)*

```text
use 1
```

#### D5.2.2 — Bob (member, not admin) tries to rename group #1 (`FORBIDDEN_NOT_ADMIN`)

**B** (`T2`) · *Access control — 2 pts*

```text
gupdate 1 newname
```

---

## D6. Streaming & Large File Transfers (3 pts)

### D6.1 — Large streamed upload with progress

*Requirements: Handle data streaming processing (1 pt) + Handle large file sizes (2 pts). Preconditions: A logged in with `use 1` active (D3.1); `big.bin` (96 KiB) and `<SHA256_BIG>` prepared (SETUP-B2); B is a member of group #1 (D4.1).*

#### D6.1.1 — Alice streams a 96 KiB upload (3 × 32 KiB `type=0x01` chunks, paced ≈3 s per chunk ≈ 9 s total)

**A** (`T1`) · *Handle data streaming processing — 1 pt + Handle large file sizes — 2 pts*

```text
upload .tmp/demo-files/big.bin big.bin
```

#### D6.1.2 — Verify upload landed — list root (shows `big.bin`)

**A** (`T1`) · *Verification*

```text
ls
```

### D6.2 — Concurrent downloads with byte/SHA-256 verification

*Requirements: Handle large file sizes (2 pts; also supports Handle data streaming processing). Preconditions: `/big.bin` exists in group #1 (D6.1); both A and B have `use 1` active; destinations do not exist.*

#### D6.2.1 — Alice starts a 96 KiB download (paced ≈3 s per chunk by `--chunk-delay-ms 3000`)

**A** (`T1`) · *Handle large file sizes — 2 pts*

```text
download big.bin .tmp/downloads/big_down_alice.bin
```

#### D6.2.2 — Bob downloads the same file at roughly the same time (concurrent streams)

**B** (`T2`) · *Handle large file sizes — 2 pts*

```text
download big.bin .tmp/downloads/big_down_bob.bin
```

---

## D7. File & Folder Operations (5 pts)

### D7.1 — File operations: rename, move, copy, delete

*Requirements: File operations (rename, delete, copy, move) (2 pts). Preconditions: A is admin of group #1 with `use 1` active; `/notes/hello.txt` exists (D3.2); B is a member online to observe pushes.*

#### D7.1.1 — Rename a file (push + auto refresh on `T2`)

**A** (`T1`) · *File operations — rename — 2 pts*

```text
rename notes/hello.txt hello-v1.txt
```

#### D7.1.2 — Verify rename — list `/notes` (shows `hello-v1.txt`)

**A** (`T1`) · *Verification*

```text
ls notes
```

#### D7.1.3 — Move a file into `/reports`

**A** (`T1`) · *File operations — move — 2 pts*

```text
mv notes/hello-v1.txt reports/hello-v1.txt
```

#### D7.1.4 — Verify move — list `/reports` (shows `hello-v1.txt`)

**A** (`T1`) · *Verification*

```text
ls reports
```

#### D7.1.5 — Copy a file back into `/notes`

**A** (`T1`) · *File operations — copy — 2 pts*

```text
cp reports/hello-v1.txt notes/hello-copy.txt
```

#### D7.1.6 — Verify copy — list `/notes` (shows `hello-copy.txt`)

**A** (`T1`) · *Verification*

```text
ls notes
```

#### D7.1.7 — Delete the copy (non-recursive)

**A** (`T1`) · *File operations — delete — 2 pts*

```text
del notes/hello-copy.txt false
```

#### D7.1.8 — Verify delete — list `/notes` (`hello-copy.txt` gone)

**A** (`T1`) · *Verification*

```text
ls notes
```

### D7.2 — Folder operations: rename, move, copy, recursive delete

*Requirements: Folder operations (create, rename, delete, copy, move) (3 pts; **create** was demonstrated in D3.1). Preconditions: A is admin; `/reports/hello-v1.txt` exists (D7.1); `/archive/snapshots` exists (D3.1); B is online as observer.*

#### D7.2.1 — Rename folder `/reports` → `/reports-2026`

**A** (`T1`) · *Folder operations — rename — 3 pts*

```text
rename reports reports-2026
```

#### D7.2.2 — Verify rename — list root (shows `reports-2026`)

**A** (`T1`) · *Verification*

```text
ls
```

#### D7.2.3 — Move folder into `/archive`

**A** (`T1`) · *Folder operations — move — 3 pts*

```text
mv reports-2026 archive/reports-2026
```

#### D7.2.4 — List moved folder (contains `hello-v1.txt`)

**A** (`T1`) · *Folder operations — move — 3 pts*

```text
ls archive/reports-2026
```

#### D7.2.5 — Copy folder (recursive)

**A** (`T1`) · *Folder operations — copy — 3 pts*

```text
cp archive/reports-2026 reports-restore
```

#### D7.2.6 — List the copied folder

**A** (`T1`) · *Folder operations — copy — 3 pts*

```text
ls reports-restore
```

#### D7.2.7 — Recursive delete of the copy (`removedEntries=2`)

**A** (`T1`) · *Folder operations — delete — 3 pts*

```text
del reports-restore true
```

#### D7.2.8 — Verify recursive delete — list root (`reports-restore` gone)

**A** (`T1`) · *Verification*

```text
ls
```

#### D7.2.9 — Recursive delete of `/archive` (`removedEntries=4`)

**A** (`T1`) · *Folder operations — delete — 3 pts*

```text
del archive true
```

#### D7.2.10 — Verify recursive delete — list root (`archive` gone)

**A** (`T1`) · *Verification*

```text
ls
```

---

## D8. Remove & Leave Group (2 pts)

### D8.1 — Kick member (bob from group #2)

*Requirements: Remove members from a group (1 pt). Preconditions: B (id=2) is a member of group #2 (`cs310-lab`, joined via invite in D4.2); A is admin.*

#### D8.1.1 — Before kick — list members of group #2 (shows alice + bob)

**A** (`T1`) · *State reminder*

```text
gmembers 2
```

#### D8.1.2 — Alice kicks bob from group #2 (push on `T2`)

**A** (`T1`) · *Remove members from a group — 1 pt*

```text
kick 2 2
```

#### D8.1.3 — Verify kick — list members of group #2 (bob gone)

**A** (`T1`) · *Verification*

```text
gmembers 2
```

### D8.2 — Leave group (bob leaves group #1)

*Requirements: Leave a group (1 pt). Preconditions: B is a member of group #1 (D4.1); A is the group admin.*

#### D8.2.1 — Before leave — list members of group #1 (shows alice + bob)

**A** (`T1`) · *State reminder*

```text
gmembers 1
```

#### D8.2.2 — Bob leaves group #1 (push on `T1`; state drops `group=#1`)

**B** (`T2`) · *Leave a group — 1 pt*

```text
gleave 1
```

#### D8.2.3 — Verify leave — list members of group #1 (bob gone)

**A** (`T1`) · *Verification*

```text
gmembers 1
```

#### D8.2.4 — Bob lists groups (group #1 role back to `NONE`)

**B** (`T2`) · *Verification*

```text
groups
```

---

## D9. Activity Logging (1 pt)

### D9.1 — Activity audit log (`logs [n]` + `db/audit.csv`)

*Requirements: Log activity (1 pt). Preconditions: prior stages produced `OK` audit rows (plus implicit auto cache-refresh rows); S on Machine A with access to `.tmp/server-storage/db/audit.csv`.*

#### D9.1.1 — Operator shows the last 200 audit entries (covers the full session)

**S** (`A0`) · *Log activity — 1 pt*

```text
logs 200
```