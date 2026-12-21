"""Authenticated per-user daemon lifecycle and control transport."""

from __future__ import annotations

import errno
import hashlib
import hmac
import json
import os
import secrets
import socket
import socketserver
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

from config import CONFIG_DIR, ConfigError, load_config, private_directory, protect_config, write_private_json
from mount_service import DAV_SHUTDOWN_GRACE, MOUNT_PLATFORMS, DaemonError, MountService, wait_dav_drains, windows_logon


def _runtime_directory() -> Path:
    if sys.platform == "win32" and not os.environ.get("MCCLAUDE_CONFIG_DIR"):
        if local := os.environ.get("LOCALAPPDATA"):
            return Path(local) / "mcclaude" / "runtime"
    return CONFIG_DIR / "runtime"


DAEMON_RUNTIME = _runtime_directory()
DAEMON_ENTRY = Path(__file__).resolve().with_name("cli.py")
START_TIMEOUT = 8.0
STOP_TIMEOUT = 8.0
REQUEST_TIMEOUT = 2.0
HANDSHAKE_TIMEOUT = 0.5
MOUNT_TIMEOUT = 30.0
_PROTOCOL = 1
_MAX_FRAME = 8192
_LOOPBACK = "127.0.0.1"


def _release_digest() -> str | None:
    value = DAEMON_ENTRY.parent.name
    return value if len(value) == 64 and all(char in "0123456789abcdef" for char in value) else None

_MOUNT_LABELS = {
    "unmounted": "Drive unmounted",
    "mounted": "Drive {drive} mounted (WebDAV port {dav_port})",
    "unsupported": "Mounting is available on Windows, Linux and macOS",
    "other_session": "Drive state is visible from the Windows logon session that started McClaude",
    "mapping_lost": "Drive {drive} mapping is missing. Run mount to reconnect",
    "orphaned": "The mount at {drive} lost its backing service. Run mount to recover it",
    "config_changed": "Drive {drive} is mounted with previous settings. Run mount to apply saved settings",
    "drive_conflict": "Drive {drive} is now in use by another mapping",
    "unknown": "Could not verify the {drive} mapping",
    "busy": "Drive operation in progress",
    "draining": "Drive unmounted. WebDAV is finishing previous requests",
    "recovery_required": "A mapping transaction needs recovery. Run unmount or stop",
}


def describe_mount(status: dict) -> str:
    label = _MOUNT_LABELS[status["mount"]].format(
        drive=status.get("drive", "M:"), dav_port=status.get("dav_port"),
    )
    if status.get("unmount_first"):
        label = f"{status['drive']} uses previous settings. Unmount it before mounting again"
    if status.get("relay") == "unavailable":
        label += ". Relay unavailable"
    if status.get("webdav") == "interrupted":
        label += ". WebDAV drain did not finish before shutdown"
    if status.get("explorer_label") == "custom_preserved":
        label += ". Explorer custom label respected"
    for warning in status.get("warnings", []):
        label += f". {warning['message']}"
    return label


class DaemonLock:
    """Lock a stable file. The kernel releases ownership on process exit."""

    def __init__(self, path: Path):
        self.file = path.open("a+b")
        self.held = False

    def acquire(self) -> bool:
        self.file.seek(0)
        if sys.platform == "win32":
            import msvcrt

            try:
                # Windows allows locking a range beyond EOF.
                msvcrt.locking(self.file.fileno(), msvcrt.LK_NBLCK, 1)
            except OSError as exc:
                if exc.errno not in {errno.EACCES, errno.EAGAIN, errno.EDEADLK}:
                    raise
                return False
        else:
            import fcntl

            try:
                fcntl.flock(self.file, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return False
        self.held = True
        return True

    def __enter__(self):
        return self

    def __exit__(self, *_):
        if self.held and sys.platform == "win32":
            import msvcrt

            try:
                self.file.seek(0)
                msvcrt.locking(self.file.fileno(), msvcrt.LK_UNLCK, 1)
            finally:
                self.file.close()
        else:
            self.file.close()


def _daemon_running() -> bool:
    if not DAEMON_RUNTIME.exists():
        return False
    with DaemonLock(DAEMON_RUNTIME / "owner.lock") as lock:
        return not lock.acquire()


def _acquire_lifecycle(lock: DaemonLock, deadline: float) -> None:
    while not lock.acquire():
        if time.monotonic() >= deadline:
            raise DaemonError("busy", "Another daemon start or stop is in progress.")
        time.sleep(0.05)


def _signed(key: bytes, role: bytes, message: bytes) -> bytes:
    return hmac.digest(key, role + message, hashlib.sha256)


def _encode_frame(key: bytes, role: bytes, data: dict) -> bytes:
    body = json.dumps(data, separators=(",", ":"), allow_nan=False).encode("utf-8")
    return struct.pack("!I", len(body)) + _signed(key, role, body) + body


def _read_exact(sock: socket.socket, length: int, deadline: float) -> bytes:
    data = bytearray()
    while len(data) < length:
        sock.settimeout(max(0.001, deadline - time.monotonic()))
        chunk = sock.recv(length - len(data))
        if not chunk or time.monotonic() > deadline:
            raise TimeoutError
        data.extend(chunk)
    return bytes(data)


def _read_frame(sock: socket.socket, key: bytes, role: bytes, deadline: float) -> dict:
    length, = struct.unpack("!I", _read_exact(sock, 4, deadline))
    if not 0 < length <= _MAX_FRAME:
        raise ValueError
    signature = _read_exact(sock, 32, deadline)
    body = _read_exact(sock, length, deadline)
    if not hmac.compare_digest(signature, _signed(key, role, body)):
        raise ValueError
    data = json.loads(body)
    if not isinstance(data, dict):
        raise ValueError
    return data


def _exchange(action: str, deadline: float) -> dict:
    """Prove both peers know the credential of this exact daemon instance."""
    try:
        endpoint = json.loads((DAEMON_RUNTIME / "endpoint.json").read_text(encoding="utf-8"))
        key = bytes.fromhex(endpoint["key"])
        if len(key) != 32 or endpoint["protocol"] != _PROTOCOL:
            raise ValueError
        logon = windows_logon()
        with socket.create_connection((_LOOPBACK, endpoint["port"]), max(0.001, deadline - time.monotonic())) as sock:
            challenge = _read_frame(sock, key, b"hello", min(deadline, time.monotonic() + REQUEST_TIMEOUT))
            if challenge["pid"] != endpoint["pid"] or challenge["protocol"] != _PROTOCOL:
                raise ValueError
            nonce = bytes.fromhex(challenge["nonce"])
            if len(nonce) != 32:
                raise ValueError
            sock.sendall(_encode_frame(key, b"request" + nonce, {
                "action": action, "logon": logon, "deadline": deadline,
            }))
            result = _read_frame(sock, key, b"response" + nonce, deadline)
    except (TimeoutError, ConnectionError) as exc:
        raise DaemonError("unresponsive", "The McClaude daemon did not respond before the deadline.") from exc
    except (OSError, ValueError, TypeError, KeyError) as exc:
        raise DaemonError("unresponsive", "Could not authenticate the McClaude daemon endpoint.") from exc
    if not result.get("ok"):
        raise DaemonError(result["code"], result["message"], state={
            name: value for name, value in result.items() if name not in {"ok", "code", "message"}
        })
    return result


def _inspect_daemon() -> dict:
    if _daemon_running():
        try:
            return _exchange("status", time.monotonic() + REQUEST_TIMEOUT)
        except DaemonError as exc:
            if exc.code != "unresponsive" or _daemon_running():
                raise
    return _stopped_status()


def _stopped_status() -> dict:
    return {
        "ok": True, "daemon": "stopped", "pid": None,
        **MountService(DAEMON_RUNTIME, windows_logon()).status(True),
    }


def daemon_status() -> dict:
    result = _inspect_daemon()
    if fault := result.get("config_error"):
        raise DaemonError(fault["code"], fault["message"], state=result)
    return result


def daemon_start() -> dict:
    protect_config()
    load_config()
    private_directory(DAEMON_RUNTIME)
    deadline = time.monotonic() + START_TIMEOUT
    with DaemonLock(DAEMON_RUNTIME / "lifecycle.lock") as lock:
        _acquire_lifecycle(lock, deadline)
        return _start_locked(deadline)


def _start_locked(deadline: float) -> dict:
    process = None
    while time.monotonic() < deadline:
        if _daemon_running():
            try:
                result = _exchange("status", min(deadline, time.monotonic() + 0.6))
                if result["daemon"] == "stopping":
                    raise DaemonError("busy", "The McClaude daemon is stopping.")
                return result
            except DaemonError as exc:
                if exc.code != "unresponsive":
                    raise
        elif process is None:
            # The Windows venv launcher gives its child the windowless console
            # it inherits here. DETACHED_PROCESS would suppress CREATE_NO_WINDOW.
            options = (
                {"creationflags": subprocess.CREATE_NO_WINDOW}
                if sys.platform == "win32" else {"start_new_session": True}
            )
            process = subprocess.Popen(
                [sys.executable, str(DAEMON_ENTRY), "_serve", str(deadline)],
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                env={name: value for name, value in os.environ.items()
                     if name.upper() not in {"MCCLAUDE_TOKEN", "MCCLAUDE_URL"}},
                **options,
            )
        elif process.poll() is not None:
            raise DaemonError("startup_failed", "The McClaude daemon exited before becoming ready.")
        time.sleep(0.05)
    raise DaemonError("startup_timeout", "Daemon startup timed out. Check daemon status before retrying.")


def daemon_stop() -> dict:
    private_directory(DAEMON_RUNTIME)
    deadline = time.monotonic() + STOP_TIMEOUT
    with DaemonLock(DAEMON_RUNTIME / "lifecycle.lock") as lock:
        _acquire_lifecycle(lock, deadline)
        if not _daemon_running():
            if not MountService(DAEMON_RUNTIME, windows_logon()).has_mapping_state():
                return _stopped_status()
            _start_locked(deadline)
        try:
            outcome = _exchange("stop", deadline)
        except DaemonError as exc:
            if exc.code == "unresponsive":
                raise DaemonError("shutdown_timeout", "Daemon stop timed out. Check status and retry if needed.") from None
            raise
        while _daemon_running():
            if time.monotonic() >= deadline:
                raise DaemonError("shutdown_timeout", "Daemon cleanup is still in progress. Check status shortly.")
            time.sleep(0.05)
        result = _stopped_status()
        if result["mount"] not in {"unmounted", "unsupported"}:
            raise DaemonError("mapping_cleanup_pending", "Could not verify mapping cleanup after stop.", state=result)
        return {**result, "webdav": outcome.get("webdav", "drained")}


def daemon_mount() -> dict:
    if sys.platform not in MOUNT_PLATFORMS:
        raise DaemonError("unsupported_platform", "Mounting is available on Windows, Linux and macOS.")
    daemon_start()
    return _exchange("mount", time.monotonic() + MOUNT_TIMEOUT)


def daemon_unmount() -> dict:
    if sys.platform not in MOUNT_PLATFORMS:
        raise DaemonError("unsupported_platform", "Mounting is available on Windows, Linux and macOS.")
    private_directory(DAEMON_RUNTIME)
    deadline = time.monotonic() + STOP_TIMEOUT
    with DaemonLock(DAEMON_RUNTIME / "lifecycle.lock") as lock:
        _acquire_lifecycle(lock, deadline)
        if not _daemon_running():
            if not MountService(DAEMON_RUNTIME, windows_logon()).has_mapping_state():
                return _stopped_status()
            _start_locked(deadline)
        return _exchange("unmount", deadline)


class ControlHandler(socketserver.BaseRequestHandler):
    def handle(self):
        sock = self.request
        server = self.server
        nonce = secrets.token_bytes(32)
        deadline = time.monotonic() + HANDSHAKE_TIMEOUT
        try:
            sock.settimeout(HANDSHAKE_TIMEOUT)
            sock.sendall(_encode_frame(server.key, b"hello", {
                "pid": os.getpid(), "protocol": _PROTOCOL, "nonce": nonce.hex(),
            }))
            request = _read_frame(sock, server.key, b"request" + nonce, deadline)
        except (OSError, ValueError):
            return
        finally:
            server.handshakes.release()
        stop = False
        try:
            result, stop = server.dispatch(request)
        except (ConfigError, DaemonError) as exc:
            result = {**getattr(exc, "state", {}), "ok": False, "code": exc.code, "message": str(exc)}
        except Exception:
            result = {"ok": False, "code": "internal_error", "message": "McClaude could not complete the daemon operation."}
        try:
            sock.sendall(_encode_frame(server.key, b"response" + nonce, result))
        except OSError:
            pass
        finally:
            if stop:
                server.stop_ack.set()


class ControlServer(socketserver.ThreadingTCPServer):
    daemon_threads = True
    timeout = 0.1
    request_queue_size = 32

    def __init__(self, runtime: Path, logon: str):
        self.key = secrets.token_bytes(32)
        self.logon = logon
        self.mount_service = MountService(runtime, logon, probe_entry=DAEMON_ENTRY)
        self.operation = threading.Lock()
        self.operation_name = None
        self.handshakes = threading.BoundedSemaphore(16)
        self.stopping = False
        self.stopped = threading.Event()
        self.stop_ack = threading.Event()
        super().__init__((_LOOPBACK, 0), ControlHandler)

    def server_bind(self):
        if sys.platform == "win32":
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()

    def process_request(self, request, client_address):
        if self.handshakes.acquire(blocking=False):
            try:
                super().process_request(request, client_address)
            except Exception:
                self.handshakes.release()
                raise
        else:
            self.shutdown_request(request)

    def dispatch(self, request: dict) -> tuple[dict, bool]:
        action, deadline = request.get("action"), request.get("deadline")
        if action not in ("status", "mount", "unmount", "stop") or type(deadline) not in {float, int}:
            raise DaemonError("invalid_request", "Invalid McClaude daemon request.")
        if not time.monotonic() < deadline <= time.monotonic() + MOUNT_TIMEOUT + 1:
            raise DaemonError("request_expired", "The McClaude daemon request expired.")
        same_logon = request.get("logon") == self.logon
        result = {"ok": True, "daemon": "running", "pid": os.getpid(), "release_digest": _release_digest()}
        if action != "status" and not same_logon:
            raise DaemonError("session_mismatch", "Run this command from the Windows logon session that started McClaude.")
        if not self.operation.acquire(blocking=False):
            busy = {**result, "mount": "busy" if same_logon else "other_session"}
            if same_logon and self.operation_name:
                busy["operation"] = self.operation_name
            if action == "status":
                return busy, False
            raise DaemonError("busy", "A daemon operation is in progress. Check status and retry.", state=busy)
        if self.stopping or action == "status":
            try:
                if self.stopping:
                    if action != "status":
                        raise DaemonError("busy", "The McClaude daemon is stopping.")
                    return {**result, "daemon": "stopping",
                            "mount": "draining" if self.mount_service.draining() else "unmounted"}, False
                if same_logon:
                    self.mount_service.refresh_relay()
                reply = {**result, **self.mount_service.status(same_logon)}
            finally:
                self.operation.release()
            return self.mount_service.label_status(reply) if same_logon else reply, False

        outcome = {}
        done = threading.Event()
        self.operation_name = action
        try:
            threading.Thread(
                target=self._mutate, args=(action, result, outcome, done),
                name="mcclaude-daemon-operation", daemon=True,
            ).start()
        except Exception:
            self.operation_name = None
            self.operation.release()
            raise
        if not done.wait(max(0, deadline - time.monotonic() - 0.2)):
            raise DaemonError(
                "operation_pending", "The daemon operation is still in progress. Check status before retrying.",
                state={**result, "mount": "busy", "operation": action},
            )
        return outcome["reply"], outcome["stop"]

    def _mutate(self, action, result, outcome, done):
        reply = result
        stop = False
        drains = ()
        mapping = None
        try:
            if action == "mount":
                mapping = self.mount_service.mount()
            else:
                self.mount_service.unmount()
                drains = tuple(self.mount_service.drains)
            reply = {**result, **self.mount_service.status(True)}
            stop = action == "stop"
            self.stopping = stop
        except (ConfigError, DaemonError) as exc:
            reply = {**result, **getattr(exc, "state", {}), "ok": False, "code": exc.code, "message": str(exc)}
        except Exception:
            reply = {**result, "ok": False, "code": "internal_error", "message": "McClaude could not complete the daemon operation."}
        finally:
            self.operation_name = None
            self.operation.release()
        if reply["ok"] and mapping is not None:
            self.mount_service.label_status(reply, committed=mapping)
        if drains:
            drained = wait_dav_drains(drains, time.monotonic() + DAV_SHUTDOWN_GRACE)
            if stop:
                reply.update(webdav="drained" if drained else "interrupted", mount="unmounted")
            elif drained and reply["mount"] == "draining":
                reply.update(mount="unmounted")
        if stop:
            reply["daemon"] = "stopping"
        outcome.update(reply=reply, stop=stop)
        done.set()
        if stop:
            self.stop_ack.wait(0.5)
            self.stopped.set()


def serve_daemon(start_deadline: float | None = None) -> int:
    private_directory(DAEMON_RUNTIME)
    with DaemonLock(DAEMON_RUNTIME / "owner.lock") as owner:
        deadline = min(start_deadline, time.monotonic() + 1) if start_deadline else time.monotonic() + 1
        while not owner.acquire():
            if time.monotonic() >= deadline:
                return 0
            time.sleep(0.025)
        if start_deadline is not None and time.monotonic() >= start_deadline:
            return 0
        with ControlServer(DAEMON_RUNTIME, windows_logon()) as server:
            endpoint = DAEMON_RUNTIME / "endpoint.json"
            write_private_json(endpoint, {
                "pid": os.getpid(), "protocol": _PROTOCOL,
                "port": server.server_address[1], "key": server.key.hex(),
            })
            try:
                while not server.stopped.is_set():
                    server.handle_request()
            finally:
                endpoint.unlink(missing_ok=True)
    return 0
