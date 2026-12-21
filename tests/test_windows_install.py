"""Installer and Scheduler contracts; never accesses the live task or registry."""

import json
import hashlib
import ctypes
from contextlib import nullcontext
import os
import tempfile
import time
import sys
import unittest
import tomlkit
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import client_test_env
import windows_install as wi
import tui
from textual.app import App
from textual.widgets import Checkbox, Static


def fake_task(root, *, enabled=True, path=None, description=None):
    executable, arguments, working = wi._action(root)
    action = SimpleNamespace(Path=path or executable, Arguments=arguments,
                             WorkingDirectory=working, Type=0)
    trigger = SimpleNamespace(UserId="test-sid", Type=9)
    definition = SimpleNamespace(
        Actions=SimpleNamespace(Count=1, Item=lambda _: action),
        Triggers=SimpleNamespace(Count=1, Item=lambda _: trigger),
        RegistrationInfo=SimpleNamespace(Description=description or wi._task_description(root)),
        Principal=SimpleNamespace(UserId="test-sid", LogonType=3, RunLevel=0),
        Settings=SimpleNamespace(Hidden=True, MultipleInstances=2, ExecutionTimeLimit="PT2M",
                                 DisallowStartIfOnBatteries=False, StopIfGoingOnBatteries=False,
                                 StartWhenAvailable=True, RunOnlyIfNetworkAvailable=False),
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
        config_root = patch.object(wi, "CONFIG_DIR", Path(temporary.name) / "config")
        private_json = patch.object(wi, "write_private_json", side_effect=lambda path, data: wi._atomic_text(path, json.dumps(data)))
        path_state = patch.object(wi, "_path_snapshot", return_value=("", 2, None))
        restore_path = patch.object(wi, "_restore_path_snapshot", return_value=None)
        daemon_state = patch.object(wi, "_daemon_snapshot", return_value={"daemon": "stopped", "mount": "unmounted", "pid": None})
        no_processes = patch.object(wi, "_active_runtime_processes", return_value=False)
        mutex = patch.object(wi, "_installation_lock", side_effect=nullcontext)
        for item in (platform, user, private, config_root, private_json, path_state, restore_path, daemon_state, no_processes, mutex):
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

    def test_task_replacement_before_delete_is_refused(self):
        self.installed_files()
        class RacingScheduler(FakeScheduler):
            reads = 0
            def get(self):
                self.reads += 1
                if self.reads >= 2:
                    self.task = fake_task(self_root, description="foreign replacement")
                return self.task
        self_root = self.root
        scheduler = RacingScheduler(fake_task(self.root))
        with self.assertRaises(wi.InstallFailure) as error:
            wi.autostart("disable", root=self.root, scheduler=scheduler)
        self.assertEqual(error.exception.code, "task_changed")
        self.assertEqual(scheduler.deletes, 0)

    def test_task_replacement_after_delete_is_reported_without_second_delete(self):
        self.installed_files()
        class ReplaceAfterDelete(FakeScheduler):
            def delete(self):
                self.deletes += 1
                self.task = fake_task(self_root, description="foreign replacement")
        self_root = self.root
        scheduler = ReplaceAfterDelete(fake_task(self.root))
        with self.assertRaises(wi.InstallFailure) as error:
            wi.autostart("disable", root=self.root, scheduler=scheduler)
        self.assertEqual(error.exception.code, "task_changed")
        self.assertEqual(scheduler.deletes, 1)
        self.assertEqual(scheduler.task.Definition.RegistrationInfo.Description, "foreign replacement")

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

    def test_com_missing_task_shapes_and_other_errors(self):
        class FakeComError(Exception):
            def __init__(self, hresult, excepinfo=None):
                super().__init__(hresult, "Task Scheduler", excepinfo, None)
                self.hresult = hresult
                self.excepinfo = excepinfo
        scheduler = object.__new__(wi.Scheduler)
        scheduler.task_name = "org.mcclaude.client.proof.test"
        wrapped_missing = FakeComError(-2147352567, (None, None, None, None, 0, -2147024894))
        wrapped_denied = FakeComError(-2147352567, (None, None, None, None, 0, -2147024891))
        for error in (FakeComError(-2147024894), wrapped_missing):
            scheduler.folder = SimpleNamespace(GetTask=lambda _name, error=error: (_ for _ in ()).throw(error))
            self.assertIsNone(scheduler.get())
        for error in (FakeComError(-2147024891), wrapped_denied):
            scheduler.folder = SimpleNamespace(GetTask=lambda _name, error=error: (_ for _ in ()).throw(error))
            with self.assertRaises(FakeComError):
                scheduler.get()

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
        transactions = wi.CONFIG_DIR / "transactions"
        self.assertFalse(transactions.exists() and any(transactions.iterdir()))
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

    def test_preexisting_and_duplicate_path_entries_are_preserved(self):
        value = {"Path": (r"C:\Tools;" + str(self.root / "bin"), 2)}
        class Key:
            def __enter__(self): return self
            def __exit__(self, *_): pass
        registry = SimpleNamespace(
            HKEY_CURRENT_USER=1, KEY_READ=1, KEY_SET_VALUE=2, REG_EXPAND_SZ=2,
            OpenKey=lambda *_: Key(), QueryValueEx=lambda _key, name: value[name],
            SetValueEx=lambda _key, name, _reserved, kind, text: value.update({name: (text, kind)}),
        )
        self.root.mkdir()
        fake_windows = SimpleNamespace(user32=SimpleNamespace(SendMessageTimeoutW=lambda *_: 0))
        with patch.dict(sys.modules, {"winreg": registry}), patch.object(ctypes, "windll", fake_windows, create=True):
            wi._user_path(True, self.root / "bin")
            self.assertEqual(json.loads((self.root / "path-owned").read_text())["phase"], "preexisting")
            wi._user_path(False, self.root / "bin")
            self.assertEqual(value["Path"][0], r"C:\Tools;" + str(self.root / "bin"))
            wi._user_path(True, self.root / "bin")
            value["Path"] = (r"C:\Tools", 2)
            wi._user_path(True, self.root / "bin")
            self.assertEqual(json.loads((self.root / "path-owned").read_text())["phase"], "owned")
            wi._user_path(False, self.root / "bin")
            value["Path"] = (r"C:\Tools", 2)
            wi._user_path(True, self.root / "bin")
            value["Path"] = (str(self.root / "bin") + ";" + value["Path"][0], 2)
            with self.assertRaises(wi.InstallFailure) as error:
                wi._user_path(False, self.root / "bin")
            self.assertEqual(error.exception.code, "path_ambiguous")
            self.assertEqual(value["Path"][0].count(str(self.root / "bin")), 2)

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
                def registration_fault(path):
                    if phase == "registration":
                        raise wi.InstallFailure("registration_failed", "test")
                    return register(path)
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
            repaired = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                  manage_path=False, create_environment=False)
        self.assertEqual(repaired["version"], first["version"])
        self.assertEqual((self.root / "releases" / first["version"] / "mcclaude.py").read_bytes(), self.bundle.read_bytes())
        self.assertFalse(any(path.name.startswith(".quarantine-") for path in (self.root / "releases").iterdir()))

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

    def test_uninstall_refuses_foreign_or_unidentified_daemon_before_mutation(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        for digest in (None, "f" * 64):
            with self.subTest(digest=digest), \
                 patch.object(wi, "_daemon_snapshot", return_value={"daemon": "running", "mount": "mounted",
                                                                    "release_digest": digest, "pid": 101}), \
                 patch("daemon.daemon_stop") as stop:
                with self.assertRaises(wi.InstallFailure) as error:
                    wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
                self.assertEqual(error.exception.code, "daemon_identity_unknown")
                stop.assert_not_called()
                self.assertFalse(wi._journal_path().exists())
                self.assertTrue(self.root.exists())

    def test_running_mounted_daemon_cutover_and_rollback(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            old = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                             manage_path=False, create_environment=False)
        snapshot = {"daemon": "running", "mount": "mounted", "release_digest": old["version"], "pid": 101}
        self.bundle.write_text("print('candidate')\n", encoding="utf-8")
        calls = []
        def start(root, version, prior):
            calls.append(("start", version, prior["mount"]))
            return {"daemon": "running", "release_digest": version, "mount": "mounted"}
        with patch.object(wi, "load_config", return_value={}), \
             patch.object(wi, "_daemon_snapshot", return_value=snapshot), \
             patch.object(wi, "_stop_daemon", side_effect=lambda prior: calls.append(("stop", prior["release_digest"]))), \
             patch.object(wi, "_start_release_daemon", side_effect=start):
            new = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                             manage_path=False, create_environment=False)
        self.assertEqual(calls, [("stop", old["version"]), ("start", new["version"], "mounted")])
        self.assertEqual(new["daemon_release"], new["version"])
        self.assertTrue((self.root / "releases" / old["version"]).exists())
        self.bundle.write_text("print('failing candidate')\n", encoding="utf-8")
        failed_snapshot = {**snapshot, "release_digest": new["version"]}
        with patch.object(wi, "load_config", return_value={}), \
             patch.object(wi, "_daemon_snapshot", return_value=failed_snapshot), \
             patch.object(wi, "_stop_daemon", return_value=None), \
             patch.object(wi, "_start_release_daemon", side_effect=wi.InstallFailure("daemon_cutover_failed", "test")), \
             patch.object(wi, "_restore_daemon", return_value=None) as restore:
            with self.assertRaises(wi.InstallFailure):
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=False, create_environment=False)
        restore.assert_called_once()
        self.assertEqual(json.loads((self.root / "current.json").read_text())["version"], new["version"])

    def test_running_daemon_failure_phases_restore_old_pointer_and_daemon(self):
        for phase in ("stop", "pointer", "start", "remount", "verify"):
            with self.subTest(phase=phase), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary) / "McClaude"
                scheduler = FakeScheduler()
                with patch.object(wi, "load_config", return_value={}):
                    old = wi.install(enable_autostart=False, root=root, scheduler=scheduler,
                                     manage_path=False, create_environment=False)
                before = {"daemon": "running", "mount": "mounted", "release_digest": old["version"], "pid": 101}
                self.bundle.write_text(f"print('{phase}')\n", encoding="utf-8")
                write = wi._atomic_text
                def pointer(path, text):
                    if phase == "pointer" and Path(path).name == "current.json":
                        raise wi.InstallFailure("pointer_failed", "test")
                    return write(path, text)
                def cutover(_root, _digest, _prior):
                    if phase in {"start", "remount", "verify"}:
                        raise wi.InstallFailure("daemon_cutover_failed", phase)
                    return {"daemon": "running", "release_digest": _digest, "mount": "mounted"}
                def stop(_prior):
                    if phase == "stop":
                        raise wi.InstallFailure("daemon_stop_failed", "test")
                with patch.object(wi, "load_config", return_value={}), \
                     patch.object(wi, "_daemon_snapshot", return_value=before), \
                     patch.object(wi, "_stop_daemon", side_effect=stop), \
                     patch.object(wi, "_start_release_daemon", side_effect=cutover), \
                     patch.object(wi, "_restore_daemon", return_value=None) as restore, \
                     patch.object(wi, "_atomic_text", side_effect=pointer):
                    with self.assertRaises(wi.InstallFailure):
                        wi.install(enable_autostart=False, root=root, scheduler=scheduler,
                                   manage_path=False, create_environment=False)
                restore.assert_called_once()
                self.assertEqual(json.loads((root / "current.json").read_text())["version"], old["version"])
                self.assertEqual(len([item for item in (root / "releases").iterdir() if item.is_dir()]), 1)

    def test_release_daemon_requires_digest_and_restored_mount(self):
        version = "b" * 64
        before = {"daemon": "running", "mount": "mounted"}
        def wrong_digest(_root, _version, action):
            if action == "status":
                return {"daemon": "running", "release_digest": "wrong", "mount": "mounted"}
            return {"ok": True}
        with patch.object(wi, "_daemon_command", side_effect=wrong_digest):
            with self.assertRaises(wi.InstallFailure) as error:
                wi._start_release_daemon(self.root, version, before)
            self.assertEqual(error.exception.code, "daemon_identity_failed")
        def missing_mount(_root, _version, action):
            if action == "status":
                return {"daemon": "running", "release_digest": version, "mount": "unmounted"}
            return {"ok": True}
        with patch.object(wi, "_daemon_command", side_effect=missing_mount):
            with self.assertRaises(wi.InstallFailure) as error:
                wi._start_release_daemon(self.root, version, before)
            self.assertEqual(error.exception.code, "mount_restore_failed")

    def test_restored_daemon_requires_authenticated_mount_drive_readback(self):
        version = "c" * 64
        snapshot = {"daemon": "running", "release_digest": version, "mount": "mounted",
                    "drive": "M:", "mapping_version": 3}
        current = {"daemon": "running", "release_digest": version, "mount": "unmounted", "drive": "M:"}
        good = {"daemon": "running", "release_digest": version, "mount": "mounted",
                "drive": "M:", "mapping_version": 3}
        with patch("daemon.daemon_status", side_effect=[current, good]) as status, \
             patch.object(wi, "_daemon_command", return_value={"ok": True}) as mount:
            wi._restore_daemon(self.root, version, snapshot)
        self.assertEqual(status.call_count, 2)
        mount.assert_called_once_with(self.root, version, "mount")
        for final, code in ((current, "mount_rollback_unverified"),
                            ({**good, "release_digest": "wrong"}, "daemon_rollback_unverified"),
                            ({**good, "drive": "X:"}, "mapping_rollback_unverified")):
            with self.subTest(code=code), patch("daemon.daemon_status", side_effect=[current, final]), \
                 patch.object(wi, "_daemon_command", return_value={"ok": True}):
                with self.assertRaises(wi.InstallFailure) as error:
                    wi._restore_daemon(self.root, version, snapshot)
                self.assertEqual(error.exception.code, code)
        with patch("daemon.daemon_status", return_value={"daemon": "running", "release_digest": "foreign"}), \
             patch("daemon.daemon_stop") as stop:
            with self.assertRaises(wi.InstallFailure) as error:
                wi._restore_daemon(self.root, version, snapshot, candidate_version="d" * 64)
            self.assertEqual(error.exception.code, "daemon_rollback_foreign")
            stop.assert_not_called()

    def test_failed_uninstall_restores_running_mounted_daemon(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            installed = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                   manage_path=False, create_environment=False)
        snapshot = {"daemon": "running", "mount": "mounted", "release_digest": installed["version"], "pid": 101}
        def remove(root, *, dry_run=False):
            if not dry_run:
                raise wi.InstallFailure("registration_failed", "test")
        with patch.object(wi, "_daemon_snapshot", return_value=snapshot), \
             patch.object(wi, "_active_runtime_processes", return_value=False), \
             patch.object(wi, "_remove_owned_registrations", side_effect=remove), \
             patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}), \
             patch.object(wi, "_restore_daemon", return_value=None) as restore:
            with self.assertRaises(wi.InstallFailure):
                wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        restore.assert_called_once_with(self.root, installed["version"], snapshot)
        self.assertEqual(json.loads((self.root / "current.json").read_text())["version"], installed["version"])
        with patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}), \
             patch.object(wi, "_active_runtime_processes", return_value=True):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertEqual(error.exception.code, "runtime_active")
        self.assertTrue(wi._installed_release(self.root))

    def test_uninstall_rename_failure_restores_running_session(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            installed = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                   manage_path=False, create_environment=False)
        snapshot = {"daemon": "running", "mount": "mounted", "release_digest": installed["version"], "pid": 101}
        rename = Path.rename
        def fail_root_rename(path, target):
            if path == self.root:
                raise PermissionError("locked root")
            return rename(path, target)
        with patch.object(wi, "_daemon_snapshot", return_value=snapshot), \
             patch.object(wi, "_active_runtime_processes", return_value=False), \
             patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}), \
             patch.object(wi, "_restore_daemon", return_value=None) as restore, \
             patch.object(Path, "rename", fail_root_rename):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertEqual(error.exception.code, "uninstall_failed")
        restore.assert_called_once_with(self.root, installed["version"], snapshot)
        self.assertTrue(self.root.exists())
        self.assertFalse(wi._journal_path().exists())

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

    def test_failed_upgrade_restores_legacy_task_identity(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        (self.root / "install-id.json").unlink()
        (self.root / "task-fingerprint.json").unlink()
        scheduler.task = fake_task(self.root, enabled=True, description=wi.OWNER)
        self.bundle.write_text("print('new')\n", encoding="utf-8")
        with patch.object(wi, "load_config", return_value={}), \
             patch.object(wi, "_user_path", side_effect=lambda add, _path: (_ for _ in ()).throw(OSError("path failure")) if add else None):
            with self.assertRaises(wi.InstallFailure):
                wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                           manage_path=True, create_environment=False)
        self.assertEqual(wi._task_snapshot(scheduler.task)["description"], wi.OWNER)
        self.assertTrue(scheduler.task.Enabled)
        self.assertFalse((self.root / "install-id.json").exists())

    def test_uninstall_file_removal_reports_partial_state(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
        original_remove = wi.shutil.rmtree
        def fail_remove(path, *args, **kwargs):
            if Path(path).name.startswith(".McClaude-removing-"):
                (Path(path) / "install-id.json").unlink(missing_ok=True)
                (Path(path) / "cleanup-pending").unlink(missing_ok=True)
                raise PermissionError("active file")
            return original_remove(path, *args, **kwargs)
        with patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}), \
             patch.object(wi, "_active_runtime_processes", return_value=False), \
             patch.object(wi.shutil, "rmtree", side_effect=fail_remove):
            with self.assertRaises(wi.InstallFailure) as error:
                wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)
        self.assertEqual(error.exception.code, "cleanup_pending")
        self.assertFalse(self.root.exists())
        with patch.object(wi, "_active_runtime_processes", return_value=False):
            self.assertEqual(wi.uninstall(root=self.root, scheduler=scheduler, manage_path=False)["code"], "already_uninstalled")
        self.assertFalse(any(path.name.startswith(".McClaude-removing-") for path in self.root.parent.iterdir()))

    def test_prepared_install_crash_restores_pointer_and_removes_candidate(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            old = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                             manage_path=False, create_environment=False)
        original = (self.root / "current.json").read_bytes()
        self.bundle.write_text("print('candidate')\n", encoding="utf-8")
        with patch.object(wi, "load_config", return_value={}):
            created = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                 manage_path=False, create_environment=False)
        candidate = created["version"]
        transaction_id = "a" * 32
        wi._save_journal({"operation": "install", "phase": "prepared", "root": str(self.root.resolve()),
                          "transaction_id": transaction_id, "candidate_created_by_transaction": True,
                          "old_version": old["version"], "candidate": candidate, "stage": None,
                          "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None,
                          "files": wi._file_snapshot_json({self.root / "current.json": original})})
        wi._write_proof(self.root, transaction_id, "candidate", self.root / "releases" / candidate,
                        digest=candidate)
        wi._recover_pending(self.root, scheduler)
        self.assertEqual((self.root / "current.json").read_bytes(), original)
        self.assertFalse((self.root / "releases" / candidate).exists())
        self.assertFalse(wi._journal_path().exists())

    def test_preexisting_verified_inactive_candidate_survives_crash_recovery(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            old = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                             manage_path=False, create_environment=False)
            self.bundle.write_text("print('preexisting')\n", encoding="utf-8")
            existing = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                  manage_path=False, create_environment=False)
        old_pointer = json.dumps({"version": old["version"]}).encode()
        (self.root / "current.json").write_bytes(old_pointer)
        wi._save_journal({"operation": "install", "phase": "prepared", "root": str(self.root.resolve()),
                          "old_version": old["version"], "candidate": existing["version"],
                          "candidate_created_by_transaction": False, "stage": None,
                          "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None,
                          "files": wi._file_snapshot_json({self.root / "current.json": old_pointer})})
        wi._recover_pending(self.root, scheduler)
        self.assertTrue((self.root / "releases" / existing["version"]).is_dir())

    def test_corrupt_journal_paths_fail_closed_without_touching_unrelated_directory(self):
        unrelated = self.root.parent / "unrelated"
        unrelated.mkdir()
        sentinel = unrelated / "keep.txt"
        sentinel.write_text("keep", encoding="utf-8")
        base = {"operation": "install", "phase": "prepared", "root": str(self.root.resolve()),
                "candidate": "a" * 64, "candidate_created_by_transaction": True,
                "old_version": None, "stage": None, "task": {"installed": False, "enabled": False},
                "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None, "files": {}}
        cases = (
            {"candidate": str(unrelated)}, {"candidate": "../unrelated"},
            {"candidate": r"..\unrelated"}, {"candidate": r"C:\Windows"},
            {"candidate": r"\\server\share"}, {"stage": "../unrelated"},
            {"stage": str(unrelated)}, {"quarantine": str(unrelated)},
            {"files": {str(sentinel): None}},
        )
        for change in cases:
            with self.subTest(change=change):
                wi._save_journal({**base, **change})
                with self.assertRaises(wi.InstallFailure) as error:
                    wi._recover_pending(self.root, FakeScheduler())
                self.assertEqual(error.exception.code, "recovery_required")
                self.assertEqual(sentinel.read_text(encoding="utf-8"), "keep")
                wi._finish_journal()
        wi._save_journal({"operation": "uninstall", "phase": "cleanup", "root": str(self.root.resolve()),
                          "tombstone": str(unrelated), "files": {}})
        with self.assertRaises(wi.InstallFailure):
            wi._recover_pending(self.root, FakeScheduler())
        self.assertEqual(sentinel.read_text(encoding="utf-8"), "keep")
        wi._finish_journal()

    def test_reparse_candidate_in_journal_is_refused(self):
        candidate = "a" * 64
        path = self.root / "releases" / candidate
        path.parent.mkdir(parents=True)
        path.mkdir()
        wi._save_journal({"operation": "install", "phase": "prepared", "root": str(self.root.resolve()),
                          "candidate": candidate, "old_version": None, "stage": None,
                          "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None, "files": {}})
        original = Path.is_junction
        with patch.object(Path, "is_junction", autospec=True, side_effect=lambda item: item == path or original(item)):
            with self.assertRaises(wi.InstallFailure):
                wi._recover_pending(self.root, FakeScheduler())
        self.assertTrue(path.exists())
        wi._finish_journal()

    def test_symlink_candidate_cannot_escape_recovery_root(self):
        candidate = "d" * 64
        unrelated = self.root.parent / "outside"
        unrelated.mkdir()
        sentinel = unrelated / "keep.txt"
        sentinel.write_text("keep", encoding="utf-8")
        releases = self.root / "releases"
        releases.mkdir(parents=True)
        try:
            (releases / candidate).symlink_to(unrelated, target_is_directory=True)
        except OSError:
            self.skipTest("Creating a directory symlink requires Windows developer privileges")
        wi._save_journal({"operation": "install", "phase": "prepared", "root": str(self.root.resolve()),
                          "candidate": candidate, "old_version": None,
                          "candidate_created_by_transaction": True, "stage": None,
                          "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None, "files": {}})
        with self.assertRaises(wi.InstallFailure):
            wi._recover_pending(self.root, FakeScheduler())
        self.assertEqual(sentinel.read_text(encoding="utf-8"), "keep")
        wi._finish_journal()

    def test_prepared_quarantine_crash_restores_inactive_directory(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            old = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                             manage_path=False, create_environment=False)
            self.bundle.write_text("print('new')\n", encoding="utf-8")
            active = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                manage_path=False, create_environment=False)
        source = self.root / "releases" / old["version"]
        transaction_id = "a" * 32
        quarantine = self.root / "releases" / (".quarantine-" + old["version"] + "-fixture1")
        (source / "quarantine-owner.json").write_text(json.dumps({"transaction_id": transaction_id}))
        source.rename(quarantine)
        current = (self.root / "current.json").read_bytes()
        wi._save_journal({"operation": "install", "phase": "prepared", "root": str(self.root.resolve()),
                          "old_version": active["version"], "candidate": old["version"], "stage": None,
                          "transaction_id": transaction_id, "quarantine": str(quarantine),
                          "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None,
                          "files": wi._file_snapshot_json({self.root / "current.json": current})})
        wi._write_proof(self.root, transaction_id, "quarantine", quarantine,
                        digest=old["version"])
        wi._recover_pending(self.root, scheduler)
        self.assertTrue(source.is_dir())
        self.assertFalse(quarantine.exists())

    def test_partial_quarantine_delete_retries_after_in_tree_marker_is_gone(self):
        candidate = "a" * 64
        transaction_id = "c" * 32
        quarantine = self.root / "releases" / (".quarantine-" + candidate + "-fixture1")
        quarantine.mkdir(parents=True)
        marker = quarantine / "quarantine-owner.json"
        marker.write_text(json.dumps({"transaction_id": transaction_id}))
        wi._save_journal({"operation": "install", "phase": "quarantine_cleanup",
                          "root": str(self.root.resolve()), "transaction_id": transaction_id,
                          "candidate": candidate, "candidate_created_by_transaction": False,
                          "old_version": None, "stage": None, "quarantine": str(quarantine),
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "files": {}})
        wi._write_proof(self.root, transaction_id, "quarantine", quarantine, digest=candidate)
        remove = wi.shutil.rmtree
        failed = False
        def partial_delete(path, *args, **kwargs):
            nonlocal failed
            if Path(path) == quarantine and not failed:
                failed = True
                marker.unlink()
                raise PermissionError("fixture lock")
            return remove(path, *args, **kwargs)
        with patch.object(wi.shutil, "rmtree", side_effect=partial_delete):
            with self.assertRaises(wi.InstallFailure) as error:
                wi._recover_pending(self.root, FakeScheduler())
        self.assertEqual(error.exception.code, "cleanup_pending")
        self.assertTrue(quarantine.exists())
        self.assertTrue(wi._proof_path(transaction_id, "quarantine").exists())
        wi._recover_pending(self.root, FakeScheduler())
        self.assertFalse(quarantine.exists())
        self.assertFalse(wi._journal_path().exists())
        self.assertFalse(wi._proof_path(transaction_id, "quarantine").exists())

    def test_partial_stage_delete_retries_after_in_tree_marker_is_gone(self):
        candidate = "a" * 64
        transaction_id = "d" * 32
        stage = self.root / "releases" / ".stage-fixture1"
        stage.mkdir(parents=True)
        marker = stage / "transaction-owner.json"
        marker.write_text(json.dumps({"transaction_id": transaction_id}))
        wi._save_journal({"operation": "install", "phase": "prepared",
                          "root": str(self.root.resolve()), "transaction_id": transaction_id,
                          "candidate": candidate, "candidate_created_by_transaction": False,
                          "old_version": None, "stage": stage.name,
                          "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None, "files": {}})
        wi._write_proof(self.root, transaction_id, "stage", stage, digest=candidate)
        remove = wi.shutil.rmtree
        failed = False
        def partial_delete(path, *args, **kwargs):
            nonlocal failed
            if Path(path) == stage and not failed:
                failed = True
                marker.unlink()
                raise PermissionError("fixture lock")
            return remove(path, *args, **kwargs)
        with patch.object(wi.shutil, "rmtree", side_effect=partial_delete):
            with self.assertRaises(wi.InstallFailure) as error:
                wi._recover_pending(self.root, FakeScheduler())
        self.assertEqual(error.exception.code, "recovery_required")
        self.assertTrue(stage.exists())
        wi._recover_pending(self.root, FakeScheduler())
        self.assertFalse(stage.exists())
        self.assertFalse(wi._proof_path(transaction_id, "stage").exists())

    def test_empty_stage_created_before_file_id_update_recovers(self):
        candidate = "a" * 64
        transaction_id = "9" * 32
        stage = self.root / "releases" / ".stage-fixture1"
        wi._save_journal({"operation": "install", "phase": "prepared",
                          "root": str(self.root.resolve()), "transaction_id": transaction_id,
                          "candidate": candidate, "candidate_created_by_transaction": False,
                          "old_version": None, "stage": stage.name,
                          "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None, "files": {}})
        wi._write_proof(self.root, transaction_id, "stage", stage, digest=candidate)
        stage.mkdir(parents=True)
        wi._recover_pending(self.root, FakeScheduler())
        self.assertFalse(stage.exists())
        self.assertFalse(wi._journal_path().exists())

    def test_partial_candidate_delete_retries_after_manifest_is_gone(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            old = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                             manage_path=False, create_environment=False)
            old_pointer = (self.root / "current.json").read_bytes()
            self.bundle.write_text("print('candidate')\n", encoding="utf-8")
            candidate = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                   manage_path=False, create_environment=False)["version"]
        transaction_id = "f" * 32
        release = self.root / "releases" / candidate
        wi._save_journal({"operation": "install", "phase": "prepared", "root": str(self.root.resolve()),
                          "transaction_id": transaction_id, "candidate": candidate,
                          "candidate_created_by_transaction": True, "old_version": old["version"],
                          "stage": None, "task": {"installed": False, "enabled": False},
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "path": None,
                          "files": wi._file_snapshot_json({self.root / "current.json": old_pointer})})
        wi._write_proof(self.root, transaction_id, "candidate", release, digest=candidate)
        remove = wi.shutil.rmtree
        failed = False
        def partial_delete(path, *args, **kwargs):
            nonlocal failed
            if Path(path) == release and not failed:
                failed = True
                (release / "manifest.json").unlink()
                raise PermissionError("fixture lock")
            return remove(path, *args, **kwargs)
        with patch.object(wi.shutil, "rmtree", side_effect=partial_delete):
            with self.assertRaises(wi.InstallFailure):
                wi._recover_pending(self.root, scheduler)
        self.assertTrue(release.exists())
        self.assertTrue(wi._proof_path(transaction_id, "candidate").exists())
        wi._recover_pending(self.root, scheduler)
        self.assertFalse(release.exists())
        self.assertFalse(wi._proof_path(transaction_id, "candidate").exists())

    def test_external_proof_corruption_and_target_replacement_fail_closed(self):
        candidate = "a" * 64
        transaction_id = "e" * 32
        quarantine = self.root / "releases" / (".quarantine-" + candidate + "-fixture1")
        quarantine.mkdir(parents=True)
        unrelated = self.root.parent / "outside"
        unrelated.mkdir()
        sentinel = unrelated / "keep.txt"
        sentinel.write_text("keep", encoding="utf-8")
        wi._save_journal({"operation": "install", "phase": "quarantine_cleanup",
                          "root": str(self.root.resolve()), "transaction_id": transaction_id,
                          "candidate": candidate, "candidate_created_by_transaction": False,
                          "old_version": None, "stage": None, "quarantine": str(quarantine),
                          "daemon": {"daemon": "stopped", "mount": "unmounted"}, "files": {}})
        wi._write_proof(self.root, transaction_id, "quarantine", quarantine, digest=candidate)
        proof = wi._proof_path(transaction_id, "quarantine")
        original = proof.read_text(encoding="utf-8")
        corrupted = json.loads(original)
        corrupted["target"] = str(unrelated)
        proof.write_text(json.dumps(corrupted), encoding="utf-8")
        with self.assertRaises(wi.InstallFailure):
            wi._recover_pending(self.root, FakeScheduler())
        self.assertEqual(sentinel.read_text(encoding="utf-8"), "keep")
        proof.write_text(original, encoding="utf-8")
        junction = Path.is_junction
        with patch.object(Path, "is_junction", autospec=True,
                          side_effect=lambda item: item == proof.parent or junction(item)):
            with self.assertRaises(wi.InstallFailure):
                wi._recover_pending(self.root, FakeScheduler())
        self.assertTrue(quarantine.exists())
        moved = quarantine.with_name(quarantine.name + "-old")
        quarantine.rename(moved)
        quarantine.mkdir()
        (quarantine / "replacement.txt").write_text("keep", encoding="utf-8")
        with self.assertRaises(wi.InstallFailure):
            wi._recover_pending(self.root, FakeScheduler())
        self.assertTrue((quarantine / "replacement.txt").is_file())
        self.assertEqual(sentinel.read_text(encoding="utf-8"), "keep")

    def test_install_resumes_partial_uninstall_tombstone(self):
        scheduler = FakeScheduler()
        with patch.object(wi, "load_config", return_value={}):
            wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                       manage_path=False, create_environment=False)
            transaction_id = "b" * 32
            tombstone = self.root.parent / (".McClaude-removing-" + transaction_id)
            for attempt in range(50):
                try:
                    self.root.rename(tombstone)
                    break
                except PermissionError:
                    if attempt == 49:
                        raise
                    time.sleep(0.02)
            wi._save_journal({"operation": "uninstall", "phase": "cleanup", "root": str(self.root.resolve()),
                              "transaction_id": transaction_id, "tombstone": str(tombstone),
                              "daemon": {"daemon": "stopped", "mount": "unmounted"}})
            wi._write_proof(self.root, transaction_id, "tombstone", tombstone)
            repaired = wi.install(enable_autostart=False, root=self.root, scheduler=scheduler,
                                  manage_path=False, create_environment=False)
        self.assertTrue(repaired["ok"])
        self.assertTrue(self.root.exists())
        self.assertFalse(tombstone.exists())
        self.assertFalse(wi._journal_path().exists())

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

    def test_legacy_mcp_adoption_requires_full_known_identity(self):
        import installer
        config = {"api_url": "https://relay.example", "token": "test-secret"}
        js = self.root.parent / "config" / "mcp-server.mjs"
        js.parent.mkdir()
        js.write_text("// known bundle\n", encoding="utf-8")
        node = self.root.parent / "node.exe"
        node.touch()
        entry = {"type": "stdio", "command": str(node), "args": [str(js)],
                 "env": {"MCCLAUDE_URL": config["api_url"], "MCCLAUDE_TOKEN": config["token"]}}
        claude = self.root.parent / ".claude.json"
        claude.write_text(json.dumps({"mcpServers": {"mcclaude": entry}}), encoding="utf-8")
        with patch.object(installer, "_get_mcp_js_path", return_value=js), \
             patch.object(wi, "_known_js_hashes", return_value={wi._sha(js)}), \
             patch.object(wi.shutil, "which", return_value=str(node)):
            self.assertEqual(wi._owned_registrations(self.root, config, ["claude"]), {})
            other_node = self.root.parent / "other" / "node.exe"
            other_node.parent.mkdir()
            other_node.touch()
            entry["command"] = str(other_node)
            claude.write_text(json.dumps({"mcpServers": {"mcclaude": entry}}), encoding="utf-8")
            with self.assertRaises(wi.InstallFailure):
                wi._owned_registrations(self.root, config, ["claude"])
            entry["command"] = "foreign.exe"
            claude.write_text(json.dumps({"mcpServers": {"mcclaude": entry}}), encoding="utf-8")
            with self.assertRaises(wi.InstallFailure) as error:
                wi._owned_registrations(self.root, config, ["claude"])
            self.assertEqual(error.exception.code, "foreign_registration")

    def test_legacy_codex_enabled_is_narrowly_adopted_and_fully_owned(self):
        import installer
        config = {"api_url": "https://relay.example", "token": "test-secret",
                  "agents": ["codex"], "codex_home": str(self.root.parent / "codex")}
        js = wi.CONFIG_DIR / "mcp-server.mjs"
        js.parent.mkdir(parents=True, exist_ok=True)
        js.write_text("// known bundle\n", encoding="utf-8")
        node = self.root.parent / "node.exe"
        node.touch()
        codex = Path(config["codex_home"]) / "config.toml"
        codex.parent.mkdir()
        entry = {"command": str(node), "args": [str(js)],
                 "env": {"MCCLAUDE_URL": config["api_url"], "MCCLAUDE_TOKEN": config["token"]}}
        def write_entry(value):
            codex.write_text(tomlkit.dumps({"mcp_servers": {"mcclaude": value}}), encoding="utf-8")
        # setUp simulates win32 on other hosts. Use a real local temp file there
        # without asking the simulated platform for Windows-only ACL modules.
        if os.name != "nt":
            temp = patch.object(installer, "_private_json_temp", side_effect=lambda parent: tempfile.mkstemp(dir=parent))
            temp.start()
            self.addCleanup(temp.stop)
        with patch.object(installer, "CONFIG_DIR", wi.CONFIG_DIR), \
             patch.object(installer, "private_directory", side_effect=lambda path: path.mkdir(parents=True, exist_ok=True)), \
             patch.object(installer, "write_private_json", side_effect=lambda path, data: wi._atomic_text(path, json.dumps(data))), \
             patch.object(installer, "_get_mcp_js_path", return_value=js), \
             patch.object(wi, "_known_js_hashes", return_value={wi._sha(js)}), \
             patch.object(wi.shutil, "which", return_value=str(node)), \
             patch.object(wi, "load_config", return_value=config), \
             patch.object(installer.install_mcp_server, "_embedded_js", "// known bundle\n", create=True):
            for value, code in (({**entry, "enabled": True}, None),
                                ({**entry, "enabled": False}, "registration_disabled"),
                                ({**entry, "enabled": "true"}, "foreign_registration"),
                                ({**entry, "enabled": 1}, "foreign_registration"),
                                ({**entry, "enabled": True, "other": "keep"}, "foreign_registration")):
                write_entry(value)
                if code is None:
                    self.assertEqual(wi._owned_registrations(self.root, config, ["codex"]), {})
                else:
                    with self.assertRaises(wi.InstallFailure) as error:
                        wi._owned_registrations(self.root, config, ["codex"])
                    self.assertEqual(error.exception.code, code)
            write_entry({**entry, "enabled": True})
            result = wi.install(enable_autostart=False, root=self.root, scheduler=FakeScheduler(),
                                manage_path=False, create_environment=False)
            self.assertTrue(result["ok"])
            owned = json.loads((wi.CONFIG_DIR / "mcp-ownership.json").read_text(encoding="utf-8"))["codex"]
            self.assertEqual(owned["enabled"], True)
            self.assertEqual(owned, wi._registration_entry("codex", config))
            changed = {**owned, "enabled": False}
            write_entry(changed)
            with patch("daemon.daemon_stop") as stop:
                with self.assertRaises(wi.InstallFailure) as error:
                    wi.uninstall(root=self.root, scheduler=FakeScheduler(), manage_path=False)
                self.assertEqual(error.exception.code, "foreign_registration")
                stop.assert_not_called()
            write_entry(owned)
            with patch("daemon.daemon_stop", return_value={"daemon": "stopped", "mount": "unmounted"}):
                removed = wi.uninstall(root=self.root, scheduler=FakeScheduler(), manage_path=False)
            self.assertTrue(removed["ok"])
            self.assertIsNone(wi._registration_entry("codex", config))

    def test_codex_enabled_adoption_rolls_back_exact_registration(self):
        import installer
        config = {"api_url": "https://relay.example", "token": "test-secret",
                  "agents": ["codex"], "codex_home": str(self.root.parent / "codex")}
        js = wi.CONFIG_DIR / "mcp-server.mjs"
        js.parent.mkdir(parents=True, exist_ok=True)
        js.write_text("// known bundle\n", encoding="utf-8")
        node = self.root.parent / "node.exe"
        node.touch()
        codex = Path(config["codex_home"]) / "config.toml"
        codex.parent.mkdir()
        entry = {"command": str(node), "args": [str(js)], "enabled": True,
                 "env": {"MCCLAUDE_URL": config["api_url"], "MCCLAUDE_TOKEN": config["token"]}}
        codex.write_text(tomlkit.dumps({"mcp_servers": {"mcclaude": entry}}), encoding="utf-8")
        previous = codex.read_bytes()
        def path_failure(add, _path):
            if add:
                raise OSError("fixture PATH failure")
        with patch.object(installer, "CONFIG_DIR", wi.CONFIG_DIR), \
             patch.object(installer, "private_directory", side_effect=lambda path: path.mkdir(parents=True, exist_ok=True)), \
             patch.object(installer, "write_private_json", side_effect=lambda path, data: wi._atomic_text(path, json.dumps(data))), \
             patch.object(installer, "_get_mcp_js_path", return_value=js), \
             patch.object(wi, "_known_js_hashes", return_value={wi._sha(js)}), \
             patch.object(wi.shutil, "which", return_value=str(node)), \
             patch.object(wi, "load_config", return_value=config), \
             patch.object(installer.install_mcp_server, "_embedded_js", "// known bundle\n", create=True), \
             patch.object(wi, "_user_path", side_effect=path_failure):
            with self.assertRaises(wi.InstallFailure):
                wi.install(enable_autostart=False, root=self.root, scheduler=FakeScheduler(),
                           manage_path=True, create_environment=False)
        self.assertEqual(codex.read_bytes(), previous)
        self.assertFalse((wi.CONFIG_DIR / "mcp-ownership.json").exists())
        self.assertFalse((self.root / "current.json").exists())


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

        with patch.object(tui, "_WINDOWS_LOGIN", True), patch.object(tui, "autostart", side_effect=fake_autostart):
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
