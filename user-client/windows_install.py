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
import time
import venv
import struct
import platform
from contextlib import contextmanager
from functools import wraps
from pathlib import Path

from config import ConfigError, load_config, private_directory, _protect_windows_path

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
    cleanup = (
        "import ctypes,shutil,sys,time\\n"
        "from pathlib import Path\\n"
        "p=int(sys.argv[1]); r=sys.argv[2]; k=ctypes.windll.kernel32\\n"
        "h=k.OpenProcess(0x00100000,False,p)\\n"
        "k.WaitForSingleObject(h,30000) if h else None\\n"
        "k.CloseHandle(h) if h else None\\n"
        "for attempt in range(150):\\n"
        "    try:\\n"
        "        shutil.rmtree(r); break\\n"
        "    except OSError:\\n"
        "        time.sleep(.2)\\n"
        "else:\\n"
        "    try: Path(r,'cleanup-error.txt').write_text('cleanup_failed')\\n"
        "    except OSError: pass\\n"
    )
    try:
        subprocess.Popen([sys._base_executable, "-c", cleanup, str(os.getpid()), str(root)],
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
            # 0x80070002: task does not exist. Other COM errors must surface.
            if getattr(exc, "hresult", None) in {-2147024894, -2147024893}:
                return None
            raise

    def register(self, root: Path, *, enabled: bool = True, trigger: bool = True):
        definition = self.service.NewTask(0)
        definition.RegistrationInfo.Description = OWNER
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


def _owned(snapshot: dict, root: Path) -> bool:
    path, arguments, working = _action(root)
    norm = lambda value: os.path.normcase(os.path.normpath(value))
    return (snapshot["description"] == OWNER and snapshot["action_type"] == 0
            and norm(snapshot["path"]) == norm(path) and snapshot["arguments"] == arguments
            and norm(snapshot["working_directory"]) == norm(working)
            and snapshot["trigger_type"] == 9 and _same_user(snapshot["trigger_user"])
            and _same_user(snapshot["principal_user"]) and snapshot["logon_type"] == 3
            and snapshot["run_level"] == 0 and snapshot["hidden"])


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
                    "installed": bool(snapshot), "last_bootstrap": last_bootstrap,
                    "code": "stale_install" if snapshot and not valid else
                    "enabled" if snapshot and snapshot["enabled"] else "disabled"}
        if action == "disable":
            if task:
                scheduler.delete()
            return {"ok": True, "enabled": False, "code": "disabled"}
        if action != "enable":
            raise ValueError(action)
        if not (all(path.is_file() for path in _paths(root)) if staged else _installed_release(root)):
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


def _restore_task_state(state: dict, root: Path, scheduler) -> None:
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
                and (root / "releases").is_dir() and not (root / "releases").is_symlink())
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
    ignored = {"mcclaude.py", "requirements.lock", "manifest.json", "dependency-manifest.json"}
    for folder, dirs, files in os.walk(release, followlinks=False):
        directory = Path(folder)
        for name in dirs:
            path = directory / name
            if path.is_symlink():
                raise ValueError("unexpected release link")
        dirs[:] = [name for name in dirs if name != "__pycache__"]
        for name in files:
            if name in ignored and directory == release or name.endswith(".pyc"):
                continue
            path = directory / name
            if path.is_symlink() or not path.is_file():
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
        if release.is_symlink() or not release.is_dir():
            return False
        app, lock, manifest, dependencies = (release / "mcclaude.py", release / "requirements.lock",
                                             release / "manifest.json", release / "dependency-manifest.json")
        python = release / "venv" / "Scripts" / "python.exe"
        pythonw = release / "venv" / "Scripts" / "pythonw.exe"
        if any(path.is_symlink() or not path.is_file() for path in (app, lock, manifest, dependencies, python, pythonw, release / "venv" / "pyvenv.cfg")):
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
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment", 0, winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
        try:
            old, kind = winreg.QueryValueEx(key, "Path")
        except FileNotFoundError:
            old, kind = "", winreg.REG_EXPAND_SZ
        entries = old.split(";") if old else []
        equivalent = lambda item: os.path.normcase(os.path.normpath(os.path.expandvars(item))) == os.path.normcase(os.path.normpath(str(bin_dir)))
        marker = bin_dir.parent / "path-owned"
        if add:
            if not any(map(equivalent, entries)):
                _atomic_text(marker, json.dumps({"entry": str(bin_dir), "before": old, "kind": kind, "phase": "pending"}))
                try:
                    winreg.SetValueEx(key, "Path", 0, kind, ";".join([*entries, str(bin_dir)]))
                    _atomic_text(marker, json.dumps({"entry": str(bin_dir), "before": old, "kind": kind, "phase": "owned"}))
                except Exception:
                    # The registry write is atomic; if it succeeded before a marker
                    # finalization error, remove only our literal appended entry.
                    current, current_kind = winreg.QueryValueEx(key, "Path")
                    parts = current.split(";")
                    if parts and parts[-1] == str(bin_dir):
                        winreg.SetValueEx(key, "Path", 0, current_kind, ";".join(parts[:-1]))
                    marker.unlink(missing_ok=True)
                    raise
        elif marker.is_file():
            raw = marker.read_text(encoding="utf-8")
            owned_entry = str(bin_dir) if raw == "1" else json.loads(raw)["entry"]
            if owned_entry != str(bin_dir):
                raise InstallFailure("path_ownership", "The McClaude PATH marker does not match this installation.")
            if owned_entry in entries:
                entries.remove(owned_entry)
                winreg.SetValueEx(key, "Path", 0, kind, ";".join(entries))
            marker.unlink()
    # Notify future Explorer-launched shells; current shell PATH is untouched.
    import ctypes
    ctypes.windll.user32.SendMessageTimeoutW(0xFFFF, 0x001A, 0, "Environment", 2, 1000, None)


def _path_snapshot(bin_dir: Path) -> tuple[int | None, bytes | None]:
    import winreg
    marker = bin_dir.parent / "path-owned"
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment", 0, winreg.KEY_READ) as key:
        try:
            value, _ = winreg.QueryValueEx(key, "Path")
        except FileNotFoundError:
            value = ""
    parts = value.split(";") if value else []
    index = parts.index(str(bin_dir)) if str(bin_dir) in parts else None
    return index, _read_optional(marker)


def _restore_path_snapshot(bin_dir: Path, snapshot: tuple[int | None, bytes | None]) -> None:
    import winreg
    index, marker_bytes = snapshot
    marker = bin_dir.parent / "path-owned"
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment", 0, winreg.KEY_READ | winreg.KEY_SET_VALUE) as key:
        try:
            value, kind = winreg.QueryValueEx(key, "Path")
        except FileNotFoundError:
            value, kind = "", winreg.REG_EXPAND_SZ
        parts = value.split(";") if value else []
        if index is not None and str(bin_dir) not in parts:
            parts.insert(min(index, len(parts)), str(bin_dir))
            winreg.SetValueEx(key, "Path", 0, kind, ";".join(parts))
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
    files = [_get_mcp_js_path()]
    if "claude" in agents:
        files.append(Path.home() / ".claude.json")
    if "codex" in agents:
        files.append(codex_config_path(config.get("codex_home")))
    return {path: _read_optional(path) for path in files} if agents else {}


def _all_registration_snapshot() -> dict[Path, bytes | None]:
    from installer import _get_mcp_js_path, codex_config_path
    config = load_config()
    files = (_get_mcp_js_path(), Path.home() / ".claude.json", codex_config_path(config.get("codex_home")))
    return {path: _read_optional(path) for path in files}


def _restore_files(snapshot: dict[Path, bytes | None]) -> None:
    for path, previous in snapshot.items():
        _restore_optional(path, previous)


def _refresh_registrations() -> dict:
    from installer import install_mcp_server, selected_agents
    config = load_config()
    agents = selected_agents(config) if config.get("token") and config.get("api_url") else []
    if not agents:
        return {}
    options = {"codex_home": config["codex_home"]} if config.get("codex_home") else {}
    try:
        result = install_mcp_server(config["token"], config["api_url"], agents, **options)
    except Exception:
        raise InstallFailure("registration_failed", "Could not refresh MCP registrations; prior settings were restored.") from None
    if any(not entry.get("ok") for entry in result.values()):
        raise InstallFailure("registration_failed", "Could not refresh MCP registrations; prior settings were restored.")
    return result


def _remove_owned_registrations() -> None:
    import tomlkit
    from installer import _get_mcp_js_path, codex_config_path
    config = load_config()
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


def _active_runtime_processes(root: Path, *, exclude_ancestors: bool = False) -> bool:
    """Fail closed if WMI cannot establish that no process uses a release."""
    import win32com.client
    try:
        service = win32com.client.GetObject("winmgmts:root/cimv2")
        processes = list(service.ExecQuery("SELECT ProcessId, ParentProcessId, CommandLine FROM Win32_Process WHERE Name='python.exe' OR Name='pythonw.exe'"))
        ignored = set()
        if exclude_ancestors:
            parents = {int(process.ProcessId): int(process.ParentProcessId) for process in processes}
            pid = os.getpid()
            while pid in parents and pid not in ignored:
                ignored.add(pid)
                pid = parents[pid]
            ignored.add(pid)
        prefix = os.path.normcase(str(root.resolve())) + os.sep
        return any(int(process.ProcessId) not in ignored and prefix in os.path.normcase(str(process.CommandLine or "")) for process in processes)
    except Exception:
        raise InstallFailure("process_check_failed", "Could not verify installed runtime processes are stopped.") from None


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


@_serialized
def install(*, enable_autostart: bool, root: Path | None = None, scheduler=None,
            manage_path: bool = True, create_environment: bool = True) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Per-user installation is supported only on Windows.")
    root = root or install_root()
    bundle, lock = _source_bundle()
    if not lock.is_file():
        raise InstallFailure("lock_missing", "The Windows dependency lock is missing from this release.")
    digest = hashlib.sha256(bundle.read_bytes() + lock.read_bytes()).hexdigest()
    release = root / "releases" / digest
    old_manifest = _read_optional(root / "current.json")
    old_launcher = _read_optional(root / "launcher.py")
    old_shim = _read_optional(root / "bin" / "mcclaude.cmd")
    old_path_owned = (root / "path-owned").is_file()
    old_task = autostart("status", root=root, scheduler=scheduler)
    stage = root / "releases" / (".stage-" + next(tempfile._get_candidate_names()))
    candidate_created = False
    bootstrap_created = False
    registration_snapshot = {}
    try:
        private_directory(root)
        private_directory(root / "releases")
        if release.exists():
            if not _verify_release(release, digest, runtime=create_environment, acl=create_environment):
                raise InstallFailure("release_corrupt", "An existing release failed integrity checks; inspect it before repair.")
        else:
            private_directory(stage)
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
        registration_snapshot = _registration_snapshot()
        registrations = _refresh_registrations()
        if enable_autostart:
            autostart("enable", root=root, scheduler=scheduler, staged=True)
        else:
            autostart("disable", root=root, scheduler=scheduler)
        if manage_path:
            _user_path(True, bin_dir)
        _atomic_text(root / "current.json", json.dumps({"version": digest}, sort_keys=True) + "\n")
        return {"ok": True, "code": "installed", "path": str(root), "version": digest,
                "autostart": enable_autostart, "registrations": registrations}
    except Exception as exc:
        errors = []
        for operation in (
            lambda: _restore_optional(root / "current.json", old_manifest),
            lambda: _restore_optional(root / "launcher.py", old_launcher),
            lambda: _restore_optional(root / "bin" / "mcclaude.cmd", old_shim),
            lambda: _restore_files(registration_snapshot),
            lambda: _restore_task_state(old_task, root, scheduler),
            lambda: _user_path(False, root / "bin") if manage_path and not old_path_owned else None,
            lambda: shutil.rmtree(release) if candidate_created else None,
            lambda: shutil.rmtree(root / "bootstrap") if bootstrap_created else None,
        ):
            try:
                operation()
            except Exception:
                errors.append("rollback step failed")
        if errors:
            raise InstallFailure("rollback_incomplete", "Install failed and rollback was incomplete; inspect the installation before retrying.") from None
        if isinstance(exc, (InstallFailure, ConfigError)):
            raise
        raise InstallFailure("install_failed", "McClaude installation failed; the prior release was restored.") from None
    finally:
        if stage.exists():
            try:
                shutil.rmtree(stage)
            except Exception:
                raise InstallFailure("rollback_incomplete", "Could not remove a staged release after failure; inspect the installation.") from None


@_serialized
def uninstall(*, stop: bool = False, purge: bool = False, root: Path | None = None,
              scheduler=None, manage_path: bool = True) -> dict:
    if sys.platform != "win32":
        raise InstallFailure("unsupported_platform", "Per-user installation is supported only on Windows.")
    root = root or install_root()
    if not root.exists():
        return {"ok": True, "code": "already_uninstalled", "config_preserved": True}
    if not _owned_install_root(root):
        raise InstallFailure("foreign_install", "Installation integrity failed; inspect it before removing files.")
    old_task = autostart("status", root=root, scheduler=scheduler)
    snapshots = _all_registration_snapshot()
    path_snapshot = _path_snapshot(root / "bin") if manage_path else (None, None)
    from daemon import daemon_stop
    task_changed = False
    path_changed = False
    deferred = (os.environ.get("MCCLAUDE_DEFER_CLEANUP") == "1"
                and Path(sys.executable).resolve().is_relative_to(root.resolve()))
    try:
        autostart("disable", root=root, scheduler=scheduler)
        task_changed = True
        state = daemon_stop()
        if state.get("daemon") != "stopped" or state.get("mount") not in {"unmounted", "unsupported"}:
            raise InstallFailure("daemon_active", "Could not confirm the daemon stopped and drive unmounted; retry uninstall.")
        if _active_runtime_processes(root, exclude_ancestors=deferred):
            raise InstallFailure("runtime_active", "An installed McClaude process is still active; close its TUI and run uninstall from a portable source bundle.")
        _remove_owned_registrations()
        if manage_path:
            _user_path(False, root / "bin")
            path_changed = True
    except Exception as exc:
        errors = []
        for operation in (
            lambda: _restore_files(snapshots),
            lambda: _restore_path_snapshot(root / "bin", path_snapshot) if path_changed else None,
            lambda: _restore_task_state(old_task, root, scheduler) if task_changed else None,
        ):
            try:
                operation()
            except Exception:
                errors.append("rollback step failed")
        if errors:
            raise InstallFailure("uninstall_rollback_incomplete", "Uninstall failed and integration rollback was incomplete; inspect the installation.") from None
        if isinstance(exc, InstallFailure):
            raise
        raise InstallFailure("uninstall_failed", "Uninstall stopped before deleting the runtime; retry after checking integrations.") from None
    if deferred:
        _atomic_text(root / "cleanup-pending", "1\n")
    else:
        try:
            shutil.rmtree(root)
        except Exception:
            raise InstallFailure("uninstall_partial", "Daemon and mount are stopped, but installed files could not be removed; close McClaude processes and retry cleanup.") from None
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
