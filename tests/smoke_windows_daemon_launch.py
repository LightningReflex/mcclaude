"""Verify the bundled Windows daemon launch through a real CPython venv."""

import json
import os
import secrets
import subprocess
import sys
import tempfile
from contextlib import ExitStack
from pathlib import Path

from process_test_support import WINDOWLESS, windows_process


ROOT = Path(__file__).resolve().parents[1]
BUNDLE = ROOT / "dist" / "mcclaude.py"


def venv_python(directory: Path) -> Path:
    if sys.prefix != sys.base_prefix:
        return Path(sys.executable)
    result = subprocess.run(
        [sys.executable, "-m", "venv", "--system-site-packages", "--without-pip", str(directory)],
        capture_output=True, text=True, timeout=30, **WINDOWLESS,
    )
    if result.returncode:
        raise AssertionError(result.stderr or result.stdout)
    return directory / "Scripts" / "python.exe"


def console_windows(*pids: int) -> list[dict]:
    # Attach from a disposable subprocess, keeping the test runner's console intact.
    probe = """
import json
import sys
import pywintypes
import win32console
import win32gui

results = []
win32console.FreeConsole()
for value in sys.argv[1:]:
    pid = int(value)
    try:
        win32console.AttachConsole(pid)
    except pywintypes.error as exc:
        if exc.winerror != 6:  # ERROR_INVALID_HANDLE means the target has no console.
            raise
        results.append({"pid": pid, "attached": False, "visible": False})
    else:
        try:
            window = win32console.GetConsoleWindow()
            results.append({
                "pid": pid,
                "attached": True,
                "visible": bool(window and win32gui.IsWindowVisible(window)),
                "members": win32console.GetConsoleProcessList(),
            })
        finally:
            win32console.FreeConsole()
print(json.dumps(results))
"""
    result = subprocess.run(
        [sys.executable, "-c", probe, *map(str, pids)],
        stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=10, **WINDOWLESS,
    )
    if result.returncode:
        raise AssertionError(result.stderr or result.stdout)
    return json.loads(result.stdout)


def main() -> None:
    if sys.platform != "win32":
        raise SystemExit("The venv launch smoke requires Windows.")
    if not BUNDLE.is_file():
        raise SystemExit("Build dist/mcclaude.py before running the venv launch smoke.")

    import win32api
    import win32con
    import win32event

    with tempfile.TemporaryDirectory(prefix="mcclaude-windowless-smoke-") as directory, ExitStack() as stack:
        root = Path(directory).resolve()
        config_dir = root / "client"
        os.environ["MCCLAUDE_CONFIG_DIR"] = str(config_dir)
        sys.path.insert(0, str(ROOT / "user-client"))
        from config import CONFIG_DIR, save_config

        assert CONFIG_DIR == config_dir
        token = secrets.token_hex(24)
        save_config({"api_url": "http://127.0.0.1:1", "token": token})
        launcher = venv_python(root / "venv")
        base_python = Path(sys._base_executable)
        assert not launcher.samefile(base_python), "Expected a distinct venv redirector executable."

        def cli(action):
            with subprocess.Popen(
                [str(launcher), str(BUNDLE), "daemon", action, "--json"],
                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, **WINDOWLESS,
            ) as process:
                try:
                    stdout, stderr = process.communicate(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.communicate()
                    raise
                assert token not in stdout + stderr, "The command exposed the fixture token."
                assert process.returncode == 0 and not stderr, stderr or stdout
                return process.pid, json.loads(stdout)

        try:
            starter_pid, started = cli("start")  # communicate() has waited for this venv launcher to exit.
            _, status = cli("status")
            daemon_pid = status["pid"]
            assert status["daemon"] == "running" and daemon_pid == started["pid"]
            assert status["mount"] == "unmounted"
            assert cli("start")[1]["pid"] == daemon_pid

            interpreter = windows_process(daemon_pid)
            redirector_pid = interpreter["ParentProcessId"]
            assert len({starter_pid, daemon_pid, redirector_pid}) == 3
            redirector = windows_process(redirector_pid)
            assert Path(redirector["ExecutablePath"]).samefile(launcher)
            assert Path(interpreter["ExecutablePath"]).samefile(base_python)
            for record in (redirector, interpreter):
                assert "_serve" in record["CommandLine"]
                assert token not in record["CommandLine"], "The daemon exposed the fixture token in argv."

            handles = []
            for pid in (redirector_pid, daemon_pid):
                handle = win32api.OpenProcess(win32con.SYNCHRONIZE, False, pid)
                stack.callback(handle.Close)
                handles.append(handle)
            windows = console_windows(redirector_pid, daemon_pid)
            assert all(not window["visible"] for window in windows), windows
            # A pseudoconsole can have an invisible HWND even when its terminal
            # is visible. Check that the interpreter did not allocate its own session.
            if any(window["attached"] for window in windows):
                members = {redirector_pid, daemon_pid}
                assert all(window["attached"] and members <= set(window["members"]) for window in windows), windows
        finally:
            _, stopped = cli("stop")
            assert stopped["daemon"] == "stopped" and stopped["mount"] == "unmounted"

        for handle in handles:
            assert win32event.WaitForSingleObject(handle, 5000) == win32event.WAIT_OBJECT_0
        assert not (config_dir / "runtime" / "endpoint.json").exists()
        print(f"PASS venv starter {starter_pid} exited and daemon {daemon_pid} remained responsive")
        print(f"PASS redirector {redirector_pid} and interpreter {daemon_pid} have no visible console window")
        print(f"Console attachment observed for {sum(window['attached'] for window in windows)} of 2 processes")
        print("PASS authenticated stop exited both daemon processes without creating a drive")


if __name__ == "__main__":
    main()
