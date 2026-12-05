from __future__ import annotations

import pytest

from e2e.helpers import connect_and_login, extract_json_int


@pytest.mark.e2e
def test_e2e_admin_and_live_feed(server_factory, client_factory):
    server = server_factory()
    alice = client_factory(server.port, name="alice")
    bob = client_factory(server.port, name="bob")

    connect_and_login(alice, "127.0.0.1", server.port, "alice", "pass1234", "Alice Admin")
    group_id = extract_json_int(
        alice.send_command("gcreate live_grp Live feed group"),
        "groupId",
    )
    assert "[CLIENT] DIR_LIST OK" in alice.send_command(f"use {group_id}")
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir docs")
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir empty_tmp")
    assert "[CLIENT] DIR_DELETE OK" in alice.send_command("ddelete /empty_tmp false")

    (alice.work_dir / "keep.txt").write_text("keep file content\n", encoding="utf-8")
    (alice.work_dir / "note.txt").write_text("live event note\n", encoding="utf-8")
    assert "[CLIENT] UPLOAD OK" in alice.send_command("upload keep.txt /docs/keep.txt")

    connect_and_login(bob, "127.0.0.1", server.port, "bob", "pass1234", "Bob Member")
    req_id = extract_json_int(bob.send_command(f"gjoin {group_id} join please"), "joinRequestId")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in alice.send_command(f"greview {req_id} ACCEPT")
    assert "[CLIENT] DIR_LIST OK" in bob.send_command(f"use {group_id}")

    # Non-admin member receives permission errors on all admin commands
    deny_frename = bob.send_command("frename /docs/keep.txt hacked.txt")
    assert "[CLIENT] FILE_RENAME ERROR" in deny_frename
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_frename

    deny_drename = bob.send_command("drename /docs hacked_dir")
    assert "[CLIENT] DIR_RENAME ERROR" in deny_drename
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_drename

    deny_fdelete = bob.send_command("fdelete /docs/keep.txt")
    assert "[CLIENT] FILE_DELETE ERROR" in deny_fdelete
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_fdelete

    deny_ddelete = bob.send_command("ddelete /docs true")
    assert "[CLIENT] DIR_DELETE ERROR" in deny_ddelete
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_ddelete

    # Bob enters /docs and sits idle at 'client> '
    bob_cd = bob.send_command("cd /docs")
    assert f"| group=#{group_id} dir=/docs" in bob_cd

    # 1) Alice uploads /docs/note.txt -> Bob receives GROUP_FILE_ADDED & refreshes /docs cache
    bob_mark = bob.mark()
    assert "[CLIENT] UPLOAD OK" in alice.send_command("upload note.txt /docs/note.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} new file '/docs/note\.txt'.*uploaded by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"cmd":"DIR_LIST"[^\r\n]*"dirPath":"/docs"[^\r\n]*note\.txt',
        since=bob_mark,
    )

    # 2) Alice renames /docs/note.txt -> memo.txt
    bob_mark = bob.mark()
    assert "[CLIENT] FILE_RENAME OK" in alice.send_command("frename /docs/note.txt memo.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file renamed '/docs/note\.txt' -> '/docs/memo\.txt' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"cmd":"DIR_LIST"[^\r\n]*"dirPath":"/docs"[^\r\n]*memo\.txt',
        since=bob_mark,
    )

    # 3) Alice deletes /docs/keep.txt
    bob_mark = bob.mark()
    assert "[CLIENT] FILE_DELETE OK" in alice.send_command("fdelete /docs/keep.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file '/docs/keep\.txt' deleted by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"cmd":"DIR_LIST"[^\r\n]*"dirPath":"/docs"',
        since=bob_mark,
    )

    # 4) Alice renames /docs -> archive -> Bob's prompt updates to dir=/archive and refreshes cache
    bob_mark = bob.mark()
    assert "[CLIENT] DIR_RENAME OK" in alice.send_command("drename /docs archive")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} folder renamed '/docs' -> '/archive' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"cmd":"DIR_LIST"[^\r\n]*"dirPath":"/archive"[^\r\n]*memo\.txt',
        since=bob_mark,
    )

    bob_events_archive = bob.send_command("events")
    assert f"| group=#{group_id} dir=/archive]" in bob_events_archive
    assert "Active Dir Cache (/archive)=" in bob_events_archive

    bob_ls_archive = bob.send_command("ls")
    assert f"Group #{group_id}:/archive" in bob_ls_archive
    assert "memo.txt" in bob_ls_archive
    assert "keep.txt" not in bob_ls_archive

    # 5) Alice deletes /archive recursively -> Bob's prompt resets to dir=/ and events shows history
    bob_mark = bob.mark()
    assert "[CLIENT] DIR_DELETE OK" in alice.send_command("ddelete /archive true")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} folder '/archive' deleted by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"cmd":"DIR_LIST"[^\r\n]*"dirPath":"/"[^\r\n]*"entries":\[\]',
        since=bob_mark,
    )

    bob_events_final = bob.send_command("events")
    assert f"| group=#{group_id} dir=/]" in bob_events_final
    assert "Active Dir Cache (/)" in bob_events_final
    assert "new file '/docs/note.txt'" in bob_events_final
    assert "file renamed '/docs/note.txt' -> '/docs/memo.txt'" in bob_events_final
    assert "file '/docs/keep.txt' deleted" in bob_events_final
    assert "folder renamed '/docs' -> '/archive'" in bob_events_final
    assert "folder '/archive' deleted" in bob_events_final

    bob_ls_root = bob.send_command("ls")
    assert f"Group #{group_id}:/ (0 items)" in bob_ls_root
    assert "(empty directory)" in bob_ls_root

    assert alice.quit() == 0
    assert bob.quit() == 0
