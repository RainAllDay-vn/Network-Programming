from __future__ import annotations

import hashlib

import pytest

from e2e.helpers import connect_and_login, extract_json_int


@pytest.mark.e2e
def test_e2e_files_and_resume(server_factory, client_factory):
    server = server_factory()
    alice = client_factory(server.port, name="alice")
    bob = client_factory(server.port, name="bob")

    connect_and_login(alice, "127.0.0.1", server.port, "alice", "pass1234", "Alice Admin")
    gcreate_out = alice.send_command("gcreate files_grp Shared workspace")
    group_id = extract_json_int(gcreate_out, "groupId")

    use_out = alice.send_command(f"use {group_id}")
    assert "[CLIENT] DIR_LIST OK" in use_out
    assert f"| group=#{group_id} dir=/" in use_out

    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir projects")
    cd_proj = alice.send_command("cd projects")
    assert f"| group=#{group_id} dir=/projects" in cd_proj

    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir specs")
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir nested /projects/specs")

    cd_nested = alice.send_command("cd /projects/specs/nested")
    assert f"| group=#{group_id} dir=/projects/specs/nested" in cd_nested

    cd_up = alice.send_command("cd ..")
    assert f"| group=#{group_id} dir=/projects/specs" in cd_up

    empty_bytes = b""
    mid_bytes = bytes((i * 31 + 7) % 256 for i in range(77_777))
    large_bytes = bytes((i * 17 + 3) % 256 for i in range(100 * 1024))

    (alice.work_dir / "empty.bin").write_bytes(empty_bytes)
    (alice.work_dir / "mid.bin").write_bytes(mid_bytes)
    (alice.work_dir / "large.bin").write_bytes(large_bytes)

    mid_sha = hashlib.sha256(mid_bytes).hexdigest()
    large_sha = hashlib.sha256(large_bytes).hexdigest()

    up_empty = alice.send_command("upload empty.bin /projects/specs/empty.bin")
    assert "[CLIENT] UPLOAD OK" in up_empty
    assert "size=0" in up_empty

    up_mid = alice.send_command("upload mid.bin /projects/specs/mid.bin", timeout=10.0)
    assert "[CLIENT] UPLOAD OK" in up_mid
    assert "size=77777" in up_mid
    assert f"sha256={mid_sha}" in up_mid

    up_large = alice.send_command("upload large.bin", timeout=10.0)
    assert "[CLIENT] UPLOAD OK" in up_large
    assert "path=/projects/specs/large.bin" in up_large
    assert f"size={len(large_bytes)}" in up_large
    assert f"sha256={large_sha}" in up_large

    ls_out = alice.send_command("ls")
    assert "nested" in ls_out
    assert "empty.bin" in ls_out
    assert "mid.bin" in ls_out
    assert "large.bin" in ls_out

    info_out = alice.send_command("info mid.bin")
    assert "[CLIENT] FILE_INFO OK" in info_out
    assert "File Info: /projects/specs/mid.bin" in info_out
    assert "77777 bytes" in info_out
    assert mid_sha in info_out
    assert "Author   : alice" in info_out

    connect_and_login(bob, "127.0.0.1", server.port, "bob", "pass1234", "Bob Member")
    req_id = extract_json_int(bob.send_command(f"gjoin {group_id} files access"), "joinRequestId")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in alice.send_command(f"greview {req_id} ACCEPT")

    bob_use = bob.send_command(f"use {group_id}")
    assert f"| group=#{group_id} dir=/" in bob_use
    bob_cd = bob.send_command("cd /projects/specs")
    assert f"| group=#{group_id} dir=/projects/specs" in bob_cd

    dl_empty = bob.send_command("download empty.bin dl_empty.bin")
    assert "[CLIENT] DOWNLOAD VERIFIED OK" in dl_empty
    assert (bob.work_dir / "dl_empty.bin").read_bytes() == empty_bytes

    dl_mid = bob.send_command("download mid.bin dl_mid.bin", timeout=10.0)
    assert "[CLIENT] DOWNLOAD VERIFIED OK" in dl_mid
    assert (bob.work_dir / "dl_mid.bin").read_bytes() == mid_bytes

    dl_large = bob.send_command("download large.bin dl_large.bin", timeout=10.0)
    assert "[CLIENT] DOWNLOAD VERIFIED OK" in dl_large
    assert (bob.work_dir / "dl_large.bin").read_bytes() == large_bytes

    # 1) Valid pre-seeded .part resume
    resume_offset = 40_000
    (bob.work_dir / "resume_valid.bin.part").write_bytes(large_bytes[:resume_offset])
    res_valid = bob.send_command("download /projects/specs/large.bin resume_valid.bin", timeout=10.0)
    assert f"[RESUME] Found partial file ({resume_offset} bytes)" in res_valid
    assert "[CLIENT] DOWNLOAD VERIFIED OK" in res_valid
    assert f"resumedFrom={resume_offset}" in res_valid
    assert (bob.work_dir / "resume_valid.bin").read_bytes() == large_bytes
    assert not (bob.work_dir / "resume_valid.bin.part").exists()

    # 2) Stale oversized .part recovery
    oversized = large_bytes + (b"STALE_TAIL" * 50)
    (bob.work_dir / "resume_oversized.bin.part").write_bytes(oversized)
    res_over = bob.send_command("download /projects/specs/large.bin resume_oversized.bin", timeout=10.0)
    assert f"[RESUME] Found partial file ({len(oversized)} bytes)" in res_over
    assert "INVALID_OFFSET" in res_over
    assert "[CLIENT] DOWNLOAD VERIFIED OK" in res_over
    assert "resumedFrom=0" in res_over
    assert (bob.work_dir / "resume_oversized.bin").read_bytes() == large_bytes
    assert not (bob.work_dir / "resume_oversized.bin.part").exists()

    # 3) Corrupted .part HASH_MISMATCH self-healing
    corrupt_prefix = bytearray(large_bytes[:resume_offset])
    for idx in range(0, len(corrupt_prefix), 100):
        corrupt_prefix[idx] ^= 0xFF
    (bob.work_dir / "resume_corrupt.bin.part").write_bytes(bytes(corrupt_prefix))
    res_corrupt = bob.send_command("download /projects/specs/large.bin resume_corrupt.bin", timeout=10.0)
    assert f"[RESUME] Found partial file ({resume_offset} bytes)" in res_corrupt
    assert f'"offset":{resume_offset}' in res_corrupt
    assert '"offset":0' in res_corrupt
    assert "[CLIENT] DOWNLOAD VERIFIED OK" in res_corrupt
    assert "resumedFrom=0" in res_corrupt
    assert (bob.work_dir / "resume_corrupt.bin").read_bytes() == large_bytes
    assert not (bob.work_dir / "resume_corrupt.bin.part").exists()

    assert alice.quit() == 0
    assert bob.quit() == 0
