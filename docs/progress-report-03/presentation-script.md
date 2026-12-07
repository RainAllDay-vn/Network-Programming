# Presentation Script: Progress Report 03 – Protocol Behavior & Live Demo

**Course:** IT4062E – Network Programming  
**Project:** Building a Collaborative File Sharing Application with Access Control  
**Team Members:** Cao Van Dong, Luong Ngoc Vu Long, Tran Le Minh  
**Target Duration:** ~12–15 minutes (Slides + Continuous Live Demo)  
**Slide Reference:** `docs/progress-report-03/Slide_HUST.pdf` (22 Slides)

---

## Presenter Ownership & Story Flow

| Presenter | Focus Area | Slides | Live Demo Part |
| :--- | :--- | :---: | :--- |
| **Presenter 1** | Wire protocol, LTV framing, JSON envelopes & connections | Slides 1 – 5 | Start server, connect Alice & Bob, run `ping` (TX/RX trace) |
| **Presenter 2 (You)** | **Server rules, RBAC, accounts, groups & workspace state** | **Slides 6 – 14** | **Alice creates group, Bob joins, Alice approves (`JOIN_ACCEPTED`), later Bob tries `fdelete /demo.txt` (`FORBIDDEN_NOT_ADMIN`) + `ls`** |
| **Presenter 3** | File upload staging, chunk streaming, resume & group locks | Slides 15 – 19 | Bob uploads & downloads `demo.txt`, verifies SHA-256 |
| **All (Continuous Demo)** | End-to-end story & wire evidence summary | Slides 20 – 22 | Keep the same server & two client consoles visible throughout |

---

## Part I: Overview & Transport (Slides 1 – 5 — Presenter 1 Brief)

### Slides 1 – 5 Summary (Handoff Context)
- **Slide 1–2:** Introduce the 3-layer implementation (`Client terminals ↔ Server ↔ Group storage`) and the three sections.
- **Slide 3:** Explain 4-byte Length + 1-byte Type (`0x00` JSON / `0x01` Binary) + Payload LTV framing.
- **Slide 4:** Show the 4 JSON envelope forms (`REQUEST`, `RESPONSE ok:true`, `RESPONSE ok:false`, `EVENT`).
- **Slide 5:** Show `HEARTBEAT_PING` request/response matching `reqId: "r1"`.
- **Handoff to You (Presenter 2):** *"Once `ClientSession` reads and decodes a valid `REQUEST` frame, it hands the `Envelope` to `RequestRouter`. Next, [Name] will explain how the server enforces rules, manages accounts and groups, and guards workspace operations."*

---

## Part II: Server Rules & Group State (Slides 6 – 14 — Your Section)

### Slide 6: How the server routes, guards, and stores requests
- **Visual:** 4-gate horizontal pipeline (`1. Dispatch` → `2. Session` → `3. Group Role` → `4. Lock & Store`) with red fail-fast error pills below and the ownership takeaway box at the bottom.
- **Duration:** ~45 seconds
- **Code to keep ready (if asked):** `RequestRouter.route()` (`server/.../pipeline/RequestRouter.java`) & `RbacGuard.java`.

> **[Spoken Script]**  
> *"Thank you. Once `ClientSession` passes a decoded `REQUEST` envelope into `RequestRouter.route()`, every command goes through four sequential gates before touching storage:*
> *1. **Dispatch:** `RequestRouter` checks that the envelope is a `REQUEST` and the command name exists; otherwise it immediately returns `BAD_REQUEST` or `UNKNOWN_COMMAND`.*
> *2. **Session:** `RbacGuard.authorize()` checks the connection state. A `CONNECTED` guest may only run `HEARTBEAT_PING`, `AUTH_REGISTER`, or `AUTH_LOGIN`. Every workspace and transfer command requires an `AUTHENTICATED` session.*
> *3. **Group Role:** For workspace and transfer operations, `RbacGuard` verifies membership or admin status in the target group; for group-management commands, `GroupStore` enforces those role rules directly.*
> *4. **Lock & Store:** Only after passing authorization does the handler acquire the group lock via `GroupLockManager`, validate virtual paths with `resolveSafePath()`, persist updates to CSV and disk, and emit a `RESPONSE` plus any `OutboundEvent`.*
>  
> *To preview the key security question: **Who decides whether Bob may delete a file?** It is `RbacGuard.requireGroupAdmin()` inside `RequestRouter.handleFileDelete()`—running before any write lock or disk mutation."*

> **[Transition]**  
> *"Let's look at Gate 2 first: how a connection moves from guest to authenticated user."*

---

### Slide 7: Session lifecycle: registration, login, and logout
- **Visual:** Left: 3-state connection FSM (`DISCONNECTED` → `CONNECTED` ⇄ `AUTHENTICATED`); Right: `AUTH_REGISTER`, `AUTH_LOGIN`, `AUTH_LOGOUT` contract table and `UserStore` / `RbacGuard` validation rules.
- **Duration:** ~35 seconds

> **[Spoken Script]**  
> *"On the left is our connection state machine (`ConnectionState`). When TCP connects, the session enters `CONNECTED` as a guest.*
> *`AUTH_REGISTER` validates inputs in `UserStore`—a 3–32 character username, at least a 4-character password, and a 1–100 character full name—and persists the account to `users.csv`.*
> *`AUTH_LOGIN` verifies the credentials and calls `ClientSession.bindUser()`, transitioning the socket to `AUTHENTICATED`. If an already logged-in connection calls register or login again, `RbacGuard` returns `ALREADY_AUTHENTICATED`.*
> *Finally, `AUTH_LOGOUT` clears the bound identity and aborts any active staged upload, returning the session to `CONNECTED` while keeping the TCP socket open."*

> **[Transition]**  
> *"Once a user is authenticated, they can create, discover, and join groups."*

---

### Slide 8: Group creation, discovery, and membership queries
- **Visual:** Top 3-tier role cards (`NONE`, `MEMBER`, `ADMIN`) backed by `GroupStore`; bottom 4-row contract table (`GROUP_CREATE`, `GROUP_LIST`, `GROUP_MEMBERS`, `GROUP_LEAVE`).
- **Duration:** ~35 seconds

> **[Spoken Script]**  
> *"All group definitions and memberships are persisted by `GroupStore` in `groups.csv` and `memberships.csv`. A user always has one of three effective roles per group:*
> - ***`NONE`:** The user has not joined; `GROUP_LIST` with filter `ALL` shows `role: "NONE"` so they can discover groups and apply.*
> - ***`MEMBER`:** An approved member can query the member roster via `GROUP_MEMBERS` or leave via `GROUP_LEAVE`.*
> - ***`ADMIN`:** Calling `GROUP_CREATE` automatically assigns the creator `ADMIN` in that group. An admin cannot abandon their group via `GROUP_LEAVE`—the server rejects that with `ADMIN_CANNOT_LEAVE`."*

> **[Transition]**  
> *"Now let's trace how a non-member transitions from `NONE` to `MEMBER` through our join-approval workflow."*

---

### Slide 9: Join approval sequence and real-time event fan-out
- **Visual:** 4-lifeline sequence diagram (`Bob` ↔ `RequestRouter / GroupStore` ↔ `SessionRegistry` ↔ `Alice`) with bottom guard rejection pills.
- **Duration:** ~45 seconds

> **[Spoken Script]**  
> *"This sequence shows the asynchronous join flow between Bob and Alice:*
> *1. Bob sends `GROUP_JOIN_REQ`. `GroupStore` writes a `PENDING` record to `join_requests.csv` and returns a `RESPONSE` to Bob.*
> *2. At the same time, `RequestRouter` attaches an `OutboundEvent` and `ClientSession.dispatchEvents()` queries `SessionRegistry` to push an unsolicited `JOIN_REQUESTED` event to Alice's terminal.*
> *3. When Alice sends `GROUP_JOIN_REVIEW` with `ACCEPT`, `GroupStore` verifies she is the group's `ADMIN` and promotes Bob into `memberships.csv`.*
> *4. Notice the dual output: Alice receives a `RESPONSE` matching her request ID, while `ClientSession.dispatchEvents()` queries `SessionRegistry` and pushes a separate `JOIN_ACCEPTED` `EVENT` to Bob.*
> *If Bob was already a member, had a pending request, or a non-admin tried to review, the server rejects early with `ALREADY_MEMBER`, `ALREADY_EXISTS`, or `FORBIDDEN_NOT_ADMIN`."*

> **[Transition]**  
> *"Here are the exact request and response schemas backing those three join commands."*

---

### Slide 10: Join requests and review schemas
- **Visual:** Top `join_requests.csv` state bar (`PENDING` → `ACCEPTED` | `REJECTED`); 3-row contract table (`GROUP_JOIN_REQ`, `GROUP_JOIN_LIST`, `GROUP_JOIN_REVIEW`).
- **Duration:** ~25 seconds

> **[Spoken Script]**  
> *"Briefly, these are the three join contracts. Notice `GROUP_JOIN_LIST` is restricted to the group admin so pending applications and optional messages (up to 256 characters) stay private. On `GROUP_JOIN_REVIEW`, the server accepts `decision` as `ACCEPT` or `REJECT`—and also supports `action` as a fallback field—transitioning the record in `join_requests.csv` from `PENDING` to `ACCEPTED` or `REJECTED`."*

> **[Transition]**  
> *"Let's look at what the server and client terminals actually output during rehearsal when Alice approves Bob."*

---

### Slide 11: One join approval produces two different outputs
- **Visual:** Rehearsal capture `04-membership.png` (3 color-coded log blocks) + `Server behavior` & `What the terminal shows`.
- **Duration:** ~35 seconds
- **Code to point out (if asked):** `RequestRouter.handleGroupJoinReview()` & `SessionRegistry`.

> **[Spoken Script]**  
> *"In our rehearsal, Alice created `ProtocolDemo`, Bob requested to join, and Alice ran `greview <requestId> ACCEPT`.*
> *Look at the capture from top to bottom:*
> - *The first green block is the server's `TX` to `user=demoalice`—a `RESPONSE` carrying `reqId: "r6"` and `status: "ACCEPTED"`.*
> - *The second block at the exact same millisecond is the server's `TX` to `user=demobob`—a pushed `EVENT` named `JOIN_ACCEPTED` with no `reqId`, carrying `joinRequestId: 1` and `groupName: "ProtocolDemo"`.*
> - *The third block is Bob's client `RX` receiving that event so he can immediately select the group with `use <groupId>`."*

> **[Transition]**  
> *"Once Bob is a member of the group, what can he do inside the workspace—and how does the server store and protect files?"*

---

### Slide 12: Group workspace storage and member operations
- **Visual:** Top left: `FileMetadataStore` (`db/entries.csv` + `groups/<groupId>/`); Top right: `resolveSafePath()` allow vs. `../` `INVALID_PATH` block; Bottom: `DIR_LIST`, `DIR_CREATE`, `FILE_INFO` contract table.
- **Duration:** ~35 seconds

> **[Spoken Script]**  
> *"`FileMetadataStore` separates the workspace index—stored in `db/entries.csv` with file sizes, authors, and SHA-256 hashes—from the actual file bytes stored under `groups/<groupId>/`.*
> *Every virtual path first passes through `resolveSafePath()`, which normalizes the path and rejects traversal attempts like `../secret` with `INVALID_PATH` before touching the filesystem.*
> *Any approved `MEMBER` or `ADMIN` can list directories with `DIR_LIST`, create subfolders with `DIR_CREATE`, and inspect metadata with `FILE_INFO`. Non-members calling these commands on an existing group receive `FORBIDDEN_NOT_MEMBER`."*

> **[Transition]**  
> *"While any member can browse and contribute files, destructive changes are restricted to the Group Admin."*

---

### Slide 13: Admin rename, delete, and guard ordering
- **Visual:** Top 4-step horizontal guard flow (`1. Validate fields` → `2. requireGroupAdmin()` → `3. tryWriteLock()` → `4. Mutate & notify`); Bottom: `FILE_RENAME`, `DIR_RENAME`, `FILE_DELETE`, `DIR_DELETE` table.
- **Duration:** ~35 seconds

> **[Spoken Script]**  
> *"Rename and delete operations follow a strict guard order—look at the pipeline across the top:*
> *First, validate required fields (`BAD_REQUEST`). Note that file commands take `filePath` while directory commands take `path`.*
> *Second, call `RbacGuard.requireGroupAdmin()`. If a regular member attempts a rename or delete, the server fails fast with `FORBIDDEN_NOT_ADMIN`.*
> *Third, only after the admin check passes does the handler call `GroupLockManager.tryWriteLock()`, returning `LOCK_CONFLICT` if a download or commit currently holds a lock.*
> *Fourth, it updates `entries.csv` and disk, then broadcasts the corresponding `GROUP_*` event to other active members."*

> **[Transition]**  
> *"Our final slide in this section shows the rehearsal proof that Bob's delete is rejected before any lock or disk change happens."*

---

### Slide 14: A rejected delete fails before locking or disk changes
- **Visual:** Rehearsal capture `05-permission.png` (Bob TX `FILE_DELETE`, Server TX/Bob RX `FORBIDDEN_NOT_ADMIN`, and `ls` still listing `demo.txt`) + 2-column explanation.
- **Duration:** ~35 seconds
- **Code to point out (if asked):** `RequestRouter.handleFileDelete()` (`RbacGuard.requireGroupAdmin()` before `lockManager.tryWriteLock()`).

> **[Spoken Script]**  
> *"Here, Bob—who is only a `MEMBER`—runs `fdelete /demo.txt`, followed by `ls`.*
> *In the capture, Bob's client sends `FILE_DELETE` with `reqId: "r9"`. `RequestRouter.handleFileDelete()` calls `RbacGuard.requireGroupAdmin()` first, sees Bob is not the admin, and returns `ok: false` with `FORBIDDEN_NOT_ADMIN`—without ever acquiring the group write lock or touching disk.*
> *At the bottom of the capture, Bob's follow-up `ls` (`DIR_LIST`) confirms `demo.txt` (`14` bytes) is completely intact.*
>  
> *Now I'll hand over to [Presenter 3] to explain how authorized members upload, download, and coordinate concurrent file transfers."*

---

## Part III & IV: File Transfer, Live Demo & Q&A Handoff (Slides 15 – 22)

### Presenter 3 Summary (Slides 15 – 19)
- Covers `FILE_UPLOAD_INIT`, `0x01` chunks, `FILE_UPLOAD_FINISH` (staging → SHA-256 verify → publish), `FILE_DOWNLOAD_INIT` (resume offset), `GroupLockManager` read/write locks, and disconnect cleanup.

### Continuous Live Demo Script (Your Two Live Moments — Slides 20 – 21)

Keep **Server**, **Alice**, and **Bob** consoles visible side by side:

1. **After Presenter 1 runs `ping` (Your Moment A — Group Access):**
   - **Alice:** `register` / `login` → `gcreate ProtocolDemo` → *"Notice Alice is automatically `ADMIN` of group 1."*
   - **Bob:** `register` / `login` → `groups` (shows `role: NONE`) → `gjoin 1` → *"Point out on the Server console: `RESPONSE` (`PENDING`) goes to Bob, and `JOIN_REQUESTED` `EVENT` is pushed to Alice."*
   - **Alice:** `gpending 1` (or note the `joinRequestId` from `JOIN_REQUESTED`) → `greview 1 ACCEPT` → *"Point out the two different outputs at the same timestamp: Alice receives `RESPONSE` for her `reqId`, while Bob receives `JOIN_ACCEPTED` `EVENT`. Bob runs `use 1`."*
2. **Hand off to Presenter 3:** Bob runs `upload demo.txt /demo.txt` and `download /demo.txt received.txt`, then verifies SHA-256.
3. **After Presenter 3 finishes transfer (Your Moment B — Permission Denial):**
   - **Bob:** `fdelete /demo.txt` → *"Point out `FORBIDDEN_NOT_ADMIN` in both Server TX and Bob RX. Because `RbacGuard.requireGroupAdmin()` runs first, the file is untouched."*
   - **Bob:** `ls` → *"Show `demo.txt` is still listed in the group workspace."*

---

## Lecturer Q&A Prep (Section 2 Deeper Questions)

- **Q: *"Who decides whether Bob may delete?"***  
  **A:** `RbacGuard.requireGroupAdmin()` (`server/.../pipeline/RbacGuard.java`), invoked inside `RequestRouter.handleFileDelete()` (`server/.../pipeline/RequestRouter.java`). It looks up Bob's role for that `groupId` in `GroupStore.getRole()` (`memberships.csv`). Because Bob is `MEMBER` rather than `ADMIN`, it returns `FORBIDDEN_NOT_ADMIN` before `GroupLockManager.tryWriteLock()` or `FileMetadataStore.deleteFile()` is ever called.
- **Q: *"How do you prevent path traversal like `../../etc/passwd`?"***  
  **A:** `FileMetadataStore.resolveSafePath()` normalizes the virtual path, rejects `..` or invalid segments, resolves against `groups/<groupId>/`, and verifies `diskPath.normalize().startsWith(groupRoot)`—throwing `INVALID_PATH` otherwise.
- **Q: *"Where does `JOIN_ACCEPTED` get delivered if Bob has multiple or closed sessions?"***  
  **A:** `RequestRouter.handleGroupJoinReview()` returns a `RouteResult` containing an `OutboundEvent(applicantUserId, event)`. `ClientSession` looks up all active sessions for `applicantUserId` in `SessionRegistry` and writes the `EVENT` frame after sending Alice's `RESPONSE`.
- **Q: *"Why does `GROUP_JOIN_REVIEW` not call `RbacGuard.requireGroupAdmin()` directly?"***  
  **A:** Because `GROUP_JOIN_REVIEW` takes `joinRequestId` (not `groupId`) in the request payload, so `GroupStore.reviewJoinRequest(session.userId(), joinRequestId, decision)` resolves the group from `join_requests.csv` and verifies the caller's `ADMIN` role atomically inside the store.
