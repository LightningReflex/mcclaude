"""
Configuration management for McClaude.

Stores config at %APPDATA%/mcclaude/config.json (Windows)
or ~/.config/mcclaude/config.json (Linux/macOS).
"""

import json
import os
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


def load_config() -> dict:
    """Load config from disk. Returns empty dict if no config exists."""
    if not CONFIG_FILE.exists():
        return {}
    try:
        with open(CONFIG_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
            return data if isinstance(data, dict) else {}
    except (json.JSONDecodeError, OSError):
        return {}


def save_config(config: dict) -> None:
    """Replace the saved config atomically with a private file."""
    private_directory(CONFIG_DIR)
    write_private_json(CONFIG_FILE, config)


def private_directory(path: Path) -> None:
    """Create or restrict an application-owned directory to this user."""
    if sys.platform == "win32":
        import pywintypes

        try:
            _private_windows_directory(path)
        except pywintypes.error as exc:
            raise PermissionError("Could not make the McClaude data directory private") from exc
    else:
        path.mkdir(mode=0o700, parents=True, exist_ok=True)
        if path.is_symlink() or path.stat().st_uid != os.getuid():
            raise PermissionError("McClaude data directory must belong to this user")
        path.chmod(0o700)


def _private_windows_directory(path: Path) -> None:
    import ntsecuritycon
    import pywintypes
    import win32api
    import win32file
    import win32security

    token = win32security.OpenProcessToken(win32api.GetCurrentProcess(), ntsecuritycon.TOKEN_QUERY)
    try:
        sid = win32security.GetTokenInformation(token, win32security.TokenUser)[0]
    finally:
        token.Close()
    acl = win32security.ACL()
    acl.AddAccessAllowedAceEx(
        win32security.ACL_REVISION,
        win32security.OBJECT_INHERIT_ACE | win32security.CONTAINER_INHERIT_ACE,
        ntsecuritycon.FILE_ALL_ACCESS, sid,
    )
    path.parent.mkdir(parents=True, exist_ok=True)
    security = pywintypes.SECURITY_ATTRIBUTES()
    security.SECURITY_DESCRIPTOR.SetSecurityDescriptorDacl(True, acl, False)
    try:
        win32file.CreateDirectory(str(path), security)
    except pywintypes.error as exc:
        if exc.winerror != 183:  # ERROR_ALREADY_EXISTS
            raise
    if not path.is_dir() or path.lstat().st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        raise PermissionError("McClaude data path must be a regular directory")
    owner = win32security.GetNamedSecurityInfo(
        str(path), win32security.SE_FILE_OBJECT, win32security.OWNER_SECURITY_INFORMATION,
    ).GetSecurityDescriptorOwner()
    if owner != sid:
        raise PermissionError("McClaude data directory must belong to this user")
    win32security.SetNamedSecurityInfo(
        str(path), win32security.SE_FILE_OBJECT,
        win32security.DACL_SECURITY_INFORMATION | win32security.PROTECTED_DACL_SECURITY_INFORMATION,
        None, None, acl, None,
    )


def write_private_json(path: Path, data: dict) -> None:
    """Write into an already-private directory, then atomically replace."""
    descriptor, temporary = tempfile.mkstemp(dir=path.parent)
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
