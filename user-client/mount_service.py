"""Own the WebDAV listener and the Windows mapping for one daemon."""

from __future__ import annotations

import errno
import json
import re
import secrets
import socket
import sys
import threading
from dataclasses import dataclass, field
from pathlib import Path
from urllib.parse import urlsplit

from cheroot.wsgi import Server as CherootServer
from wsgidav.wsgidav_app import WsgiDAVApp

from api import McclaudeAPI
from config import load_config, write_private_json
from drive import DAV_PORT, McclaudeDAVProvider


DAV_SHUTDOWN_GRACE = 3


class DaemonError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code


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

    def matches(self, target: str) -> bool:
        unc = target.rstrip("\\").casefold()
        return unc in {
            self.remote.casefold(),
            f"\\\\127.0.0.1@{self.port}\\{self.share}".casefold(),
        }


def read_mapping(journal: Path) -> Mapping | None:
    try:
        data = json.loads(journal.read_text(encoding="utf-8"))
        mapping = Mapping(**data)
        if (re.fullmatch(r"[A-Z]", mapping.drive) and type(mapping.port) is int
                and 1 <= mapping.port <= 65535 and re.fullmatch(r"mc-[0-9a-f]{32}", mapping.share)):
            return mapping
    except (OSError, ValueError, TypeError):
        pass
    return None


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


class MountService:
    def __init__(self, runtime: Path, logon: str):
        self.journal = runtime / f"mapping-{logon}.json"
        self.native = WindowsDrive() if sys.platform == "win32" else None
        self.server = None
        self.thread = None
        self.active_settings = None

    def status(self, same_logon: bool) -> dict:
        saved = None
        try:
            saved = saved_mount_settings()
        except DaemonError:
            pass
        result = {
            "configured": saved is not None, "drive": f"{saved.drive if saved else 'M'}:",
            "dav_port": None, "mount": "unmounted",
        }
        if self.native is None:
            return {**result, "mount": "unsupported"}
        if not same_logon:
            return {**result, "mount": "other_session"}
        mapping = read_mapping(self.journal)
        if mapping is None:
            return result
        result.update(drive=f"{mapping.drive}:", dav_port=mapping.port)
        try:
            target = self.native.target(mapping.drive)
        except DaemonError:
            return {**result, "mount": "unknown"}
        if not target:
            return {**result, "mount": "mapping_lost"}
        if not mapping.matches(target):
            return {**result, "mount": "drive_conflict"}
        if not self.server or not self.thread.is_alive():
            return {**result, "mount": "orphaned"}
        state = "mounted" if saved == self.active_settings else "config_changed"
        return {**result, "mount": state}

    def mount(self) -> None:
        if self.native is None:
            raise DaemonError("unsupported_platform", "Native drive mounting is supported only on Windows.")
        settings = saved_mount_settings()
        previous = read_mapping(self.journal)
        target = self.native.target(settings.drive)
        owned = previous and previous.drive == settings.drive and previous.matches(target)
        if target and not owned:
            raise DaemonError("drive_conflict", f"{settings.drive}: is already in use. Choose another drive letter.")
        if (previous and self.server and self.thread.is_alive()
                and (previous.drive, previous.port) == (settings.drive, settings.port)):
            app = self._dav_app(settings, previous) if self.active_settings != settings else None
            if not owned:
                self._map_drive(previous)
            if app is not None:
                self.server.wsgi_app = app
                self.active_settings = settings
            return

        # Reuse the journaled mapping after a crash if the saved address still fits it.
        reuse = owned and self.server is None and settings.port == previous.port
        mapping = previous if reuse else Mapping(settings.drive, settings.port, "mc-" + secrets.token_hex(16))
        server = None
        if not reuse:
            # Bind a changed port before removing the old mapping, so a busy port leaves it intact.
            if self.server and settings.port != self.server.bind_addr[1]:
                server = self._prepare_dav(settings, mapping)
            try:
                self.unmount()
            except Exception:
                if server:
                    server.stop()
                raise
        server = server or self._prepare_dav(settings, mapping)
        self.server = server
        self.thread = threading.Thread(target=server.serve, name="mcclaude-webdav", daemon=True)
        self.active_settings = settings
        try:
            if not reuse:
                write_private_json(self.journal, {
                    "drive": mapping.drive, "port": mapping.port, "share": mapping.share,
                })
            self.thread.start()
            if not reuse:
                self._map_drive(mapping)
        except Exception:
            # Keep the intent if Windows could have created the mapping before failing.
            self._stop_dav()
            try:
                if not mapping.matches(self.native.target(mapping.drive)):
                    self.journal.unlink(missing_ok=True)
            except (DaemonError, OSError):
                pass
            raise

    def _map_drive(self, mapping: Mapping) -> None:
        self.native.mount(mapping)
        if not mapping.matches(self.native.target(mapping.drive)):
            raise DaemonError("mapping_unknown", f"Windows could not verify the new {mapping.drive}: mapping.")

    def _dav_app(self, settings: MountConfig, mapping: Mapping):
        return WsgiDAVApp({
            "provider_mapping": {"/" + mapping.share: McclaudeDAVProvider(
                McclaudeAPI(settings.url, settings.token), settings.drive,
            )},
            "host": "127.0.0.1", "port": mapping.port,
            "verbose": 0, "logging": {"enable": False},
            "dir_browser": {"enable": False},
            "http_authenticator": {"accept_basic": False, "accept_digest": False},
            "simple_dc": {"user_mapping": {"*": True}},
        })

    def _prepare_dav(self, settings: MountConfig, mapping: Mapping):
        app = self._dav_app(settings, mapping)
        server = ExclusiveDAVServer(("127.0.0.1", mapping.port), app, shutdown_timeout=2)
        try:
            server.prepare()
        except OSError as exc:
            if (getattr(exc, "winerror", None) in {10013, 10048}
                    or errno.EADDRINUSE == exc.errno or exc.errno is None):
                raise DaemonError("port_unavailable", f"WebDAV port {mapping.port} is in use or unavailable.") from None
            raise
        return server

    def unmount(self, *, ending=False) -> None:
        mapping = read_mapping(self.journal)
        if mapping and self.native:
            target = self.native.target(mapping.drive)
            if mapping.matches(target):
                self.native.unmount(mapping)
                if mapping.matches(self.native.target(mapping.drive)):
                    raise DaemonError("unmount_failed", f"Windows still reports {mapping.drive}: as mapped.")
            # A different target is someone else's mapping. Leave it alone.
            self.journal.unlink(missing_ok=True)
        self._stop_dav(ending=ending)

    def _stop_dav(self, *, ending=False) -> None:
        if self.server:
            try:
                if ending:
                    # Cheroot can wait for an in-flight WSGI call after its own socket timeout.
                    # On daemon exit, all DAV threads are daemonic and the OS closes their sockets.
                    drain = threading.Thread(target=self.server.stop, name="mcclaude-webdav-stop", daemon=True)
                    drain.start()
                    drain.join(timeout=DAV_SHUTDOWN_GRACE)
                else:
                    self.server.stop()
            finally:
                if self.thread.ident is not None:
                    self.thread.join(timeout=2)
                self.server = self.thread = self.active_settings = None
