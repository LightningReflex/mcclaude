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
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BUNDLE = ROOT / "dist" / "mcclaude.py"
FILE_BYTES = b"McClaude headless smoke fixture\n"


def fixture_handler(token):
    from crypto import decrypt_raw, encrypt_raw

    class Relay(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def send_body(self, body):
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


def main():
    if sys.platform != "win32":
        raise SystemExit("The native WebDAV smoke requires Windows.")
    if not BUNDLE.is_file():
        raise SystemExit("Build dist/mcclaude.py before running the native WebDAV smoke.")

    with tempfile.TemporaryDirectory(prefix="mcclaude-headless-smoke-", ignore_cleanup_errors=True) as directory:
        root = Path(directory).resolve()
        os.environ["MCCLAUDE_CONFIG_DIR"] = str(root)
        sys.path.insert(0, str(ROOT / "user-client"))
        from config import CONFIG_DIR, save_config
        from mount_service import WindowsDrive

        assert CONFIG_DIR == root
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
                    capture_output=True, text=True, timeout=40,
                )
                assert token not in result.stdout + result.stderr and not result.stderr
                return result.returncode, json.loads(result.stdout)

            def cli(*args):
                code, result = invoke(*args)
                assert code == 0, (args, result)
                return result

            try:
                assert invoke("mount")[1]["code"] == "port_unavailable"
                reserved.close()
                mounted = cli("mount")
                assert mounted["mount"] == "mounted" and mounted["drive"] == f"{drive}:"
                assert cli("daemon", "start")["pid"] == mounted["pid"]
                mapped_root = Path(f"{drive}:\\")
                assert "Fixture" in (mapped_root / "AGENTS.md").read_text(encoding="utf-8")
                assert f"{drive}:\\" in (mapped_root / "Fixture" / "CLAUDE.md").read_text(encoding="utf-8")
                assert (mapped_root / "Fixture" / "example.txt").read_bytes() == FILE_BYTES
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
                assert cli("unmount")["mount"] == "unmounted"
                assert not WindowsDrive.target(drive)
                assert cli("mount")["mount"] == "mounted"
                print("PASS external loss detection, native reconnect, CLI unmount and remount", flush=True)

                asyncio.run(dashboard(bundle["McclaudeApp"], explicit=True))
                assert cli("daemon", "status")["daemon"] == "stopped"
                assert not WindowsDrive.target(drive)
                print("PASS reopened dashboard attached to the daemon and explicit quit unmounted it", flush=True)
            finally:
                for _ in range(10):
                    code, outcome = invoke("daemon", "stop")
                    if code == 0:
                        break
                    time.sleep(0.5)
                relay.shutdown()
                assert code == 0 and outcome["mount"] == "unmounted", outcome
                assert not WindowsDrive.target(drive), "Disposable mapping remains after smoke cleanup."


if __name__ == "__main__":
    main()
