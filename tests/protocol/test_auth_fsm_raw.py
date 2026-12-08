from __future__ import annotations

import pytest

from protocol.wire import RawWireClient

pytestmark = pytest.mark.protocol

_EXPECTED_OK_KEYS = {"kind", "reqId", "payload"}
_EXPECTED_ERR_KEYS = {"kind", "reqId", "error"}


def _assert_ok_envelope(env: dict, req_id: str) -> dict:
    assert set(env.keys()) == _EXPECTED_OK_KEYS
    assert "v" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert "error" not in env
    assert "event" not in env
    assert env["kind"] == "RESPONSE"
    assert env["reqId"] == req_id
    assert isinstance(env["payload"], dict)
    return env["payload"]


def _assert_error_envelope(env: dict, req_id: str, expected_code: str) -> dict:
    assert set(env.keys()) == _EXPECTED_ERR_KEYS
    assert "v" not in env
    assert "cmd" not in env
    assert "ok" not in env
    assert "payload" not in env
    assert "event" not in env
    assert env["kind"] == "RESPONSE"
    assert env["reqId"] == req_id
    assert env["error"]["code"] == expected_code
    assert isinstance(env["error"]["message"], str)
    assert env["error"]["message"]
    return env["error"]


@pytest.mark.parametrize("bad_version", [0, 1, 3, 99])
def test_hello_unsupported_version_returns_error_and_keeps_connected_state(
    server_factory,
    bad_version: int,
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        err = client.hello(protocol_version=bad_version, req_id=f"hello-v{bad_version}")
        _assert_error_envelope(err, f"hello-v{bad_version}", "UNSUPPORTED_VERSION")

        # Connection stays in CONNECTED state (still requires valid HELLO before AUTH_*).
        pre_hello = client.request(
            "AUTH_REGISTER",
            {"username": "alice", "password": "alice-password", "fullName": "Alice"},
            req_id="reg-before-hello",
        )
        _assert_error_envelope(pre_hello, "reg-before-hello", "HANDSHAKE_REQUIRED")

        # Negotiating v2 on the same socket succeeds.
        hello_ok = _assert_ok_envelope(client.hello(protocol_version=2, req_id="hello-v2"), "hello-v2")
        assert hello_ok == {
            "protocolVersion": 2,
            "maxFrameBytes": 1_048_576,
            "maxChunkBytes": 32_768,
            "maxUploadBytes": 104_857_600,
        }


def test_hello_missing_or_invalid_version_returns_bad_request(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_error_envelope(client.request("HELLO", {}, req_id="hello-empty"), "hello-empty", "BAD_REQUEST")
        _assert_error_envelope(
            client.request("HELLO", {"protocolVersion": "2"}, req_id="hello-str"),
            "hello-str",
            "BAD_REQUEST",
        )


@pytest.mark.parametrize(
    ("cmd", "payload"),
    [
        ("AUTH_REGISTER", {"username": "alice", "password": "alice-password", "fullName": "Alice"}),
        ("AUTH_LOGIN", {"username": "alice", "password": "alice-password"}),
        ("AUTH_LOGOUT", {}),
        ("AUTH_CHANGE_PASSWORD", {"oldPassword": "a", "newPassword": "b"}),
        ("EVENT_SYNC", {"afterEventId": 0}),
        ("GROUP_LIST", {"filter": "ALL"}),
        ("FILE_SEARCH", {"query": "test"}),
        ("DIR_LIST", {"groupId": 1, "path": "/"}),
    ],
)
def test_commands_before_hello_return_handshake_required(
    server_factory,
    cmd: str,
    payload: dict,
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        resp = client.request(cmd, payload, req_id=f"pre-hello-{cmd}")
        _assert_error_envelope(resp, f"pre-hello-{cmd}", "HANDSHAKE_REQUIRED")

        # HEARTBEAT_PING is allowed in CONNECTED state before HELLO.
        hb = _assert_ok_envelope(
            client.request("HEARTBEAT_PING", {"timestamp": 7}, req_id=f"hb-{cmd}"),
            f"hb-{cmd}",
        )
        assert hb["pong"] is True


def test_auth_register_login_logout_and_relogin_second_user(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_ok_envelope(client.hello(req_id="hello-1"), "hello-1")

        reg_1 = client.request(
            "AUTH_REGISTER",
            {"username": "alice", "password": "alice-password", "fullName": "Alice One"},
            req_id="reg-alice",
        )
        reg_1_payload = _assert_ok_envelope(reg_1, "reg-alice")
        assert isinstance(reg_1_payload["userId"], int)
        assert reg_1_payload["username"] == "alice"
        assert reg_1_payload["fullName"] == "Alice One"

        # Registration alone does not authenticate the TCP session.
        pre_login_groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="pre-login-groups")
        _assert_error_envelope(pre_login_groups, "pre-login-groups", "UNAUTHENTICATED")

        login_1 = client.request(
            "AUTH_LOGIN",
            {"username": "alice", "password": "alice-password"},
            req_id="login-alice",
        )
        login_1_payload = _assert_ok_envelope(login_1, "login-alice")
        assert login_1_payload == reg_1_payload

        authed_groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="authed-groups")
        authed_payload = _assert_ok_envelope(authed_groups, "authed-groups")
        assert authed_payload["groups"] == []

        logout_1 = client.request("AUTH_LOGOUT", {}, req_id="logout-alice")
        logout_1_payload = _assert_ok_envelope(logout_1, "logout-alice")
        assert logout_1_payload == {"loggedOut": True}

        # Logout returns the socket to NEGOTIATED (unauthenticated) state.
        post_logout_groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="post-logout-groups")
        _assert_error_envelope(post_logout_groups, "post-logout-groups", "UNAUTHENTICATED")

        # Register and re-login on the same socket as a second user (no re-HELLO required).
        reg_2 = client.request(
            "AUTH_REGISTER",
            {"username": "bob", "password": "bob-password", "fullName": "Bob Two"},
            req_id="reg-bob",
        )
        reg_2_payload = _assert_ok_envelope(reg_2, "reg-bob")
        assert isinstance(reg_2_payload["userId"], int)
        assert reg_2_payload["userId"] != reg_1_payload["userId"]
        assert reg_2_payload["username"] == "bob"
        assert reg_2_payload["fullName"] == "Bob Two"

        login_2 = client.request(
            "AUTH_LOGIN",
            {"username": "bob", "password": "bob-password"},
            req_id="login-bob",
        )
        login_2_payload = _assert_ok_envelope(login_2, "login-bob")
        assert login_2_payload == reg_2_payload

        bob_groups = client.request("GROUP_LIST", {"filter": "MY_GROUPS"}, req_id="bob-groups")
        _assert_ok_envelope(bob_groups, "bob-groups")


def test_case_insensitive_duplicate_registration_returns_username_taken(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_ok_envelope(client.hello(req_id="hello-dup"), "hello-dup")

        first = client.request(
            "AUTH_REGISTER",
            {"username": "Alice_User", "password": "pass1234", "fullName": "Alice Original"},
            req_id="reg-orig",
        )
        _assert_ok_envelope(first, "reg-orig")

        for idx, variant in enumerate(("alice_user", "ALICE_USER", "aLiCe_uSeR"), start=1):
            dup = client.request(
                "AUTH_REGISTER",
                {"username": variant, "password": "otherpass", "fullName": "Duplicate"},
                req_id=f"reg-dup-{idx}",
            )
            _assert_error_envelope(dup, f"reg-dup-{idx}", "USERNAME_TAKEN")


def test_bad_password_keeps_socket_connected_and_allows_subsequent_login(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_ok_envelope(client.hello(req_id="hello-pw"), "hello-pw")

        reg = client.request(
            "AUTH_REGISTER",
            {"username": "charlie", "password": "correct-password", "fullName": "Charlie"},
            req_id="reg-charlie",
        )
        reg_payload = _assert_ok_envelope(reg, "reg-charlie")

        bad_pw = client.request(
            "AUTH_LOGIN",
            {"username": "charlie", "password": "wrong-password"},
            req_id="bad-pw",
        )
        _assert_error_envelope(bad_pw, "bad-pw", "INVALID_CREDENTIALS")

        unknown_user = client.request(
            "AUTH_LOGIN",
            {"username": "does_not_exist", "password": "wrong-password"},
            req_id="unknown-user",
        )
        _assert_error_envelope(unknown_user, "unknown-user", "INVALID_CREDENTIALS")

        # Socket must still be in NEGOTIATED state (neither disconnected nor authenticated).
        still_unauthed = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="still-unauthed")
        _assert_error_envelope(still_unauthed, "still-unauthed", "UNAUTHENTICATED")

        good_login = client.request(
            "AUTH_LOGIN",
            {"username": "charlie", "password": "correct-password"},
            req_id="good-login",
        )
        good_payload = _assert_ok_envelope(good_login, "good-login")
        assert good_payload == reg_payload

        after_login = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="after-good-login")
        _assert_ok_envelope(after_login, "after-good-login")


@pytest.mark.parametrize(
    ("cmd", "payload"),
    [
        ("GROUP_LIST", {"filter": "ALL"}),
        ("DIR_LIST", {"groupId": 1, "path": "/"}),
        ("AUTH_LOGOUT", {}),
        ("AUTH_CHANGE_PASSWORD", {"oldPassword": "a", "newPassword": "b"}),
        ("EVENT_SYNC", {"afterEventId": 0}),
        ("FILE_SEARCH", {"query": "readme"}),
    ],
)
def test_commands_before_login_return_unauthenticated(
    server_factory,
    cmd: str,
    payload: dict,
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_ok_envelope(client.hello(req_id="hello-unauth"), "hello-unauth")

        resp = client.request(cmd, payload, req_id=f"unauth-{cmd}")
        _assert_error_envelope(resp, f"unauth-{cmd}", "UNAUTHENTICATED")

        hb = client.request("HEARTBEAT_PING", {"timestamp": 123}, req_id=f"hb-{cmd}")
        hb_payload = _assert_ok_envelope(hb, f"hb-{cmd}")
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
        _assert_ok_envelope(client.hello(req_id="hello-dana"), "hello-dana")
        _assert_ok_envelope(
            client.request(
                "AUTH_REGISTER",
                {"username": "dana", "password": "dana-password", "fullName": "Dana"},
                req_id="reg-dana",
            ),
            "reg-dana",
        )
        _assert_ok_envelope(
            client.request(
                "AUTH_LOGIN",
                {"username": "dana", "password": "dana-password"},
                req_id="login-dana",
            ),
            "login-dana",
        )

        denied = client.request(cmd, payload, req_id=f"already-{cmd}")
        _assert_error_envelope(denied, f"already-{cmd}", "ALREADY_AUTHENTICATED")

        # Session stays authenticated as dana; rejected AUTH_REGISTER did not create evan_new.
        groups = client.request("GROUP_LIST", {"filter": "ALL"}, req_id="still-authed")
        _assert_ok_envelope(groups, "still-authed")

        if cmd == "AUTH_REGISTER":
            _assert_ok_envelope(
                client.request("AUTH_LOGOUT", {}, req_id="logout-dana"),
                "logout-dana",
            )
            evan_login = client.request(
                "AUTH_LOGIN",
                {"username": "evan_new", "password": "pass1234"},
                req_id="login-evan",
            )
            _assert_error_envelope(evan_login, "login-evan", "INVALID_CREDENTIALS")


def test_auth_change_password(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_ok_envelope(client.hello(req_id="hello-cpw"), "hello-cpw")
        reg = _assert_ok_envelope(
            client.request(
                "AUTH_REGISTER",
                {"username": "pw_user", "password": "old-secret-1", "fullName": "PW User"},
                req_id="reg-pw",
            ),
            "reg-pw",
        )
        _assert_ok_envelope(
            client.request(
                "AUTH_LOGIN",
                {"username": "pw_user", "password": "old-secret-1"},
                req_id="login-pw",
            ),
            "login-pw",
        )

        # Wrong oldPassword -> INVALID_CREDENTIALS.
        _assert_error_envelope(
            client.request(
                "AUTH_CHANGE_PASSWORD",
                {"oldPassword": "wrong-password", "newPassword": "new-secret-2"},
                req_id="cpw-wrong",
            ),
            "cpw-wrong",
            "INVALID_CREDENTIALS",
        )

        # Too-short newPassword -> BAD_REQUEST.
        _assert_error_envelope(
            client.request(
                "AUTH_CHANGE_PASSWORD",
                {"oldPassword": "old-secret-1", "newPassword": "12"},
                req_id="cpw-short",
            ),
            "cpw-short",
            "BAD_REQUEST",
        )

        # Valid password change -> {"changed": True}.
        changed = _assert_ok_envelope(
            client.request(
                "AUTH_CHANGE_PASSWORD",
                {"oldPassword": "old-secret-1", "newPassword": "new-secret-2"},
                req_id="cpw-ok",
            ),
            "cpw-ok",
        )
        assert changed == {"changed": True}

        _assert_ok_envelope(client.request("AUTH_LOGOUT", {}, req_id="logout-pw"), "logout-pw")

        # Old password rejected; new password succeeds.
        _assert_error_envelope(
            client.request(
                "AUTH_LOGIN",
                {"username": "pw_user", "password": "old-secret-1"},
                req_id="login-old",
            ),
            "login-old",
            "INVALID_CREDENTIALS",
        )
        relogin = _assert_ok_envelope(
            client.request(
                "AUTH_LOGIN",
                {"username": "pw_user", "password": "new-secret-2"},
                req_id="login-new",
            ),
            "login-new",
        )
        assert relogin == reg
