"""Installer and Scheduler contracts; never accesses the live task or registry."""

import json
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

    def register(self, root):
        self.registers += 1
        self.task = fake_task(root)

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
        for item in (platform, user, private):
            item.start()
            self.addCleanup(item.stop)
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
        version = "0" * 16
        release = self.root / "versions" / version
        release.mkdir(parents=True)
        (release / "mcclaude.py").touch()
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
        self.assertEqual(len(list((self.root / "versions").iterdir())), 1)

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
        with patch.dict(sys.modules, {"winreg": registry}), \
             patch("ctypes.windll.user32.SendMessageTimeoutW", return_value=0):
            wi._user_path(True, self.root / "bin")
            wi._user_path(True, self.root / "bin")
            self.assertEqual(value["Path"][0].split(";")[:2], [r"C:\Tools", r"C:\Another"])
            self.assertEqual(value["Path"][0].count(str(self.root / "bin")), 1)
            wi._user_path(False, self.root / "bin")
            self.assertEqual(value["Path"][0], r"C:\Tools;C:\Another")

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
