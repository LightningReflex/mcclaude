"""Installer and Scheduler contracts; never accesses the live task or registry."""

import json
import hashlib
import ctypes
from contextlib import nullcontext
import os
import tempfile
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import client_test_env
import windows_install as wi
import tui
from textual.app import App
from textual.widgets import Checkbox, Static


def fake_task(root, *, enabled=True, path=None, description=wi.OWNER):
    executable, arguments, working = wi._action(root)
    action = SimpleNamespace(Path=path or executable, Arguments=arguments,
                             WorkingDirectory=working, Type=0)
    trigger = SimpleNamespace(UserId="test-sid", Type=9)
    definition = SimpleNamespace(
        Actions=SimpleNamespace(Count=1, Item=lambda _: action),
        Triggers=SimpleNamespace(Count=1, Item=lambda _: trigger),
        RegistrationInfo=SimpleNamespace(Description=description),
        Principal=SimpleNamespace(UserId="test-sid", LogonType=3, RunLevel=0),
        Settings=SimpleNamespace(Hidden=True),
    )
    return SimpleNamespace(Definition=definition, Enabled=enabled)


class FakeScheduler:
    def __init__(self, task=None):
        self.task = task
        self.registers = 0
        self.deletes = 0

    def get(self):
        return self.task

    def register(self, root, *, enabled=True, trigger=True):
        self.registers += 1
        self.task = fake_task(root, enabled=enabled)

    def delete(self):
        self.deletes += 1
        self.task = None


class WindowsInstallTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name) / "McClaude"
        platform = patch.object(wi.sys, "platform", "win32")
        user = patch.object(wi, "_user_id", return_value="test-sid")
        private = patch.object(wi, "private_directory", side_effect=lambda path: path.mkdir(parents=True, exist_ok=True))
        mutex = patch.object(wi, "_installation_lock", side_effect=nullcontext)
        for item in (platform, user, private, mutex):
            item.start()
            self.addCleanup(item.stop)
        home = patch.object(Path, "home", return_value=Path(temporary.name))
        home.start()
        self.addCleanup(home.stop)
        codex_home = patch.dict(os.environ, {"CODEX_HOME": str(Path(temporary.name) / "codex")})
        codex_home.start()
        self.addCleanup(codex_home.stop)
        self.bundle = Path(temporary.name) / "mcclaude.py"
        self.requirements = Path(temporary.name) / "requirements.txt"
        self.bundle.write_text("print('test')\n", encoding="utf-8")
        self.requirements.write_text("", encoding="utf-8")
        source = patch.object(wi, "_source_bundle", return_value=(self.bundle, self.requirements))
        source.start()
        self.addCleanup(source.stop)

    def installed_files(self):
        python, pythonw, _ = wi._paths(self.root)
        python.parent.mkdir(parents=True, exist_ok=True)
        python.touch()
        pythonw.touch()
        version = hashlib.sha256(self.bundle.read_bytes() + self.requirements.read_bytes()).hexdigest()
        release = self.root / "releases" / version
        release.mkdir(parents=True)
        (release / "mcclaude.py").write_bytes(self.bundle.read_bytes())
        (release / "requirements.lock").write_bytes(self.requirements.read_bytes())
        release_python = release / "venv" / "Scripts" / "python.exe"
        release_python.parent.mkdir(parents=True)
        release_python.touch()
        release_python.with_name("pythonw.exe").touch()
        (release / "venv" / "pyvenv.cfg").touch()
        (release / "dependency-manifest.json").write_text(json.dumps(wi._dependency_files(release)))
        (release / "manifest.json").write_text(json.dumps({
            "version": version, "app_sha256": wi._sha(release / "mcclaude.py"),
            "lock_sha256": wi._sha(release / "requirements.lock"),
            "dependencies_sha256": wi._sha(release / "dependency-manifest.json")}))
        (self.root / "current.json").write_text(json.dumps({"version": version}))
        (self.root / "launcher.py").touch()

    def test_enable_disable_idempotent_and_exact_action(self):
        self.installed_files()
        scheduler = FakeScheduler()
        for _ in range(2):
            self.assertTrue(wi.autostart("enable", root=self.root, scheduler=scheduler)["enabled"])
        self.assertEqual(scheduler.registers, 1)
        self.assertEqual(wi.autostart("status", root=self.root, scheduler=scheduler)["code"], "enabled")
        for _ in range(2):
            wi.autostart("disable", root=self.root, scheduler=scheduler)
        self.assertEqual(scheduler.deletes, 1)

    def test_disabled_task_is_reenabled_without_replacement(self):
        self.installed_files()
        scheduler = FakeScheduler(fake_task(self.root, enabled=False))
        self.assertEqual(wi.autostart("status", root=self.root, scheduler=scheduler)["code"], "disabled")
        self.assertTrue(wi.autostart("enable", root=self.root, scheduler=scheduler)["enabled"])
        self.assertEqual(scheduler.registers, 0)

    def test_foreign_task_refused_for_every_mutation(self):
        self.installed_files()
        scheduler = FakeScheduler(fake_task(self.root, description="foreign"))
        for action in ("enable", "disable", "status"):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.autostart(action, root=self.root, scheduler=scheduler)
            self.assertEqual(error.exception.code, "foreign_task")
        self.assertEqual(scheduler.deletes, 0)

    def test_changed_install_path_is_foreign_and_stale_release_is_reported(self):
        self.installed_files()
        scheduler = FakeScheduler(fake_task(self.root, path=str(self.root / "old" / "pythonw.exe")))
        with self.assertRaises(wi.InstallFailure) as error:
            wi.autostart("disable", root=self.root, scheduler=scheduler)
        self.assertEqual(error.exception.code, "foreign_task")
        scheduler.task = fake_task(self.root)
        manifest = self.root / "current.json"
        manifest.write_text('{"version":"missing"}', encoding="utf-8")
        self.assertEqual(wi.autostart("status", root=self.root, scheduler=scheduler)["code"], "stale_install")

    def test_scheduler_failure_is_sanitized(self):
        scheduler = FakeScheduler()
        scheduler.get = lambda: (_ for _ in ()).throw(OSError("secret token"))
        with self.assertRaises(wi.InstallFailure) as error:
            wi.autostart("status", root=self.root, scheduler=scheduler)
        self.assertEqual(error.exception.code, "scheduler_unavailable")
        self.assertNotIn("secret", str(error.exception))

    def test_action_has_only_stable_paths_and_private_command(self):
        path, arguments, workdir = wi._action(self.root)
        self.assertEqual(arguments, f'"{self.root / "launcher.py"}" _login')
        self.assertTrue(path.endswith("pythonw.exe"))
        self.assertEqual(workdir, str(self.root))
        self.assertNotIn("token", (path + arguments + workdir).lower())
        self.assertNotIn("relay", (path + arguments + workdir).lower())

    def test_com_normalized_account_name_matches_current_sid(self):
        self.installed_files()
        snapshot = wi._task_snapshot(fake_task(self.root))
        snapshot["principal_user"] = "normalized-user"
        snapshot["trigger_user"] = "normalized-user"
        with patch.object(wi, "_same_user", side_effect=lambda value: value == "normalized-user"):
            self.assertTrue(wi._owned(snapshot, self.root))

    def test_install_transaction_and_repair(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            first = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                               manage_path=False, create_environment=False)
            second = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                manage_path=False, create_environment=False)
        self.assertEqual(first["version"], second["version"])
        self.assertEqual(json.loads((self.root / "current.json").read_text())["version"], first["version"])
        self.assertIn("_login", wi._action(self.root)[1])
        self.assertEqual(len(list((self.root / "releases").iterdir())), 1)

    def test_failed_upgrade_restores_previous_manifest_and_shim(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        prior_manifest = (self.root / "current.json").read_bytes()
        prior_shim = (self.root / "bin" / "mcclaude.cmd").read_bytes()
        self.bundle.write_text("print('upgrade')\n", encoding="utf-8")
        original_autostart = wi.autostart
        def fail_enable(action, **kwargs):
            if action == "enable":
                raise wi.InstallFailure("scheduler_unavailable", "test")
            return original_autostart(action, **kwargs)
        with patch.object(wi, "autostart", side_effect=fail_enable):
            with self.assertRaises(wi.InstallFailure):
                wi.install(enable_autostart=True, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
        self.assertEqual((self.root / "current.json").read_bytes(), prior_manifest)
        self.assertEqual((self.root / "bin" / "mcclaude.cmd").read_bytes(), prior_shim)

    def test_uninstall_removes_only_owned_install_and_preserves_config(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        config_sentinel = client_test_env.SUITE_CONFIG / "uninstall-preserved.txt"
        config_sentinel.write_text("keep", encoding="utf-8")
        with patch.object(wi, "_active_runtime_processes", return_value=False), \
             patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}):
            wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertFalse(self.root.exists())
        self.assertEqual(config_sentinel.read_text(encoding="utf-8"), "keep")
        config_sentinel.unlink()

    def test_uninstall_refuses_foreign_directory(self):
        self.root.mkdir()
        (self.root / "current.json").write_text("{}", encoding="utf-8")
        with self.assertRaises(wi.InstallFailure) as error:
            wi.uninstall(root=self.root, scheduler=FakeScheduler(), manage_path=False)
        self.assertEqual(error.exception.code, "foreign_install")

    def test_uninstall_can_remove_corrupt_owned_release(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            installed = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                   manage_path=False, create_environment=False)
        (self.root / "releases" / installed["version"] / "mcclaude.py").write_text("corrupt", encoding="utf-8")
        with patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}), \
             patch.object(wi, "_active_runtime_processes", return_value=False):
            result = wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertTrue(result["ok"])
        self.assertFalse(self.root.exists())

    def test_user_path_preserves_unrelated_entries_and_only_removes_owned_one(self):
        value = {"Path": (r"C:\Tools;C:\Another", 2)}
        class Key:
            def __enter__(self):
                return self
            def __exit__(self, *_):
                pass
        registry = SimpleNamespace(
            HKEY_CURRENT_USER=1, KEY_READ=1, KEY_SET_VALUE=2, REG_EXPAND_SZ=2,
            OpenKey=lambda *_: Key(), QueryValueEx=lambda _key, name: value[name],
            SetValueEx=lambda _key, name, _reserved, kind, text: value.update({name: (text, kind)}),
        )
        self.root.mkdir()
        fake_windows = SimpleNamespace(user32=SimpleNamespace(SendMessageTimeoutW=lambda *_: 0))
        with patch.dict(sys.modules, {"winreg": registry}), \
             patch.object(ctypes, "windll", fake_windows, create=True):
            wi._user_path(True, self.root / "bin")
            wi._user_path(True, self.root / "bin")
            self.assertEqual(value["Path"][0].split(";")[:2], [r"C:\Tools", r"C:\Another"])
            self.assertEqual(value["Path"][0].count(str(self.root / "bin")), 1)
            wi._user_path(False, self.root / "bin")
            self.assertEqual(value["Path"][0], r"C:\Tools;C:\Another")

    def test_path_marker_finalization_failure_restores_registry(self):
        value = {"Path": (r"C:\Tools;C:\Another", 2)}
        class Key:
            def __enter__(self):
                return self
            def __exit__(self, *_):
                pass
        registry = SimpleNamespace(
            HKEY_CURRENT_USER=1, KEY_READ=1, KEY_SET_VALUE=2, REG_EXPAND_SZ=2,
            OpenKey=lambda *_: Key(), QueryValueEx=lambda _key, name: value[name],
            SetValueEx=lambda _key, name, _reserved, kind, text: value.update({name: (text, kind)}),
        )
        self.root.mkdir()
        write = wi._atomic_text
        def fail_final(path, text):
            if Path(path).name == "path-owned" and '"phase": "owned"' in text:
                raise OSError("finalization failed")
            return write(path, text)
        fake_windows = SimpleNamespace(user32=SimpleNamespace(SendMessageTimeoutW=lambda *_: 0))
        with patch.dict(sys.modules, {"winreg": registry}), \
             patch.object(ctypes, "windll", fake_windows, create=True), \
             patch.object(wi, "_atomic_text", side_effect=fail_final):
            with self.assertRaises(OSError):
                wi._user_path(True, self.root / "bin")
        self.assertEqual(value["Path"][0], r"C:\Tools;C:\Another")
        self.assertFalse((self.root / "path-owned").exists())

    def test_upgrade_phase_failures_preserve_active_release(self):
        phases = ("venv", "verify", "registration", "task", "path", "pointer")
        for phase in phases:
            with self.subTest(phase=phase), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary) / "McClaude"
                scheduler = FakeScheduler()
                with patch.object(wi, "load_config", return_value={}):
                    first = wi.install(enable_autostart=False, root=root, scheduler=scheduler,
                                       manage_path=False, create_environment=False)
                original_pointer = (root / "current.json").read_bytes()
                self.bundle.write_text(f"print('{phase}')\n", encoding="utf-8")
                source = wi._stage_environment
                verify = wi._verify_release
                register = wi._refresh_registrations
                startup = wi.autostart
                write = wi._atomic_text
                def stage_fault(path, *, create_environment):
                    if phase == "venv":
                        raise wi.InstallFailure("venv_failed", "test")
                    return source(path, create_environment=create_environment)
                def verify_fault(path, version, **kwargs):
                    if phase == "verify" and path.name.startswith(".stage-"):
                        return False
                    return verify(path, version, **kwargs)
                def registration_fault():
                    if phase == "registration":
                        raise wi.InstallFailure("registration_failed", "test")
                    return register()
                def task_fault(action, **kwargs):
                    if phase == "task" and action == "enable":
                        raise wi.InstallFailure("scheduler_unavailable", "test")
                    return startup(action, **kwargs)
                def path_fault(add, bin_dir):
                    if phase == "path" and add:
                        raise wi.InstallFailure("path_failed", "test")
                    return None
                def pointer_fault(path, value):
                    if phase == "pointer" and path.name == "current.json":
                        raise wi.InstallFailure("pointer_failed", "test")
                    return write(path, value)
                with patch.object(wi, "_stage_environment", side_effect=stage_fault), \
                     patch.object(wi, "_verify_release", side_effect=verify_fault), \
                     patch.object(wi, "_refresh_registrations", side_effect=registration_fault), \
                     patch.object(wi, "autostart", side_effect=task_fault), \
                     patch.object(wi, "_user_path", side_effect=path_fault), \
                     patch.object(wi, "_atomic_text", side_effect=pointer_fault):
                    with self.assertRaises(wi.InstallFailure):
                        wi.install(enable_autostart=phase == "task", root=root, scheduler=scheduler,
                                   manage_path=phase == "path", create_environment=False)
                self.assertEqual((root / "current.json").read_bytes(), original_pointer)
                self.assertTrue((root / "releases" / first["version"] / "mcclaude.py").is_file())
                self.assertEqual(len([item for item in (root / "releases").iterdir() if not item.name.startswith(".stage-")]), 1)

    def test_corrupt_inactive_digest_is_not_reused(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            first = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                               manage_path=False, create_environment=False)
            self.bundle.write_text("print('new')\n", encoding="utf-8")
            second = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                manage_path=False, create_environment=False)
            (self.root / "releases" / first["version"] / "mcclaude.py").write_text("corrupt")
            self.bundle.write_text("print('test')\n", encoding="utf-8")
            with self.assertRaises(wi.InstallFailure) as error:
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
        self.assertEqual(error.exception.code, "release_corrupt")
        self.assertEqual(json.loads((self.root / "current.json").read_text())["version"], second["version"])

    def test_existing_dependency_or_manifest_corruption_is_detected(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            installed = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                   manage_path=False, create_environment=False)
            release = self.root / "releases" / installed["version"]
            manifest = release / "manifest.json"
            original = manifest.read_bytes()
            manifest.write_text("{}", encoding="utf-8")
            with self.assertRaises(wi.InstallFailure) as error:
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
            self.assertEqual(error.exception.code, "release_corrupt")
            manifest.write_bytes(original)
            (release / "venv" / "pyvenv.cfg").write_text("tampered", encoding="utf-8")
            with self.assertRaises(wi.InstallFailure) as error:
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
            self.assertEqual(error.exception.code, "release_corrupt")

    def test_acl_failure_rejects_staged_release(self):
        stage = wi._stage_environment
        with patch.object(wi, "_stage_environment", side_effect=lambda path, create_environment: stage(path, create_environment=False)), \
             patch.object(wi, "_protect_windows_path", side_effect=PermissionError("ACL")), \
             patch.object(wi, "load_config", return_value={}):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.install(enable_autostart=False, root=self.root, scheduler=FakeScheduler(),
                           manage_path=False, create_environment=True)
        self.assertEqual(error.exception.code, "release_unverified")
        self.assertFalse((self.root / "current.json").exists())

    def test_rollback_failure_is_reported_instead_of_hidden(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            original = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                  manage_path=False, create_environment=False)
        self.bundle.write_text("print('new')\n", encoding="utf-8")
        with patch.object(wi, "_refresh_registrations", side_effect=wi.InstallFailure("registration_failed", "test")), \
             patch.object(wi, "_restore_files", side_effect=PermissionError("restore failure")), \
             patch.object(wi, "load_config", return_value={}):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
        self.assertEqual(error.exception.code, "rollback_incomplete")
        self.assertEqual(json.loads((self.root / "current.json").read_text())["version"], original["version"])

    def test_stage_cleanup_failure_is_reported(self):
        original_remove = wi.shutil.rmtree
        def fail_stage_remove(path, *args, **kwargs):
            if Path(path).name.startswith(".stage-"):
                raise PermissionError("stage locked")
            return original_remove(path, *args, **kwargs)
        with patch.object(wi, "_stage_environment", side_effect=wi.InstallFailure("venv_failed", "test")), \
             patch.object(wi.shutil, "rmtree", side_effect=fail_stage_remove):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.install(enable_autostart=False, root=self.root, scheduler=FakeScheduler(),
                           manage_path=False, create_environment=False)
        self.assertEqual(error.exception.code, "rollback_incomplete")

    def test_corrupt_config_fails_without_switching_current(self):
        from config import ConfigError
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            original = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                  manage_path=False, create_environment=False)
        self.bundle.write_text("print('new')\n", encoding="utf-8")
        with patch.object(wi, "load_config", side_effect=ConfigError("invalid_config", "Invalid settings.")):
            with self.assertRaises(ConfigError):
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
        self.assertEqual(json.loads((self.root / "current.json").read_text())["version"], original["version"])

    def test_uninstall_refuses_daemon_or_active_runtime(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        with patch("daemon.daemon_stop", side_effect=RuntimeError("fixture")):
            with self.assertRaises(wi.InstallFailure):
                wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertTrue(wi._installed_release(self.root))
        with patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}), \
             patch.object(wi, "_active_runtime_processes", return_value=True):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertEqual(error.exception.code, "runtime_active")
        self.assertTrue(wi._installed_release(self.root))

    def test_task_readback_failure_rolls_back_candidate(self):
        class BadReadback(FakeScheduler):
            def register(self, root):
                self.registers += 1
                self.task = fake_task(root, description="wrong owner")
        scheduler = BadReadback()
        with patch.object(wi, "load_config", return_value={}):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.install(enable_autostart=True, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
        self.assertIn(error.exception.code, {"task_unverified", "rollback_incomplete"})
        self.assertFalse((self.root / "current.json").exists())

    def test_failed_upgrade_restores_preexisting_disabled_task(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        scheduler.task = fake_task(self.root, enabled=False)
        self.bundle.write_text("print('new')\n", encoding="utf-8")
        with patch.object(wi, "load_config", return_value={}), \
             patch.object(wi, "_user_path", side_effect=lambda add, _path: (_ for _ in ()).throw(OSError("path failure")) if add else None):
            with self.assertRaises(wi.InstallFailure):
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=True, create_environment=False)
        self.assertIsNotNone(scheduler.task)
        self.assertFalse(scheduler.task.Enabled)

    def test_uninstall_file_removal_reports_partial_state(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        original_remove = wi.shutil.rmtree
        def fail_remove(path, *args, **kwargs):
            if Path(path) == self.root:
                raise PermissionError("active file")
            return original_remove(path, *args, **kwargs)
        with patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}), \
             patch.object(wi, "_active_runtime_processes", return_value=False), \
             patch.object(wi.shutil, "rmtree", side_effect=fail_remove):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertEqual(error.exception.code, "uninstall_partial")
        self.assertTrue(self.root.exists())

    def test_login_failure_has_bounded_no_secret_diagnostic(self):
        with patch.object(wi, "load_config", return_value={"token": "secret"}):
            with patch("daemon.daemon_mount", side_effect=RuntimeError("secret relay URL")):
                self.assertEqual(wi.login_bootstrap(), {"ok": False, "code": "bootstrap_failed"})

    def test_login_mounts_and_recovers_orphan_through_daemon(self):
        with patch.object(wi, "load_config", return_value={}), \
             patch("daemon.daemon_mount", return_value={"ok": True, "mount": "mounted"}) as mount:
            self.assertEqual(wi.login_bootstrap(), {"ok": True, "code": "mounted", "mount": "mounted"})
            mount.assert_called_once_with()

    def test_login_relay_unavailable_exits_without_secret(self):
        from mount_service import DaemonError
        with patch.object(wi, "load_config", return_value={}), \
             patch("daemon.daemon_mount", side_effect=DaemonError("relay_unavailable", "secret url")):
            self.assertEqual(wi.login_bootstrap(), {"ok": False, "code": "relay_unavailable"})


class SettingsAutostartTests(unittest.IsolatedAsyncioTestCase):
    async def test_toggle_reflects_task_and_retries_after_error(self):
        state = {"enabled": False, "fail": True}

        def fake_autostart(action):
            if action == "status":
                return {"ok": True, "enabled": state["enabled"]}
            if state["fail"]:
                raise wi.InstallFailure("scheduler_unavailable", "Could not access Task Scheduler.")
            state["enabled"] = action == "enable"
            return {"ok": True, "enabled": state["enabled"]}

        with patch.object(tui, "autostart", side_effect=fake_autostart):
            app = App()
            async with app.run_test(size=(100, 40)) as pilot:
                await app.push_screen(tui.SettingsScreen())
                checkbox = app.screen.query_one("#autostart-check", Checkbox)
                self.assertFalse(checkbox.value)
                checkbox.value = True
                await pilot.click("#autostart-apply")
                self.assertIn("Could not access Task Scheduler", str(app.screen.query_one("#autostart-status", Static).render()))
                self.assertFalse(checkbox.value)
                state["fail"] = False
                checkbox.value = True
                await pilot.pause(0.5)
                await pilot.click("#autostart-apply")
                self.assertTrue(state["enabled"])
                self.assertIn("Enabled at login", str(app.screen.query_one("#autostart-status", Static).render()))


if __name__ == "__main__":
    unittest.main()
