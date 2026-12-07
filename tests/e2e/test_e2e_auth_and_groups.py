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
    assert "| guest]" in conn_out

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

    logout_out = alice.send_command("logout")
    assert "[CLIENT] AUTH_LOGOUT OK" in logout_out
    assert "| guest]" in logout_out

    relogin_out = alice.send_command("login alice pass1234")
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

    leave_out = bob.send_command(f"gleave {group_id}")
    assert "[CLIENT] GROUP_LEAVE OK" in leave_out

    members_after = alice.send_command(f"gmembers {group_id}")
    assert "[CLIENT] GROUP_MEMBERS OK" in members_after
    assert "alice" in members_after
    assert "bob" not in members_after

    bob_mine_after = bob.send_command("groups MY_GROUPS")
    assert "Groups (MY_GROUPS): 0" in bob_mine_after

    assert alice.quit() == 0
    assert "[CLIENT] Bye." in alice.full_output
    assert bob.quit() == 0
    assert "[CLIENT] Bye." in bob.full_output
