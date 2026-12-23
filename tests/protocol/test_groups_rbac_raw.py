from __future__ import annotations

import hashlib
import json
import uuid

import pytest

from protocol.wire import TYPE_JSON, RawWireClient, pack_binary_chunk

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
    raw_text = frame.raw_payload.decode("utf-8")
    env = json.loads(raw_text)
    assert env["kind"] == "EVENT"
    assert env["event"] == expected_event
    assert "v" not in env
    assert "reqId" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert "error" not in env
    assert '"reqId"' not in raw_text
    assert '"cmd"' not in raw_text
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


def _register_and_login(
    client: RawWireClient,
    username: str,
    password: str = "pass1234",
    full_name: str | None = None,
) -> dict:
    _assert_ok(client.hello(req_id=f"hello-{username}"), f"hello-{username}")
    display_name = full_name or username.capitalize()
    reg = client.request(
        "AUTH_REGISTER",
        {"username": username, "password": password, "fullName": display_name},
        req_id=f"reg-{username}",
    )
    _assert_ok(reg, f"reg-{username}")
    login = client.request(
        "AUTH_LOGIN",
        {"username": username, "password": password},
        req_id=f"login-{username}",
    )
    return _assert_ok(login, f"login-{username}")


def _upload_small_file(
    client: RawWireClient,
    group_id: int,
    path: str,
    content: bytes,
    *,
    overwrite: bool = False,
) -> dict:
    init_resp = _assert_ok(
        client.request(
            "FILE_UPLOAD_INIT",
            {"groupId": group_id, "path": path, "fileSize": len(content), "overwrite": overwrite},
        ),
    )
    transfer_id = uuid.UUID(init_resp["transferId"])
    if content:
        client.send_raw(pack_binary_chunk(transfer_id, 0, content))
    sha256_hex = hashlib.sha256(content).hexdigest()
    return _assert_ok(
        client.request(
            "FILE_UPLOAD_FINISH",
            {"transferId": str(transfer_id), "sha256": sha256_hex},
        ),
    )


def test_group_lifecycle_create_list_join_review_members_leave(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as alice,
        RawWireClient(server.host, server.port).connect() as bob,
        RawWireClient(server.host, server.port).connect() as carol,
    ):
        alice_user = _register_and_login(alice, "alice", full_name="Alice Admin")
        bob_user = _register_and_login(bob, "bob", full_name="Bob Member")
        carol_user = _register_and_login(carol, "carol", full_name="Carol Applicant")

        alpha = _assert_ok(
            alice.request(
                "GROUP_CREATE",
                {"groupName": "alpha", "description": "Alpha team"},
                req_id="create-alpha",
            ),
            "create-alpha",
        )
        assert isinstance(alpha["groupId"], int)
        assert alpha["groupName"] == "alpha"
        assert alpha["description"] == "Alpha team"
        assert alpha["adminUserId"] == alice_user["userId"]
        assert alpha["adminUsername"] == "alice"
        assert alpha["role"] == "ADMIN"
        alpha_id = alpha["groupId"]

        beta = _assert_ok(
            alice.request(
                "GROUP_CREATE",
                {"groupName": "beta", "description": "Beta team"},
                req_id="create-beta",
            ),
            "create-beta",
        )
        gamma = _assert_ok(
            bob.request(
                "GROUP_CREATE",
                {"groupName": "gamma", "description": "Bob own group"},
                req_id="create-gamma",
            ),
            "create-gamma",
        )

        # GROUP_LIST: ALL vs MY_GROUPS
        bob_all = _assert_ok(
            bob.request("GROUP_LIST", {"filter": "ALL"}, req_id="bob-all"),
            "bob-all",
        )
        assert bob_all["filter"] == "ALL"
        by_name_all = {g["groupName"]: g for g in bob_all["groups"]}
        assert set(by_name_all.keys()) == {"alpha", "beta", "gamma"}
        assert by_name_all["alpha"]["groupId"] == alpha_id
        assert by_name_all["alpha"]["role"] == "NONE"
        assert by_name_all["alpha"]["adminUserId"] == alice_user["userId"]
        assert by_name_all["alpha"]["adminUsername"] == "alice"
        assert by_name_all["beta"]["groupId"] == beta["groupId"]
        assert by_name_all["beta"]["role"] == "NONE"
        assert by_name_all["gamma"]["groupId"] == gamma["groupId"]
        assert by_name_all["gamma"]["role"] == "ADMIN"
        assert by_name_all["gamma"]["adminUsername"] == "bob"

        bob_mine_before = _assert_ok(
            bob.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="bob-mine-before"),
            "bob-mine-before",
        )
        assert bob_mine_before["filter"] == "MY_GROUPS"
        assert [g["groupName"] for g in bob_mine_before["groups"]] == ["gamma"]

        # Bob & Carol submit join requests for alpha; admin receives JOIN_REQUESTED events.
        bob_join = _assert_ok(
            bob.request(
                "GROUP_JOIN_REQ",
                {"groupId": alpha_id, "message": "Hello alpha"},
                req_id="bob-join",
            ),
            "bob-join",
        )
        assert bob_join["groupId"] == alpha_id
        assert bob_join["status"] == "PENDING"
        bob_req_id = bob_join["joinRequestId"]
        _recv_event(alice, "JOIN_REQUESTED")

        # Duplicate pending join request -> JOIN_REQUEST_EXISTS; existing member/admin -> ALREADY_MEMBER.
        _assert_err(
            bob.request("GROUP_JOIN_REQ", {"groupId": alpha_id, "message": "Duplicate"}, req_id="bob-dup-join"),
            "JOIN_REQUEST_EXISTS",
            "bob-dup-join",
        )
        _assert_err(
            alice.request("GROUP_JOIN_REQ", {"groupId": alpha_id, "message": "Self join"}, req_id="alice-self-join"),
            "ALREADY_MEMBER",
            "alice-self-join",
        )

        carol_join = _assert_ok(
            carol.request(
                "GROUP_JOIN_REQ",
                {"groupId": alpha_id, "message": "Carol here"},
                req_id="carol-join",
            ),
            "carol-join",
        )
        assert carol_join["groupId"] == alpha_id
        assert carol_join["status"] == "PENDING"
        carol_req_id = carol_join["joinRequestId"]
        _recv_event(alice, "JOIN_REQUESTED")

        # Admin lists pending join requests.
        pending = _assert_ok(
            alice.request("GROUP_JOIN_LIST", {"groupId": alpha_id}, req_id="join-list-1"),
            "join-list-1",
        )
        assert pending["groupId"] == alpha_id
        assert len(pending["requests"]) == 2
        assert [r["username"] for r in pending["requests"]] == ["bob", "carol"]
        assert pending["requests"][0]["joinRequestId"] == bob_req_id
        assert pending["requests"][0]["message"] == "Hello alpha"
        assert pending["requests"][0]["status"] == "PENDING"
        assert pending["requests"][1]["joinRequestId"] == carol_req_id

        # Admin accepts Bob and rejects Carol.
        accept_resp = _assert_ok(
            alice.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": bob_req_id, "decision": "ACCEPT"},
                req_id="review-accept",
            ),
            "review-accept",
        )
        assert accept_resp == {
            "joinRequestId": bob_req_id,
            "groupId": alpha_id,
            "userId": bob_user["userId"],
            "status": "ACCEPTED",
        }
        _recv_event(bob, "JOIN_ACCEPTED")
        joined_evt = _recv_event(alice, "GROUP_MEMBER_JOINED")
        assert joined_evt == {
            "groupId": alpha_id,
            "groupName": "alpha",
            "userId": bob_user["userId"],
            "username": "bob",
            "byUser": "alice",
        }

        reject_resp = _assert_ok(
            alice.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": carol_req_id, "decision": "REJECT"},
                req_id="review-reject",
            ),
            "review-reject",
        )
        assert reject_resp == {
            "joinRequestId": carol_req_id,
            "groupId": alpha_id,
            "userId": carol_user["userId"],
            "status": "REJECTED",
        }
        _recv_event(carol, "JOIN_REJECTED")

        pending_after = _assert_ok(
            alice.request("GROUP_JOIN_LIST", {"groupId": alpha_id}, req_id="join-list-2"),
            "join-list-2",
        )
        assert pending_after["requests"] == []

        # Membership reflected in GROUP_LIST (MY_GROUPS) and GROUP_MEMBERS.
        bob_mine_after = _assert_ok(
            bob.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="bob-mine-after"),
            "bob-mine-after",
        )
        by_name_bob = {g["groupName"]: g for g in bob_mine_after["groups"]}
        assert set(by_name_bob.keys()) == {"alpha", "gamma"}
        assert by_name_bob["alpha"]["role"] == "MEMBER"

        carol_mine = _assert_ok(
            carol.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="carol-mine"),
            "carol-mine",
        )
        assert carol_mine["groups"] == []

        members = _assert_ok(
            bob.request("GROUP_MEMBERS", {"groupId": alpha_id}, req_id="members-alpha"),
            "members-alpha",
        )
        assert members["groupId"] == alpha_id
        assert [m["username"] for m in members["members"]] == ["alice", "bob"]
        assert [m["role"] for m in members["members"]] == ["ADMIN", "MEMBER"]
        assert members["members"][0]["userId"] == alice_user["userId"]
        assert members["members"][1]["userId"] == bob_user["userId"]

        # Admin cannot leave own group; regular member can leave (and emits GROUP_MEMBER_LEFT).
        admin_leave = alice.request("GROUP_LEAVE", {"groupId": alpha_id}, req_id="admin-leave")
        _assert_err(admin_leave, "ADMIN_CANNOT_LEAVE", "admin-leave")

        bob_leave = _assert_ok(
            bob.request("GROUP_LEAVE", {"groupId": alpha_id}, req_id="bob-leave"),
            "bob-leave",
        )
        assert bob_leave == {"groupId": alpha_id, "left": True}
        left_evt = _recv_event(alice, "GROUP_MEMBER_LEFT")
        assert left_evt == {
            "groupId": alpha_id,
            "groupName": "alpha",
            "userId": bob_user["userId"],
            "username": "bob",
        }

        bob_after_leave = bob.request("GROUP_MEMBERS", {"groupId": alpha_id}, req_id="bob-members-after")
        _assert_err(bob_after_leave, "FORBIDDEN_NOT_MEMBER", "bob-members-after")

        alice_after_leave = _assert_ok(
            alice.request("GROUP_MEMBERS", {"groupId": alpha_id}, req_id="alice-members-after"),
            "alice-members-after",
        )
        assert [m["username"] for m in alice_after_leave["members"]] == ["alice"]


def test_four_tier_rbac_matrix_and_rbac_before_validation(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member,
        RawWireClient(server.host, server.port).connect() as non_member,
        RawWireClient(server.host, server.port).connect() as guest,
        RawWireClient(server.host, server.port).connect() as applicant,
    ):
        _register_and_login(admin, "admin_u")
        mem_user = _register_and_login(member, "member_u")
        _register_and_login(non_member, "outsider_u")
        _register_and_login(applicant, "applicant_u")
        # guest negotiates HELLO but intentionally stays unauthenticated.
        _assert_ok(guest.hello(req_id="guest-hello"), "guest-hello")

        group = _assert_ok(
            admin.request("GROUP_CREATE", {"groupName": "rbac-grp", "description": "RBAC"}),
        )
        gid = group["groupId"]

        # Seed directories and files before member joins so no broadcast events occur yet.
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/docs"}))
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/trash_dir"}))
        _upload_small_file(admin, gid, "/readme.txt", b"hello")
        _upload_small_file(admin, gid, "/stale.txt", b"stale")

        # Admit member_u as regular MEMBER.
        mem_req = _assert_ok(
            member.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "member"}),
        )
        _recv_event(admin, "JOIN_REQUESTED")
        _assert_ok(
            admin.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": mem_req["joinRequestId"], "decision": "ACCEPT"},
            ),
        )
        _recv_event(member, "JOIN_ACCEPTED")
        _recv_event(admin, "GROUP_MEMBER_JOINED")

        # Keep one pending join request from applicant_u for GROUP_JOIN_REVIEW RBAC checks.
        pending_req = _assert_ok(
            applicant.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "pending"}),
        )
        pending_req_id = pending_req["joinRequestId"]
        _recv_event(admin, "JOIN_REQUESTED")

        member_cmds: list[tuple[str, dict]] = [
            ("GROUP_MEMBERS", {"groupId": gid}),
            ("GROUP_LEAVE", {"groupId": gid}),
            ("DIR_LIST", {"groupId": gid, "path": "/"}),
            ("DIR_CREATE", {"groupId": gid, "path": "/probe_dir"}),
            ("ENTRY_INFO", {"groupId": gid, "path": "/readme.txt"}),
            ("FILE_SEARCH", {"groupId": gid, "query": "readme"}),
            ("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/probe.bin", "fileSize": 4}),
            ("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/readme.txt"}),
        ]
        admin_cmds: list[tuple[str, dict]] = [
            ("GROUP_UPDATE", {"groupId": gid, "description": "Updated"}),
            ("GROUP_JOIN_LIST", {"groupId": gid}),
            ("GROUP_JOIN_REVIEW", {"joinRequestId": pending_req_id, "decision": "REJECT"}),
            ("GROUP_KICK", {"groupId": gid, "targetUserId": mem_user["userId"]}),
            ("GROUP_TRANSFER_ADMIN", {"groupId": gid, "targetUserId": mem_user["userId"]}),
            ("GROUP_DELETE", {"groupId": gid}),
            ("ENTRY_RENAME", {"groupId": gid, "path": "/readme.txt", "newName": "readme2.txt", "expectedType": "FILE"}),
            ("ENTRY_MOVE", {"groupId": gid, "path": "/readme.txt", "destPath": "/docs/readme.txt"}),
            ("ENTRY_DELETE", {"groupId": gid, "path": "/stale.txt"}),
        ]

        # Tier 1: Guest -> UNAUTHENTICATED for member, admin, and overwrite upload commands.
        for cmd, payload in member_cmds + admin_cmds:
            _assert_err(guest.request(cmd, payload), "UNAUTHENTICATED")
        _assert_err(
            guest.request(
                "FILE_UPLOAD_INIT",
                {"groupId": gid, "path": "/readme.txt", "fileSize": 1, "overwrite": True},
            ),
            "UNAUTHENTICATED",
        )

        # Tier 2: Non-member -> FORBIDDEN_NOT_MEMBER on member cmds (and overwrite upload), FORBIDDEN_NOT_ADMIN on admin cmds.
        for cmd, payload in member_cmds:
            _assert_err(non_member.request(cmd, payload), "FORBIDDEN_NOT_MEMBER")
        _assert_err(
            non_member.request(
                "FILE_UPLOAD_INIT",
                {"groupId": gid, "path": "/readme.txt", "fileSize": 1, "overwrite": True},
            ),
            "FORBIDDEN_NOT_MEMBER",
        )
        for cmd, payload in admin_cmds:
            _assert_err(non_member.request(cmd, payload), "FORBIDDEN_NOT_ADMIN")

        # RBAC-before-validation checks: auth/RBAC errors precede path/offset/size validation.
        _assert_err(
            non_member.request("FILE_DOWNLOAD_INIT", {"groupId": gid, "path": "/../bad", "offset": -5}),
            "FORBIDDEN_NOT_MEMBER",
        )
        _assert_err(
            non_member.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/../bad", "fileSize": 10**12}),
            "FORBIDDEN_NOT_MEMBER",
        )
        _assert_err(
            member.request("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/../bad", "fileSize": 10**12, "overwrite": True}),
            "FORBIDDEN_NOT_ADMIN",
        )
        _assert_err(
            member.request("ENTRY_MOVE", {"groupId": gid, "path": "/", "destPath": "/../bad"}),
            "FORBIDDEN_NOT_ADMIN",
        )
        _assert_err(
            member.request("ENTRY_RENAME", {"groupId": gid, "path": "/", "newName": ".."}),
            "FORBIDDEN_NOT_ADMIN",
        )
        _assert_err(
            member.request("ENTRY_DELETE", {"groupId": gid, "path": "/"}),
            "FORBIDDEN_NOT_ADMIN",
        )

        # Tier 3: Regular Member -> allowed on member cmds, FORBIDDEN_NOT_ADMIN on admin cmds.
        _assert_ok(member.request("GROUP_MEMBERS", {"groupId": gid}))
        _assert_ok(member.request("DIR_LIST", {"groupId": gid, "path": "/"}))
        _assert_ok(member.request("ENTRY_INFO", {"groupId": gid, "path": "/readme.txt"}))
        _assert_ok(member.request("DIR_CREATE", {"groupId": gid, "path": "/member_dir"}))
        dir_evt = _recv_event(admin, "GROUP_DIR_CREATED")
        assert dir_evt == {"groupId": gid, "path": "/member_dir", "byUser": "member_u"}

        for cmd, payload in admin_cmds:
            _assert_err(member.request(cmd, payload), "FORBIDDEN_NOT_ADMIN")
        _assert_err(
            member.request(
                "FILE_UPLOAD_INIT",
                {"groupId": gid, "path": "/readme.txt", "fileSize": 1, "overwrite": True},
            ),
            "FORBIDDEN_NOT_ADMIN",
        )

        # Tier 4: Admin -> allowed on all admin commands (and member commands except GROUP_LEAVE).
        _assert_ok(admin.request("GROUP_MEMBERS", {"groupId": gid}))
        _assert_ok(admin.request("DIR_LIST", {"groupId": gid, "path": "/"}))
        _assert_err(admin.request("GROUP_LEAVE", {"groupId": gid}), "ADMIN_CANNOT_LEAVE")

        join_list = _assert_ok(admin.request("GROUP_JOIN_LIST", {"groupId": gid}))
        assert [r["joinRequestId"] for r in join_list["requests"]] == [pending_req_id]

        reviewed = _assert_ok(
            admin.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": pending_req_id, "decision": "REJECT"},
            ),
        )
        assert reviewed["status"] == "REJECTED"
        _recv_event(applicant, "JOIN_REJECTED")

        renamed_file = _assert_ok(
            admin.request(
                "ENTRY_RENAME",
                {"groupId": gid, "path": "/readme.txt", "newName": "readme2.txt", "expectedType": "FILE"},
            ),
        )
        assert renamed_file["newPath"] == "/readme2.txt"
        assert renamed_file["isDir"] is False
        _recv_event(member, "GROUP_ENTRY_RENAMED")

        renamed_dir = _assert_ok(
            admin.request(
                "ENTRY_RENAME",
                {"groupId": gid, "path": "/docs", "newName": "docs2", "expectedType": "DIR"},
            ),
        )
        assert renamed_dir["newPath"] == "/docs2"
        assert renamed_dir["isDir"] is True
        _recv_event(member, "GROUP_ENTRY_RENAMED")

        deleted_file = _assert_ok(admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/stale.txt"}))
        assert deleted_file["deleted"] is True
        assert deleted_file["isDir"] is False
        _recv_event(member, "GROUP_ENTRY_DELETED")

        deleted_dir = _assert_ok(
            admin.request("ENTRY_DELETE", {"groupId": gid, "path": "/trash_dir", "recursive": False}),
        )
        assert deleted_dir["deleted"] is True
        assert deleted_dir["isDir"] is True
        _recv_event(member, "GROUP_ENTRY_DELETED")


def test_realtime_join_events_on_secondary_sockets(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin_listener,
        RawWireClient(server.host, server.port).connect() as requester_one,
        RawWireClient(server.host, server.port).connect() as requester_two,
    ):
        _register_and_login(admin_listener, "eve_admin")
        bob = _register_and_login(requester_one, "bob_req")
        _register_and_login(requester_two, "carol_req")

        created = _assert_ok(
            admin_listener.request(
                "GROUP_CREATE",
                {"groupName": "event-room", "description": "Realtime events"},
            ),
        )
        gid = created["groupId"]

        # Bob requests join -> admin_listener receives unsolicited Type 0x00 JOIN_REQUESTED frame.
        bob_join = _assert_ok(
            requester_one.request(
                "GROUP_JOIN_REQ",
                {"groupId": gid, "message": "Let Bob in"},
            ),
        )
        bob_req_id = bob_join["joinRequestId"]

        join_evt_bob = _recv_event(admin_listener, "JOIN_REQUESTED")
        assert join_evt_bob == {
            "joinRequestId": bob_req_id,
            "groupId": gid,
            "groupName": "event-room",
            "applicantUserId": bob["userId"],
            "applicantUsername": "bob_req",
            "message": "Let Bob in",
        }

        # Carol requests join -> admin_listener receives unsolicited Type 0x00 JOIN_REQUESTED frame.
        carol_join = _assert_ok(
            requester_two.request(
                "GROUP_JOIN_REQ",
                {"groupId": gid, "message": "Let Carol in"},
            ),
        )
        carol_req_id = carol_join["joinRequestId"]

        join_evt_carol = _recv_event(admin_listener, "JOIN_REQUESTED")
        assert join_evt_carol["joinRequestId"] == carol_req_id
        assert join_evt_carol["groupId"] == gid
        assert join_evt_carol["groupName"] == "event-room"
        assert join_evt_carol["applicantUsername"] == "carol_req"
        assert join_evt_carol["message"] == "Let Carol in"

        # Admin accepts Bob -> requester_one receives JOIN_ACCEPTED; admin receives GROUP_MEMBER_JOINED?
        # Wait: admin_listener is excluded? No, GROUP_MEMBER_JOINED is sent to existing members excluding applicant.
        _assert_ok(
            admin_listener.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": bob_req_id, "decision": "ACCEPT"},
            ),
        )
        accepted_evt = _recv_event(requester_one, "JOIN_ACCEPTED")
        assert accepted_evt == {
            "joinRequestId": bob_req_id,
            "groupId": gid,
            "groupName": "event-room",
        }
        joined_evt = _recv_event(admin_listener, "GROUP_MEMBER_JOINED")
        assert joined_evt == {
            "groupId": gid,
            "groupName": "event-room",
            "userId": bob["userId"],
            "username": "bob_req",
            "byUser": "eve_admin",
        }

        # Admin rejects Carol -> requester_two receives unsolicited Type 0x00 JOIN_REJECTED frame.
        _assert_ok(
            admin_listener.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": carol_req_id, "decision": "REJECT"},
            ),
        )
        rejected_evt = _recv_event(requester_two, "JOIN_REJECTED")
        assert rejected_evt == {
            "joinRequestId": carol_req_id,
            "groupId": gid,
            "groupName": "event-room",
        }


def test_group_join_mine_and_join_cancel(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as applicant,
        RawWireClient(server.host, server.port).connect() as outsider,
    ):
        _register_and_login(admin, "jc_admin")
        app_user = _register_and_login(applicant, "jc_applicant")
        _register_and_login(outsider, "jc_outsider")

        g1 = _assert_ok(admin.request("GROUP_CREATE", {"groupName": "cancel-g1", "description": "G1"}))["groupId"]
        g2 = _assert_ok(admin.request("GROUP_CREATE", {"groupName": "cancel-g2", "description": "G2"}))["groupId"]

        req1 = _assert_ok(applicant.request("GROUP_JOIN_REQ", {"groupId": g1, "message": "Try 1"}))
        req1_id = req1["joinRequestId"]
        _recv_event(admin, "JOIN_REQUESTED")

        req2 = _assert_ok(applicant.request("GROUP_JOIN_REQ", {"groupId": g2, "message": "Try 2"}))
        req2_id = req2["joinRequestId"]
        _recv_event(admin, "JOIN_REQUESTED")

        # Accept req2 so applicant has one ACCEPTED and one PENDING request.
        _assert_ok(admin.request("GROUP_JOIN_REVIEW", {"joinRequestId": req2_id, "decision": "ACCEPT"}))
        _recv_event(applicant, "JOIN_ACCEPTED")
        _recv_event(admin, "GROUP_MEMBER_JOINED")

        mine_all = _assert_ok(applicant.request("GROUP_JOIN_MINE", {}))
        assert [(r["joinRequestId"], r["status"]) for r in mine_all["requests"]] == [
            (req1_id, "PENDING"),
            (req2_id, "ACCEPTED"),
        ]
        assert mine_all["requests"][0]["groupName"] == "cancel-g1"
        assert mine_all["requests"][0]["reviewedAt"] is None
        assert isinstance(mine_all["requests"][1]["reviewedAt"], int)

        mine_pending = _assert_ok(applicant.request("GROUP_JOIN_MINE", {"status": "PENDING"}))
        assert [r["joinRequestId"] for r in mine_pending["requests"]] == [req1_id]

        # Non-owner cannot cancel req1 -> FORBIDDEN_NOT_OWNER.
        _assert_err(outsider.request("GROUP_JOIN_CANCEL", {"joinRequestId": req1_id}), "FORBIDDEN_NOT_OWNER")
        _assert_err(admin.request("GROUP_JOIN_CANCEL", {"joinRequestId": req1_id}), "FORBIDDEN_NOT_OWNER")

        # Cannot cancel already-accepted req2 -> JOIN_REQUEST_ALREADY_REVIEWED.
        _assert_err(
            applicant.request("GROUP_JOIN_CANCEL", {"joinRequestId": req2_id}),
            "JOIN_REQUEST_ALREADY_REVIEWED",
        )

        # Applicant cancels pending req1 -> CANCELLED + JOIN_CANCELLED event to admin.
        cancelled = _assert_ok(applicant.request("GROUP_JOIN_CANCEL", {"joinRequestId": req1_id}))
        assert cancelled == {"joinRequestId": req1_id, "groupId": g1, "status": "CANCELLED"}

        cancel_evt = _recv_event(admin, "JOIN_CANCELLED")
        assert cancel_evt == {
            "joinRequestId": req1_id,
            "groupId": g1,
            "groupName": "cancel-g1",
            "applicantUserId": app_user["userId"],
            "applicantUsername": "jc_applicant",
        }

        # Double-cancel or admin review after cancel -> JOIN_REQUEST_ALREADY_REVIEWED.
        _assert_err(
            applicant.request("GROUP_JOIN_CANCEL", {"joinRequestId": req1_id}),
            "JOIN_REQUEST_ALREADY_REVIEWED",
        )
        _assert_err(
            admin.request("GROUP_JOIN_REVIEW", {"joinRequestId": req1_id, "decision": "ACCEPT"}),
            "JOIN_REQUEST_ALREADY_REVIEWED",
        )

        mine_cancelled = _assert_ok(applicant.request("GROUP_JOIN_MINE", {"status": "CANCELLED"}))
        assert [r["joinRequestId"] for r in mine_cancelled["requests"]] == [req1_id]

        # Applicant can submit a new join request after cancelling.
        req1_again = _assert_ok(applicant.request("GROUP_JOIN_REQ", {"groupId": g1, "message": "Try again"}))
        assert req1_again["joinRequestId"] != req1_id
        assert req1_again["status"] == "PENDING"
        _recv_event(admin, "JOIN_REQUESTED")


def test_group_update_transfer_admin_kick_and_delete(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as alice,
        RawWireClient(server.host, server.port).connect() as bob,
        RawWireClient(server.host, server.port).connect() as carol,
    ):
        alice_u = _register_and_login(alice, "adm_alice")
        bob_u = _register_and_login(bob, "adm_bob")
        carol_u = _register_and_login(carol, "adm_carol")

        gid = _assert_ok(alice.request("GROUP_CREATE", {"groupName": "team-one", "description": "Initial"}))["groupId"]
        _assert_ok(alice.request("GROUP_CREATE", {"groupName": "team-two", "description": "Other"}))

        for user_sock in (bob, carol):
            jr = _assert_ok(user_sock.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "hi"}))
            _recv_event(alice, "JOIN_REQUESTED")
            _assert_ok(alice.request("GROUP_JOIN_REVIEW", {"joinRequestId": jr["joinRequestId"], "decision": "ACCEPT"}))
            _recv_event(user_sock, "JOIN_ACCEPTED")
            _recv_event(alice, "GROUP_MEMBER_JOINED")
            if user_sock is carol:
                _recv_event(bob, "GROUP_MEMBER_JOINED")

        # GROUP_UPDATE: missing fields -> BAD_REQUEST; duplicate name -> ALREADY_EXISTS; valid -> GROUP_UPDATED.
        _assert_err(alice.request("GROUP_UPDATE", {"groupId": gid}), "BAD_REQUEST")
        _assert_err(alice.request("GROUP_UPDATE", {"groupId": gid, "groupName": "team-two"}), "ALREADY_EXISTS")

        updated = _assert_ok(
            alice.request(
                "GROUP_UPDATE",
                {"groupId": gid, "groupName": "team-prime", "description": "Updated desc"},
            ),
        )
        assert updated == {"groupId": gid, "groupName": "team-prime", "description": "Updated desc"}
        for listener in (bob, carol):
            assert _recv_event(listener, "GROUP_UPDATED") == {
                "groupId": gid,
                "groupName": "team-prime",
                "description": "Updated desc",
                "byUser": "adm_alice",
            }

        # GROUP_KICK: cannot kick admin or non-member; kicking carol emits GROUP_MEMBER_REMOVED.
        _assert_err(
            alice.request("GROUP_KICK", {"groupId": gid, "targetUserId": alice_u["userId"]}),
            "CANNOT_KICK_ADMIN",
        )
        _assert_err(
            alice.request("GROUP_KICK", {"groupId": gid, "targetUserId": 999_999}),
            "NOT_FOUND",
        )
        kicked = _assert_ok(
            alice.request("GROUP_KICK", {"groupId": gid, "targetUserId": carol_u["userId"]}),
        )
        assert kicked == {"groupId": gid, "userId": carol_u["userId"], "removed": True}
        for listener in (alice, carol, bob):
            assert _recv_event(listener, "GROUP_MEMBER_REMOVED") == {
                "groupId": gid,
                "groupName": "team-prime",
                "userId": carol_u["userId"],
                "username": "adm_carol",
                "byUser": "adm_alice",
            }
        _assert_err(carol.request("GROUP_MEMBERS", {"groupId": gid}), "FORBIDDEN_NOT_MEMBER")

        # GROUP_TRANSFER_ADMIN: self -> BAD_REQUEST; non-member -> NOT_FOUND; bob -> succeeds.
        _assert_err(
            alice.request("GROUP_TRANSFER_ADMIN", {"groupId": gid, "targetUserId": alice_u["userId"]}),
            "BAD_REQUEST",
        )
        _assert_err(
            alice.request("GROUP_TRANSFER_ADMIN", {"groupId": gid, "targetUserId": carol_u["userId"]}),
            "NOT_FOUND",
        )
        transferred = _assert_ok(
            alice.request("GROUP_TRANSFER_ADMIN", {"groupId": gid, "targetUserId": bob_u["userId"]}),
        )
        assert transferred == {
            "groupId": gid,
            "previousAdminUserId": alice_u["userId"],
            "newAdminUserId": bob_u["userId"],
        }
        for listener in (alice, bob):
            assert _recv_event(listener, "GROUP_ADMIN_TRANSFERRED") == {
                "groupId": gid,
                "groupName": "team-prime",
                "previousAdminUserId": alice_u["userId"],
                "newAdminUserId": bob_u["userId"],
                "newAdminUsername": "adm_bob",
            }

        # Former admin (alice) is now MEMBER; new admin (bob) can delete the group.
        _assert_err(alice.request("GROUP_DELETE", {"groupId": gid}), "FORBIDDEN_NOT_ADMIN")
        _upload_small_file(bob, gid, "/final.txt", b"bye")
        _recv_event(alice, "GROUP_FILE_ADDED")

        deleted = _assert_ok(bob.request("GROUP_DELETE", {"groupId": gid}))
        assert deleted == {"groupId": gid, "deleted": True}
        assert _recv_event(alice, "GROUP_DELETED") == {
            "groupId": gid,
            "groupName": "team-prime",
            "byUser": "adm_bob",
        }
        assert not (server.storage_dir / "groups" / str(gid)).exists()
        _assert_err(bob.request("GROUP_MEMBERS", {"groupId": gid}), "NOT_FOUND")
        alice_groups = _assert_ok(alice.request("GROUP_LIST", {"filter": "MY_GROUPS"}))
        assert [g["groupName"] for g in alice_groups["groups"]] == ["team-two"]


def test_group_invite_full_lifecycle_over_wire(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as alice,
        RawWireClient(server.host, server.port).connect() as bob,
        RawWireClient(server.host, server.port).connect() as carol,
        RawWireClient(server.host, server.port).connect() as dave,
    ):
        _register_and_login(alice, "inv_admin", full_name="Inv Admin")
        bob_user = _register_and_login(bob, "inv_bob", full_name="Inv Bob")
        carol_user = _register_and_login(carol, "inv_carol", full_name="Inv Carol")
        dave_user = _register_and_login(dave, "inv_dave", full_name="Inv Dave")

        gid = _assert_ok(alice.request("GROUP_CREATE", {"groupName": "inv-grp", "description": "Invites"}))["groupId"]

        # Admit bob as a regular member so invite events fan out to him too.
        bob_req = _assert_ok(bob.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "member"}))
        _recv_event(alice, "JOIN_REQUESTED")
        _assert_ok(
            alice.request("GROUP_JOIN_REVIEW", {"joinRequestId": bob_req["joinRequestId"], "decision": "ACCEPT"}),
        )
        _recv_event(bob, "JOIN_ACCEPTED")
        _recv_event(alice, "GROUP_MEMBER_JOINED")

        # Alice invites Carol -> INVITE_RECEIVED targeted to Carol only.
        invite = _assert_ok(
            alice.request("GROUP_INVITE", {"groupId": gid, "username": "inv_carol", "message": "Welcome aboard"}),
        )
        assert invite == {
            "inviteId": invite["inviteId"],
            "groupId": gid,
            "inviteeUserId": carol_user["userId"],
            "inviteeUsername": "inv_carol",
            "status": "PENDING",
        }
        invite_id = invite["inviteId"]
        received = _recv_event(carol, "INVITE_RECEIVED")
        assert received == {
            "inviteId": invite_id,
            "groupId": gid,
            "groupName": "inv-grp",
            "inviterUsername": "inv_admin",
            "message": "Welcome aboard",
        }

        # Duplicate pending -> INVITE_EXISTS; unknown username -> NOT_FOUND; non-admin -> FORBIDDEN_NOT_ADMIN.
        _assert_err(
            alice.request("GROUP_INVITE", {"groupId": gid, "username": "inv_carol", "message": "dup"}),
            "INVITE_EXISTS",
        )
        _assert_err(
            alice.request("GROUP_INVITE", {"groupId": gid, "username": "ghost_user", "message": "x"}),
            "NOT_FOUND",
        )
        _assert_err(
            bob.request("GROUP_INVITE", {"groupId": gid, "username": "inv_dave", "message": "member invite"}),
            "FORBIDDEN_NOT_ADMIN",
        )

        # Carol responds ACCEPT -> INVITE_ACCEPTED to admin, GROUP_MEMBER_JOINED to other members.
        accepted = _assert_ok(
            carol.request(
                "GROUP_INVITE_RESPOND",
                {"inviteId": invite_id, "decision": "ACCEPT"},
            ),
        )
        assert accepted == {
            "inviteId": invite_id,
            "groupId": gid,
            "userId": carol_user["userId"],
            "status": "ACCEPTED",
        }
        admin_accepted = _recv_event(alice, "INVITE_ACCEPTED")
        assert admin_accepted == {
            "inviteId": invite_id,
            "groupId": gid,
            "groupName": "inv-grp",
            "inviteeUserId": carol_user["userId"],
            "inviteeUsername": "inv_carol",
        }
        admin_joined = _recv_event(alice, "GROUP_MEMBER_JOINED")
        assert admin_joined == {
            "groupId": gid,
            "groupName": "inv-grp",
            "userId": carol_user["userId"],
            "username": "inv_carol",
            "byUser": "inv_carol",
        }
        bob_joined = _recv_event(bob, "GROUP_MEMBER_JOINED")
        assert bob_joined["username"] == "inv_carol"

        # GROUP_MEMBERS shows the new member.
        members = _assert_ok(bob.request("GROUP_MEMBERS", {"groupId": gid}))
        usernames = [m["username"] for m in members["members"]]
        assert usernames == ["inv_admin", "inv_bob", "inv_carol"]

        # Double respond -> INVITE_ALREADY_RESPONDED.
        _assert_err(
            carol.request("GROUP_INVITE_RESPOND", {"inviteId": invite_id, "decision": "ACCEPT"}),
            "INVITE_ALREADY_RESPONDED",
        )

        # Reject flow: invite Dave, Dave rejects -> INVITE_REJECTED to admin only, no membership.
        dave_invite = _assert_ok(
            alice.request("GROUP_INVITE", {"groupId": gid, "username": "inv_dave", "message": "Join us"}),
        )["inviteId"]
        _recv_event(dave, "INVITE_RECEIVED")
        rejected = _assert_ok(
            dave.request("GROUP_INVITE_RESPOND", {"inviteId": dave_invite, "decision": "REJECT"}),
        )
        assert rejected["status"] == "REJECTED"
        admin_rejected = _recv_event(alice, "INVITE_REJECTED")
        assert admin_rejected == {
            "inviteId": dave_invite,
            "groupId": gid,
            "groupName": "inv-grp",
            "inviteeUserId": dave_user["userId"],
            "inviteeUsername": "inv_dave",
        }
        members_after_reject = _assert_ok(bob.request("GROUP_MEMBERS", {"groupId": gid}))
        assert "inv_dave" not in [m["username"] for m in members_after_reject["members"]]

        # RBAC/error matrix: non-invitee respond (even with bad decision), bad decision, respond after cancel.
        cancel_invite = _assert_ok(
            alice.request("GROUP_INVITE", {"groupId": gid, "username": "inv_dave", "message": "again"}),
        )["inviteId"]
        _recv_event(dave, "INVITE_RECEIVED")
        _assert_err(
            carol.request(
                "GROUP_INVITE_RESPOND", {"inviteId": cancel_invite, "decision": "MAYBE"},
            ),
            "FORBIDDEN_NOT_INVITEE",
        )
        _assert_err(
            dave.request("GROUP_INVITE_RESPOND", {"inviteId": cancel_invite, "decision": "MAYBE"}),
            "BAD_REQUEST",
        )
        cancelled = _assert_ok(alice.request("GROUP_INVITE_CANCEL", {"inviteId": cancel_invite}))
        assert cancelled == {
            "inviteId": cancel_invite,
            "groupId": gid,
            "inviteeUserId": dave_user["userId"],
            "status": "CANCELLED",
        }
        dave_cancelled = _recv_event(dave, "INVITE_CANCELLED")
        assert dave_cancelled == {
            "inviteId": cancel_invite,
            "groupId": gid,
            "groupName": "inv-grp",
        }
        _assert_err(
            dave.request("GROUP_INVITE_RESPOND", {"inviteId": cancel_invite, "decision": "ACCEPT"}),
            "INVITE_ALREADY_RESPONDED",
        )

        # Re-invite after cancel is allowed; Dave accepts this time.
        reinvite = _assert_ok(
            alice.request("GROUP_INVITE", {"groupId": gid, "username": "inv_dave", "message": "last chance"}),
        )
        assert reinvite["inviteId"] != cancel_invite
        assert reinvite["status"] == "PENDING"
        _recv_event(dave, "INVITE_RECEIVED")
        final_accept = _assert_ok(
            dave.request("GROUP_INVITE_RESPOND", {"inviteId": reinvite["inviteId"], "decision": "ACCEPT"}),
        )
        assert final_accept["status"] == "ACCEPTED"
        _recv_event(alice, "INVITE_ACCEPTED")
        _recv_event(alice, "GROUP_MEMBER_JOINED")
        _recv_event(bob, "GROUP_MEMBER_JOINED")
        _recv_event(carol, "GROUP_MEMBER_JOINED")

        # GROUP_INVITE_MINE (default ALL) and GROUP_INVITE_LIST (default PENDING, admin-only).
        mine = _assert_ok(dave.request("GROUP_INVITE_MINE", {}))
        assert [(i["inviteId"], i["status"]) for i in mine["invites"]] == [
            (dave_invite, "REJECTED"),
            (cancel_invite, "CANCELLED"),
            (reinvite["inviteId"], "ACCEPTED"),
        ]
        assert mine["invites"][0]["respondedAt"] is not None
        assert mine["invites"][0]["groupName"] == "inv-grp"

        admin_list_pending = _assert_ok(alice.request("GROUP_INVITE_LIST", {"groupId": gid}))
        assert admin_list_pending["groupId"] == gid
        assert admin_list_pending["invites"] == []

        admin_list_all = _assert_ok(alice.request("GROUP_INVITE_LIST", {"groupId": gid, "status": "ALL"}))
        assert [i["inviteId"] for i in admin_list_all["invites"]] == [
            invite_id,
            dave_invite,
            cancel_invite,
            reinvite["inviteId"],
        ]
        listed = admin_list_all["invites"][0]
        assert listed == {
            "inviteId": invite_id,
            "inviteeUserId": carol_user["userId"],
            "username": "inv_carol",
            "fullName": "Inv Carol",
            "message": "Welcome aboard",
            "status": "ACCEPTED",
            "createdAt": listed["createdAt"],
            "respondedAt": listed["respondedAt"],
        }
        _assert_err(
            bob.request("GROUP_INVITE_LIST", {"groupId": gid, "status": "ALL"}),
            "FORBIDDEN_NOT_ADMIN",
        )
        _assert_err(
            alice.request("GROUP_INVITE_LIST", {"groupId": gid, "status": "BOGUS"}),
            "BAD_REQUEST",
        )
        _assert_err(
            dave.request("GROUP_INVITE_MINE", {"status": "BOGUS"}),
            "BAD_REQUEST",
        )


def test_group_invite_unauthenticated_over_wire(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as guest:
        _assert_ok(guest.hello(req_id="guest-hello"), "guest-hello")
        for cmd, payload in [
            ("GROUP_INVITE", {"groupId": 1, "username": "x", "message": ""}),
            ("GROUP_INVITE_MINE", {}),
            ("GROUP_INVITE_LIST", {"groupId": 1}),
            ("GROUP_INVITE_RESPOND", {"inviteId": 1, "decision": "ACCEPT"}),
            ("GROUP_INVITE_CANCEL", {"inviteId": 1}),
        ]:
            _assert_err(guest.request(cmd, payload), "UNAUTHENTICATED")


def test_paginated_event_sync_after_offline_changes(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as admin:
        _register_and_login(admin, "sync_admin")
        gid = _assert_ok(admin.request("GROUP_CREATE", {"groupName": "sync-grp", "description": "Sync"}))["groupId"]

        # Register & admit sync_member, then disconnect sync_member before generating 5 events.
        with RawWireClient(server.host, server.port).connect() as member:
            _register_and_login(member, "sync_member")
            jr = _assert_ok(member.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "sync"}))
            _recv_event(admin, "JOIN_REQUESTED")
            _assert_ok(admin.request("GROUP_JOIN_REVIEW", {"joinRequestId": jr["joinRequestId"], "decision": "ACCEPT"}))
            _recv_event(member, "JOIN_ACCEPTED")
            _recv_event(admin, "GROUP_MEMBER_JOINED")

        # While sync_member is offline, generate 5 persisted events for sync_member.
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/a"}))
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "path": "/b"}))
        _upload_small_file(admin, gid, "/a/f1.txt", b"one")
        _assert_ok(admin.request("ENTRY_MOVE", {"groupId": gid, "path": "/a/f1.txt", "destPath": "/b/f1.txt"}))
        _assert_ok(admin.request("GROUP_UPDATE", {"groupId": gid, "description": "New Desc"}))

    # Reconnect sync_member and verify paginated EVENT_SYNC (plus ephemeral TRANSFER_FAILED exclusion).
        with RawWireClient(server.host, server.port).connect() as member2:
            _assert_ok(member2.hello())
            _assert_ok(member2.request("AUTH_LOGIN", {"username": "sync_member", "password": "pass1234"}))

            # Trigger an ephemeral TRANSFER_FAILED event (must NOT appear in EVENT_SYNC).
            member2.send_raw(pack_binary_chunk(uuid.uuid4(), 0, b"stray"))
            _recv_event(member2, "TRANSFER_FAILED", expect_event_id=False)

            page1 = _assert_ok(member2.request("EVENT_SYNC", {"afterEventId": 0, "limit": 2}))
            assert len(page1["events"]) == 2
            assert page1["hasMore"] is True
            assert page1["latestEventId"] == page1["events"][-1]["eventId"]

            page2 = _assert_ok(
                member2.request("EVENT_SYNC", {"afterEventId": page1["latestEventId"], "limit": 2}),
            )
            assert len(page2["events"]) == 2
            assert page2["hasMore"] is True
            assert page2["latestEventId"] == page2["events"][-1]["eventId"]

            page3 = _assert_ok(
                member2.request("EVENT_SYNC", {"afterEventId": page2["latestEventId"], "limit": 2}),
            )
            assert len(page3["events"]) == 2
            assert page3["hasMore"] is False
            assert page3["latestEventId"] == page3["events"][-1]["eventId"]

            # Empty tail page keeps latestEventId == afterEventId.
            page4 = _assert_ok(
                member2.request("EVENT_SYNC", {"afterEventId": page3["latestEventId"], "limit": 2}),
            )
            assert page4["events"] == []
            assert page4["hasMore"] is False
            assert page4["latestEventId"] == page3["latestEventId"]

            all_events = page1["events"] + page2["events"] + page3["events"]
            assert [e["event"] for e in all_events] == [
                "JOIN_ACCEPTED",
                "GROUP_DIR_CREATED",
                "GROUP_DIR_CREATED",
                "GROUP_FILE_ADDED",
                "GROUP_ENTRY_MOVED",
                "GROUP_UPDATED",
            ]
            event_ids = [e["eventId"] for e in all_events]
            assert event_ids == sorted(event_ids)
            assert len(set(event_ids)) == len(event_ids)
            for item in all_events:
                assert isinstance(item["payload"], dict)
                assert isinstance(item["createdAt"], int)
