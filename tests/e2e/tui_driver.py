from __future__ import annotations

import codecs
import os
import re
import subprocess
import threading
import time
from pathlib import Path

_STATUS_PROMPT_RE = re.compile(r"\[State: [^\r\n]*\]\r?\nclient> ")


class TuiTimeoutError(TimeoutError):
    """Raised when ClientTuiDriver times out waiting for a prompt, pattern, or exit."""


class ClientTuiDriver:
    """Interactive subprocess driver for com.fileshare.client.ClientMain TUI (Protocol v2)."""

    def __init__(
        self,
        client_cp: str,
        host: str,
        port: int,
        work_dir: Path | str,
        name: str = "client",
    ) -> None:
        self.client_cp = client_cp
        self.host = host
        self.port = port
        self.work_dir = Path(work_dir)
        self.name = name

        self._proc: subprocess.Popen[bytes] | None = None
        self._cond = threading.Condition()
        self._buffer = ""
        self._stderr_chunks: list[str] = []
        self._stdout_eof = False
        self._prompt_cursor = 0
        self._output_cursor = 0
        self._stdout_thread: threading.Thread | None = None
        self._stderr_thread: threading.Thread | None = None
        self._close_lock = threading.Lock()
        self._closed = False

    @property
    def full_output(self) -> str:
        with self._cond:
            return self._buffer

    @property
    def stderr_output(self) -> str:
        with self._cond:
            return "".join(self._stderr_chunks)

    def mark(self) -> int:
        """Return the current stdout buffer length for anchored wait_for_output calls."""
        with self._cond:
            return len(self._buffer)

    def formatted_output(self) -> str:
        pid = self._proc.pid if self._proc is not None else None
        rc = self._proc.poll() if self._proc is not None else None
        stdout_text = self.full_output or "<empty>"
        stderr_text = self.stderr_output or "<empty>"
        return (
            f"=== ClientMain[{self.name}] (host={self.host}:{self.port}, "
            f"cwd={self.work_dir}, pid={pid}, returncode={rc}) ===\n"
            f"--- stdout ---\n{stdout_text}\n"
            f"--- stderr ---\n{stderr_text}\n"
        )

    def start(self, timeout: float = 15.0) -> str:
        """Spawn ClientMain in work_dir and wait for the initial TUI prompt."""
        if self._proc is not None:
            raise RuntimeError(f"ClientTuiDriver[{self.name}] already started")

        self.work_dir.mkdir(parents=True, exist_ok=True)
        cmd = [
            "java",
            "-cp",
            self.client_cp,
            "com.fileshare.client.ClientMain",
            "--host",
            self.host,
            "--port",
            str(self.port),
        ]
        self._proc = subprocess.Popen(
            cmd,
            cwd=str(self.work_dir),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        )

        self._stdout_thread = threading.Thread(
            target=self._read_stdout,
            name=f"tui-stdout-{self.name}",
            daemon=True,
        )
        self._stderr_thread = threading.Thread(
            target=self._read_stderr,
            name=f"tui-stderr-{self.name}",
            daemon=True,
        )
        self._stdout_thread.start()
        self._stderr_thread.start()

        try:
            return self.wait_for_prompt(timeout=timeout)
        except Exception:
            self.close()
            raise

    def _read_stdout(self) -> None:
        assert self._proc is not None and self._proc.stdout is not None
        fd = self._proc.stdout.fileno()
        decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
        try:
            while True:
                try:
                    chunk = os.read(fd, 4096)
                except OSError:
                    break
                if not chunk:
                    break
                text = decoder.decode(chunk, final=False)
                if text:
                    with self._cond:
                        self._buffer += text
                        self._cond.notify_all()
        finally:
            tail = decoder.decode(b"", final=True)
            with self._cond:
                if tail:
                    self._buffer += tail
                self._stdout_eof = True
                self._cond.notify_all()

    def _read_stderr(self) -> None:
        assert self._proc is not None and self._proc.stderr is not None
        fd = self._proc.stderr.fileno()
        decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")
        try:
            while True:
                try:
                    chunk = os.read(fd, 4096)
                except OSError:
                    break
                if not chunk:
                    break
                text = decoder.decode(chunk, final=False)
                if text:
                    with self._cond:
                        self._stderr_chunks.append(text)
        finally:
            tail = decoder.decode(b"", final=True)
            if tail:
                with self._cond:
                    self._stderr_chunks.append(tail)

    def wait_for_prompt(self, timeout: float = 5.0) -> str:
        """Wait for the next [State: ...]\\nclient>  status prompt and return newly captured text."""
        if self._proc is None:
            raise RuntimeError(f"ClientTuiDriver[{self.name}] is not started")

        deadline = time.monotonic() + timeout
        with self._cond:
            while True:
                match = _STATUS_PROMPT_RE.search(self._buffer, self._prompt_cursor)
                if match is not None:
                    segment = self._buffer[self._prompt_cursor : match.end()]
                    self._prompt_cursor = match.end()
                    self._output_cursor = max(self._output_cursor, match.end())
                    return segment

                if self._stdout_eof:
                    rc = self._proc.poll()
                    tail = self._buffer[self._prompt_cursor :]
                    raise TuiTimeoutError(
                        f"ClientTuiDriver[{self.name}] reached EOF (returncode={rc}) "
                        f"before status prompt appeared.\n--- recent stdout ---\n{tail}\n"
                        f"--- stderr ---\n{''.join(self._stderr_chunks) or '<empty>'}"
                    )

                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    tail = self._buffer[self._prompt_cursor :]
                    raise TuiTimeoutError(
                        f"ClientTuiDriver[{self.name}] timed out after {timeout:.1f}s "
                        f"waiting for status prompt.\n--- pending stdout ---\n{tail}\n"
                        f"--- stderr ---\n{''.join(self._stderr_chunks) or '<empty>'}"
                    )
                self._cond.wait(timeout=remaining)

    def send_command(self, cmd: str, timeout: float = 5.0) -> str:
        """Send one command line to ClientTui and wait for completion at the next status prompt."""
        if self._proc is None or self._proc.stdin is None:
            raise RuntimeError(f"ClientTuiDriver[{self.name}] is not started")
        if self._proc.poll() is not None:
            raise RuntimeError(
                f"ClientTuiDriver[{self.name}] already exited (returncode={self._proc.returncode})"
            )

        line = cmd.rstrip("\r\n") + "\n"
        self._proc.stdin.write(line.encode("utf-8"))
        self._proc.stdin.flush()
        return self.wait_for_prompt(timeout=timeout)

    def passwd(self, old_password: str, new_password: str, timeout: float = 5.0) -> str:
        return self.send_command(f"passwd {old_password} {new_password}", timeout=timeout)

    def gupdate(self, group_id: int, group_name: str, description: str = "", timeout: float = 5.0) -> str:
        cmd = f"gupdate {group_id} {group_name}" + (f" {description}" if description else "")
        return self.send_command(cmd, timeout=timeout)

    def gdelete(self, group_id: int, timeout: float = 5.0) -> str:
        return self.send_command(f"gdelete {group_id}", timeout=timeout)

    def myrequests(self, status: str | None = None, timeout: float = 5.0) -> str:
        cmd = "myrequests" + (f" {status}" if status else "")
        return self.send_command(cmd, timeout=timeout)

    def jcancel(self, join_request_id: int, timeout: float = 5.0) -> str:
        return self.send_command(f"jcancel {join_request_id}", timeout=timeout)

    def kick(self, group_id: int, target_user_id: int, timeout: float = 5.0) -> str:
        return self.send_command(f"kick {group_id} {target_user_id}", timeout=timeout)

    def transferadmin(self, group_id: int, target_user_id: int, timeout: float = 5.0) -> str:
        return self.send_command(f"transferadmin {group_id} {target_user_id}", timeout=timeout)

    def info(self, path: str, timeout: float = 5.0) -> str:
        return self.send_command(f"info {path}", timeout=timeout)

    def search(
        self,
        query: str | None = None,
        *,
        group_id: int | None = None,
        entry_type: str | None = None,
        author: str | None = None,
        timeout: float = 5.0,
    ) -> str:
        parts = ["search"]
        if query is not None:
            parts.append(query)
        if group_id is not None:
            parts.extend(["--group", str(group_id)])
        if entry_type is not None:
            parts.extend(["--type", entry_type])
        if author is not None:
            parts.extend(["--author", author])
        return self.send_command(" ".join(parts), timeout=timeout)

    def upload(
        self,
        local_path: str,
        remote_path: str | None = None,
        *,
        overwrite: bool = False,
        timeout: float = 10.0,
    ) -> str:
        parts = ["upload", local_path]
        if remote_path is not None:
            parts.append(remote_path)
        if overwrite:
            parts.append("--overwrite")
        return self.send_command(" ".join(parts), timeout=timeout)

    def download(
        self,
        remote_path: str,
        local_path: str | None = None,
        *,
        async_mode: bool = False,
        timeout: float = 10.0,
    ) -> str:
        parts = ["download", remote_path]
        if local_path is not None:
            parts.append(local_path)
        if async_mode:
            parts.append("--async")
        return self.send_command(" ".join(parts), timeout=timeout)

    def dabort(self, transfer_id: str, timeout: float = 5.0) -> str:
        return self.send_command(f"dabort {transfer_id}", timeout=timeout)

    def rename(self, path: str, new_name: str, expected_type: str | None = None, timeout: float = 5.0) -> str:
        cmd = f"rename {path} {new_name}" + (f" {expected_type}" if expected_type else "")
        return self.send_command(cmd, timeout=timeout)

    def mv(self, path: str, dest_path: str, timeout: float = 5.0) -> str:
        return self.send_command(f"mv {path} {dest_path}", timeout=timeout)

    def cp(self, path: str, dest_path: str, timeout: float = 5.0) -> str:
        return self.send_command(f"cp {path} {dest_path}", timeout=timeout)

    def delete(self, path: str, recursive: bool = False, timeout: float = 5.0) -> str:
        return self.send_command(f"del {path} {'true' if recursive else 'false'}", timeout=timeout)

    def sync(self, after_event_id: int | None = None, limit: int | None = None, timeout: float = 5.0) -> str:
        parts = ["sync"]
        if after_event_id is not None:
            parts.append(str(after_event_id))
            if limit is not None:
                parts.append(str(limit))
        return self.send_command(" ".join(parts), timeout=timeout)

    def wait_for_output(
        self,
        pattern: str,
        timeout: float = 5.0,
        since: int | None = None,
    ) -> str:
        """Wait for regex pattern to appear in new stdout output (safe with interleaved events)."""
        if self._proc is None:
            raise RuntimeError(f"ClientTuiDriver[{self.name}] is not started")

        compiled = re.compile(pattern, re.DOTALL)
        deadline = time.monotonic() + timeout
        with self._cond:
            search_from = self._output_cursor if since is None else since
            while True:
                match = compiled.search(self._buffer, search_from)
                if match is not None:
                    segment = self._buffer[search_from : match.end()]
                    self._output_cursor = max(self._output_cursor, match.end())
                    return segment

                if self._stdout_eof:
                    rc = self._proc.poll()
                    tail = self._buffer[search_from:]
                    raise TuiTimeoutError(
                        f"ClientTuiDriver[{self.name}] reached EOF (returncode={rc}) "
                        f"waiting for pattern {pattern!r}.\n--- searched stdout ---\n{tail}\n"
                        f"--- stderr ---\n{''.join(self._stderr_chunks) or '<empty>'}"
                    )

                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    tail = self._buffer[search_from:]
                    raise TuiTimeoutError(
                        f"ClientTuiDriver[{self.name}] timed out after {timeout:.1f}s "
                        f"waiting for pattern {pattern!r}.\n--- searched stdout ---\n{tail}\n"
                        f"--- stderr ---\n{''.join(self._stderr_chunks) or '<empty>'}"
                    )
                self._cond.wait(timeout=remaining)

    def quit(self, timeout: float = 5.0) -> int:
        """Send 'quit' to ClientTui, wait for clean process exit, and return exit code."""
        if self._proc is None:
            raise RuntimeError(f"ClientTuiDriver[{self.name}] is not started")

        if self._proc.poll() is None and self._proc.stdin is not None:
            try:
                self._proc.stdin.write(b"quit\n")
                self._proc.stdin.flush()
            except OSError:
                pass

        try:
            rc = self._proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired as exc:
            self.close()
            raise TuiTimeoutError(
                f"ClientTuiDriver[{self.name}] did not exit within {timeout:.1f}s after 'quit'"
            ) from exc

        if self._stdout_thread is not None:
            self._stdout_thread.join(timeout=1.0)
        if self._stderr_thread is not None:
            self._stderr_thread.join(timeout=1.0)
        self._close_pipes()
        with self._close_lock:
            self._closed = True
        return rc

    def close(self) -> None:
        """Ensure the subprocess is stopped and all pipe/thread resources are released."""
        with self._close_lock:
            if self._closed:
                return
            self._closed = True

            proc = self._proc
            if proc is not None and proc.poll() is None:
                if proc.stdin is not None:
                    try:
                        proc.stdin.write(b"quit\n")
                        proc.stdin.flush()
                    except OSError:
                        pass
                try:
                    proc.wait(timeout=2.0)
                except subprocess.TimeoutExpired:
                    proc.terminate()
                    try:
                        proc.wait(timeout=3.0)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=3.0)

            if self._stdout_thread is not None:
                self._stdout_thread.join(timeout=1.0)
            if self._stderr_thread is not None:
                self._stderr_thread.join(timeout=1.0)
            self._close_pipes()

    def _close_pipes(self) -> None:
        if self._proc is None:
            return
        for pipe in (self._proc.stdin, self._proc.stdout, self._proc.stderr):
            if pipe is not None:
                try:
                    pipe.close()
                except OSError:
                    pass
