from __future__ import annotations

import hashlib
import json
import time
import uuid
from pathlib import Path
from typing import Callable

import pytest

from protocol.wire import (
    MAX_CHUNK_LEN,
    TYPE_BINARY_CHUNK,
    TYPE_JSON,
    RawWireClient,
    pack_binary_chunk,
)

pytestmark = pytest.mark.protocol

_EXPECTED_OK_KEYS = {"kind", "reqId", "payload"}
_EXPECTED_ERR_KEYS = {"kind", "reqId", "error"}


def _wait_until(
    predicate: Callable[[], bool],
    *,
    timeout: float = 3.0,
    interval: float = 0.02,
    description: str = "condition",
) -> None:
    """Poll predicate until True or raise AssertionError on deadline expiry."""
    deadline = time.monotonic() + timeout
    while True:
        if predicate():
            return
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise AssertionError(f"Timed out after {timeout:.2f}s waiting for {description}")
        time.sleep(min(interval, remaining))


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


def _recv_event(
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
    return env["payload"]


def _register_and_login(
    client: RawWireClient,
    username: str,
    password: str = "pass1234",
    full_name: str | None = None,
) -> dict:
    _assert_ok(client.hello(req_id=f"hello-{username}"), f"hello-{username}")
    display_name = full_name or username.capitalize()
    _assert_ok(
        client.request(
            "AUTH_REGISTER",
            {"username": username, "password": password, "fullName": display_name},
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
) -> tuple[uuid.UUID, dict]:
    init_resp = _assert_ok(
        client.request(
            "FILE_UPLOAD_INIT",
            {"groupId": group_id, "path": path, "fileSize": len(data)},
        ),
    )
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
    timeout: float = 5.0,
) -> bytes:
    parts: list[bytes] = []
    expected_offset = start_offset
    while expected_offset < total_size:
        frame = client.recv_raw_frame(timeout=timeout)
        assert frame.frame_type == TYPE_BINARY_CHUNK
        chunk = client.parse_binary_chunk(frame)
        assert chunk.transfer_id == transfer_id
        assert chunk.offset == expected_offset
        assert 1 <= chunk.chunk_len <= MAX_CHUNK_LEN
        assert len(chunk.data) == chunk.chunk_len
        parts.append(chunk.data)
        expected_offset += chunk.chunk_len
    assert expected_offset == total_size
    return b"".join(parts)


def test_mid_upload_abrupt_socket_close_removes_staging_and_ghost_files(server_factory) -> None:
    server = server_factory()
    tmp_dir = server.storage_dir / ".tmp"

    with (
        RawWireClient(server.host, server.port).connect() as observer,
        RawWireClient(server.host, server.port).connect() as uploader,
    ):
        _register_and_login(observer, "rec_admin")
        _register_and_login(uploader, "rec_uploader")
        gid = _create_group_and_admit(observer, "abrupt-close-group", [uploader])

        init_resp = _assert_ok(
            uploader.request(
                "FILE_UPLOAD_INIT",
                {"groupId": gid, "path": "/abrupt_partial.bin", "fileSize": 65_536},
                req_id="abrupt-init",
            ),
            "abrupt-init",
        )
        transfer_id = uuid.UUID(init_resp["transferId"])
        staging_path = tmp_dir / f".upload_{transfer_id}.tmp"

        partial = b"P" * 10_000
        uploader.send_raw(pack_binary_chunk(transfer_id, 0, partial))

        # Barrier guarantees the server ingested the 0x01 chunk before the abrupt close.
        pong_pre = _assert_ok(
            uploader.request("HEARTBEAT_PING", {"timestamp": 1}, req_id="abrupt-barrier"),
            "abrupt-barrier",
        )
        assert pong_pre["pong"] is True
        assert staging_path.is_file()
        assert staging_path.stat().st_size == len(partial)

        # Abruptly close TCP socket mid-upload without FILE_UPLOAD_FINISH or FILE_UPLOAD_ABORT.
        uploader.close()

        _wait_until(
            lambda: not staging_path.exists() and list(tmp_dir.iterdir()) == [],
            timeout=3.0,
            description=".tmp staging file removal after abrupt socket close",
        )

        # Ensure no ghost file was committed and no GROUP_FILE_ADDED event was broadcast.
        pong = _assert_ok(
            observer.request("HEARTBEAT_PING", {"timestamp": 42}, req_id="ping-after-close"),
            "ping-after-close",
        )
        assert pong["pong"] is True

        listing = _assert_ok(
            observer.request("DIR_LIST", {"groupId": gid, "path": "/"}, req_id="list-after-close"),
            "list-after-close",
        )
        assert listing["entries"] == []

        _assert_err(
            observer.request(
                "ENTRY_INFO",
                {"groupId": gid, "path": "/abrupt_partial.bin"},
                req_id="info-after-close",
            ),
            "NOT_FOUND",
            "info-after-close",
        )
        assert not (server.storage_dir / "groups" / str(gid) / "abrupt_partial.bin").exists()


def test_fast_watchdog_reaps_stalled_upload_and_emits_transfer_failed(server_factory) -> None:
    server = server_factory(idle_timeout_ms=200, watchdog_interval_ms=50)
    tmp_dir = server.storage_dir / ".tmp"

    with RawWireClient(server.host, server.port).connect() as client:
        _register_and_login(client, "wd_admin")
        gid = _create_group_and_admit(client, "watchdog-group")

        declared_size = 32_768
        partial = b"W" * 10_000
        full_sha = hashlib.sha256(b"W" * declared_size).hexdigest()

        init_resp = _assert_ok(
            client.request(
                "FILE_UPLOAD_INIT",
                {"groupId": gid, "path": "/stalled.bin", "fileSize": declared_size},
                req_id="wd-init",
            ),
            "wd-init",
        )
        transfer_id = uuid.UUID(init_resp["transferId"])
        staging_path = tmp_dir / f".upload_{transfer_id}.tmp"
        assert staging_path.is_file()

        client.send_raw(pack_binary_chunk(transfer_id, 0, partial))
        # Barrier ensures the server read and staged the partial 0x01 chunk before going idle.
        pong_pre = _assert_ok(
            client.request("HEARTBEAT_PING", {"timestamp": 1}, req_id="wd-barrier"),
            "wd-barrier",
        )
        assert pong_pre["pong"] is True

        # Watchdog (200ms idle timeout, 50ms interval) emits EVENT: TRANSFER_FAILED(TRANSFER_TIMEOUT) and reaps .tmp.
        tf_evt = _recv_event(client, "TRANSFER_FAILED", timeout=2.0, expect_event_id=False)
        assert tf_evt["transferId"] == str(transfer_id)
        assert tf_evt["direction"] == "UPLOAD"
        assert tf_evt["code"] == "TRANSFER_TIMEOUT"
        assert isinstance(tf_evt["message"], str) and tf_evt["message"]

        _wait_until(
            lambda: not staging_path.exists() and list(tmp_dir.iterdir()) == [],
            timeout=2.0,
            description="fast watchdog reaping stalled .tmp staging file",
        )

        finish_resp = client.request(
            "FILE_UPLOAD_FINISH",
            {"transferId": str(transfer_id), "sha256": full_sha},
            req_id="wd-finish",
        )
        _assert_err(finish_resp, "INVALID_TRANSFER", "wd-finish")

        assert list(tmp_dir.iterdir()) == []
        listing = _assert_ok(
            client.request("DIR_LIST", {"groupId": gid, "path": "/"}, req_id="wd-list"),
            "wd-list",
        )
        assert listing["entries"] == []
        assert not (server.storage_dir / "groups" / str(gid) / "stalled.bin").exists()


def test_restart_persistence_and_startup_reconciliation(server_factory, tmp_path: Path) -> None:
    storage_dir = tmp_path / "persistent_storage"
    payload = (b"durable-restart-payload-0123456789ABCDEF-" * 1_024)[:40_000]
    expected_sha = hashlib.sha256(payload).hexdigest()

    # Phase 1: Populate users, group, nested directory, and multi-chunk file, then stop server.
    s1 = server_factory(storage_dir=storage_dir)
    with (
        RawWireClient(s1.host, s1.port).connect() as alice,
        RawWireClient(s1.host, s1.port).connect() as bob,
    ):
        alice_info = _register_and_login(alice, "alice", "alice-secret", "Alice Persist")
        bob_info = _register_and_login(bob, "bob", "bob-secret", "Bob Persist")

        gid = _create_group_and_admit(alice, "durable-group", [bob])

        _assert_ok(
            alice.request(
                "DIR_CREATE",
                {"groupId": gid, "path": "/reports"},
                req_id="s1-mkdir",
            ),
            "s1-mkdir",
        )
        _recv_event(bob, "GROUP_DIR_CREATED")

        _upload_raw(bob, gid, "/reports/quarter1.bin", payload)
        _recv_event(alice, "GROUP_FILE_ADDED")

    s1.stop()

    # Phase 2: Plant realistic orphaned staging and DB temp files while server is offline.
    orphan_staging = storage_dir / ".tmp" / f".upload_{uuid.uuid4()}.tmp"
    orphan_staging.write_bytes(b"orphaned-upload-staging-data")

    orphan_entries_tmp = storage_dir / "db" / "entries.csv.tmp"
    orphan_entries_tmp.write_text("corrupt,orphaned,entries,tmp\n", encoding="utf-8")

    orphan_db_tmp = storage_dir / "db" / "db.tmp"
    orphan_db_tmp.write_text("orphaned-db-tmp\n", encoding="utf-8")

    # Phase 3: Start a new ServerMain on the same storage_dir (with a fresh --port 0).
    s2 = server_factory(storage_dir=storage_dir)
    assert s2.port != 0

    # Startup reconciliation runs before ServerMain begins listening.
    assert not orphan_staging.exists()
    assert list((storage_dir / ".tmp").iterdir()) == []
    assert not orphan_entries_tmp.exists()
    assert not orphan_db_tmp.exists()
    assert [p for p in (storage_dir / "db").iterdir() if p.name.endswith(".tmp")] == []

    # Verify accounts, group membership, persisted events, directory tree, metadata, and SHA-256 download survive restart.
    with (
        RawWireClient(s2.host, s2.port).connect() as alice2,
        RawWireClient(s2.host, s2.port).connect() as bob2,
    ):
        _assert_ok(alice2.hello(req_id="s2-hello-alice"), "s2-hello-alice")
        _assert_ok(bob2.hello(req_id="s2-hello-bob"), "s2-hello-bob")

        alice_login = _assert_ok(
            alice2.request(
                "AUTH_LOGIN",
                {"username": "alice", "password": "alice-secret"},
                req_id="s2-login-alice",
            ),
            "s2-login-alice",
        )
        bob_login = _assert_ok(
            bob2.request(
                "AUTH_LOGIN",
                {"username": "bob", "password": "bob-secret"},
                req_id="s2-login-bob",
            ),
            "s2-login-bob",
        )
        assert alice_login == alice_info
        assert bob_login == bob_info

        # Persisted events in EventStore survive restart.
        bob_sync = _assert_ok(bob2.request("EVENT_SYNC", {"afterEventId": 0}, req_id="s2-bob-sync"), "s2-bob-sync")
        assert [e["event"] for e in bob_sync["events"]] == ["JOIN_ACCEPTED", "GROUP_DIR_CREATED"]

        alice_groups = _assert_ok(
            alice2.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="s2-alice-groups"),
            "s2-alice-groups",
        )
        assert len(alice_groups["groups"]) == 1
        assert alice_groups["groups"][0]["groupId"] == gid
        assert alice_groups["groups"][0]["groupName"] == "durable-group"
        assert alice_groups["groups"][0]["role"] == "ADMIN"

        bob_groups = _assert_ok(
            bob2.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="s2-bob-groups"),
            "s2-bob-groups",
        )
        assert len(bob_groups["groups"]) == 1
        assert bob_groups["groups"][0]["groupId"] == gid
        assert bob_groups["groups"][0]["groupName"] == "durable-group"
        assert bob_groups["groups"][0]["role"] == "MEMBER"

        root_list = _assert_ok(
            alice2.request("DIR_LIST", {"groupId": gid, "path": "/"}, req_id="s2-root-list"),
            "s2-root-list",
        )
        assert [(e["name"], e["isDir"]) for e in root_list["entries"]] == [("reports", True)]

        reports_list = _assert_ok(
            bob2.request("DIR_LIST", {"groupId": gid, "path": "/reports"}, req_id="s2-reports-list"),
            "s2-reports-list",
        )
        assert len(reports_list["entries"]) == 1
        file_entry = reports_list["entries"][0]
        assert file_entry["name"] == "quarter1.bin"
        assert file_entry["isDir"] is False
        assert file_entry["size"] == len(payload)
        assert file_entry["author"] == "bob"

        file_info = _assert_ok(
            alice2.request(
                "ENTRY_INFO",
                {"groupId": gid, "path": "/reports/quarter1.bin"},
                req_id="s2-file-info",
            ),
            "s2-file-info",
        )
        assert file_info["size"] == len(payload)
        assert file_info["sha256"] == expected_sha
        assert file_info["author"] == "bob"

        dl_init = _assert_ok(
            alice2.request(
                "FILE_DOWNLOAD_INIT",
                {"groupId": gid, "path": "/reports/quarter1.bin", "offset": 0},
                req_id="s2-dl-init",
            ),
            "s2-dl-init",
        )
        assert dl_init["fileSize"] == len(payload)
        assert dl_init["sha256"] == expected_sha
        assert dl_init["offset"] == 0

        downloaded = _drain_download_chunks(
            alice2,
            uuid.UUID(dl_init["transferId"]),
            0,
            len(payload),
        )
        assert downloaded == payload
        assert hashlib.sha256(downloaded).hexdigest() == expected_sha
