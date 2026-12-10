"""Per-user Windows installation and logon bootstrap.

No functions in this module change the machine until called explicitly.  The
Scheduler adapter is deliberately small so ownership checks can be tested
without registering a real task.
"""

from __future__ import annotations

import hashlib
import base64
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import venv
import struct
import platform
from contextlib import contextmanager
from functools import wraps
from pathlib import Path

from config import CONFIG_DIR, ConfigError, load_config, private_directory, write_private_json, _protect_windows_path

TASK_NAME = "org.mcclaude.client.logon"
OWNER = "org.mcclaude.client"
LAUNCHER = '''"""Stable McClaude entry point. Contains no configuration or credentials."""
import json
import os
import subprocess
import sys
from pathlib import Path
root = Path(__file__).resolve().parent
manifest = json.loads((root / "current.json").read_text(encoding="utf-8"))
version = manifest["version"]
if len(version) != 64 or any(c not in "0123456789abcdef" for c in version):
    raise SystemExit("McClaude installation needs repair")
release = root / "releases" / version
entry = release / "mcclaude.py"
python = release / "venv" / "Scripts" / ("pythonw.exe" if sys.argv[1:2] == ["_login"] else "python.exe")
if not entry.is_file() or not python.is_file():
    raise SystemExit("McClaude installation needs repair")
args = [str(python), str(entry), *sys.argv[1:]]
environment = os.environ.copy()
if sys.argv[1:2] == ["uninstall"]:
    environment["MCCLAUDE_DEFER_CLEANUP"] = "1"
if sys.argv[1:2] == ["_login"]:
    environment["MCCLAUDE_INSTALLED_BOOTSTRAP"] = "1"
code = subprocess.call(args, env=environment, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0) if sys.argv[1:2] == ["_login"] else 0)
if code == 0 and (root / "cleanup-pending").is_file():
    pending = json.loads((root / "cleanup-pending").read_text(encoding="utf-8"))
    cleanup = r"""import ctypes,json,os,re,shutil,sys,time
from pathlib import Path
p=int(sys.argv[1]); r=Path(sys.argv[2]); t=Path(sys.argv[3]); j=Path(sys.argv[4])
config=Path(os.environ["MCCLAUDE_CONFIG_DIR"]).resolve() if os.environ.get("MCCLAUDE_CONFIG_DIR") else Path(os.environ["APPDATA"])/"mcclaude"
if j != config/"install-transaction.json" or j.is_symlink() or j.is_junction(): sys.exit(2)
doc=json.loads(j.read_text(encoding="utf-8")); tx=doc.get("transaction_id")
if (not isinstance(tx,str) or not re.fullmatch(r"[0-9a-f]{32}",tx)
    or doc.get("schema")!=1 or doc.get("operation")!="uninstall" or doc.get("phase")!="cleanup"
    or doc.get("root")!=str(r.resolve()) or doc.get("tombstone")!=str(t)
    or t.parent.resolve()!=r.parent.resolve() or t.name!=".McClaude-removing-"+tx): sys.exit(2)
proof_path=config/"transactions"/tx/"tombstone.json"
base=config/"transactions"
if (base.is_symlink() or base.is_junction() or proof_path.parent.is_symlink()
    or proof_path.parent.is_junction() or proof_path.parent.resolve().parent!=base.resolve()
    or proof_path.is_symlink() or proof_path.is_junction()): sys.exit(2)
proof=json.loads(proof_path.read_text(encoding="utf-8"))
if (proof.get("schema")!=1 or proof.get("transaction_id")!=tx or proof.get("kind")!="tombstone"
    or proof.get("root")!=str(r.resolve()) or proof.get("target")!=str(t)
    or proof.get("name")!=t.name or proof.get("digest") is not None
    or proof.get("file_id") is None): sys.exit(2)
k=ctypes.windll.kernel32; h=k.OpenProcess(0x00100000,False,p)
k.WaitForSingleObject(h,30000) if h else None
k.CloseHandle(h) if h else None
for attempt in range(150):
    try:
        if r.exists() and t.exists(): sys.exit(2)
        target=r if r.exists() else t
        if target.exists() and (target.is_symlink() or target.is_junction()
                                or target.stat().st_ino!=proof["file_id"]): sys.exit(2)
        if r.exists(): r.rename(t)
        if t.exists(): shutil.rmtree(t)
        if not r.exists() and not t.exists():
            j.unlink(missing_ok=True); proof_path.unlink(missing_ok=True); proof_path.parent.rmdir()
            for directory in (config/"transactions").iterdir():
                if not directory.is_dir() or directory.is_symlink() or directory.is_junction() or not re.fullmatch(r"[0-9a-f]{32}",directory.name): continue
                for item in directory.glob("*.json"):
                    try:
                        record=json.loads(item.read_text(encoding="utf-8"))
                        if record.get("root")==str(r.resolve()) and not Path(record["target"]).exists(): item.unlink()
                    except (OSError,ValueError,TypeError,KeyError): pass
                if not any(directory.iterdir()): directory.rmdir()
            sys.exit(0)
    except OSError:
        time.sleep(.2)
sys.exit(1)
"""
    try:
        subprocess.Popen([sys._base_executable, "-c", cleanup, str(os.getpid()), str(root),
                          pending["tombstone"], pending["journal"]],
                         stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except OSError:
        raise SystemExit("McClaude cleanup could not start; run uninstall from a portable bundle")
raise SystemExit(code)
'''


class InstallFailure(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


def install_root() -> Path:
    local = os.environ.get("LOCALAPPDATA")
    if not local:
        raise InstallFailure("data_access", "LOCALAPPDATA is unavailable.")
    return Path(local) / "McClaude"


def _paths(root: Path) -> tuple[Path, Path, Path]:
    return root / "bootstrap" / "Scripts" / "python.exe", root / "bootstrap" / "Scripts" / "pythonw.exe", root / "launcher.py"


def _release_paths(root: Path, version: str) -> tuple[Path, Path, Path]:
    release = root / "releases" / version
    return release / "venv" / "Scripts" / "python.exe", release / "venv" / "Scripts" / "pythonw.exe", release / "mcclaude.py"


def _action(root: Path) -> tuple[str, str, str]:
    _, pythonw, launcher = _paths(root)
    return str(pythonw), f'"{launcher}" _login', str(root)


def _task_snapshot(task) -> dict:
    definition = task.Definition
    actions = definition.Actions
    triggers = definition.Triggers
    action = actions.Item(1) if actions.Count == 1 else None
    trigger = triggers.Item(1) if triggers.Count == 1 else None
    return {
        "enabled": bool(task.Enabled), "description": str(definition.RegistrationInfo.Description),
        "action_count": int(actions.Count), "trigger_count": int(triggers.Count),
        "path": str(action.Path) if action else "", "arguments": str(action.Arguments) if action else "",
        "working_directory": str(action.WorkingDirectory) if action else "",
        "action_type": int(action.Type) if action else -1,
        "trigger_type": int(trigger.Type) if trigger else -1,
        "trigger_user": str(trigger.UserId) if trigger else "",
        "principal_user": str(definition.Principal.UserId),
        "logon_type": int(definition.Principal.LogonType),
        "run_level": int(definition.Principal.RunLevel),
        "hidden": bool(definition.Settings.Hidden),
        "multiple_instances": int(definition.Settings.MultipleInstances),
        "execution_time_limit": str(definition.Settings.ExecutionTimeLimit),
        "battery_allowed": not bool(definition.Settings.DisallowStartIfOnBatteries),
        "continue_on_battery": not bool(definition.Settings.StopIfGoingOnBatteries),
        "start_when_available": bool(definition.Settings.StartWhenAvailable),
        "network_required": bool(definition.Settings.RunOnlyIfNetworkAvailable),
    }


def _task_description(root: Path) -> str:
    path = root / "install-id.json"
    if not path.is_file():
        return OWNER
    try:
        identity = json.loads(path.read_text(encoding="utf-8"))["identity"]
        if len(identity) == 64 and all(char in "0123456789abcdef" for char in identity):
            return OWNER + ":" + identity
    except (OSError, ValueError, KeyError, TypeError):
        pass
    raise InstallFailure("install_identity_corrupt", "The private installation identity needs repair.")


def _ensure_install_identity(root: Path) -> bool:
    if (root / "install-id.json").exists():
        _task_description(root)
        return False
    _atomic_text(root / "install-id.json", json.dumps({"identity": secrets.token_hex(32)}) + "\n")
    return True


def _expected_task_fingerprint(root: Path) -> dict:
    path, arguments, working = _action(root)
    return {"description": _task_description(root), "path": path, "arguments": arguments,
            "working_directory": working, "user_sid": _user_id(), "action_type": 0,
            "trigger_type": 9, "logon_type": 3, "run_level": 0, "hidden": True,
            "multiple_instances": 2, "execution_time_limit": "PT2M",
            "battery_allowed": True, "continue_on_battery": True,
            "start_when_available": True, "network_required": False}


def _verify_task_fingerprint(root: Path) -> None:
    path = root / "task-fingerprint.json"
    if path.is_file():
        try:
            if json.loads(path.read_text(encoding="utf-8")) == _expected_task_fingerprint(root):
                return
        except (OSError, ValueError, TypeError):
            pass
        raise InstallFailure("task_fingerprint_corrupt", "The private task fingerprint needs repair.")


def _user_id() -> str:
    import win32api
    import win32security
    token = win32security.OpenProcessToken(win32api.GetCurrentProcess(), 8)
    try:
        return win32security.ConvertSidToStringSid(win32security.GetTokenInformation(token, 1)[0])
    finally:
        token.Close()


class Scheduler:
    def __init__(self, task_name: str = TASK_NAME):
        import win32com.client
        self.task_name = task_name
        self.service = win32com.client.Dispatch("Schedule.Service")
        self.service.Connect()
        self.folder = self.service.GetFolder("\\")

    def get(self):
        try:
            return self.folder.GetTask(self.task_name)
        except Exception as exc:
            if _scheduler_task_missing(exc):
                return None
            raise

    def register(self, root: Path, *, enabled: bool = True, trigger: bool = True):
        definition = self.service.NewTask(0)
        definition.RegistrationInfo.Description = _task_description(root)
        definition.Settings.Enabled = enabled
        definition.Settings.Hidden = True
        definition.Settings.StartWhenAvailable = True
        definition.Settings.ExecutionTimeLimit = "PT2M"
        definition.Settings.MultipleInstances = 2  # ignore a second login invocation
        definition.Settings.DisallowStartIfOnBatteries = False
        definition.Settings.StopIfGoingOnBatteries = False
        definition.Settings.RunOnlyIfNetworkAvailable = False
        definition.Principal.UserId = _user_id()
        definition.Principal.LogonType = 3  # interactive token; no stored password
        definition.Principal.RunLevel = 0  # least privilege
        if trigger:
            logon = definition.Triggers.Create(9)  # logon
            logon.UserId = _user_id()
        action = definition.Actions.Create(0)  # Exec
        action.Path, action.Arguments, action.WorkingDirectory = _action(root)
        self.folder.RegisterTaskDefinition(self.task_name, definition, 2, "", "", 3)

    def delete(self):
        self.folder.DeleteTask(self.task_name, 0)


def _scheduler_task_missing(exc: Exception) -> bool:
    """Task Scheduler may wrap ERROR_FILE_NOT_FOUND in DISP_E_EXCEPTION."""
    def code(value):
        try:
            return int(value) & 0xFFFFFFFF
        except (TypeError, ValueError):
            return None

    outer = code(getattr(exc, "hresult", None))
    if outer is None and exc.args:
        outer = code(exc.args[0])
    missing = {0x80070002, 0x80070003}
    if outer in missing:
        return True
    if outer != 0x80020009:  # DISP_E_EXCEPTION
        return False
    info = getattr(exc, "excepinfo", None)
    if info is None and len(exc.args) > 2:
        info = exc.args[2]
    return isinstance(info, (tuple, list)) and len(info) > 5 and code(info[5]) in missing


def _owned(snapshot: dict, root: Path) -> bool:
    _verify_task_fingerprint(root)
    path, arguments, working = _action(root)
    norm = lambda value: os.path.normcase(os.path.normpath(value))
    expected_description = _task_description(root)
    legacy = snapshot["description"] == OWNER and expected_description != OWNER and _installed_release(root)
    return ((snapshot["description"] == expected_description or legacy)
            and snapshot.get("action_count") == 1 and snapshot.get("trigger_count") == 1
            and snapshot["action_type"] == 0
            and norm(snapshot["path"]) == norm(path) and snapshot["arguments"] == arguments
            and norm(snapshot["working_directory"]) == norm(working)
            and snapshot["trigger_type"] == 9 and _same_user(snapshot["trigger_user"])
            and _same_user(snapshot["principal_user"]) and snapshot["logon_type"] == 3
            and snapshot["run_level"] == 0 and snapshot["hidden"]
            and snapshot.get("multiple_instances") == 2
            and snapshot.get("execution_time_limit") == "PT2M"
            and snapshot.get("battery_allowed") is True
            and snapshot.get("continue_on_battery") is True
            and snapshot.get("start_when_available") is True
            and snapshot.get("network_required") is False)


def _same_user(value: str) -> bool:
    if value == _user_id():
        return True
    try:
        import win32security
        sid, _, _ = win32security.LookupAccountName(None, value)
        return win32security.ConvertSidToStringSid(sid) == _user_id()
    except Exception:
        return False


def autostart(action: str, *, root: Path | None = None, scheduler=None, staged: bool = False) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Windows logon autostart is supported only on Windows.")
    root = root or install_root()
    pending_code = None
    if action == "status":
        transaction = _read_journal(root)
        if transaction and transaction.get("phase") == "cleanup":
            return {"ok": True, "enabled": False, "installed": False, "code": "cleanup_pending"}
        if transaction and transaction.get("phase") == "prepared":
            return {"ok": True, "enabled": False, "installed": False, "code": "recovery_required"}
        if transaction and transaction.get("phase") == "quarantine_cleanup":
            pending_code = "quarantine_cleanup_pending"
    try:
        scheduler = scheduler or Scheduler()
        task = scheduler.get()
        snapshot = _task_snapshot(task) if task else None
        if snapshot and not _owned(snapshot, root):
            raise InstallFailure("foreign_task", "A different task uses the McClaude logon task name. Review it in Task Scheduler.")
        if action == "status":
            valid = _installed_release(root)
            last_bootstrap = None
            try:
                diagnostic = json.loads((root / "bootstrap-status.json").read_text(encoding="utf-8"))
                if diagnostic.get("code") in {"mounted", "invalid_config", "config_required", "relay_unavailable",
                                              "relay_timeout", "drive_conflict", "startup_timeout", "busy",
                                              "data_access", "bootstrap_failed"}:
                    last_bootstrap = {"code": diagnostic["code"], "ok": bool(diagnostic.get("ok"))}
            except (OSError, ValueError, TypeError, AttributeError):
                pass
            return {"ok": True, "enabled": bool(snapshot and snapshot["enabled"]),
                    "installed": bool(snapshot), "snapshot": snapshot, "last_bootstrap": last_bootstrap,
                    "code": pending_code or ("stale_install" if snapshot and not valid else
                    "enabled" if snapshot and snapshot["enabled"] else "disabled")}
        if action == "disable":
            if task:
                fresh = scheduler.get()
                if not fresh or _task_snapshot(fresh) != snapshot or not _owned(_task_snapshot(fresh), root):
                    raise InstallFailure("task_changed", "The McClaude logon task changed before disable; inspect it in Task Scheduler.")
                scheduler.delete()
                if scheduler.get() is not None:
                    raise InstallFailure("task_changed", "The McClaude logon task changed during disable; inspect it in Task Scheduler.")
            return {"ok": True, "enabled": False, "code": "disabled"}
        if action != "enable":
            raise ValueError(action)
        if not (all(path.is_file() for path in _paths(root)) if staged else _installed_release(root)):
            raise InstallFailure("not_installed", "Install McClaude before enabling logon autostart.")
        if snapshot and not snapshot["enabled"]:
            fresh = scheduler.get()
            if not fresh or _task_snapshot(fresh) != snapshot or not _owned(_task_snapshot(fresh), root):
                raise InstallFailure("task_changed", "The McClaude logon task changed before enable; inspect it in Task Scheduler.")
            fresh.Enabled = True
        elif not snapshot:
            if scheduler.get() is not None:
                raise InstallFailure("task_changed", "A task appeared under the McClaude name before registration.")
            scheduler.register(root)
        verified = scheduler.get()
        if not verified or not _owned(_task_snapshot(verified), root) or not verified.Enabled:
            raise InstallFailure("task_unverified", "Could not verify the McClaude logon task.")
        return {"ok": True, "enabled": True, "code": "enabled"}
    except InstallFailure:
        raise
    except Exception:
        raise InstallFailure("scheduler_unavailable", "Could not access Windows Task Scheduler. Check the service and retry.") from None


def _restore_task_state(state: dict, root: Path, scheduler) -> None:
    original = state.get("snapshot") or {}
    if state.get("installed") and original.get("description") == OWNER and _task_description(root) != OWNER:
        scheduler = scheduler or Scheduler()
        current = scheduler.get()
        if current:
            if not _owned(_task_snapshot(current), root):
                raise InstallFailure("foreign_task", "The McClaude task changed during rollback.")
            scheduler.delete()
        (root / "install-id.json").unlink(missing_ok=True)
        (root / "task-fingerprint.json").unlink(missing_ok=True)
    if not state["installed"]:
        autostart("disable", root=root, scheduler=scheduler)
    elif state["enabled"]:
        autostart("enable", root=root, scheduler=scheduler, staged=True)
    else:
        scheduler = scheduler or Scheduler()
        task = scheduler.get()
        if task:
            if not _owned(_task_snapshot(task), root):
                raise InstallFailure("foreign_task", "The McClaude logon task changed during rollback.")
            task.Enabled = False
        else:
            scheduler.register(root, enabled=False)
        verified = scheduler.get()
        if not verified or not _owned(_task_snapshot(verified), root) or verified.Enabled:
            raise InstallFailure("rollback_task_failed", "Could not restore the disabled McClaude task.")


def _atomic_text(path: Path, value: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", newline="", dir=path.parent, delete=False) as handle:
        temporary = Path(handle.name)
        handle.write(value)
    try:
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def _installed_release(root: Path) -> bool:
    try:
        version = json.loads((root / "current.json").read_text(encoding="utf-8"))["version"]
        return (isinstance(version, str) and len(version) == 64
                and all(character in "0123456789abcdef" for character in version)
                and _verify_release(root / "releases" / version, version, runtime=False, acl=False)
                and all(path.is_file() for path in _paths(root)))
    except (OSError, ValueError, KeyError, TypeError):
        return False


def _owned_install_root(root: Path) -> bool:
    try:
        version = json.loads((root / "current.json").read_text(encoding="utf-8"))["version"]
        return (isinstance(version, str) and len(version) == 64
                and all(character in "0123456789abcdef" for character in version)
                and (root / "launcher.py").read_text(encoding="utf-8") == LAUNCHER
                and (root / "releases").is_dir() and not (root / "releases").is_symlink()
                and not (root / "releases").is_junction())
    except (OSError, ValueError, KeyError, TypeError):
        return False


def _source_bundle() -> tuple[Path, Path]:
    _check_interpreter()
    source = Path(__file__).resolve()
    if source.name == "mcclaude.py":
        return source, source.parent / "locks" / _lock_name()
    repo = source.parent.parent
    bundle = repo / "dist" / "mcclaude.py"
    requirements = repo / "dist" / "locks" / _lock_name()
    result = subprocess.run([sys.executable, str(repo / "build.py")], cwd=repo,
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if result.returncode:
        raise InstallFailure("build_failed", "Could not build the portable McClaude bundle.")
    return bundle, requirements


def _lock_name() -> str:
    return f"win-amd64-cp{sys.version_info.major}{sys.version_info.minor}.txt"


def _check_interpreter() -> None:
    if sys.version_info[:2] not in {(3, 12), (3, 13), (3, 14)} or struct.calcsize("P") != 8 or platform.machine().lower() not in {"amd64", "x86_64"}:
        raise InstallFailure("unsupported_python", "Use 64-bit CPython 3.12, 3.13 or 3.14 for the Windows installer.")


def _sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _dependency_files(release: Path) -> dict[str, str]:
    result = {}
    ignored = {"mcclaude.py", "requirements.lock", "manifest.json", "dependency-manifest.json", "transaction-owner.json"}
    for folder, dirs, files in os.walk(release, followlinks=False):
        directory = Path(folder)
        for name in dirs:
            path = directory / name
            if path.is_symlink() or path.is_junction():
                raise ValueError("unexpected release link")
        dirs[:] = [name for name in dirs if name != "__pycache__"]
        for name in files:
            if name in ignored and directory == release or name.endswith(".pyc"):
                continue
            path = directory / name
            if path.is_symlink() or path.is_junction() or not path.is_file():
                raise ValueError("unexpected release file type")
            result[path.relative_to(release).as_posix()] = _sha(path)
    return dict(sorted(result.items()))


def _run_verify(python: Path, release: Path, *, imports: bool) -> bool:
    script = ("import json,sys; " +
              ("import textual,requests,cryptography,wsgidav,cheroot,tomlkit,win32com.client; " if imports else "") +
              "print(json.dumps({'prefix':sys.prefix,'version':list(sys.version_info[:2]),'bits':__import__('struct').calcsize('P')*8}))")
    safe_env = {key: value for key, value in os.environ.items()
                if key.upper() not in {"MCCLAUDE_TOKEN", "MCCLAUDE_URL", "PYTHONPATH", "PYTHONHOME"}}
    try:
        result = subprocess.run([str(python), "-I", "-c", script], capture_output=True, text=True,
                                timeout=25, env=safe_env, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        if result.returncode:
            return False
        data = json.loads(result.stdout)
        return (Path(data["prefix"]).resolve() == release.resolve()
                and data["version"] == list(sys.version_info[:2]) and data["bits"] == 64)
    except (OSError, ValueError, KeyError, subprocess.TimeoutExpired):
        return False


def _verify_release(release: Path, version: str, *, runtime: bool = True, acl: bool = True) -> bool:
    try:
        if release.is_symlink() or release.is_junction() or not release.is_dir():
            return False
        app, lock, manifest, dependencies = (release / "mcclaude.py", release / "requirements.lock",
                                             release / "manifest.json", release / "dependency-manifest.json")
        python = release / "venv" / "Scripts" / "python.exe"
        pythonw = release / "venv" / "Scripts" / "pythonw.exe"
        if any(path.is_symlink() or path.is_junction() or not path.is_file() for path in (app, lock, manifest, dependencies, python, pythonw, release / "venv" / "pyvenv.cfg")):
            return False
        data = json.loads(manifest.read_text(encoding="utf-8"))
        if data != {"version": version, "app_sha256": _sha(app), "lock_sha256": _sha(lock),
                    "dependencies_sha256": _sha(dependencies)}:
            return False
        if json.loads(dependencies.read_text(encoding="utf-8")) != _dependency_files(release):
            return False
        if hashlib.sha256(app.read_bytes() + lock.read_bytes()).hexdigest() != version:
            return False
        if acl:
            for folder, _, _ in os.walk(release, followlinks=False):
                private_directory(Path(folder))
            for path in (app, lock, manifest, dependencies):
                _protect_windows_path(path, directory=False)
            for name in json.loads(dependencies.read_text(encoding="utf-8")):
                _protect_windows_path(release / name, directory=False)
        return not runtime or _run_verify(python, release / "venv", imports=True)
    except Exception:
        return False


def _user_path(add: bool, bin_dir: Path):
    import winreg
    marker = bin_dir.parent / "path-owned"
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment", 0, winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
        try:
            old, kind = winreg.QueryValueEx(key, "Path")
        except FileNotFoundError:
            old, kind = "", winreg.REG_EXPAND_SZ
        entries = old.split(";") if old else []
        equivalent = lambda item: os.path.normcase(os.path.normpath(os.path.expandvars(item))) == os.path.normcase(os.path.normpath(str(bin_dir)))
        prior_marker = _read_optional(marker)
        if add:
            if prior_marker:
                ownership = _validate_path_ownership(bin_dir, old, prior_marker)
                if ownership != "preexisting" or any(map(equivalent, entries)):
                    return
                # The user removed their preexisting entry. A new append can
                # now be tracked as McClaude-owned without deleting theirs.
                marker.unlink()
                prior_marker = None
            if any(map(equivalent, entries)):
                _atomic_text(marker, json.dumps({"entry": str(bin_dir), "before": old, "kind": kind, "phase": "preexisting"}))
                return
            _atomic_text(marker, json.dumps({"entry": str(bin_dir), "before": old, "kind": kind, "phase": "pending"}))
            try:
                winreg.SetValueEx(key, "Path", 0, kind, ";".join([*entries, str(bin_dir)]))
                _atomic_text(marker, json.dumps({"entry": str(bin_dir), "before": old, "kind": kind, "phase": "owned"}))
                _notify_path_change()
            except Exception:
                winreg.SetValueEx(key, "Path", 0, kind, old)
                _restore_optional(marker, prior_marker)
                raise
        elif prior_marker:
            ownership = _validate_path_ownership(bin_dir, old, prior_marker)
            if ownership == "preexisting":
                marker.unlink()
                return
            marker_data = json.loads(prior_marker) if prior_marker != b"1" else {"entry": str(bin_dir), "phase": "owned"}
            _atomic_text(marker, json.dumps({**marker_data, "phase": "removing"}))
            try:
                index = entries.index(str(bin_dir))
                del entries[index]
                winreg.SetValueEx(key, "Path", 0, kind, ";".join(entries))
                _notify_path_change()
                marker.unlink()
            except Exception:
                winreg.SetValueEx(key, "Path", 0, kind, old)
                _restore_optional(marker, prior_marker)
                raise


def _notify_path_change() -> None:
    import ctypes
    ctypes.windll.user32.SendMessageTimeoutW(0xFFFF, 0x001A, 0, "Environment", 2, 1000, None)


def _validate_path_ownership(bin_dir: Path, value: str, marker_bytes: bytes) -> str:
    entries = value.split(";") if value else []
    if marker_bytes == b"1":
        data = {"entry": str(bin_dir), "phase": "owned"}
    else:
        try:
            data = json.loads(marker_bytes)
        except ValueError:
            raise InstallFailure("path_ownership", "The McClaude PATH ownership marker is damaged.") from None
    if data.get("entry") != str(bin_dir):
        raise InstallFailure("path_ownership", "The McClaude PATH marker does not match this installation.")
    if data.get("phase") == "preexisting":
        return "preexisting"
    if entries.count(str(bin_dir)) != 1:
        raise InstallFailure("path_ambiguous", "The McClaude PATH entry was duplicated or removed; review it before changing PATH.")
    before = data.get("before")
    if before is not None:
        prefix = before.split(";") if before else []
        if entries[:len(prefix)] != prefix or entries[len(prefix):len(prefix)+1] != [str(bin_dir)]:
            raise InstallFailure("path_ambiguous", "The McClaude PATH entry moved; review it before changing PATH.")
    return "owned"


def _path_snapshot(bin_dir: Path) -> tuple[str, int, bytes | None]:
    import winreg
    marker = bin_dir.parent / "path-owned"
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment", 0, winreg.KEY_READ) as key:
        try:
            value, kind = winreg.QueryValueEx(key, "Path")
        except FileNotFoundError:
            value, kind = "", winreg.REG_EXPAND_SZ
    return value, kind, _read_optional(marker)


def _path_snapshot_json(snapshot: tuple[str, int, bytes | None] | None) -> dict | None:
    if snapshot is None:
        return None
    value, kind, marker = snapshot
    return {"value": value, "kind": kind,
            "marker": base64.b64encode(marker).decode("ascii") if marker is not None else None}


def _path_from_json(data: dict) -> tuple[str, int, bytes | None]:
    return data["value"], data["kind"], base64.b64decode(data["marker"]) if data.get("marker") is not None else None


def _restore_path_snapshot(bin_dir: Path, snapshot: tuple[str, int, bytes | None]) -> None:
    import winreg
    previous, previous_kind, marker_bytes = snapshot
    marker = bin_dir.parent / "path-owned"
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment", 0, winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
        try:
            value, kind = winreg.QueryValueEx(key, "Path")
        except FileNotFoundError:
            value, kind = "", winreg.REG_EXPAND_SZ
        if value != previous or kind != previous_kind:
            winreg.SetValueEx(key, "Path", 0, previous_kind, previous)
    _restore_optional(marker, marker_bytes)


def _read_optional(path: Path) -> bytes | None:
    return path.read_bytes() if path.is_file() else None


def _restore_optional(path: Path, previous: bytes | None) -> None:
    if previous is None:
        path.unlink(missing_ok=True)
    else:
        path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile("wb", dir=path.parent, delete=False) as handle:
            temporary = Path(handle.name)
            handle.write(previous)
        try:
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)


def _stage_environment(stage: Path, *, create_environment: bool) -> None:
    python = stage / "venv" / "Scripts" / "python.exe"
    if not create_environment:
        python.parent.mkdir(parents=True, exist_ok=True)
        python.touch()
        python.with_name("pythonw.exe").touch()
        (stage / "venv" / "pyvenv.cfg").write_text("test environment\n", encoding="utf-8")
        return
    try:
        venv.EnvBuilder(with_pip=True).create(stage / "venv")
    except Exception:
        raise InstallFailure("venv_failed", "Could not create a private Python environment; check Python ensurepip and disk access.") from None
    try:
        result = subprocess.run([str(python), "-I", "-m", "pip", "install", "--require-hashes",
                                 "--only-binary=:all:", "--no-cache-dir", "--no-input",
                                 "--disable-pip-version-check", "-r", str(stage / "requirements.lock")],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=300,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    except subprocess.TimeoutExpired:
        raise InstallFailure("dependencies_timeout", "Dependency installation timed out; retry with network access.") from None
    except OSError:
        raise InstallFailure("pip_unavailable", "Could not start pip in the private environment.") from None
    if result.returncode:
        raise InstallFailure("dependencies_failed", "Locked dependency installation failed; check network access and wheel hashes.")


def _registration_snapshot() -> dict[Path, bytes | None]:
    from installer import _get_mcp_js_path, codex_config_path, selected_agents
    config = load_config()
    agents = selected_agents(config) if config.get("token") and config.get("api_url") else []
    files = [_get_mcp_js_path(), CONFIG_DIR / "mcp-ownership.json"]
    if "claude" in agents:
        files.append(Path.home() / ".claude.json")
    if "codex" in agents:
        files.append(codex_config_path(config.get("codex_home")))
    return {path: _read_optional(path) for path in files} if agents else {}


def _all_registration_snapshot() -> dict[Path, bytes | None]:
    from installer import _get_mcp_js_path, codex_config_path
    config = load_config()
    files = (_get_mcp_js_path(), CONFIG_DIR / "mcp-ownership.json", Path.home() / ".claude.json", codex_config_path(config.get("codex_home")))
    return {path: _read_optional(path) for path in files}


def _registration_entry(agent: str, config: dict) -> dict | None:
    import tomlkit
    from installer import codex_config_path
    if agent == "claude":
        path = Path.home() / ".claude.json"
        document = json.loads(path.read_text(encoding="utf-8-sig")) if path.is_file() else {}
        return document.get("mcpServers", {}).get("mcclaude")
    path = codex_config_path(config.get("codex_home"))
    document = tomlkit.parse(path.read_text(encoding="utf-8-sig")) if path.is_file() else tomlkit.document()
    entry = document.get("mcp_servers", {}).get("mcclaude")
    return entry.unwrap() if entry is not None else None


def _known_js_hashes(root: Path) -> set[str]:
    from installer import _find_mcp_source, install_mcp_server
    known = set()
    source = _find_mcp_source()
    if source and source.is_file():
        known.add(_sha(source))
    if hasattr(install_mcp_server, "_embedded_js"):
        known.add(hashlib.sha256(install_mcp_server._embedded_js.encode("utf-8")).hexdigest())
    try:
        version = json.loads((root / "current.json").read_text(encoding="utf-8"))["version"]
        app = (root / "releases" / version / "mcclaude.py").read_text(encoding="utf-8")
        encoded = re.search(r'_MCP_SERVER_JS_B64 = "([A-Za-z0-9+/=]+)"', app)
        if encoded:
            known.add(hashlib.sha256(base64.b64decode(encoded.group(1))).hexdigest())
    except (OSError, ValueError, KeyError, TypeError):
        pass
    return known


def _legacy_registration_owned(agent: str, entry: dict, config: dict, root: Path) -> bool:
    from installer import _get_mcp_js_path
    js_path = _get_mcp_js_path()
    env = entry.get("env")
    if not js_path.is_file() or _sha(js_path) not in _known_js_hashes(root):
        return False
    if (entry.get("args") != [str(js_path)] or not isinstance(env, dict)
            or env != {"MCCLAUDE_URL": config.get("api_url"), "MCCLAUDE_TOKEN": config.get("token")}):
        return False
    command = entry.get("command")
    known_node = shutil.which("node")
    if not isinstance(command, str) or not known_node or not Path(command).is_absolute():
        return False
    try:
        if not Path(command).is_file() or Path(command).resolve(strict=True) != Path(known_node).resolve(strict=True):
            return False
    except OSError:
        return False
    if agent == "claude":
        return set(entry) == {"type", "command", "args", "env"} and entry.get("type") == "stdio"
    if "enabled" in entry and type(entry["enabled"]) is not bool:
        return False
    return ("url" not in entry and set(entry) <= {"command", "args", "env", "enabled"}
            and entry.get("enabled", True) is True)


def _owned_registrations(root: Path, config: dict, agents: list[str]) -> dict:
    path = CONFIG_DIR / "mcp-ownership.json"
    record = json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}
    if not isinstance(record, dict):
        raise InstallFailure("registration_ownership", "The private MCP ownership record is damaged.")
    for agent in agents:
        current = _registration_entry(agent, config)
        if current is None:
            continue
        if agent in record:
            if current != record[agent]:
                raise InstallFailure("foreign_registration", "The McClaude MCP registration changed; inspect it before updating.")
        elif not _legacy_registration_owned(agent, current, config, root):
            if (agent == "codex" and current.get("enabled") is False
                    and _legacy_registration_owned(agent, {**current, "enabled": True}, config, root)):
                raise InstallFailure("registration_disabled", "Enable the existing Codex McClaude registration explicitly before adopting it.")
            raise InstallFailure("foreign_registration", "An unowned McClaude MCP registration exists; inspect it before updating.")
    return record


def _restore_files(snapshot: dict[Path, bytes | None]) -> None:
    for path, previous in snapshot.items():
        _restore_optional(path, previous)


def _journal_path() -> Path:
    return CONFIG_DIR / "install-transaction.json"


def _proof_path(transaction_id: str, kind: str) -> Path:
    if re.fullmatch(r"[0-9a-f]{32}", transaction_id) is None or kind not in {"stage", "candidate", "quarantine", "tombstone"}:
        raise InstallFailure("recovery_required", "The maintenance proof identifier is invalid.")
    return CONFIG_DIR / "transactions" / transaction_id / (kind + ".json")


def _write_proof(root: Path, transaction_id: str, kind: str, target: Path,
                 *, digest: str | None = None, source: Path | None = None) -> None:
    path = _proof_path(transaction_id, kind)
    private_directory(CONFIG_DIR / "transactions")
    private_directory(path.parent)
    identity_source = source or target
    file_id = identity_source.stat().st_ino if identity_source.exists() else None
    write_private_json(path, {"schema": 1, "transaction_id": transaction_id,
                              "kind": kind, "root": str(root.resolve()),
                              "target": str(target), "name": target.name,
                              "digest": digest, "file_id": file_id})


def _require_proof(root: Path, transaction_id: str, kind: str, target: Path,
                   *, digest: str | None = None, source: Path | None = None) -> None:
    path = _proof_path(transaction_id, kind)
    try:
        base = CONFIG_DIR / "transactions"
        if (base.is_symlink() or base.is_junction() or path.parent.is_symlink()
                or path.parent.is_junction() or path.parent.resolve().parent != base.resolve()
                or path.is_symlink() or path.is_junction() or not path.is_file()):
            raise ValueError
        data = json.loads(path.read_text(encoding="utf-8"))
        expected = {"schema": 1, "transaction_id": transaction_id,
                    "kind": kind, "root": str(root.resolve()),
                    "target": str(target), "name": target.name, "digest": digest}
        if any(data.get(key) != value for key, value in expected.items()):
            raise ValueError
        identity_source = source or target
        if identity_source.exists():
            if identity_source.is_symlink() or identity_source.is_junction() or not identity_source.is_dir():
                raise ValueError
            file_id = data.get("file_id")
            if file_id is None:
                # The only creation-before-proof-update gap is an empty stage.
                if kind != "stage" or any(identity_source.iterdir()):
                    raise ValueError
            elif identity_source.stat().st_ino != file_id:
                raise ValueError
    except (OSError, ValueError, TypeError, AttributeError):
        raise InstallFailure("recovery_required", "An external maintenance proof is missing or does not match the owned target.") from None


def _finish_proofs(transaction_id: str) -> None:
    directory = _proof_path(transaction_id, "stage").parent
    if not directory.exists() or directory.is_symlink() or directory.is_junction():
        return
    for kind in ("stage", "candidate", "quarantine", "tombstone"):
        proof = _proof_path(transaction_id, kind)
        if not proof.is_file():
            continue
        try:
            target = Path(json.loads(proof.read_text(encoding="utf-8"))["target"])
        except (OSError, ValueError, KeyError, TypeError):
            continue  # Preserve an unreadable proof for inspection.
        if not target.exists():
            proof.unlink()
    if not any(directory.iterdir()):
        directory.rmdir()


def _prune_absent_proofs(root: Path) -> None:
    base = CONFIG_DIR / "transactions"
    if not base.is_dir() or base.is_symlink() or base.is_junction():
        return
    for directory in base.iterdir():
        if (not directory.is_dir() or directory.is_symlink() or directory.is_junction()
                or re.fullmatch(r"[0-9a-f]{32}", directory.name) is None):
            continue
        for proof in directory.glob("*.json"):
            try:
                data = json.loads(proof.read_text(encoding="utf-8"))
                if data.get("root") != str(root.resolve()) or data.get("transaction_id") != directory.name:
                    continue
                target = Path(data["target"])
                if not target.exists():
                    proof.unlink()
            except (OSError, ValueError, TypeError, KeyError):
                continue
        if not any(directory.iterdir()):
            directory.rmdir()


def _save_journal(data: dict) -> None:
    data = {"schema": 1, "transaction_id": secrets.token_hex(16), **data}
    private_directory(CONFIG_DIR)
    write_private_json(_journal_path(), data)


def _file_snapshot_json(files: dict[Path, bytes | None]) -> dict[str, str | None]:
    return {str(path): base64.b64encode(value).decode("ascii") if value is not None else None
            for path, value in files.items()}


def _files_from_journal(data: dict) -> dict[Path, bytes | None]:
    return {Path(path): base64.b64decode(value) if value is not None else None
            for path, value in data.get("files", {}).items()}


def _read_journal(root: Path) -> dict | None:
    path = _journal_path()
    if not path.is_file():
        return None
    try:
        if path.is_symlink() or path.is_junction():
            raise ValueError
        if path.stat().st_size > 16 * 1024 * 1024:
            raise ValueError
        data = json.loads(path.read_text(encoding="utf-8"))
        if data.get("root") != str(root.resolve()) or data.get("operation") not in {"install", "uninstall"}:
            raise ValueError
        _validate_journal(root, data)
        return data
    except (OSError, ValueError, TypeError, AttributeError, KeyError, InstallFailure):
        raise InstallFailure("recovery_required", "A private installer transaction needs inspection before continuing.") from None


def _journal_child(parent: Path, value: str, pattern: str) -> Path:
    if not isinstance(value, str) or re.fullmatch(pattern, value) is None:
        raise ValueError("bad owned name")
    if parent.is_symlink() or parent.is_junction():
        raise ValueError("linked parent")
    candidate = parent / value
    if candidate.is_symlink() or candidate.is_junction():
        raise ValueError("linked candidate")
    if candidate.exists() and candidate.resolve().parent != parent.resolve():
        raise ValueError("escaped parent")
    return candidate


def _validate_journal(root: Path, data: dict) -> None:
    if root.is_symlink() or root.is_junction() or root.parent.is_symlink() or root.parent.is_junction():
        raise ValueError("linked installation path")
    if data.get("schema") != 1 or re.fullmatch(r"[0-9a-f]{32}", data.get("transaction_id", "")) is None:
        raise ValueError("unsupported journal")
    operation, phase = data["operation"], data.get("phase")
    if phase not in ({"prepared", "quarantine_cleanup"} if operation == "install" else {"prepared", "cleanup"}):
        raise ValueError("bad transaction phase")
    releases = root / "releases"
    if operation == "install":
        candidate = data.get("candidate")
        _journal_child(releases, candidate, r"[0-9a-f]{64}")
        if data.get("old_version") is not None and re.fullmatch(r"[0-9a-f]{64}", data["old_version"]) is None:
            raise ValueError("bad previous release")
        if data.get("stage") is not None:
            stage = _journal_child(releases, data["stage"], r"\.stage-[A-Za-z0-9_-]{8,32}")
            if stage.exists():
                _require_proof(root, data["transaction_id"], "stage", stage, digest=candidate)
        quarantine = data.get("quarantine")
        if quarantine is not None:
            name = Path(quarantine).name
            expected = _journal_child(releases, name, r"\.quarantine-[0-9a-f]{64}-[A-Za-z0-9_-]{8,32}")
            if Path(quarantine) != expected or not name.startswith(".quarantine-" + candidate + "-"):
                raise ValueError("bad quarantine path")
            if expected.exists():
                _require_proof(root, data["transaction_id"], "quarantine", expected, digest=candidate)
        if type(data.get("candidate_created_by_transaction", False)) is not bool:
            raise ValueError("bad candidate ownership")
        candidate_path = releases / candidate
        if data.get("candidate_created_by_transaction") and candidate_path.exists():
            _require_proof(root, data["transaction_id"], "candidate", candidate_path, digest=candidate)
    else:
        tombstone = data.get("tombstone")
        if tombstone is None:
            raise ValueError("missing tombstone")
        expected = _journal_child(root.parent, Path(tombstone).name, r"\.McClaude-removing-[0-9a-f]{32}")
        if Path(tombstone) != expected or expected.name != ".McClaude-removing-" + data["transaction_id"]:
            raise ValueError("bad tombstone path")
        if root.exists():
            _require_proof(root, data["transaction_id"], "tombstone", expected, source=root)
        elif expected.exists():
            _require_proof(root, data["transaction_id"], "tombstone", expected)
        if data.get("old_version") is not None and re.fullmatch(r"[0-9a-f]{64}", data["old_version"]) is None:
            raise ValueError("bad previous release")
    daemon = data.get("daemon")
    if not isinstance(daemon, dict) or daemon.get("daemon") not in {"running", "stopped"}:
        raise ValueError("bad daemon snapshot")
    if daemon["daemon"] == "running" and daemon.get("release_digest") != data.get("old_version"):
        raise ValueError("foreign daemon snapshot")
    from installer import _get_mcp_js_path, codex_config_path
    config = load_config()
    allowed = {root / "current.json", root / "launcher.py", root / "bin" / "mcclaude.cmd",
               root / "install-id.json", root / "task-fingerprint.json",
               _get_mcp_js_path(), CONFIG_DIR / "mcp-ownership.json",
               Path.home() / ".claude.json", codex_config_path(config.get("codex_home"))}
    files = data.get("files", {})
    if not isinstance(files, dict) or any(Path(name) not in allowed for name in files):
        raise ValueError("bad snapshot path")
    if any(Path(name).is_symlink() or Path(name).is_junction()
           or Path(name).parent.is_symlink() or Path(name).parent.is_junction() for name in files):
        raise ValueError("linked snapshot path")


def _finish_journal() -> None:
    transaction = json.loads(_journal_path().read_text(encoding="utf-8")) if _journal_path().is_file() else None
    _journal_path().unlink(missing_ok=True)
    if transaction:
        try:
            _finish_proofs(transaction["transaction_id"])
            _prune_absent_proofs(Path(transaction["root"]))
        except OSError:
            pass  # An orphaned proof is safer than a false failed activation.


def _recover_pending(root: Path, scheduler=None) -> None:
    journal = _read_journal(root)
    if not journal:
        return
    phase = journal.get("phase")
    if phase == "cleanup":
        tombstone = Path(journal["tombstone"])
        if tombstone.parent.resolve() != root.parent.resolve() or not tombstone.name.startswith(".McClaude-removing-"):
            raise InstallFailure("recovery_required", "The uninstall cleanup path is invalid.")
        if root.exists() and tombstone.exists():
            raise InstallFailure("recovery_required", "Both active and removing installations exist; inspect them before continuing.")
        if root.exists():
            if _active_runtime_processes(root):
                raise InstallFailure("cleanup_pending", "McClaude is still exiting; retry cleanup after closing its processes.")
            root.rename(tombstone)
        if tombstone.exists():
            try:
                shutil.rmtree(tombstone)
            except Exception:
                raise InstallFailure("cleanup_pending", "Installed files are pending cleanup; close McClaude processes and retry.") from None
        _finish_journal()
        return
    if phase == "quarantine_cleanup":
        quarantine = Path(journal["quarantine"])
        if quarantine.parent.resolve() != (root / "releases").resolve() or not quarantine.name.startswith(".quarantine-"):
            raise InstallFailure("recovery_required", "The quarantined release path is invalid.")
        if quarantine.exists():
            _require_proof(root, journal["transaction_id"], "quarantine", quarantine,
                           digest=journal["candidate"])
        try:
            if quarantine.exists():
                shutil.rmtree(quarantine)
        except Exception:
            raise InstallFailure("cleanup_pending", "A quarantined release is pending cleanup; retry installation.") from None
        _finish_journal()
        return
    if phase != "prepared":
        raise InstallFailure("recovery_required", "The installer transaction phase needs inspection.")
    if journal.get("quarantine"):
        candidate_quarantine = Path(journal["quarantine"])
        if (candidate_quarantine.parent.resolve() != (root / "releases").resolve()
                or not candidate_quarantine.name.startswith(".quarantine-")):
            raise InstallFailure("recovery_required", "The installer quarantine path is invalid.")
    errors = []
    for operation in (
        lambda: _restore_task_state(journal["task"], root, scheduler),
        lambda: _restore_files(_files_from_journal(journal)),
        lambda: _restore_path_snapshot(root / "bin", _path_from_json(journal["path"])) if journal.get("path") else None,
        lambda: _restore_daemon(root, journal.get("old_version"), journal["daemon"],
                                candidate_version=journal.get("candidate") if journal["operation"] == "install" else None),
        lambda: _remove_owned_candidate(root, journal),
        lambda: _remove_owned_stage(root, journal),
        lambda: Path(journal["quarantine"]).rename(root / "releases" / journal["candidate"])
                if journal.get("quarantine") and Path(journal["quarantine"]).exists()
                and not (root / "releases" / journal["candidate"]).exists() else None,
    ):
        try:
            operation()
        except Exception:
            errors.append("recovery step failed")
    if errors:
        raise InstallFailure("recovery_required", "Installer rollback is incomplete; retry recovery after inspecting the installation.")
    _finish_journal()


def _remove_owned_candidate(root: Path, journal: dict) -> None:
    if not journal.get("candidate_created_by_transaction"):
        return
    candidate = root / "releases" / journal["candidate"]
    if not candidate.exists():
        return
    _require_proof(root, journal["transaction_id"], "candidate", candidate,
                   digest=journal["candidate"])
    shutil.rmtree(candidate)


def _remove_owned_stage(root: Path, journal: dict) -> None:
    if not journal.get("stage"):
        return
    stage = root / "releases" / journal["stage"]
    if not stage.exists():
        return
    _require_proof(root, journal["transaction_id"], "stage", stage,
                   digest=journal["candidate"])
    shutil.rmtree(stage)


def _refresh_registrations(root: Path) -> dict:
    from installer import install_mcp_server, selected_agents
    config = load_config()
    agents = selected_agents(config) if config.get("token") and config.get("api_url") else []
    if not agents:
        return {}
    ownership = _owned_registrations(root, config, agents)
    expected = {agent: _registration_entry(agent, config) for agent in agents}
    options = {"codex_home": config["codex_home"]} if config.get("codex_home") else {}
    try:
        result = install_mcp_server(config["token"], config["api_url"], agents,
                                    expected_registrations=expected, **options)
    except Exception:
        raise InstallFailure("registration_failed", "Could not refresh MCP registrations; prior settings were restored.") from None
    if any(not entry.get("ok") for entry in result.values()):
        raise InstallFailure("registration_failed", "Could not refresh MCP registrations; prior settings were restored.")
    for agent in agents:
        ownership[agent] = _registration_entry(agent, config)
    private_directory(CONFIG_DIR)
    write_private_json(CONFIG_DIR / "mcp-ownership.json", ownership)
    return result


def _remove_owned_registrations(root: Path, *, dry_run: bool = False) -> None:
    import tomlkit
    from installer import _get_mcp_js_path, codex_config_path
    config = load_config()
    _owned_registrations(root, config, ["claude", "codex"])
    if dry_run:
        return
    js = str(_get_mcp_js_path())
    claude = Path.home() / ".claude.json"
    if claude.is_file():
        document = json.loads(claude.read_text(encoding="utf-8-sig"))
        servers = document.get("mcpServers", {})
        entry = servers.get("mcclaude")
        if entry:
            if entry.get("args") != [js] or entry.get("type") != "stdio":
                raise InstallFailure("foreign_registration", "Claude's McClaude registration changed; inspect it before uninstalling.")
            del servers["mcclaude"]
            _atomic_text(claude, json.dumps(document, indent=2) + "\n")
    codex = codex_config_path(config.get("codex_home"))
    if codex.is_file():
        document = tomlkit.parse(codex.read_text(encoding="utf-8-sig"))
        servers = document.get("mcp_servers", {})
        entry = servers.get("mcclaude")
        if entry:
            if entry.get("args") != [js] or "url" in entry:
                raise InstallFailure("foreign_registration", "Codex's McClaude registration changed; inspect it before uninstalling.")
            del servers["mcclaude"]
            _atomic_text(codex, tomlkit.dumps(document))
    (CONFIG_DIR / "mcp-ownership.json").unlink(missing_ok=True)


def _active_runtime_processes(root: Path, *, exclude_ancestors: bool = False,
                              ignore_pid: int | None = None) -> bool:
    """Fail closed if WMI cannot establish that no process uses a release."""
    import win32com.client
    try:
        service = win32com.client.GetObject("winmgmts:root/cimv2")
        processes = list(service.ExecQuery("SELECT ProcessId, ParentProcessId, CommandLine FROM Win32_Process WHERE Name='python.exe' OR Name='pythonw.exe'"))
        ignored = set()
        parents = {int(process.ProcessId): int(process.ParentProcessId) for process in processes}
        if exclude_ancestors:
            pid = os.getpid()
            while pid in parents and pid not in ignored:
                ignored.add(pid)
                pid = parents[pid]
            ignored.add(pid)
        prefix = os.path.normcase(str(root.resolve())) + os.sep
        if ignore_pid is not None:
            ignored.add(ignore_pid)
            parent = parents.get(ignore_pid)
            if parent is not None:
                record = next((process for process in processes if int(process.ProcessId) == parent), None)
                command = os.path.normcase(str(record.CommandLine or "")) if record else ""
                if prefix in command and "_serve" in command:
                    ignored.add(parent)
        return any(int(process.ProcessId) not in ignored and prefix in os.path.normcase(str(process.CommandLine or "")) for process in processes)
    except Exception:
        raise InstallFailure("process_check_failed", "Could not verify installed runtime processes are stopped.") from None


def _daemon_snapshot(root: Path | None = None, expected: str | None = None) -> dict:
    from daemon import daemon_status
    state = daemon_status()
    if (state.get("daemon") == "running" and not state.get("release_digest")
            and root is not None and expected and state.get("pid")):
        try:
            import win32com.client
            service = win32com.client.GetObject("winmgmts:root/cimv2")
            records = service.ExecQuery(f"SELECT CommandLine FROM Win32_Process WHERE ProcessId={int(state['pid'])}")
            entry = str(root / "releases" / expected / "mcclaude.py")
            if any(os.path.normcase(entry) in os.path.normcase(str(record.CommandLine or "")) for record in records):
                state = {**state, "release_digest": expected}
        except Exception:
            pass
    return state


def _daemon_command(root: Path, version: str, action: str) -> dict:
    python, _, entry = _release_paths(root, version)
    arguments = ["daemon", action, "--json"] if action in {"start", "status", "stop"} else [action, "--json"]
    safe_env = {key: value for key, value in os.environ.items()
                if key.upper() not in {"MCCLAUDE_TOKEN", "MCCLAUDE_URL", "PYTHONPATH", "PYTHONHOME"}}
    try:
        completed = subprocess.run([str(python), str(entry), *arguments], capture_output=True, text=True,
                                   timeout=45, env=safe_env, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        result = json.loads(completed.stdout)
        if completed.returncode or not result.get("ok"):
            raise ValueError
        return result
    except Exception:
        raise InstallFailure("daemon_cutover_failed", "Could not start, mount, or verify the selected daemon release.") from None


def _stop_daemon(snapshot: dict) -> None:
    if snapshot.get("daemon") != "running":
        return
    from daemon import daemon_stop
    state = daemon_stop()
    if state.get("daemon") != "stopped" or state.get("mount") not in {"unmounted", "unsupported"}:
        raise InstallFailure("daemon_stop_failed", "Could not confirm the prior daemon stopped and unmounted.")


def _start_release_daemon(root: Path, version: str, snapshot: dict) -> dict:
    if snapshot.get("daemon") != "running":
        return {"daemon": "stopped", "release_digest": None}
    _daemon_command(root, version, "start")
    if snapshot.get("mount") == "mounted":
        _daemon_command(root, version, "mount")
    state = _daemon_command(root, version, "status")
    if state.get("daemon") != "running" or state.get("release_digest") != version:
        raise InstallFailure("daemon_identity_failed", "The running daemon did not report the selected release.")
    if snapshot.get("mount") == "mounted" and state.get("mount") != "mounted":
        raise InstallFailure("mount_restore_failed", "The selected daemon did not restore the drive mapping.")
    return state


def _restore_daemon(root: Path, old_version: str | None, snapshot: dict,
                    *, candidate_version: str | None = None) -> None:
    if snapshot.get("daemon") != "running":
        return
    from daemon import daemon_status, daemon_stop
    current = daemon_status()
    if current.get("daemon") == "running" and current.get("release_digest") == old_version:
        if snapshot.get("mount") == "mounted" and current.get("mount") != "mounted":
            _daemon_command(root, old_version, "mount")
    else:
        if current.get("daemon") == "running":
            if current.get("release_digest") != candidate_version or candidate_version is None:
                raise InstallFailure("daemon_rollback_foreign", "A different daemon became active during rollback; it was not stopped.")
            daemon_stop()
        if not old_version:
            raise InstallFailure("daemon_identity_unknown", "The prior daemon release could not be restored automatically.")
        _start_release_daemon(root, old_version, snapshot)
    try:
        verified = daemon_status()  # authenticated control readback in this logon session
    except Exception:
        raise InstallFailure("daemon_rollback_unverified", "Could not authenticate the restored daemon state.") from None
    if verified.get("daemon") != "running" or verified.get("release_digest") != old_version:
        raise InstallFailure("daemon_rollback_unverified", "The prior daemon release was not restored.")
    expected_mount = snapshot.get("mount")
    if expected_mount in {"mounted", "unmounted"} and verified.get("mount") != expected_mount:
        raise InstallFailure("mount_rollback_unverified", "The prior drive state was not restored.")
    if expected_mount == "mounted":
        if (verified.get("drive") != snapshot.get("drive")
                or (snapshot.get("mapping_version") is not None
                    and verified.get("mapping_version") != snapshot["mapping_version"])):
            raise InstallFailure("mapping_rollback_unverified", "The prior drive mapping ownership was not verified.")


@contextmanager
def _installation_lock():
    import win32event
    name = "Local\\org.mcclaude.client.install." + _user_id()
    mutex = win32event.CreateMutex(None, False, name)
    try:
        result = win32event.WaitForSingleObject(mutex, 30000)
        if result not in {win32event.WAIT_OBJECT_0, win32event.WAIT_ABANDONED}:
            raise InstallFailure("install_busy", "Another McClaude install or uninstall is running; retry shortly.")
        try:
            yield
        finally:
            win32event.ReleaseMutex(mutex)
    finally:
        mutex.Close()


def _serialized(operation):
    @wraps(operation)
    def wrapper(*args, **kwargs):
        if sys.platform != "win32":
            return operation(*args, **kwargs)
        with _installation_lock():
            return operation(*args, **kwargs)
    return wrapper


# The Windows mutex is recursive for the owning thread, so install and
# uninstall may call the public autostart command under the same lock.
autostart = _serialized(autostart)


@_serialized
def install(*, enable_autostart: bool, root: Path | None = None, scheduler=None,
            manage_path: bool = True, create_environment: bool = True) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Per-user installation is supported only on Windows.")
    root = root or install_root()
    _recover_pending(root, scheduler)
    bundle, lock = _source_bundle()
    if not lock.is_file():
        raise InstallFailure("lock_missing", "The Windows dependency lock is missing from this release.")
    digest = hashlib.sha256(bundle.read_bytes() + lock.read_bytes()).hexdigest()
    release = root / "releases" / digest
    old_manifest = _read_optional(root / "current.json")
    old_version = json.loads(old_manifest)["version"] if old_manifest else None
    daemon_before = _daemon_snapshot(root, old_version)
    if daemon_before.get("daemon") == "running" and daemon_before.get("release_digest") != old_version:
        raise InstallFailure("daemon_identity_unknown", "The running daemon does not match the installed release; stop it before upgrading.")
    old_launcher = _read_optional(root / "launcher.py")
    old_shim = _read_optional(root / "bin" / "mcclaude.cmd")
    old_path_owned = (root / "path-owned").is_file()
    old_task = autostart("status", root=root, scheduler=scheduler)
    stage = root / "releases" / (".stage-" + next(tempfile._get_candidate_names()))
    quarantine = root / "releases" / (".quarantine-" + digest + "-" + next(tempfile._get_candidate_names()))
    transaction_id = secrets.token_hex(16)
    registration_snapshot = _registration_snapshot()
    path_before = _path_snapshot(root / "bin") if manage_path else None
    prepared_files = {root / "current.json": old_manifest, root / "launcher.py": old_launcher,
                      root / "bin" / "mcclaude.cmd": old_shim, root / "install-id.json": _read_optional(root / "install-id.json"),
                      root / "task-fingerprint.json": _read_optional(root / "task-fingerprint.json"),
                      **registration_snapshot}
    _save_journal({"operation": "install", "phase": "prepared", "root": str(root.resolve()),
                   "transaction_id": transaction_id, "candidate_created_by_transaction": False,
                   "old_version": old_version, "candidate": digest, "stage": stage.name,
                   "quarantine": str(quarantine),
                   "task": old_task, "daemon": daemon_before,
                   "path": _path_snapshot_json(path_before), "files": _file_snapshot_json(prepared_files)})
    candidate_created = False
    quarantined = False
    bootstrap_created = False
    identity_created = False
    cutover_started = False
    committed = False
    rollback_complete = False
    try:
        private_directory(root)
        identity_created = _ensure_install_identity(root)
        _atomic_text(root / "task-fingerprint.json", json.dumps(_expected_task_fingerprint(root), sort_keys=True) + "\n")
        private_directory(root / "releases")
        _write_proof(root, transaction_id, "stage", stage, digest=digest)
        if release.exists():
            if not _verify_release(release, digest, runtime=create_environment, acl=create_environment):
                if old_version == digest:
                    raise InstallFailure("release_corrupt", "The active release failed integrity checks; inspect it before repair.")
                if release.is_symlink() or release.is_junction() or not release.is_dir() or release.parent.resolve() != (root / "releases").resolve():
                    raise InstallFailure("release_foreign", "The damaged release path is not a private McClaude directory.")
                _write_proof(root, transaction_id, "quarantine", quarantine,
                             digest=digest, source=release)
                release.rename(quarantine)
                quarantined = True
        if not release.exists():
            private_directory(stage)
            _write_proof(root, transaction_id, "stage", stage, digest=digest)
            shutil.copy2(bundle, stage / "mcclaude.py")
            shutil.copy2(lock, stage / "requirements.lock")
            _stage_environment(stage, create_environment=create_environment)
            _atomic_text(stage / "dependency-manifest.json", json.dumps(_dependency_files(stage), sort_keys=True) + "\n")
            _atomic_text(stage / "manifest.json", json.dumps({
                "version": digest, "app_sha256": _sha(stage / "mcclaude.py"),
                "lock_sha256": _sha(stage / "requirements.lock"),
                "dependencies_sha256": _sha(stage / "dependency-manifest.json")}, sort_keys=True) + "\n")
            if not _verify_release(stage, digest, runtime=create_environment, acl=create_environment):
                raise InstallFailure("release_unverified", "The staged release failed integrity or import checks.")
            _write_proof(root, transaction_id, "candidate", release,
                         digest=digest, source=stage)
            pending = _read_journal(root)
            pending["candidate_created_by_transaction"] = True
            _save_journal(pending)
            stage.rename(release)
            candidate_created = True
            if not _verify_release(release, digest, runtime=create_environment, acl=create_environment):
                raise InstallFailure("release_unverified", "The activated release failed integrity or import checks.")
        python, pythonw, launcher = _paths(root)
        if not python.is_file() or not pythonw.is_file():
            if (root / "bootstrap").exists():
                raise InstallFailure("bootstrap_corrupt", "The stable launcher runtime needs repair.")
            if create_environment:
                venv.EnvBuilder(with_pip=False).create(root / "bootstrap")
            else:
                python.parent.mkdir(parents=True, exist_ok=True)
                python.touch()
                pythonw.touch()
            bootstrap_created = True
        if create_environment and not _run_verify(python, root / "bootstrap", imports=False):
            raise InstallFailure("bootstrap_corrupt", "The stable launcher runtime failed verification.")
        _atomic_text(launcher, LAUNCHER)
        bin_dir = root / "bin"
        _atomic_text(bin_dir / "mcclaude.cmd", f'@echo off\r\n"{python}" "{launcher}" %*\r\n')
        registrations = _refresh_registrations(root)
        if enable_autostart:
            autostart("enable", root=root, scheduler=scheduler, staged=True)
        else:
            autostart("disable", root=root, scheduler=scheduler)
        if manage_path:
            _user_path(True, bin_dir)
        if daemon_before.get("daemon") == "running":
            cutover_started = True
            _stop_daemon(daemon_before)
        _atomic_text(root / "current.json", json.dumps({"version": digest}, sort_keys=True) + "\n")
        active_daemon = _start_release_daemon(root, digest, daemon_before)
        if quarantined:
            pending = _read_journal(root)
            pending["phase"] = "quarantine_cleanup"
            _save_journal(pending)
            try:
                shutil.rmtree(quarantine)
            except Exception:
                return {"ok": True, "code": "installed_cleanup_pending", "path": str(root), "version": digest,
                        "autostart": enable_autostart, "registrations": registrations,
                        "daemon": active_daemon["daemon"], "daemon_release": active_daemon.get("release_digest")}
        committed = True
        return {"ok": True, "code": "installed", "path": str(root), "version": digest,
                "autostart": enable_autostart, "registrations": registrations,
                "daemon": active_daemon["daemon"], "daemon_release": active_daemon.get("release_digest")}
    except Exception as exc:
        errors = []
        for operation in (
            lambda: _restore_optional(root / "current.json", old_manifest),
            lambda: _restore_optional(root / "launcher.py", old_launcher),
            lambda: _restore_optional(root / "bin" / "mcclaude.cmd", old_shim),
            lambda: _restore_files(registration_snapshot),
            lambda: _restore_task_state(old_task, root, scheduler),
            lambda: (root / "install-id.json").unlink(missing_ok=True) if identity_created else None,
            lambda: (root / "task-fingerprint.json").unlink(missing_ok=True) if identity_created else None,
            lambda: _restore_path_snapshot(root / "bin", path_before) if manage_path and path_before else None,
            lambda: _restore_daemon(root, old_version, daemon_before, candidate_version=digest) if cutover_started else None,
            lambda: shutil.rmtree(release) if candidate_created else None,
            lambda: quarantine.rename(release) if quarantined and quarantine.exists() else None,
            lambda: shutil.rmtree(root / "bootstrap") if bootstrap_created else None,
        ):
            try:
                operation()
            except Exception:
                errors.append("rollback step failed")
        if errors:
            raise InstallFailure("rollback_incomplete", "Install failed and rollback was incomplete; inspect the installation before retrying.") from None
        rollback_complete = True
        if isinstance(exc, (InstallFailure, ConfigError)):
            raise
        raise InstallFailure("install_failed", "McClaude installation failed; the prior release was restored.") from None
    finally:
        if stage.exists():
            try:
                shutil.rmtree(stage)
            except Exception:
                raise InstallFailure("rollback_incomplete", "Could not remove a staged release after failure; inspect the installation.") from None
        if committed or rollback_complete:
            _finish_journal()


@_serialized
def uninstall(*, stop: bool = False, purge: bool = False, root: Path | None = None,
              scheduler=None, manage_path: bool = True) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Per-user installation is supported only on Windows.")
    root = root or install_root()
    _recover_pending(root, scheduler)
    if not root.exists():
        if purge:
            try:
                shutil.rmtree(CONFIG_DIR)
            except FileNotFoundError:
                pass
            except Exception:
                raise InstallFailure("purge_failed", "Saved settings could not be deleted.") from None
        return {"ok": True, "code": "already_uninstalled", "config_preserved": not purge}
    if not _owned_install_root(root):
        raise InstallFailure("foreign_install", "Installation integrity failed; inspect it before removing files.")
    old_task = autostart("status", root=root, scheduler=scheduler)
    snapshots = _all_registration_snapshot()
    path_snapshot = _path_snapshot(root / "bin") if manage_path else None
    old_version = json.loads((root / "current.json").read_text(encoding="utf-8"))["version"]
    daemon_before = _daemon_snapshot(root, old_version)
    if daemon_before.get("daemon") == "running" and daemon_before.get("release_digest") != old_version:
        raise InstallFailure("daemon_identity_unknown", "The running daemon does not match the installed release; stop it explicitly before uninstalling.")
    from daemon import daemon_stop
    deferred = (os.environ.get("MCCLAUDE_DEFER_CLEANUP") == "1"
                and Path(sys.executable).resolve().is_relative_to(root.resolve()))
    if deferred and purge:
        raise InstallFailure("purge_requires_portable", "Run config purge from a portable McClaude bundle after uninstalling.")
    _remove_owned_registrations(root, dry_run=True)
    if path_snapshot and path_snapshot[2]:
        _validate_path_ownership(root / "bin", path_snapshot[0], path_snapshot[2])
    if _active_runtime_processes(root, exclude_ancestors=deferred,
                                 ignore_pid=daemon_before.get("pid")):
        raise InstallFailure("runtime_active", "An installed McClaude process is still active; close its TUI before uninstalling.")
    transaction_id = secrets.token_hex(16)
    tombstone = root.parent / (".McClaude-removing-" + transaction_id)
    _save_journal({"operation": "uninstall", "phase": "prepared", "root": str(root.resolve()),
                   "transaction_id": transaction_id,
                   "old_version": old_version, "task": old_task, "daemon": daemon_before,
                   "path": _path_snapshot_json(path_snapshot), "files": _file_snapshot_json(snapshots),
                   "tombstone": str(tombstone)})
    try:
        _write_proof(root, transaction_id, "tombstone", tombstone, source=root)
    except Exception:
        _finish_journal()
        raise
    daemon_stopping = False
    task_changed = False
    path_changed = False
    cleanup_committed = False
    try:
        task_changed = True
        autostart("disable", root=root, scheduler=scheduler)
        daemon_stopping = True
        state = daemon_stop()
        if state.get("daemon") != "stopped" or state.get("mount") not in {"unmounted", "unsupported"}:
            raise InstallFailure("daemon_active", "Could not confirm the daemon stopped and drive unmounted; retry uninstall.")
        if _active_runtime_processes(root, exclude_ancestors=deferred):
            raise InstallFailure("runtime_active", "An installed McClaude process is still active; close its TUI and run uninstall from a portable source bundle.")
        _remove_owned_registrations(root)
        if manage_path:
            path_changed = True
            _user_path(False, root / "bin")
        transaction = _read_journal(root)
        transaction["phase"] = "cleanup"
        _save_journal(transaction)
        if deferred:
            _atomic_text(root / "cleanup-pending", json.dumps({"tombstone": str(tombstone),
                                                                "journal": str(_journal_path())}) + "\n")
            cleanup_committed = True
            return {"ok": True, "code": "uninstall_pending", "config_preserved": not purge}
        root.rename(tombstone)
        cleanup_committed = True
        shutil.rmtree(tombstone)
        _finish_journal()
    except Exception as exc:
        if cleanup_committed:
            raise InstallFailure("cleanup_pending", "Uninstall cleanup is pending; retry uninstall to resume deletion.") from None
        errors = []
        for operation in (
            lambda: _restore_files(snapshots),
            lambda: _restore_path_snapshot(root / "bin", path_snapshot) if path_changed else None,
            lambda: _restore_task_state(old_task, root, scheduler) if task_changed else None,
            lambda: _restore_daemon(root, old_version, daemon_before) if daemon_stopping else None,
        ):
            try:
                operation()
            except Exception:
                errors.append("rollback step failed")
        if errors:
            raise InstallFailure("uninstall_rollback_incomplete", "Uninstall failed and integration rollback was incomplete; inspect the installation.") from None
        _finish_journal()
        if isinstance(exc, InstallFailure):
            raise
        raise InstallFailure("uninstall_failed", "Uninstall stopped before deleting the runtime; retry after checking integrations.") from None
    if purge:
        from config import CONFIG_DIR
        try:
            shutil.rmtree(CONFIG_DIR)
        except FileNotFoundError:
            pass
        except Exception:
            raise InstallFailure("purge_failed", "The installation was removed, but saved settings could not be deleted.") from None
    return {"ok": True, "code": "uninstall_pending" if deferred else "uninstalled", "config_preserved": not purge}


def login_bootstrap() -> dict:
    """One bounded attempt. Next login or manual mount retries relay failures."""
    from daemon import daemon_mount
    try:
        load_config()
        state = daemon_mount()
        result = {"ok": True, "code": "mounted", "mount": state.get("mount")}
    except Exception as exc:
        # Never serialize exception text: it can contain a URL or credential.
        code = getattr(exc, "code", "bootstrap_failed")
        if code not in {"invalid_config", "config_required", "relay_unavailable", "relay_timeout",
                        "drive_conflict", "startup_timeout", "busy", "data_access"}:
            code = "bootstrap_failed"
        result = {"ok": False, "code": code}
    if os.environ.get("MCCLAUDE_INSTALLED_BOOTSTRAP") == "1":
        try:
            _atomic_text(install_root() / "bootstrap-status.json", json.dumps({
                "ok": result["ok"], "code": result["code"], "time": int(time.time())}) + "\n")
        except Exception:
            pass
    return result
