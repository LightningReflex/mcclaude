"""
Configuration management for McClaude.

Stores config at %APPDATA%/mcclaude/config.json (Windows)
or ~/.config/mcclaude/config.json (Linux/macOS).
"""

import json
import os
import secrets
import stat
import sys
import tempfile
import time
from pathlib import Path


def _get_config_dir() -> Path:
    if override := os.environ.get("MCCLAUDE_CONFIG_DIR"):
        return Path(override).expanduser().resolve()
    appdata = os.environ.get("APPDATA")
    if appdata:
        return Path(appdata) / "mcclaude"
    return Path.home() / ".config" / "mcclaude"


CONFIG_DIR = _get_config_dir()
CONFIG_FILE = CONFIG_DIR / "config.json"


class ConfigError(Exception):
    """Public configuration failure whose message contains no supplied values."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


class ClientConfig(dict):
    def __repr__(self):
        return "<McClaude client settings>"


def load_config() -> dict:
    """Load config from disk. Returns empty dict if no config exists."""
    inaccessible = False
    try:
        with open(CONFIG_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            return ClientConfig(data)
        del data
    except FileNotFoundError:
        return ClientConfig()
    except (ValueError, RecursionError):
        pass
    except OSError:
        inaccessible = True
    if inaccessible:
        _config_access_failure()
    raise ConfigError("invalid_config", "McClaude settings must be a UTF-8 JSON object.")


def _config_access_failure():
    raise ConfigError("data_access", "Could not securely access McClaude settings.") from None


def protect_config() -> None:
    """Tighten an existing credential file before use or replacement."""
    try:
        private_directory(CONFIG_DIR)
        if sys.platform == "win32":
            _protect_windows_path(CONFIG_FILE, directory=False, missing_ok=True)
        else:
            try:
                fd = os.open(CONFIG_FILE, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            except FileNotFoundError:
                return
            try:
                info = os.fstat(fd)
                if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or info.st_nlink != 1:
                    raise PermissionError
                os.fchmod(fd, 0o600)
            finally:
                os.close(fd)
        return
    except Exception:
        pass
    _config_access_failure()


def save_config(config: dict) -> None:
    """Replace the saved config atomically with a private file."""
    protect_config()
    try:
        write_private_json(CONFIG_FILE, config)
        return
    except Exception:
        pass
    _config_access_failure()


def private_directory(path: Path) -> None:
    """Create or restrict an application-owned directory to this user."""
    if sys.platform == "win32":
        import pywintypes

        try:
            _private_windows_directory(path)
        except pywintypes.error:
            pass
        else:
            return
        raise PermissionError("Could not make the McClaude data directory private")
    else:
        path.mkdir(mode=0o700, parents=True, exist_ok=True)
        if path.is_symlink() or path.stat().st_uid != os.getuid():
            raise PermissionError("McClaude data directory must belong to this user")
        path.chmod(0o700)


def _windows_security(directory: bool):
    import ntsecuritycon
    import pywintypes
    import win32api
    import win32security

    token = win32security.OpenProcessToken(win32api.GetCurrentProcess(), ntsecuritycon.TOKEN_QUERY)
    try:
        sid = win32security.GetTokenInformation(token, win32security.TokenUser)[0]
    finally:
        token.Close()
    owner = win32security.ConvertSidToStringSid(sid)
    inheritance = "OICI" if directory else ""
    security = pywintypes.SECURITY_ATTRIBUTES()
    # TokenOwner can be Administrators on linked elevated tokens. Explicitly
    # select TokenUser and protect the ACL before the object becomes visible.
    security.SECURITY_DESCRIPTOR = win32security.ConvertStringSecurityDescriptorToSecurityDescriptor(
        f"O:{owner}D:P(A;{inheritance};FA;;;{owner})", 1,
    )
    return sid, security


def _private_windows_directory(path: Path) -> None:
    import pywintypes
    import win32file

    path.parent.mkdir(parents=True, exist_ok=True)
    _, security = _windows_security(directory=True)
    try:
        win32file.CreateDirectory(str(path), security)
    except pywintypes.error as exc:
        if exc.winerror != 183:  # ERROR_ALREADY_EXISTS
            raise
    _protect_windows_path(path, directory=True)


def _protect_windows_path(path: Path, *, directory: bool, missing_ok: bool = False) -> None:
    import ntsecuritycon
    import pywintypes
    import win32file
    import win32security

    sid, security = _windows_security(directory)
    try:
        handle = win32file.CreateFile(
            str(path), ntsecuritycon.READ_CONTROL | ntsecuritycon.WRITE_DAC | ntsecuritycon.FILE_READ_ATTRIBUTES,
            win32file.FILE_SHARE_READ | win32file.FILE_SHARE_WRITE | win32file.FILE_SHARE_DELETE,
            None, win32file.OPEN_EXISTING,
            win32file.FILE_FLAG_OPEN_REPARSE_POINT | win32file.FILE_FLAG_BACKUP_SEMANTICS, None,
        )
    except pywintypes.error as exc:
        if missing_ok and exc.winerror in {2, 3}:
            return
        raise
    try:
        info = win32file.GetFileInformationByHandle(handle)
        attrs, links = info[0], info[7]
        if (attrs & stat.FILE_ATTRIBUTE_REPARSE_POINT
                or bool(attrs & stat.FILE_ATTRIBUTE_DIRECTORY) != directory
                or (not directory and links != 1)):
            raise PermissionError("McClaude data path has an unexpected file type")
        object_type = win32security.SE_FILE_OBJECT
        owner = win32security.GetSecurityInfo(
            handle, object_type, win32security.OWNER_SECURITY_INFORMATION,
        ).GetSecurityDescriptorOwner()
        if owner != sid:
            raise PermissionError("McClaude data path must belong to this user")
        win32security.SetSecurityInfo(
            handle, object_type,
            win32security.DACL_SECURITY_INFORMATION | win32security.PROTECTED_DACL_SECURITY_INFORMATION,
            None, None, security.SECURITY_DESCRIPTOR.GetSecurityDescriptorDacl(), None,
        )
    finally:
        handle.Close()


def _private_json_temp(parent: Path):
    if sys.platform != "win32":
        return tempfile.mkstemp(dir=parent)
    import msvcrt
    import win32file

    _, security = _windows_security(directory=False)
    path = parent / (".mcclaude-" + secrets.token_hex(16) + ".tmp")
    handle = win32file.CreateFile(
        str(path), win32file.GENERIC_WRITE, 0, security, win32file.CREATE_NEW,
        win32file.FILE_ATTRIBUTE_NORMAL, None,
    )
    try:
        descriptor = msvcrt.open_osfhandle(int(handle), os.O_WRONLY | os.O_BINARY)
        handle.Detach()  # The CRT descriptor owns the handle from here.
    except Exception:
        handle.Close()
        path.unlink(missing_ok=True)
        raise
    return descriptor, path


def write_private_json(path: Path, data: dict) -> None:
    """Write into an already-private directory, then atomically replace."""
    descriptor, temporary = _private_json_temp(path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2)
            f.flush()
            os.fsync(f.fileno())
        deadline = time.monotonic() + 1
        while True:
            try:
                os.replace(temporary, path)
                break
            except PermissionError:
                if sys.platform != "win32" or time.monotonic() >= deadline:
                    raise
                time.sleep(0.025)
    finally:
        Path(temporary).unlink(missing_ok=True)
