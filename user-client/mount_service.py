"""Own the WebDAV listener and the native mapping for one daemon."""

from __future__ import annotations

import errno
import hashlib
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
from dataclasses import asdict, dataclass, field, replace
from enum import Enum
from pathlib import Path
from urllib.parse import urlsplit

from cheroot.wsgi import Server as CherootServer
from requests.adapters import HTTPAdapter
from wsgidav.wsgidav_app import WsgiDAVApp

from api import McclaudeAPI
from config import CONFIG_DIR, ConfigError, load_config, write_private_json
from drive import DAV_PORT, McclaudeDAVProvider


DAV_SHUTDOWN_GRACE = 3
RELAY_PROBE_TIMEOUT = 3
RELAY_PROBE_PROCESS_TIMEOUT = RELAY_PROBE_TIMEOUT - 0.5
RELAY_REFRESH_INTERVAL = 15
EXPLORER_MOUNT_POINTS = r"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2"
EXPLORER_LABEL_VALUE = "_LabelFromReg"
EXPLORER_DRIVE_LABEL = "McClaude"
EXPLORER_LABEL_WAIT = 0.15
LEGACY_MAPPING_VERSION = 1
FRIENDLY_MAPPING_VERSION = 2
FRIENDLY_DAV_LEAF = "McClaude"
POSIX_MAPPING_VERSION = 3
MOUNT_PLATFORMS = ("win32", "linux", "darwin")


def _drive_label(drive: str) -> str:
    return drive if drive.startswith("/") else f"{drive}:"


def _valid_folder(folder: str) -> bool:
    return (isinstance(folder, str) and folder.startswith("/") and not folder.startswith("//")
            and folder != "/" and ".." not in Path(folder).parts and str(Path(folder)) == folder
            and not any(ord(ch) < 32 for ch in folder) and len(os.fsencode(folder)) <= 1024)


def mount_folder(raw: str) -> str:
    if isinstance(raw, str) and raw.startswith("~/"):
        raw = str(Path(raw).expanduser())
    if not _valid_folder(raw):
        raise DaemonError("invalid_config", "Set mount_path to an absolute folder or a path under ~/.")
    path = Path(raw)
    if path == Path.home() or path in CONFIG_DIR.parents or path == CONFIG_DIR or CONFIG_DIR in path.parents:
        raise DaemonError("invalid_config", "Choose a separate folder outside McClaude's configuration directory.")
    return raw


def explorer_mount_point_key(target: str) -> str:
    return EXPLORER_MOUNT_POINTS + "\\" + target.rstrip("\\").replace("\\", "#")


class LabelOutcome(Enum):
    APPLIED = "applied"
    ALREADY_FRIENDLY = "already_friendly"
    CUSTOM_PRESERVED = "custom_preserved"
    SKIPPED = "skipped"
    UNAVAILABLE = "unavailable"


class DaemonError(Exception):
    def __init__(self, code: str, message: str, *, state: dict | None = None):
        super().__init__(message)
        self.code = code
        self.state = state or {}


@dataclass(frozen=True)
class MountConfig:
    drive: str
    port: int
    url: str = field(repr=False)
    token: str = field(repr=False)


def saved_mount_settings() -> MountConfig:
    cfg = load_config()
    url, token = cfg.get("api_url"), cfg.get("token")
    try:
        address = urlsplit(url) if isinstance(url, str) else None
        valid = address and address.scheme in {"http", "https"} and address.hostname
        if not valid or not isinstance(token, str) or not token.strip():
            raise ValueError
        _ = address.port  # Validate the optional URL port.
    except ValueError:
        raise DaemonError("config_required", "Run McClaude setup and save a valid relay URL and token.") from None
    drive = cfg.get("drive_letter", "M")
    port = cfg.get("dav_port", DAV_PORT)
    if sys.platform in ("darwin", "linux"):
        drive = mount_folder(cfg.get("mount_path", "~/McClaude"))
    elif not isinstance(drive, str) or not re.fullmatch(r"[A-Za-z]:?", drive):
        raise DaemonError("invalid_config", "Set drive_letter to a Windows drive letter in McClaude config.")
    else:
        drive = drive[0].upper()
    if type(port) is not int or not 1 <= port <= 65535:
        raise DaemonError("invalid_config", "Set dav_port to an integer from 1 to 65535 in McClaude config.")
    return MountConfig(drive, port, url.rstrip("/"), token)


def windows_logon() -> str:
    if sys.platform != "win32":
        return "local"
    import win32api
    import win32security

    token = win32security.OpenProcessToken(win32api.GetCurrentProcess(), 8)
    try:
        return str(win32security.GetTokenInformation(token, win32security.TokenStatistics)["AuthenticationId"])
    finally:
        token.Close()


@dataclass(frozen=True)
class Mapping:
    drive: str
    port: int
    share: str
    version: int = LEGACY_MAPPING_VERSION

    @property
    def dav_path(self) -> str:
        root = f"/{self.share}"
        if self.version in (FRIENDLY_MAPPING_VERSION, POSIX_MAPPING_VERSION):
            return f"{root}/{FRIENDLY_DAV_LEAF}"
        return root

    @property
    def remote(self) -> str:
        return f"\\\\127.0.0.1@{self.port}\\DavWWWRoot" + self.dav_path.replace("/", "\\")

    @property
    def explorer_remote(self) -> str:
        # Explorer's WebDAV form omits DavWWWRoot but retains the full collection path.
        return f"\\\\127.0.0.1@{self.port}" + self.dav_path.replace("/", "\\")

    def matches(self, target: str) -> bool:
        return target.rstrip("\\").casefold() in {self.remote.casefold(), self.explorer_remote.casefold()}


def _cache_profile(settings: MountConfig) -> str:
    # Separate pending writes belonging to different remote accounts.
    return hashlib.sha256(json.dumps(["mcclaude/vfs", settings.url, settings.token]).encode()).hexdigest()


@dataclass(frozen=True)
class PosixMapping(Mapping):
    profile: str = field(default="", repr=False)

    @property
    def device(self) -> str:
        # The mount table is public. Do not put the WebDAV share name there.
        return "mcclaude-" + hashlib.sha256(self.share.encode()).hexdigest()[:32]

    def matches(self, target: str) -> bool:
        return target == self.device

    def same_settings(self, settings: MountConfig) -> bool:
        return (self.drive, self.port, self.profile) == (settings.drive, settings.port, _cache_profile(settings))


def read_mapping(journal: Path) -> Mapping | None:
    try:
        data = json.loads(journal.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            raise ValueError
        posix = data.get("version") == POSIX_MAPPING_VERSION
        mapping = PosixMapping(**data) if posix else Mapping(**data)
        if (type(mapping.port) is not int or not 1 <= mapping.port <= 65535
                or not re.fullmatch(r"mc-[0-9a-f]{32}", mapping.share)
                or type(mapping.version) is not int):
            raise ValueError
        if posix:
            if (sys.platform in ("linux", "darwin") and _valid_folder(mapping.drive)
                    and re.fullmatch(r"[0-9a-f]{64}", mapping.profile)):
                return mapping
        elif (re.fullmatch(r"[A-Z]", mapping.drive)
              and ("version" not in data or mapping.version == FRIENDLY_MAPPING_VERSION)):
            return mapping
    except FileNotFoundError:
        return None
    except (OSError, ValueError, TypeError):
        pass
    raise DaemonError("mapping_state_invalid", "Could not safely read the McClaude mapping journal.")


def _in_dav_share(path: str, share: str) -> bool:
    path, share = path.lower(), share.lower()
    return path == share or path.startswith(share + "/")


class MappingDAVApp(WsgiDAVApp):
    def resolve_provider(self, path):
        # Match Windows path casing without changing the configured share used in hrefs and MOVE.
        for share, provider in self.provider_map.items():
            if _in_dav_share(path, share):
                return share, provider
        return None, None


class WindowsDrive:
    """Inspect drive letters without opening their files or contacting their servers."""

    @staticmethod
    def target(drive: str) -> str:
        import pywintypes
        import win32file
        import win32wnet

        try:
            return win32wnet.WNetGetConnection(f"{drive}:")
        except pywintypes.error as exc:
            if exc.winerror not in {1200, 2250}:  # bad device / not connected
                raise DaemonError("mapping_unknown", f"Could not inspect {drive}: (Windows error {exc.winerror}).") from None
        try:
            win32file.QueryDosDevice(f"{drive}:")
        except pywintypes.error as exc:
            if exc.winerror in {2, 3}:
                return ""
            raise DaemonError("mapping_unknown", f"Could not inspect {drive}: (Windows error {exc.winerror}).") from None
        return "occupied"

    @staticmethod
    def mount(mapping: Mapping) -> None:
        import pywintypes
        import win32netcon
        import win32serviceutil
        import win32wnet

        try:
            if win32serviceutil.QueryServiceStatus("WebClient")[1] == 1:  # SERVICE_STOPPED
                win32serviceutil.StartService("WebClient")
        except pywintypes.error:
            pass  # The redirector may start it on demand.
        resource = win32wnet.NETRESOURCE()
        resource.dwType = win32netcon.RESOURCETYPE_DISK
        resource.lpLocalName = f"{mapping.drive}:"
        resource.lpRemoteName = mapping.remote
        try:
            win32wnet.WNetAddConnection2(resource, None, None, 4)  # CONNECT_TEMPORARY
        except pywintypes.error as exc:
            if exc.winerror in {85, 1202}:
                raise DaemonError("drive_conflict", f"{mapping.drive}: already has a mapping.") from None
            raise DaemonError(
                "mount_failed",
                f"Windows could not map {mapping.drive}: (error {exc.winerror}). Check the WebClient service.",
            ) from None

    @staticmethod
    def unmount(mapping: Mapping) -> None:
        import pywintypes
        import win32wnet

        if not mapping.matches(WindowsDrive.target(mapping.drive)):
            raise DaemonError("drive_conflict", f"The mapping for {mapping.drive}: changed during unmount.")
        try:
            win32wnet.WNetCancelConnection2(f"{mapping.drive}:", 0, False)
        except pywintypes.error as exc:
            if exc.winerror != 2250:  # mapping was already removed
                raise DaemonError(
                    "unmount_failed",
                    f"Windows could not unmap {mapping.drive}: (error {exc.winerror}). Close open drive files and retry.",
                ) from None

    def set_label(self, mapping: Mapping) -> LabelOutcome:
        """Set a missing or empty label on the verified mapping's exact key."""
        if sys.platform != "win32" or not mapping.matches(self.target(mapping.drive)):
            return LabelOutcome.SKIPPED
        import winreg

        with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, explorer_mount_point_key(mapping.explorer_remote),
                                access=winreg.KEY_QUERY_VALUE | winreg.KEY_SET_VALUE) as key:
            if not mapping.matches(self.target(mapping.drive)):
                return LabelOutcome.SKIPPED
            try:
                value, _ = winreg.QueryValueEx(key, EXPLORER_LABEL_VALUE)
            except FileNotFoundError:
                value = ""
            if value != "":
                return LabelOutcome.ALREADY_FRIENDLY if value == EXPLORER_DRIVE_LABEL else LabelOutcome.CUSTOM_PRESERVED
            # Winreg has separate query and write operations for values.
            winreg.SetValueEx(key, EXPLORER_LABEL_VALUE, 0, winreg.REG_SZ, EXPLORER_DRIVE_LABEL)
            return LabelOutcome.APPLIED

    def notify_label(self, mapping: Mapping) -> bool:
        if sys.platform != "win32":
            return False
        from win32com.shell import shell, shellcon

        if not mapping.matches(self.target(mapping.drive)):
            return False
        drive_item, _ = shell.SHILCreateFromPath(f"{mapping.drive}:\\", 0)
        # A root PIDL is scoped to the letter. Queued delivery is a best-effort repaint.
        # Revalidate the exact mapped target immediately before dispatch.
        if not mapping.matches(self.target(mapping.drive)):
            return False
        shell.SHChangeNotify(shellcon.SHCNE_UPDATEITEM, shellcon.SHCNF_IDLIST | shellcon.SHCNF_FLUSHNOWAIT,
                             drive_item, None)
        return True

class ExclusiveDAVServer(CherootServer):
    """Keep the Windows redirector's fixed port exclusive to this listener."""

    @staticmethod
    def bind_socket(sock, address):
        try:
            if sys.platform == "win32":
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            return CherootServer.bind_socket(sock, address)
        except OSError:
            sock.close()
            raise


@dataclass
class RelayCheck:
    settings: MountConfig
    entry: Path
    started: float = field(default_factory=time.monotonic)
    done: threading.Event = field(default_factory=threading.Event)
    servers: int | None = None
    timed_out: bool = False

    def run(self) -> None:
        try:
            # HTTP read timeouts bound inactivity. A process deadline also bounds
            # DNS, response headers, and continuously arriving response bytes.
            reply = subprocess.run(
                [sys.executable, str(self.entry), "_check_relay"],
                input=json.dumps([self.settings.url, self.settings.token]).encode("utf-8"),
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                timeout=max(0, self.started + RELAY_PROBE_PROCESS_TIMEOUT - time.monotonic()),
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if reply.returncode == 0:
                self.servers = int(reply.stdout)
            self.timed_out = reply.returncode == 2
        except subprocess.TimeoutExpired:
            self.timed_out = True
        except (OSError, ValueError):
            pass
        finally:
            self.done.set()

    def status(self) -> dict:
        if self.servers is not None:
            return {"relay": "ready", "server_count": self.servers}
        if self.done.is_set() or time.monotonic() - self.started >= RELAY_PROBE_TIMEOUT:
            return {"relay": "unavailable"}
        return {"relay": "checking"}


def run_relay_probe() -> int:
    # Bound the helper even if its daemon exits during a background check.
    deadline = threading.Timer(RELAY_PROBE_PROCESS_TIMEOUT, os._exit, args=(2,))
    deadline.daemon = True
    deadline.start()
    try:
        url, token = json.load(sys.stdin)
        api = McclaudeAPI(url, token)
        api.timeout = (1, 1)
        with api.session:
            for scheme in ("http://", "https://"):
                api.session.mount(scheme, HTTPAdapter(max_retries=0))
            print(len(api.list_servers()))
        return 0
    except Exception:
        return 1  # Transport or upstream errors may contain credentials.
    finally:
        deadline.cancel()


def _offline_dav(environ, start_response):
    start_response("503 Service Unavailable", [("Content-Length", "0")])
    return [b""]


class MountService:
    def __init__(self, runtime: Path, logon: str, *, probe_entry: Path | None = None):
        self.journal = runtime / f"mapping-{logon}.json"
        self.pending = runtime / f"pending-mapping-{logon}.json"
        self.probe_entry = probe_entry or Path(__file__).with_name("cli.py")
        self.native = WindowsDrive() if sys.platform == "win32" else None
        if sys.platform in ("linux", "darwin"):
            from posix_mount import PosixDrive
            self.native = PosixDrive(runtime)
        self._label_lock = threading.Lock()
        self._label_done = threading.Event()
        self._label_done.set()
        self._label_mapping = None
        self._label_next = None
        self._label_outcome: LabelOutcome | None = None
        self.server = None
        self.thread = None
        self.active_settings = None
        self.relay_check = None
        self.active_relay = None
        self.drains = []

    def has_mapping_state(self) -> bool:
        for path in (self.journal, self.pending):
            try:
                path.lstat()
            except FileNotFoundError:
                continue
            return True
        return False

    def label_status(self, result: dict, *, committed: Mapping | None = None) -> dict:
        """Join or start the current Windows label probe outside the drive-operation lock."""
        if not hasattr(self.native, "set_label") or result["mount"] not in {"mounted", "config_changed", "orphaned"}:
            return result
        with self._label_lock:
            if self._label_done.is_set():
                done = self._label_done = threading.Event()
                self._label_mapping = committed
                try:
                    threading.Thread(target=self._probe_labels, args=(done,),
                                     name="mcclaude-explorer-label", daemon=True).start()
                except Exception:
                    self._label_outcome = LabelOutcome.UNAVAILABLE
                    done.set()
            elif committed is not None and committed != self._label_mapping:
                # Retain one follow-up when the drive changes during a probe.
                self._label_next = committed
            done = self._label_done

        done.wait(EXPLORER_LABEL_WAIT)
        with self._label_lock:
            if self._label_outcome is LabelOutcome.UNAVAILABLE:
                result["warnings"] = [{"code": "explorer_label_unavailable",
                                       "message": "Could not apply or refresh the McClaude label in Explorer"}]
            elif self._label_outcome is LabelOutcome.SKIPPED or not self._label_done.is_set():
                result["warnings"] = [{"code": "explorer_label_pending",
                                       "message": "Explorer label update is pending"}]
            elif self._label_outcome is LabelOutcome.CUSTOM_PRESERVED:
                result["explorer_label"] = LabelOutcome.CUSTOM_PRESERVED.value
        return result

    def _probe_labels(self, done: threading.Event) -> None:
        while True:
            with self._label_lock:
                self._label_next = None
            current = latest = None
            outcome = LabelOutcome.SKIPPED
            try:
                # Resolve the current mapping even if a newer mount superseded the request.
                current = self._committed_label_mapping()
                with self._label_lock:
                    self._label_mapping = current
                    if self._label_next == current:
                        self._label_next = None
                if current:
                    candidate = self.native.set_label(current)
                    latest = self._committed_label_mapping()
                    if latest == current and (
                        candidate is LabelOutcome.CUSTOM_PRESERVED
                        or (candidate in (LabelOutcome.APPLIED, LabelOutcome.ALREADY_FRIENDLY)
                            and self.native.notify_label(current))
                    ):
                        latest = self._committed_label_mapping()
                        if latest == current and current.matches(self.native.target(current.drive)):
                            outcome = candidate
            except Exception:
                # Registry, Shell and mapping errors can carry private paths.
                outcome = LabelOutcome.UNAVAILABLE
            with self._label_lock:
                followup = self._label_next is not None or (latest is not None and latest != current)
                if outcome is LabelOutcome.UNAVAILABLE or (not followup and outcome is not LabelOutcome.SKIPPED):
                    self._label_outcome = outcome
                elif self._label_outcome is not LabelOutcome.UNAVAILABLE:
                    self._label_outcome = LabelOutcome.SKIPPED
                if followup:
                    continue
                done.set()
                return

    def _committed_label_mapping(self) -> Mapping | None:
        current = read_mapping(self.journal)
        pending = read_mapping(self.pending)
        return current if pending in (None, current) else None

    def status(self, same_logon: bool) -> dict:
        default = str(Path.home() / "McClaude") if sys.platform in ("darwin", "linux") else "M:"
        result = {"configured": False, "drive": default, "dav_port": None, "mount": "unmounted", "relay": "unchecked"}
        saved = None
        try:
            saved = saved_mount_settings()
        except ConfigError as exc:
            result["config_error"] = {"code": exc.code, "message": str(exc)}
        except DaemonError as exc:
            if exc.code == "invalid_config" and sys.platform in ("linux", "darwin"):
                result["config_error"] = {"code": exc.code, "message": str(exc)}
        if saved:
            result.update(configured=True, drive=_drive_label(saved.drive))
        if self.native is None:
            return {**result, "mount": "unsupported"}
        if not same_logon:
            return {**result, "mount": "other_session"}
        try:
            mapping = read_mapping(self.journal)
            pending = read_mapping(self.pending)
        except DaemonError:
            return {**result, "mount": "recovery_required"}
        if mapping is not None:
            result["mapping_version"] = mapping.version
        if pending and pending != mapping:
            return {**result, "mount": "recovery_required", "pending_mapping_version": pending.version}
        if mapping is None:
            return {**result, "mount": "draining" if self.draining() else "unmounted"}
        result.update(drive=_drive_label(mapping.drive), dav_port=mapping.port)
        if isinstance(mapping, PosixMapping) and (saved is None or not mapping.same_settings(saved)):
            result["unmount_first"] = True
        try:
            target = self.native.target(mapping.drive)
        except Exception:
            return {**result, "mount": "unknown"}
        if not target:
            return {**result, "mount": "mapping_lost"}
        if not mapping.matches(target):
            return {**result, "mount": "drive_conflict"}
        if (not self.server or not self.thread.is_alive()
                or (isinstance(mapping, PosixMapping) and not self.native.running())):
            return {**result, "mount": "orphaned"}
        check = self.active_relay
        if check:
            result.update(check.status())
        state = "mounted" if saved == self.active_settings else "config_changed"
        return {**result, "mount": state}

    def refresh_relay(self) -> None:
        """Refresh asynchronously while preserving the previous result until it completes."""
        if self.active_settings is None:
            return
        if self.active_relay is None or time.monotonic() - self.active_relay.started >= RELAY_REFRESH_INTERVAL:
            check = self._start_relay_check(self.active_settings)
            if check:
                self.active_relay = check

    def _start_relay_check(self, settings: MountConfig, *, force=False) -> RelayCheck | None:
        current = self.relay_check
        if current:
            if not current.done.is_set():
                return current if current.settings == settings else None
            if (not force and current.settings == settings
                    and time.monotonic() - current.started < RELAY_REFRESH_INTERVAL):
                return current
        self.relay_check = RelayCheck(settings, self.probe_entry)
        threading.Thread(target=self.relay_check.run, name="mcclaude-relay-check", daemon=True).start()
        return self.relay_check

    def _require_relay(self, settings: MountConfig) -> RelayCheck:
        check = self._start_relay_check(settings, force=True)
        if settings == self.active_settings and check:
            self.active_relay = check
        if check and check.done.wait(RELAY_PROBE_TIMEOUT) and check.servers is not None:
            return check
        state = self.status(True)
        state["relay"] = "unavailable"
        state.pop("server_count", None)
        if not check or not check.done.is_set() or check.timed_out:
            raise DaemonError("relay_timeout", "Relay readiness check timed out.", state=state)
        raise DaemonError("relay_unavailable", "Could not list servers. Check the relay URL, token, and connection.", state=state)

    def mount(self) -> Mapping:
        if self.native is None:
            raise DaemonError("unsupported_platform", "Mounting is available on Windows, Linux and macOS.")
        if self.draining():
            raise DaemonError("webdav_draining", "WebDAV is finishing previous requests. Retry once it has drained.", state=self.status(True))
        settings = saved_mount_settings()
        previous = read_mapping(self.journal)
        pending = read_mapping(self.pending)
        if pending:
            if pending != previous:
                raise DaemonError("mount_recovery_required", "Resolve the previous mapping transaction with unmount or stop.")
            self.pending.unlink(missing_ok=True)

        if isinstance(previous, PosixMapping) and not previous.same_settings(settings):
            raise DaemonError("mount_recovery_required", "Unmount the previous folder before changing mount settings.")

        if (previous and previous.version == LEGACY_MAPPING_VERSION
                and not (self.server and self.thread.is_alive())
                and previous.matches(self.native.target(previous.drive))):
            # Recover service on the exact legacy UNC before attempting any replacement.
            legacy_settings = replace(settings, drive=previous.drive, port=previous.port)
            self._resume_mapping(previous, legacy_settings, None, owned=True)

        target = self.native.target(settings.drive)
        owned = bool(previous and previous.drive == settings.drive and previous.matches(target))
        if target and not owned:
            raise DaemonError("drive_conflict", f"{_drive_label(settings.drive)} is already in use. Choose another mount location.")
        readiness = self._require_relay(settings)
        if isinstance(previous, PosixMapping) and (not owned or not self.native.running()):
            # A matching mount table entry alone may be a dead FUSE connection.
            # Retire an orphan, wait for its lease, then create a fresh child.
            self._remove_mapping(previous)
            owned = False
        if (previous and previous.version in (FRIENDLY_MAPPING_VERSION, POSIX_MAPPING_VERSION)
                and (previous.drive, previous.port) == (settings.drive, settings.port)):
            self._resume_mapping(previous, settings, readiness, owned)
            return previous
        return self._replace_mapping(previous, settings, readiness)

    def _resume_mapping(self, mapping: Mapping, settings: MountConfig, readiness: RelayCheck | None, owned: bool) -> None:
        if self.server and self.thread.is_alive():
            app = self._dav_app(mapping, settings) if self.active_settings != settings else None
            if not owned:
                self._map_drive(mapping)
            if app is not None:
                self.server.wsgi_app = app
        else:
            server, thread = self._start_dav(mapping.port, self._dav_app(mapping, settings))
            try:
                if not owned:
                    self._map_drive(mapping)
            except Exception:
                self._retire(server)
                raise
            self.server, self.thread = server, thread
        self.active_settings = settings
        self.active_relay = readiness

    def _replace_mapping(self, previous: Mapping | None, settings: MountConfig, readiness: RelayCheck) -> Mapping:
        share = "mc-" + secrets.token_hex(16)
        if settings.drive.startswith("/"):
            mapping = PosixMapping(settings.drive, settings.port, share, POSIX_MAPPING_VERSION, _cache_profile(settings))
        else:
            mapping = Mapping(settings.drive, settings.port, share, FRIENDLY_MAPPING_VERSION)
        app = self._dav_app(mapping, settings)
        old_server = self.server
        old_app = old_server.wsgi_app if old_server else None
        old_mapped = bool(previous and previous.matches(self.native.target(previous.drive)))
        same_port = old_server is not None and settings.port == old_server.bind_addr[1]
        if same_port:
            server, thread = old_server, self.thread
        else:
            server, thread = self._start_dav(mapping.port, app)
        try:
            write_private_json(self.pending, asdict(mapping))
        except Exception:
            if not same_port:
                self._retire(server)
            raise
        if same_port:
            def route(environ, start_response):
                target = app if _in_dav_share(environ["PATH_INFO"], mapping.dav_path) else old_app
                return target(environ, start_response)

            # Keep the existing app and its DAV locks active throughout the transaction.
            server.wsgi_app = route
        try:
            same_drive = previous and previous.drive == mapping.drive
            if same_drive and old_mapped:
                self._remove_mapping(previous)
            self._map_drive(mapping)
            if not same_drive and old_mapped:
                self._remove_mapping(previous)
            write_private_json(self.journal, asdict(mapping))
        except Exception:
            try:
                self._rollback_mapping(previous, mapping, old_mapped)
            finally:
                if same_port:
                    server.wsgi_app = old_app
                else:
                    self._retire(server)
            raise

        self.server, self.thread = server, thread
        self.active_settings, self.active_relay = settings, readiness
        server.wsgi_app = app
        if old_server is not None and not same_port:
            self._retire(old_server)
        self.pending.unlink(missing_ok=True)
        return mapping

    def _rollback_mapping(self, previous: Mapping | None, candidate: Mapping, old_mapped: bool) -> None:
        try:
            self._remove_mapping(candidate)
            if old_mapped and not previous.matches(self.native.target(previous.drive)):
                if self.native.target(previous.drive):
                    raise DaemonError("drive_conflict", "Previous drive letter is now occupied.")
                self._map_drive(previous)
            self.pending.unlink(missing_ok=True)
        except Exception:
            raise DaemonError(
                "mount_recovery_required",
                "The replacement failed and restoration could not be verified. Run unmount or stop to reconcile both mappings.",
            ) from None

    def _map_drive(self, mapping: Mapping) -> None:
        self.native.mount(mapping)
        if not mapping.matches(self.native.target(mapping.drive)):
            raise DaemonError("mapping_unknown", f"Could not verify the mapping at {_drive_label(mapping.drive)}.")

    def _remove_mapping(self, mapping: Mapping) -> None:
        if mapping.matches(self.native.target(mapping.drive)):
            self.native.unmount(mapping)
            if mapping.matches(self.native.target(mapping.drive)):
                raise DaemonError("unmount_failed", f"{_drive_label(mapping.drive)} is still mounted.")
        if isinstance(mapping, PosixMapping):
            self.native.wait_detached()

    def _dav_app(self, mapping: Mapping, settings: MountConfig):
        return MappingDAVApp({
            "provider_mapping": {
                mapping.dav_path: McclaudeDAVProvider(McclaudeAPI(settings.url, settings.token), settings.drive),
            },
            "host": "127.0.0.1",
            "verbose": 0, "logging": {"enable": False},
            "dir_browser": {"enable": False},
            "http_authenticator": {"accept_basic": False, "accept_digest": False},
            "simple_dc": {"user_mapping": {"*": True}},
        })

    def _start_dav(self, port: int, app):
        server = ExclusiveDAVServer(("127.0.0.1", port), app, shutdown_timeout=2)
        try:
            server.prepare()
        except OSError as exc:
            if (getattr(exc, "winerror", None) in {10013, 10048}
                    or errno.EADDRINUSE == exc.errno or exc.errno is None):
                raise DaemonError("port_unavailable", f"WebDAV port {port} is in use or unavailable.") from None
            raise
        thread = threading.Thread(target=server.serve, name="mcclaude-webdav", daemon=True)
        thread.start()
        return server, thread

    def unmount(self) -> None:
        if self.native:
            # When a crash interrupted a replacement, both exact UNCs may
            # belong to us. Keep each intent until its cleanup is verified.
            pending = read_mapping(self.pending)
            active = read_mapping(self.journal)
            if pending and pending != active:
                self._remove_mapping(pending)
            if pending:
                self.pending.unlink(missing_ok=True)
            if active:
                self._remove_mapping(active)
                self.journal.unlink(missing_ok=True)
        self._stop_dav()

    def _retire(self, server) -> None:
        server.wsgi_app = _offline_dav
        done = threading.Event()
        self.drains.append(done)

        def stop():
            try:
                server.stop()
            except Exception:
                return  # Keep the drain pending until explicit daemon shutdown.
            done.set()

        threading.Thread(target=stop, name="mcclaude-webdav-drain", daemon=True).start()

    def _stop_dav(self) -> None:
        if self.server is not None:
            self._retire(self.server)
            self.server = self.thread = self.active_settings = self.active_relay = None

    def draining(self) -> bool:
        self.drains[:] = [done for done in self.drains if not done.is_set()]
        return bool(self.drains)


def wait_dav_drains(drains, deadline: float) -> bool:
    return all(done.wait(max(0, deadline - time.monotonic())) for done in drains)
