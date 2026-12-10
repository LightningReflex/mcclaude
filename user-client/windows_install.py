"""Per-user Windows installation and logon bootstrap.

No functions in this module change the machine until called explicitly.  The
Scheduler adapter is deliberately small so ownership checks can be tested
without registering a real task.
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import venv
from pathlib import Path

from config import load_config, private_directory

TASK_NAME = "org.mcclaude.client.logon"
OWNER = "org.mcclaude.client"
LAUNCHER = '''"""Stable McClaude entry point. Contains no configuration or credentials."""
import json
import runpy
import sys
from pathlib import Path
root = Path(__file__).resolve().parent
manifest = json.loads((root / "current.json").read_text(encoding="utf-8"))
entry = root / "versions" / manifest["version"] / "mcclaude.py"
if not entry.is_file() or entry.resolve().parent != (root / "versions" / manifest["version"]).resolve():
    raise SystemExit("McClaude installation needs repair")
sys.argv = [str(entry), *sys.argv[1:]]
runpy.run_path(str(entry), run_name="__main__")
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
    return root / "venv" / "Scripts" / "python.exe", root / "venv" / "Scripts" / "pythonw.exe", root / "launcher.py"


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
        "path": str(action.Path) if action else "", "arguments": str(action.Arguments) if action else "",
        "working_directory": str(action.WorkingDirectory) if action else "",
        "action_type": int(action.Type) if action else -1,
        "trigger_type": int(trigger.Type) if trigger else -1,
        "trigger_user": str(trigger.UserId) if trigger else "",
        "principal_user": str(definition.Principal.UserId),
        "logon_type": int(definition.Principal.LogonType),
        "run_level": int(definition.Principal.RunLevel),
        "hidden": bool(definition.Settings.Hidden),
    }


def _user_id() -> str:
    import win32api
    import win32security
    token = win32security.OpenProcessToken(win32api.GetCurrentProcess(), 8)
    try:
        return win32security.ConvertSidToStringSid(win32security.GetTokenInformation(token, 1)[0])
    finally:
        token.Close()


class Scheduler:
    def __init__(self):
        import win32com.client
        self.service = win32com.client.Dispatch("Schedule.Service")
        self.service.Connect()
        self.folder = self.service.GetFolder("\\")

    def get(self):
        try:
            return self.folder.GetTask(TASK_NAME)
        except Exception as exc:
            # 0x80070002: task does not exist. Other COM errors must surface.
            if getattr(exc, "hresult", None) in {-2147024894, -2147024893}:
                return None
            raise

    def register(self, root: Path):
        definition = self.service.NewTask(0)
        definition.RegistrationInfo.Description = OWNER
        definition.Settings.Enabled = True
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
        trigger = definition.Triggers.Create(9)  # logon
        trigger.UserId = _user_id()
        action = definition.Actions.Create(0)  # Exec
        action.Path, action.Arguments, action.WorkingDirectory = _action(root)
        self.folder.RegisterTaskDefinition(TASK_NAME, definition, 2, "", "", 3)

    def delete(self):
        self.folder.DeleteTask(TASK_NAME, 0)


def _owned(snapshot: dict, root: Path) -> bool:
    path, arguments, working = _action(root)
    norm = lambda value: os.path.normcase(os.path.normpath(value))
    return (snapshot["description"] == OWNER and snapshot["action_type"] == 0
            and norm(snapshot["path"]) == norm(path) and snapshot["arguments"] == arguments
            and norm(snapshot["working_directory"]) == norm(working)
            and snapshot["trigger_type"] == 9 and snapshot["trigger_user"] == _user_id()
            and snapshot["principal_user"] == _user_id() and snapshot["logon_type"] == 3
            and snapshot["run_level"] == 0 and snapshot["hidden"])


def autostart(action: str, *, root: Path | None = None, scheduler=None) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Windows logon autostart is supported only on Windows.")
    root = root or install_root()
    try:
        scheduler = scheduler or Scheduler()
        task = scheduler.get()
        snapshot = _task_snapshot(task) if task else None
        if snapshot and not _owned(snapshot, root):
            raise InstallFailure("foreign_task", "A different task uses the McClaude logon task name. Review it in Task Scheduler.")
        if action == "status":
            valid = _installed_release(root)
            return {"ok": True, "enabled": bool(snapshot and snapshot["enabled"]),
                    "installed": bool(snapshot), "code": "stale_install" if snapshot and not valid else
                    "enabled" if snapshot and snapshot["enabled"] else "disabled"}
        if action == "disable":
            if task:
                scheduler.delete()
            return {"ok": True, "enabled": False, "code": "disabled"}
        if action != "enable":
            raise ValueError(action)
        if not _installed_release(root):
            raise InstallFailure("not_installed", "Install McClaude before enabling logon autostart.")
        if snapshot and not snapshot["enabled"]:
            task.Enabled = True
        elif not snapshot:
            scheduler.register(root)
        verified = scheduler.get()
        if not verified or not _owned(_task_snapshot(verified), root) or not verified.Enabled:
            raise InstallFailure("task_unverified", "Could not verify the McClaude logon task.")
        return {"ok": True, "enabled": True, "code": "enabled"}
    except InstallFailure:
        raise
    except Exception:
        raise InstallFailure("scheduler_unavailable", "Could not access Windows Task Scheduler. Check the service and retry.") from None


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
        return (isinstance(version, str) and len(version) == 16
                and all(character in "0123456789abcdef" for character in version)
                and (root / "versions" / version / "mcclaude.py").is_file()
                and all(path.is_file() for path in _paths(root)))
    except (OSError, ValueError, KeyError, TypeError):
        return False


def _source_bundle() -> tuple[Path, Path]:
    source = Path(__file__).resolve()
    if source.name == "mcclaude.py":
        return source, source.with_name("requirements.txt")
    repo = source.parent.parent
    bundle = repo / "dist" / "mcclaude.py"
    requirements = repo / "dist" / "requirements.txt"
    result = subprocess.run([sys.executable, str(repo / "build.py")], cwd=repo,
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if result.returncode:
        raise InstallFailure("build_failed", "Could not build the portable McClaude bundle.")
    return bundle, requirements


def _user_path(add: bool, bin_dir: Path):
    import winreg
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment", 0, winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
        try:
            old, kind = winreg.QueryValueEx(key, "Path")
        except FileNotFoundError:
            old, kind = "", winreg.REG_EXPAND_SZ
        entries = [item for item in old.split(";") if item]
        equivalent = lambda item: os.path.normcase(os.path.normpath(os.path.expandvars(item))) == os.path.normcase(os.path.normpath(str(bin_dir)))
        # Never delete entries that precede our installation. A marker records ownership.
        marker = bin_dir.parent / "path-owned"
        if add:
            if not any(map(equivalent, entries)):
                winreg.SetValueEx(key, "Path", 0, kind, ";".join([*entries, str(bin_dir)]))
                marker.write_text("1", encoding="ascii")
        elif marker.is_file():
            winreg.SetValueEx(key, "Path", 0, kind, ";".join(item for item in entries if not equivalent(item)))
            marker.unlink()
    # Notify future Explorer-launched shells; current shell PATH is untouched.
    import ctypes
    ctypes.windll.user32.SendMessageTimeoutW(0xFFFF, 0x001A, 0, "Environment", 2, 1000, None)


def install(*, enable_autostart: bool, root: Path | None = None, scheduler=None,
            manage_path: bool = True, create_environment: bool = True) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Per-user installation is supported only on Windows.")
    root = root or install_root()
    bundle, requirements = _source_bundle()
    digest = hashlib.sha256(bundle.read_bytes() + requirements.read_bytes()).hexdigest()[:16]
    version = root / "versions" / digest
    old_manifest = (root / "current.json").read_text(encoding="utf-8") if (root / "current.json").exists() else None
    old_launcher = (root / "launcher.py").read_bytes() if (root / "launcher.py").is_file() else None
    old_shim = (root / "bin" / "mcclaude.cmd").read_bytes() if (root / "bin" / "mcclaude.cmd").is_file() else None
    old_path_owned = (root / "path-owned").is_file()
    old_autostart = autostart("status", root=root, scheduler=scheduler)["enabled"]
    stage = root / "versions" / (".stage-" + next(tempfile._get_candidate_names()))
    try:
        private_directory(root)
        if not version.is_dir():
            stage.mkdir(parents=True)
            shutil.copy2(bundle, stage / "mcclaude.py")
            shutil.copy2(requirements, stage / "requirements.txt")
            if hashlib.sha256((stage / "mcclaude.py").read_bytes() + (stage / "requirements.txt").read_bytes()).hexdigest()[:16] != digest:
                raise InstallFailure("copy_failed", "Could not verify the staged McClaude release.")
            stage.rename(version)
        python, _, launcher = _paths(root)
        if create_environment and not python.is_file():
            venv.EnvBuilder(with_pip=True).create(root / "venv")
        if create_environment:
            result = subprocess.run([str(python), "-m", "pip", "install", "-r", str(version / "requirements.txt")],
                                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
            if result.returncode:
                raise InstallFailure("dependencies_failed", "Could not install McClaude dependencies.")
        _atomic_text(launcher, LAUNCHER)
        bin_dir = root / "bin"
        _atomic_text(bin_dir / "mcclaude.cmd", f'@echo off\r\n"{python}" "{launcher}" %*\r\n')
        _atomic_text(root / "current.json", json.dumps({"version": digest}) + "\n")
        if enable_autostart:
            autostart("enable", root=root, scheduler=scheduler)
        else:
            autostart("disable", root=root, scheduler=scheduler)
        if manage_path:
            _user_path(True, bin_dir)
        registrations = {}
        try:
            from installer import install_mcp_server, selected_agents
            config = load_config()
            if config.get("token") and config.get("api_url") and selected_agents(config):
                options = {"codex_home": config["codex_home"]} if config.get("codex_home") else {}
                registrations = install_mcp_server(config["token"], config["api_url"], selected_agents(config), **options)
        except Exception:
            registrations = {"error": {"ok": False, "message": "Could not refresh MCP registrations."}}
        return {"ok": True, "code": "installed", "path": str(root), "version": digest,
                "autostart": enable_autostart, "registrations": registrations}
    except Exception:
        if old_manifest is None:
            (root / "current.json").unlink(missing_ok=True)
        else:
            _atomic_text(root / "current.json", old_manifest)
        for path, prior in ((root / "launcher.py", old_launcher), (root / "bin" / "mcclaude.cmd", old_shim)):
            if prior is None:
                path.unlink(missing_ok=True)
            else:
                path.write_bytes(prior)
        try:
            autostart("enable" if old_autostart else "disable", root=root, scheduler=scheduler)
            if manage_path and not old_path_owned:
                _user_path(False, root / "bin")
        except InstallFailure:
            pass
        raise
    finally:
        if stage.exists():
            shutil.rmtree(stage)


def uninstall(*, stop: bool = False, purge: bool = False, root: Path | None = None,
              scheduler=None, manage_path: bool = True) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Per-user installation is supported only on Windows.")
    root = root or install_root()
    if root.exists():
        launcher = root / "launcher.py"
        if not (root / "current.json").is_file() or not launcher.is_file() or launcher.read_text(encoding="utf-8") != LAUNCHER:
            raise InstallFailure("foreign_install", "Installation directory does not match McClaude's launcher; inspect it before removing files.")
    autostart("disable", root=root, scheduler=scheduler)
    if stop:
        from daemon import daemon_stop
        daemon_stop()
    if manage_path:
        _user_path(False, root / "bin")
    if root.exists():
        shutil.rmtree(root)
    if purge:
        from config import CONFIG_DIR
        shutil.rmtree(CONFIG_DIR, ignore_errors=True)
    return {"ok": True, "code": "uninstalled", "config_preserved": not purge}


def login_bootstrap() -> dict:
    """One bounded attempt. Next login or manual mount retries relay failures."""
    from daemon import daemon_mount
    try:
        load_config()
        state = daemon_mount()
        return {"ok": True, "code": "mounted", "mount": state.get("mount")}
    except Exception as exc:
        # Never serialize exception text: it can contain a URL or credential.
        code = getattr(exc, "code", "bootstrap_failed")
        if code not in {"invalid_config", "config_required", "relay_unavailable", "relay_timeout",
                        "drive_conflict", "startup_timeout", "busy", "data_access"}:
            code = "bootstrap_failed"
        return {"ok": False, "code": code}
