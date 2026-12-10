"""Disposable real venv release test; no registry, task or drive access."""

import os
import sys
import tempfile
import time
import secrets
from pathlib import Path
from unittest.mock import patch

root = Path(__file__).resolve().parents[1]
with tempfile.TemporaryDirectory(prefix="mcclaude-install-smoke-") as temporary:
    scratch = Path(temporary)
    os.environ["MCCLAUDE_CONFIG_DIR"] = str(scratch / "config")
    os.environ["CODEX_HOME"] = str(scratch / "codex")
    sys.path.insert(0, str(root / "user-client"))
    import windows_install as wi
    from config import save_config
    save_config({"api_url": "http://127.0.0.1:1", "token": secrets.token_hex(24), "agents": []})

    class FakeScheduler:
        task = None
        def get(self):
            return self.task
        def register(self, install_root):
            raise AssertionError("This fixture uses no task")
        def delete(self):
            raise AssertionError("This fixture uses no task")

    bundle = root / "dist" / "mcclaude.py"
    lock = root / "dist" / "locks" / wi._lock_name()
    install_root = scratch / "McClaude"
    with patch.object(Path, "home", return_value=scratch), \
         patch.object(wi, "_source_bundle", return_value=(bundle, lock)), \
         patch.object(wi, "_active_runtime_processes", return_value=False):
        first = wi.install(enable_autostart=False, root=install_root,
                           scheduler=FakeScheduler(), manage_path=False)
        second = wi.install(enable_autostart=False, root=install_root,
                            scheduler=FakeScheduler(), manage_path=False)
        assert first["version"] == second["version"]
        assert wi._installed_release(install_root)
        started = wi._daemon_command(install_root, first["version"], "start")
        old_pid = started["pid"]
        assert wi._daemon_command(install_root, first["version"], "status")["release_digest"] == first["version"]
        upgrade_bundle = scratch / "upgrade-mcclaude.py"
        upgrade_bundle.write_bytes(bundle.read_bytes() + b"\n# disposable upgrade fixture\n")
        with patch.object(wi, "_source_bundle", return_value=(upgrade_bundle, lock)):
            upgraded = wi.install(enable_autostart=False, root=install_root,
                                  scheduler=FakeScheduler(), manage_path=False)
        assert upgraded["version"] != first["version"]
        new_status = wi._daemon_command(install_root, upgraded["version"], "status")
        assert new_status["release_digest"] == upgraded["version"] and new_status["pid"] != old_pid
        assert (install_root / "releases" / first["version"] / "mcclaude.py").is_file()
        assert wi._installed_release(install_root)
        assert wi._daemon_command(install_root, upgraded["version"], "status")["release_digest"] == upgraded["version"]
        failing_bundle = scratch / "failing-cutover.py"
        failing_bundle.write_bytes(upgrade_bundle.read_bytes() + b"\n# cutover failure fixture\n")
        failing_digest = wi.hashlib.sha256(failing_bundle.read_bytes() + lock.read_bytes()).hexdigest()
        real_start = wi._start_release_daemon
        def fail_candidate(root_path, version, previous):
            if version == failing_digest:
                raise wi.InstallFailure("daemon_cutover_failed", "disposable candidate rejected")
            return real_start(root_path, version, previous)
        with patch.object(wi, "_source_bundle", return_value=(failing_bundle, lock)), \
             patch.object(wi, "_start_release_daemon", side_effect=fail_candidate):
            try:
                wi.install(enable_autostart=False, root=install_root,
                           scheduler=FakeScheduler(), manage_path=False)
            except wi.InstallFailure as error:
                assert error.code == "daemon_cutover_failed", error.code
            else:
                raise AssertionError("candidate cutover failure was ignored")
        rolled_back = wi._daemon_command(install_root, upgraded["version"], "status")
        assert rolled_back["release_digest"] == upgraded["version"]
        assert rolled_back["pid"] != new_status["pid"]
        assert not (install_root / "releases" / failing_digest).exists()
        bad_lock = scratch / "bad-requirements.lock"
        bad_lock.write_text(lock.read_text(encoding="utf-8").replace("--hash=sha256:", "--hash=sha256:" + "0" * 64 + " # ", 1), encoding="utf-8")
        with patch.object(wi, "_source_bundle", return_value=(upgrade_bundle, bad_lock)):
            try:
                wi.install(enable_autostart=False, root=install_root,
                           scheduler=FakeScheduler(), manage_path=False)
            except wi.InstallFailure as error:
                assert error.code in {"dependencies_failed", "release_unverified"}, error.code
            else:
                raise AssertionError("corrupt wheel hash was accepted")
        assert wi._installed_release(install_root)
        assert (install_root / "releases" / first["version"] / "mcclaude.py").is_file()
        deadline = time.monotonic() + 30
        while True:
            try:
                removed = wi.uninstall(root=install_root, scheduler=FakeScheduler(), manage_path=False)
                break
            except wi.InstallFailure as error:
                if error.code != "cleanup_pending" or time.monotonic() >= deadline:
                    raise
                time.sleep(0.2)
        assert removed["ok"] and not install_root.exists()
        print("PASS disposable hidden daemon PID/digest cutover, failed-start rollback, corrupt lock rollback and uninstall; no drive created")
