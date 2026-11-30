# Protocol v1 message specification

Transport: TCP. Frame: `Length N (4B, big-endian) | Type (1B) | Payload (N-1 B)`, `1 <= N <= 1048576`.
`Type 0x00` is a UTF-8 JSON envelope; `Type 0x01` is a file chunk: `UUID(16) | offset(8) | chunkLen(4) | data`.

## Paths and names

- Paths are absolute inside a group, `/` is the group root, no trailing slash, no empty, `.` or `..` segment, at most 768 UTF-8 bytes (else `INVALID_PATH`).
- A name is 1..255 UTF-8 bytes without `/`, `\` or control characters, normalized to Unicode NFC.
- Names are unique within a folder ignoring letter case; lookups use the exact name.

## Response rules

- Every request gets exactly one `RESPONSE` echoing `reqId` and `cmd`: `ok: true` with `payload`, or `ok: false` with `error`.
- Check order, first failure wins: frame, envelope, known command, login state, payload fields, group and role, path, lock, execution.
- Missing or wrong-typed fields return `BAD_REQUEST`; unknown payload fields are ignored. Unknown command returns `UNKNOWN_COMMAND`.
- A bad frame or envelope gets a `PROTOCOL_ERROR` event, then the connection closes. A truncated frame gets no reply.
- A bad chunk gets one `TRANSFER_ABORTED` event; later chunks of that transfer are ignored.
- The client treats a lost connection as failure, and closes the connection if no response arrives in time: 10 s, or 5 minutes for copy, delete and upload finish.
- The server aborts an upload idle for 60 s and closes a connection whose download cannot progress for 60 s.
- All `payload` values below are examples. `sha256` is 64 hex characters, shortened here.

## File hash: sent once per transfer

| Direction | Message carrying `sha256` | When |
| --- | --- | --- |
| Upload | `FILE_UPLOAD_FINISH` request | After the last chunk |
| Download | `FILE_DOWNLOAD_COMPLETE` event | After the last chunk |

No other message carries the hash. The server computes it during upload and stores it with the file metadata.

## Resumable download

1. The client writes chunks to a `.part` file named after the file, group and path, and saves `groupId`, `filePath`, `fileId`, `fileSize` beside it.
2. After a disconnect it reconnects, logs in, and sends `FILE_DOWNLOAD_INIT` with `offset` = size of `.part` and the saved `fileId`.
3. The server checks membership and that `filePath` still holds `fileId`, then streams from `offset`. Otherwise it returns `FILE_CHANGED`, `NOT_FOUND` or `INVALID_OFFSET`, and the client restarts from 0.
4. If `offset` equals `fileSize`, no chunk is sent and `FILE_DOWNLOAD_COMPLETE` follows the response.
5. On completion the client hashes the whole `.part` file. Match: rename to the final name. Mismatch: delete it and restart from 0.
6. A `fileId` is never reused and a published file's content never changes, so equal `fileId` means equal content.
7. The server keeps no resume state. The group read lock is released on completion, failure or disconnect.

## Connection, authentication and account

### HEARTBEAT_PING

Caller: Any. Connection health check.

| Request field | Type / constraint |
| --- | --- |
| `timestamp` | int, optional, echoed back |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "HEARTBEAT_PING",
 "payload": {"timestamp": 1760000000000}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "HEARTBEAT_PING", "ok": true,
 "payload": {"pong": true, "timestamp": 1760000000000, "serverTime": 1760000000004}
}
```

| Error code | Returned when |
| --- | --- |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "HEARTBEAT_PING", "ok": false,
 "error": {"code": "BAD_REQUEST", "message": "Field 'timestamp' is missing or invalid."}
}
```

### AUTH_REGISTER

Caller: Guest. Create an account.

| Request field | Type / constraint |
| --- | --- |
| `username` | 3..32 chars [A-Za-z0-9_.-] |
| `password` | string, min 4 |
| `fullName` | 1..100 chars |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "AUTH_REGISTER",
 "payload": {"username": "alice", "password": "pass1234", "fullName": "Alice Nguyen"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "AUTH_REGISTER", "ok": true,
 "payload": {"userId": 1, "username": "alice", "fullName": "Alice Nguyen"}
}
```

| Error code | Returned when |
| --- | --- |
| `USERNAME_TAKEN` | Username exists (case-insensitive) |
| `ALREADY_AUTHENTICATED` | Connection is already logged in |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "AUTH_REGISTER", "ok": false,
 "error": {"code": "USERNAME_TAKEN", "message": "Username already taken: alice"}
}
```

### AUTH_LOGIN

Caller: Guest. Bind a user to this connection.

| Request field | Type / constraint |
| --- | --- |
| `username` | string, non-empty |
| `password` | string, non-empty |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "AUTH_LOGIN",
 "payload": {"username": "alice", "password": "pass1234"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "AUTH_LOGIN", "ok": true,
 "payload": {"userId": 1, "username": "alice", "fullName": "Alice Nguyen"}
}
```

| Error code | Returned when |
| --- | --- |
| `INVALID_CREDENTIALS` | Wrong username or password |
| `ALREADY_AUTHENTICATED` | Connection is already logged in |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "AUTH_LOGIN", "ok": false,
 "error": {"code": "INVALID_CREDENTIALS", "message": "Invalid username or password."}
}
```

### AUTH_LOGOUT

Caller: User. End the session; aborts an active transfer.

| Request field | Type / constraint |
| --- | --- |
| `(none)` | payload is {} |

Request:

```json
{"v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "AUTH_LOGOUT", "payload": {}}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "AUTH_LOGOUT", "ok": true,
 "payload": {"loggedOut": true}
}
```

| Error code | Returned when |
| --- | --- |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "AUTH_LOGOUT", "ok": false,
 "error": {
  "code": "UNAUTHENTICATED",
  "message": "Authentication required before calling AUTH_LOGOUT."
 }
}
```

### ACCOUNT_INFO

Caller: User. View own account.

| Request field | Type / constraint |
| --- | --- |
| `(none)` | payload is {} |

Request:

```json
{"v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "ACCOUNT_INFO", "payload": {}}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "ACCOUNT_INFO", "ok": true,
 "payload": {
  "userId": 1, "username": "alice", "fullName": "Alice Nguyen",
  "createdAt": 1760000000000
 }
}
```

| Error code | Returned when |
| --- | --- |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "ACCOUNT_INFO", "ok": false,
 "error": {
  "code": "UNAUTHENTICATED",
  "message": "Authentication required before calling ACCOUNT_INFO."
 }
}
```

### ACCOUNT_UPDATE

Caller: User. Change own display name.

| Request field | Type / constraint |
| --- | --- |
| `fullName` | 1..100 chars |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "ACCOUNT_UPDATE",
 "payload": {"fullName": "Alice Tran"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "ACCOUNT_UPDATE", "ok": true,
 "payload": {"userId": 1, "username": "alice", "fullName": "Alice Tran"}
}
```

| Error code | Returned when |
| --- | --- |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "ACCOUNT_UPDATE", "ok": false,
 "error": {"code": "BAD_REQUEST", "message": "Field 'fullName' is missing or invalid."}
}
```

### ACCOUNT_CHANGE_PASSWORD

Caller: User. Change own password.

| Request field | Type / constraint |
| --- | --- |
| `oldPassword` | string, non-empty |
| `newPassword` | string, min 4 |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "ACCOUNT_CHANGE_PASSWORD",
 "payload": {"oldPassword": "pass1234", "newPassword": "n3wpass"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "ACCOUNT_CHANGE_PASSWORD", "ok": true,
 "payload": {"changed": true}
}
```

| Error code | Returned when |
| --- | --- |
| `INVALID_CREDENTIALS` | oldPassword is wrong |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "ACCOUNT_CHANGE_PASSWORD",
 "ok": false,
 "error": {"code": "INVALID_CREDENTIALS", "message": "Invalid username or password."}
}
```

## Groups and membership

### GROUP_CREATE

Caller: User. Create group; caller becomes Admin.

| Request field | Type / constraint |
| --- | --- |
| `groupName` | 1..64 chars |
| `description` | 0..255 chars, optional |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_CREATE",
 "payload": {"groupName": "Net Team", "description": "IT4062E"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_CREATE", "ok": true,
 "payload": {"groupId": 4, "groupName": "Net Team", "role": "ADMIN"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NAME_TAKEN` | Group name exists (case-insensitive) |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_CREATE", "ok": false,
 "error": {"code": "GROUP_NAME_TAKEN", "message": "Group name already taken."}
}
```

### GROUP_LIST

Caller: User. List group names.

| Request field | Type / constraint |
| --- | --- |
| `filter` | "ALL" or "MY_GROUPS" |
| `offset` | int >= 0, optional (0) |
| `limit` | int 1..500, optional (200) |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_LIST",
 "payload": {"filter": "ALL"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_LIST", "ok": true,
 "payload": {
  "total": 1,
  "groups": [{"groupId": 4, "name": "Net Team", "role": "NONE", "adminName": "alice"}]
 }
}
```

| Error code | Returned when |
| --- | --- |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_LIST", "ok": false,
 "error": {"code": "BAD_REQUEST", "message": "Field 'filter' is missing or invalid."}
}
```

### GROUP_MEMBERS

Caller: Member. List group members.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `offset` | int >= 0, optional (0) |
| `limit` | int 1..500, optional (200) |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_MEMBERS",
 "payload": {"groupId": 4}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_MEMBERS", "ok": true,
 "payload": {
  "total": 2,
  "members": [
   {"userId": 1, "username": "alice", "role": "ADMIN"},
   {"userId": 2, "username": "bob", "role": "MEMBER"}
  ]
 }
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_MEMBERS", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### GROUP_LEAVE

Caller: Member. Leave a group.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_LEAVE",
 "payload": {"groupId": 4}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_LEAVE", "ok": true,
 "payload": {"groupId": 4, "left": true}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `ADMIN_CANNOT_LEAVE` | The Group Admin cannot leave |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_LEAVE", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### GROUP_KICK

Caller: Admin. Remove a member.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `userId` | int > 0 |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_KICK",
 "payload": {"groupId": 4, "userId": 2}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_KICK", "ok": true,
 "payload": {"groupId": 4, "userId": 2, "removed": true}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `MEMBER_NOT_FOUND` | Target user is not in the group |
| `CANNOT_KICK_ADMIN` | The target is the Group Admin |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_KICK", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### GROUP_JOIN_REQ

Caller: Non-member. Ask to join a group.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `message` | 0..255 chars, optional |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_JOIN_REQ",
 "payload": {"groupId": 4, "message": "Please add me"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_JOIN_REQ", "ok": true,
 "payload": {"joinRequestId": 55, "status": "PENDING"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `ALREADY_MEMBER` | User already belongs to the group |
| `REQUEST_ALREADY_PENDING` | A pending join request exists |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_JOIN_REQ", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### GROUP_JOIN_LIST

Caller: Admin. List pending join requests.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `offset` | int >= 0, optional (0) |
| `limit` | int 1..500, optional (200) |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_JOIN_LIST",
 "payload": {"groupId": 4}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_JOIN_LIST", "ok": true,
 "payload": {
  "total": 1,
  "requests": [{"joinRequestId": 55, "userId": 2, "username": "bob", "message": "Please add me"}]
 }
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_JOIN_LIST", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### GROUP_JOIN_REVIEW

Caller: Admin. Accept or reject a join request.

| Request field | Type / constraint |
| --- | --- |
| `joinRequestId` | int > 0 |
| `decision` | "ACCEPT" or "REJECT" |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_JOIN_REVIEW",
 "payload": {"joinRequestId": 55, "decision": "ACCEPT"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_JOIN_REVIEW", "ok": true,
 "payload": {"joinRequestId": 55, "groupId": 4, "status": "ACCEPTED"}
}
```

| Error code | Returned when |
| --- | --- |
| `REQUEST_NOT_FOUND` | No join request with this id |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `REQUEST_ALREADY_RESOLVED` | Join request was already reviewed |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_JOIN_REVIEW", "ok": false,
 "error": {"code": "REQUEST_NOT_FOUND", "message": "Join request does not exist."}
}
```

### GROUP_INVITE

Caller: Admin. Invite a user to the group.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `username` | string, non-empty |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_INVITE",
 "payload": {"groupId": 4, "username": "carol"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_INVITE", "ok": true,
 "payload": {"inviteId": 12, "status": "PENDING"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `USER_NOT_FOUND` | No account with this username |
| `ALREADY_MEMBER` | User already belongs to the group |
| `INVITE_ALREADY_PENDING` | A pending invitation exists |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_INVITE", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### GROUP_INVITE_LIST

Caller: User. List own pending invitations.

| Request field | Type / constraint |
| --- | --- |
| `offset` | int >= 0, optional (0) |
| `limit` | int 1..500, optional (200) |

Request:

```json
{"v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_INVITE_LIST", "payload": {}}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_INVITE_LIST", "ok": true,
 "payload": {
  "total": 1,
  "invites": [{"inviteId": 12, "groupId": 4, "groupName": "Net Team", "invitedBy": "alice"}]
 }
}
```

| Error code | Returned when |
| --- | --- |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_INVITE_LIST", "ok": false,
 "error": {
  "code": "UNAUTHENTICATED",
  "message": "Authentication required before calling GROUP_INVITE_LIST."
 }
}
```

### GROUP_INVITE_REVIEW

Caller: Invitee. Accept or reject an invitation.

| Request field | Type / constraint |
| --- | --- |
| `inviteId` | int > 0 |
| `decision` | "ACCEPT" or "REJECT" |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "GROUP_INVITE_REVIEW",
 "payload": {"inviteId": 12, "decision": "ACCEPT"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_INVITE_REVIEW", "ok": true,
 "payload": {"inviteId": 12, "groupId": 4, "status": "ACCEPTED"}
}
```

| Error code | Returned when |
| --- | --- |
| `INVITE_NOT_FOUND` | No invitation with this id for the caller |
| `INVITE_ALREADY_RESOLVED` | Invitation was already answered |
| `ALREADY_MEMBER` | User already belongs to the group |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "GROUP_INVITE_REVIEW", "ok": false,
 "error": {"code": "INVITE_NOT_FOUND", "message": "Invitation does not exist."}
}
```

## Folders and files

### DIR_LIST

Caller: Member. List folder content.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `dirPath` | string, absolute path in group |
| `offset` | int >= 0, optional (0) |
| `limit` | int 1..500, optional (200) |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "DIR_LIST",
 "payload": {"groupId": 4, "dirPath": "/reports"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_LIST", "ok": true,
 "payload": {
  "total": 1,
  "entries": [
   {
    "fileId": 81, "name": "final.pdf", "isDir": false, "size": 1048576,
    "modified": 1760000000000, "author": "bob"
   }
  ]
 }
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_DIRECTORY` | Expected a folder, found a file |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_LIST", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### DIR_CREATE

Caller: Member. Create a subfolder.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `parentPath` | string, absolute path in group |
| `dirName` | 1..255, no / or \, not . .. |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "DIR_CREATE",
 "payload": {"groupId": 4, "parentPath": "/reports", "dirName": "2026"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_CREATE", "ok": true,
 "payload": {"fileId": 90, "path": "/reports/2026"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_DIRECTORY` | Expected a folder, found a file |
| `ALREADY_EXISTS` | Destination name is already used |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `STORAGE_FULL` | Not enough disk space |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_CREATE", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### DIR_RENAME

Caller: Admin. Rename a folder.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `path` | string, absolute path in group |
| `newName` | 1..255, no / or \, not . .. |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "DIR_RENAME",
 "payload": {"groupId": 4, "path": "/reports/2026", "newName": "archive"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_RENAME", "ok": true,
 "payload": {"fileId": 90, "path": "/reports/archive"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_DIRECTORY` | Expected a folder, found a file |
| `ALREADY_EXISTS` | Destination name is already used |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_RENAME", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### DIR_DELETE

Caller: Admin. Delete a folder.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `path` | string, absolute path in group |
| `recursive` | boolean |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "DIR_DELETE",
 "payload": {"groupId": 4, "path": "/reports/archive", "recursive": true}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_DELETE", "ok": true,
 "payload": {"deleted": true, "removedItems": 3}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_DIRECTORY` | Expected a folder, found a file |
| `DIR_NOT_EMPTY` | Folder has content and recursive is false |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_DELETE", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### DIR_COPY

Caller: Member. Copy a folder and its content.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `sourcePath` | string, absolute path in group |
| `destPath` | full new path, same group |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "DIR_COPY",
 "payload": {"groupId": 4, "sourcePath": "/reports", "destPath": "/backup/reports"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_COPY", "ok": true,
 "payload": {"fileId": 95, "path": "/backup/reports", "copiedItems": 4}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_DIRECTORY` | Expected a folder, found a file |
| `ALREADY_EXISTS` | Destination name is already used |
| `INVALID_DESTINATION` | Folder copied/moved into itself or its subfolder |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `STORAGE_FULL` | Not enough disk space |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_COPY", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### DIR_MOVE

Caller: Admin. Move a folder.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `sourcePath` | string, absolute path in group |
| `destPath` | full new path, same group |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "DIR_MOVE",
 "payload": {"groupId": 4, "sourcePath": "/reports", "destPath": "/old/reports"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_MOVE", "ok": true,
 "payload": {"fileId": 70, "path": "/old/reports"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_DIRECTORY` | Expected a folder, found a file |
| `ALREADY_EXISTS` | Destination name is already used |
| `INVALID_DESTINATION` | Folder copied/moved into itself or its subfolder |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "DIR_MOVE", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### FILE_INFO

Caller: Member. File metadata (no hash).

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `filePath` | string, absolute path in group |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_INFO",
 "payload": {"groupId": 4, "filePath": "/reports/final.pdf"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_INFO", "ok": true,
 "payload": {
  "fileId": 81, "name": "final.pdf", "size": 1048576, "author": "bob",
  "modified": 1760000000000
 }
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_FILE` | Expected a file, found a folder |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_INFO", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### FILE_RENAME

Caller: Admin. Rename a file.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `filePath` | string, absolute path in group |
| `newName` | 1..255, no / or \, not . .. |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_RENAME",
 "payload": {"groupId": 4, "filePath": "/reports/final.pdf", "newName": "v2.pdf"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_RENAME", "ok": true,
 "payload": {"fileId": 81, "path": "/reports/v2.pdf"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_FILE` | Expected a file, found a folder |
| `ALREADY_EXISTS` | Destination name is already used |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_RENAME", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### FILE_DELETE

Caller: Admin. Delete a file.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `filePath` | string, absolute path in group |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_DELETE",
 "payload": {"groupId": 4, "filePath": "/reports/v2.pdf"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_DELETE", "ok": true,
 "payload": {"deleted": true}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_FILE` | Expected a file, found a folder |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_DELETE", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### FILE_COPY

Caller: Member. Copy a file (new fileId).

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `sourcePath` | string, absolute path in group |
| `destPath` | full new path, same group |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_COPY",
 "payload": {"groupId": 4, "sourcePath": "/reports/final.pdf", "destPath": "/backup/final.pdf"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_COPY", "ok": true,
 "payload": {"fileId": 96, "path": "/backup/final.pdf"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_FILE` | Expected a file, found a folder |
| `ALREADY_EXISTS` | Destination name is already used |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `STORAGE_FULL` | Not enough disk space |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_COPY", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### FILE_MOVE

Caller: Admin. Move a file.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `sourcePath` | string, absolute path in group |
| `destPath` | full new path, same group |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_MOVE",
 "payload": {"groupId": 4, "sourcePath": "/reports/final.pdf", "destPath": "/old/final.pdf"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_MOVE", "ok": true,
 "payload": {"fileId": 81, "path": "/old/final.pdf"}
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_ADMIN` | Caller is not the Group Admin |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_FILE` | Expected a file, found a folder |
| `ALREADY_EXISTS` | Destination name is already used |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_MOVE", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

## File transfer

### FILE_UPLOAD_INIT

Caller: Member. Open an upload staging file.

Success: client sends 0x01 chunks, then FILE_UPLOAD_FINISH.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `path` | string, absolute path in group |
| `fileSize` | int64 >= 0 (bytes) |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_UPLOAD_INIT",
 "payload": {"groupId": 4, "path": "/reports/final.pdf", "fileSize": 1048576}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_UPLOAD_INIT", "ok": true,
 "payload": {
  "transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d", "chunkSize": 32768,
  "nextOffset": 0
 }
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_DIRECTORY` | Expected a folder, found a file |
| `ALREADY_EXISTS` | Destination name is already used |
| `TRANSFER_IN_PROGRESS` | Connection already has an active transfer |
| `STORAGE_FULL` | Not enough disk space |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_UPLOAD_INIT", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

### FILE_UPLOAD_FINISH

Caller: Member. Verify and publish; the only time the hash is sent.

Response does not echo the hash. LOCK_CONFLICT keeps the staging file: resend FINISH.

| Request field | Type / constraint |
| --- | --- |
| `transferId` | UUID string |
| `sha256` | 64 lowercase hex chars |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_UPLOAD_FINISH",
 "payload": {
  "transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d",
  "sha256": "9f86d081884c7d65...0f00a08"
 }
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_UPLOAD_FINISH", "ok": true,
 "payload": {"fileId": 81, "path": "/reports/final.pdf", "size": 1048576}
}
```

| Error code | Returned when |
| --- | --- |
| `TRANSFER_NOT_FOUND` | transferId is unknown or not owned by this connection |
| `SIZE_MISMATCH` | Received bytes differ from fileSize; upload discarded |
| `HASH_MISMATCH` | SHA-256 differs; upload discarded |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `ALREADY_EXISTS` | Destination name is already used |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `STORAGE_FULL` | Not enough disk space |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_UPLOAD_FINISH", "ok": false,
 "error": {"code": "TRANSFER_NOT_FOUND", "message": "Transfer does not exist."}
}
```

### FILE_UPLOAD_ABORT

Caller: Member. Cancel and discard an upload.

| Request field | Type / constraint |
| --- | --- |
| `transferId` | UUID string |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_UPLOAD_ABORT",
 "payload": {"transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d"}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_UPLOAD_ABORT", "ok": true,
 "payload": {"transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d", "aborted": true}
}
```

| Error code | Returned when |
| --- | --- |
| `TRANSFER_NOT_FOUND` | transferId is unknown or not owned by this connection |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_UPLOAD_ABORT", "ok": false,
 "error": {"code": "TRANSFER_NOT_FOUND", "message": "Transfer does not exist."}
}
```

### FILE_DOWNLOAD_INIT

Caller: Member. Start (offset 0) or resume (offset > 0) a download.

No hash here. Chunks follow from offset, then event FILE_DOWNLOAD_COMPLETE.

| Request field | Type / constraint |
| --- | --- |
| `groupId` | int > 0 |
| `filePath` | string, absolute path in group |
| `offset` | int64 >= 0, optional (0) |
| `fileId` | int, required if offset > 0 |

Request:

```json
{
 "v": 1, "kind": "REQUEST", "reqId": "r17", "cmd": "FILE_DOWNLOAD_INIT",
 "payload": {"groupId": 4, "filePath": "/reports/final.pdf", "offset": 524288, "fileId": 81}
}
```

Success:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_DOWNLOAD_INIT", "ok": true,
 "payload": {
  "transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d", "fileId": 81, "fileSize": 1048576,
  "offset": 524288, "chunkSize": 32768
 }
}
```

| Error code | Returned when |
| --- | --- |
| `GROUP_NOT_FOUND` | No group with this groupId |
| `FORBIDDEN_NOT_MEMBER` | Caller is not a member of the group |
| `INVALID_PATH` | Path is malformed, escapes the group root, or targets the root |
| `NOT_FOUND` | Path (or its parent folder) does not exist |
| `NOT_A_FILE` | Expected a file, found a folder |
| `FILE_CHANGED` | Path now holds a different file than fileId; restart at 0 |
| `INVALID_OFFSET` | offset is greater than the file size |
| `TRANSFER_IN_PROGRESS` | Connection already has an active transfer |
| `LOCK_CONFLICT` | Group lock is held by another operation; retry later |
| `BAD_REQUEST` | Missing field, wrong type, or value outside its constraint |
| `UNAUTHENTICATED` | Command needs a logged-in connection |
| `INTERNAL_ERROR` | Unexpected server or disk failure; nothing was changed |

Error example:

```json
{
 "v": 1, "kind": "RESPONSE", "reqId": "r17", "cmd": "FILE_DOWNLOAD_INIT", "ok": false,
 "error": {"code": "GROUP_NOT_FOUND", "message": "Group does not exist."}
}
```

## Chunk errors (`TRANSFER_ABORTED`)

| Code | When |
| --- | --- |
| `TRANSFER_NOT_FOUND` | Unknown or foreign UUID |
| `OFFSET_MISMATCH` | offset != next expected byte |
| `SIZE_EXCEEDED` | offset + chunkLen > fileSize |
| `STORAGE_FULL` | Disk full while writing |
| `INTERNAL_ERROR` | Read or write failure |
| `TRANSFER_TIMEOUT` | No chunk received for 60 seconds |

## Protocol errors (`PROTOCOL_ERROR`)

| Code | When |
| --- | --- |
| `INVALID_LENGTH` | N < 1 or N > 1,048,576 |
| `UNKNOWN_FRAME_TYPE` | Type is not 0x00 or 0x01 |
| `MALFORMED_CHUNK` | ChunkLen not 1..32768 or N != 29 + ChunkLen |
| `MALFORMED_JSON` | Payload is not valid UTF-8 JSON |
| `INVALID_ENVELOPE` | Not a REQUEST, missing reqId/cmd, or unknown field |
| `UNSUPPORTED_VERSION` | v is not 1 |

## Server push events

### JOIN_REQUESTED

Sent to: Group Admin.

```json
{
 "v": 1, "kind": "EVENT", "event": "JOIN_REQUESTED",
 "payload": {"joinRequestId": 55, "groupId": 4, "username": "bob"}
}
```

### JOIN_ACCEPTED

Sent to: Applicant.

```json
{
 "v": 1, "kind": "EVENT", "event": "JOIN_ACCEPTED",
 "payload": {"joinRequestId": 55, "groupId": 4}
}
```

### JOIN_REJECTED

Sent to: Applicant.

```json
{
 "v": 1, "kind": "EVENT", "event": "JOIN_REJECTED",
 "payload": {"joinRequestId": 55, "groupId": 4}
}
```

### INVITED

Sent to: Invitee.

```json
{
 "v": 1, "kind": "EVENT", "event": "INVITED",
 "payload": {"inviteId": 12, "groupId": 4, "invitedBy": "alice"}
}
```

### INVITE_ANSWERED

Sent to: Group Admin.

```json
{
 "v": 1, "kind": "EVENT", "event": "INVITE_ANSWERED",
 "payload": {"inviteId": 12, "groupId": 4, "username": "carol", "status": "ACCEPTED"}
}
```

### MEMBER_LEFT

Sent to: Group Admin.

```json
{
 "v": 1, "kind": "EVENT", "event": "MEMBER_LEFT",
 "payload": {"groupId": 4, "userId": 2, "username": "bob"}
}
```

### MEMBER_REMOVED

Sent to: Removed user.

```json
{
 "v": 1, "kind": "EVENT", "event": "MEMBER_REMOVED",
 "payload": {"groupId": 4, "byUser": "alice"}
}
```

### GROUP_FILE_ADDED

Sent to: Group members.

```json
{
 "v": 1, "kind": "EVENT", "event": "GROUP_FILE_ADDED",
 "payload": {"groupId": 4, "path": "/reports/final.pdf", "byUser": "bob"}
}
```

### GROUP_ITEM_CHANGED

Sent to: Group members.

```json
{
 "v": 1, "kind": "EVENT", "event": "GROUP_ITEM_CHANGED",
 "payload": {
  "groupId": 4, "action": "MOVED", "oldPath": "/a.txt", "path": "/b/a.txt",
  "byUser": "alice"
 }
}
```

### FILE_DOWNLOAD_COMPLETE

Sent to: Downloader.

```json
{
 "v": 1, "kind": "EVENT", "event": "FILE_DOWNLOAD_COMPLETE",
 "payload": {
  "transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d",
  "sha256": "9f86d081884c7d65...0f00a08"
 }
}
```

### TRANSFER_ABORTED

Sent to: Transfer owner.

```json
{
 "v": 1, "kind": "EVENT", "event": "TRANSFER_ABORTED",
 "payload": {
  "transferId": "9b1deb4d-3b7d-4bad-9bdd-2b0d7b3dcb6d", "code": "OFFSET_MISMATCH",
  "message": "Unexpected chunk offset."
 }
}
```

### PROTOCOL_ERROR

Sent to: Offending peer.

```json
{
 "v": 1, "kind": "EVENT", "event": "PROTOCOL_ERROR",
 "payload": {"code": "INVALID_LENGTH", "message": "Length N out of bounds."}
}
```
