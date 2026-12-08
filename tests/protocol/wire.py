from __future__ import annotations

import errno
import json
import socket
import struct
import time
import uuid
from dataclasses import dataclass
from typing import Any, Sequence

PROTOCOL_VERSION = 2
TYPE_JSON = 0x00
TYPE_BINARY_CHUNK = 0x01
MAX_FRAME_LENGTH = 1_048_576
MAX_CHUNK_LEN = 32_768
BINARY_SUBHEADER_BYTES = 24
MIN_BINARY_FRAME_LENGTH = 1 + BINARY_SUBHEADER_BYTES + 1  # 26


@dataclass(frozen=True)
class RawFrame:
    """Raw LTV frame decoded directly from TCP bytes."""

    declared_length: int
    frame_type: int
    raw_payload: bytes
    raw_bytes: bytes


@dataclass(frozen=True)
class BinaryChunk:
    """Parsed Type 0x01 binary chunk subheader and data."""

    transfer_id: uuid.UUID
    offset: int
    data: bytes

    @property
    def chunk_len(self) -> int:
        return len(self.data)


def pack_frame(
    frame_type: int,
    payload: bytes,
    length_override: int | None = None,
) -> bytes:
    """Pack a raw LTV frame: 4B BE length N + 1B type + payload."""
    declared_len = (1 + len(payload)) if length_override is None else length_override
    header = struct.pack(">IB", declared_len & 0xFFFFFFFF, frame_type & 0xFF)
    return header + payload


def pack_json_frame(
    obj_or_bytes: dict[str, Any] | str | bytes | bytearray,
    length_override: int | None = None,
    type_override: int = TYPE_JSON,
) -> bytes:
    """Pack a Type 0x00 JSON frame (with optional length/type overrides for fuzzing)."""
    if isinstance(obj_or_bytes, (bytes, bytearray)):
        payload = bytes(obj_or_bytes)
    elif isinstance(obj_or_bytes, str):
        payload = obj_or_bytes.encode("utf-8")
    else:
        payload = json.dumps(obj_or_bytes, separators=(",", ":")).encode("utf-8")
    return pack_frame(type_override, payload, length_override=length_override)


def pack_binary_chunk(
    transfer_id: uuid.UUID,
    offset: int,
    data: bytes,
    length_override: int | None = None,
) -> bytes:
    """Pack a Type 0x01 binary chunk frame: 16B UUID + 8B BE signed offset + data."""
    subheader = transfer_id.bytes + struct.pack(">q", offset)
    payload = subheader + data
    return pack_frame(TYPE_BINARY_CHUNK, payload, length_override=length_override)


class RawWireClient:
    """Pure-stdlib black-box TCP wire driver for the LTV v2 protocol."""

    def __init__(
        self,
        host: str = "127.0.0.1",
        port: int = 0,
        timeout: float = 5.0,
    ) -> None:
        self.host = host
        self.port = port
        self.timeout = timeout
        self._sock: socket.socket | None = None

    def connect(
        self,
        host: str | None = None,
        port: int | None = None,
        timeout: float | None = None,
    ) -> "RawWireClient":
        target_host = self.host if host is None else host
        target_port = self.port if port is None else port
        target_timeout = self.timeout if timeout is None else timeout
        if target_port <= 0:
            raise ValueError(f"Invalid target port: {target_port}")
        self.close()
        sock = socket.create_connection((target_host, target_port), timeout=target_timeout)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self._sock = sock
        self.host = target_host
        self.port = target_port
        self.timeout = target_timeout
        return self

    def close(self) -> None:
        if self._sock is not None:
            try:
                self._sock.close()
            except OSError:
                pass
            self._sock = None

    def __enter__(self) -> "RawWireClient":
        if self._sock is None:
            self.connect()
        return self

    def __exit__(self, exc_type: object, exc: object, tb: object) -> None:
        self.close()

    @property
    def sock(self) -> socket.socket:
        if self._sock is None:
            raise RuntimeError("RawWireClient is not connected")
        return self._sock

    def send_raw(self, data: bytes) -> None:
        self.sock.sendall(data)

    def send_fragmented(
        self,
        data: bytes,
        chunk_sizes: Sequence[int],
        delay_s: float = 0.0,
    ) -> None:
        """Send raw bytes split into explicit TCP write sizes."""
        pos = 0
        total = len(data)
        for size in chunk_sizes:
            if pos >= total:
                break
            if size <= 0:
                raise ValueError(f"Fragment size must be > 0, got {size}")
            end = min(pos + size, total)
            self.sock.sendall(data[pos:end])
            pos = end
            if delay_s > 0 and pos < total:
                time.sleep(delay_s)
        if pos < total:
            self.sock.sendall(data[pos:])

    def send_concatenated(self, frames: Sequence[bytes]) -> None:
        """Send multiple pre-packed frames in a single TCP sendall."""
        self.sock.sendall(b"".join(frames))

    def _recv_exact(self, n: int, timeout: float | None = None) -> bytes:
        sock = self.sock
        prev_timeout = sock.gettimeout()
        if timeout is not None:
            sock.settimeout(timeout)
        try:
            chunks: list[bytes] = []
            remaining = n
            while remaining > 0:
                chunk = sock.recv(remaining)
                if not chunk:
                    raise EOFError(
                        f"Unexpected EOF while reading {n} bytes "
                        f"(received {n - remaining} bytes)"
                    )
                chunks.append(chunk)
                remaining -= len(chunk)
            return b"".join(chunks)
        finally:
            if timeout is not None:
                sock.settimeout(prev_timeout)

    def recv_raw_frame(self, timeout: float | None = None) -> RawFrame:
        header = self._recv_exact(4, timeout=timeout)
        (declared_len,) = struct.unpack(">I", header)
        if declared_len < 1:
            raise ValueError(f"Server sent invalid LTV frame length N={declared_len}")
        body = self._recv_exact(declared_len, timeout=timeout)
        frame_type = body[0]
        raw_payload = body[1:]
        return RawFrame(
            declared_length=declared_len,
            frame_type=frame_type,
            raw_payload=raw_payload,
            raw_bytes=header + body,
        )

    @staticmethod
    def parse_json_envelope(frame: RawFrame) -> dict[str, Any]:
        if frame.frame_type != TYPE_JSON:
            raise ValueError(f"Expected Type 0x00 JSON frame, got 0x{frame.frame_type:02X}")
        return json.loads(frame.raw_payload.decode("utf-8"))

    @staticmethod
    def parse_binary_chunk(frame: RawFrame) -> BinaryChunk:
        if frame.frame_type != TYPE_BINARY_CHUNK:
            raise ValueError(f"Expected Type 0x01 binary frame, got 0x{frame.frame_type:02X}")
        payload = frame.raw_payload
        if len(payload) < BINARY_SUBHEADER_BYTES + 1:
            raise ValueError(f"Type 0x01 payload too short: {len(payload)} bytes")
        transfer_id = uuid.UUID(bytes=payload[:16])
        (offset,) = struct.unpack(">q", payload[16:BINARY_SUBHEADER_BYTES])
        data = payload[BINARY_SUBHEADER_BYTES:]
        return BinaryChunk(
            transfer_id=transfer_id,
            offset=offset,
            data=data,
        )

    def request(
        self,
        cmd: str,
        payload: dict[str, Any] | None = None,
        req_id: str | None = None,
        timeout: float | None = None,
    ) -> dict[str, Any]:
        rid = req_id if req_id is not None else f"req-{uuid.uuid4().hex[:12]}"
        envelope: dict[str, Any] = {
            "kind": "REQUEST",
            "reqId": rid,
            "cmd": cmd,
        }
        if payload is not None:
            envelope["payload"] = payload
        self.send_raw(pack_json_frame(envelope))
        frame = self.recv_raw_frame(timeout=timeout)
        return self.parse_json_envelope(frame)

    def hello(
        self,
        protocol_version: int = PROTOCOL_VERSION,
        req_id: str | None = None,
        timeout: float | None = None,
    ) -> dict[str, Any]:
        """Send a HELLO negotiation request and return the parsed RESPONSE envelope."""
        return self.request(
            "HELLO",
            {"protocolVersion": protocol_version},
            req_id=req_id,
            timeout=timeout,
        )

    def expect_eof(self, timeout: float = 2.0) -> None:
        """Assert that the peer closes or resets the connection without sending further frames."""
        sock = self.sock
        prev_timeout = sock.gettimeout()
        deadline = time.monotonic() + timeout
        try:
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise AssertionError(
                        f"Expected server to close socket within {timeout:.2f}s, but connection stayed open"
                    )
                sock.settimeout(remaining)
                try:
                    data = sock.recv(4096)
                except (ConnectionResetError, BrokenPipeError):
                    return
                except OSError as exc:
                    if exc.errno in (errno.ECONNRESET, errno.EPIPE, errno.ENOTCONN, errno.ECONNABORTED):
                        return
                    raise AssertionError(f"Unexpected socket error while waiting for EOF: {exc}") from exc
                except socket.timeout as exc:
                    raise AssertionError(
                        f"Expected server to close socket within {timeout:.2f}s, but timed out"
                    ) from exc

                if data == b"":
                    return
                raise AssertionError(
                    f"Expected EOF/disconnect from server, but received {len(data)} bytes: {data!r}"
                )
        finally:
            try:
                sock.settimeout(prev_timeout)
            except OSError:
                pass
