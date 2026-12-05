from __future__ import annotations

import hashlib
import json
import uuid

import pytest

from protocol.wire import (
    MAX_CHUNK_LEN,
    TYPE_BINARY_CHUNK,
    TYPE_JSON,
    RawWireClient,
    pack_binary_chunk,
    pack_json_frame,
)

pytestmark = pytest.mark.protocol

_EXPECTED_OK_KEYS = {"v", "kind", "reqId", "cmd", "ok", "payload"}
_EXPECTED_ERR_KEYS = {"v", "kind", "reqId", "cmd", "ok", "error"}


def _assert_ok(env: dict, cmd: str, req_id: str | None = None) -> dict:
    assert set(env.keys()) == _EXPECTED_OK_KEYS
    assert "error" not in env
    assert "event" not in env
    assert env["v"] == 1
    assert env["kind"] == "RESPONSE"
    assert env["cmd"] == cmd
    assert env["ok"] is True
    if req_id is not None:
        assert env["reqId"] == req_id
    assert isinstance(env["payload"], dict)
    return env["payload"]


def _assert_err(env: dict, cmd: str, code: str, req_id: str | None = None) -> dict:
    assert set(env.keys()) == _EXPECTED_ERR_KEYS
    assert "payload" not in env
    assert "event" not in env
    assert env["v"] == 1
    assert env["kind"] == "RESPONSE"
    assert env["cmd"] == cmd
    assert env["ok"] is False
    if req_id is not None:
        assert env["reqId"] == req_id
    assert env["error"]["code"] == code
    assert isinstance(env["error"]["message"], str)
    assert env["error"]["message"]
    return env["error"]


def _recv_event(client: RawWireClient, expected_event: str, timeout: float = 3.0) -> dict:
    frame = client.recv_raw_frame(timeout=timeout)
    assert frame.frame_type == TYPE_JSON
    env = json.loads(frame.raw_payload.decode("utf-8"))
    assert env["v"] == 1
    assert env["kind"] == "EVENT"
    assert env["event"] == expected_event
    assert "reqId" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert isinstance(env["payload"], dict)
    return env["payload"]


def _register_and_login(client: RawWireClient, username: str, password: str = "pass1234") -> dict:
    _assert_ok(
        client.request(
            "AUTH_REGISTER",
            {"username": username, "password": password, "fullName": username.capitalize()},
            req_id=f"reg-{username}",
        ),
        "AUTH_REGISTER",
        f"reg-{username}",
    )
    return _assert_ok(
        client.request(
            "AUTH_LOGIN",
            {"username": username, "password": password},
            req_id=f"login-{username}",
        ),
        "AUTH_LOGIN",
        f"login-{username}",
    )


def _create_group_and_admit(
    admin: RawWireClient,
    group_name: str,
    members: list[RawWireClient] | None = None,
) -> int:
    group = _assert_ok(
        admin.request("GROUP_CREATE", {"groupName": group_name, "description": f"{group_name} desc"}),
        "GROUP_CREATE",
    )
    gid = group["groupId"]
    for member in members or []:
        join_resp = _assert_ok(
            member.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "join"}),
            "GROUP_JOIN_REQ",
        )
        _recv_event(admin, "JOIN_REQUESTED")
        _assert_ok(
            admin.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": join_resp["joinRequestId"], "decision": "ACCEPT"},
            ),
            "GROUP_JOIN_REVIEW",
        )
        _recv_event(member, "JOIN_ACCEPTED")
    return gid


def _upload_raw(
    client: RawWireClient,
    group_id: int,
    path: str,
    data: bytes,
    chunk_size: int = MAX_CHUNK_LEN,
) -> tuple[uuid.UUID, dict]:
    init_resp = _assert_ok(
        client.request(
            "FILE_UPLOAD_INIT",
            {"groupId": group_id, "path": path, "fileSize": len(data)},
        ),
        "FILE_UPLOAD_INIT",
    )
    assert init_resp["chunkSize"] == MAX_CHUNK_LEN
    assert init_resp["nextOffset"] == 0
    transfer_id = uuid.UUID(init_resp["transferId"])

    offset = 0
    while offset < len(data):
        part = data[offset : offset + chunk_size]
        client.send_raw(pack_binary_chunk(transfer_id, offset, part))
        offset += len(part)

    sha256_hex = hashlib.sha256(data).hexdigest()
    finish_resp = _assert_ok(
        client.request(
            "FILE_UPLOAD_FINISH",
            {"transferId": str(transfer_id), "sha256": sha256_hex},
        ),
        "FILE_UPLOAD_FINISH",
    )
    return transfer_id, finish_resp


def _drain_download_chunks(
    client: RawWireClient,
    transfer_id: uuid.UUID,
    start_offset: int,
    total_size: int,
    already_received: list[bytes] | None = None,
    timeout: float = 5.0,
) -> bytes:
    parts: list[bytes] = list(already_received or [])
    expected_offset = start_offset + sum(len(p) for p in parts)

    while expected_offset < total_size:
        frame = client.recv_raw_frame(timeout=timeout)
        assert frame.frame_type == TYPE_BINARY_CHUNK
        assert frame.raw_payload[:16] == transfer_id.bytes
        chunk = client.parse_binary_chunk(frame)
        assert chunk.transfer_id == transfer_id
        assert chunk.offset == expected_offset
        assert 1 <= chunk.chunk_len <= MAX_CHUNK_LEN
        assert len(chunk.data) == chunk.chunk_len
        parts.append(chunk.data)
        expected_offset += chunk.chunk_len

    assert expected_offset == total_size
    return b"".join(parts)


def _sync_barrier(client: RawWireClient, req_id: str = "barrier-ping") -> None:
    """Confirm the server finished any prior post-response stream task on this socket."""
    pong = _assert_ok(
        client.request("HEARTBEAT_PING", {"timestamp": 1}, req_id=req_id),
        "HEARTBEAT_PING",
        req_id,
    )
    assert pong["pong"] is True


def _make_pattern_bytes(length: int) -> bytes:
    seed = b"0123456789ABCDEF-antigravity-ltv-payload-"
    repeats = (length // len(seed)) + 1
    return (seed * repeats)[:length]


def test_directory_listing_info_and_path_traversal_probes(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member,
    ):
        _register_and_login(admin, "dir_admin")
        _register_and_login(member, "dir_member")
        gid = _create_group_and_admit(admin, "fs-group", [member])

        # Root and nested DIR_CREATE (admin and regular member).
        docs = _assert_ok(
            admin.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "docs"}),
            "DIR_CREATE",
        )
        assert docs["groupId"] == gid
        assert docs["path"] == "/docs"
        assert docs["dirName"] == "docs"
        assert docs["author"] == "dir_admin"
        assert isinstance(docs["modified"], int)
        _recv_event(member, "GROUP_DIR_CREATED")

        empty_dir = _assert_ok(
            admin.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "archive"}),
            "DIR_CREATE",
        )
        assert empty_dir["path"] == "/archive"
        _recv_event(member, "GROUP_DIR_CREATED")

        nested = _assert_ok(
            member.request("DIR_CREATE", {"groupId": gid, "parentPath": "/docs", "dirName": "sub"}),
            "DIR_CREATE",
        )
        assert nested["path"] == "/docs/sub"
        assert nested["dirName"] == "sub"
        assert nested["author"] == "dir_member"
        evt = _recv_event(admin, "GROUP_DIR_CREATED")
        assert evt == {"groupId": gid, "path": "/docs/sub", "byUser": "dir_member"}

        # Duplicate DIR_CREATE -> ALREADY_EXISTS.
        _assert_err(
            member.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "docs"}),
            "DIR_CREATE",
            "ALREADY_EXISTS",
        )

        # Seed files in root and nested directory.
        root_bytes = b"root-readme-content"
        nested_bytes = b"nested-binary-data-123456"
        _upload_raw(admin, gid, "/zebra.txt", root_bytes)
        _recv_event(member, "GROUP_FILE_ADDED")
        _upload_raw(member, gid, "/docs/sub/note.bin", nested_bytes)
        _recv_event(admin, "GROUP_FILE_ADDED")

        # DIR_LIST on root (dirs first alphabetically, then files).
        root_listing = _assert_ok(
            member.request("DIR_LIST", {"groupId": gid, "dirPath": "/"}),
            "DIR_LIST",
        )
        assert root_listing["groupId"] == gid
        assert root_listing["dirPath"] == "/"
        assert [(e["name"], e["isDir"]) for e in root_listing["entries"]] == [
            ("archive", True),
            ("docs", True),
            ("zebra.txt", False),
        ]
        file_entry = root_listing["entries"][2]
        assert file_entry["size"] == len(root_bytes)
        assert file_entry["author"] == "dir_admin"
        assert isinstance(file_entry["modified"], int)

        # DIR_LIST on nested directory.
        sub_listing = _assert_ok(
            admin.request("DIR_LIST", {"groupId": gid, "dirPath": "/docs/sub"}),
            "DIR_LIST",
        )
        assert sub_listing["dirPath"] == "/docs/sub"
        assert len(sub_listing["entries"]) == 1
        assert sub_listing["entries"][0]["name"] == "note.bin"
        assert sub_listing["entries"][0]["isDir"] is False
        assert sub_listing["entries"][0]["size"] == len(nested_bytes)
        assert sub_listing["entries"][0]["author"] == "dir_member"

        # FILE_INFO on root and nested files.
        info = _assert_ok(
            member.request("FILE_INFO", {"groupId": gid, "filePath": "/docs/sub/note.bin"}),
            "FILE_INFO",
        )
        assert info["groupId"] == gid
        assert info["path"] == "/docs/sub/note.bin"
        assert info["size"] == len(nested_bytes)
        assert info["sha256"] == hashlib.sha256(nested_bytes).hexdigest()
        assert info["author"] == "dir_member"
        assert isinstance(info["timestamp"], int)

        # Path traversal & illegal path/segment probes -> INVALID_PATH.
        traversal_probes = [
            "../etc/passwd",
            "/docs/../../etc/passwd",
            "/a/\x00b",
            "/a\\b",
        ]
        for bad_path in traversal_probes:
            _assert_err(member.request("DIR_LIST", {"groupId": gid, "dirPath": bad_path}), "DIR_LIST", "INVALID_PATH")
            _assert_err(member.request("FILE_INFO", {"groupId": gid, "filePath": bad_path}), "FILE_INFO", "INVALID_PATH")
            _assert_err(
                member.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": bad_path, "fileSize": 4}),
                "FILE_UPLOAD_INIT",
                "INVALID_PATH",
            )
            _assert_err(
                member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": bad_path}),
                "FILE_DOWNLOAD_INIT",
                "INVALID_PATH",
            )
            _assert_err(
                member.request("DIR_CREATE", {"groupId": gid, "parentPath": bad_path, "dirName": "ok"}),
                "DIR_CREATE",
                "INVALID_PATH",
            )

        # Empty/invalid segment probes -> INVALID_PATH.
        for bad_name in ("", "   ", ".", "..", "a/b", "a\\b", "bad\x00name"):
            _assert_err(
                member.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": bad_name}),
                "DIR_CREATE",
                "INVALID_PATH",
            )
            _assert_err(
                admin.request("FILE_RENAME", {"groupId": gid, "filePath": "/zebra.txt", "newName": bad_name}),
                "FILE_RENAME",
                "INVALID_PATH",
            )
            _assert_err(
                admin.request("DIR_RENAME", {"groupId": gid, "path": "/docs", "newName": bad_name}),
                "DIR_RENAME",
                "INVALID_PATH",
            )

        for empty_target in ("", "/", "///"):
            _assert_err(
                member.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": empty_target, "fileSize": 1}),
                "FILE_UPLOAD_INIT",
                "INVALID_PATH",
            )

        # Semantic path-type / missing-entry errors.
        _assert_err(member.request("DIR_LIST", {"groupId": gid, "dirPath": "/missing"}), "DIR_LIST", "NOT_FOUND")
        _assert_err(member.request("DIR_LIST", {"groupId": gid, "dirPath": "/zebra.txt"}), "DIR_LIST", "BAD_REQUEST")
        _assert_err(member.request("FILE_INFO", {"groupId": gid, "filePath": "/"}), "FILE_INFO", "BAD_REQUEST")
        _assert_err(member.request("FILE_INFO", {"groupId": gid, "filePath": "/docs"}), "FILE_INFO", "BAD_REQUEST")
        _assert_err(member.request("FILE_INFO", {"groupId": gid, "filePath": "/missing.bin"}), "FILE_INFO", "NOT_FOUND")
        _assert_err(
            member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/missing.bin"}),
            "FILE_DOWNLOAD_INIT",
            "NOT_FOUND",
        )
        _assert_err(
            member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/"}),
            "FILE_DOWNLOAD_INIT",
            "BAD_REQUEST",
        )
        _assert_err(
            member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/docs"}),
            "FILE_DOWNLOAD_INIT",
            "BAD_REQUEST",
        )


def test_raw_binary_upload_and_download_roundtrip(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member_up,
        RawWireClient(server.host, server.port).connect() as member_dl,
    ):
        _register_and_login(admin, "xfer_admin")
        _register_and_login(member_up, "xfer_mem1")
        _register_and_login(member_dl, "xfer_mem2")
        gid = _create_group_and_admit(admin, "xfer-group", [member_up, member_dl])

        # Multi-chunk (>64KB) upload by regular member.
        payload = _make_pattern_bytes(80_000)
        expected_sha = hashlib.sha256(payload).hexdigest()
        _, fin = _upload_raw(member_up, gid, "/multi.bin", payload)
        assert fin["groupId"] == gid
        assert fin["path"] == "/multi.bin"
        assert fin["size"] == len(payload)
        assert fin["sha256"] == expected_sha
        assert fin["author"] == "xfer_mem1"
        assert isinstance(fin["modified"], int)

        for listener in (admin, member_dl):
            evt = _recv_event(listener, "GROUP_FILE_ADDED")
            assert evt == {
                "groupId": gid,
                "path": "/multi.bin",
                "byUser": "xfer_mem1",
                "size": len(payload),
                "sha256": expected_sha,
            }

        # Full download from offset=0 by regular member.
        dl_init = _assert_ok(
            member_dl.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/multi.bin", "offset": 0}),
            "FILE_DOWNLOAD_INIT",
        )
        tid_full = uuid.UUID(dl_init["transferId"])
        assert dl_init["fileSize"] == len(payload)
        assert dl_init["sha256"] == expected_sha
        assert dl_init["offset"] == 0

        downloaded = _drain_download_chunks(member_dl, tid_full, 0, len(payload))
        assert downloaded == payload
        assert hashlib.sha256(downloaded).hexdigest() == expected_sha

        # Mid-file download from offset=35000.
        resume_offset = 35_000
        dl_mid = _assert_ok(
            member_dl.request(
                "FILE_DOWNLOAD_INIT",
                {"groupId": gid, "filePath": "/multi.bin", "offset": resume_offset},
            ),
            "FILE_DOWNLOAD_INIT",
        )
        tid_mid = uuid.UUID(dl_mid["transferId"])
        assert dl_mid["fileSize"] == len(payload)
        assert dl_mid["offset"] == resume_offset
        resumed = _drain_download_chunks(member_dl, tid_mid, resume_offset, len(payload))
        assert resumed == payload[resume_offset:]
        assert hashlib.sha256(resumed).hexdigest() == hashlib.sha256(payload[resume_offset:]).hexdigest()

        # Download at offset == fileSize -> 0 chunks streamed (next frame is HEARTBEAT_PING response).
        dl_eof = _assert_ok(
            member_dl.request(
                "FILE_DOWNLOAD_INIT",
                {"groupId": gid, "filePath": "/multi.bin", "offset": len(payload)},
            ),
            "FILE_DOWNLOAD_INIT",
        )
        assert dl_eof["offset"] == len(payload)
        _sync_barrier(member_dl, "after-eof-dl")

        # Invalid download offsets -> INVALID_OFFSET.
        _assert_err(
            member_dl.request(
                "FILE_DOWNLOAD_INIT",
                {"groupId": gid, "filePath": "/multi.bin", "offset": len(payload) + 1},
            ),
            "FILE_DOWNLOAD_INIT",
            "INVALID_OFFSET",
        )
        _assert_err(
            member_dl.request(
                "FILE_DOWNLOAD_INIT",
                {"groupId": gid, "filePath": "/multi.bin", "offset": -1},
            ),
            "FILE_DOWNLOAD_INIT",
            "INVALID_OFFSET",
        )

        # 0-byte upload & download (0 binary chunks in both directions).
        empty_sha = hashlib.sha256(b"").hexdigest()
        _, empty_fin = _upload_raw(member_up, gid, "/empty.bin", b"")
        assert empty_fin["size"] == 0
        assert empty_fin["sha256"] == empty_sha
        for listener in (admin, member_dl):
            evt = _recv_event(listener, "GROUP_FILE_ADDED")
            assert evt["path"] == "/empty.bin"
            assert evt["size"] == 0

        empty_dl = _assert_ok(
            member_dl.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/empty.bin"}),
            "FILE_DOWNLOAD_INIT",
        )
        assert empty_dl["fileSize"] == 0
        assert empty_dl["offset"] == 0
        assert empty_dl["sha256"] == empty_sha
        _sync_barrier(member_dl, "after-zero-dl")


def test_raw_upload_fragmentation_and_concatenation(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as watcher,
    ):
        _register_and_login(admin, "frag_admin")
        _register_and_login(watcher, "frag_watch")
        gid = _create_group_and_admit(admin, "frag-group", [watcher])

        # 1) 1-byte fragmented Type 0x01 upload frame.
        frag_data = _make_pattern_bytes(192)
        frag_sha = hashlib.sha256(frag_data).hexdigest()
        init_frag = _assert_ok(
            admin.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/frag.bin", "fileSize": len(frag_data)}),
            "FILE_UPLOAD_INIT",
        )
        tid_frag = uuid.UUID(init_frag["transferId"])
        frag_frame = pack_binary_chunk(tid_frag, 0, frag_data)
        admin.send_fragmented(frag_frame, [1] * len(frag_frame))
        fin_frag = _assert_ok(
            admin.request("FILE_UPLOAD_FINISH", {"transferId": str(tid_frag), "sha256": frag_sha}),
            "FILE_UPLOAD_FINISH",
        )
        assert fin_frag["size"] == len(frag_data)
        assert _recv_event(watcher, "GROUP_FILE_ADDED")["path"] == "/frag.bin"

        dl_frag = _assert_ok(
            watcher.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/frag.bin"}),
            "FILE_DOWNLOAD_INIT",
        )
        assert _drain_download_chunks(watcher, uuid.UUID(dl_frag["transferId"]), 0, len(frag_data)) == frag_data

        # 2) Concatenated DIR_CREATE + FILE_UPLOAD_INIT followed by concatenated chunks + FILE_UPLOAD_FINISH.
        concat_data = _make_pattern_bytes(40_000)
        concat_sha = hashlib.sha256(concat_data).hexdigest()

        admin.send_concatenated(
            [
                pack_json_frame(
                    {
                        "v": 1,
                        "kind": "REQUEST",
                        "reqId": "c-dir",
                        "cmd": "DIR_CREATE",
                        "payload": {"groupId": gid, "parentPath": "/", "dirName": "pipelined"},
                    }
                ),
                pack_json_frame(
                    {
                        "v": 1,
                        "kind": "REQUEST",
                        "reqId": "c-init",
                        "cmd": "FILE_UPLOAD_INIT",
                        "payload": {"groupId": gid, "path": "/pipelined/joined.bin", "fileSize": len(concat_data)},
                    }
                ),
            ]
        )
        _assert_ok(admin.parse_json_envelope(admin.recv_raw_frame()), "DIR_CREATE", "c-dir")
        init_concat = _assert_ok(admin.parse_json_envelope(admin.recv_raw_frame()), "FILE_UPLOAD_INIT", "c-init")
        tid_concat = uuid.UUID(init_concat["transferId"])
        assert _recv_event(watcher, "GROUP_DIR_CREATED")["path"] == "/pipelined"

        chunk_a = concat_data[:MAX_CHUNK_LEN]
        chunk_b = concat_data[MAX_CHUNK_LEN:]
        admin.send_concatenated(
            [
                pack_binary_chunk(tid_concat, 0, chunk_a),
                pack_binary_chunk(tid_concat, MAX_CHUNK_LEN, chunk_b),
                pack_json_frame(
                    {
                        "v": 1,
                        "kind": "REQUEST",
                        "reqId": "c-fin",
                        "cmd": "FILE_UPLOAD_FINISH",
                        "payload": {"transferId": str(tid_concat), "sha256": concat_sha},
                    }
                ),
            ]
        )
        fin_concat = _assert_ok(
            admin.parse_json_envelope(admin.recv_raw_frame()),
            "FILE_UPLOAD_FINISH",
            "c-fin",
        )
        assert fin_concat["path"] == "/pipelined/joined.bin"
        assert fin_concat["size"] == len(concat_data)
        assert _recv_event(watcher, "GROUP_FILE_ADDED")["path"] == "/pipelined/joined.bin"

        dl_concat = _assert_ok(
            watcher.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/pipelined/joined.bin"}),
            "FILE_DOWNLOAD_INIT",
        )
        assert (
            _drain_download_chunks(watcher, uuid.UUID(dl_concat["transferId"]), 0, len(concat_data))
            == concat_data
        )


def test_raw_upload_error_paths_and_abort(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _register_and_login(client, "err_user")
        gid = _create_group_and_admit(client, "err-group")

        # Unexpected 0x01 while authenticated with no active upload -> INVALID_TRANSFER.
        client.send_raw(pack_binary_chunk(uuid.uuid4(), 0, b"stray"))
        stray_err = client.parse_json_envelope(client.recv_raw_frame())
        _assert_err(stray_err, "BINARY_CHUNK", "INVALID_TRANSFER", "n/a")

        # Seed existing file and verify duplicate target -> ALREADY_EXISTS.
        _upload_raw(client, gid, "/existing.bin", b"already-here")
        _assert_err(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/existing.bin", "fileSize": 5}),
            "FILE_UPLOAD_INIT",
            "ALREADY_EXISTS",
        )

        # Start active transfer -> second FILE_UPLOAD_INIT or FILE_DOWNLOAD_INIT -> TRANSFER_IN_PROGRESS.
        init_one = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/in_flight.bin", "fileSize": 100}),
            "FILE_UPLOAD_INIT",
        )
        tid_one = uuid.UUID(init_one["transferId"])

        _assert_err(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/other.bin", "fileSize": 10}),
            "FILE_UPLOAD_INIT",
            "TRANSFER_IN_PROGRESS",
        )
        _assert_err(
            client.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/existing.bin"}),
            "FILE_DOWNLOAD_INIT",
            "TRANSFER_IN_PROGRESS",
        )

        # Gap offset on 0x01 chunk -> INVALID_OFFSET.
        client.send_raw(pack_binary_chunk(tid_one, 10, b"gap"))
        gap_err = client.parse_json_envelope(client.recv_raw_frame())
        _assert_err(gap_err, "BINARY_CHUNK", "INVALID_OFFSET", "n/a")

        # FILE_UPLOAD_ABORT cleans up active transfer; subsequent chunk/finish fail with INVALID_TRANSFER.
        abort_ok = _assert_ok(
            client.request("FILE_UPLOAD_ABORT", {"transferId": str(tid_one)}),
            "FILE_UPLOAD_ABORT",
        )
        assert abort_ok == {"transferId": str(tid_one), "aborted": True}

        client.send_raw(pack_binary_chunk(tid_one, 0, b"late"))
        _assert_err(client.parse_json_envelope(client.recv_raw_frame()), "BINARY_CHUNK", "INVALID_TRANSFER", "n/a")
        _assert_err(
            client.request(
                "FILE_UPLOAD_FINISH",
                {"transferId": str(tid_one), "sha256": hashlib.sha256(b"").hexdigest()},
            ),
            "FILE_UPLOAD_FINISH",
            "INVALID_TRANSFER",
        )
        _assert_err(
            client.request("FILE_INFO", {"groupId": gid, "filePath": "/in_flight.bin"}),
            "FILE_INFO",
            "NOT_FOUND",
        )

        # SIZE_MISMATCH (fewer bytes than declared).
        init_short = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/short.bin", "fileSize": 64}),
            "FILE_UPLOAD_INIT",
        )
        tid_short = uuid.UUID(init_short["transferId"])
        client.send_raw(pack_binary_chunk(tid_short, 0, b"a" * 32))
        _assert_err(
            client.request(
                "FILE_UPLOAD_FINISH",
                {"transferId": str(tid_short), "sha256": hashlib.sha256(b"a" * 64).hexdigest()},
            ),
            "FILE_UPLOAD_FINISH",
            "SIZE_MISMATCH",
        )
        _assert_err(
            client.request("FILE_INFO", {"groupId": gid, "filePath": "/short.bin"}),
            "FILE_INFO",
            "NOT_FOUND",
        )

        # SIZE_MISMATCH (chunk exceeds declared fileSize).
        init_over = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/over.bin", "fileSize": 8}),
            "FILE_UPLOAD_INIT",
        )
        tid_over = uuid.UUID(init_over["transferId"])
        client.send_raw(pack_binary_chunk(tid_over, 0, b"0123456789"))
        _assert_err(client.parse_json_envelope(client.recv_raw_frame()), "BINARY_CHUNK", "SIZE_MISMATCH", "n/a")
        _assert_ok(client.request("FILE_UPLOAD_ABORT", {"transferId": str(tid_over)}), "FILE_UPLOAD_ABORT")

        # HASH_MISMATCH on FILE_UPLOAD_FINISH.
        body = b"hash-mismatch-payload-32-bytes!!"
        init_hash = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/badhash.bin", "fileSize": len(body)}),
            "FILE_UPLOAD_INIT",
        )
        tid_hash = uuid.UUID(init_hash["transferId"])
        client.send_raw(pack_binary_chunk(tid_hash, 0, body))
        wrong_sha = "0" * 64
        _assert_err(
            client.request("FILE_UPLOAD_FINISH", {"transferId": str(tid_hash), "sha256": wrong_sha}),
            "FILE_UPLOAD_FINISH",
            "HASH_MISMATCH",
        )
        _assert_err(
            client.request("FILE_INFO", {"groupId": gid, "filePath": "/badhash.bin"}),
            "FILE_INFO",
            "NOT_FOUND",
        )


def test_admin_rename_delete_and_broadcast_events(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member,
    ):
        _register_and_login(admin, "mgr_admin")
        _register_and_login(member, "mgr_member")
        gid = _create_group_and_admit(admin, "mgr-group", [member])

        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "folder"}), "DIR_CREATE")
        _recv_event(member, "GROUP_DIR_CREATED")
        _assert_ok(
            admin.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "empty_dir"}),
            "DIR_CREATE",
        )
        _recv_event(member, "GROUP_DIR_CREATED")

        _upload_raw(admin, gid, "/notes.txt", b"note-body")
        _recv_event(member, "GROUP_FILE_ADDED")
        _upload_raw(admin, gid, "/keep.txt", b"keep-body")
        _recv_event(member, "GROUP_FILE_ADDED")
        _upload_raw(member, gid, "/folder/sub.txt", b"sub-body")
        _recv_event(admin, "GROUP_FILE_ADDED")

        # FILE_RENAME + GROUP_FILE_RENAMED
        f_ren = _assert_ok(
            admin.request("FILE_RENAME", {"groupId": gid, "filePath": "/notes.txt", "newName": "notes_v2.txt"}),
            "FILE_RENAME",
        )
        assert f_ren["groupId"] == gid
        assert f_ren["oldPath"] == "/notes.txt"
        assert f_ren["newPath"] == "/notes_v2.txt"
        assert isinstance(f_ren["modified"], int)
        assert _recv_event(member, "GROUP_FILE_RENAMED") == {
            "groupId": gid,
            "oldPath": "/notes.txt",
            "newPath": "/notes_v2.txt",
            "byUser": "mgr_admin",
        }
        _assert_err(
            admin.request("FILE_RENAME", {"groupId": gid, "filePath": "/keep.txt", "newName": "notes_v2.txt"}),
            "FILE_RENAME",
            "ALREADY_EXISTS",
        )
        _assert_err(member.request("FILE_INFO", {"groupId": gid, "filePath": "/notes.txt"}), "FILE_INFO", "NOT_FOUND")
        _assert_ok(member.request("FILE_INFO", {"groupId": gid, "filePath": "/notes_v2.txt"}), "FILE_INFO")

        # DIR_RENAME + GROUP_DIR_RENAMED (nested entries move with parent and preserve author).
        d_ren = _assert_ok(
            admin.request("DIR_RENAME", {"groupId": gid, "path": "/folder", "newName": "folder_v2"}),
            "DIR_RENAME",
        )
        assert d_ren["oldPath"] == "/folder"
        assert d_ren["newPath"] == "/folder_v2"
        assert _recv_event(member, "GROUP_DIR_RENAMED") == {
            "groupId": gid,
            "oldPath": "/folder",
            "newPath": "/folder_v2",
            "byUser": "mgr_admin",
        }
        _assert_err(member.request("FILE_INFO", {"groupId": gid, "filePath": "/folder/sub.txt"}), "FILE_INFO", "NOT_FOUND")
        moved_info = _assert_ok(
            member.request("FILE_INFO", {"groupId": gid, "filePath": "/folder_v2/sub.txt"}),
            "FILE_INFO",
        )
        assert moved_info["author"] == "mgr_member"

        # FILE_DELETE + GROUP_FILE_DELETED
        f_del = _assert_ok(
            admin.request("FILE_DELETE", {"groupId": gid, "filePath": "/notes_v2.txt"}),
            "FILE_DELETE",
        )
        assert f_del == {"groupId": gid, "path": "/notes_v2.txt", "deleted": True}
        assert _recv_event(member, "GROUP_FILE_DELETED") == {
            "groupId": gid,
            "path": "/notes_v2.txt",
            "byUser": "mgr_admin",
        }
        _assert_err(member.request("FILE_INFO", {"groupId": gid, "filePath": "/notes_v2.txt"}), "FILE_INFO", "NOT_FOUND")

        # Root '/' cannot be deleted; DIR_DELETE recursive=False fails on non-empty dir, succeeds on empty dir.
        _assert_err(
            admin.request("DIR_DELETE", {"groupId": gid, "path": "/", "recursive": True}),
            "DIR_DELETE",
            "BAD_REQUEST",
        )
        _assert_err(
            admin.request("DIR_DELETE", {"groupId": gid, "path": "/folder_v2", "recursive": False}),
            "DIR_DELETE",
            "BAD_REQUEST",
        )
        d_del_empty = _assert_ok(
            admin.request("DIR_DELETE", {"groupId": gid, "path": "/empty_dir", "recursive": False}),
            "DIR_DELETE",
        )
        assert d_del_empty["path"] == "/empty_dir"
        assert d_del_empty["deleted"] is True
        assert _recv_event(member, "GROUP_DIR_DELETED") == {
            "groupId": gid,
            "path": "/empty_dir",
            "recursive": False,
            "byUser": "mgr_admin",
        }

        # DIR_DELETE recursive=True deletes non-empty dir and nested entries.
        d_del_rec = _assert_ok(
            admin.request("DIR_DELETE", {"groupId": gid, "path": "/folder_v2", "recursive": True}),
            "DIR_DELETE",
        )
        assert d_del_rec["path"] == "/folder_v2"
        assert d_del_rec["deleted"] is True
        assert d_del_rec["removedEntries"] >= 2
        assert _recv_event(member, "GROUP_DIR_DELETED") == {
            "groupId": gid,
            "path": "/folder_v2",
            "recursive": True,
            "byUser": "mgr_admin",
        }
        _assert_err(
            member.request("FILE_INFO", {"groupId": gid, "filePath": "/folder_v2/sub.txt"}),
            "FILE_INFO",
            "NOT_FOUND",
        )
        _assert_err(
            member.request("DIR_LIST", {"groupId": gid, "dirPath": "/folder_v2"}),
            "DIR_LIST",
            "NOT_FOUND",
        )


def test_lock_conflict_during_throttled_download_and_parallel_readers(server_factory) -> None:
    server = server_factory(chunk_delay_ms=80)
    with (
        RawWireClient(server.host, server.port).connect() as sock_b_admin,
        RawWireClient(server.host, server.port).connect() as sock_a_reader,
        RawWireClient(server.host, server.port).connect() as sock_c_reader,
    ):
        _register_and_login(sock_b_admin, "lock_admin")
        _register_and_login(sock_a_reader, "lock_reader1")
        _register_and_login(sock_c_reader, "lock_reader2")
        gid = _create_group_and_admit(sock_b_admin, "lock-group", [sock_a_reader, sock_c_reader])

        _assert_ok(
            sock_b_admin.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "lock_dir"}),
            "DIR_CREATE",
        )
        _recv_event(sock_a_reader, "GROUP_DIR_CREATED")
        _recv_event(sock_c_reader, "GROUP_DIR_CREATED")

        # ~160KB file (6 chunks with 5 * 80ms = ~400ms streaming window holding ReadLock).
        big_payload = _make_pattern_bytes(163_940)
        big_sha = hashlib.sha256(big_payload).hexdigest()
        _upload_raw(sock_b_admin, gid, "/lock_dir/big.bin", big_payload)
        _recv_event(sock_a_reader, "GROUP_FILE_ADDED")
        _recv_event(sock_c_reader, "GROUP_FILE_ADDED")

        # Socket A begins throttled download and receives chunk 0; ReadLock is now held.
        dl_a = _assert_ok(
            sock_a_reader.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/lock_dir/big.bin"}),
            "FILE_DOWNLOAD_INIT",
        )
        tid_a = uuid.UUID(dl_a["transferId"])
        assert dl_a["fileSize"] == len(big_payload)
        first_frame_a = sock_a_reader.recv_raw_frame()
        first_chunk_a = sock_a_reader.parse_binary_chunk(first_frame_a)
        assert first_chunk_a.transfer_id == tid_a
        assert first_chunk_a.offset == 0

        # While Socket A holds ReadLock, Socket B write operations fail with LOCK_CONFLICT.
        _assert_err(
            sock_b_admin.request("DIR_DELETE", {"groupId": gid, "path": "/lock_dir", "recursive": True}),
            "DIR_DELETE",
            "LOCK_CONFLICT",
        )
        _assert_err(
            sock_b_admin.request(
                "FILE_RENAME",
                {"groupId": gid, "filePath": "/lock_dir/big.bin", "newName": "renamed.bin"},
            ),
            "FILE_RENAME",
            "LOCK_CONFLICT",
        )

        # Concurrent parallel download on Socket C succeeds under shared ReadLock.
        dl_c = _assert_ok(
            sock_c_reader.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/lock_dir/big.bin"}),
            "FILE_DOWNLOAD_INIT",
        )
        tid_c = uuid.UUID(dl_c["transferId"])
        assert dl_c["fileSize"] == len(big_payload)

        # Drain both readers completely and synchronize via HEARTBEAT_PING so ReadLock is released.
        bytes_a = _drain_download_chunks(
            sock_a_reader,
            tid_a,
            0,
            len(big_payload),
            already_received=[first_chunk_a.data],
        )
        assert bytes_a == big_payload
        assert hashlib.sha256(bytes_a).hexdigest() == big_sha
        _sync_barrier(sock_a_reader, "barrier-a")

        bytes_c = _drain_download_chunks(sock_c_reader, tid_c, 0, len(big_payload))
        assert bytes_c == big_payload
        assert hashlib.sha256(bytes_c).hexdigest() == big_sha
        _sync_barrier(sock_c_reader, "barrier-c")

        # After ReadLock is released, Socket B retries FILE_RENAME and DIR_DELETE and both succeed.
        ren = _assert_ok(
            sock_b_admin.request(
                "FILE_RENAME",
                {"groupId": gid, "filePath": "/lock_dir/big.bin", "newName": "renamed.bin"},
            ),
            "FILE_RENAME",
        )
        assert ren["newPath"] == "/lock_dir/renamed.bin"
        _recv_event(sock_a_reader, "GROUP_FILE_RENAMED")
        _recv_event(sock_c_reader, "GROUP_FILE_RENAMED")

        deleted = _assert_ok(
            sock_b_admin.request("DIR_DELETE", {"groupId": gid, "path": "/lock_dir", "recursive": True}),
            "DIR_DELETE",
        )
        assert deleted["deleted"] is True
        _recv_event(sock_a_reader, "GROUP_DIR_DELETED")
        _recv_event(sock_c_reader, "GROUP_DIR_DELETED")
