from __future__ import annotations

import pytest

from protocol.wire import RawWireClient

pytestmark = pytest.mark.protocol

_EXPECTED_OK_KEYS = {"v", "kind", "reqId", "cmd", "ok", "payload"}
_EXPECTED_ERR_KEYS = {"v", "kind", "reqId", "cmd", "ok", "error"}


def _assert_ok_envelope(env: dict, cmd: str, req_id: str) -> dict:
    assert set(env.keys()) == _EXPECTED_OK_KEYS
    assert "error" not in env
    assert "event" not in env
    assert env["v"] == 1
    assert env["kind"] == "RESPONSE"
    assert env["reqId"] == req_id
    assert env["cmd"] == cmd
    assert env["ok"] is True
    assert isinstance(env["payload"], dict)
    return env["payload"]


def _assert_error_envelope(env: dict, cmd: str, req_id: str, expected_code: str) -> dict:
    assert set(env.keys()) == _EXPECTED_ERR_KEYS
    assert "payload" not in env
    assert "event" not in env
    assert env["v"] == 1
    assert env["kind"] == "RESPONSE"
    assert env["reqId"] == req_id
    assert env["cmd"] == cmd
    assert env["ok"] is False
    assert env["error"]["code"] == expected_code
    assert isinstance(env["error"]["message"], str)
    assert env["error"]["message"]
    return env["error"]


def test_auth_register_login_logout_and_relogin_second_user(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        reg_1 = client.request(
            "AUTH_REGISTER",
            {"username": "alice", "password": "alice-password", "fullName": "Alice One"},
            req_id="reg-alice",
        )
        reg_1_payload = _assert_ok_envelope(reg_1, "AUTH_REGISTER", "reg-alice")
        assert isinstance(reg_1_payload["userId"], int)
        assert reg_1_payload["username"] == "alice"
        assert reg_1_payload["fullName"] == "Alice One"

        # Registration alone does not authenticate the TCP session.
        pre_login_groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="pre-login-groups")
        _assert_error_envelope(pre_login_groups, "GROUP_LIST", "pre-login-groups", "UNAUTHENTICATED")

        login_1 = client.request(
            "AUTH_LOGIN",
            {"username": "alice", "password": "alice-password"},
            req_id="login-alice",
        )
        login_1_payload = _assert_ok_envelope(login_1, "AUTH_LOGIN", "login-alice")
        assert login_1_payload == reg_1_payload

        authed_groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="authed-groups")
        authed_payload = _assert_ok_envelope(authed_groups, "GROUP_LIST", "authed-groups")
        assert authed_payload["groups"] == []

        logout_1 = client.request("AUTH_LOGOUT", {}, req_id="logout-alice")
        logout_1_payload = _assert_ok_envelope(logout_1, "AUTH_LOGOUT", "logout-alice")
        assert logout_1_payload == {"loggedOut": True}

        # Logout returns the socket to CONNECTED (unauthenticated) state.
        post_logout_groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="post-logout-groups")
        _assert_error_envelope(post_logout_groups, "GROUP_LIST", "post-logout-groups", "UNAUTHENTICATED")

        # Register and re-login on the same socket as a second user.
        reg_2 = client.request(
            "AUTH_REGISTER",
            {"username": "bob", "password": "bob-password", "fullName": "Bob Two"},
            req_id="reg-bob",
        )
        reg_2_payload = _assert_ok_envelope(reg_2, "AUTH_REGISTER", "reg-bob")
        assert isinstance(reg_2_payload["userId"], int)
        assert reg_2_payload["userId"] != reg_1_payload["userId"]
        assert reg_2_payload["username"] == "bob"
        assert reg_2_payload["fullName"] == "Bob Two"

        login_2 = client.request(
            "AUTH_LOGIN",
            {"username": "bob", "password": "bob-password"},
            req_id="login-bob",
        )
        login_2_payload = _assert_ok_envelope(login_2, "AUTH_LOGIN", "login-bob")
        assert login_2_payload == reg_2_payload

        bob_groups = client.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="bob-groups")
        _assert_ok_envelope(bob_groups, "GROUP_LIST", "bob-groups")


def test_case_insensitive_duplicate_registration_returns_username_taken(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        first = client.request(
            "AUTH_REGISTER",
            {"username": "Alice_User", "password": "pass1234", "fullName": "Alice Original"},
            req_id="reg-orig",
        )
        _assert_ok_envelope(first, "AUTH_REGISTER", "reg-orig")

        for idx, variant in enumerate(("alice_user", "ALICE_USER", "aLiCe_uSeR"), start=1):
            dup = client.request(
                "AUTH_REGISTER",
                {"username": variant, "password": "otherpass", "fullName": "Duplicate"},
                req_id=f"reg-dup-{idx}",
            )
            _assert_error_envelope(dup, "AUTH_REGISTER", f"reg-dup-{idx}", "USERNAME_TAKEN")


def test_bad_password_keeps_socket_connected_and_allows_subsequent_login(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        reg = client.request(
            "AUTH_REGISTER",
            {"username": "charlie", "password": "correct-password", "fullName": "Charlie"},
            req_id="reg-charlie",
        )
        reg_payload = _assert_ok_envelope(reg, "AUTH_REGISTER", "reg-charlie")

        bad_pw = client.request(
            "AUTH_LOGIN",
            {"username": "charlie", "password": "wrong-password"},
            req_id="bad-pw",
        )
        _assert_error_envelope(bad_pw, "AUTH_LOGIN", "bad-pw", "INVALID_CREDENTIALS")

        unknown_user = client.request(
            "AUTH_LOGIN",
            {"username": "does_not_exist", "password": "wrong-password"},
            req_id="unknown-user",
        )
        _assert_error_envelope(unknown_user, "AUTH_LOGIN", "unknown-user", "INVALID_CREDENTIALS")

        # Socket must still be in CONNECTED state (neither disconnected nor authenticated).
        still_unauthed = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="still-unauthed")
        _assert_error_envelope(still_unauthed, "GROUP_LIST", "still-unauthed", "UNAUTHENTICATED")

        good_login = client.request(
            "AUTH_LOGIN",
            {"username": "charlie", "password": "correct-password"},
            req_id="good-login",
        )
        good_payload = _assert_ok_envelope(good_login, "AUTH_LOGIN", "good-login")
        assert good_payload == reg_payload

        after_login = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="after-good-login")
        _assert_ok_envelope(after_login, "GROUP_LIST", "after-good-login")


@pytest.mark.parametrize(
    ("cmd", "payload"),
    [
        ("GROUP_LIST", {"filter": "ALL"}),
        ("DIR_LIST", {"groupId": 1, "dirPath": "/"}),
        ("AUTH_LOGOUT", {}),
    ],
)
def test_commands_before_login_return_unauthenticated(
    server_factory,
    cmd: str,
    payload: dict,
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        resp = client.request(cmd, payload, req_id=f"unauth-{cmd}")
        _assert_error_envelope(resp, cmd, f"unauth-{cmd}", "UNAUTHENTICATED")

        hb = client.request("HEARTBEAT_PING", {"timestamp": 123}, req_id=f"hb-{cmd}")
        hb_payload = _assert_ok_envelope(hb, "HEARTBEAT_PING", f"hb-{cmd}")
        assert hb_payload["pong"] is True


@pytest.mark.parametrize(
    ("cmd", "payload"),
    [
        (
            "AUTH_REGISTER",
            {"username": "evan_new", "password": "pass1234", "fullName": "Evan New"},
        ),
        (
            "AUTH_LOGIN",
            {"username": "dana", "password": "dana-password"},
        ),
    ],
)
def test_auth_commands_while_logged_in_return_already_authenticated(
    server_factory,
    cmd: str,
    payload: dict,
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_ok_envelope(
            client.request(
                "AUTH_REGISTER",
                {"username": "dana", "password": "dana-password", "fullName": "Dana"},
                req_id="reg-dana",
            ),
            "AUTH_REGISTER",
            "reg-dana",
        )
        _assert_ok_envelope(
            client.request(
                "AUTH_LOGIN",
                {"username": "dana", "password": "dana-password"},
                req_id="login-dana",
            ),
            "AUTH_LOGIN",
            "login-dana",
        )

        denied = client.request(cmd, payload, req_id=f"already-{cmd}")
        _assert_error_envelope(denied, cmd, f"already-{cmd}", "ALREADY_AUTHENTICATED")

        # Session stays authenticated as dana; rejected AUTH_REGISTER did not create evan_new.
        groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="still-authed")
        _assert_ok_envelope(groups, "GROUP_LIST", "still-authed")

        if cmd == "AUTH_REGISTER":
            _assert_ok_envelope(
                client.request("AUTH_LOGOUT", {}, req_id="logout-dana"),
                "AUTH_LOGOUT",
                "logout-dana",
            )
            evan_login = client.request(
                "AUTH_LOGIN",
                {"username": "evan_new", "password": "pass1234"},
                req_id="login-evan",
            )
            _assert_error_envelope(evan_login, "AUTH_LOGIN", "login-evan", "INVALID_CREDENTIALS")
