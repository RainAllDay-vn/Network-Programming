from __future__ import annotations

import hashlib
import json
import uuid
from typing import Any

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

_EXPECTED_OK_KEYS = {"kind", "reqId", "payload"}
_EXPECTED_ERR_KEYS = {"kind", "reqId", "error"}


def _assert_ok(env: dict, req_id: str | None = None) -> dict:
    assert set(env.keys()) == _EXPECTED_OK_KEYS
    assert "v" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert "error" not in env
    assert "event" not in env
    assert env["kind"] == "RESPONSE"
    if req_id is not None:
        assert env["reqId"] == req_id
    assert isinstance(env["payload"], dict)
    return env["payload"]


def _assert_err(env: dict, code: str, req_id: str | None = None) -> dict:
    assert set(env.keys()) == _EXPECTED_ERR_KEYS
    assert "v" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert "payload" not in env
    assert "event" not in env
    assert env["kind"] == "RESPONSE"
    if req_id is not None:
        assert env["reqId"] == req_id
    assert env["error"]["code"] == code
    assert isinstance(env["error"]["message"], str)
    assert env["error"]["message"]
    return env["error"]


def _recv_event_envelope(
    client: RawWireClient,
    expected_event: str,
    timeout: float = 3.0,
    *,
    expect_event_id: bool = True,
) -> dict:
    frame = client.recv_raw_frame(timeout=timeout)
    assert frame.frame_type == TYPE_JSON
    env = json.loads(frame.raw_payload.decode("utf-8"))
    assert env["kind"] == "EVENT"
    assert env["event"] == expected_event
    assert "v" not in env
    assert "reqId" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert "error" not in env
    if expect_event_id:
        assert isinstance(env.get("eventId"), int)
        assert env["eventId"] >= 1
    else:
        assert "eventId" not in env
    assert isinstance(env["payload"], dict)
    return env


def _recv_event(
    client: RawWireClient,
    expected_event: str,
    timeout: float = 3.0,
    *,
    expect_event_id: bool = True,
) -> dict:
    return _recv_event_envelope(
        client,
        expected_event,
        timeout=timeout,
        expect_event_id=expect_event_id,
    )["payload"]


def _recv_transfer_failed(
    client: RawWireClient,
    *,
    expected_code: str,
    expected_direction: str = "UPLOAD",
    expected_transfer_id: uuid.UUID | None = None,
    timeout: float = 3.0,
) -> dict:
    payload = _recv_event(client, "TRANSFER_FAILED", timeout=timeout, expect_event_id=False)
    assert payload["direction"] == expected_direction
    assert payload["code"] == expected_code
    assert isinstance(payload["message"], str) and payload["message"]
    if expected_transfer_id is not None:
        assert payload["transferId"] == str(expected_transfer_id)
    return payload


def _register_and_login(client: RawWireClient, username: str, password: str = "pass1234") -> dict:
    _assert_ok(client.hello(req_id=f"hello-{username}"), f"hello-{username}")
    _assert_ok(
        client.request(
            "AUTH_REGISTER",
            {"username": username, "password": password, "fullName": username.capitalize()},
            req_id=f"reg-{username}",
        ),
        f"reg-{username}",
    )
    return _assert_ok(
        client.request(
            "AUTH_LOGIN",
            {"username": username, "password": password},
            req_id=f"login-{username}",
        ),
        f"login-{username}",
    )


def _create_group_and_admit(
    admin: RawWireClient,
    group_name: str,
    members: list[RawWireClient] | None = None,
) -> int:
    group = _assert_ok(
        admin.request("GROUP_CREATE", {"groupName": group_name, "description": f"{group_name} desc"}),
    )
    gid = group["groupId"]
    admitted: list[RawWireClient] = []
    for member in members or []:
        join_resp = _assert_ok(
            member.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "join"}),
        )
        _recv_event(admin, "JOIN_REQUESTED")
        _assert_ok(
            admin.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": join_resp["joinRequestId"], "decision": "ACCEPT"},
            ),
        )
        _recv_event(member, "JOIN_ACCEPTED")
        _recv_event(admin, "GROUP_MEMBER_JOINED")
        for existing in admitted:
            _recv_event(existing, "GROUP_MEMBER_JOINED")
        admitted.append(member)
    return gid


def _upload_raw(
    client: RawWireClient,
    group_id: int,
    path: str,
    data: bytes,
    chunk_size: int = MAX_CHUNK_LEN,
    *,
    overwrite: bool = False,
) -> tuple[uuid.UUID, dict]:
    init_resp = _assert_ok(
        client.request(
            "FILE_UPLOAD_INIT",
            {"groupId": group_id, "path": path, "fileSize": len(data), "overwrite": overwrite},
        ),
    )
    assert set(init_resp.keys()) == {"transferId", "chunkSize"}
    assert init_resp["chunkSize"] == MAX_CHUNK_LEN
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
    )
    return transfer_id, finish_resp


def _drain_download_chunks(
    client: RawWireClient,
    transfer_id: uuid.UUID,
    start_offset: int,
    total_size: int,
    already_received: list[bytes] | None = None,
    collect_events: list[dict] | None = None,
    timeout: float = 5.0,
) -> bytes:
    parts: list[bytes] = list(already_received or [])
    expected_offset = start_offset + sum(len(p) for p in parts)

    while expected_offset < total_size:
        frame = client.recv_raw_frame(timeout=timeout)
        if frame.frame_type == TYPE_JSON and collect_events is not None:
            env = json.loads(frame.raw_payload.decode("utf-8"))
            assert env["kind"] == "EVENT"
            collect_events.append(env)
            continue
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

        # Root and nested DIR_CREATE (plus createParents=True).
        docs = _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/docs"}))
        assert docs["groupId"] == gid
        assert docs["path"] == "/docs"
        assert docs["author"] == "dir_admin"
        assert isinstance(docs["modifiedAt"], int)
        _recv_event(member, "GROUP_DIR_CREATED")

        empty_dir = _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/archive"}))
        assert empty_dir["path"] == "/archive"
        _recv_event(member, "GROUP_DIR_CREATED")

        nested = _assert_ok(member.request("DIR_CREATE", {"groupId": gid, "path": "/docs/sub"}))
        assert nested["path"] == "/docs/sub"
        assert nested["author"] == "dir_member"
        evt = _recv_event(admin, "GROUP_DIR_CREATED")
        assert evt == {"groupId": gid, "path": "/docs/sub", "byUser": "dir_member"}

        # createParents=True creates missing ancestors and emits one event per created dir.
        deep = _assert_ok(
            member.request("DIR_CREATE", {"groupId": gid, "path": "/deep/nested/leaf", "createParents": True}),
        )
        assert deep["path"] == "/deep/nested/leaf"
        created_paths = [_recv_event(admin, "GROUP_DIR_CREATED")["path"] for _ in range(3)]
        assert created_paths == ["/deep", "/deep/nested", "/deep/nested/leaf"]

        # Duplicate DIR_CREATE -> ALREADY_EXISTS.
        _assert_err(member.request("DIR_CREATE", {"groupId": gid, "path": "/docs"}), "ALREADY_EXISTS")

        # Seed files in root and nested directory.
        root_bytes = b"root-readme-content"
        nested_bytes = b"nested-binary-data-123456"
        _upload_raw(admin, gid, "/zebra.txt", root_bytes)
        _recv_event(member, "GROUP_FILE_ADDED")
        _upload_raw(member, gid, "/docs/sub/note.bin", nested_bytes)
        _recv_event(admin, "GROUP_FILE_ADDED")

        # DIR_LIST on root (dirs first alphabetically, then files).
        root_listing = _assert_ok(member.request("DIR_LIST", {"groupId": gid, "path": "/"}))
        assert root_listing["groupId"] == gid
        assert root_listing["path"] == "/"
        assert [(e["name"], e["isDir"]) for e in root_listing["entries"]] == [
            ("archive", True),
            ("deep", True),
            ("docs", True),
            ("zebra.txt", False),
        ]
        file_entry = root_listing["entries"][3]
        assert file_entry["size"] == len(root_bytes)
        assert file_entry["sha256"] == hashlib.sha256(root_bytes).hexdigest()
        assert file_entry["author"] == "dir_admin"
        assert isinstance(file_entry["modifiedAt"], int)

        # DIR_LIST on nested directory.
        sub_listing = _assert_ok(admin.request("DIR_LIST", {"groupId": gid, "path": "/docs/sub"}))
        assert sub_listing["path"] == "/docs/sub"
        assert len(sub_listing["entries"]) == 1
        assert sub_listing["entries"][0]["name"] == "note.bin"
        assert sub_listing["entries"][0]["isDir"] is False
        assert sub_listing["entries"][0]["size"] == len(nested_bytes)
        assert sub_listing["entries"][0]["author"] == "dir_member"

        # ENTRY_INFO works on files, directories, and '/'.
        info = _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/docs/sub/note.bin"}))
        assert info["groupId"] == gid
        assert info["path"] == "/docs/sub/note.bin"
        assert info["isDir"] is False
        assert info["size"] == len(nested_bytes)
        assert info["sha256"] == hashlib.sha256(nested_bytes).hexdigest()
        assert info["author"] == "dir_member"
        assert isinstance(info["modifiedAt"], int)

        dir_info = _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/docs"}))
        assert dir_info["path"] == "/docs"
        assert dir_info["isDir"] is True
        assert dir_info["size"] == 0
        assert dir_info["sha256"] == ""

        root_info = _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/"}))
        assert root_info["path"] == "/"
        assert root_info["isDir"] is True

        # Path traversal & illegal path probes -> INVALID_PATH.
        traversal_probes = [
            "../etc/passwd",
            "/docs/../../etc/passwd",
            "/a/\x00b",
            "/a\\b",
        ]
        for bad_path in traversal_probes:
            _assert_err(member.request("DIR_LIST", {"groupId": gid, "path": bad_path}), "INVALID_PATH")
            _assert_err(member.request("ENTRY_INFO", {"groupId": gid, "path": bad_path}), "INVALID_PATH")
            _assert_err(
                member.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": bad_path, "fileSize": 4}),
                "INVALID_PATH",
            )
            _assert_err(
                member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": bad_path}),
                "INVALID_PATH",
            )
            _assert_err(member.request("DIR_CREATE", {"groupId": gid, "path": bad_path}), "INVALID_PATH")

        for bad_name in ("", "   ", ".", "..", "a/b", "a\\b", "bad\x00name"):
            _assert_err(
                admin.request("ENTRY_RENAME", {"groupId": gid, "path": "/zebra.txt", "newName": bad_name}),
                "INVALID_PATH",
            )
            _assert_err(
                admin.request("ENTRY_RENAME", {"groupId": gid, "path": "/docs", "newName": bad_name}),
                "INVALID_PATH",
            )

        for empty_target in ("", "/", "///"):
            _assert_err(
                member.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": empty_target, "fileSize": 1}),
                "INVALID_PATH",
            )
            _assert_err(member.request("DIR_CREATE", {"groupId": gid, "path": empty_target}), "INVALID_PATH")

        # Semantic path-type / missing-entry errors.
        _assert_err(member.request("DIR_LIST", {"groupId": gid, "path": "/missing"}), "NOT_FOUND")
        _assert_err(member.request("DIR_LIST", {"groupId": gid, "path": "/zebra.txt"}), "TYPE_MISMATCH")
        _assert_err(member.request("ENTRY_INFO", {"groupId": gid, "path": "/missing.bin"}), "NOT_FOUND")
        _assert_err(member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/missing.bin"}), "NOT_FOUND")
        _assert_err(member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/"}), "TYPE_MISMATCH")
        _assert_err(member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/docs"}), "TYPE_MISMATCH")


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
        assert fin["overwritten"] is False
        assert isinstance(fin["modifiedAt"], int)

        for listener in (admin, member_dl):
            evt = _recv_event(listener, "GROUP_FILE_ADDED")
            assert evt == {
                "groupId": gid,
                "path": "/multi.bin",
                "byUser": "xfer_mem1",
                "size": len(payload),
                "sha256": expected_sha,
                "overwritten": False,
            }

        # Full download from offset=0 by regular member.
        dl_init = _assert_ok(
            member_dl.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/multi.bin", "offset": 0}),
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
                {"groupId": gid, "path": "/multi.bin", "offset": resume_offset},
            ),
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
                {"groupId": gid, "path": "/multi.bin", "offset": len(payload)},
            ),
        )
        assert dl_eof["offset"] == len(payload)
        _sync_barrier(member_dl, "after-eof-dl")

        # Invalid download offsets -> INVALID_OFFSET.
        _assert_err(
            member_dl.request(
                "FILE_DOWNLOAD_INIT",
                {"groupId": gid, "path": "/multi.bin", "offset": len(payload) + 1},
            ),
            "INVALID_OFFSET",
        )
        _assert_err(
            member_dl.request(
                "FILE_DOWNLOAD_INIT",
                {"groupId": gid, "path": "/multi.bin", "offset": -1},
            ),
            "INVALID_OFFSET",
        )

        # 0-byte upload & download (0 binary chunks in both directions).
        empty_sha = hashlib.sha256(b"").hexdigest()
        _, empty_fin = _upload_raw(member_up, gid, "/empty.bin", b"")
        assert empty_fin["size"] == 0
        assert empty_fin["sha256"] == empty_sha
        assert empty_fin["overwritten"] is False
        for listener in (admin, member_dl):
            evt = _recv_event(listener, "GROUP_FILE_ADDED")
            assert evt["path"] == "/empty.bin"
            assert evt["size"] == 0

        empty_dl = _assert_ok(
            member_dl.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/empty.bin"}),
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
        )
        tid_frag = uuid.UUID(init_frag["transferId"])
        frag_frame = pack_binary_chunk(tid_frag, 0, frag_data)
        admin.send_fragmented(frag_frame, [1] * len(frag_frame))
        fin_frag = _assert_ok(
            admin.request("FILE_UPLOAD_FINISH", {"transferId": str(tid_frag), "sha256": frag_sha}),
        )
        assert fin_frag["size"] == len(frag_data)
        assert _recv_event(watcher, "GROUP_FILE_ADDED")["path"] == "/frag.bin"

        dl_frag = _assert_ok(watcher.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/frag.bin"}))
        assert _drain_download_chunks(watcher, uuid.UUID(dl_frag["transferId"]), 0, len(frag_data)) == frag_data

        # 2) Concatenated DIR_CREATE + FILE_UPLOAD_INIT followed by concatenated chunks + FILE_UPLOAD_FINISH.
        concat_data = _make_pattern_bytes(40_000)
        concat_sha = hashlib.sha256(concat_data).hexdigest()

        admin.send_concatenated(
            [
                pack_json_frame(
                    {
                        "kind": "REQUEST",
                        "reqId": "c-dir",
                        "cmd": "DIR_CREATE",
                        "payload": {"groupId": gid, "path": "/pipelined"},
                    }
                ),
                pack_json_frame(
                    {
                        "kind": "REQUEST",
                        "reqId": "c-init",
                        "cmd": "FILE_UPLOAD_INIT",
                        "payload": {"groupId": gid, "path": "/pipelined/joined.bin", "fileSize": len(concat_data)},
                    }
                ),
            ]
        )
        _assert_ok(admin.parse_json_envelope(admin.recv_raw_frame()), "c-dir")
        init_concat = _assert_ok(admin.parse_json_envelope(admin.recv_raw_frame()), "c-init")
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
                        "kind": "REQUEST",
                        "reqId": "c-fin",
                        "cmd": "FILE_UPLOAD_FINISH",
                        "payload": {"transferId": str(tid_concat), "sha256": concat_sha},
                    }
                ),
            ]
        )
        fin_concat = _assert_ok(admin.parse_json_envelope(admin.recv_raw_frame()), "c-fin")
        assert fin_concat["path"] == "/pipelined/joined.bin"
        assert fin_concat["size"] == len(concat_data)
        assert _recv_event(watcher, "GROUP_FILE_ADDED")["path"] == "/pipelined/joined.bin"

        dl_concat = _assert_ok(
            watcher.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/pipelined/joined.bin"}),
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

        # Unexpected 0x01 while authenticated with no active upload -> EVENT: TRANSFER_FAILED(INVALID_TRANSFER).
        stray_tid = uuid.uuid4()
        client.send_raw(pack_binary_chunk(stray_tid, 0, b"stray"))
        _recv_transfer_failed(
            client,
            expected_code="INVALID_TRANSFER",
            expected_direction="UPLOAD",
            expected_transfer_id=stray_tid,
        )

        # Seed existing file and verify duplicate target -> ALREADY_EXISTS.
        _upload_raw(client, gid, "/existing.bin", b"already-here")
        _assert_err(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/existing.bin", "fileSize": 5}),
            "ALREADY_EXISTS",
        )

        # Start active transfer -> second FILE_UPLOAD_INIT or FILE_DOWNLOAD_INIT -> TRANSFER_IN_PROGRESS.
        init_one = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/in_flight.bin", "fileSize": 100}),
        )
        tid_one = uuid.UUID(init_one["transferId"])
        _assert_err(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/other.bin", "fileSize": 10}),
            "TRANSFER_IN_PROGRESS",
        )
        _assert_err(
            client.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/existing.bin"}),
            "TRANSFER_IN_PROGRESS",
        )

        # FILE_UPLOAD_ABORT cleans up active transfer; subsequent chunk emits TRANSFER_FAILED and finish fails.
        abort_ok = _assert_ok(client.request("FILE_UPLOAD_ABORT", {"transferId": str(tid_one)}))
        assert abort_ok == {"transferId": str(tid_one), "aborted": True}

        client.send_raw(pack_binary_chunk(tid_one, 0, b"late"))
        _recv_transfer_failed(
            client,
            expected_code="INVALID_TRANSFER",
            expected_direction="UPLOAD",
            expected_transfer_id=tid_one,
        )
        _assert_err(
            client.request(
                "FILE_UPLOAD_FINISH",
                {"transferId": str(tid_one), "sha256": hashlib.sha256(b"").hexdigest()},
            ),
            "INVALID_TRANSFER",
        )
        _assert_err(client.request("ENTRY_INFO", {"groupId": gid, "path": "/in_flight.bin"}), "NOT_FOUND")

        # Gap offset on 0x01 chunk -> emits EVENT: TRANSFER_FAILED(INVALID_OFFSET) and aborts upload immediately.
        init_gap = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/gap.bin", "fileSize": 100}),
        )
        tid_gap = uuid.UUID(init_gap["transferId"])
        client.send_raw(pack_binary_chunk(tid_gap, 10, b"gap"))
        _recv_transfer_failed(
            client,
            expected_code="INVALID_OFFSET",
            expected_direction="UPLOAD",
            expected_transfer_id=tid_gap,
        )
        _assert_err(client.request("FILE_UPLOAD_ABORT", {"transferId": str(tid_gap)}), "INVALID_TRANSFER")

        # SIZE_MISMATCH (fewer bytes than declared).
        init_short = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/short.bin", "fileSize": 64}),
        )
        tid_short = uuid.UUID(init_short["transferId"])
        client.send_raw(pack_binary_chunk(tid_short, 0, b"a" * 32))
        _assert_err(
            client.request(
                "FILE_UPLOAD_FINISH",
                {"transferId": str(tid_short), "sha256": hashlib.sha256(b"a" * 64).hexdigest()},
            ),
            "SIZE_MISMATCH",
        )
        _assert_err(client.request("ENTRY_INFO", {"groupId": gid, "path": "/short.bin"}), "NOT_FOUND")

        # SIZE_MISMATCH (chunk exceeds declared fileSize) -> emits TRANSFER_FAILED and aborts upload immediately.
        init_over = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/over.bin", "fileSize": 8}),
        )
        tid_over = uuid.UUID(init_over["transferId"])
        client.send_raw(pack_binary_chunk(tid_over, 0, b"0123456789"))
        _recv_transfer_failed(
            client,
            expected_code="SIZE_MISMATCH",
            expected_direction="UPLOAD",
            expected_transfer_id=tid_over,
        )
        _assert_err(client.request("FILE_UPLOAD_ABORT", {"transferId": str(tid_over)}), "INVALID_TRANSFER")

        # HASH_MISMATCH on FILE_UPLOAD_FINISH.
        body = b"hash-mismatch-payload-32-bytes!!"
        init_hash = _assert_ok(
            client.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/badhash.bin", "fileSize": len(body)}),
        )
        tid_hash = uuid.UUID(init_hash["transferId"])
        client.send_raw(pack_binary_chunk(tid_hash, 0, body))
        wrong_sha = "0" * 64
        _assert_err(
            client.request("FILE_UPLOAD_FINISH", {"transferId": str(tid_hash), "sha256": wrong_sha}),
            "HASH_MISMATCH",
        )
        _assert_err(client.request("ENTRY_INFO", {"groupId": gid, "path": "/badhash.bin"}), "NOT_FOUND")


def test_admin_rename_move_overwrite_search_and_delete(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member,
    ):
        _register_and_login(admin, "mgr_admin")
        _register_and_login(member, "mgr_member")
        gid = _create_group_and_admit(admin, "mgr-group", [member])
        gid2 = _assert_ok(member.request("GROUP_CREATE", {"groupName": "member-own-grp", "description": "G2"}))["groupId"]

        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/folder"}))
        _recv_event(member, "GROUP_DIR_CREATED")
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/empty_dir"}))
        _recv_event(member, "GROUP_DIR_CREATED")
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/dest_dir"}))
        _recv_event(member, "GROUP_DIR_CREATED")

        _upload_raw(admin, gid, "/notes.txt", b"note-body")
        _recv_event(member, "GROUP_FILE_ADDED")
        _upload_raw(admin, gid, "/keep.txt", b"keep-body")
        _recv_event(member, "GROUP_FILE_ADDED")
        _upload_raw(member, gid, "/folder/sub.txt", b"sub-body")
        _recv_event(admin, "GROUP_FILE_ADDED")
        _upload_raw(member, gid2, "/other_notes.txt", b"other-group-note")

        # Admin FILE_UPLOAD_INIT(overwrite=True): TYPE_MISMATCH on dir, creates new with overwritten=False, replaces existing with overwritten=True.
        _assert_err(
            admin.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/folder", "fileSize": 4, "overwrite": True}),
            "TYPE_MISMATCH",
        )
        _, new_ow = _upload_raw(admin, gid, "/fresh_ow.txt", b"v1", overwrite=True)
        assert new_ow["overwritten"] is False
        assert _recv_event(member, "GROUP_FILE_ADDED")["overwritten"] is False

        replaced_bytes = b"replaced-notes-v2-content"
        _, ow_fin = _upload_raw(admin, gid, "/notes.txt", replaced_bytes, overwrite=True)
        assert ow_fin["overwritten"] is True
        assert ow_fin["size"] == len(replaced_bytes)
        assert ow_fin["sha256"] == hashlib.sha256(replaced_bytes).hexdigest()
        ow_evt = _recv_event(member, "GROUP_FILE_ADDED")
        assert ow_evt["path"] == "/notes.txt"
        assert ow_evt["overwritten"] is True
        assert ow_evt["size"] == len(replaced_bytes)

        dl_ow = _assert_ok(member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/notes.txt"}))
        assert _drain_download_chunks(member, uuid.UUID(dl_ow["transferId"]), 0, len(replaced_bytes)) == replaced_bytes

        # ENTRY_RENAME (FILE) + GROUP_ENTRY_RENAMED
        f_ren = _assert_ok(
            admin.request(
                "ENTRY_RENAME",
                {"groupId": gid, "path": "/notes.txt", "newName": "notes_v2.txt", "expectedType": "FILE"},
            ),
        )
        assert f_ren["groupId"] == gid
        assert f_ren["oldPath"] == "/notes.txt"
        assert f_ren["newPath"] == "/notes_v2.txt"
        assert f_ren["isDir"] is False
        assert isinstance(f_ren["modifiedAt"], int)
        assert _recv_event(member, "GROUP_ENTRY_RENAMED") == {
            "groupId": gid,
            "oldPath": "/notes.txt",
            "newPath": "/notes_v2.txt",
            "isDir": False,
            "byUser": "mgr_admin",
        }
        _assert_err(
            admin.request(
                "ENTRY_RENAME",
                {"groupId": gid, "path": "/folder", "newName": "bad", "expectedType": "FILE"},
            ),
            "TYPE_MISMATCH",
        )
        _assert_err(
            admin.request("ENTRY_RENAME", {"groupId": gid, "path": "/keep.txt", "newName": "notes_v2.txt"}),
            "ALREADY_EXISTS",
        )

        # ENTRY_RENAME (DIR) + GROUP_ENTRY_RENAMED (nested entries move and preserve author).
        d_ren = _assert_ok(
            admin.request(
                "ENTRY_RENAME",
                {"groupId": gid, "path": "/folder", "newName": "folder_v2", "expectedType": "DIR"},
            ),
        )
        assert d_ren["oldPath"] == "/folder"
        assert d_ren["newPath"] == "/folder_v2"
        assert d_ren["isDir"] is True
        assert _recv_event(member, "GROUP_ENTRY_RENAMED") == {
            "groupId": gid,
            "oldPath": "/folder",
            "newPath": "/folder_v2",
            "isDir": True,
            "byUser": "mgr_admin",
        }
        _assert_err(member.request("ENTRY_INFO", {"groupId": gid, "path": "/folder/sub.txt"}), "NOT_FOUND")
        moved_info = _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/folder_v2/sub.txt"}))
        assert moved_info["author"] == "mgr_member"

        # ENTRY_MOVE (file & directory) + error guards.
        _assert_err(
            admin.request("ENTRY_MOVE", {"groupId": gid, "path": "/", "destPath": "/x"}),
            "INVALID_PATH",
        )
        _assert_err(
            admin.request("ENTRY_MOVE", {"groupId": gid, "path": "/folder_v2", "destPath": "/folder_v2/inside"}),
            "INVALID_PATH",
        )
        _assert_err(
            admin.request("ENTRY_MOVE", {"groupId": gid, "path": "/keep.txt", "destPath": "/no_parent/keep.txt"}),
            "NOT_FOUND",
        )
        _assert_err(
            admin.request("ENTRY_MOVE", {"groupId": gid, "path": "/keep.txt", "destPath": "/notes_v2.txt"}),
            "ALREADY_EXISTS",
        )

        moved_file = _assert_ok(
            admin.request("ENTRY_MOVE", {"groupId": gid, "path": "/keep.txt", "destPath": "/dest_dir/keep_moved.txt"}),
        )
        assert moved_file["oldPath"] == "/keep.txt"
        assert moved_file["newPath"] == "/dest_dir/keep_moved.txt"
        assert moved_file["isDir"] is False
        assert _recv_event(member, "GROUP_ENTRY_MOVED") == {
            "groupId": gid,
            "oldPath": "/keep.txt",
            "newPath": "/dest_dir/keep_moved.txt",
            "isDir": False,
            "byUser": "mgr_admin",
        }

        moved_dir = _assert_ok(
            admin.request("ENTRY_MOVE", {"groupId": gid, "path": "/folder_v2", "destPath": "/dest_dir/folder_v3"}),
        )
        assert moved_dir["oldPath"] == "/folder_v2"
        assert moved_dir["newPath"] == "/dest_dir/folder_v3"
        assert moved_dir["isDir"] is True
        assert _recv_event(member, "GROUP_ENTRY_MOVED")["newPath"] == "/dest_dir/folder_v3"
        assert _assert_ok(
            member.request("ENTRY_INFO", {"groupId": gid, "path": "/dest_dir/folder_v3/sub.txt"}),
        )["author"] == "mgr_member"

        # FILE_SEARCH: cross-group, single-group, type filter, author filter, and empty-criteria rejection.
        _assert_err(member.request("FILE_SEARCH", {"query": "", "type": "ALL", "author": ""}), "BAD_REQUEST")

        all_notes = _assert_ok(member.request("FILE_SEARCH", {"query": "notes"}))
        assert [(m["groupId"], m["path"]) for m in all_notes["matches"]] == [
            (gid, "/notes_v2.txt"),
            (gid2, "/other_notes.txt"),
        ]
        assert all_notes["matches"][0]["groupName"] == "mgr-group"

        scoped_author = _assert_ok(
            member.request("FILE_SEARCH", {"groupId": gid, "type": "FILE", "author": "mgr_member"}),
        )
        assert [m["path"] for m in scoped_author["matches"]] == ["/dest_dir/folder_v3/sub.txt"]

        dirs_only = _assert_ok(admin.request("FILE_SEARCH", {"groupId": gid, "type": "DIR"}))
        assert all(m["isDir"] is True for m in dirs_only["matches"])
        assert "/dest_dir/folder_v3" in [m["path"] for m in dirs_only["matches"]]

        # ENTRY_DELETE (FILE) + GROUP_ENTRY_DELETED
        f_del = _assert_ok(admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/notes_v2.txt"}))
        assert f_del == {"groupId": gid, "path": "/notes_v2.txt", "isDir": False, "deleted": True, "removedEntries": 1}
        assert _recv_event(member, "GROUP_ENTRY_DELETED") == {
            "groupId": gid,
            "path": "/notes_v2.txt",
            "isDir": False,
            "recursive": False,
            "removedEntries": 1,
            "byUser": "mgr_admin",
        }
        _assert_err(member.request("ENTRY_INFO", {"groupId": gid, "path": "/notes_v2.txt"}), "NOT_FOUND")

        # Root '/' cannot be deleted (INVALID_PATH); non-recursive on non-empty dir -> DIR_NOT_EMPTY.
        _assert_err(admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/", "recursive": True}), "INVALID_PATH")
        _assert_err(
            admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/dest_dir", "recursive": False}),
            "DIR_NOT_EMPTY",
        )

        d_del_empty = _assert_ok(admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/empty_dir", "recursive": False}))
        assert d_del_empty == {"groupId": gid, "path": "/empty_dir", "isDir": True, "deleted": True, "removedEntries": 1}
        assert _recv_event(member, "GROUP_ENTRY_DELETED") == {
            "groupId": gid,
            "path": "/empty_dir",
            "isDir": True,
            "recursive": False,
            "removedEntries": 1,
            "byUser": "mgr_admin",
        }

        d_del_rec = _assert_ok(admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/dest_dir", "recursive": True}))
        assert d_del_rec["path"] == "/dest_dir"
        assert d_del_rec["isDir"] is True
        assert d_del_rec["deleted"] is True
        assert d_del_rec["removedEntries"] >= 4
        assert _recv_event(member, "GROUP_ENTRY_DELETED")["removedEntries"] == d_del_rec["removedEntries"]
        _assert_err(member.request("ENTRY_INFO", {"groupId": gid, "path": "/dest_dir/folder_v3/sub.txt"}), "NOT_FOUND")
        _assert_err(member.request("DIR_LIST", {"groupId": gid, "path": "/dest_dir"}), "NOT_FOUND")


def test_lock_conflict_during_throttled_download_and_path_isolation(server_factory) -> None:
    server = server_factory(chunk_delay_ms=100)
    with (
        RawWireClient(server.host, server.port).connect() as sock_b_admin,
        RawWireClient(server.host, server.port).connect() as sock_a_reader,
        RawWireClient(server.host, server.port).connect() as sock_c_reader,
    ):
        _register_and_login(sock_b_admin, "lock_admin")
        _register_and_login(sock_a_reader, "lock_reader1")
        _register_and_login(sock_c_reader, "lock_reader2")
        gid = _create_group_and_admit(sock_b_admin, "lock-group", [sock_a_reader, sock_c_reader])

        _assert_ok(sock_b_admin.request("DIR_CREATE", {"groupId": gid, "path": "/a"}))
        _recv_event(sock_a_reader, "GROUP_DIR_CREATED")
        _recv_event(sock_c_reader, "GROUP_DIR_CREATED")
        _assert_ok(sock_b_admin.request("DIR_CREATE", {"groupId": gid, "path": "/b"}))
        _recv_event(sock_a_reader, "GROUP_DIR_CREATED")
        _recv_event(sock_c_reader, "GROUP_DIR_CREATED")

        # ~160KB file (6 chunks with 5 * 100ms = ~500ms streaming window holding ReadLock on /a/file.bin).
        big_payload = _make_pattern_bytes(163_940)
        big_sha = hashlib.sha256(big_payload).hexdigest()
        _upload_raw(sock_b_admin, gid, "/a/file.bin", big_payload)
        _recv_event(sock_a_reader, "GROUP_FILE_ADDED")
        _recv_event(sock_c_reader, "GROUP_FILE_ADDED")

        # Socket A begins throttled download on /a/file.bin and receives chunk 0; ReadLock is held.
        dl_a = _assert_ok(sock_a_reader.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/a/file.bin"}))
        tid_a = uuid.UUID(dl_a["transferId"])
        first_chunk_a = sock_a_reader.parse_binary_chunk(sock_a_reader.recv_raw_frame())
        assert first_chunk_a.transfer_id == tid_a
        assert first_chunk_a.offset == 0

        # Conflicting writes on /a, /a/file.bin, or GROUP_DELETE fail with LOCK_CONFLICT.
        _assert_err(
            sock_b_admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/a", "recursive": True}),
            "LOCK_CONFLICT",
        )
        _assert_err(
            sock_b_admin.request("ENTRY_RENAME", {"groupId": gid, "path": "/a/file.bin", "newName": "renamed.bin"}),
            "LOCK_CONFLICT",
        )
        _assert_err(sock_b_admin.request("GROUP_DELETE", {"groupId": gid}), "LOCK_CONFLICT")

        # PathLockManager isolation: downloading /a/file.bin does NOT block writing /b/other.txt or FILE_SEARCH.
        _assert_ok(sock_b_admin.request("DIR_CREATE", {"groupId": gid, "path": "/b/sub"}))
        _recv_event(sock_c_reader, "GROUP_DIR_CREATED")
        _upload_raw(sock_b_admin, gid, "/b/other.txt", b"isolated-write-ok")
        _recv_event(sock_c_reader, "GROUP_FILE_ADDED")
        search_res = _assert_ok(sock_b_admin.request("FILE_SEARCH", {"groupId": gid, "query": "file.bin"}))
        assert [m["path"] for m in search_res["matches"]] == ["/a/file.bin"]

        # Concurrent parallel download on Socket C succeeds under shared ReadLock.
        dl_c = _assert_ok(sock_c_reader.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/a/file.bin"}))
        tid_c = uuid.UUID(dl_c["transferId"])

        # Drain both readers completely (collecting interleaved events on sock_a_reader) and synchronize.
        interleaved_a: list[dict] = []
        bytes_a = _drain_download_chunks(
            sock_a_reader,
            tid_a,
            0,
            len(big_payload),
            already_received=[first_chunk_a.data],
            collect_events=interleaved_a,
        )
        assert bytes_a == big_payload
        assert hashlib.sha256(bytes_a).hexdigest() == big_sha
        while len(interleaved_a) < 2:
            env = json.loads(sock_a_reader.recv_raw_frame(timeout=3.0).raw_payload.decode("utf-8"))
            assert env["kind"] == "EVENT"
            interleaved_a.append(env)
        assert [(e["event"], e["payload"]["path"]) for e in interleaved_a] == [
            ("GROUP_DIR_CREATED", "/b/sub"),
            ("GROUP_FILE_ADDED", "/b/other.txt"),
        ]
        _sync_barrier(sock_a_reader, "barrier-a")

        bytes_c = _drain_download_chunks(sock_c_reader, tid_c, 0, len(big_payload))
        assert bytes_c == big_payload
        _sync_barrier(sock_c_reader, "barrier-c")

        # After ReadLock is released, Socket B retries ENTRY_RENAME and ENTRY_DELETE and both succeed.
        ren = _assert_ok(
            sock_b_admin.request("ENTRY_RENAME", {"groupId": gid, "path": "/a/file.bin", "newName": "renamed.bin"}),
        )
        assert ren["newPath"] == "/a/renamed.bin"
        _recv_event(sock_a_reader, "GROUP_ENTRY_RENAMED")
        _recv_event(sock_c_reader, "GROUP_ENTRY_RENAMED")

        deleted = _assert_ok(sock_b_admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/a", "recursive": True}))
        assert deleted["deleted"] is True
        _recv_event(sock_a_reader, "GROUP_ENTRY_DELETED")
        _recv_event(sock_c_reader, "GROUP_ENTRY_DELETED")


def test_upload_finish_lock_conflict_preserves_tmp_and_succeeds_on_retry(server_factory) -> None:
    server = server_factory(chunk_delay_ms=100)
    tmp_dir = server.storage_dir / ".tmp"
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as reader,
    ):
        _register_and_login(admin, "lc_admin")
        _register_and_login(reader, "lc_reader")
        gid = _create_group_and_admit(admin, "finish-lock-group", [reader])

        initial_payload = _make_pattern_bytes(163_940)
        _upload_raw(admin, gid, "/shared.bin", initial_payload)
        _recv_event(reader, "GROUP_FILE_ADDED")

        # Reader starts throttled download on /shared.bin, holding ReadLock.
        dl_resp = _assert_ok(reader.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/shared.bin"}))
        dl_tid = uuid.UUID(dl_resp["transferId"])
        first_chunk = reader.parse_binary_chunk(reader.recv_raw_frame())
        assert first_chunk.offset == 0

        # Admin stages an overwrite upload for /shared.bin while download is in progress.
        new_payload = b"NEW-OVERWRITTEN-CONTENT-" * 200
        new_sha = hashlib.sha256(new_payload).hexdigest()
        up_init = _assert_ok(
            admin.request(
                "FILE_UPLOAD_INIT",
                {"groupId": gid, "path": "/shared.bin", "fileSize": len(new_payload), "overwrite": True},
            ),
        )
        up_tid = uuid.UUID(up_init["transferId"])
        staging_path = tmp_dir / f".upload_{up_tid}.tmp"
        assert staging_path.is_file()
        admin.send_raw(pack_binary_chunk(up_tid, 0, new_payload))

        # FILE_UPLOAD_FINISH encounters LOCK_CONFLICT and MUST preserve the staged .tmp file!
        _assert_err(
            admin.request("FILE_UPLOAD_FINISH", {"transferId": str(up_tid), "sha256": new_sha}),
            "LOCK_CONFLICT",
        )
        assert staging_path.is_file()
        assert staging_path.stat().st_size == len(new_payload)

        # Finish reader download so ReadLock is released.
        assert (
            _drain_download_chunks(
                reader,
                dl_tid,
                0,
                len(initial_payload),
                already_received=[first_chunk.data],
            )
            == initial_payload
        )
        _sync_barrier(reader, "dl-done-barrier")

        # Retry FILE_UPLOAD_FINISH with the same transferId -> succeeds!
        retry_fin = _assert_ok(
            admin.request("FILE_UPLOAD_FINISH", {"transferId": str(up_tid), "sha256": new_sha}),
        )
        assert retry_fin["path"] == "/shared.bin"
        assert retry_fin["size"] == len(new_payload)
        assert retry_fin["sha256"] == new_sha
        assert retry_fin["overwritten"] is True
        assert not staging_path.exists()
        assert _recv_event(reader, "GROUP_FILE_ADDED")["overwritten"] is True

        dl_new = _assert_ok(reader.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/shared.bin"}))
        assert _drain_download_chunks(reader, uuid.UUID(dl_new["transferId"]), 0, len(new_payload)) == new_payload


def test_file_download_abort_stops_streaming_and_frees_read_lock(server_factory) -> None:
    server = server_factory(chunk_delay_ms=100)
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as downloader,
    ):
        _register_and_login(admin, "da_admin")
        _register_and_login(downloader, "da_reader")
        gid = _create_group_and_admit(admin, "dl-abort-group", [downloader])

        # 10 chunks (~320KB) with 100ms delay -> ~900ms if not aborted.
        large_payload = _make_pattern_bytes(320_000)
        _upload_raw(admin, gid, "/stream.bin", large_payload)
        _recv_event(downloader, "GROUP_FILE_ADDED")

        dl_init = _assert_ok(downloader.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/stream.bin"}))
        tid = uuid.UUID(dl_init["transferId"])
        first_chunk = downloader.parse_binary_chunk(downloader.recv_raw_frame())
        assert first_chunk.transfer_id == tid
        assert first_chunk.offset == 0

        # Send FILE_DOWNLOAD_ABORT mid-stream; skip any already-queued 0x01 chunks until RESPONSE arrives.
        abort_req_id = "dl-abort-1"
        downloader.send_raw(
            pack_json_frame(
                {
                    "kind": "REQUEST",
                    "reqId": abort_req_id,
                    "cmd": "FILE_DOWNLOAD_ABORT",
                    "payload": {"transferId": str(tid)},
                }
            )
        )

        chunks_seen = 1
        abort_resp: dict[str, Any] | None = None
        while abort_resp is None:
            frame = downloader.recv_raw_frame(timeout=3.0)
            if frame.frame_type == TYPE_BINARY_CHUNK:
                chunk = downloader.parse_binary_chunk(frame)
                assert chunk.transfer_id == tid
                chunks_seen += 1
                continue
            abort_resp = _assert_ok(downloader.parse_json_envelope(frame), abort_req_id)

        assert abort_resp == {"transferId": str(tid), "aborted": True}
        assert chunks_seen < 10

        # Confirm streaming stopped cleanly with no trailing chunks or TRANSFER_FAILED.
        _sync_barrier(downloader, "after-dl-abort")

        # Unknown/already-aborted transferId returns INVALID_TRANSFER.
        _assert_err(downloader.request("FILE_DOWNLOAD_ABORT", {"transferId": str(tid)}), "INVALID_TRANSFER")

        # ReadLock was freed immediately -> admin can delete /stream.bin without LOCK_CONFLICT.
        deleted = _assert_ok(admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/stream.bin"}))
        assert deleted["deleted"] is True
        _recv_event(downloader, "GROUP_ENTRY_DELETED")


def test_group_kick_aborts_active_download_and_upload_and_emits_transfer_failed(server_factory) -> None:
    server = server_factory(chunk_delay_ms=100)
    tmp_dir = server.storage_dir / ".tmp"
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member,
    ):
        _register_and_login(admin, "kick_admin")
        member_user = _register_and_login(member, "kick_member")
        member_id = member_user["userId"]

        # Part A: GROUP_KICK aborts member's active download, emits TRANSFER_FAILED, and frees ReadLock.
        gid_dl = _create_group_and_admit(admin, "kick-dl-group", [member])
        large_payload = _make_pattern_bytes(320_000)
        _upload_raw(admin, gid_dl, "/kicked_dl.bin", large_payload)
        _recv_event(member, "GROUP_FILE_ADDED")

        dl_init = _assert_ok(member.request("FILE_DOWNLOAD_INIT", {"groupId": gid_dl, "path": "/kicked_dl.bin"}))
        dl_tid = uuid.UUID(dl_init["transferId"])
        assert member.parse_binary_chunk(member.recv_raw_frame()).transfer_id == dl_tid

        kicked_dl = _assert_ok(admin.request("GROUP_KICK", {"groupId": gid_dl, "targetUserId": member_id}))
        assert kicked_dl["removed"] is True
        assert _recv_event(admin, "GROUP_MEMBER_REMOVED")["userId"] == member_id

        seen_events: dict[str, dict] = {}
        while len(seen_events) < 2:
            frame = member.recv_raw_frame(timeout=3.0)
            if frame.frame_type == TYPE_BINARY_CHUNK:
                assert member.parse_binary_chunk(frame).transfer_id == dl_tid
                continue
            env = json.loads(frame.raw_payload.decode("utf-8"))
            assert env["kind"] == "EVENT"
            seen_events[env["event"]] = env

        tf_dl = seen_events["TRANSFER_FAILED"]
        assert "eventId" not in tf_dl
        assert tf_dl["payload"]["transferId"] == str(dl_tid)
        assert tf_dl["payload"]["direction"] == "DOWNLOAD"
        assert tf_dl["payload"]["code"] == "TRANSFER_ABORTED"

        rm_dl = seen_events["GROUP_MEMBER_REMOVED"]
        assert isinstance(rm_dl["eventId"], int)
        assert rm_dl["payload"]["groupId"] == gid_dl
        assert rm_dl["payload"]["userId"] == member_id

        _sync_barrier(member, "after-kick-dl")
        # ReadLock is released -> admin can immediately delete the file.
        _assert_ok(admin.request("ENTRY_DELETE", {"groupId": gid_dl, "path": "/kicked_dl.bin"}))

        # Part B: GROUP_KICK aborts member's active upload, deletes .tmp, and emits TRANSFER_FAILED.
        gid_up = _create_group_and_admit(admin, "kick-up-group", [member])
        up_init = _assert_ok(
            member.request("FILE_UPLOAD_INIT", {"groupId": gid_up, "path": "/kicked_up.bin", "fileSize": 65_536}),
        )
        up_tid = uuid.UUID(up_init["transferId"])
        staging_path = tmp_dir / f".upload_{up_tid}.tmp"
        member.send_raw(pack_binary_chunk(up_tid, 0, b"K" * 4096))
        _sync_barrier(member, "kick-up-staged")
        assert staging_path.is_file()

        kicked_up = _assert_ok(admin.request("GROUP_KICK", {"groupId": gid_up, "targetUserId": member_id}))
        assert kicked_up["removed"] is True
        assert _recv_event(admin, "GROUP_MEMBER_REMOVED")["userId"] == member_id

        seen_up_events: dict[str, dict] = {}
        for _ in range(2):
            frame = member.recv_raw_frame(timeout=3.0)
            assert frame.frame_type == TYPE_JSON
            env = json.loads(frame.raw_payload.decode("utf-8"))
            assert env["kind"] == "EVENT"
            seen_up_events[env["event"]] = env

        tf_up = seen_up_events["TRANSFER_FAILED"]
        assert "eventId" not in tf_up
        assert tf_up["payload"]["transferId"] == str(up_tid)
        assert tf_up["payload"]["direction"] == "UPLOAD"
        assert tf_up["payload"]["code"] == "TRANSFER_ABORTED"
        assert seen_up_events["GROUP_MEMBER_REMOVED"]["payload"]["groupId"] == gid_up

        assert not staging_path.exists()
        _assert_err(
            member.request(
                "FILE_UPLOAD_FINISH",
                {"transferId": str(up_tid), "sha256": hashlib.sha256(b"K" * 65_536).hexdigest()},
            ),
            "INVALID_TRANSFER",
        )


def test_entry_copy_files_folders_and_guards(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member,
    ):
        _register_and_login(admin, "cp_admin")
        _register_and_login(member, "cp_member")
        gid = _create_group_and_admit(admin, "copy-group", [member])

        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/docs"}))
        _recv_event(member, "GROUP_DIR_CREATED")
        _assert_ok(member.request("DIR_CREATE", {"groupId": gid, "path": "/docs/sub"}))
        _recv_event(admin, "GROUP_DIR_CREATED")
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/dest"}))
        _recv_event(member, "GROUP_DIR_CREATED")

        plan_bytes = _make_pattern_bytes(5_000)
        plan_sha = hashlib.sha256(plan_bytes).hexdigest()
        _upload_raw(member, gid, "/docs/sub/plan.bin", plan_bytes)
        _recv_event(admin, "GROUP_FILE_ADDED")
        notes_bytes = b"admin-notes-body"
        notes_sha = hashlib.sha256(notes_bytes).hexdigest()
        _upload_raw(admin, gid, "/docs/notes.txt", notes_bytes)
        _recv_event(member, "GROUP_FILE_ADDED")

        # RBAC: member copies are denied.
        _assert_err(
            member.request(
                "ENTRY_COPY",
                {"groupId": gid, "path": "/docs/sub/plan.bin", "destPath": "/dest/plan.bin"},
            ),
            "FORBIDDEN_NOT_ADMIN",
        )

        # Path guards: root src/dst, traversal, backslash, and descendant destinations.
        _assert_err(admin.request("ENTRY_COPY", {"groupId": gid, "path": "/", "destPath": "/dest/root"}), "INVALID_PATH")
        _assert_err(admin.request("ENTRY_COPY", {"groupId": gid, "path": "/docs", "destPath": "/"}), "INVALID_PATH")
        _assert_err(
            admin.request("ENTRY_COPY", {"groupId": gid, "path": "../etc/passwd", "destPath": "/dest/x"}),
            "INVALID_PATH",
        )
        _assert_err(
            admin.request("ENTRY_COPY", {"groupId": gid, "path": "/docs", "destPath": "/a\\b"}),
            "INVALID_PATH",
        )
        _assert_err(
            admin.request(
                "ENTRY_COPY",
                {"groupId": gid, "path": "/docs", "destPath": "/docs/sub/copy"},
            ),
            "INVALID_PATH",
        )

        # Existence/type guards: missing src, missing dest parent, file parent, dest exists, self-copy.
        _assert_err(
            admin.request("ENTRY_COPY", {"groupId": gid, "path": "/missing.bin", "destPath": "/dest/x.bin"}),
            "NOT_FOUND",
        )
        _assert_err(
            admin.request("ENTRY_COPY", {"groupId": gid, "path": "/docs/notes.txt", "destPath": "/no-parent/x.txt"}),
            "NOT_FOUND",
        )
        _assert_err(
            admin.request("ENTRY_COPY", {"groupId": gid, "path": "/dest", "destPath": "/docs/notes.txt/sub"}),
            "TYPE_MISMATCH",
        )
        _assert_err(
            admin.request("ENTRY_COPY", {"groupId": gid, "path": "/docs/notes.txt", "destPath": "/dest"}),
            "ALREADY_EXISTS",
        )
        _assert_err(
            admin.request(
                "ENTRY_COPY",
                {"groupId": gid, "path": "/docs/notes.txt", "destPath": "/docs/notes.txt"},
            ),
            "ALREADY_EXISTS",
        )

        # Missing fields -> BAD_REQUEST.
        _assert_err(admin.request("ENTRY_COPY", {"groupId": gid, "path": "/docs/notes.txt"}), "BAD_REQUEST")
        _assert_err(
            admin.request("ENTRY_COPY", {"path": "/docs/notes.txt", "destPath": "/dest/x.txt"}),
            "BAD_REQUEST",
        )

        # File copy OK: exact OK payload, GROUP_ENTRY_COPIED to member only, identical download bytes.
        file_copy = _assert_ok(
            admin.request(
                "ENTRY_COPY",
                {"groupId": gid, "path": "/docs/sub/plan.bin", "destPath": "/dest/plan-copy.bin"},
            ),
        )
        assert set(file_copy.keys()) == {"groupId", "srcPath", "destPath", "isDir", "size", "sha256", "modifiedAt"}
        assert file_copy["groupId"] == gid
        assert file_copy["srcPath"] == "/docs/sub/plan.bin"
        assert file_copy["destPath"] == "/dest/plan-copy.bin"
        assert file_copy["isDir"] is False
        assert file_copy["size"] == len(plan_bytes)
        assert file_copy["sha256"] == plan_sha
        assert isinstance(file_copy["modifiedAt"], int)

        assert _recv_event(member, "GROUP_ENTRY_COPIED") == {
            "groupId": gid,
            "srcPath": "/docs/sub/plan.bin",
            "destPath": "/dest/plan-copy.bin",
            "isDir": False,
            "size": len(plan_bytes),
            "sha256": plan_sha,
            "byUser": "cp_admin",
        }

        copied_info = _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/dest/plan-copy.bin"}))
        assert copied_info["author"] == "cp_admin"
        assert copied_info["size"] == len(plan_bytes)
        assert copied_info["sha256"] == plan_sha

        dl_copy = _assert_ok(member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/dest/plan-copy.bin"}))
        downloaded = _drain_download_chunks(member, uuid.UUID(dl_copy["transferId"]), 0, len(plan_bytes))
        assert downloaded == plan_bytes
        _sync_barrier(member, "after-copy-dl")

        source_info = _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/docs/sub/plan.bin"}))
        assert source_info["author"] == "cp_member"
        assert source_info["sha256"] == plan_sha

        # Directory copy OK: folder event, copied root authored by copier, descendants preserved.
        dir_copy = _assert_ok(
            admin.request(
                "ENTRY_COPY",
                {"groupId": gid, "path": "/docs", "destPath": "/dest/docs-backup"},
            ),
        )
        assert dir_copy["isDir"] is True
        assert dir_copy["size"] == 0
        assert dir_copy["sha256"] == ""
        assert dir_copy["srcPath"] == "/docs"
        assert dir_copy["destPath"] == "/dest/docs-backup"

        assert _recv_event(member, "GROUP_ENTRY_COPIED") == {
            "groupId": gid,
            "srcPath": "/docs",
            "destPath": "/dest/docs-backup",
            "isDir": True,
            "size": 0,
            "sha256": "",
            "byUser": "cp_admin",
        }

        copied_root_info = _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/dest/docs-backup"}))
        assert copied_root_info["isDir"] is True
        assert copied_root_info["author"] == "cp_admin"

        copied_descendant = _assert_ok(
            member.request("ENTRY_INFO", {"groupId": gid, "path": "/dest/docs-backup/sub/plan.bin"}),
        )
        assert copied_descendant["author"] == "cp_member"
        assert copied_descendant["size"] == len(plan_bytes)
        assert copied_descendant["sha256"] == plan_sha
