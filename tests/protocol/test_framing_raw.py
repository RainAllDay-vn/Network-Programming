from __future__ import annotations

import json
import socket
import struct
import uuid
from typing import Callable

import pytest

from protocol.wire import (
    MIN_BINARY_FRAME_LENGTH,
    TYPE_BINARY_CHUNK,
    TYPE_JSON,
    RawWireClient,
    pack_binary_chunk,
    pack_frame,
    pack_json_frame,
)

pytestmark = pytest.mark.protocol

_EXPECTED_OK_KEYS = {"kind", "reqId", "payload"}
_EXPECTED_ERR_KEYS = {"kind", "reqId", "error"}


def _assert_ok(env: dict, req_id: str | None = None) -> dict:
    assert set(env.keys()) == _EXPECTED_OK_KEYS
    assert env["kind"] == "RESPONSE"
    if req_id is not None:
        assert env["reqId"] == req_id
    assert isinstance(env["payload"], dict)
    return env["payload"]


def _assert_err(env: dict, code: str, req_id: str | None = None) -> dict:
    assert set(env.keys()) == _EXPECTED_ERR_KEYS
    assert env["kind"] == "RESPONSE"
    if req_id is not None:
        assert env["reqId"] == req_id
    assert env["error"]["code"] == code
    assert isinstance(env["error"]["message"], str)
    assert env["error"]["message"]
    return env["error"]


def test_heartbeat_ping_raw_wire_bytes(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        req = {
            "kind": "REQUEST",
            "reqId": "hb-raw-1",
            "cmd": "HEARTBEAT_PING",
            "payload": {"timestamp": 1700000000123},
        }
        client.send_raw(pack_json_frame(req))
        frame = client.recv_raw_frame()

        (prefix_len,) = struct.unpack(">I", frame.raw_bytes[:4])
        assert prefix_len == frame.declared_length
        assert frame.declared_length == 1 + len(frame.raw_payload)
        assert len(frame.raw_bytes) == 4 + frame.declared_length
        assert frame.raw_bytes[4] == TYPE_JSON
        assert frame.frame_type == TYPE_JSON

        env = client.parse_json_envelope(frame)
        payload = _assert_ok(env, "hb-raw-1")
        assert payload["pong"] is True
        assert payload["timestamp"] == 1700000000123
        assert isinstance(payload["serverTime"], int)


def test_one_byte_fragmentation(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        wire_bytes = pack_json_frame(
            {
                "kind": "REQUEST",
                "reqId": "frag-1",
                "cmd": "HEARTBEAT_PING",
                "payload": {"timestamp": 42},
            }
        )
        client.send_fragmented(wire_bytes, [1] * len(wire_bytes))
        frame = client.recv_raw_frame()
        env = client.parse_json_envelope(frame)

        payload = _assert_ok(env, "frag-1")
        assert payload["pong"] is True
        assert payload["timestamp"] == 42


def test_concatenated_frames_in_single_send(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        frames = [
            pack_json_frame(
                {
                    "kind": "REQUEST",
                    "reqId": f"concat-{idx}",
                    "cmd": "HEARTBEAT_PING",
                    "payload": {"timestamp": idx},
                }
            )
            for idx in (1, 2, 3)
        ]
        client.send_concatenated(frames)

        for idx in (1, 2, 3):
            env = client.parse_json_envelope(client.recv_raw_frame())
            payload = _assert_ok(env, f"concat-{idx}")
            assert payload["pong"] is True
            assert payload["timestamp"] == idx


_MALFORMED_OUTER_AND_ENVELOPE_CASES: list[tuple[str, Callable[[RawWireClient], None]]] = [
    ("length_zero", lambda c: c.send_raw(pack_frame(TYPE_JSON, b"", length_override=0))),
    ("length_over_max", lambda c: c.send_raw(pack_frame(TYPE_JSON, b"{}", length_override=1_048_577))),
    ("length_0xffffffff", lambda c: c.send_raw(pack_frame(TYPE_JSON, b"{}", length_override=0xFFFFFFFF))),
    ("unknown_type_0x02", lambda c: c.send_raw(pack_frame(0x02, b"{}"))),
    ("unknown_type_0x7f", lambda c: c.send_raw(pack_frame(0x7F, b"{}"))),
    (
        "truncated_header_2b_shut_wr",
        lambda c: (c.send_raw(b"\x00\x00"), c.sock.shutdown(socket.SHUT_WR)),
    ),
    (
        "truncated_payload_shut_wr",
        lambda c: (
            c.send_raw(pack_frame(TYPE_JSON, b"abc", length_override=20)),
            c.sock.shutdown(socket.SHUT_WR),
        ),
    ),
    ("invalid_utf8_in_0x00", lambda c: c.send_raw(pack_json_frame(b"\xff\xfe"))),
    ("broken_json", lambda c: c.send_raw(pack_json_frame(b"{bad"))),
    (
        "unknown_property",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "kind": "REQUEST",
                    "reqId": "r1",
                    "cmd": "HEARTBEAT_PING",
                    "extra": 1,
                }
            )
        ),
    ),
    (
        "legacy_v1_field_in_request",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "v": 1,
                    "kind": "REQUEST",
                    "reqId": "r1",
                    "cmd": "HEARTBEAT_PING",
                }
            )
        ),
    ),
    (
        "legacy_v2_field_in_request",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "v": 2,
                    "kind": "REQUEST",
                    "reqId": "r1",
                    "cmd": "HEARTBEAT_PING",
                }
            )
        ),
    ),
    (
        "legacy_ok_field_in_request",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "kind": "REQUEST",
                    "reqId": "r1",
                    "cmd": "HEARTBEAT_PING",
                    "ok": True,
                }
            )
        ),
    ),
    (
        "client_sent_response_kind",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "kind": "RESPONSE",
                    "reqId": "r1",
                    "payload": {"pong": True},
                }
            )
        ),
    ),
    (
        "client_sent_response_with_cmd",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "kind": "RESPONSE",
                    "reqId": "r1",
                    "cmd": "HEARTBEAT_PING",
                    "payload": {"pong": True},
                }
            )
        ),
    ),
    (
        "client_sent_response_with_ok",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "kind": "RESPONSE",
                    "reqId": "r1",
                    "ok": True,
                    "payload": {"pong": True},
                }
            )
        ),
    ),
    (
        "client_sent_response_with_v",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "v": 2,
                    "kind": "RESPONSE",
                    "reqId": "r1",
                    "payload": {"pong": True},
                }
            )
        ),
    ),
    (
        "client_sent_event_kind",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "kind": "EVENT",
                    "event": "GROUP_DELETED",
                    "payload": {},
                }
            )
        ),
    ),
]


@pytest.mark.parametrize(
    ("case_name", "sender"),
    _MALFORMED_OUTER_AND_ENVELOPE_CASES,
    ids=[name for name, _ in _MALFORMED_OUTER_AND_ENVELOPE_CASES],
)
def test_malformed_frame_or_envelope_disconnects_and_preserves_healthy_socket(
    server_factory,
    case_name: str,
    sender: Callable[[RawWireClient], None],
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as healthy:
        pre = _assert_ok(healthy.request("HEARTBEAT_PING", {"timestamp": 1}, req_id="healthy-pre"), "healthy-pre")
        assert pre["pong"] is True

        with RawWireClient(server.host, server.port).connect() as bad:
            sender(bad)
            bad.expect_eof(timeout=2.0)

        post = _assert_ok(
            healthy.request("HEARTBEAT_PING", {"timestamp": 2}, req_id=f"healthy-post-{case_name}"),
            f"healthy-post-{case_name}",
        )
        assert post["pong"] is True


@pytest.mark.parametrize(
    "unknown_cmd",
    [
        "NOOP_TEST",
        "FILE_INFO",
        "FILE_RENAME",
        "DIR_RENAME",
        "FILE_DELETE",
        "DIR_DELETE",
    ],
)
def test_unknown_or_removed_v1_command_returns_error_and_keeps_socket_open(
    server_factory,
    unknown_cmd: str,
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        _assert_ok(client.hello(req_id="unk-hello"), "unk-hello")
        resp = client.request(unknown_cmd, payload={}, req_id=f"unk-{unknown_cmd}")
        _assert_err(resp, "UNKNOWN_COMMAND", f"unk-{unknown_cmd}")

        hb = _assert_ok(client.request("HEARTBEAT_PING", req_id=f"after-{unknown_cmd}"), f"after-{unknown_cmd}")
        assert hb["pong"] is True


def test_unexpected_binary_chunk_while_unauthenticated_emits_transfer_failed_event(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        tid = uuid.uuid4()
        client.send_raw(pack_binary_chunk(tid, 0, b"abcd"))
        frame = client.recv_raw_frame()
        assert frame.frame_type == TYPE_JSON
        evt = json.loads(frame.raw_payload.decode("utf-8"))

        assert set(evt.keys()) == {"kind", "event", "payload"}
        assert evt["kind"] == "EVENT"
        assert evt["event"] == "TRANSFER_FAILED"
        assert "eventId" not in evt
        assert "reqId" not in evt
        assert "cmd" not in evt
        assert "ok" not in evt
        assert "v" not in evt
        assert evt["payload"]["transferId"] == str(tid)
        assert evt["payload"]["direction"] == "UPLOAD"
        assert evt["payload"]["code"] == "UNAUTHENTICATED"
        assert isinstance(evt["payload"]["message"], str) and evt["payload"]["message"]

        hb = _assert_ok(client.request("HEARTBEAT_PING", req_id="after-bin-unauth"), "after-bin-unauth")
        assert hb["pong"] is True


_MALFORMED_BINARY_CASES: list[tuple[str, bytes]] = [
    ("payload_25b_empty_data", pack_binary_chunk(uuid.uuid4(), 0, b"")),
    ("frame_25b_exact_boundary", pack_frame(TYPE_BINARY_CHUNK, b"\x00" * (MIN_BINARY_FRAME_LENGTH - 2))),
    ("payload_under_25b_short_subheader", pack_frame(TYPE_BINARY_CHUNK, b"\x00" * 10)),
    ("chunk_len_over_32768", pack_binary_chunk(uuid.uuid4(), 0, b"x" * 32_769)),
    ("negative_offset", pack_binary_chunk(uuid.uuid4(), -1, b"abcd")),
]


@pytest.mark.parametrize(
    ("case_name", "wire_bytes"),
    _MALFORMED_BINARY_CASES,
    ids=[name for name, _ in _MALFORMED_BINARY_CASES],
)
def test_malformed_binary_chunk_layout_disconnects(
    server_factory,
    case_name: str,
    wire_bytes: bytes,
) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as healthy:
        assert _assert_ok(healthy.request("HEARTBEAT_PING", req_id="bin-healthy-pre"), "bin-healthy-pre")["pong"] is True

        with RawWireClient(server.host, server.port).connect() as bad:
            bad.send_raw(wire_bytes)
            bad.expect_eof(timeout=2.0)

        post = _assert_ok(
            healthy.request("HEARTBEAT_PING", req_id=f"bin-healthy-post-{case_name}"),
            f"bin-healthy-post-{case_name}",
        )
        assert post["pong"] is True
