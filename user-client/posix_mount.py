"""Mount McClaude's loopback WebDAV collection with rclone and FUSE."""

from __future__ import annotations

import os
import re
import shutil
import stat
import subprocess
import sys
import time
from pathlib import Path

from config import private_directory
from mount_service import DaemonError, PosixMapping


def _mount_field(value: str) -> str:
    # Linux mountinfo quotes whitespace and backslashes as octal sequences.
    return re.sub(r"\\([0-7]{3})", lambda match: chr(int(match.group(1), 8)), value)


def _linux_mounts(lines):
    for line in lines:
        left, right = line.split(" - ", 1)
        fields, filesystem = left.split(" "), right.split(" ")
        yield _mount_field(fields[4]), filesystem[0], _mount_field(filesystem[1])


def _mac_mounts(lines):
    for line in lines:
        # /sbin/mount lists "source on path (type, options)".
        head, sep, options = line.rpartition(" (")
        source, on, folder = head.partition(" on ")
        if not (sep and on and options.endswith(")")):
            raise ValueError("Unrecognized mount entry")
        yield folder, options[:-1].split(",", 1)[0], source


class PosixDrive:
    def __init__(self, runtime: Path):
        self.runtime = runtime
        self.process = None

    def running(self) -> bool:
        return self.process is not None and self.process.poll() is None

    def _lease(self):
        # The foreground child inherits this lock. Even if the daemon dies, a
        # replacement cannot use the same writable cache until rclone exits.
        import fcntl
        handle = (self.runtime / "rclone.lock").open("a+b")
        try:
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            handle.close()
            raise DaemonError("busy", "The previous mount is still closing. Retry shortly.") from None
        except OSError:
            handle.close()
            raise DaemonError("mapping_unknown", "Could not lock the rclone cache.") from None
        return handle

    def wait_detached(self) -> None:
        deadline = time.monotonic() + 3
        while True:
            if not self.running():
                try:
                    with self._lease():
                        self.process = None
                        return
                except DaemonError as exc:
                    if exc.code != "busy":
                        raise
            if time.monotonic() >= deadline:
                raise DaemonError("busy", "rclone is still closing. Retry unmount before remounting.")
            time.sleep(0.1)

    @staticmethod
    def target(drive: str) -> str:
        # Do not stat a mounted directory. A disconnected FUSE process may hang.
        try:
            if sys.platform == "darwin":
                table = subprocess.run(
                    ["/sbin/mount"], stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL, timeout=1, check=True,
                )
                mounts = _mac_mounts(os.fsdecode(table.stdout).rstrip("\n").split("\n"))
            else:
                mounts = _linux_mounts(Path("/proc/self/mountinfo").read_text(
                    encoding="utf-8", errors="surrogateescape").rstrip("\n").split("\n"))
            entries = [(kind, source) for path, kind, source in mounts if path == drive]
        except (OSError, ValueError, IndexError, subprocess.SubprocessError):
            raise DaemonError("mapping_unknown", "Could not read the system mount table.") from None
        if not entries:
            return ""
        if len(entries) != 1:
            raise DaemonError("drive_conflict", "Multiple mounts cover this folder. Resolve the overlap first.")
        kind, source = entries[0]
        if kind in {"fuse.rclone", "fuse", "macfuse", "osxfuse", "rclone"}:
            return source
        return "occupied"

    @staticmethod
    def _unmount_tool() -> str:
        if sys.platform == "darwin":
            return "/sbin/umount"
        helper = shutil.which("fusermount3") or shutil.which("fusermount")
        if not helper:
            raise DaemonError("mount_dependency", "Install FUSE with fusermount3 or fusermount.")
        return helper

    def _prepare_directory(self, drive: str) -> None:
        path = Path(drive)
        try:
            if path.parent.resolve(strict=True) != path.parent or self.target(drive):
                raise DaemonError("drive_conflict", "Choose an unmounted folder without symlinks.")
            path.mkdir(mode=0o700, exist_ok=True)
            info = path.lstat()
            if (not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid()
                    or info.st_mode & 0o022 or any(path.iterdir())):
                raise DaemonError("drive_conflict", "Choose an empty folder you own without group or public write access.")
        except OSError:
            raise DaemonError("drive_conflict", "Could not open the mount folder. Check its parent and permissions.") from None

    def mount(self, mapping: PosixMapping) -> None:
        executable = shutil.which("rclone")
        if not executable:
            raise DaemonError("mount_dependency", "Install rclone with mount support and make it available on PATH.")
        self._unmount_tool()
        self._prepare_directory(mapping.drive)
        # Keep the random collection URL out of command lines and mount listings.
        # Do not inherit external rclone config, proxy settings or relay credentials.
        cache = self.runtime / "rclone" / mapping.profile
        private_directory(cache)
        env = {key: os.environ[key] for key in ("HOME", "PATH", "USER", "LANG", "TMPDIR") if key in os.environ}
        env.update(
            RCLONE_CONFIG_MCCLAUDE_TYPE="webdav", RCLONE_CONFIG_MCCLAUDE_VENDOR="other",
            RCLONE_CONFIG_MCCLAUDE_URL=f"http://127.0.0.1:{mapping.port}{mapping.dav_path}/",
            RCLONE_CACHE_DIR=str(cache),
        )
        args = [executable, "mount", "mcclaude:", mapping.drive, "--config", os.devnull,
                "--devname", mapping.device, "--umask", "077", "--dir-cache-time", "3s",
                "--vfs-cache-mode", "writes", "--vfs-write-back", "0s", "--no-modtime"]
        if sys.platform == "darwin":
            args.extend(["--volname", "McClaude"])
        try:
            with self._lease() as lease:
                process = subprocess.Popen(args, env=env, cwd="/", stdin=subprocess.DEVNULL,
                                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                           pass_fds=(lease.fileno(),))
                self.process = process
        except OSError:
            raise DaemonError("mount_failed", "Could not start rclone. Check its installation.") from None
        # A foreground child lets us distinguish an early failure from a mount
        # that is still starting. Recovery after a crash uses the journal, not a PID.
        try:
            until = time.monotonic() + 12
            while process.poll() is None and time.monotonic() < until:
                source = self.target(mapping.drive)
                if mapping.matches(source):
                    return
                if source:
                    raise DaemonError("drive_conflict", "Another filesystem occupies the mount folder.")
                time.sleep(0.1)
            driver = "macFUSE and an rclone build with mount support" if sys.platform == "darwin" else "FUSE and access to /dev/fuse"
            raise DaemonError("mount_failed", f"rclone could not mount the folder. Check {driver}.")
        except Exception:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    process.kill()
                    try:
                        process.wait(timeout=2)
                    except subprocess.TimeoutExpired:
                        raise DaemonError("busy", "rclone is still stopping. Retry unmount shortly.") from None
            raise

    def unmount(self, mapping: PosixMapping) -> None:
        helper = self._unmount_tool()
        args = [helper, mapping.drive] if sys.platform == "darwin" else [helper, "-u", mapping.drive]
        if not mapping.matches(self.target(mapping.drive)):
            raise DaemonError("drive_conflict", "The mount changed. Leaving the folder alone.")
        try:
            subprocess.run(args, cwd="/", stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, timeout=4, check=True)
        except (OSError, subprocess.SubprocessError):
            raise DaemonError("unmount_failed", "Unmount failed. Close files and shells in the folder and retry.") from None
