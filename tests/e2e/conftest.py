from __future__ import annotations

import sys
from pathlib import Path

import pytest

from e2e.tui_driver import ClientTuiDriver


@pytest.fixture
def client_factory(
    built_classpath: tuple[str, str],
    tmp_path: Path,
    request: pytest.FixtureRequest,
):
    """Function fixture returning a factory that starts isolated ClientMain TUI drivers."""
    _, client_cp = built_classpath
    drivers: list[ClientTuiDriver] = []

    def start_client(
        port: int,
        host: str = "127.0.0.1",
        name: str | None = None,
        startup_timeout_s: float = 15.0,
    ) -> ClientTuiDriver:
        client_name = name or f"client_{len(drivers)}"
        work_dir = tmp_path / f"client_{client_name}"
        driver = ClientTuiDriver(
            client_cp=client_cp,
            host=host,
            port=port,
            work_dir=work_dir,
            name=client_name,
        )
        drivers.append(driver)
        driver.start(timeout=startup_timeout_s)
        return driver

    try:
        yield start_client
    finally:
        rep_call = getattr(request.node, "rep_call", None)
        rep_setup = getattr(request.node, "rep_setup", None)
        test_failed = bool(
            (rep_call is not None and rep_call.failed)
            or (rep_setup is not None and rep_setup.failed)
        )
        for driver in reversed(drivers):
            driver.close()
            if test_failed:
                dump = driver.formatted_output()
                print(dump, file=sys.stderr)
                request.node.add_report_section("teardown", f"client {driver.name} stdout/stderr", dump)
