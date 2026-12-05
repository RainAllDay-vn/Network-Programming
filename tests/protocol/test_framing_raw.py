from __future__ import annotations

import socket
import struct
import uuid
from typing import Callable

import pytest

from protocol.wire import (
    RawWireClient,
    pack_binary_chunk,
    pack_frame,
    pack_json_frame,
)

pytestmark = pytest.mark.protocol


def test_heartbeat_ping_raw_wire_bytes(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        req = {
            "v": 1,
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
        assert frame.raw_bytes[4] == 0x00
        assert frame.frame_type == 0x00

        env = client.parse_json_envelope(frame)
        assert env["v"] == 1
        assert env["kind"] == "RESPONSE"
        assert env["reqId"] == "hb-raw-1"
        assert env["cmd"] == "HEARTBEAT_PING"
        assert env["ok"] is True
        assert env["payload"]["pong"] is True
        assert env["payload"]["timestamp"] == 1700000000123
        assert isinstance(env["payload"]["serverTime"], int)


def test_one_byte_fragmentation(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        wire_bytes = pack_json_frame(
            {
                "v": 1,
                "kind": "REQUEST",
                "reqId": "frag-1",
                "cmd": "HEARTBEAT_PING",
                "payload": {"timestamp": 42},
            }
        )
        client.send_fragmented(wire_bytes, [1] * len(wire_bytes))
        frame = client.recv_raw_frame()
        env = client.parse_json_envelope(frame)

        assert env["v"] == 1
        assert env["kind"] == "RESPONSE"
        assert env["reqId"] == "frag-1"
        assert env["ok"] is True
        assert env["payload"]["pong"] is True
        assert env["payload"]["timestamp"] == 42


def test_concatenated_frames_in_single_send(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        frames = [
            pack_json_frame(
                {
                    "v": 1,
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
            assert env["kind"] == "RESPONSE"
            assert env["reqId"] == f"concat-{idx}"
            assert env["cmd"] == "HEARTBEAT_PING"
            assert env["ok"] is True
            assert env["payload"]["pong"] is True
            assert env["payload"]["timestamp"] == idx


_MALFORMED_OUTER_AND_ENVELOPE_CASES: list[tuple[str, Callable[[RawWireClient], None]]] = [
    ("length_zero", lambda c: c.send_raw(pack_frame(0x00, b"", length_override=0))),
    ("length_over_max", lambda c: c.send_raw(pack_frame(0x00, b"{}", length_override=1_048_577))),
    ("length_0xffffffff", lambda c: c.send_raw(pack_frame(0x00, b"{}", length_override=0xFFFFFFFF))),
    ("unknown_type_0x02", lambda c: c.send_raw(pack_frame(0x02, b"{}"))),
    ("unknown_type_0x7f", lambda c: c.send_raw(pack_frame(0x7F, b"{}"))),
    (
        "truncated_header_2b_shut_wr",
        lambda c: (c.send_raw(b"\x00\x00"), c.sock.shutdown(socket.SHUT_WR)),
    ),
    (
        "truncated_payload_shut_wr",
        lambda c: (
            c.send_raw(pack_frame(0x00, b"abc", length_override=20)),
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
                    "v": 1,
                    "kind": "REQUEST",
                    "reqId": "r1",
                    "cmd": "HEARTBEAT_PING",
                    "extra": 1,
                }
            )
        ),
    ),
    (
        "unsupported_version_2",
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
        "client_sent_response_kind",
        lambda c: c.send_raw(
            pack_json_frame(
                {
                    "v": 1,
                    "kind": "RESPONSE",
                    "reqId": "r1",
                    "cmd": "HEARTBEAT_PING",
                    "ok": True,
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
        pre = healthy.request("HEARTBEAT_PING", {"timestamp": 1}, req_id="healthy-pre")
        assert pre["ok"] is True

        with RawWireClient(server.host, server.port).connect() as bad:
            sender(bad)
            bad.expect_eof(timeout=2.0)

        post = healthy.request("HEARTBEAT_PING", {"timestamp": 2}, req_id=f"healthy-post-{case_name}")
        assert post["ok"] is True
        assert post["payload"]["pong"] is True


def test_unknown_command_returns_error_and_keeps_socket_open(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        resp = client.request("NOOP_TEST", payload={}, req_id="unk-1")
        assert resp["v"] == 1
        assert resp["kind"] == "RESPONSE"
        assert resp["reqId"] == "unk-1"
        assert resp["cmd"] == "NOOP_TEST"
        assert resp["ok"] is False
        assert resp["error"]["code"] == "UNKNOWN_COMMAND"

        hb = client.request("HEARTBEAT_PING", req_id="after-unk")
        assert hb["ok"] is True
        assert hb["payload"]["pong"] is True


def test_unexpected_binary_chunk_while_unauthenticated_returns_bad_request(server_factory) -> None:
    server = server_factory()
    with RawWireClient(server.host, server.port).connect() as client:
        client.send_raw(pack_binary_chunk(uuid.uuid4(), 0, b"abcd"))
        resp = client.parse_json_envelope(client.recv_raw_frame())

        assert resp["v"] == 1
        assert resp["kind"] == "RESPONSE"
        assert resp["reqId"] == "n/a"
        assert resp["cmd"] == "BINARY_CHUNK"
        assert resp["ok"] is False
        assert resp["error"]["code"] == "BAD_REQUEST"

        hb = client.request("HEARTBEAT_PING", req_id="after-bin-unauth")
        assert hb["ok"] is True
        assert hb["payload"]["pong"] is True


_MALFORMED_BINARY_CASES: list[tuple[str, bytes]] = [
    ("payload_under_29b_empty_data", pack_binary_chunk(uuid.uuid4(), 0, b"")),
    ("payload_under_29b_short_subheader", pack_frame(0x01, b"\x00" * 10)),
    ("chunk_len_zero", pack_binary_chunk(uuid.uuid4(), 0, b"abcd", chunk_len_override=0)),
    ("chunk_len_over_32768", pack_binary_chunk(uuid.uuid4(), 0, b"x" * 32_769)),
    ("chunk_len_mismatch", pack_binary_chunk(uuid.uuid4(), 0, b"abcd", chunk_len_override=10)),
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
        assert healthy.request("HEARTBEAT_PING", req_id="bin-healthy-pre")["ok"] is True

        with RawWireClient(server.host, server.port).connect() as bad:
            bad.send_raw(wire_bytes)
            bad.expect_eof(timeout=2.0)

        post = healthy.request("HEARTBEAT_PING", req_id=f"bin-healthy-post-{case_name}")
        assert post["ok"] is True
        assert post["payload"]["pong"] is True
