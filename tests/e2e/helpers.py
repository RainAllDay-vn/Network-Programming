from __future__ import annotations

import re

from e2e.tui_driver import ClientTuiDriver


def extract_json_int(output: str, field: str) -> int:
    """Extract an integer JSON field value from the command's response summary output."""
    summary_matches = re.findall(
        rf'\[CLIENT\] [A-Z_]+ OK [^\r\n]*payload=\{{[^\r\n]*"{re.escape(field)}"\s*:\s*(\d+)',
        output,
    )
    if summary_matches:
        return int(summary_matches[-1])

    matches = re.findall(rf'"{re.escape(field)}"\s*:\s*(\d+)', output)
    if not matches:
        raise AssertionError(f"Expected JSON field {field!r} in TUI output:\n{output}")
    return int(matches[-1])


def extract_transfer_id(output: str) -> str:
    """Extract the transferId UUID printed by 'download ... --async'."""
    matches = re.findall(r"transferId=([0-9a-fA-F-]+)", output)
    if not matches:
        raise AssertionError(f"Expected transferId=<uuid> in TUI output:\n{output}")
    return matches[-1]


def connect_and_login(
    driver: ClientTuiDriver,
    host: str,
    port: int,
    username: str,
    password: str,
    full_name: str,
    *,
    register: bool = True,
) -> int:
    """Connect a TUI client (v2 HELLO), optionally register an account, log in, and return userId."""
    conn_out = driver.send_command(f"connect {host} {port}")
    assert f"[CLIENT] Connected to {host}:{port}" in conn_out, conn_out
    assert "v2 negotiated" in conn_out, conn_out

    if register:
        reg_out = driver.send_command(f"register {username} {password} {full_name}")
        assert "[CLIENT] AUTH_REGISTER OK" in reg_out, reg_out

    login_out = driver.send_command(f"login {username} {password}")
    assert "[CLIENT] AUTH_LOGIN OK" in login_out, login_out
    assert f"| user={username} (id=" in login_out, login_out
    return extract_json_int(login_out, "userId")
