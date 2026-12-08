from __future__ import annotations

import pytest

from e2e.helpers import connect_and_login, extract_json_int


@pytest.mark.e2e
def test_e2e_restart_persistence(server_factory, client_factory, tmp_path):
    storage_dir = tmp_path / "persistent_storage"
    payload_bytes = bytes((i * 29 + 11) % 256 for i in range(45_000))

    server1 = server_factory(storage_dir=storage_dir)
    writer = client_factory(server1.port, name="writer")
    observer = client_factory(server1.port, name="observer")

    connect_and_login(writer, "127.0.0.1", server1.port, "persist_user", "pass1234", "Persist User")
    connect_and_login(observer, "127.0.0.1", server1.port, "persist_obs", "pass1234", "Persist Observer")
    group_id = extract_json_int(
        writer.send_command("gcreate persist_grp Durable storage"),
        "groupId",
    )
    obs_req = extract_json_int(observer.send_command(f"gjoin {group_id} watch"), "joinRequestId")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in writer.send_command(f"greview {obs_req} ACCEPT")
    assert observer.quit() == 0

    assert f"| group=#{group_id} dir=/" in writer.send_command(f"use {group_id}")
    assert "[CLIENT] DIR_CREATE OK" in writer.send_command("mkdir backups")
    assert f"| group=#{group_id} dir=/backups" in writer.send_command("cd backups")

    (writer.work_dir / "backup.bin").write_bytes(payload_bytes)
    up_out = writer.send_command("upload backup.bin", timeout=10.0)
    assert "[CLIENT] UPLOAD OK" in up_out
    assert "path=/backups/backup.bin" in up_out
    assert f"size={len(payload_bytes)}" in up_out

    assert writer.quit() == 0
    server1.stop()

    # Restart a fresh ServerMain on the exact same --storage directory
    server2 = server_factory(storage_dir=storage_dir)
    reader = client_factory(server2.port, name="reader")
    observer2 = client_factory(server2.port, name="observer_after")

    connect_and_login(
        reader,
        "127.0.0.1",
        server2.port,
        "persist_user",
        "pass1234",
        "Persist User",
        register=False,
    )
    groups_out = reader.send_command("groups MY_GROUPS")
    assert "persist_grp" in groups_out

    assert f"| group=#{group_id} dir=/" in reader.send_command(f"use {group_id}")
    ls_out = reader.send_command("ls /backups")
    assert "backup.bin" in ls_out

    info_out = reader.info("/backups/backup.bin")
    assert "[CLIENT] ENTRY_INFO OK" in info_out

    search_out = reader.search("backup")
    assert "[CLIENT] FILE_SEARCH OK" in search_out
    assert "/backups/backup.bin" in search_out

    dl_out = reader.send_command("download /backups/backup.bin restored.bin", timeout=10.0)
    assert "[CLIENT] DOWNLOAD VERIFIED OK" in dl_out
    assert (reader.work_dir / "restored.bin").read_bytes() == payload_bytes

    # Observer logging in after server restart receives persisted missed events via EVENT_SYNC
    assert f"[CLIENT] Connected to 127.0.0.1:{server2.port}" in observer2.send_command(
        f"connect 127.0.0.1 {server2.port}"
    )
    obs_login = observer2.send_command("login persist_obs pass1234")
    assert "[CLIENT] AUTH_LOGIN OK" in obs_login
    assert "/backups/backup.bin" in obs_login
    assert "[CLIENT] EVENT_SYNC complete" in obs_login

    assert reader.quit() == 0
    assert observer2.quit() == 0
    server2.stop()
