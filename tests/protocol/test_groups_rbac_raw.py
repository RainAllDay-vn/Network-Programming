from __future__ import annotations

import hashlib
import json
import uuid

import pytest

from protocol.wire import TYPE_JSON, RawWireClient, pack_binary_chunk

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
    raw_text = frame.raw_payload.decode("utf-8")
    env = json.loads(raw_text)
    assert env["v"] == 1
    assert env["kind"] == "EVENT"
    assert env["event"] == expected_event
    assert "reqId" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert "error" not in env
    assert '"reqId"' not in raw_text
    assert '"cmd"' not in raw_text
    assert isinstance(env["payload"], dict)
    return env["payload"]


def _register_and_login(
    client: RawWireClient,
    username: str,
    password: str = "pass1234",
    full_name: str | None = None,
) -> dict:
    display_name = full_name or username.capitalize()
    reg = client.request(
        "AUTH_REGISTER",
        {"username": username, "password": password, "fullName": display_name},
        req_id=f"reg-{username}",
    )
    _assert_ok(reg, "AUTH_REGISTER", f"reg-{username}")
    login = client.request(
        "AUTH_LOGIN",
        {"username": username, "password": password},
        req_id=f"login-{username}",
    )
    return _assert_ok(login, "AUTH_LOGIN", f"login-{username}")


def _upload_small_file(
    client: RawWireClient,
    group_id: int,
    path: str,
    content: bytes,
) -> dict:
    init_resp = _assert_ok(
        client.request(
            "FILE_UPLOAD_INIT",
            {"groupId": group_id, "path": path, "fileSize": len(content)},
        ),
        "FILE_UPLOAD_INIT",
    )
    transfer_id = uuid.UUID(init_resp["transferId"])
    client.send_raw(pack_binary_chunk(transfer_id, 0, content))
    sha256_hex = hashlib.sha256(content).hexdigest()
    return _assert_ok(
        client.request(
            "FILE_UPLOAD_FINISH",
            {"transferId": str(transfer_id), "sha256": sha256_hex},
        ),
        "FILE_UPLOAD_FINISH",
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
            "GROUP_CREATE",
            "create-alpha",
        )
        assert isinstance(alpha["groupId"], int)
        assert alpha["groupName"] == "alpha"
        assert alpha["description"] == "Alpha team"
        assert alpha["role"] == "ADMIN"
        alpha_id = alpha["groupId"]

        beta = _assert_ok(
            alice.request(
                "GROUP_CREATE",
                {"groupName": "beta", "description": "Beta team"},
                req_id="create-beta",
            ),
            "GROUP_CREATE",
            "create-beta",
        )
        gamma = _assert_ok(
            bob.request(
                "GROUP_CREATE",
                {"groupName": "gamma", "description": "Bob own group"},
                req_id="create-gamma",
            ),
            "GROUP_CREATE",
            "create-gamma",
        )

        # GROUP_LIST: ALL vs MY_GROUPS
        bob_all = _assert_ok(
            bob.request("GROUP_LIST", {"filter": "ALL"}, req_id="bob-all"),
            "GROUP_LIST",
            "bob-all",
        )
        assert bob_all["filter"] == "ALL"
        by_name_all = {g["name"]: g for g in bob_all["groups"]}
        assert set(by_name_all.keys()) == {"alpha", "beta", "gamma"}
        assert by_name_all["alpha"]["groupId"] == alpha_id
        assert by_name_all["alpha"]["role"] == "NONE"
        assert by_name_all["alpha"]["adminName"] == "alice"
        assert by_name_all["beta"]["groupId"] == beta["groupId"]
        assert by_name_all["beta"]["role"] == "NONE"
        assert by_name_all["gamma"]["groupId"] == gamma["groupId"]
        assert by_name_all["gamma"]["role"] == "ADMIN"
        assert by_name_all["gamma"]["adminName"] == "bob"

        bob_mine_before = _assert_ok(
            bob.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="bob-mine-before"),
            "GROUP_LIST",
            "bob-mine-before",
        )
        assert bob_mine_before["filter"] == "MY_GROUPS"
        assert [g["name"] for g in bob_mine_before["groups"]] == ["gamma"]

        # Bob & Carol submit join requests for alpha; admin receives JOIN_REQUESTED events.
        bob_join = _assert_ok(
            bob.request(
                "GROUP_JOIN_REQ",
                {"groupId": alpha_id, "message": "Hello alpha"},
                req_id="bob-join",
            ),
            "GROUP_JOIN_REQ",
            "bob-join",
        )
        assert bob_join["groupId"] == alpha_id
        assert bob_join["status"] == "PENDING"
        bob_req_id = bob_join["joinRequestId"]
        _recv_event(alice, "JOIN_REQUESTED")

        # Duplicate pending join request -> ALREADY_EXISTS; existing member/admin -> ALREADY_MEMBER.
        _assert_err(
            bob.request("GROUP_JOIN_REQ", {"groupId": alpha_id, "message": "Duplicate"}, req_id="bob-dup-join"),
            "GROUP_JOIN_REQ",
            "ALREADY_EXISTS",
            "bob-dup-join",
        )
        _assert_err(
            alice.request("GROUP_JOIN_REQ", {"groupId": alpha_id, "message": "Self join"}, req_id="alice-self-join"),
            "GROUP_JOIN_REQ",
            "ALREADY_MEMBER",
            "alice-self-join",
        )

        carol_join = _assert_ok(
            carol.request(
                "GROUP_JOIN_REQ",
                {"groupId": alpha_id, "message": "Carol here"},
                req_id="carol-join",
            ),
            "GROUP_JOIN_REQ",
            "carol-join",
        )
        assert carol_join["groupId"] == alpha_id
        assert carol_join["status"] == "PENDING"
        carol_req_id = carol_join["joinRequestId"]
        _recv_event(alice, "JOIN_REQUESTED")

        # Admin lists pending join requests.
        pending = _assert_ok(
            alice.request("GROUP_JOIN_LIST", {"groupId": alpha_id}, req_id="join-list-1"),
            "GROUP_JOIN_LIST",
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
            "GROUP_JOIN_REVIEW",
            "review-accept",
        )
        assert accept_resp == {
            "joinRequestId": bob_req_id,
            "groupId": alpha_id,
            "userId": bob_user["userId"],
            "status": "ACCEPTED",
        }
        _recv_event(bob, "JOIN_ACCEPTED")

        reject_resp = _assert_ok(
            alice.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": carol_req_id, "decision": "REJECT"},
                req_id="review-reject",
            ),
            "GROUP_JOIN_REVIEW",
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
            "GROUP_JOIN_LIST",
            "join-list-2",
        )
        assert pending_after["requests"] == []

        # Membership reflected in GROUP_LIST (MY_GROUPS) and GROUP_MEMBERS.
        bob_mine_after = _assert_ok(
            bob.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="bob-mine-after"),
            "GROUP_LIST",
            "bob-mine-after",
        )
        by_name_bob = {g["name"]: g for g in bob_mine_after["groups"]}
        assert set(by_name_bob.keys()) == {"alpha", "gamma"}
        assert by_name_bob["alpha"]["role"] == "MEMBER"

        carol_mine = _assert_ok(
            carol.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="carol-mine"),
            "GROUP_LIST",
            "carol-mine",
        )
        assert carol_mine["groups"] == []

        members = _assert_ok(
            bob.request("GROUP_MEMBERS", {"groupId": alpha_id}, req_id="members-alpha"),
            "GROUP_MEMBERS",
            "members-alpha",
        )
        assert members["groupId"] == alpha_id
        assert [m["username"] for m in members["members"]] == ["alice", "bob"]
        assert [m["role"] for m in members["members"]] == ["ADMIN", "MEMBER"]
        assert members["members"][0]["userId"] == alice_user["userId"]
        assert members["members"][1]["userId"] == bob_user["userId"]

        # Admin cannot leave own group; regular member can leave.
        admin_leave = alice.request("GROUP_LEAVE", {"groupId": alpha_id}, req_id="admin-leave")
        _assert_err(admin_leave, "GROUP_LEAVE", "ADMIN_CANNOT_LEAVE", "admin-leave")

        bob_leave = _assert_ok(
            bob.request("GROUP_LEAVE", {"groupId": alpha_id}, req_id="bob-leave"),
            "GROUP_LEAVE",
            "bob-leave",
        )
        assert bob_leave == {"groupId": alpha_id, "left": True}

        bob_after_leave = bob.request("GROUP_MEMBERS", {"groupId": alpha_id}, req_id="bob-members-after")
        _assert_err(bob_after_leave, "GROUP_MEMBERS", "FORBIDDEN_NOT_MEMBER", "bob-members-after")

        alice_after_leave = _assert_ok(
            alice.request("GROUP_MEMBERS", {"groupId": alpha_id}, req_id="alice-members-after"),
            "GROUP_MEMBERS",
            "alice-members-after",
        )
        assert [m["username"] for m in alice_after_leave["members"]] == ["alice"]


def test_four_tier_rbac_matrix(server_factory) -> None:
    server = server_factory()
    with (
        RawWireClient(server.host, server.port).connect() as admin,
        RawWireClient(server.host, server.port).connect() as member,
        RawWireClient(server.host, server.port).connect() as non_member,
        RawWireClient(server.host, server.port).connect() as guest,
        RawWireClient(server.host, server.port).connect() as applicant,
    ):
        _register_and_login(admin, "admin_u")
        _register_and_login(member, "member_u")
        _register_and_login(non_member, "outsider_u")
        _register_and_login(applicant, "applicant_u")
        # guest intentionally stays unauthenticated.

        group = _assert_ok(
            admin.request("GROUP_CREATE", {"groupName": "rbac-grp", "description": "RBAC"}),
            "GROUP_CREATE",
        )
        gid = group["groupId"]

        # Seed directories and files before member joins so no broadcast events occur yet.
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "docs"}), "DIR_CREATE")
        _assert_ok(admin.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "trash_dir"}), "DIR_CREATE")
        _upload_small_file(admin, gid, "/readme.txt", b"hello")
        _upload_small_file(admin, gid, "/stale.txt", b"stale")

        # Admit member_u as regular MEMBER.
        mem_req = _assert_ok(
            member.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "member"}),
            "GROUP_JOIN_REQ",
        )
        _recv_event(admin, "JOIN_REQUESTED")
        _assert_ok(
            admin.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": mem_req["joinRequestId"], "decision": "ACCEPT"},
            ),
            "GROUP_JOIN_REVIEW",
        )
        _recv_event(member, "JOIN_ACCEPTED")

        # Keep one pending join request from applicant_u for GROUP_JOIN_REVIEW RBAC checks.
        pending_req = _assert_ok(
            applicant.request("GROUP_JOIN_REQ", {"groupId": gid, "message": "pending"}),
            "GROUP_JOIN_REQ",
        )
        pending_req_id = pending_req["joinRequestId"]
        _recv_event(admin, "JOIN_REQUESTED")

        member_cmds: list[tuple[str, dict]] = [
            ("GROUP_MEMBERS", {"groupId": gid}),
            ("GROUP_LEAVE", {"groupId": gid}),
            ("DIR_LIST", {"groupId": gid, "dirPath": "/"}),
            ("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "probe_dir"}),
            ("FILE_INFO", {"groupId": gid, "filePath": "/readme.txt"}),
            ("FILE_UPLOAD_INIT", {"groupId": gid, "path": "/probe.bin", "fileSize": 4}),
            ("FILE_DOWNLOAD_INIT", {"groupId": gid, "filePath": "/readme.txt"}),
        ]
        admin_cmds: list[tuple[str, dict]] = [
            ("GROUP_JOIN_LIST", {"groupId": gid}),
            ("GROUP_JOIN_REVIEW", {"joinRequestId": pending_req_id, "decision": "REJECT"}),
            ("FILE_RENAME", {"groupId": gid, "filePath": "/readme.txt", "newName": "readme2.txt"}),
            ("DIR_RENAME", {"groupId": gid, "path": "/docs", "newName": "docs2"}),
            ("FILE_DELETE", {"groupId": gid, "filePath": "/stale.txt"}),
            ("DIR_DELETE", {"groupId": gid, "path": "/trash_dir", "recursive": False}),
        ]

        # Tier 1: Guest -> UNAUTHENTICATED for both member and admin commands.
        for cmd, payload in member_cmds + admin_cmds:
            _assert_err(guest.request(cmd, payload), cmd, "UNAUTHENTICATED")

        # Tier 2: Non-member -> FORBIDDEN_NOT_MEMBER on member cmds, FORBIDDEN_NOT_ADMIN on admin cmds.
        for cmd, payload in member_cmds:
            _assert_err(non_member.request(cmd, payload), cmd, "FORBIDDEN_NOT_MEMBER")
        for cmd, payload in admin_cmds:
            _assert_err(non_member.request(cmd, payload), cmd, "FORBIDDEN_NOT_ADMIN")

        # Tier 3: Regular Member -> allowed on member cmds, FORBIDDEN_NOT_ADMIN on admin cmds.
        _assert_ok(member.request("GROUP_MEMBERS", {"groupId": gid}), "GROUP_MEMBERS")
        _assert_ok(member.request("DIR_LIST", {"groupId": gid, "dirPath": "/"}), "DIR_LIST")
        _assert_ok(member.request("FILE_INFO", {"groupId": gid, "filePath": "/readme.txt"}), "FILE_INFO")
        _assert_ok(
            member.request("DIR_CREATE", {"groupId": gid, "parentPath": "/", "dirName": "member_dir"}),
            "DIR_CREATE",
        )
        dir_evt = _recv_event(admin, "GROUP_DIR_CREATED")
        assert dir_evt["groupId"] == gid
        assert dir_evt["path"] == "/member_dir"
        assert dir_evt["byUser"] == "member_u"

        for cmd, payload in admin_cmds:
            _assert_err(member.request(cmd, payload), cmd, "FORBIDDEN_NOT_ADMIN")

        # Tier 4: Admin -> allowed on all admin commands (and member commands except GROUP_LEAVE).
        _assert_ok(admin.request("GROUP_MEMBERS", {"groupId": gid}), "GROUP_MEMBERS")
        _assert_ok(admin.request("DIR_LIST", {"groupId": gid, "dirPath": "/"}), "DIR_LIST")
        _assert_err(admin.request("GROUP_LEAVE", {"groupId": gid}), "GROUP_LEAVE", "ADMIN_CANNOT_LEAVE")

        join_list = _assert_ok(admin.request("GROUP_JOIN_LIST", {"groupId": gid}), "GROUP_JOIN_LIST")
        assert [r["joinRequestId"] for r in join_list["requests"]] == [pending_req_id]

        reviewed = _assert_ok(
            admin.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": pending_req_id, "decision": "REJECT"},
            ),
            "GROUP_JOIN_REVIEW",
        )
        assert reviewed["status"] == "REJECTED"
        _recv_event(applicant, "JOIN_REJECTED")

        renamed_file = _assert_ok(
            admin.request("FILE_RENAME", {"groupId": gid, "filePath": "/readme.txt", "newName": "readme2.txt"}),
            "FILE_RENAME",
        )
        assert renamed_file["newPath"] == "/readme2.txt"

        renamed_dir = _assert_ok(
            admin.request("DIR_RENAME", {"groupId": gid, "path": "/docs", "newName": "docs2"}),
            "DIR_RENAME",
        )
        assert renamed_dir["newPath"] == "/docs2"

        deleted_file = _assert_ok(
            admin.request("FILE_DELETE", {"groupId": gid, "filePath": "/stale.txt"}),
            "FILE_DELETE",
        )
        assert deleted_file["deleted"] is True

        deleted_dir = _assert_ok(
            admin.request("DIR_DELETE", {"groupId": gid, "path": "/trash_dir", "recursive": False}),
            "DIR_DELETE",
        )
        assert deleted_dir["deleted"] is True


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
            "GROUP_CREATE",
        )
        gid = created["groupId"]

        # Bob requests join -> admin_listener receives unsolicited Type 0x00 JOIN_REQUESTED frame.
        bob_join = _assert_ok(
            requester_one.request(
                "GROUP_JOIN_REQ",
                {"groupId": gid, "message": "Let Bob in"},
            ),
            "GROUP_JOIN_REQ",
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
            "GROUP_JOIN_REQ",
        )
        carol_req_id = carol_join["joinRequestId"]

        join_evt_carol = _recv_event(admin_listener, "JOIN_REQUESTED")
        assert join_evt_carol["joinRequestId"] == carol_req_id
        assert join_evt_carol["groupId"] == gid
        assert join_evt_carol["groupName"] == "event-room"
        assert join_evt_carol["applicantUsername"] == "carol_req"
        assert join_evt_carol["message"] == "Let Carol in"

        # Admin accepts Bob -> requester_one receives unsolicited Type 0x00 JOIN_ACCEPTED frame.
        _assert_ok(
            admin_listener.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": bob_req_id, "decision": "ACCEPT"},
            ),
            "GROUP_JOIN_REVIEW",
        )
        accepted_evt = _recv_event(requester_one, "JOIN_ACCEPTED")
        assert accepted_evt == {
            "joinRequestId": bob_req_id,
            "groupId": gid,
            "groupName": "event-room",
        }

        # Admin rejects Carol -> requester_two receives unsolicited Type 0x00 JOIN_REJECTED frame.
        _assert_ok(
            admin_listener.request(
                "GROUP_JOIN_REVIEW",
                {"joinRequestId": carol_req_id, "decision": "REJECT"},
            ),
            "GROUP_JOIN_REVIEW",
        )
        rejected_evt = _recv_event(requester_two, "JOIN_REJECTED")
        assert rejected_evt == {
            "joinRequestId": carol_req_id,
            "groupId": gid,
            "groupName": "event-room",
        }
