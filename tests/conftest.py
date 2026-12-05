from __future__ import annotations

import os
import re
import subprocess
import sys
import threading
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable

import pytest

REPO_ROOT = Path(__file__).resolve().parent.parent
JACKSON_VERSION = "2.18.2"
_LISTENING_RE = re.compile(r"Listening on 0\.0\.0\.0:(\d+)")


@dataclass
class ServerHandle:
    """Handle to a running ServerMain subprocess started by server_factory."""

    host: str
    port: int
    storage_dir: Path
    process: subprocess.Popen[str]
    stop: Callable[[], None]
    stdout_lines: list[str] = field(default_factory=list, repr=False)
    stderr_lines: list[str] = field(default_factory=list, repr=False)

    def formatted_output(self) -> str:
        stdout_text = "".join(self.stdout_lines) or "<empty>"
        stderr_text = "".join(self.stderr_lines) or "<empty>"
        return (
            f"=== ServerMain (port={self.port}, pid={self.process.pid}, "
            f"returncode={self.process.poll()}) ===\n"
            f"--- stdout ---\n{stdout_text}\n"
            f"--- stderr ---\n{stderr_text}\n"
        )


@pytest.hookimpl(tryfirst=True, hookwrapper=True)
def pytest_runtest_makereport(item: pytest.Item, call: pytest.CallInfo[object]):
    outcome = yield
    rep = outcome.get_result()
    setattr(item, f"rep_{rep.when}", rep)


def _resolve_jackson_jars() -> list[str]:
    m2_repo = Path(os.environ.get("M2_REPO", str(Path.home() / ".m2" / "repository")))
    rel_jars = [
        f"com/fasterxml/jackson/core/jackson-databind/{JACKSON_VERSION}/jackson-databind-{JACKSON_VERSION}.jar",
        f"com/fasterxml/jackson/core/jackson-core/{JACKSON_VERSION}/jackson-core-{JACKSON_VERSION}.jar",
        f"com/fasterxml/jackson/core/jackson-annotations/{JACKSON_VERSION}/jackson-annotations-{JACKSON_VERSION}.jar",
    ]
    resolved: list[str] = []
    for rel in rel_jars:
        jar_path = m2_repo / rel
        if not jar_path.is_file():
            raise RuntimeError(
                f"Required Jackson {JACKSON_VERSION} JAR not found at {jar_path}. "
                "Set M2_REPO or populate ~/.m2/repository."
            )
        resolved.append(str(jar_path))
    return resolved


@pytest.fixture(scope="session")
def built_classpath() -> tuple[str, str]:
    """Compile server/client if target/classes are missing and return (server_cp, client_cp)."""
    server_classes = REPO_ROOT / "server" / "target" / "classes"
    client_classes = REPO_ROOT / "client" / "target" / "classes"

    if not server_classes.is_dir() or not client_classes.is_dir():
        subprocess.run(
            ["mvn", "-f", str(REPO_ROOT / "pom.xml"), "-o", "compile", "-q"],
            cwd=str(REPO_ROOT),
            check=True,
        )

    if not server_classes.is_dir():
        raise RuntimeError(f"Missing compiled server classes at {server_classes}")
    if not client_classes.is_dir():
        raise RuntimeError(f"Missing compiled client classes at {client_classes}")

    jackson_jars = _resolve_jackson_jars()
    server_cp = os.pathsep.join([str(server_classes), *jackson_jars])
    client_cp = os.pathsep.join([str(client_classes), *jackson_jars])
    return server_cp, client_cp


@pytest.fixture
def server_factory(
    built_classpath: tuple[str, str],
    tmp_path: Path,
    request: pytest.FixtureRequest,
):
    """Function fixture returning a factory that starts isolated ServerMain processes."""
    server_cp, _ = built_classpath
    handles: list[ServerHandle] = []

    def start_server(
        storage_dir: Path | str | None = None,
        chunk_delay_ms: int | None = None,
        idle_timeout_ms: int | None = None,
        watchdog_interval_ms: int | None = None,
        startup_timeout_s: float = 15.0,
    ) -> ServerHandle:
        if storage_dir is None:
            resolved_storage = tmp_path / f"server_storage_{len(handles)}"
        else:
            resolved_storage = Path(storage_dir)
        resolved_storage.mkdir(parents=True, exist_ok=True)

        cmd = [
            "java",
            "-cp",
            server_cp,
            "com.fileshare.server.ServerMain",
            "--port",
            "0",
            "--storage",
            str(resolved_storage),
        ]
        if chunk_delay_ms is not None:
            cmd.extend(["--download-chunk-delay-ms", str(chunk_delay_ms)])
        if idle_timeout_ms is not None:
            cmd.extend(["--upload-idle-timeout-ms", str(idle_timeout_ms)])
        if watchdog_interval_ms is not None:
            cmd.extend(["--upload-watchdog-interval-ms", str(watchdog_interval_ms)])

        proc = subprocess.Popen(
            cmd,
            cwd=str(REPO_ROOT),
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
            bufsize=1,
        )

        stdout_lines: list[str] = []
        stderr_lines: list[str] = []
        cond = threading.Condition()
        bound_port: int | None = None
        stdout_eof = False

        def _read_stdout() -> None:
            nonlocal bound_port, stdout_eof
            assert proc.stdout is not None
            try:
                for line in iter(proc.stdout.readline, ""):
                    with cond:
                        stdout_lines.append(line)
                        if bound_port is None:
                            match = _LISTENING_RE.search(line)
                            if match is not None:
                                bound_port = int(match.group(1))
                                cond.notify_all()
            finally:
                with cond:
                    stdout_eof = True
                    cond.notify_all()

        def _read_stderr() -> None:
            assert proc.stderr is not None
            for line in iter(proc.stderr.readline, ""):
                with cond:
                    stderr_lines.append(line)

        t_out = threading.Thread(target=_read_stdout, name="server-stdout-reader", daemon=True)
        t_err = threading.Thread(target=_read_stderr, name="server-stderr-reader", daemon=True)
        t_out.start()
        t_err.start()

        stop_lock = threading.Lock()
        stopped = False

        def stop() -> None:
            nonlocal stopped
            with stop_lock:
                if stopped:
                    return
                stopped = True
                if proc.poll() is None:
                    proc.terminate()
                    try:
                        proc.wait(timeout=5.0)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=5.0)
                t_out.join(timeout=1.0)
                t_err.join(timeout=1.0)
                if proc.stdout is not None:
                    proc.stdout.close()
                if proc.stderr is not None:
                    proc.stderr.close()

        with cond:
            cond.wait_for(lambda: bound_port is not None or stdout_eof, timeout=startup_timeout_s)
            ready_port = bound_port

        if ready_port is None:
            stop()
            with cond:
                out_dump = "".join(stdout_lines) or "<empty>"
                err_dump = "".join(stderr_lines) or "<empty>"
            raise RuntimeError(
                f"ServerMain failed to bind within {startup_timeout_s}s "
                f"(returncode={proc.poll()}).\n"
                f"--- stdout ---\n{out_dump}\n"
                f"--- stderr ---\n{err_dump}"
            )

        handle = ServerHandle(
            host="127.0.0.1",
            port=ready_port,
            storage_dir=resolved_storage,
            process=proc,
            stop=stop,
            stdout_lines=stdout_lines,
            stderr_lines=stderr_lines,
        )
        handles.append(handle)
        return handle

    try:
        yield start_server
    finally:
        rep_call = getattr(request.node, "rep_call", None)
        rep_setup = getattr(request.node, "rep_setup", None)
        test_failed = bool(
            (rep_call is not None and rep_call.failed)
            or (rep_setup is not None and rep_setup.failed)
        )
        for handle in reversed(handles):
            handle.stop()
            if test_failed:
                dump = handle.formatted_output()
                print(dump, file=sys.stderr)
                request.node.add_report_section("teardown", "server stdout/stderr", dump)
