"""Subprocess options and Windows process identity checks for test fixtures."""

import json
import subprocess
import sys


WINDOWLESS = {"creationflags": getattr(subprocess, "CREATE_NO_WINDOW", 0)}


def windows_process(pid: int) -> dict:
    """Return OS process metadata for a PID the fixture already owns."""
    command = (
        "[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)\n"
        f"Get-CimInstance Win32_Process -Filter 'ProcessId={pid}' | "
        "Select-Object ProcessId,ParentProcessId,ExecutablePath,CommandLine | ConvertTo-Json -Compress"
    )
    result = subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-Command", command],
        capture_output=True, encoding="utf-8", timeout=10, **WINDOWLESS,
    )
    if result.returncode or not result.stdout.strip():
        raise AssertionError(f"Could not inspect fixture PID {pid}. {result.stderr.strip()}")
    return json.loads(result.stdout)


def assert_fixture_process(pid: int, launched: subprocess.Popen) -> None:
    """A Windows venv redirector waits on the actual interpreter it launched."""
    if pid == launched.pid:
        return
    if sys.platform == "win32" and windows_process(pid)["ParentProcessId"] == launched.pid:
        return
    raise AssertionError(f"Fixture PID {pid} did not belong to launcher PID {launched.pid}.")
