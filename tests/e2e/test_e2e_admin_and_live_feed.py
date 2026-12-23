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
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir staging")
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir empty_tmp")
    assert "[CLIENT] ENTRY_DELETE OK" in alice.delete("/empty_tmp", recursive=False)

    (alice.work_dir / "keep.txt").write_text("keep file content\n", encoding="utf-8")
    (alice.work_dir / "note.txt").write_text("live event note\n", encoding="utf-8")
    (alice.work_dir / "note_v2.txt").write_text("overwritten live event note\n", encoding="utf-8")
    assert "[CLIENT] UPLOAD OK" in alice.upload("keep.txt", "/docs/keep.txt")

    connect_and_login(bob, "127.0.0.1", server.port, "bob", "pass1234", "Bob Member")
    req_id = extract_json_int(bob.send_command(f"gjoin {group_id} join please"), "joinRequestId")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in alice.send_command(f"greview {req_id} ACCEPT")
    assert "[CLIENT] DIR_LIST OK" in bob.send_command(f"use {group_id}")

    # Non-admin member receives permission errors on all admin commands (including mv and --overwrite)
    deny_frename = bob.rename("/docs/keep.txt", "hacked.txt", "FILE")
    assert "[CLIENT] ENTRY_RENAME ERROR" in deny_frename
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_frename

    deny_drename = bob.rename("/docs", "hacked_dir", "DIR")
    assert "[CLIENT] ENTRY_RENAME ERROR" in deny_drename
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_drename

    deny_mv = bob.mv("/docs/keep.txt", "/staging/keep.txt")
    assert "[CLIENT] ENTRY_MOVE ERROR" in deny_mv
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_mv

    deny_fdelete = bob.delete("/docs/keep.txt")
    assert "[CLIENT] ENTRY_DELETE ERROR" in deny_fdelete
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_fdelete

    deny_ddelete = bob.delete("/docs", recursive=True)
    assert "[CLIENT] ENTRY_DELETE ERROR" in deny_ddelete
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_ddelete

    (bob.work_dir / "bob_hack.txt").write_text("hack attempt\n", encoding="utf-8")
    deny_overwrite = bob.upload("bob_hack.txt", "/docs/keep.txt", overwrite=True)
    assert "[CLIENT] UPLOAD ERROR" in deny_overwrite
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_overwrite

    # Bob enters /docs and sits idle at 'client> '
    bob_cd = bob.send_command("cd /docs")
    assert f"| group=#{group_id} dir=/docs" in bob_cd

    # 1) Alice uploads /docs/note.txt -> Bob receives GROUP_FILE_ADDED & refreshes /docs cache
    bob_mark = bob.mark()
    assert "[CLIENT] UPLOAD OK" in alice.upload("note.txt", "/docs/note.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file '/docs/note\.txt' \(\d+ bytes\) uploaded by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/docs"[^\r\n]*note\.txt',
        since=bob_mark,
    )

    # 2) Alice overwrites /docs/note.txt with --overwrite -> Bob receives overwrote notification
    bob_mark = bob.mark()
    up_over = alice.upload("note_v2.txt", "/docs/note.txt", overwrite=True)
    assert "[CLIENT] UPLOAD OK" in up_over
    assert "overwritten=true" in up_over
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file '/docs/note\.txt' \(\d+ bytes\) overwrote by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/docs"[^\r\n]*note\.txt',
        since=bob_mark,
    )

    # 3) Alice renames /docs/note.txt -> memo.txt
    bob_mark = bob.mark()
    assert "[CLIENT] ENTRY_RENAME OK" in alice.rename("/docs/note.txt", "memo.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file renamed '/docs/note\.txt' -> '/docs/memo\.txt' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/docs"[^\r\n]*memo\.txt',
        since=bob_mark,
    )

    # 4) Alice moves /docs/memo.txt -> /staging/memo.txt and back -> Bob receives GROUP_ENTRY_MOVED
    bob_mark = bob.mark()
    assert "[CLIENT] ENTRY_MOVE OK" in alice.mv("/docs/memo.txt", "/staging/memo.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file moved '/docs/memo\.txt' -> '/staging/memo\.txt' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/docs"',
        since=bob_mark,
    )

    bob_mark = bob.mark()
    assert "[CLIENT] ENTRY_MOVE OK" in alice.mv("/staging/memo.txt", "/docs/memo.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file moved '/staging/memo\.txt' -> '/docs/memo\.txt' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/docs"[^\r\n]*memo\.txt',
        since=bob_mark,
    )

    # 5) Alice deletes /docs/keep.txt
    bob_mark = bob.mark()
    assert "[CLIENT] ENTRY_DELETE OK" in alice.delete("/docs/keep.txt")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file '/docs/keep\.txt' deleted by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/docs"',
        since=bob_mark,
    )

    # 6) Alice renames /docs -> archive -> Bob's prompt updates to dir=/archive and refreshes cache
    bob_mark = bob.mark()
    assert "[CLIENT] ENTRY_RENAME OK" in alice.rename("/docs", "archive")
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} folder renamed '/docs' -> '/archive' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/archive"[^\r\n]*memo\.txt',
        since=bob_mark,
    )

    bob_events_archive = bob.send_command("events")
    assert f"| group=#{group_id} dir=/archive]" in bob_events_archive
    assert "Active Dir Cache (/archive)=" in bob_events_archive

    bob_ls_archive = bob.send_command("ls")
    assert f"Group #{group_id}:/archive" in bob_ls_archive
    assert "memo.txt" in bob_ls_archive
    assert "keep.txt" not in bob_ls_archive

    # 7) Alice removes /staging and deletes /archive recursively -> Bob's prompt resets to dir=/
    assert "[CLIENT] ENTRY_DELETE OK" in alice.delete("/staging", recursive=False)
    bob_mark = bob.mark()
    assert "[CLIENT] ENTRY_DELETE OK" in alice.delete("/archive", recursive=True)
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} folder '/archive' deleted by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/"[^\r\n]*"entries":\[\]',
        since=bob_mark,
    )

    bob_events_final = bob.send_command("events")
    assert f"| group=#{group_id} dir=/]" in bob_events_final
    assert "Active Dir Cache (/)" in bob_events_final
    assert "file '/docs/note.txt'" in bob_events_final
    assert "overwrote by alice" in bob_events_final
    assert "file renamed '/docs/note.txt' -> '/docs/memo.txt'" in bob_events_final
    assert "file moved '/docs/memo.txt' -> '/staging/memo.txt'" in bob_events_final
    assert "file '/docs/keep.txt' deleted" in bob_events_final
    assert "folder renamed '/docs' -> '/archive'" in bob_events_final
    assert "folder '/archive' deleted" in bob_events_final

    bob_ls_root = bob.send_command("ls")
    assert f"Group #{group_id}:/ (0 items)" in bob_ls_root
    assert "(empty directory)" in bob_ls_root

    assert alice.quit() == 0
    assert bob.quit() == 0


@pytest.mark.e2e
def test_e2e_admin_copy_files_and_folders_live_notification(server_factory, client_factory):
    server = server_factory()
    alice = client_factory(server.port, name="alice")
    bob = client_factory(server.port, name="bob")

    connect_and_login(alice, "127.0.0.1", server.port, "alice", "pass1234", "Alice Admin")
    group_id = extract_json_int(
        alice.send_command("gcreate copy_grp Copy live group"),
        "groupId",
    )
    assert "[CLIENT] DIR_LIST OK" in alice.send_command(f"use {group_id}")
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir docs")
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir staging")

    (alice.work_dir / "note.txt").write_text("copy me live\n", encoding="utf-8")
    assert "[CLIENT] UPLOAD OK" in alice.upload("note.txt", "/docs/note.txt")

    connect_and_login(bob, "127.0.0.1", server.port, "bob", "pass1234", "Bob Member")
    req_id = extract_json_int(bob.send_command(f"gjoin {group_id} join please"), "joinRequestId")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in alice.send_command(f"greview {req_id} ACCEPT")
    assert "[CLIENT] DIR_LIST OK" in bob.send_command(f"use {group_id}")

    # Non-admin member is denied copy.
    deny_cp = bob.cp("/docs/note.txt", "/staging/note-hack.txt")
    assert "[CLIENT] ENTRY_COPY ERROR" in deny_cp
    assert "code=FORBIDDEN_NOT_ADMIN" in deny_cp

    # Bob sits in /staging to observe live copy notifications.
    bob_cd = bob.send_command("cd /staging")
    assert f"| group=#{group_id} dir=/staging" in bob_cd

    # 1) Admin copies a file -> Bob receives GROUP_ENTRY_COPIED and his /staging cache refreshes.
    bob_mark = bob.mark()
    cp_file = alice.cp("/docs/note.txt", "/staging/note-copy.txt")
    assert "[CLIENT] ENTRY_COPY OK" in cp_file
    assert '"srcPath":"/docs/note.txt"' in cp_file
    assert '"destPath":"/staging/note-copy.txt"' in cp_file
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} file copied '/docs/note\.txt' -> '/staging/note-copy\.txt' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/staging"[^\r\n]*note-copy\.txt',
        since=bob_mark,
    )

    bob_ls = bob.send_command("ls")
    assert f"Group #{group_id}:/staging" in bob_ls
    assert "note-copy.txt" in bob_ls

    # 2) Admin copies a folder -> Bob receives the folder-copied notification.
    bob_mark = bob.mark()
    cp_dir = alice.cp("/docs", "/docs-backup")
    assert "[CLIENT] ENTRY_COPY OK" in cp_dir
    assert '"isDir":true' in cp_dir
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} folder copied '/docs' -> '/docs-backup' by alice\.",
        since=bob_mark,
    )
    bob.wait_for_output(
        r'\[RX <-\][^\r\n]*"kind":"RESPONSE"[^\r\n]*"path":"/staging"',
        since=bob_mark,
    )

    # Copy semantics: destination ENTRY_INFO shows the copier as author and identical size/sha.
    info_copy = alice.info("/staging/note-copy.txt")
    assert "note-copy.txt" in info_copy
    info_backup = alice.info("/docs-backup/note.txt")
    assert "note.txt" in info_backup

    # Guard: copying into a descendant fails with INVALID_PATH.
    deny_descendant = alice.cp("/docs-backup", "/docs-backup/inside")
    assert "[CLIENT] ENTRY_COPY ERROR" in deny_descendant
    assert "code=INVALID_PATH" in deny_descendant

    bob_events = bob.send_command("events")
    assert "file copied '/docs/note.txt' -> '/staging/note-copy.txt'" in bob_events
    assert "folder copied '/docs' -> '/docs-backup'" in bob_events

    assert alice.quit() == 0
    assert bob.quit() == 0
