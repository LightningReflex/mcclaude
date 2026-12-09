"""Own the WebDAV listener and the Windows mapping for one daemon."""

from __future__ import annotations

import errno
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import threading
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path
from urllib.parse import urlsplit

from cheroot.wsgi import Server as CherootServer
from requests.adapters import HTTPAdapter
from wsgidav.wsgidav_app import WsgiDAVApp

from api import McclaudeAPI
from config import ConfigError, load_config, write_private_json
from drive import DAV_PORT, McclaudeDAVProvider


DAV_SHUTDOWN_GRACE = 3
RELAY_PROBE_TIMEOUT = 3
RELAY_PROBE_PROCESS_TIMEOUT = RELAY_PROBE_TIMEOUT - 0.5
RELAY_REFRESH_INTERVAL = 15
EXPLORER_MOUNT_POINTS = r"Software\Microsoft\Windows\CurrentVersion\Explorer\MountPoints2"
EXPLORER_LABEL_VALUE = "_LabelFromReg"
EXPLORER_DRIVE_LABEL = "McClaude"
_LABEL_TARGET = re.compile(r"\\\\127\.0\.0\.1@([1-9][0-9]{0,4})\\mc-[0-9a-f]{32}")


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
    if not isinstance(drive, str) or not re.fullmatch(r"[A-Za-z]:?", drive):
        raise DaemonError("invalid_config", "Set drive_letter to a Windows drive letter in McClaude config.")
    if type(port) is not int or not 1 <= port <= 65535:
        raise DaemonError("invalid_config", "Set dav_port to an integer from 1 to 65535 in McClaude config.")
    return MountConfig(drive[0].upper(), port, url.rstrip("/"), token)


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

    @property
    def remote(self) -> str:
        return f"\\\\127.0.0.1@{self.port}\\DavWWWRoot\\{self.share}"

    @property
    def explorer_remote(self) -> str:
        # Explorer represents the opaque WebDAV subfolder as the share.
        return f"\\\\127.0.0.1@{self.port}\\{self.share}"

    def matches(self, target: str) -> bool:
        return target.rstrip("\\").casefold() in {self.remote.casefold(), self.explorer_remote.casefold()}


def read_mapping(journal: Path) -> Mapping | None:
    try:
        data = json.loads(journal.read_text(encoding="utf-8"))
        mapping = Mapping(**data)
        if (re.fullmatch(r"[A-Z]", mapping.drive) and type(mapping.port) is int
                and 1 <= mapping.port <= 65535 and re.fullmatch(r"mc-[0-9a-f]{32}", mapping.share)):
            return mapping
    except FileNotFoundError:
        return None
    except (OSError, ValueError, TypeError):
        pass
    raise DaemonError("mapping_state_invalid", "Could not safely read the McClaude mapping journal.")


def explorer_mount_point_key(target: str) -> str:
    return EXPLORER_MOUNT_POINTS + "\\" + target.rstrip("\\").replace("\\", "#")


def _read_label_targets(journal: Path) -> set[str]:
    try:
        entries = json.loads(journal.read_text(encoding="utf-8"))["targets"]
    except FileNotFoundError:
        return set()
    if not isinstance(entries, list):
        raise ValueError
    for entry in entries:
        match = _LABEL_TARGET.fullmatch(entry)
        if match is None or int(match[1]) > 65535:
            raise ValueError
    return set(entries)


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

    @staticmethod
    def set_label(drive: str, target: str, *, refresh: bool) -> None:
        if sys.platform != "win32":
            return
        import winreg

        with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, explorer_mount_point_key(target),
                                access=winreg.KEY_QUERY_VALUE | winreg.KEY_SET_VALUE) as key:
            try:
                current = winreg.QueryValueEx(key, EXPLORER_LABEL_VALUE)
            except FileNotFoundError:
                current = None
            changed = current != (EXPLORER_DRIVE_LABEL, winreg.REG_SZ)
            if changed:
                winreg.SetValueEx(key, EXPLORER_LABEL_VALUE, 0, winreg.REG_SZ, EXPLORER_DRIVE_LABEL)
        if changed or refresh:
            import pywintypes
            from win32com.shell import shell, shellcon

            try:
                shell.SHChangeNotify(shellcon.SHCNE_UPDATEITEM, shellcon.SHCNF_PATHW | shellcon.SHCNF_FLUSHNOWAIT,
                                     f"{drive}:\\", None)
            except pywintypes.error as exc:
                raise OSError("Could not notify Explorer of the drive label change.") from exc

    @staticmethod
    def remove_label(target: str) -> None:
        if sys.platform != "win32":
            return
        import winreg

        try:
            # Only the recorded opaque endpoint is ours. Use non-recursive deletion.
            winreg.DeleteKey(winreg.HKEY_CURRENT_USER, explorer_mount_point_key(target))
        except FileNotFoundError:
            pass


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
        # HKCU survives logoff. The single daemon owner of this runtime can
        # clean up labels recorded by a daemon in an earlier logon.
        self.label_journal = runtime / "explorer-labels.json"
        self.label_warnings: list[dict[str, str]] = []
        self.probe_entry = probe_entry or Path(__file__).with_name("cli.py")
        self.native = WindowsDrive() if sys.platform == "win32" else None
        self.server = None
        self.thread = None
        self.active_settings = None
        self.relay_check = None
        self.active_relay = None
        self.drains = []

    def has_mapping_state(self) -> bool:
        for path in (self.journal, self.pending, self.label_journal):
            try:
                path.lstat()
            except FileNotFoundError:
                continue
            return True
        return False

    def status(self, same_logon: bool, *, reconcile_labels=False) -> dict:
        result = {"configured": False, "drive": "M:", "dav_port": None, "mount": "unmounted", "relay": "unchecked"}
        saved = None
        try:
            saved = saved_mount_settings()
        except ConfigError as exc:
            result["config_error"] = {"code": exc.code, "message": str(exc)}
        except DaemonError:
            pass
        if saved:
            result.update(configured=True, drive=f"{saved.drive}:")
        if self.native is None:
            return {**result, "mount": "unsupported"}
        if not same_logon:
            return {**result, "mount": "other_session"}
        try:
            mapping = read_mapping(self.journal)
            pending = read_mapping(self.pending)
        except DaemonError:
            return {**result, "mount": "recovery_required"}
        if pending and pending != mapping:
            return {**result, "mount": "recovery_required"}
        if mapping is None:
            self._label_status(result, reconcile_labels)
            return {**result, "mount": "draining" if self.draining() else "unmounted"}
        result.update(drive=f"{mapping.drive}:", dav_port=mapping.port)
        try:
            target = self.native.target(mapping.drive)
        except DaemonError:
            self._label_status(result, reconcile_labels, mapping)
            return {**result, "mount": "unknown"}
        self._label_status(result, reconcile_labels, mapping, target)
        if not target:
            return {**result, "mount": "mapping_lost"}
        if not mapping.matches(target):
            return {**result, "mount": "drive_conflict"}
        if not self.server or not self.thread.is_alive():
            return {**result, "mount": "orphaned"}
        check = self.active_relay
        if check:
            result.update(check.status())
        state = "mounted" if saved == self.active_settings else "config_changed"
        return {**result, "mount": state}

    def _label_status(self, result: dict, reconcile: bool, mapping: Mapping | None = None, target: str = "") -> None:
        if reconcile:
            self._reconcile_labels(mapping, target)
        if self.label_warnings:
            result["warnings"] = self.label_warnings

    def _reconcile_labels(self, mapping: Mapping | None = None, target: str = "", *, refresh=False) -> None:
        refresh = refresh or any(warning["code"] == "explorer_label_unavailable" for warning in self.label_warnings)
        warnings = self.label_warnings = []
        current = mapping.explorer_remote if mapping and mapping.matches(target) else None
        try:
            recorded = _read_label_targets(self.label_journal)
            remaining = recorded.copy()
            for entry in sorted(recorded):
                if mapping and entry == mapping.explorer_remote:
                    continue
                try:
                    self.native.remove_label(entry)
                except OSError:
                    if not warnings:
                        warnings.append({"code": "explorer_label_cleanup_pending",
                                         "message": "Explorer label cleanup is pending"})
                else:
                    remaining.remove(entry)
            if current:
                remaining.add(current)
            if remaining != recorded:
                # Persist ownership before creating the label so cleanup can resume after a crash.
                if remaining:
                    write_private_json(self.label_journal, {"targets": sorted(remaining)})
                else:
                    self.label_journal.unlink(missing_ok=True)
        except (OSError, ValueError, TypeError, KeyError):
            warnings.append({"code": "explorer_label_state_unavailable",
                             "message": "Could not access the Explorer label journal"})
            return
        if current:
            try:
                self.native.set_label(mapping.drive, current, refresh=refresh)
            except (OSError, ImportError):
                warnings.append({"code": "explorer_label_unavailable",
                                 "message": "Could not apply or refresh the McClaude label in Explorer"})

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

    def mount(self) -> None:
        if self.native is None:
            raise DaemonError("unsupported_platform", "Native drive mounting is supported only on Windows.")
        if self.draining():
            raise DaemonError("webdav_draining", "WebDAV is finishing previous requests. Retry once it has drained.", state=self.status(True))
        settings = saved_mount_settings()
        previous = read_mapping(self.journal)
        pending = read_mapping(self.pending)
        if pending:
            if pending != previous:
                raise DaemonError("mount_recovery_required", "Resolve the previous mapping transaction with unmount or stop.")
            self.pending.unlink(missing_ok=True)

        target = self.native.target(settings.drive)
        owned = bool(previous and previous.drive == settings.drive and previous.matches(target))
        if target and not owned:
            raise DaemonError("drive_conflict", f"{settings.drive}: is already in use. Choose another drive letter.")
        readiness = self._require_relay(settings)
        if previous and (previous.drive, previous.port) == (settings.drive, settings.port):
            mapping = previous
            self._resume_mapping(previous, settings, readiness, owned)
        else:
            mapping = self._replace_mapping(previous, settings, readiness)
        try:
            target = self.native.target(mapping.drive)
        except DaemonError:
            self._reconcile_labels(mapping)
            self.label_warnings.append({"code": "explorer_label_unavailable",
                                        "message": "Could not verify the Windows mapping for Explorer labeling"})
        else:
            self._reconcile_labels(mapping, target, refresh=True)

    def _resume_mapping(self, mapping: Mapping, settings: MountConfig, readiness: RelayCheck, owned: bool) -> None:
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
        mapping = Mapping(settings.drive, settings.port, "mc-" + secrets.token_hex(16))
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
            candidate_path = "/" + mapping.share

            def route(environ, start_response):
                path = environ["PATH_INFO"].lower()
                target = app if path == candidate_path or path.startswith(candidate_path + "/") else old_app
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
            raise DaemonError("mapping_unknown", f"Windows could not verify the new {mapping.drive}: mapping.")

    def _remove_mapping(self, mapping: Mapping) -> None:
        if mapping.matches(self.native.target(mapping.drive)):
            self.native.unmount(mapping)
            if mapping.matches(self.native.target(mapping.drive)):
                raise DaemonError("unmount_failed", f"Windows still reports {mapping.drive}: as mapped.")

    def _dav_app(self, mapping: Mapping, settings: MountConfig):
        return WsgiDAVApp({
            "provider_mapping": {
                "/" + mapping.share: McclaudeDAVProvider(McclaudeAPI(settings.url, settings.token), settings.drive),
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
            self._reconcile_labels()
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
