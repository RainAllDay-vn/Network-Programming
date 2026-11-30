# Slice 2 Implementation Plan: Group Lifecycle, Join Requests & Admin Review (UC2 & UC3)

**Goal**: Deliver end-to-end **UC2 & UC3 (Group Creation, Discovery, Join Requests, Admin Approval/Rejection, Member Roster & Leave)** with real-time **Server Push Events** over the existing TCP + LTV + Jackson + CSV-backed foundation, matching **Slides 2, 3, 9, and 15** of [Slide_HUST.tex](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/docs/progress-report-02/Slide_HUST.tex).

**Scope**:
- **Commands (`.tex` Slide 9)**: `GROUP_CREATE`, `GROUP_LIST` (`"ALL"` | `"MY_GROUPS"`), `GROUP_JOIN_REQ`, `GROUP_JOIN_REVIEW` (`"ACCEPT"` | `"REJECT"`), `GROUP_MEMBERS`, `GROUP_LEAVE` (plus `GROUP_JOIN_LIST` helper for Admins to view pending requests if missed offline)
- **Server Push Events (`.tex` Slide 15)**: `JOIN_REQUESTED` (to Group Admin), `JOIN_ACCEPTED` / `JOIN_REJECTED` (to applicant)
- **Server Persistence**: Atomic CSV-backed `GroupStore` (`groups.csv`, `memberships.csv`, `join_requests.csv`) + `<storageDir>/groups/{groupId}/` directories

---

## Step-by-Step Implementation Plan (3 Steps)

### Step 1: CSV-Backed `GroupStore` & Group Root Directories (Server Storage)
Create `GroupRecord`, `MembershipRecord`, `JoinRequestRecord`, `GroupRole` (`ADMIN`, `MEMBER`), `JoinRequestStatus` (`PENDING`, `ACCEPTED`, `REJECTED`), and `GroupStore` in `com.fileshare.server.storage`, reusing [CsvCodec.java](file:///home/ubuntu/Workspace/Personal%20Projects/Network-Programming/server/src/main/java/com/fileshare/server/storage/CsvCodec.java):
1. **CSV Tables under `<storageDir>/db/`**:
   - `groups.csv`: `groupId,groupName,description,adminUserId,createdAt`
   - `memberships.csv`: `groupId,userId,role,joinedAt`
   - `join_requests.csv`: `joinRequestId,groupId,userId,message,status,createdAt,reviewedAt,reviewedByUserId`
2. **Core Operations (synchronized + atomic `.tmp` write with in-memory rollback on I/O failure)**:
   - `createGroup(long creatorUserId, String groupName, String description)`: validates non-blank name (`3..64` chars) & unique group name (`ALREADY_EXISTS`), creates `<storageDir>/groups/<groupId>/`, persists group + creator's `ADMIN` membership.
   - `listGroups(long userId, String filter)` (`"ALL"` or `"MY_GROUPS"`): returns group summaries with caller's effective role (`"ADMIN"`, `"MEMBER"`, or `"NONE"`) and `adminName` via `UserStore`.
   - `createJoinRequest(long userId, long groupId, String message)`: rejects if group missing (`NOT_FOUND`), user already a member (`ALREADY_MEMBER`), or duplicate `PENDING` request exists (`ALREADY_EXISTS`); persists `PENDING` row.
   - `reviewJoinRequest(long adminUserId, long joinRequestId, String decision)`: verifies request exists & is `PENDING`, verifies caller is the group's `ADMIN` (`FORBIDDEN_NOT_ADMIN` otherwise); on `ACCEPT` updates request to `ACCEPTED` and adds `MEMBER` row; on `REJECT` updates request to `REJECTED`.
   - `listPendingJoinRequests(long adminUserId, long groupId)` & `listMembers(long requesterUserId, long groupId)`: checks `ADMIN` / member permissions respectively.
   - `leaveGroup(long userId, long groupId)`: verifies membership (`FORBIDDEN_NOT_MEMBER`), rejects `ADMIN` (`ADMIN_CANNOT_LEAVE` per Slide 9), removes `MEMBER` row.

---

### Step 2: Group RBAC, `RequestRouter` Handlers & Real-Time Push Events (Server Pipeline)
1. **Extend `RbacGuard.java` & `RequestRouter.java`**:
   - Require `session.isAuthenticated()` (`UNAUTHENTICATED` otherwise) for all `GROUP_*` commands.
   - Route `GROUP_CREATE`, `GROUP_LIST`, `GROUP_JOIN_REQ`, `GROUP_JOIN_REVIEW`, `GROUP_MEMBERS`, `GROUP_LEAVE`, `GROUP_JOIN_LIST`.
   - Enforce dynamic `(userId, groupId, role)` checks (`FORBIDDEN_NOT_ADMIN`, `FORBIDDEN_NOT_MEMBER`, `ALREADY_MEMBER`, `ADMIN_CANNOT_LEAVE`).
2. **Asynchronous Event Broadcasting (`SessionRegistry` + `ClientSession.sendEnvelope`)**:
   - After sending `GROUP_JOIN_REQ` `RESPONSE ok=true` (`status: "PENDING"`), push `Envelope.event("JOIN_REQUESTED", ...)` to all online sessions of the group's `ADMIN` via `sessionRegistry.findByUserId(adminUserId)` (logged with `[TX ->]` on server and `[RX <-]` on admin client).
   - After sending `GROUP_JOIN_REVIEW` `RESPONSE ok=true`, push `Envelope.event("JOIN_ACCEPTED", ...)` or `Envelope.event("JOIN_REJECTED", ...)` to online sessions of the applicant.
3. **Wire `GroupStore` & `SessionRegistry` in `ServerMain.java`**:
   - Instantiate `GroupStore(storageRoot, userStore)` at startup and pass `userStore`, `groupStore`, and `registry` into `RequestRouter`.

---

### Step 3: Client TUI Group Lobby & End-to-End Verification
1. **Update `ClientTui.java`**:
   - Add group menu/commands:
     - `groups [ALL|MY_GROUPS]` (`GROUP_LIST`)
     - `gcreate [name] [description]` (`GROUP_CREATE`)
     - `gjoin [groupId] [message]` (`GROUP_JOIN_REQ`)
     - `gpending [groupId]` (`GROUP_JOIN_LIST` — Admin only)
     - `greview [joinRequestId] [ACCEPT|REJECT]` (`GROUP_JOIN_REVIEW` — Admin only)
     - `gmembers [groupId]` (`GROUP_MEMBERS`)
     - `gleave [groupId]` (`GROUP_LEAVE`)
   - Render incoming `JOIN_REQUESTED`, `JOIN_ACCEPTED`, and `JOIN_REJECTED` push events clearly in the TUI event listener while preserving full `[TX ->]` / `[RX <-]` wire traces.
2. **Add `Slice2VerificationRunner.java`** (`server/src/test/java/com/fileshare/server/Slice2VerificationRunner.java`):
   - Test 1: `GROUP_CREATE` auto-assigns creator as `ADMIN` and creates `<storageDir>/groups/<id>/`.
   - Test 2: `GROUP_LIST` (`"ALL"` vs `"MY_GROUPS"`) shows accurate roles and `adminName`.
   - Test 3: `GROUP_JOIN_REQ` returns `PENDING` and delivers real-time `EVENT: JOIN_REQUESTED` to online Admin; duplicate/member requests rejected.
   - Test 4: Non-admin calling `GROUP_JOIN_REVIEW` fails with `FORBIDDEN_NOT_ADMIN`; Admin `ACCEPT` adds member and pushes `EVENT: JOIN_ACCEPTED` to applicant (and `REJECT` pushes `JOIN_REJECTED` without granting access).
   - Test 5: `GROUP_MEMBERS` & `GROUP_LEAVE` (member leaves cleanly; Admin gets `ADMIN_CANNOT_LEAVE`).
   - Test 6: Persistence across server restart (groups, memberships, join requests reloaded from CSV).
3. **Verify**:
   - Run `mvn -o clean test-compile`, `Slice0VerificationRunner`, `Slice1VerificationRunner`, `Slice2VerificationRunner`, plus a live 3-process TUI run (1 Server + Alice Admin + Bob Member) verifying all TX/RX traces and push events.

---

## Deliverable Checklist for Slice 2
- [ ] `GroupStore` + CSV tables (`groups.csv`, `memberships.csv`, `join_requests.csv`) + group root directories
- [ ] `RbacGuard` + `RequestRouter` handlers for all `GROUP_*` commands
- [ ] Server push events (`JOIN_REQUESTED`, `JOIN_ACCEPTED`, `JOIN_REJECTED`) to online users via `SessionRegistry`
- [ ] `ClientTui` group lobby commands and event display
- [ ] Passing `Slice0VerificationRunner`, `Slice1VerificationRunner`, `Slice2VerificationRunner`, and multi-client TUI verification
