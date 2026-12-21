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
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, suppress
from dataclasses import asdict
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import Mock, patch

from client_test_env import CLIENT

import config
import daemon
from config import private_directory, write_private_json
from mount_service import (
    EXPLORER_MOUNT_POINTS, FRIENDLY_MAPPING_VERSION, LEGACY_MAPPING_VERSION,
    DaemonError, LabelOutcome, Mapping, MountConfig, MountService, RelayCheck, WindowsDrive,
    explorer_mount_point_key, read_mapping, wait_dav_drains,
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

    @unittest.skipUnless(sys.platform in ("linux", "darwin"), "POSIX mount backend")
    def test_posix_status_and_idle_unmount_do_not_start_rclone(self):
        state = self.cli("daemon", "start")
        self.assertEqual(state["drive"], str(Path.home() / "McClaude"))
        self.assertEqual(state["mount"], "unmounted")
        self.assertEqual(self.cli("unmount")["mount"], "unmounted")

    @unittest.skipIf(sys.platform in daemon.MOUNT_PLATFORMS, "Supported mount backend")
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

    def target(self, drive):
        return self.targets.get(drive, "")

    def mount(self, mapping):
        self.targets[mapping.drive] = mapping.remote

    def unmount(self, mapping):
        self.cancelled.append(mapping.drive)
        self.targets.pop(mapping.drive)

    def set_label(self, mapping):
        if not mapping.matches(self.target(mapping.drive)):
            return LabelOutcome.SKIPPED
        value = self.labels.get(mapping.explorer_remote, "")
        if value:
            return LabelOutcome.ALREADY_FRIENDLY if value == "McClaude" else LabelOutcome.CUSTOM_PRESERVED
        self.labels[mapping.explorer_remote] = "McClaude"
        return LabelOutcome.APPLIED

    def notify_label(self, mapping):
        if not mapping.matches(self.target(mapping.drive)):
            return False
        self.notifications.append(mapping)
        return True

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

    def request(self, action, *, logon="test"):
        with daemon.ControlServer(self.root, "test") as control:
            control.mount_service = self.service
            reply, stopping = control.dispatch({"action": action, "logon": logon, "deadline": time.monotonic() + 5})
            if stopping:
                control.stop_ack.set()
                self.assertTrue(control.stopped.wait(1))
            return reply

    def legacy_mapping(self):
        state = {"drive": self.saved.drive, "port": self.port, "share": "mc-" + secrets.token_hex(16)}
        write_private_json(self.service.journal, state)
        mapping = read_mapping(self.service.journal)
        self.service.native.mount(mapping)
        return mapping

    def dav(self, mapping, method, path, *, headers=None, body=None):
        connection = HTTPConnection("127.0.0.1", mapping.port, timeout=5)
        try:
            connection.request(method, path, body=body, headers=headers or {})
            reply = connection.getresponse()
            return reply.status, reply.read()
        finally:
            connection.close()

    def assert_dav_root(self, mapping):
        status, body = self.dav(mapping, "PROPFIND", mapping.dav_path, headers={"Depth": "0"})
        self.assertEqual(status, 207)
        self.assertEqual(ET.fromstring(body).findtext(".//{DAV:}href"), mapping.dav_path + "/")
        self.assertNotIn(self.saved.token.encode(), body)

    def test_migration_serves_legacy_then_commits_a_fresh_friendly_leaf(self):
        legacy = self.legacy_mapping()
        native = self.service.native
        old_unmount = native.unmount
        self.assertEqual(self.service.status(True)["mount"], "orphaned")

        def verify_legacy_before_unmap(mapping):
            self.assertEqual(mapping, legacy)
            self.assert_dav_root(legacy)
            self.assertEqual(read_mapping(self.service.journal), legacy)
            old_unmount(mapping)

        with patch.object(native, "unmount", side_effect=verify_legacy_before_unmap):
            reply = self.request("mount")
        self.assertEqual(reply["mount"], "mounted")
        self.assertEqual(reply["mapping_version"], FRIENDLY_MAPPING_VERSION)
        upgraded = read_mapping(self.service.journal)
        self.assertNotEqual(upgraded.share, legacy.share)
        self.assertEqual(native.target("Z"), upgraded.remote)
        self.assertEqual(native.labels[upgraded.explorer_remote], "McClaude")
        self.assertFalse(self.service.pending.exists())
        self.assert_dav_root(upgraded)
        for path in (legacy.dav_path, legacy.dav_path + "/McClaude", upgraded.dav_path.rsplit("/", 1)[0]):
            self.assertEqual(self.dav(upgraded, "PROPFIND", path, headers={"Depth": "0"})[0], 404)
        self.assertEqual(self.service.mount(), upgraded)

    def test_failed_migration_restores_the_original_legacy_unc_and_unversioned_journal(self):
        legacy = self.legacy_mapping()
        journal = self.service.journal.read_bytes()
        native = self.service.native
        real_mount = native.mount
        candidates = []

        def fail_friendly(mapping):
            if mapping.version == FRIENDLY_MAPPING_VERSION:
                candidates.append(mapping)
                self.assert_dav_root(legacy)
                self.assert_dav_root(mapping)
                raise DaemonError("mount_failed", "Fixture mapping failure")
            real_mount(mapping)

        with patch.object(native, "mount", side_effect=fail_friendly):
            with self.assertRaises(DaemonError) as error:
                self.service.mount()
        self.assertEqual(error.exception.code, "mount_failed")
        self.assertEqual(native.target("Z"), legacy.remote)
        self.assertEqual(self.service.journal.read_bytes(), journal)
        self.assertFalse(self.service.pending.exists())
        self.assertEqual(self.service.status(True)["mount"], "mounted")
        self.assert_dav_root(legacy)
        self.assertEqual(self.dav(legacy, "PROPFIND", candidates[0].dav_path, headers={"Depth": "0"})[0], 404)

    def test_relay_failure_keeps_the_recovered_legacy_route_available(self):
        legacy = self.legacy_mapping()
        with patch.object(RelayCheck, "run", lambda check: check.done.set()):
            with self.assertRaises(DaemonError) as error:
                self.service.mount()
        self.assertEqual(error.exception.code, "relay_unavailable")
        self.assertEqual(self.service.status(True)["mapping_version"], LEGACY_MAPPING_VERSION)
        self.assertEqual(self.service.native.target(legacy.drive), legacy.remote)
        self.assert_dav_root(legacy)

    def test_friendly_mapping_does_not_claim_its_opaque_parent(self):
        mapping = self.service.mount()
        bare_parent = Mapping(mapping.drive, mapping.port, mapping.share).remote
        self.service.native.targets[mapping.drive] = bare_parent
        self.assertEqual(self.service.status(True)["mount"], "drive_conflict")
        with self.assertRaises(DaemonError) as error:
            self.service.mount()
        self.assertEqual(error.exception.code, "drive_conflict")
        self.service.unmount()
        self.assertEqual(self.service.native.target(mapping.drive), bare_parent)
        self.assertEqual(self.service.native.cancelled, [])

    def test_port_replacement_serves_the_new_leaf_and_retires_the_old_listener(self):
        original = self.service.mount()
        old_server = self.service.server
        with socket.socket() as available:
            available.bind(("127.0.0.1", 0))
            new_port = available.getsockname()[1]
        self.saved = MountConfig("Z", new_port, self.saved.url, self.saved.token)
        replacement = self.service.mount()
        self.assertNotEqual(replacement.share, original.share)
        self.assertEqual(self.service.native.target("Z"), replacement.remote)
        self.assertIsNot(self.service.server, old_server)
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))
        self.assert_dav_root(replacement)
        self.assertEqual(self.dav(replacement, "PROPFIND", original.dav_path, headers={"Depth": "0"})[0], 404)

    def test_mount_is_idempotent_and_remount_recovers_lost_mapping(self):
        self.assertEqual(self.request("mount")["mount"], "mounted")
        journal = read_mapping(self.service.journal)
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude"})
        self.request("mount")
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.service.native.targets.clear()
        self.assertEqual(self.service.status(True)["mount"], "mapping_lost")
        self.request("mount")
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude"})
        self.assertEqual(self.request("unmount")["mount"], "unmounted")
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude"})
        self.assertEqual(self.request("mount")["mount"], "mounted")
        new = read_mapping(self.service.journal)
        self.assertNotEqual(new.share, journal.share)
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude",
                                                      new.explorer_remote: "McClaude"})

    def test_crash_recovery_adopts_only_matching_journal_and_windows_session(self):
        self.request("mount")
        journal = read_mapping(self.service.journal)
        write_private_json(self.service.pending, asdict(journal))  # Crash after committing the candidate.
        self.service._stop_dav()  # A crash can leave the Windows mapping in place.
        self.assertTrue(wait_dav_drains(tuple(self.service.drains), time.monotonic() + 5))
        self.assertEqual(self.service.status(True)["mount"], "orphaned")
        self.service.native.labels.clear()
        self.assertEqual(self.request("status", logon="other")["mount"], "other_session")
        self.assertEqual(self.service.native.labels, {})
        recovered = MountService(self.root, "test")
        recovered.native = self.service.native
        self.service = recovered
        self.assertEqual(self.request("mount")["mount"], "mounted")
        self.assertEqual(read_mapping(self.service.journal), journal)
        self.assertFalse(self.service.pending.exists())
        self.assertEqual(self.service.native.labels, {journal.explorer_remote: "McClaude"})
        self.assert_dav_root(journal)

    def test_running_status_reconciles_only_the_current_windows_target(self):
        self.request("mount")
        mapping = read_mapping(self.service.journal)
        alias = mapping.explorer_remote
        self.service.native.targets[mapping.drive] = alias.upper() + "\\"
        self.service.native.labels.clear()
        self.assertEqual(self.request("status")["mount"], "mounted")
        self.assertEqual(self.service.native.labels, {alias: "McClaude"})

    def test_label_failure_preserves_healthy_mount_and_status_retries(self):
        with daemon.ControlServer(self.root, "test") as control:
            control.mount_service = self.service
            hidden = f"private path {self.saved.token} {control.key.hex()}"
            for operation in ("set_label", "notify_label"):
                with self.subTest(operation=operation), \
                        patch.object(self.service.native, operation, side_effect=PermissionError(hidden)):
                    reply, _ = control.dispatch({"action": "mount", "logon": "test", "deadline": time.monotonic() + 3})
                    self.assertTrue(reply["ok"])
                    self.assertEqual(reply["mount"], "mounted")
                    self.assertEqual(reply["warnings"][0]["code"], "explorer_label_unavailable")
                    for private in ("private path", self.saved.token, control.key.hex()):
                        self.assertNotIn(private, json.dumps(reply) + daemon.describe_mount(reply))
                    self.assertIn("refresh the McClaude label", daemon.describe_mount(reply))
            retrying, release_retry = threading.Event(), threading.Event()
            set_label = self.service.native.set_label

            def paused_retry(mapping):
                retrying.set()
                release_retry.wait(5)
                return set_label(mapping)

            with patch.object(self.service.native, "set_label", side_effect=paused_retry) as retry:
                try:
                    for _ in range(2):
                        reply, _ = control.dispatch({"action": "status", "logon": "test",
                                                     "deadline": time.monotonic() + 2})
                        self.assertTrue(retrying.is_set())
                        self.assertEqual(reply["warnings"][0]["code"], "explorer_label_unavailable")
                    retry.assert_called_once()
                finally:
                    release_retry.set()
                    self.assertTrue(self.service._label_done.wait(2))
            reply, _ = control.dispatch({"action": "status", "logon": "test", "deadline": time.monotonic() + 2})
            self.assertNotIn("warnings", reply)
        self.assertEqual(self.service.native.labels, {read_mapping(self.service.journal).explorer_remote: "McClaude"})

    @unittest.skipUnless(sys.platform == "win32", "Stages drive loss during the native label setter")
    def test_drive_loss_after_status_keeps_prior_label_failure_until_a_verified_success(self):
        import winreg

        mapping = self.service.mount()
        native = WindowsDrive()
        fake_drive = self.service.native
        base = r"Software\McClaudeStagedLabelTests-" + secrets.token_hex(16)
        with patch("mount_service.EXPLORER_MOUNT_POINTS", base), \
                patch.object(fake_drive, "set_label", wraps=native.set_label), \
                patch.object(native, "target", return_value=mapping.remote) as live:
            exact = explorer_mount_point_key(mapping.explorer_remote)
            try:
                with patch.object(winreg, "CreateKeyEx", side_effect=PermissionError("private fixture")):
                    failed = self.request("status")
                self.assertEqual(failed["mount"], "mounted")
                self.assertEqual(failed["warnings"][0]["code"], "explorer_label_unavailable")

                # Status sees the fixture's mapped drive. The real setter then sees drive loss.
                live.return_value = ""
                with patch.object(winreg, "CreateKeyEx", wraps=winreg.CreateKeyEx) as create:
                    skipped = self.request("status")
                self.assertEqual(skipped["mount"], "mounted")
                self.assertEqual(skipped["warnings"], failed["warnings"])
                self.assertNotIn("explorer_label", skipped)
                create.assert_not_called()
                self.assertFalse(fake_drive.notifications)

                live.return_value = mapping.remote
                recovered = self.request("status")
                self.assertEqual(recovered["mount"], "mounted")
                self.assertNotIn("warnings", recovered)
                self.assertEqual(fake_drive.notifications, [mapping])
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, exact) as key:
                    self.assertEqual(winreg.QueryValueEx(key, "_LabelFromReg"), ("McClaude", winreg.REG_SZ))
            finally:
                for path in (exact, base):
                    with suppress(FileNotFoundError):
                        winreg.DeleteKey(winreg.HKEY_CURRENT_USER, path)

    def test_initial_skip_reports_pending_and_allows_the_next_probe_to_retry(self):
        self.service.mount()
        with patch.object(self.service.native, "set_label", return_value=LabelOutcome.SKIPPED):
            skipped = self.request("status")
        self.assertEqual(skipped["mount"], "mounted")
        self.assertEqual(skipped["warnings"][0]["code"], "explorer_label_pending")
        self.assertNotIn("explorer_label", skipped)
        self.assertNotIn("warnings", self.request("status"))

    def test_replacement_and_stop_leave_previous_labels_in_place(self):
        self.request("mount")
        original = read_mapping(self.service.journal)
        native = self.service.native
        native.labels[original.explorer_remote] = "My files"
        with patch.object(native, "set_label", side_effect=PermissionError):
            self.assertEqual(self.request("mount")["warnings"][0]["code"], "explorer_label_unavailable")
        with patch.object(native, "notify_label") as repaint:
            custom = self.request("mount")
            repaint.assert_not_called()
        self.assertEqual(custom["mount"], "mounted")
        self.assertEqual(custom["explorer_label"], "custom_preserved")
        self.assertIn("Explorer custom label respected", daemon.describe_mount(custom))
        self.assertNotIn("warnings", custom)
        self.assertEqual(native.labels, {original.explorer_remote: "My files"})

        self.saved = MountConfig("Y", self.port, self.saved.url, self.saved.token)
        mounted = self.request("mount")
        self.assertEqual(mounted["mount"], "mounted")
        self.assertNotIn("explorer_label", mounted)
        replacement = read_mapping(self.service.journal)
        self.assertNotEqual(replacement.explorer_remote, original.explorer_remote)
        self.assert_dav_root(replacement)
        self.assertEqual(self.dav(replacement, "PROPFIND", original.dav_path, headers={"Depth": "0"})[0], 404)
        expected = {original.explorer_remote: "My files", replacement.explorer_remote: "McClaude"}
        self.assertEqual(native.labels, expected)
        with patch.object(native, "set_label") as write, patch.object(native, "notify_label") as repaint:
            self.assertEqual(self.request("stop")["mount"], "unmounted")
            write.assert_not_called()
            repaint.assert_not_called()
        self.assertEqual(native.labels, expected)

    def test_blocked_label_probe_coalesces_eight_mounts_and_concurrent_status_and_allows_stop(self):
        self.request("mount")
        original = read_mapping(self.service.journal)
        native = self.service.native
        entered, release = threading.Event(), threading.Event()

        def delayed(_mapping):
            entered.set()
            release.wait(5)
            return LabelOutcome.ALREADY_FRIENDLY

        def request(action):
            return {"action": action, "logon": "test", "deadline": time.monotonic() + 5}

        with daemon.ControlServer(self.root, "test") as control, \
                patch.object(native, "set_label", side_effect=delayed) as write, \
                ThreadPoolExecutor(max_workers=1) as pool:
            control.mount_service = self.service
            try:
                first = pool.submit(control.dispatch, request("status"))
                self.assertTrue(entered.wait(2))
                second, _ = control.dispatch(request("status"))
                first_reply, _ = first.result(2)
                for reply in (first_reply, second):
                    self.assertEqual(reply["mount"], "mounted")
                    self.assertEqual(reply["warnings"][0]["code"], "explorer_label_pending")
                for _ in range(8):
                    reply, _ = control.dispatch(request("mount"))
                    self.assertTrue(reply["ok"])
                    self.assertEqual(reply["mount"], "mounted")
                    self.assertEqual(reply["warnings"][0]["code"], "explorer_label_pending")
                write.assert_called_once_with(original)

                reply, stopping = control.dispatch(request("stop"))
                control.stop_ack.set()
                self.assertTrue(stopping)
                self.assertTrue(control.stopped.wait(1))
                self.assertEqual(reply["mount"], "unmounted")
                self.assertNotIn("warnings", reply)
                self.assertFalse(self.service._label_done.is_set())
                self.assertIsNone(self.service.server)
            finally:
                release.set()
                self.assertTrue(self.service._label_done.wait(2))
            write.assert_called_once_with(original)

    def test_stalled_label_worker_runs_only_the_latest_followup_and_clears_pending(self):
        self.request("mount")
        original = read_mapping(self.service.journal)
        native = self.service.native
        entered, release = threading.Event(), threading.Event()
        set_label = native.set_label
        native.notifications.clear()
        attempts = []

        def delayed(mapping):
            attempts.append((mapping, threading.current_thread()))
            if mapping == original:
                entered.set()
                release.wait(5)
                # The native write may finish against its original key after replacement.
                native.labels[mapping.explorer_remote] = "McClaude"
                return LabelOutcome.APPLIED
            return set_label(mapping)

        with patch.object(native, "set_label", side_effect=delayed):
            try:
                status = self.request("status")
                self.assertTrue(entered.is_set())
                self.assertEqual(status["mount"], "mounted")
                self.assertEqual(status["warnings"][0]["code"], "explorer_label_pending")
                replacements = []
                for drive in ("Y", "X"):
                    self.saved = MountConfig(drive, self.port, self.saved.url, self.saved.token)
                    reply = self.request("mount")
                    self.assertEqual(reply["mount"], "mounted")
                    self.assertEqual(reply["warnings"][0]["code"], "explorer_label_pending")
                    replacements.append(read_mapping(self.service.journal))
                self.assertEqual([mapping for mapping, _ in attempts], [original])
            finally:
                release.set()
                self.assertTrue(self.service._label_done.wait(2))
        replacement = replacements[-1]
        self.assertEqual([mapping for mapping, _ in attempts], [original, replacement])
        self.assertIs(attempts[0][1], attempts[1][1])
        self.assertEqual(native.labels, {original.explorer_remote: "McClaude",
                                         replacement.explorer_remote: "McClaude"})
        self.assertEqual(native.notifications, [replacement])
        self.assertNotIn("warnings", self.request("status"))

    def test_obsolete_label_files_do_not_trigger_stop_recovery(self):
        obsolete = [self.root / name for name in ("explorer-labels.json", "explorer-label-cleanup.json")]
        for path in obsolete:
            path.write_bytes(b"obsolete")
        with patch.object(daemon, "DAEMON_RUNTIME", self.root), patch.object(daemon, "_daemon_running", return_value=False), \
                patch.object(daemon, "_start_locked") as start:
            reply = daemon.daemon_stop()
        self.assertEqual(reply["mount"], "unmounted" if sys.platform in daemon.MOUNT_PLATFORMS else "unsupported")
        self.assertNotIn("warnings", reply)
        start.assert_not_called()
        self.assertEqual([path.read_bytes() for path in obsolete], [b"obsolete"] * 2)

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
        self.assertEqual(self.request("status")["mount"], "unsupported")
        self.service.unmount()
        with self.assertRaises(DaemonError) as error:
            self.service.mount()
        self.assertEqual(error.exception.code, "unsupported_platform")
        self.assertIn("Windows, Linux and macOS", str(error.exception))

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

    def test_dav_lock_refresh_survives_failed_same_port_migration(self):
        relay = self.enterContext(ThreadingHTTPServer(("127.0.0.1", 0), fixture_handler(self.saved.token)))
        threading.Thread(target=relay.serve_forever, daemon=True).start()
        self.addCleanup(relay.shutdown)
        self.saved = MountConfig("Z", self.port, f"http://127.0.0.1:{relay.server_port}", self.saved.token)
        original = self.legacy_mapping()
        self.service._resume_mapping(original, self.saved, None, owned=True)
        original_path = f"{original.dav_path}/Fixture/example.txt"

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
                    candidate = candidates[0]
                    candidate_path = f"{candidate.dav_path}/Fixture/example.txt"
                    self.assertEqual(dav("PROPFIND", candidate_path, headers={"Depth": "0"})[0], 207)
                    self.assertEqual(dav("PROPFIND", candidate.dav_path.rsplit("/", 1)[0], headers={"Depth": "0"})[0], 404)
                    self.assertEqual(dav("MOVE", candidate_path, headers={"Destination": original_path})[0], 502)
                    self.assertEqual(dav("MOVE", original_path, headers={"Destination": candidate_path})[0], 502)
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
        original = self.legacy_mapping()
        candidate = Mapping("Y", original.port, "mc-" + secrets.token_hex(16), FRIENDLY_MAPPING_VERSION)
        write_private_json(self.service.pending, asdict(candidate))
        self.service.native.mount(candidate)
        status = self.service.status(True)
        self.assertEqual(status["mount"], "recovery_required")
        self.assertEqual(status["mapping_version"], LEGACY_MAPPING_VERSION)
        self.assertEqual(status["pending_mapping_version"], FRIENDLY_MAPPING_VERSION)
        with self.assertRaises(DaemonError) as error:
            self.service.mount()
        self.assertEqual(error.exception.code, "mount_recovery_required")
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


class MappingVersionTests(unittest.TestCase):
    def test_unversioned_legacy_and_versioned_friendly_journals(self):
        state = {"drive": "Z", "port": 8766, "share": "mc-" + "0" * 32}
        with tempfile.TemporaryDirectory() as root:
            journal = Path(root) / "mapping.json"
            write_private_json(journal, state)
            self.assertEqual(read_mapping(journal), Mapping(**state))
            write_private_json(journal, {**state, "version": FRIENDLY_MAPPING_VERSION})
            self.assertEqual(read_mapping(journal), Mapping(**state, version=FRIENDLY_MAPPING_VERSION))
            for version in (None, True, 1, 3, "2", 2.0):
                with self.subTest(version=version):
                    write_private_json(journal, {**state, "version": version})
                    with self.assertRaises(DaemonError) as error:
                        read_mapping(journal)
                    self.assertEqual(error.exception.code, "mapping_state_invalid")

    def test_exact_unc_identity_includes_the_fixed_leaf_for_friendly_mappings(self):
        legacy = Mapping("Z", 8766, "mc-" + "0" * 32)
        friendly = Mapping(legacy.drive, legacy.port, legacy.share, FRIENDLY_MAPPING_VERSION)
        self.assertEqual(friendly.remote, legacy.remote + "\\McClaude")
        self.assertEqual(friendly.explorer_remote, legacy.explorer_remote + "\\McClaude")
        for mapping in (legacy, friendly):
            self.assertTrue(mapping.matches(mapping.remote))
            self.assertTrue(mapping.matches(mapping.explorer_remote.upper() + "\\"))
        self.assertFalse(legacy.matches(friendly.remote))
        for wrong in (legacy.remote, legacy.explorer_remote, friendly.remote + "Other",
                      friendly.remote + "\\Fixture", friendly.remote.replace("@8766", "@8767")):
            self.assertFalse(friendly.matches(wrong), wrong)


class ExplorerLabelKeyTests(unittest.TestCase):
    def test_encodes_the_full_installed_style_unc(self):
        mapping = Mapping("M", 8766, "mc-47a754173492493b1158b874f6471bc5")
        self.assertEqual(explorer_mount_point_key(mapping.remote + "\\"),
                         EXPLORER_MOUNT_POINTS + r"\##127.0.0.1@8766#DavWWWRoot#mc-47a754173492493b1158b874f6471bc5")
        self.assertTrue(mapping.matches(mapping.explorer_remote))
        self.assertEqual(explorer_mount_point_key(mapping.explorer_remote),
                         EXPLORER_MOUNT_POINTS + r"\##127.0.0.1@8766#mc-47a754173492493b1158b874f6471bc5")
        friendly = Mapping(mapping.drive, mapping.port, mapping.share, FRIENDLY_MAPPING_VERSION)
        self.assertEqual(explorer_mount_point_key(friendly.explorer_remote),
                         EXPLORER_MOUNT_POINTS + r"\##127.0.0.1@8766#mc-47a754173492493b1158b874f6471bc5#McClaude")

    @unittest.skipIf(sys.platform == "win32", "Registry functions are no-ops outside Windows")
    def test_registry_operations_no_op_on_non_windows(self):
        mapping = Mapping("Z", 8766, "mc-" + "0" * 32, FRIENDLY_MAPPING_VERSION)
        native = WindowsDrive()
        self.assertIs(native.set_label(mapping), LabelOutcome.SKIPPED)
        self.assertFalse(native.notify_label(mapping))


@unittest.skipUnless(sys.platform == "win32", "Native Windows API mocks")
class WindowsMappingSafetyTests(unittest.TestCase):
    def setUp(self):
        self.mapping = Mapping("Z", 8766, "mc-" + secrets.token_hex(16), FRIENDLY_MAPPING_VERSION)

    def test_mount_passes_the_full_friendly_leaf_unc_to_windows(self):
        import win32serviceutil
        import win32wnet

        with patch.object(win32serviceutil, "QueryServiceStatus", return_value=(0, 4)), \
                patch.object(win32wnet, "WNetAddConnection2") as add:
            WindowsDrive.mount(self.mapping)
        resource, _, _, flags = add.call_args.args
        self.assertEqual(resource.lpLocalName, "Z:")
        self.assertEqual(resource.lpRemoteName, self.mapping.remote)
        self.assertEqual(flags, 4)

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
                patch.object(native, "target", return_value=self.mapping.remote) as live:
            self.assertIs(native.set_label(self.mapping), LabelOutcome.APPLIED)
            self.assertIs(native.set_label(self.mapping), LabelOutcome.ALREADY_FRIENDLY)
            create.assert_called_with(winreg.HKEY_CURRENT_USER, path, access=winreg.KEY_QUERY_VALUE | winreg.KEY_SET_VALUE)
            write.assert_called_once_with(create.return_value.__enter__.return_value, "_LabelFromReg", 0,
                                          winreg.REG_SZ, "McClaude")
            live.side_effect = [self.mapping.remote, r"\\other\share", self.mapping.remote, self.mapping.remote]
            self.assertFalse(native.notify_label(self.mapping))
            self.assertTrue(native.notify_label(self.mapping))
            notify.assert_called_once_with(shellcon.SHCNE_UPDATEITEM, shellcon.SHCNF_IDLIST | shellcon.SHCNF_FLUSHNOWAIT,
                                           item, None)

    def test_same_letter_reassignment_after_validation_only_receives_a_repaint(self):
        import winreg
        from win32com.shell import shell, shellcon

        original = self.mapping
        replacement = Mapping(original.drive, original.port + 1, "mc-" + secrets.token_hex(16), original.version)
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

    def test_set_label_skips_when_drive_changes_while_opening_the_key(self):
        import winreg

        native = WindowsDrive()
        with patch.object(native, "target", side_effect=[self.mapping.remote, ""]), \
                patch.object(winreg, "CreateKeyEx"), patch.object(winreg, "QueryValueEx") as query, \
                patch.object(winreg, "SetValueEx") as write:
            self.assertIs(native.set_label(self.mapping), LabelOutcome.SKIPPED)
            query.assert_not_called()
            write.assert_not_called()

    def test_label_preserves_custom_name_and_sets_an_empty_value(self):
        import winreg

        base = r"Software\McClaudeLabelTests-" + secrets.token_hex(16)
        target = self.mapping.explorer_remote
        native = WindowsDrive()
        with patch("mount_service.EXPLORER_MOUNT_POINTS", base), \
                patch.object(native, "target", return_value=self.mapping.remote):
            leaf = explorer_mount_point_key(target)
            child = leaf + r"\FixtureChild"
            try:
                with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, leaf) as key:
                    winreg.SetValueEx(key, "_LabelFromReg", 0, winreg.REG_SZ, "My Name")
                    winreg.SetValueEx(key, "Unrelated", 0, winreg.REG_SZ, "fixture")
                with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, child) as key:
                    winreg.SetValueEx(key, "Child", 0, winreg.REG_SZ, "fixture")
                self.assertIs(native.set_label(self.mapping), LabelOutcome.CUSTOM_PRESERVED)
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, leaf, access=winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
                    self.assertEqual(winreg.QueryValueEx(key, "_LabelFromReg"), ("My Name", winreg.REG_SZ))
                    self.assertEqual(winreg.QueryValueEx(key, "Unrelated")[0], "fixture")
                    winreg.SetValueEx(key, "_LabelFromReg", 0, winreg.REG_SZ, "")
                self.assertIs(native.set_label(self.mapping), LabelOutcome.APPLIED)
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, leaf) as key:
                    self.assertEqual(winreg.QueryValueEx(key, "_LabelFromReg"), ("McClaude", winreg.REG_SZ))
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
