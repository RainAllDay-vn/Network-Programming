from __future__ import annotations

import pytest

from e2e.helpers import connect_and_login, extract_json_int


@pytest.mark.e2e
def test_e2e_auth_and_groups(server_factory, client_factory):
    server = server_factory()
    alice = client_factory(server.port, name="alice")
    bob = client_factory(server.port, name="bob")

    assert "[State: DISCONNECTED]" in alice.full_output
    assert "client> " in alice.full_output

    conn_out = alice.send_command(f"connect 127.0.0.1 {server.port}")
    assert f"[CLIENT] Connected to 127.0.0.1:{server.port}" in conn_out
    assert "v2 negotiated" in conn_out
    assert "[State: NEGOTIATED " in conn_out
    assert "| guest]" in conn_out

    # Legacy 'unknown' menu command was removed in v2
    unknown_out = alice.send_command("unknown")
    assert "[CLIENT] Unknown option 'unknown'. Type 'help' for menu." in unknown_out

    reg_out = alice.send_command("register alice pass1234 Alice Wonderland")
    assert "[CLIENT] AUTH_REGISTER OK" in reg_out
    assert "Account created." in reg_out

    bad_login = alice.send_command("login alice wrongpass")
    assert "[CLIENT] AUTH_LOGIN ERROR" in bad_login
    assert "code=INVALID_CREDENTIALS" in bad_login
    assert "| guest]" in bad_login

    good_login = alice.send_command("login alice pass1234")
    assert "[CLIENT] AUTH_LOGIN OK" in good_login
    assert "| user=alice (id=" in good_login

    ping_out = alice.send_command("ping")
    assert "[CLIENT] HEARTBEAT_PING OK" in ping_out

    # Password change: bad current password fails, valid change updates credentials
    bad_pw = alice.passwd("wrongpass", "newpass99")
    assert "[CLIENT] AUTH_CHANGE_PASSWORD ERROR" in bad_pw
    assert "code=INVALID_CREDENTIALS" in bad_pw

    ok_pw = alice.passwd("pass1234", "newpass99")
    assert "[CLIENT] AUTH_CHANGE_PASSWORD OK" in ok_pw
    assert '"changed":true' in ok_pw

    logout_out = alice.send_command("logout")
    assert "[CLIENT] AUTH_LOGOUT OK" in logout_out
    assert "[State: NEGOTIATED " in logout_out
    assert "| guest]" in logout_out

    old_pw_login = alice.send_command("login alice pass1234")
    assert "[CLIENT] AUTH_LOGIN ERROR" in old_pw_login
    assert "code=INVALID_CREDENTIALS" in old_pw_login

    relogin_out = alice.send_command("login alice newpass99")
    assert "[CLIENT] AUTH_LOGIN OK" in relogin_out
    assert "| user=alice (id=" in relogin_out

    gcreate_out = alice.send_command("gcreate alpha Engineering files")
    assert "[CLIENT] GROUP_CREATE OK" in gcreate_out
    group_id = extract_json_int(gcreate_out, "groupId")

    groups_all = alice.send_command("groups ALL")
    assert "[CLIENT] GROUP_LIST OK" in groups_all
    assert "alpha" in groups_all
    assert "ADMIN" in groups_all

    groups_mine = alice.send_command("groups MY_GROUPS")
    assert "[CLIENT] GROUP_LIST OK" in groups_mine
    assert "alpha" in groups_mine

    connect_and_login(bob, "127.0.0.1", server.port, "bob", "secret99", "Bob Builder")
    bob_groups = bob.send_command("groups ALL")
    assert "alpha" in bob_groups
    assert "NONE" in bob_groups

    alice_mark = alice.mark()
    gjoin_1 = bob.send_command(f"gjoin {group_id} Please approve me")
    assert "[CLIENT] GROUP_JOIN_REQ OK" in gjoin_1
    req_id_1 = extract_json_int(gjoin_1, "joinRequestId")

    alice.wait_for_output(r'"event"\s*:\s*"JOIN_REQUESTED"', since=alice_mark)
    alice.wait_for_output(rf"New join request #{req_id_1} for group #{group_id}.*from bob", since=alice_mark)

    pending_out = alice.send_command(f"gpending {group_id}")
    assert "[CLIENT] GROUP_JOIN_LIST OK" in pending_out
    assert str(req_id_1) in pending_out
    assert "bob" in pending_out
    assert "Please approve me" in pending_out

    bob_mark = bob.mark()
    reject_out = alice.send_command(f"greview {req_id_1} REJECT")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in reject_out
    assert "REJECTED" in reject_out

    bob.wait_for_output(r'"event"\s*:\s*"JOIN_REJECTED"', since=bob_mark)
    bob.wait_for_output(
        rf"Your join request #{req_id_1} for group #{group_id} \(alpha\) was REJECTED\.",
        since=bob_mark,
    )

    gjoin_2 = bob.send_command(f"gjoin {group_id} Second attempt")
    assert "[CLIENT] GROUP_JOIN_REQ OK" in gjoin_2
    req_id_2 = extract_json_int(gjoin_2, "joinRequestId")

    bob_mark = bob.mark()
    accept_out = alice.send_command(f"greview {req_id_2} ACCEPT")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in accept_out
    assert "ACCEPTED" in accept_out

    bob.wait_for_output(r'"event"\s*:\s*"JOIN_ACCEPTED"', since=bob_mark)
    bob.wait_for_output(
        rf"Your join request #{req_id_2} for group #{group_id} \(alpha\) was ACCEPTED!",
        since=bob_mark,
    )

    members_out = bob.send_command(f"gmembers {group_id}")
    assert "[CLIENT] GROUP_MEMBERS OK" in members_out
    assert "alice" in members_out
    assert "ADMIN" in members_out
    assert "bob" in members_out
    assert "MEMBER" in members_out

    alice_mark = alice.mark()
    leave_out = bob.send_command(f"gleave {group_id}")
    assert "[CLIENT] GROUP_LEAVE OK" in leave_out

    alice.wait_for_output(
        rf"\[NOTIFICATION\] User bob left group #{group_id} \(alpha\)\.",
        since=alice_mark,
    )

    members_after = alice.send_command(f"gmembers {group_id}")
    assert "[CLIENT] GROUP_MEMBERS OK" in members_after
    assert f"Group #{group_id} Members (1)" in members_after
    assert "alice" in members_after
    assert "Bob Builder" not in members_after

    bob_mine_after = bob.send_command("groups MY_GROUPS")
    assert "Groups (MY_GROUPS): 0" in bob_mine_after

    assert alice.quit() == 0
    assert "[CLIENT] Bye." in alice.full_output
    assert bob.quit() == 0
    assert "[CLIENT] Bye." in bob.full_output


@pytest.mark.e2e
def test_e2e_myrequests_jcancel_and_offline_event_sync(server_factory, client_factory):
    server = server_factory()
    alice = client_factory(server.port, name="alice")
    bob = client_factory(server.port, name="bob")

    connect_and_login(alice, "127.0.0.1", server.port, "alice", "pass1234", "Alice Admin")
    connect_and_login(bob, "127.0.0.1", server.port, "bob", "pass1234", "Bob Applicant")

    group_id = extract_json_int(
        alice.send_command("gcreate sync_grp Offline sync group"),
        "groupId",
    )

    # Bob applies, inspects 'myrequests', and cancels via 'jcancel'
    alice_mark = alice.mark()
    gjoin_1 = bob.send_command(f"gjoin {group_id} Will cancel this")
    assert "[CLIENT] GROUP_JOIN_REQ OK" in gjoin_1
    req_id_1 = extract_json_int(gjoin_1, "joinRequestId")

    mine_pending = bob.myrequests("PENDING")
    assert "[CLIENT] GROUP_JOIN_MINE OK" in mine_pending
    assert str(req_id_1) in mine_pending
    assert "sync_grp" in mine_pending

    cancel_out = bob.jcancel(req_id_1)
    assert "[CLIENT] GROUP_JOIN_CANCEL OK" in cancel_out
    assert '"status":"CANCELLED"' in cancel_out

    alice.wait_for_output(
        rf"\[NOTIFICATION\] Join request #{req_id_1} for group #{group_id} \(sync_grp\) was cancelled by bob\.",
        since=alice_mark,
    )

    mine_cancelled = bob.myrequests("CANCELLED")
    assert "[CLIENT] GROUP_JOIN_MINE OK" in mine_cancelled
    assert "CANCELLED" in mine_cancelled

    # Bob submits a second request, then logs out while Alice approves and modifies workspace
    gjoin_2 = bob.send_command(f"gjoin {group_id} Offline approval test")
    assert "[CLIENT] GROUP_JOIN_REQ OK" in gjoin_2
    req_id_2 = extract_json_int(gjoin_2, "joinRequestId")
    assert "[CLIENT] AUTH_LOGOUT OK" in bob.send_command("logout")

    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in alice.send_command(f"greview {req_id_2} ACCEPT")
    assert "[CLIENT] DIR_LIST OK" in alice.send_command(f"use {group_id}")
    assert "[CLIENT] DIR_CREATE OK" in alice.send_command("mkdir offline_folder")

    # Bob logs back in -> ClientTui automatically triggers EVENT_SYNC
    login_out = bob.send_command("login bob pass1234")
    assert "[CLIENT] AUTH_LOGIN OK" in login_out
    assert f"Your join request #{req_id_2} for group #{group_id} (sync_grp) was ACCEPTED!" in login_out
    assert "[NOTIFICATION] Group #" in login_out
    assert "offline_folder" in login_out
    assert "[CLIENT] EVENT_SYNC complete" in login_out

    # Manual sync reports 0 new events after watermark advanced, and events shows lastEventId > 0
    manual_sync = bob.sync()
    assert "[CLIENT] EVENT_SYNC OK" in manual_sync
    assert "EVENT_SYNC complete (synced=0" in manual_sync

    events_out = bob.send_command("events")
    assert "lastEventId=0" not in events_out

    assert alice.quit() == 0
    assert bob.quit() == 0


@pytest.mark.e2e
def test_e2e_group_invite_live_notification_accept_reject_and_cancel(server_factory, client_factory):
    server = server_factory()
    alice = client_factory(server.port, name="alice")
    bob = client_factory(server.port, name="bob")
    carol = client_factory(server.port, name="carol")

    connect_and_login(alice, "127.0.0.1", server.port, "alice", "pass1234", "Alice Admin")
    connect_and_login(bob, "127.0.0.1", server.port, "bob", "pass1234", "Bob Invitee")
    connect_and_login(carol, "127.0.0.1", server.port, "carol", "pass1234", "Carol Invitee")

    group_id = extract_json_int(alice.send_command("gcreate inv_grp Live invite group"), "groupId")

    # Alice invites Bob; Bob receives a live INVITE_RECEIVED notification.
    bob_mark = bob.mark()
    inv_out = alice.send_command(f"ginvite {group_id} bob Welcome aboard")
    assert "[CLIENT] GROUP_INVITE OK" in inv_out
    invite_id = extract_json_int(inv_out, "inviteId")
    assert '"inviteeUsername":"bob"' in inv_out
    assert '"status":"PENDING"' in inv_out

    bob.wait_for_output(
        rf'\[NOTIFICATION\] New invite #{invite_id} for group #{group_id} \(inv_grp\) from alice: "Welcome aboard"',
        since=bob_mark,
    )

    mine_out = bob.send_command("myinvites")
    assert "[CLIENT] GROUP_INVITE_MINE OK" in mine_out
    assert str(invite_id) in mine_out
    assert "inv_grp" in mine_out

    # Bob accepts; Alice (the only other member) gets INVITE_ACCEPTED and GROUP_MEMBER_JOINED.
    alice_mark = alice.mark()
    accept_out = bob.send_command(f"irespond {invite_id} ACCEPT")
    assert "[CLIENT] GROUP_INVITE_RESPOND OK" in accept_out
    assert '"status":"ACCEPTED"' in accept_out

    alice.wait_for_output(
        rf"\[NOTIFICATION\] Invite #{invite_id} for group #{group_id} \(inv_grp\) was ACCEPTED by bob\.",
        since=alice_mark,
    )

    members_out = bob.send_command(f"gmembers {group_id}")
    assert "[CLIENT] GROUP_MEMBERS OK" in members_out
    assert "bob" in members_out
    assert "MEMBER" in members_out

    bob_groups = bob.send_command("groups MY_GROUPS")
    assert "inv_grp" in bob_groups

    # Reject flow for Carol.
    carol_mark = carol.mark()
    inv2_out = alice.send_command(f"ginvite {group_id} carol Join us too")
    assert "[CLIENT] GROUP_INVITE OK" in inv2_out
    invite2 = extract_json_int(inv2_out, "inviteId")
    carol.wait_for_output(
        rf'\[NOTIFICATION\] New invite #{invite2} for group #{group_id} \(inv_grp\) from alice: "Join us too"',
        since=carol_mark,
    )
    reject_out = carol.send_command(f"irespond {invite2} REJECT")
    assert "[CLIENT] GROUP_INVITE_RESPOND OK" in reject_out
    assert '"status":"REJECTED"' in reject_out
    alice.wait_for_output(
        rf"\[NOTIFICATION\] Invite #{invite2} for group #{group_id} \(inv_grp\) was REJECTED by carol\.",
        since=alice_mark,
    )

    # Cancel flow: invite Carol again, then cancel; Carol gets INVITE_CANCELLED.
    carol_mark = carol.mark()
    inv3_out = alice.send_command(f"ginvite {group_id} carol Third time")
    invite3 = extract_json_int(inv3_out, "inviteId")
    cancel_out = alice.send_command(f"icancel {invite3}")
    assert "[CLIENT] GROUP_INVITE_CANCEL OK" in cancel_out
    assert '"status":"CANCELLED"' in cancel_out
    carol.wait_for_output(
        rf"\[NOTIFICATION\] Invite #{invite3} for group #{group_id} \(inv_grp\) was cancelled\.",
        since=carol_mark,
    )

    # Admin invite list shows the CANCELLED invite; Carol sees it in myinvites too.
    ginvites_out = alice.send_command(f"ginvites {group_id} CANCELLED")
    assert "[CLIENT] GROUP_INVITE_LIST OK" in ginvites_out
    assert str(invite3) in ginvites_out

    mine_cancelled = carol.send_command("myinvites CANCELLED")
    assert "[CLIENT] GROUP_INVITE_MINE OK" in mine_cancelled
    assert str(invite3) in mine_cancelled

    # Re-invite after cancel works and Carol accepts this time.
    inv4_out = alice.send_command(f"ginvite {group_id} carol Final chance")
    invite4 = extract_json_int(inv4_out, "inviteId")
    assert invite4 != invite3
    assert '"status":"PENDING"' in inv4_out
    final_accept = carol.send_command(f"irespond {invite4} ACCEPT")
    assert '"status":"ACCEPTED"' in final_accept

    members_final = alice.send_command(f"gmembers {group_id}")
    assert "carol" in members_final

    assert alice.quit() == 0
    assert bob.quit() == 0
    assert carol.quit() == 0


@pytest.mark.e2e
def test_e2e_group_update_kick_transfer_admin_and_delete(server_factory, client_factory):
    server = server_factory()
    alice = client_factory(server.port, name="alice")
    bob = client_factory(server.port, name="bob")
    charlie = client_factory(server.port, name="charlie")

    alice_id = connect_and_login(alice, "127.0.0.1", server.port, "alice", "pass1234", "Alice Admin")
    bob_id = connect_and_login(bob, "127.0.0.1", server.port, "bob", "pass1234", "Bob Member")
    charlie_id = connect_and_login(charlie, "127.0.0.1", server.port, "charlie", "pass1234", "Charlie Next")

    group_id = extract_json_int(
        alice.send_command("gcreate mgmt_grp Original description"),
        "groupId",
    )

    bob_req = extract_json_int(bob.send_command(f"gjoin {group_id} bob join"), "joinRequestId")
    charlie_req = extract_json_int(charlie.send_command(f"gjoin {group_id} charlie join"), "joinRequestId")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in alice.send_command(f"greview {bob_req} ACCEPT")
    assert "[CLIENT] GROUP_JOIN_REVIEW OK" in alice.send_command(f"greview {charlie_req} ACCEPT")

    assert f"| group=#{group_id} dir=/" in bob.send_command(f"use {group_id}")
    assert f"| group=#{group_id} dir=/" in charlie.send_command(f"use {group_id}")

    # 1) Admin updates group metadata -> members receive GROUP_UPDATED
    bob_mark = bob.mark()
    upd_out = alice.gupdate(group_id, "mgmt_v2", "Renamed group description")
    assert "[CLIENT] GROUP_UPDATE OK" in upd_out
    assert '"groupName":"mgmt_v2"' in upd_out
    bob.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} updated to 'mgmt_v2' by alice\.",
        since=bob_mark,
    )

    # 2) Admin kicks Bob -> Bob receives GROUP_MEMBER_REMOVED and active workspace clears
    bob_mark = bob.mark()
    charlie_mark = charlie.mark()
    kick_out = alice.kick(group_id, bob_id)
    assert "[CLIENT] GROUP_KICK OK" in kick_out
    assert '"removed":true' in kick_out
    bob.wait_for_output(
        rf"\[NOTIFICATION\] User bob was removed from group #{group_id} \(mgmt_v2\) by alice\.",
        since=bob_mark,
    )
    charlie.wait_for_output(
        rf"\[NOTIFICATION\] User bob was removed from group #{group_id} \(mgmt_v2\) by alice\.",
        since=charlie_mark,
    )
    bob_ls_after_kick = bob.send_command("ls")
    assert "No active group selected" in bob_ls_after_kick

    # 3) Admin cannot leave before transferring ownership
    admin_leave = alice.send_command(f"gleave {group_id}")
    assert "[CLIENT] GROUP_LEAVE ERROR" in admin_leave
    assert "code=ADMIN_CANNOT_LEAVE" in admin_leave

    # 4) Alice transfers admin to Charlie, then leaves the group cleanly
    charlie_mark = charlie.mark()
    xfer_out = alice.transferadmin(group_id, charlie_id)
    assert "[CLIENT] GROUP_TRANSFER_ADMIN OK" in xfer_out
    assert f'"previousAdminUserId":{alice_id}' in xfer_out
    assert f'"newAdminUserId":{charlie_id}' in xfer_out
    charlie.wait_for_output(
        rf"\[NOTIFICATION\] Group #{group_id} \(mgmt_v2\) admin transferred to charlie \(id={charlie_id}\)\.",
        since=charlie_mark,
    )

    alice_leave = alice.send_command(f"gleave {group_id}")
    assert "[CLIENT] GROUP_LEAVE OK" in alice_leave

    # 5) Charlie (now Admin) deletes the group permanently
    del_grp = charlie.gdelete(group_id)
    assert "[CLIENT] GROUP_DELETE OK" in del_grp
    assert '"deleted":true' in del_grp

    charlie_groups = charlie.send_command("groups MY_GROUPS")
    assert "Groups (MY_GROUPS): 0" in charlie_groups

    assert alice.quit() == 0
    assert bob.quit() == 0
    assert charlie.quit() == 0
