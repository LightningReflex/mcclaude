"""Exercise the built client on Windows with a disposable relay and drive."""

import asyncio
import base64
import hashlib
import json
import os
import runpy
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
from contextlib import suppress
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from process_test_support import WINDOWLESS, assert_fixture_process

ROOT = Path(__file__).resolve().parents[1]
BUNDLE = ROOT / "dist" / "mcclaude.py"
FILE_BYTES = b"McClaude headless smoke fixture\n"


def fixture_handler(token):
    from crypto import decrypt_raw, encrypt_raw

    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def send_body(self, body):
            with suppress(BrokenPipeError, ConnectionResetError):
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        def authorized(self):
            if self.headers.get("X-Token-Hash") == hashlib.sha256(token.encode()).hexdigest():
                return True
            self.send_error(403)
            return False

        def do_GET(self):
            if self.authorized():
                self.send_body(json.dumps({"servers": [
                    {"id": "test", "name": "Fixture", "online": True},
                ]}).encode())

        def do_POST(self):
            if not self.authorized():
                return
            body = self.rfile.read(int(self.headers["Content-Length"]))
            request = json.loads(decrypt_raw(token, body))
            if request["type"] == "file_list":
                result = {"entries": [{"name": "example.txt", "type": "file", "size": len(FILE_BYTES)}]}
            elif request["type"] == "file_read" and request["data"]["path"] == "example.txt":
                if stall := getattr(self.server, "read_stall", None):
                    entered, release = stall
                    entered.set()
                    release.wait(25)
                result = {"content_base64": base64.b64encode(FILE_BYTES).decode()}
            else:
                result = {"plugins": []}
            self.send_body(encrypt_raw(token, json.dumps({"result": result}).encode()))

    return Relay


async def dashboard(app_type, *, explicit=False):
    from textual.widgets import Button, Static
    from textual.worker import WorkerCancelled

    app = app_type()
    async with app.run_test(size=(100, 40)) as pilot:
        await pilot.pause()
        await app.workers.wait_for_complete()
        await pilot.pause()
        assert str(app.screen.query_one("#mount-btn", Button).label).startswith("Unmount")
        assert "mounted" in str(app.screen.query_one("#mount-status", Static).render())
        assert "1 server(s)" in str(app.screen.query_one("#status", Static).render())
        if explicit:
            assert await pilot.click("#quit-unmount-btn")
            assert await pilot.click("#confirm-quit")
            with suppress(WorkerCancelled):  # The worker exits the app after the daemon stops.
                await app.workers.wait_for_complete()
        else:
            await pilot.press("q")


def check_shell_refresh(drive, reconcile):
    """Observe the drive change in an already-open, hidden Shell subscriber."""
    import win32api
    import win32con
    import win32gui
    from win32com.shell import shell, shellcon

    path = f"{drive}:\\"
    item, _ = shell.SHILCreateFromPath(path, 0)
    message = win32con.WM_APP + 1
    received = False

    def on_update(*_args):
        nonlocal received
        received = True
        return 0

    window = win32gui.WNDCLASS()
    window.hInstance = win32api.GetModuleHandle(None)
    window.lpszClassName = "McClaudeHeadlessShellObserver"
    window.lpfnWndProc = {message: on_update}
    atom = win32gui.RegisterClass(window)
    hwnd = win32gui.CreateWindow(atom, "", 0, 0, 0, 0, 0, 0, 0, window.hInstance, None)
    try:
        registration = shell.SHChangeNotifyRegister(
            hwnd, shellcon.SHCNRF_ShellLevel | shellcon.SHCNRF_NewDelivery,
            shellcon.SHCNE_UPDATEITEM, message, (item, False),
        )
        assert registration, "The hidden shell observer could not subscribe to the disposable drive."
        try:
            result, _ = shell.SHGetFileInfo(path, 0, shellcon.SHGFI_DISPLAYNAME)
            assert result
            reconcile()
            deadline = time.monotonic() + 5
            while not received and time.monotonic() < deadline:
                win32gui.PumpWaitingMessages()
                time.sleep(0.01)
            assert received, "The existing shell subscriber received no drive update."
            result, info = shell.SHGetFileInfo(path, 0, shellcon.SHGFI_DISPLAYNAME)
            return info[3] if result else None
        finally:
            shell.SHChangeNotifyDeregister(registration)
    finally:
        win32gui.DestroyWindow(hwnd)
        win32gui.UnregisterClass(atom, window.hInstance)


def main():
    if sys.platform != "win32":
        raise SystemExit("The native WebDAV smoke requires Windows.")
    if not BUNDLE.is_file():
        raise SystemExit("Build dist/mcclaude.py before running the native WebDAV smoke.")

    with tempfile.TemporaryDirectory(prefix="mcclaude-headless-smoke-", ignore_cleanup_errors=True) as directory:
        root = Path(directory).resolve() / "client"
        os.environ["MCCLAUDE_CONFIG_DIR"] = str(root)
        sys.path.insert(0, str(ROOT / "user-client"))
        from config import CONFIG_DIR, save_config
        from mount_service import WindowsDrive, explorer_mount_point_key, read_mapping, windows_logon
        import win32serviceutil
        import winreg
        from win32com.shell import shell

        assert CONFIG_DIR == root
        assert win32serviceutil.QueryServiceStatus("WebClient")[1] == 4, "Native smoke needs WebClient already running."
        drive = next(letter for letter in "ZYXWVUT" if not WindowsDrive.target(letter))
        token = secrets.token_hex(24)
        with ThreadingHTTPServer(("127.0.0.1", 0), fixture_handler(token)) as relay, socket.socket() as reserved:
            threading.Thread(target=relay.serve_forever, daemon=True).start()
            reserved.bind(("127.0.0.1", 0))
            reserved.listen()
            port = reserved.getsockname()[1]
            config = {
                "api_url": f"http://127.0.0.1:{relay.server_port}",
                "token": token,
                "drive_letter": drive,
                "dav_port": port,
                "agents": ["codex"],
                "codex_home": str(root / "test-codex"),
            }
            save_config(config)
            bundle = runpy.run_path(str(BUNDLE), run_name="mcclaude_smoke_bundle")
            assert bundle["CONFIG_DIR"] == root
            bundle["_get_mcp_js_path"]().write_text(bundle["_MCP_SERVER_JS"], encoding="utf-8", newline="\n")

            def invoke(*args):
                result = subprocess.run(
                    [sys.executable, str(BUNDLE), *args, "--json"],
                    capture_output=True, text=True, timeout=40, **WINDOWLESS,
                )
                assert token not in result.stdout + result.stderr and not result.stderr
                return result.returncode, json.loads(result.stdout)

            def cli(*args):
                code, result = invoke(*args)
                assert code == 0, (args, result)
                return result

            fixture_label_keys = set()

            def label_key(expected_port=port):
                target = WindowsDrive.target(drive)
                mapping = read_mapping(root / "runtime" / f"mapping-{windows_logon()}.json")
                assert mapping and mapping.port == expected_port and mapping.matches(target)
                key = explorer_mount_point_key(mapping.explorer_remote)
                fixture_label_keys.add(key)
                return key

            def check_label_value(path):
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, path) as key:
                    assert winreg.QueryValueEx(key, "_LabelFromReg") == ("McClaude", winreg.REG_SZ)

            def check_label(path):
                check_label_value(path)
                # Read the shell's display name in a fresh process for each mapping.
                command = (
                    "import sys; from win32com.shell import shell, shellcon; "
                    "result, info = shell.SHGetFileInfo(sys.argv[1] + ':' + chr(92), 0, shellcon.SHGFI_DISPLAYNAME); "
                    "assert result; print(info[3])"
                )
                display = subprocess.run([sys.executable, "-c", command, drive], capture_output=True,
                                         text=True, timeout=5, check=True, **WINDOWLESS)
                assert display.stdout.strip() == f"McClaude ({drive}:)", display.stdout

            def observe_label_repair(path):
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, path, access=winreg.KEY_SET_VALUE) as key:
                    winreg.DeleteValue(key, "_LabelFromReg")

                def reconcile():
                    assert not cli("daemon", "status").get("warnings")

                name = check_shell_refresh(drive, reconcile)
                check_label(path)
                return name

            try:
                # A listener-free relay and a valid empty server list have different outcomes.
                with socket.socket() as unavailable:
                    unavailable.bind(("127.0.0.1", 0))
                    save_config({**config, "api_url": f"http://127.0.0.1:{unavailable.getsockname()[1]}"})
                    code, outcome = invoke("mount")
                    assert code == 8 and outcome["relay"] == "unavailable"
                    assert outcome["mount"] == "unmounted" and not WindowsDrive.target(drive)
                save_config(config)
                assert invoke("mount")[1]["code"] == "port_unavailable"
                reserved.close()
                mounted = cli("mount")
                assert mounted["mount"] == "mounted" and mounted["drive"] == f"{drive}:"
                assert mounted["relay"] == "ready" and mounted["server_count"] == 1
                assert not mounted.get("warnings"), mounted
                old_key = label_key()
                check_label(old_key)
                old_item, _ = shell.SHILCreateFromPath(f"{drive}:\\", 0)
                assert observe_label_repair(old_key) == f"McClaude ({drive}:)"
                assert cli("daemon", "start")["pid"] == mounted["pid"]
                mapped_root = Path(f"{drive}:\\")
                assert "Fixture" in (mapped_root / "AGENTS.md").read_text(encoding="utf-8")
                assert f"{drive}:\\" in (mapped_root / "Fixture" / "CLAUDE.md").read_text(encoding="utf-8")
                assert (mapped_root / "Fixture" / "example.txt").read_bytes() == FILE_BYTES
                with socket.socket() as unavailable:
                    unavailable.bind(("127.0.0.1", 0))
                    save_config({**config, "api_url": f"http://127.0.0.1:{unavailable.getsockname()[1]}"})
                    code, outcome = invoke("mount")
                    assert code == 8 and outcome["mount"] == "config_changed"
                    assert cli("daemon", "status")["pid"] == mounted["pid"]
                    assert (mapped_root / "Fixture" / "example.txt").read_bytes() == FILE_BYTES
                save_config(config)
                print("PASS relay readiness preserves an existing drive on failed replacement", flush=True)
                asyncio.run(dashboard(bundle["McclaudeApp"]))
                assert cli("daemon", "status")["pid"] == mounted["pid"]
                assert (mapped_root / "Fixture" / "example.txt").read_bytes() == FILE_BYTES
                print("PASS native mapping and encrypted read persist after dashboard quit", flush=True)

                target = WindowsDrive.target(drive)
                # Remove the disposable mapping externally and ask the same daemon to repair it.
                import win32wnet
                win32wnet.WNetCancelConnection2(f"{drive}:", 0, False)
                assert cli("daemon", "status")["mount"] == "mapping_lost"
                assert cli("mount")["pid"] == mounted["pid"]
                assert WindowsDrive.target(drive) == target
                check_label(old_key)
                assert cli("unmount")["mount"] == "unmounted"
                assert not WindowsDrive.target(drive)
                check_label_value(old_key)
                assert cli("mount")["mount"] == "mounted"
                new_key = label_key()
                assert new_key != old_key
                new_item, _ = shell.SHILCreateFromPath(f"{drive}:\\", 0)
                if new_item == old_item:
                    print("Observed the same root PIDL for two distinct mappings on the drive letter", flush=True)
                # This observer process can retain the letter's previous shell cache.
                observe_label_repair(new_key)
                print("PASS native reconnect, existing Shell observer refresh and independent exact labels", flush=True)

                asyncio.run(dashboard(bundle["McclaudeApp"], explicit=True))
                assert cli("daemon", "status")["daemon"] == "stopped"
                assert not WindowsDrive.target(drive)
                check_label_value(old_key)
                check_label_value(new_key)
                print("PASS reopened dashboard attached to the daemon and explicit quit unmounted it", flush=True)

                with socket.socket() as new_address:
                    new_address.bind(("127.0.0.1", 0))
                    crash_port = new_address.getsockname()[1]
                    save_config({**config, "dav_port": crash_port})
                crashed = subprocess.Popen(
                    [sys.executable, str(BUNDLE), "_serve"],
                    stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                    **WINDOWLESS,
                )
                try:
                    deadline = time.monotonic() + 8
                    while not (root / "runtime" / "endpoint.json").is_file() and time.monotonic() < deadline:
                        time.sleep(0.05)
                    assert_fixture_process(cli("mount")["pid"], crashed)
                    crash_key = label_key(crash_port)
                finally:
                    crashed.kill()  # The fixture owns this exact process.
                    crashed.wait(timeout=5)
                assert cli("daemon", "status")["mount"] == "orphaned"
                assert cli("daemon", "stop")["mount"] == "unmounted"
                assert not WindowsDrive.target(drive)
                check_label_value(crash_key)
                print("PASS CLI stop cleans the exact mapping after a daemon crash", flush=True)

                with socket.socket() as new_address:
                    new_address.bind(("127.0.0.1", 0))
                    slow_port = new_address.getsockname()[1]
                save_config({**config, "dav_port": slow_port})
                cli("mount")
                label_key(slow_port)
                mapping = read_mapping(root / "runtime" / f"mapping-{windows_logon()}.json")
                entered, release = threading.Event(), threading.Event()
                relay.read_stall = (entered, release)

                def slow_read():
                    connection = HTTPConnection("127.0.0.1", slow_port, timeout=20)
                    try:
                        with suppress(OSError):
                            connection.request("GET", f"{mapping.dav_path}/Fixture/example.txt")
                            connection.getresponse().read()
                    finally:
                        connection.close()

                reader = threading.Thread(target=slow_read, daemon=True)
                reader.start()
                try:
                    assert entered.wait(8), "Fixture DAV read did not reach the stalled upstream."
                    assert cli("unmount")["mount"] == "draining"
                    assert not WindowsDrive.target(drive)
                    assert cli("daemon", "status")["mount"] == "draining"
                    assert invoke("mount")[1]["code"] == "webdav_draining"
                    assert cli("daemon", "stop")["webdav"] == "interrupted"
                    print("PASS slow upstream drain leaves control responsive and reports bounded stop", flush=True)
                finally:
                    release.set()
                    reader.join(timeout=5)
            finally:
                for _ in range(10):
                    code, outcome = invoke("daemon", "stop")
                    if code == 0:
                        break
                    time.sleep(0.5)
                relay.shutdown()
                assert code == 0 and outcome["mount"] == "unmounted", outcome
                assert not WindowsDrive.target(drive), "Disposable mapping remains after smoke cleanup."
                for path in fixture_label_keys:
                    with suppress(FileNotFoundError):
                        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, path,
                                            access=winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
                            # Remove the test's own disposable value during teardown.
                            with suppress(FileNotFoundError):
                                if winreg.QueryValueEx(key, "_LabelFromReg") == ("McClaude", winreg.REG_SZ):
                                    winreg.DeleteValue(key, "_LabelFromReg")
                            subkeys, values, _ = winreg.QueryInfoKey(key)
                        if not subkeys and not values:
                            winreg.DeleteKey(winreg.HKEY_CURRENT_USER, path)


if __name__ == "__main__":
    main()
