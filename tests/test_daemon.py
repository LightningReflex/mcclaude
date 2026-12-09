"""Headless client lifecycle, authentication and mount-state regressions."""

import json
import os
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import Mock, patch

CLIENT = Path(__file__).resolve().parents[1] / "user-client"
sys.path.insert(0, str(CLIENT))

import daemon
from config import private_directory, write_private_json
from mount_service import DaemonError, MountConfig, MountService, read_mapping


class DaemonLifecycleTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="mcclaude-daemon-test-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.env = {**os.environ, "MCCLAUDE_CONFIG_DIR": str(self.root)}
        self.runtime = self.root / "runtime"
        self.token = secrets.token_hex(24)
        write_private_json(self.root / "config.json", {
            "api_url": "http://127.0.0.1:1", "token": self.token,
        })
        self.addCleanup(self.cli, "daemon", "stop")

    def cli(self, *args, exit_code=0):
        command = [sys.executable, str(CLIENT / "cli.py"), *args, "--json"]
        response = subprocess.run(command, env=self.env, text=True, capture_output=True, timeout=20)
        self.assertNotIn(self.token, repr(command))
        self.assertNotIn(self.token, response.stdout + response.stderr)
        self.assertEqual(response.returncode, exit_code, response.stderr or response.stdout)
        self.assertEqual(response.stderr, "")
        return json.loads(response.stdout)

    def test_start_status_concurrent_starts_and_idempotent_stop(self):
        self.assertEqual(self.cli("daemon", "status")["daemon"], "stopped")
        with ThreadPoolExecutor(max_workers=6) as pool:
            results = list(pool.map(lambda _: self.cli("daemon", "start"), range(6)))
        pids = {result["pid"] for result in results}
        self.assertEqual(len(pids), 1)
        self.assertTrue(all(result["configured"] for result in results))
        self.assertEqual(self.cli("daemon", "status")["pid"], pids.pop())
        self.assertEqual(self.cli("daemon", "stop")["daemon"], "stopped")
        self.assertEqual(self.cli("daemon", "stop")["daemon"], "stopped")
        self.assertFalse((self.runtime / "endpoint.json").exists())

    def test_stale_pid_and_wrong_process_are_ignored(self):
        private_directory(self.runtime)
        # A stale PID can now identify a different, live Python process.
        innocent = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(120)"], env=self.env,
        )
        self.addCleanup(innocent.wait, 5)
        self.addCleanup(innocent.terminate)
        with socket.socket() as impostor:
            impostor.bind(("127.0.0.1", 0))
            impostor.listen()
            write_private_json(self.runtime / "endpoint.json", {
                "pid": innocent.pid, "protocol": 1,
                "port": impostor.getsockname()[1], "key": secrets.token_hex(32),
            })
            (self.runtime / "owner.lock").touch()
            self.assertEqual(self.cli("daemon", "stop")["daemon"], "stopped")
            self.assertIsNone(innocent.poll())
            running = self.cli("daemon", "start")
            self.assertNotEqual(running["pid"], innocent.pid)
            self.cli("daemon", "stop")
            self.assertIsNone(innocent.poll())

    def test_stop_timeout_keeps_owner_and_rejects_impostor(self):
        private_directory(self.runtime)
        with daemon.DaemonLock(self.runtime / "owner.lock") as owner, socket.socket() as listener:
            self.assertTrue(owner.acquire())
            listener.bind(("127.0.0.1", 0))
            listener.listen()
            write_private_json(self.runtime / "endpoint.json", {
                "pid": os.getpid(), "protocol": 1,
                "port": listener.getsockname()[1], "key": secrets.token_hex(32),
            })
            with patch.object(daemon, "DAEMON_RUNTIME", self.runtime), patch.object(daemon, "STOP_TIMEOUT", 0.15):
                started = time.monotonic()
                with self.assertRaisesRegex(DaemonError, "timed out") as failure:
                    daemon.daemon_stop()
                self.assertEqual(failure.exception.code, "shutdown_timeout")
                self.assertLess(time.monotonic() - started, 1)
                self.assertTrue(daemon._daemon_running())
            self.assertTrue((self.runtime / "endpoint.json").exists())

    def test_control_rejects_bad_authentication_and_stays_usable(self):
        self.cli("daemon", "start")
        endpoint = json.loads((self.runtime / "endpoint.json").read_text(encoding="utf-8"))
        with socket.create_connection(("127.0.0.1", endpoint["port"]), timeout=2) as sock:
            key = bytes.fromhex(endpoint["key"])
            hello = daemon._read_frame(sock, key, b"hello", time.monotonic() + 2)
            nonce = bytes.fromhex(hello["nonce"])
            sock.sendall(daemon._encode_frame(bytes(32), b"request" + nonce, {
                "action": "stop", "deadline": time.monotonic() + 2,
            }))
            self.assertEqual(sock.recv(1), b"")
        self.assertEqual(self.cli("daemon", "status")["daemon"], "running")

    def test_crashed_process_releases_ownership_and_stale_endpoint_is_replaced(self):
        process = subprocess.Popen(
            [sys.executable, str(CLIENT / "cli.py"), "_serve"], env=self.env,
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        try:
            deadline = time.monotonic() + 8
            while not (self.runtime / "endpoint.json").exists() and time.monotonic() < deadline:
                time.sleep(0.05)
            self.assertEqual(self.cli("daemon", "status")["pid"], process.pid)
        finally:
            process.kill()  # This is the child owned by the test.
            process.wait(timeout=5)
        self.assertTrue((self.runtime / "endpoint.json").exists())
        self.assertEqual(self.cli("daemon", "status")["daemon"], "stopped")
        self.assertNotEqual(self.cli("daemon", "start")["pid"], process.pid)

    def test_startup_timeout_is_bounded_and_leaves_existing_owner_alone(self):
        private_directory(self.runtime)
        with daemon.DaemonLock(self.runtime / "owner.lock") as owner:
            self.assertTrue(owner.acquire())
            with patch.object(daemon, "CONFIG_DIR", self.root), patch.object(daemon, "DAEMON_RUNTIME", self.runtime), \
                    patch.object(daemon, "START_TIMEOUT", 0.15), patch.object(daemon.subprocess, "Popen") as spawn:
                with self.assertRaises(DaemonError) as failure:
                    daemon.daemon_start()
                self.assertEqual(failure.exception.code, "startup_timeout")
                spawn.assert_not_called()

    def test_private_endpoint_permissions_and_credential_separation(self):
        result = self.cli("daemon", "start")
        endpoint = self.runtime / "endpoint.json"
        self.assertNotIn(self.token, endpoint.read_text(encoding="utf-8"))
        if sys.platform == "win32":
            import win32api
            import win32security

            handle = win32security.OpenProcessToken(win32api.GetCurrentProcess(), 8)
            try:
                sid = win32security.GetTokenInformation(handle, win32security.TokenUser)[0]
            finally:
                handle.Close()
            acl = win32security.GetNamedSecurityInfo(
                str(endpoint), win32security.SE_FILE_OBJECT, win32security.DACL_SECURITY_INFORMATION,
            ).GetSecurityDescriptorDacl()
            self.assertEqual(acl.GetAceCount(), 1)
            self.assertEqual(acl.GetAce(0)[-1], sid)
            processes = subprocess.run(
                ["powershell", "-NoProfile", "-Command",
                 f"(Get-CimInstance Win32_Process -Filter 'ProcessId={result['pid']}').CommandLine"],
                check=True, capture_output=True, text=True, timeout=10,
            )
            self.assertIn("_serve", processes.stdout)
            self.assertNotIn(self.token, processes.stdout)
        else:
            self.assertEqual(self.runtime.stat().st_mode & 0o077, 0)
            self.assertEqual(endpoint.stat().st_mode & 0o077, 0)

    @unittest.skipIf(sys.platform == "win32", "Native Windows drives are supported")
    def test_platform_can_start_and_stop_but_cannot_mount(self):
        self.assertEqual(self.cli("daemon", "start")["mount"], "unsupported")
        self.assertEqual(self.cli("mount", exit_code=4)["code"], "unsupported_platform")
        self.assertEqual(self.cli("unmount", exit_code=4)["code"], "unsupported_platform")
        self.assertEqual(self.cli("daemon", "stop")["daemon"], "stopped")


class FakeDrive:
    def __init__(self):
        self.targets = {}
        self.cancelled = []

    def target(self, drive):
        return self.targets.get(drive, "")

    def mount(self, mapping):
        self.targets[mapping.drive] = mapping.remote

    def unmount(self, mapping):
        self.cancelled.append(mapping.drive)
        self.targets.pop(mapping.drive)


class MountLifecycleTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="mcclaude-mount-test-")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        with socket.socket() as port:
            port.bind(("127.0.0.1", 0))
            self.port = port.getsockname()[1]
        self.saved = MountConfig("Z", self.port, "http://127.0.0.1:1", "test-token")
        config_stub = patch("mount_service.saved_mount_settings", side_effect=lambda: self.saved)
        config_stub.start()
        self.addCleanup(config_stub.stop)
        self.service = MountService(self.root, "test")
        self.service.native = FakeDrive()
        self.addCleanup(self.service.unmount)

    def test_mount_is_idempotent_and_remount_recovers_lost_mapping(self):
        self.service.mount()
        journal = read_mapping(self.service.journal)
        self.assertEqual(self.service.status(True)["mount"], "mounted")
        self.service.mount()
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.service.native.targets.clear()
        self.assertEqual(self.service.status(True)["mount"], "mapping_lost")
        self.service.mount()
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.service.unmount()
        self.assertEqual(self.service.status(True)["mount"], "unmounted")
        self.service.mount()
        self.assertEqual(self.service.status(True)["mount"], "mounted")

    def test_crash_recovery_adopts_only_matching_journal_and_windows_session(self):
        self.service.mount()
        journal = read_mapping(self.service.journal)
        self.service._stop_dav()  # A crash can leave the Windows mapping in place.
        self.assertEqual(self.service.status(True)["mount"], "orphaned")
        self.assertEqual(self.service.status(False)["mount"], "other_session")
        self.service.mount()
        self.assertEqual(self.service.status(True)["mount"], "mounted")
        self.assertEqual(read_mapping(self.service.journal), journal)

    def test_config_change_keeps_mapping_until_reapplied(self):
        self.service.mount()
        journal = read_mapping(self.service.journal)
        server = self.service.server
        self.saved = MountConfig("Z", self.port, "http://127.0.0.1:2", "new-token")
        self.assertEqual(self.service.status(True)["mount"], "config_changed")
        self.service.mount()
        self.assertIs(self.service.server, server)
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.assertEqual(self.service.active_settings, self.saved)
        self.assertEqual(self.service.native.cancelled, [])

    def test_mount_refuses_conflicts_without_unmapping_other_drives(self):
        native = self.service.native
        native.targets["Z"] = r"\\other\share"
        with self.assertRaises(DaemonError) as error:
            self.service.mount()
        self.assertEqual(error.exception.code, "drive_conflict")
        self.assertEqual(native.cancelled, [])
        native.targets.clear()
        self.service.mount()
        native.targets["Z"] = r"\\other\share"
        self.assertEqual(self.service.status(True)["mount"], "drive_conflict")
        self.service.unmount()
        self.assertTrue(native.targets["Z"])
        self.assertEqual(native.cancelled, [])

    def test_occupied_new_port_leaves_existing_mount_available(self):
        self.service.mount()
        with socket.socket() as occupied:
            occupied.bind(("127.0.0.1", 0))
            occupied.listen()
            self.saved = MountConfig("Z", occupied.getsockname()[1], "http://127.0.0.1:1", "test-token")
            with self.assertRaises(DaemonError) as error:
                self.service.mount()
            self.assertEqual(error.exception.code, "port_unavailable")
        self.assertEqual(self.service.status(True)["mount"], "config_changed")
        self.assertEqual(self.service.status(True)["dav_port"], self.port)
        self.assertEqual(self.service.native.cancelled, [])

    def test_unsupported_mount_message(self):
        self.service.native = None
        self.assertEqual(self.service.status(True)["mount"], "unsupported")
        with self.assertRaises(DaemonError) as error:
            self.service.mount()
        self.assertEqual(error.exception.code, "unsupported_platform")
        self.assertIn("only on Windows", str(error.exception))

    def test_daemon_exit_has_a_bounded_webdav_drain(self):
        release = threading.Event()
        self.service.server = Mock()
        self.service.server.stop.side_effect = release.wait
        self.service.thread = threading.Thread()
        self.addCleanup(release.set)
        with patch("mount_service.DAV_SHUTDOWN_GRACE", 0.1):
            start = time.monotonic()
            self.service.unmount(ending=True)
            self.assertLess(time.monotonic() - start, 1)
            self.assertIsNone(self.service.server)
