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
from contextlib import ExitStack, suppress
from dataclasses import asdict, replace
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import Mock, patch

from client_test_env import CLIENT

import config
import daemon
import explorer_labels
from config import private_directory, write_private_json
from explorer_labels import EXPLORER_MOUNT_POINTS, ExplorerLabel, explorer_mount_point_key, read_explorer_labels
from mount_service import (
    DaemonError, Mapping, MountConfig, MountService, RelayCheck, WindowsDrive, read_mapping, wait_dav_drains,
)
from process_test_support import WINDOWLESS, assert_fixture_process
from smoke_headless_client import fixture_handler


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
        response = subprocess.run(command, env=self.env, text=True, capture_output=True, timeout=20, **WINDOWLESS)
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
            [sys.executable, "-c", "import time; time.sleep(120)"], env=self.env, **WINDOWLESS,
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

    def test_idle_unauthenticated_connections_time_out(self):
        self.cli("daemon", "start")
        endpoint = json.loads((self.runtime / "endpoint.json").read_text(encoding="utf-8"))
        with ExitStack() as stack:
            address = ("127.0.0.1", endpoint["port"])
            sockets = [stack.enter_context(socket.create_connection(address, timeout=1)) for _ in range(16)]
            for sock in sockets:
                # Read and discard the challenge, leaving the connection unauthenticated.
                key = bytes.fromhex(endpoint["key"])
                daemon._read_frame(sock, key, b"hello", time.monotonic() + 1)
            for sock in sockets:
                self.assertEqual(sock.recv(1), b"")
            self.assertEqual(self.cli("daemon", "status")["daemon"], "running")

    def test_crashed_process_releases_ownership_and_stale_endpoint_is_replaced(self):
        process = subprocess.Popen(
            [sys.executable, str(CLIENT / "cli.py"), "_serve"], env=self.env,
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            **WINDOWLESS,
        )
        try:
            deadline = time.monotonic() + 8
            while not (self.runtime / "endpoint.json").exists() and time.monotonic() < deadline:
                time.sleep(0.05)
            crashed_pid = self.cli("daemon", "status")["pid"]
            assert_fixture_process(crashed_pid, process)
        finally:
            process.kill()  # This is the child owned by the test.
            process.wait(timeout=5)
        self.assertTrue((self.runtime / "endpoint.json").exists())
        self.assertEqual(self.cli("daemon", "status")["daemon"], "stopped")
        self.assertNotEqual(self.cli("daemon", "start")["pid"], crashed_pid)

    def test_startup_timeout_is_bounded_and_leaves_existing_owner_alone(self):
        private_directory(self.runtime)
        with daemon.DaemonLock(self.runtime / "owner.lock") as owner:
            self.assertTrue(owner.acquire())
            with patch.object(daemon, "protect_config"), patch.object(daemon, "load_config"), \
                    patch.object(daemon, "DAEMON_RUNTIME", self.runtime), \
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
                check=True, capture_output=True, text=True, timeout=10, **WINDOWLESS,
            )
            self.assertIn("_serve", processes.stdout)
            self.assertNotIn(self.token, processes.stdout)
        else:
            self.assertEqual(self.runtime.stat().st_mode & 0o077, 0)
            self.assertEqual(endpoint.stat().st_mode & 0o077, 0)

    def test_bad_config_bytes_are_reported_as_json_with_no_traceback(self):
        path = self.root / "config.json"
        original = path.read_bytes()
        try:
            path.write_bytes(b'{"token":"' + self.token.encode() + b'\xff"}')
            for args in (("daemon", "status"), ("daemon", "start"), ("daemon", "stop")):
                self.assertEqual(self.cli(*args, exit_code=3)["code"], "invalid_config")
            if sys.platform == "win32":
                for command in ("mount", "unmount"):
                    self.assertEqual(self.cli(command, exit_code=3)["code"], "invalid_config")
            with patch.object(config, "CONFIG_FILE", path):
                with self.assertRaises(config.ConfigError) as error:
                    config.load_config()
                self.assertIsNone(error.exception.__context__)
                self.assertNotIn(self.token, repr(error.exception))
        finally:
            path.write_bytes(original)

    def test_stop_waits_for_start_lifecycle_lock_before_deciding_stopped(self):
        private_directory(self.runtime)
        with daemon.DaemonLock(self.runtime / "lifecycle.lock") as lifecycle:
            self.assertTrue(lifecycle.acquire())
            with patch.object(daemon, "DAEMON_RUNTIME", self.runtime), patch.object(daemon, "STOP_TIMEOUT", 0.1), \
                    patch.object(daemon, "_daemon_running") as running:
                with self.assertRaises(DaemonError) as outcome:
                    daemon.daemon_stop()
                self.assertEqual(outcome.exception.code, "busy")
                running.assert_not_called()

    def test_start_rejects_hardlinked_credentials(self):
        path = self.root / "config.json"
        alias = self.root / "alias"
        try:
            os.link(path, alias)
        except OSError:
            self.skipTest("Test filesystem does not support hard links")
        self.assertEqual(self.cli("daemon", "start", exit_code=1)["code"], "data_access")
        self.assertTrue(alias.samefile(path))

    @unittest.skipUnless(sys.platform == "win32", "Native Windows mapping recovery")
    def test_stop_fails_closed_for_an_unreadable_orphan_journal(self):
        path = self.runtime / f"mapping-{daemon.windows_logon()}.json"
        private_directory(self.runtime)
        path.write_text("invalid journal", encoding="utf-8")
        try:
            self.assertEqual(self.cli("daemon", "status")["mount"], "recovery_required")
            self.assertEqual(self.cli("daemon", "stop", exit_code=1)["code"], "mapping_state_invalid")
        finally:
            path.unlink()

    @unittest.skipUnless(sys.platform == "win32", "Windows ACLs")
    def test_start_tightens_explicit_acl_and_save_keeps_a_protected_user_only_file(self):
        import ntsecuritycon
        import win32security

        path = self.root / "config.json"
        sid, _ = config._windows_security(False)
        object_type = win32security.SE_FILE_OBJECT
        security_fields = win32security.DACL_SECURITY_INFORMATION | win32security.OWNER_SECURITY_INFORMATION

        def inject_broad_ace():
            descriptor = win32security.GetNamedSecurityInfo(str(path), object_type, security_fields)
            acl = descriptor.GetSecurityDescriptorDacl()
            acl.AddAccessAllowedAce(win32security.ACL_REVISION, ntsecuritycon.FILE_GENERIC_READ,
                                    win32security.CreateWellKnownSid(win32security.WinWorldSid))
            win32security.SetNamedSecurityInfo(
                str(path), object_type,
                win32security.DACL_SECURITY_INFORMATION | win32security.PROTECTED_DACL_SECURITY_INFORMATION,
                None, None, acl, None,
            )

        def verify():
            descriptor = win32security.GetNamedSecurityInfo(str(path), object_type, security_fields)
            self.assertEqual(descriptor.GetSecurityDescriptorOwner(), sid)
            self.assertTrue(descriptor.GetSecurityDescriptorControl()[0] & win32security.SE_DACL_PROTECTED)
            acl = descriptor.GetSecurityDescriptorDacl()
            self.assertEqual(acl.GetAceCount(), 1)
            self.assertEqual(acl.GetAce(0)[-1], sid)

        inject_broad_ace()
        self.cli("daemon", "start")
        verify()
        inject_broad_ace()
        with patch.object(config, "CONFIG_DIR", self.root), patch.object(config, "CONFIG_FILE", path):
            config.save_config({"token": self.token})
        verify()

    @unittest.skipUnless(sys.platform == "win32", "Windows ACLs")
    def test_windows_creation_assigns_token_user_with_protected_acl(self):
        import win32api
        import win32security

        handle = win32security.OpenProcessToken(win32api.GetCurrentProcess(), 8)
        try:
            user = win32security.GetTokenInformation(handle, win32security.TokenUser)
        finally:
            handle.Close()
        admin = win32security.CreateWellKnownSid(win32security.WinBuiltinAdministratorsSid)
        token = Mock()
        with patch.object(win32security, "OpenProcessToken", return_value=token), \
                patch.object(win32security, "GetTokenInformation", side_effect=lambda _, kind:
                             user if kind == win32security.TokenUser else admin) as metadata:
            _, attrs = config._windows_security(True)
        metadata.assert_called_once_with(token, win32security.TokenUser)
        self.assertEqual(attrs.SECURITY_DESCRIPTOR.GetSecurityDescriptorOwner(), user[0])
        self.assertTrue(attrs.SECURITY_DESCRIPTOR.GetSecurityDescriptorControl()[0] & win32security.SE_DACL_PROTECTED)
        private_directory(self.runtime)
        real = win32security.GetNamedSecurityInfo(str(self.runtime), win32security.SE_FILE_OBJECT,
                                                win32security.OWNER_SECURITY_INFORMATION)
        self.assertEqual(real.GetSecurityDescriptorOwner(), user[0])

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
        self.labels = {}
        self.notifications = []
        self.logons = {"test"}

    def target(self, drive):
        return self.targets.get(drive, "")

    def mount(self, mapping):
        self.targets[mapping.drive] = mapping.remote

    def unmount(self, mapping):
        self.cancelled.append(mapping.drive)
        self.targets.pop(mapping.drive)

    def has_label(self, target):
        return self.labels.get(target) == "McClaude"

    def set_label(self, target):
        self.labels[target] = "McClaude"

    def remove_label(self, target):
        self.labels.pop(target, None)

    def notify_label(self, mapping):
        if not mapping.matches(self.target(mapping.drive)):
            return False
        self.notifications.append(mapping)
        return True

    def active_logons(self):
        return self.logons


class RelayReadinessTests(unittest.TestCase):
    def test_expired_trickling_probe_allows_immediate_healthy_config_retry(self):
        reached = threading.Event()
        disconnected = threading.Event()
        release = threading.Event()

        class Trickle(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", "4096")
                self.end_headers()
                reached.set()
                try:
                    while not release.wait(0.1):
                        self.wfile.write(b"x")
                except OSError:
                    disconnected.set()

            def log_message(self, *_):
                pass

        class Healthy(Trickle):
            def do_GET(self):
                body = b'{"servers":[]}'
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        with tempfile.TemporaryDirectory() as root, \
                ThreadingHTTPServer(("127.0.0.1", 0), Trickle) as slow, \
                ThreadingHTTPServer(("127.0.0.1", 0), Healthy) as healthy:
            for relay in (slow, healthy):
                threading.Thread(target=relay.serve_forever, daemon=True).start()
            service = MountService(Path(root), "test")
            token = secrets.token_hex(16)
            settings = MountConfig("Z", 8766, f"http://127.0.0.1:{slow.server_port}", token)
            try:
                with self.assertRaises(DaemonError) as timeout:
                    service._require_relay(settings)
                self.assertEqual(timeout.exception.code, "relay_timeout")
                self.assertTrue(reached.is_set())
                expired = service.relay_check
                corrected = MountConfig("Z", 8766, f"http://127.0.0.1:{healthy.server_port}", token)
                self.assertEqual(service._require_relay(corrected).servers, 0)
                self.assertTrue(expired.done.is_set())
                self.assertTrue(disconnected.wait(2), "The timed-out HTTP connection survived the probe.")
            finally:
                release.set()
                slow.shutdown()
                healthy.shutdown()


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
        readiness = patch.object(RelayCheck, "run", lambda check: (setattr(check, "servers", 0), check.done.set()))
        readiness.start()
        self.addCleanup(readiness.stop)
        self.addCleanup(self.clean_mount)

    def clean_mount(self):
        self.service.unmount()
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))

    def wait_label_batches(self):
        labels = self.service.labels
        deadline = time.monotonic() + 5
        while True:
            with labels._lock:
                done = labels._done
                if done.is_set():
                    return
            self.assertTrue(done.wait(max(0, deadline - time.monotonic())))

    def test_mount_is_idempotent_and_remount_recovers_lost_mapping(self):
        self.service.mount()
        journal = read_mapping(self.service.journal)
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude"})
        self.assertEqual(self.service.status(True)["mount"], "mounted")
        self.service.mount()
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.service.native.targets.clear()
        self.service.native.labels.clear()
        self.assertEqual(self.service.status(True)["mount"], "mapping_lost")
        self.service.mount()
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude"})
        self.service.unmount()
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))
        self.assertEqual(self.service.status(True)["mount"], "unmounted")
        self.assertEqual(self.service.native.labels, {})
        self.service.mount()
        self.assertEqual(self.service.status(True)["mount"], "mounted")
        self.assertEqual(self.service.native.labels, {read_mapping(self.service.journal).explorer_remote: "McClaude"})

    def test_crash_recovery_adopts_only_matching_journal_and_windows_session(self):
        self.service.mount()
        journal = read_mapping(self.service.journal)
        self.service._stop_dav()  # A crash can leave the Windows mapping in place.
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))
        self.assertEqual(self.service.status(True)["mount"], "orphaned")
        self.service.native.labels.clear()
        self.assertEqual(self.service.status(False, reconcile_labels=True)["mount"], "other_session")
        self.assertEqual(self.service.native.labels, {})
        self.service.mount()
        self.assertEqual(self.service.status(True)["mount"], "mounted")
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude"})

    def test_running_status_reconciles_only_the_current_windows_target(self):
        self.service.mount()
        mapping = read_mapping(self.service.journal)
        alias = mapping.explorer_remote
        self.service.native.targets[mapping.drive] = alias.upper() + "\\"
        self.service.native.labels.clear()
        with daemon.ControlServer(self.root, "test") as control:
            control.mount_service = self.service
            reply, _ = control.dispatch({"action": "status", "logon": "test", "deadline": time.monotonic() + 1})
        self.assertEqual(reply["mount"], "mounted")
        self.assertEqual(self.service.native.labels, {alias: "McClaude"})

    def test_label_failure_preserves_healthy_mount_and_status_retries(self):
        with daemon.ControlServer(self.root, "test") as control:
            control.mount_service = self.service
            with patch.object(self.service.native, "set_label", side_effect=PermissionError("private path")):
                reply, _ = control.dispatch({"action": "mount", "logon": "test", "deadline": time.monotonic() + 3})
            self.assertTrue(reply["ok"])
            self.assertEqual(reply["mount"], "mounted")
            self.assertEqual(reply["warnings"][0]["code"], "explorer_label_unavailable")
            self.assertNotIn("private path", daemon.describe_mount(reply))
            self.assertIn("refresh the McClaude label", daemon.describe_mount(reply))
            reply, _ = control.dispatch({"action": "status", "logon": "test", "deadline": time.monotonic() + 1})
            self.assertNotIn("warnings", reply)
        self.assertEqual(self.service.native.labels, {read_mapping(self.service.journal).explorer_remote: "McClaude"})

    @unittest.skipUnless(sys.platform == "win32", "Uses the native pywin32 exception class")
    def test_win32_label_journal_error_degrades_committed_mount_and_stop(self):
        import pywintypes

        failure = pywintypes.error(5, "CreateFile", "private fixture path")
        with daemon.ControlServer(self.root, "test") as control:
            control.mount_service = self.service
            with patch.object(explorer_labels, "write_private_json", side_effect=failure):
                reply, _ = control.dispatch({"action": "mount", "logon": "test", "deadline": time.monotonic() + 3})
            self.assertTrue(reply["ok"])
            self.assertEqual(reply["mount"], "mounted")
            self.assertEqual(reply["warnings"][0]["code"], "explorer_label_state_unavailable")
            self.assertNotIn("private fixture", repr(reply))
            self.assertNotIn("warnings", self.service.status(True, reconcile_labels=True))
            with patch.object(self.service.native, "remove_label", side_effect=failure):
                reply, stopping = control.dispatch({"action": "stop", "logon": "test", "deadline": time.monotonic() + 5})
            control.stop_ack.set()
            self.assertTrue(stopping)
            self.assertTrue(reply["ok"])
            self.assertIn("explorer_label_cleanup_pending", {warning["code"] for warning in reply["warnings"]})
            self.assertIsNone(self.service.server)
            self.assertFalse(self.service.native.targets)

    def test_malformed_deep_and_oversized_labels_leave_status_and_shutdown_healthy(self):
        self.service.mount()
        over_count = [{"target": Mapping("Z", 8766, f"mc-{index:032x}").explorer_remote,
                       "logon": "test", "drive": "Z", "retired": 0, "refresh": False}
                      for index in range(explorer_labels.LABEL_JOURNAL_ENTRIES + 1)]
        bad_journals = (b'{"entries":[', b'\xff', b'[' * 20000 + b']' * 20000,
                        b' ' * (explorer_labels.LABEL_JOURNAL_BYTES + 1),
                        json.dumps({"entries": over_count}).encode())
        with daemon.ControlServer(self.root, "test") as control:
            control.mount_service = self.service
            for content in bad_journals:
                with self.subTest(length=len(content)):
                    self.service.label_journal.write_bytes(content)
                    reply, _ = control.dispatch({"action": "status", "logon": "test", "deadline": time.monotonic() + 1})
                    self.assertTrue(reply["ok"])
                    self.assertEqual(reply["mount"], "mounted")
                    self.assertEqual(reply["warnings"][0]["code"], "explorer_label_state_unavailable")
            reply, stopping = control.dispatch({"action": "stop", "logon": "test", "deadline": time.monotonic() + 5})
            control.stop_ack.set()
            self.assertTrue(stopping)
            self.assertTrue(reply["ok"])
            self.assertEqual(reply["mount"], "unmounted")
            self.assertEqual(reply["warnings"][0]["code"], "explorer_label_state_unavailable")
            self.assertIsNone(self.service.server)
            self.assertFalse(self.service.native.targets)

    def test_intent_survives_write_then_restart_and_drive_query_error(self):
        native = self.service.native
        with patch.object(native, "notify_label", side_effect=OSError):
            self.service.mount()
        mapping = read_mapping(self.service.journal)
        self.assertTrue(read_explorer_labels(self.service.label_journal)[mapping.explorer_remote].refresh)
        self.assertIn(mapping.explorer_remote, native.labels)
        self.assertEqual(native.notifications, [])
        self.service._stop_dav()
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))
        recovered = MountService(self.root, "test")
        recovered.native = native
        with patch.object(native, "target", side_effect=DaemonError("mapping_unknown", "fixture")):
            self.assertEqual(recovered.status(True, reconcile_labels=True)["mount"], "unknown")
        self.assertTrue(read_explorer_labels(self.service.label_journal)[mapping.explorer_remote].refresh)
        self.assertNotIn("warnings", recovered.status(True, reconcile_labels=True))
        self.assertEqual(native.notifications, [mapping])
        self.assertFalse(read_explorer_labels(self.service.label_journal)[mapping.explorer_remote].refresh)

    def test_reassignment_between_label_write_and_refresh_is_revalidated(self):
        native = self.service.native
        set_label = native.set_label
        foreign = r"\\other\share"

        def reassign(target):
            set_label(target)
            native.targets["Z"] = foreign

        with patch.object(native, "set_label", side_effect=reassign):
            self.service.mount()
        mapping = read_mapping(self.service.journal)
        self.assertEqual(native.notifications, [])
        self.assertTrue(read_explorer_labels(self.service.label_journal)[mapping.explorer_remote].refresh)
        self.assertEqual(self.service.status(True)["mount"], "drive_conflict")
        native.targets["Z"] = mapping.remote
        self.service.status(True, reconcile_labels=True)
        self.assertEqual(native.notifications, [mapping])

    def test_cleanup_rotates_in_bounded_batches_and_ages_out_automatic_retries(self):
        batch = explorer_labels.LABEL_CLEANUP_BATCH
        labels = [ExplorerLabel(Mapping("Z", 8766, f"mc-{index:032x}").explorer_remote, "test", "Z",
                                retired=int(time.time()))
                  for index in range(batch + 2)]
        labels[-1] = ExplorerLabel(labels[-1].target, "test", "Z",
                                   retired=int(time.time()) - explorer_labels.LABEL_RETRY_AGE - 1)
        write_private_json(self.service.label_journal, {"entries": [asdict(label) for label in labels]})
        native = self.service.native
        with patch.object(native, "remove_label", side_effect=PermissionError) as remove:
            self.service.status(True, reconcile_labels=True)
            self.assertEqual([call.args[0] for call in remove.call_args_list],
                             [label.target for label in labels[:batch]])
        with patch.object(native, "remove_label", wraps=native.remove_label) as remove:
            reply = self.service.status(True, reconcile_labels=True)
            self.assertEqual(remove.call_args_list[0].args[0], labels[batch].target)
            self.assertNotIn(labels[-1].target, [call.args[0] for call in remove.call_args_list])
        self.assertIn("explorer_label_cleanup_expired", {warning["code"] for warning in reply["warnings"]})
        self.assertIn(labels[-1].target, read_explorer_labels(self.service.label_journal))
        self.service.unmount()
        self.assertEqual(read_explorer_labels(self.service.label_journal), {})

    def test_blocked_registry_reconciliation_releases_the_daemon_operation_lane(self):
        self.service.mount()
        self.wait_label_batches()
        native = self.service.native
        mapping = read_mapping(self.service.journal)
        self.assertIn(mapping.explorer_remote, native.labels)
        native.labels.clear()
        native.notifications.clear()
        entered, release = threading.Event(), threading.Event()
        set_label = native.set_label

        def block_registry(target):
            entered.set()
            release.wait(5)
            set_label(target)

        with daemon.ControlServer(self.root, "test") as control, \
                patch.object(native, "set_label", side_effect=block_registry) as write, \
                ThreadPoolExecutor(max_workers=1) as pool:
            control.mount_service = self.service
            status = {"action": "status", "logon": "test", "deadline": time.monotonic() + 3}
            pending = pool.submit(control.dispatch, status)
            try:
                self.assertTrue(entered.wait(2))
                reply, _ = pending.result(1)
                self.assertEqual(reply["warnings"][0]["code"], "explorer_label_work_pending")
                reply, _ = control.dispatch({"action": "unmount", "logon": "test", "deadline": time.monotonic() + 2})
                self.assertTrue(reply["ok"])
                self.assertEqual(reply["mount"], "unmounted")
                self.assertEqual(write.call_count, 1)
                self.assertIsNone(self.service.server)
            finally:
                release.set()
            self.wait_label_batches()
        self.assertEqual(native.notifications, [])
        self.assertEqual(native.labels, {})
        self.assertFalse(self.service.label_journal.exists())

    def seed_retired_labels(self, count, retired, *, port=1):
        entries = read_explorer_labels(self.service.label_journal)
        targets = [Mapping("Y", port, f"mc-{index:032x}").explorer_remote for index in range(count)]
        for target in targets:
            entries[target] = ExplorerLabel(target, "test", "Y", retired=retired)
        write_private_json(self.service.label_journal, {"entries": [asdict(entry) for entry in entries.values()]})
        return targets

    def mount_with_cleanup_backlog(self):
        with patch("mount_service.secrets") as random:
            random.token_hex.return_value = "f" * 32
            mapping = self.service.mount()
        self.wait_label_batches()
        ordinary = self.seed_retired_labels(explorer_labels.LABEL_CLEANUP_BATCH, int(time.time()), port=mapping.port)
        self.assertTrue(all(target < mapping.explorer_remote for target in ordinary))
        return mapping, ordinary

    def check_late_native_write(self, action):
        import winreg

        mapping, _ = self.mount_with_cleanup_backlog()
        if action == "mount":
            with socket.socket() as available:
                available.bind(("127.0.0.1", 0))
                self.saved = replace(self.saved, port=available.getsockname()[1])
        base = r"Software\McClaudeLateWriteTests-" + secrets.token_hex(16)
        entered, release = threading.Event(), threading.Event()
        write_value = winreg.SetValueEx
        native = self.service.native
        replacement = None
        initial_batch = None
        compensated = []

        def pause_first_write(*args):
            if not entered.is_set():
                entered.set()
                self.assertTrue(release.wait(5))
            return write_value(*args)

        def observe_remove(target):
            if target == mapping.explorer_remote:
                compensated.append(initial_batch is not None and not initial_batch.is_set())
            WindowsDrive.remove_label(target)

        with patch.object(explorer_labels, "EXPLORER_MOUNT_POINTS", base):
            try:
                with daemon.ControlServer(self.root, "test") as control, \
                        patch.object(native, "has_label", wraps=WindowsDrive.has_label), \
                        patch.object(native, "set_label", wraps=WindowsDrive.set_label), \
                        patch.object(native, "remove_label", side_effect=observe_remove), \
                        patch.object(winreg, "SetValueEx", side_effect=pause_first_write):
                    control.mount_service = self.service
                    try:
                        control.dispatch({"action": "status", "logon": "test", "deadline": time.monotonic() + 3})
                        self.assertTrue(entered.is_set())
                        initial_batch = self.service.labels._done
                        reply, _ = control.dispatch({"action": action, "logon": "test", "deadline": time.monotonic() + 3})
                        self.assertTrue(reply["ok"])
                        replacement = read_mapping(self.service.journal)
                        self.assertNotEqual(replacement, mapping)
                        self.assertEqual(reply["mount"], "mounted" if replacement else "unmounted")
                    finally:
                        release.set()
                        self.wait_label_batches()
                    self.assertEqual(compensated, [True])
                    self.assertFalse(WindowsDrive.has_label(mapping.explorer_remote))
                    self.assertNotIn(mapping.explorer_remote, read_explorer_labels(self.service.label_journal))
                    if replacement:
                        self.assertEqual(replacement.drive, mapping.drive)
                        self.assertTrue(WindowsDrive.has_label(replacement.explorer_remote))
                        self.assertEqual(native.notifications[-1], replacement)
            finally:
                for owned in (mapping, replacement):
                    if owned:
                        with suppress(FileNotFoundError):
                            winreg.DeleteKey(winreg.HKEY_CURRENT_USER, explorer_mount_point_key(owned.explorer_remote))
                with suppress(FileNotFoundError):
                    winreg.DeleteKey(winreg.HKEY_CURRENT_USER, base)

    @unittest.skipUnless(sys.platform == "win32", "Pauses the disposable HKCU SetValueEx call")
    def test_unmount_compensates_a_late_native_write_ahead_of_a_full_batch(self):
        self.check_late_native_write("unmount")

    @unittest.skipUnless(sys.platform == "win32", "Pauses the disposable HKCU SetValueEx call")
    def test_replacement_compensates_a_late_native_write_ahead_of_a_full_batch(self):
        self.check_late_native_write("mount")

    def test_failed_immediate_removal_stays_urgent_ahead_of_ordinary_cleanup(self):
        mapping, ordinary = self.mount_with_cleanup_backlog()
        native = self.service.native
        native.labels.update(dict.fromkeys(ordinary, "McClaude"))
        target = mapping.explorer_remote
        native.labels.pop(target)
        entered, release = threading.Event(), threading.Event()
        set_label = native.set_label
        remove_label = native.remove_label

        def pause_write(name):
            entered.set()
            self.assertTrue(release.wait(5))
            set_label(name)

        def deny_urgent(name):
            if name == target:
                raise PermissionError
            remove_label(name)

        with patch.object(native, "set_label", side_effect=pause_write), \
                patch.object(native, "remove_label", side_effect=deny_urgent) as remove:
            try:
                self.service.status(True, reconcile_labels=True)
                self.assertTrue(entered.is_set())
                self.service.unmount()
            finally:
                release.set()
                self.wait_label_batches()
            self.assertEqual([call.args[0] for call in remove.call_args_list[:2]], [target, target])
            self.assertTrue(read_explorer_labels(self.service.label_journal)[target].urgent)
            self.assertIn(target, native.labels)
            self.assertTrue(self.service.labels.retry_path.is_file())
        self.service = MountService(self.root, "test")
        self.service.native = native
        with patch.object(native, "remove_label", wraps=remove_label) as recovered:
            self.service.status(True, reconcile_labels=True)
            self.wait_label_batches()
            self.assertEqual(recovered.call_args_list[0].args, (target,))
        self.assertFalse(self.service.labels.retry_path.exists())
        self.assertFalse(native.labels)

    def test_unmount_during_label_read_skips_the_stale_write_and_converges(self):
        self.service.mount()
        self.wait_label_batches()
        native = self.service.native
        mapping = read_mapping(self.service.journal)
        native.labels.pop(mapping.explorer_remote)
        entered, release = threading.Event(), threading.Event()

        def block_read(_target):
            entered.set()
            self.assertTrue(release.wait(5))
            return False

        with daemon.ControlServer(self.root, "test") as control, \
                patch.object(native, "has_label", side_effect=block_read), \
                patch.object(native, "set_label", wraps=native.set_label) as write, \
                ThreadPoolExecutor(max_workers=1) as pool:
            control.mount_service = self.service
            pending = pool.submit(control.dispatch, {"action": "status", "logon": "test", "deadline": time.monotonic() + 3})
            try:
                self.assertTrue(entered.wait(2))
                reply, _ = control.dispatch({"action": "unmount", "logon": "test", "deadline": time.monotonic() + 3})
                self.assertEqual(reply["mount"], "unmounted")
                self.assertFalse(self.service.journal.exists())
            finally:
                release.set()
            pending.result(2)
            self.wait_label_batches()
            write.assert_not_called()
        self.assertFalse(self.service.label_journal.exists())
        self.assertEqual(native.labels, {})

    def test_same_mapping_new_generation_rechecks_before_restoring_its_label(self):
        self.service.mount()
        self.wait_label_batches()
        native = self.service.native
        mapping = read_mapping(self.service.journal)
        native.labels.clear()
        native.notifications.clear()
        entered, release = threading.Event(), threading.Event()
        set_label = native.set_label
        reads = []
        reads_at_write = []

        def pause_first_read(target):
            reads.append(target)
            if len(reads) == 1:
                entered.set()
                self.assertTrue(release.wait(5))
            return False

        def record_write(target):
            reads_at_write.append(len(reads))
            set_label(target)

        with patch.object(native, "has_label", side_effect=pause_first_read), \
                patch.object(native, "set_label", side_effect=record_write), \
                ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(self.service.status, True, reconcile_labels=True)
            try:
                self.assertTrue(entered.wait(2))
                self.assertEqual(self.service.mount(), mapping)
            finally:
                release.set()
            pending.result(2)
            self.wait_label_batches()
        self.assertEqual(reads, [mapping.explorer_remote] * 2)
        self.assertEqual(reads_at_write, [2])
        self.assertEqual(native.notifications, [mapping])
        self.assertEqual(native.labels, {mapping.explorer_remote: "McClaude"})

    def test_expired_cleanup_requests_join_one_bounded_followup(self):
        target = Mapping("Z", 8766, "mc-" + "0" * 32).explorer_remote
        label = ExplorerLabel(target, "test", "Z", retired=int(time.time()) - explorer_labels.LABEL_RETRY_AGE - 1)
        write_private_json(self.service.label_journal, {"entries": [asdict(label)]})
        native = self.service.native
        native.labels[target] = "McClaude"
        entered, release = threading.Event(), threading.Event()
        read_journal = explorer_labels.read_explorer_labels

        def pause_first_read(path):
            if not entered.is_set():
                entered.set()
                self.assertTrue(release.wait(5))
            return read_journal(path)

        labels = self.service.labels
        with patch.object(explorer_labels, "read_explorer_labels", side_effect=pause_first_read), \
                patch.object(labels, "_run", wraps=labels._run) as batch, \
                patch.object(native, "remove_label", wraps=native.remove_label) as remove, \
                ThreadPoolExecutor(max_workers=1) as pool:
            pending = pool.submit(self.service.status, True, reconcile_labels=True)
            try:
                self.assertTrue(entered.wait(2))
                for _ in range(2):
                    result = self.service.label_status({}, retry_expired=True)
                    self.assertEqual(result["warnings"][0]["code"], "explorer_label_work_pending")
            finally:
                release.set()
            pending.result(2)
            self.wait_label_batches()
            self.assertEqual([call.args[3] for call in batch.call_args_list], [False, True])
            remove.assert_called_once_with(target)
        self.assertFalse(self.service.label_journal.exists())
        self.assertEqual(native.labels, {})

    def test_stop_exit_keeps_expired_cleanup_pending_across_restart_and_partial_batches(self):
        batch = explorer_labels.LABEL_CLEANUP_BATCH
        targets = self.seed_retired_labels(batch + 2, int(time.time()) - explorer_labels.LABEL_RETRY_AGE - 1)
        child = """
import sys, threading, time
from pathlib import Path
from unittest.mock import patch
sys.path.insert(0, sys.argv[1])
from test_daemon import FakeDrive
import daemon, explorer_labels
from mount_service import MountService

runtime = Path(sys.argv[2])
service = MountService(runtime, 'test')
service.native = FakeDrive()
entered = threading.Event()
blocked = threading.Event()

def pause_read(path):
    entered.set()
    blocked.wait(8)
    raise AssertionError('The fixture must exit with its active batch blocked.')

def request(action):
    return {'action': action, 'logon': 'test', 'deadline': time.monotonic() + 3}

with daemon.ControlServer(runtime, 'test') as server:
    server.mount_service = service
    with patch.object(explorer_labels, 'read_explorer_labels', side_effect=pause_read):
        server.dispatch(request('status'))
        assert entered.is_set()
        reply, stopping = server.dispatch(request('stop'))
        assert reply['ok'] and stopping
        assert not service.labels._done.is_set()
        server.stop_ack.set()
        assert server.stopped.wait(2)
"""
        result = subprocess.run([sys.executable, "-c", child, str(Path(__file__).parent), str(self.root)],
                                capture_output=True, text=True, timeout=15, **WINDOWLESS)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(self.service.labels.retry_path.is_file())
        self.assertIn("explorer_label_cleanup_pending",
                      {warning["code"] for warning in self.service.labels.stopped_warnings(None)})
        self.service = MountService(self.root, "test")
        native = self.service.native = FakeDrive()
        native.labels.update(dict.fromkeys(targets, "McClaude"))
        self.service.status(True, reconcile_labels=True)
        self.wait_label_batches()
        self.assertEqual(len(native.labels), 2)
        self.assertTrue(self.service.labels.retry_path.is_file())
        denied = next(iter(native.labels))
        remove_label = native.remove_label

        def fail_one(target):
            if target == denied:
                raise PermissionError
            remove_label(target)

        with patch.object(native, "remove_label", side_effect=fail_one):
            self.service.status(True, reconcile_labels=True)
            self.wait_label_batches()
        self.assertEqual(native.labels, {denied: "McClaude"})
        self.assertTrue(self.service.labels.retry_path.is_file())
        self.service.status(True, reconcile_labels=True)
        self.wait_label_batches()
        self.assertFalse(native.labels)
        self.assertFalse(self.service.labels.retry_path.exists())

    @unittest.skipUnless(sys.platform == "win32", "Windows-only stopped cleanup")
    def test_stopped_status_reports_pending_label_work_without_writing_registry(self):
        self.service.mount()
        with patch.object(self.service.native, "remove_label", side_effect=PermissionError):
            self.service.unmount()
        with patch.object(daemon, "DAEMON_RUNTIME", self.root), patch.object(daemon, "windows_logon", return_value="test"), \
                patch.object(WindowsDrive, "remove_label") as remove, patch.object(WindowsDrive, "set_label") as write:
            reply = daemon._stopped_status()
            self.assertEqual(reply["mount"], "unmounted")
            self.assertEqual(reply["warnings"][0]["code"], "explorer_label_cleanup_pending")
            self.assertTrue(MountService(self.root, "test").has_mapping_state())
            remove.assert_not_called()
            write.assert_not_called()
            self.service.label_journal.unlink()
            self.assertTrue(MountService(self.root, "test").has_mapping_state())
            reply = daemon._stopped_status()
            self.assertEqual(reply["warnings"][0]["code"], "explorer_label_cleanup_pending")

    @unittest.skipIf(sys.platform == "win32", "Copied Windows label journal on a non-Windows host")
    def test_copied_label_only_journal_does_not_start_a_daemon(self):
        entry = ExplorerLabel(Mapping("Z", 8766, "mc-" + "0" * 32).explorer_remote, "1234", "Z")
        write_private_json(self.service.label_journal, {"entries": [asdict(entry)]})
        write_private_json(self.service.labels.retry_path, {"request": "0" * 32})
        with patch.object(daemon, "DAEMON_RUNTIME", self.root), patch.object(daemon, "_daemon_running", return_value=False), \
                patch.object(daemon, "_start_locked") as start:
            reply = daemon.daemon_stop()
        self.assertEqual(reply["mount"], "unsupported")
        self.assertNotIn("warnings", reply)
        start.assert_not_called()

    def test_replacement_and_recovery_remove_only_recorded_stale_labels(self):
        self.service.mount()
        original = read_mapping(self.service.journal)
        unrelated = {original.remote.rsplit("\\", 1)[0]: "McClaude", r"\\other\share": "Another Label",
                     f"\\\\127.0.0.1@{original.port}\\mc-{'a' * 32}": "Another Label"}
        native = self.service.native
        native.labels.update(unrelated)
        self.saved = MountConfig("Y", self.port, self.saved.url, self.saved.token)
        with patch.object(native, "remove_label", side_effect=PermissionError):
            self.service.mount()
        replacement = read_mapping(self.service.journal)
        self.assertEqual(self.service.status(True)["warnings"][0]["code"], "explorer_label_cleanup_pending")
        self.assertEqual(native.labels, {**unrelated, original.explorer_remote: "McClaude",
                                         replacement.explorer_remote: "McClaude"})
        self.service._stop_dav()
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))
        restarted = MountService(self.root, "test")
        restarted.native = native
        self.assertEqual(restarted.status(True, reconcile_labels=True)["mount"], "orphaned")
        self.assertEqual(native.labels, {**unrelated, replacement.explorer_remote: "McClaude"})
        restarted.unmount()
        self.assertFalse(restarted.has_mapping_state())
        self.assertEqual(native.labels, unrelated)

    def test_invalid_label_journal_never_deletes_unowned_targets(self):
        self.service.mount()
        mapping = read_mapping(self.service.journal)
        unexpected = r"\\other\share"
        self.service.native.labels[unexpected] = "Unrelated"
        write_private_json(self.service.label_journal, {"targets": [mapping.explorer_remote, unexpected]})
        self.service.unmount()
        self.assertEqual(self.service.status(True)["warnings"][0]["code"], "explorer_label_state_unavailable")
        self.assertEqual(self.service.native.labels, {mapping.explorer_remote: "McClaude", unexpected: "Unrelated"})

    def test_legacy_journal_adopts_only_the_verified_current_label(self):
        self.service.mount()
        mapping = read_mapping(self.service.journal)
        unknown = Mapping("Z", mapping.port, "mc-" + "0" * 32).explorer_remote
        native = self.service.native
        native.labels[unknown] = "McClaude"
        write_private_json(self.service.label_journal, {"targets": [mapping.explorer_remote, unknown]})
        self.service.status(True, reconcile_labels=True)
        entries = read_explorer_labels(self.service.label_journal)
        self.assertEqual(entries[mapping.explorer_remote].logon, "test")
        self.assertEqual(entries[mapping.explorer_remote].drive, mapping.drive)
        self.assertFalse(entries[unknown].logon)
        self.service.unmount()
        self.assertEqual(native.labels, {unknown: "McClaude"})

    def test_foreign_logon_label_survives_until_owning_logon_ends(self):
        self.service.mount()
        mapping = read_mapping(self.service.journal)
        self.service._stop_dav()
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))
        original_native = self.service.native
        successor = MountService(self.root, "later-logon")
        successor.native = native = FakeDrive()
        native.labels = original_native.labels
        native.logons.add("later-logon")
        status = successor.status(True, reconcile_labels=True)
        self.assertEqual(status["mount"], "unmounted")
        self.assertIn("explorer_label_ownership_unknown", {warning["code"] for warning in status["warnings"]})
        self.assertEqual(native.labels, {mapping.explorer_remote: "McClaude"})
        self.assertEqual(original_native.target(mapping.drive), mapping.remote)
        self.assertEqual(read_mapping(self.service.journal), mapping)
        with patch.object(native, "active_logons", side_effect=PermissionError):
            successor.status(True, reconcile_labels=True)
        self.assertIn(mapping.explorer_remote, native.labels)
        native.logons.remove("test")
        original_native.targets.clear()
        self.assertNotIn("warnings", successor.status(True, reconcile_labels=True))
        self.assertEqual(native.labels, {})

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
        with patch.object(self.service.labels, "reconcile") as labels:
            self.assertEqual(self.service.status(True, reconcile_labels=True)["mount"], "unsupported")
            self.service.unmount()
            labels.assert_not_called()
        with self.assertRaises(DaemonError) as error:
            self.service.mount()
        self.assertEqual(error.exception.code, "unsupported_platform")
        self.assertIn("only on Windows", str(error.exception))

    def test_daemon_exit_has_a_bounded_webdav_drain(self):
        with daemon.ControlServer(self.root, "test") as control:
            control.mount_service = self.service
            release = threading.Event()
            self.service.server = Mock()
            self.service.server.stop.side_effect = release.wait
            self.addCleanup(release.set)
            try:
                with patch.object(daemon, "DAV_SHUTDOWN_GRACE", 0.1):
                    start = time.monotonic()
                    reply, _ = control.dispatch({"action": "unmount", "logon": "test", "deadline": start + 2})
                    self.assertEqual(reply["mount"], "draining")
                    self.assertLess(time.monotonic() - start, 1)
                    reply, _ = control.dispatch({"action": "status", "logon": "test", "deadline": start + 2})
                    self.assertEqual(reply["mount"], "draining")
                    reply, _ = control.dispatch({"action": "mount", "logon": "test", "deadline": start + 2})
                    self.assertEqual(reply["code"], "webdav_draining")
                    reply, stopping = control.dispatch({"action": "stop", "logon": "test", "deadline": start + 2})
                    self.assertTrue(stopping)
                    self.assertEqual(reply["webdav"], "interrupted")
                    control.stop_ack.set()
                    self.assertTrue(control.stopped.wait(1))
            finally:
                release.set()

    def test_late_replacement_failures_preserve_previous_mapping_and_journal(self):
        self.service.mount()
        original = read_mapping(self.service.journal)
        native = self.service.native
        real_mount = native.mount
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            other_port = available.getsockname()[1]
        for drive, port in (("Y", self.port), ("Z", other_port)):
            self.saved = MountConfig(drive, port, self.saved.url, self.saved.token)

            def mount(mapping):
                if mapping != original:
                    raise DaemonError("mount_failed", "Fixture mapping failure")
                real_mount(mapping)

            with self.subTest(drive=drive), patch.object(native, "mount", side_effect=mount):
                with self.assertRaises(DaemonError) as error:
                    self.service.mount()
                self.assertEqual(error.exception.code, "mount_failed")
                self.assertEqual(native.target("Z"), original.remote)
                self.assertEqual(read_mapping(self.service.journal), original)
                self.assertFalse(self.service.pending.exists())

    def test_dav_lock_refresh_survives_failed_same_port_replacement(self):
        relay = self.enterContext(ThreadingHTTPServer(("127.0.0.1", 0), fixture_handler(self.saved.token)))
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        self.addCleanup(relay.shutdown)
        self.saved = MountConfig("Z", self.port, f"http://127.0.0.1:{relay.server_port}", self.saved.token)
        self.service.mount()
        original = read_mapping(self.service.journal)
        original_path = f"/{original.share}/Fixture/example.txt"

        def dav(method, path, body=None, headers=None):
            connection = HTTPConnection("127.0.0.1", self.port, timeout=5)
            try:
                connection.request(method, path, body=body, headers=headers or {})
                response = connection.getresponse()
                response.read()
                return response.status, response.getheader("Lock-Token")
            finally:
                connection.close()

        body = (b'<D:lockinfo xmlns:D="DAV:"><D:lockscope><D:exclusive/></D:lockscope>'
                b'<D:locktype><D:write/></D:locktype><D:owner>test</D:owner></D:lockinfo>')
        status, lock = dav("LOCK", original_path, body, {"Content-Type": "application/xml", "Timeout": "Second-60"})
        self.assertEqual(status, 200)
        self.assertIsNotNone(lock)
        refresh = {"If": f"({lock})", "Timeout": "Second-60"}
        self.assertEqual(dav("LOCK", original_path, headers=refresh)[0], 200)

        candidates = []
        started = threading.Event()
        release = threading.Event()

        def fail_mount(mapping):
            candidates.append(mapping)
            started.set()
            release.wait(10)
            raise DaemonError("mount_failed", "Fixture mapping failure")

        self.saved = MountConfig("Y", self.port, self.saved.url, self.saved.token)
        try:
            with patch.object(self.service.native, "mount", side_effect=fail_mount), \
                    ThreadPoolExecutor(max_workers=1) as pool:
                result = pool.submit(self.service.mount)
                try:
                    self.assertTrue(started.wait(5))
                    candidate_path = f"/{candidates[0].share}/Fixture/example.txt"
                    self.assertEqual(dav("PROPFIND", candidate_path, headers={"Depth": "0"})[0], 207)
                    self.assertEqual(dav("LOCK", original_path, headers=refresh)[0], 200)
                finally:
                    release.set()
                with self.assertRaises(DaemonError) as failure:
                    result.result(timeout=5)
                self.assertEqual(failure.exception.code, "mount_failed")
            self.assertEqual(dav("LOCK", original_path, headers=refresh)[0], 200)
        finally:
            with suppress(OSError):
                dav("UNLOCK", original_path, headers={"Lock-Token": lock})

    def test_failed_journal_commit_restores_original_mount(self):
        self.service.mount()
        original = read_mapping(self.service.journal)
        self.saved = MountConfig("Y", self.port, self.saved.url, self.saved.token)

        def persist(path, value):
            if path == self.service.journal:
                raise OSError("fixture commit failure")
            write_private_json(path, value)

        with patch("mount_service.write_private_json", side_effect=persist):
            with self.assertRaises(OSError):
                self.service.mount()
        self.assertEqual(read_mapping(self.service.journal), original)
        self.assertEqual(self.service.native.target("Z"), original.remote)
        self.assertFalse(self.service.native.target("Y"))
        self.assertFalse(self.service.pending.exists())

    def test_unmount_cleans_both_intents_after_interrupted_replacement(self):
        self.service.mount()
        original = read_mapping(self.service.journal)
        candidate = Mapping("Y", original.port, "mc-" + secrets.token_hex(16))
        write_private_json(self.service.pending, asdict(candidate))
        self.service.native.mount(candidate)
        self.assertEqual(self.service.status(True)["mount"], "recovery_required")
        self.service.unmount()
        self.assertEqual(self.service.native.targets, {})
        self.assertEqual(self.service.native.labels, {})
        self.assertFalse(self.service.has_mapping_state())

    def test_native_operation_timeout_reports_pending_and_leaves_control_responsive(self):
        release = threading.Event()
        entered = threading.Event()
        self.service.mount()
        original = self.service.native.unmount

        def slow_unmount(mapping):
            entered.set()
            release.wait(5)
            original(mapping)

        with daemon.ControlServer(self.root, "test") as control, \
                patch.object(self.service.native, "unmount", side_effect=slow_unmount):
            control.mount_service = self.service
            try:
                deadline = time.monotonic() + 0.4
                with self.assertRaises(DaemonError) as outcome:
                    control.dispatch({"action": "unmount", "logon": "test", "deadline": deadline})
                self.assertTrue(entered.is_set())
                self.assertEqual(outcome.exception.code, "operation_pending")
                reply, _ = control.dispatch({"action": "status", "logon": "test", "deadline": deadline + 1})
                self.assertEqual(reply["operation"], "unmount")
            finally:
                release.set()
                self.assertTrue(control.operation.acquire(timeout=2))
                control.operation.release()

    def test_unreachable_relay_keeps_previous_server_and_reports_degraded_state(self):
        self.service.mount()
        original = read_mapping(self.service.journal)
        with patch.object(RelayCheck, "run", lambda check: check.done.set()):
            with self.assertRaises(DaemonError) as error:
                self.service.mount()
        self.assertEqual(error.exception.code, "relay_unavailable")
        self.assertEqual(error.exception.state["mount"], "mounted")
        self.assertEqual(error.exception.state["relay"], "unavailable")
        self.assertEqual(self.service.native.target("Z"), original.remote)


class ExplorerLabelKeyTests(unittest.TestCase):
    def test_encodes_the_full_installed_style_unc(self):
        mapping = Mapping("M", 8766, "mc-47a754173492493b1158b874f6471bc5")
        self.assertEqual(explorer_mount_point_key(mapping.remote + "\\"),
                         EXPLORER_MOUNT_POINTS + r"\##127.0.0.1@8766#DavWWWRoot#mc-47a754173492493b1158b874f6471bc5")
        self.assertTrue(mapping.matches(mapping.explorer_remote))
        self.assertEqual(explorer_mount_point_key(mapping.explorer_remote),
                         EXPLORER_MOUNT_POINTS + r"\##127.0.0.1@8766#mc-47a754173492493b1158b874f6471bc5")

    @unittest.skipIf(sys.platform == "win32", "Registry functions are no-ops outside Windows")
    def test_registry_operations_no_op_on_non_windows(self):
        WindowsDrive.set_label(r"\\example\share")
        self.assertFalse(WindowsDrive.has_label(r"\\example\share"))
        WindowsDrive.remove_label(r"\\example\share")


@unittest.skipUnless(sys.platform == "win32", "Native Windows API mocks")
class WindowsMappingSafetyTests(unittest.TestCase):
    def setUp(self):
        self.mapping = Mapping("Z", 8766, "mc-" + secrets.token_hex(16))

    def test_label_uses_exact_hkcu_key_and_refreshes_only_the_drive(self):
        import winreg
        from win32com.shell import shell, shellcon

        path = explorer_mount_point_key(self.mapping.explorer_remote)
        native = WindowsDrive()
        item = [b"disposable-shell-item"]
        with patch.object(winreg, "CreateKeyEx") as create, \
                patch.object(winreg, "QueryValueEx", side_effect=[FileNotFoundError, ("McClaude", winreg.REG_SZ)]), \
                patch.object(winreg, "SetValueEx") as write, patch.object(shell, "SHChangeNotify") as notify, \
                patch.object(shell, "SHILCreateFromPath", return_value=(item, 0)), \
                patch.object(native, "target", side_effect=[self.mapping.remote, r"\\other\share",
                                                            self.mapping.remote, self.mapping.remote]):
            native.set_label(self.mapping.explorer_remote)
            native.set_label(self.mapping.explorer_remote)
            create.assert_called_with(winreg.HKEY_CURRENT_USER, path, access=winreg.KEY_QUERY_VALUE | winreg.KEY_SET_VALUE)
            write.assert_called_once_with(create.return_value.__enter__.return_value, "_LabelFromReg", 0,
                                          winreg.REG_SZ, "McClaude")
            self.assertFalse(native.notify_label(self.mapping))
            self.assertTrue(native.notify_label(self.mapping))
            notify.assert_called_once_with(shellcon.SHCNE_UPDATEITEM, shellcon.SHCNF_IDLIST | shellcon.SHCNF_FLUSHNOWAIT,
                                           item, None)

    def test_same_letter_reassignment_after_validation_only_receives_a_repaint(self):
        import winreg
        from win32com.shell import shell, shellcon

        original = self.mapping
        replacement = Mapping(original.drive, original.port + 1, "mc-" + secrets.token_hex(16))
        current = original.remote
        drive_item = [b"the-same-root-pidl-for-both-shares"]
        native = WindowsDrive()

        def repaint(*_args):
            nonlocal current
            current = replacement.remote

        with patch.object(native, "target", side_effect=lambda _drive: current) as target, \
                patch.object(shell, "SHILCreateFromPath", return_value=(drive_item, 0)), \
                patch.object(shell, "SHChangeNotify", side_effect=repaint) as notify, \
                patch.object(winreg, "SetValueEx") as write, patch.object(winreg, "DeleteValue") as remove:
            self.assertTrue(native.notify_label(original))
            self.assertEqual(current, replacement.remote)
            self.assertFalse(native.notify_label(original))
            self.assertEqual(target.call_count, 3)
            notify.assert_called_once_with(shellcon.SHCNE_UPDATEITEM, shellcon.SHCNF_IDLIST | shellcon.SHCNF_FLUSHNOWAIT,
                                           drive_item, None)
            write.assert_not_called()
            remove.assert_not_called()

    def test_cleanup_removes_only_the_owned_label_and_preserves_other_registry_data(self):
        import winreg

        base = r"Software\McClaudeLabelTests-" + secrets.token_hex(16)
        target = self.mapping.explorer_remote
        with patch.object(explorer_labels, "EXPLORER_MOUNT_POINTS", base):
            leaf = explorer_mount_point_key(target)
            child = leaf + r"\FixtureChild"
            try:
                with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, leaf) as key:
                    winreg.SetValueEx(key, "Unrelated", 0, winreg.REG_SZ, "fixture")
                with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, child) as key:
                    winreg.SetValueEx(key, "Child", 0, winreg.REG_SZ, "fixture")
                WindowsDrive.set_label(target)
                WindowsDrive.remove_label(target)
                self.assertFalse(WindowsDrive.has_label(target))
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, leaf, access=winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
                    self.assertEqual(winreg.QueryValueEx(key, "Unrelated")[0], "fixture")
                    winreg.SetValueEx(key, "_LabelFromReg", 0, winreg.REG_SZ, "My Name")
                WindowsDrive.remove_label(target)
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, leaf) as key:
                    self.assertEqual(winreg.QueryValueEx(key, "_LabelFromReg"), ("My Name", winreg.REG_SZ))
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, child) as key:
                    self.assertEqual(winreg.QueryValueEx(key, "Child")[0], "fixture")
            finally:
                for path in (child, leaf, base):
                    with suppress(FileNotFoundError):
                        winreg.DeleteKey(winreg.HKEY_CURRENT_USER, path)

    def test_detects_replacement_before_calling_native_cancel(self):
        import win32wnet

        with patch.object(WindowsDrive, "target", return_value=r"\\other\share"), \
                patch.object(win32wnet, "WNetCancelConnection2") as cancel:
            with self.assertRaises(DaemonError) as error:
                WindowsDrive.unmount(self.mapping)
            self.assertEqual(error.exception.code, "drive_conflict")
            cancel.assert_not_called()

    def test_webclient_disabled_and_open_files_return_sanitized_errors(self):
        import pywintypes
        import win32serviceutil
        import win32wnet

        hidden = secrets.token_hex(24)
        with patch.object(win32serviceutil, "QueryServiceStatus", return_value=(0, 1)), \
                patch.object(win32serviceutil, "StartService", side_effect=pywintypes.error(1058, "", hidden)), \
                patch.object(win32wnet, "WNetAddConnection2", side_effect=pywintypes.error(1203, "", hidden)):
            with self.assertRaises(DaemonError) as error:
                WindowsDrive.mount(self.mapping)
            self.assertEqual(error.exception.code, "mount_failed")
            self.assertNotIn(hidden, str(error.exception))
        with patch.object(WindowsDrive, "target", return_value=self.mapping.remote), \
                patch.object(win32wnet, "WNetCancelConnection2", side_effect=pywintypes.error(2401, "", hidden)) as cancel:
            with self.assertRaises(DaemonError) as error:
                WindowsDrive.unmount(self.mapping)
            self.assertEqual(error.exception.code, "unmount_failed")
            self.assertNotIn(hidden, str(error.exception))
            cancel.assert_called_once_with("Z:", 0, False)
