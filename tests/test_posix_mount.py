"""Mount lifecycle fixtures. These never start rclone or mount a filesystem."""

import os
import sys
import tempfile
import unittest
from dataclasses import asdict, replace
from pathlib import Path
from unittest.mock import Mock, patch

import client_test_env
from config import write_private_json
from mount_service import (
    DaemonError, MountConfig, MountService, POSIX_MAPPING_VERSION, PosixMapping,
    _cache_profile, mount_folder, read_mapping,
)
from posix_mount import PosixDrive, _linux_mounts, _mac_mounts


class MountTableTests(unittest.TestCase):
    def test_linux_mountinfo_handles_spaces_and_optional_fields(self):
        entry = r"93 42 0:44 / /home/lee/My\040Servers rw,nosuid shared:1 - fuse.rclone mc-test rw"
        self.assertEqual(list(_linux_mounts([entry])), [("/home/lee/My Servers", "fuse.rclone", "mc-test")])

    def test_linux_mountinfo_preserves_unicode_whitespace(self):
        path = "/home/lee/My\u00a0Servers"
        entry = f"93 42 0:44 / {path} rw - fuse.rclone mc-test rw"
        self.assertEqual(list(_linux_mounts([entry])), [(path, "fuse.rclone", "mc-test")])

    def test_macos_mount_with_spaces(self):
        entry = "mc-test on /Users/lee/My Servers (macfuse, nodev, nosuid, mounted by lee)"
        self.assertEqual(list(_mac_mounts([entry])), [("/Users/lee/My Servers", "macfuse", "mc-test")])

    def test_ambiguous_mount_is_never_detached(self):
        one = "93 42 0:44 / /mnt/test rw - fuse.rclone mc-test rw\n"
        with patch.object(sys, "platform", "linux"), patch.object(Path, "read_text", return_value=one * 2):
            with self.assertRaises(DaemonError):
                PosixDrive.target("/mnt/test")


@unittest.skipUnless(sys.platform in ("linux", "darwin"), "POSIX filesystem semantics")
class PosixMountTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name).resolve()
        self.folder = self.root / "My Servers"
        self.settings = MountConfig(str(self.folder), 8766, "http://localhost", "fixture")
        self.mapping = PosixMapping(str(self.folder), 8766, "mc-" + "0" * 32,
                                    POSIX_MAPPING_VERSION, _cache_profile(self.settings))
        self.service = MountService(self.root, "local")
        self.native = self.service.native

    def test_rejects_relative_or_unsafe_paths(self):
        for value in ("/", "relative", "/home/../target", "/tmp/bad\nname", None):
            with self.subTest(value=value), self.assertRaises(DaemonError):
                mount_folder(value)
        self.assertEqual(mount_folder("~/McClaude"), str(Path.home() / "McClaude"))
        self.assertEqual(mount_folder("~//Servers"), str(Path.home() / "Servers"))

    def test_refuses_symlinks_and_nonempty_folders(self):
        self.folder.mkdir()
        (self.folder / "keep").touch()
        alias = self.root / "alias"
        alias.symlink_to(self.folder)
        for path in (self.folder, alias):
            with self.subTest(path=path), patch.object(self.native, "target", return_value=""), self.assertRaises(DaemonError):
                self.native._prepare_directory(str(path))

    def test_journal_omits_token_and_device_omits_share(self):
        write_private_json(self.service.journal, asdict(self.mapping))
        self.assertEqual(read_mapping(self.service.journal), self.mapping)
        self.assertNotIn(self.settings.token, self.service.journal.read_text())
        self.assertNotIn(self.mapping.share, self.mapping.device)
        self.assertFalse(self.mapping.matches("someone-else"))
        self.assertFalse(self.mapping.same_settings(replace(self.settings, token="different")))

    def test_helper_gets_only_the_loopback_collection(self):
        proc = Mock()
        proc.poll.return_value = None
        with patch("posix_mount.shutil.which", return_value="/usr/bin/rclone"), \
             patch.object(self.native, "target", side_effect=["", self.mapping.device]), \
             patch("posix_mount.subprocess.Popen", return_value=proc) as spawn:
            self.native.mount(self.mapping)
        args, opts = spawn.call_args.args[0], spawn.call_args.kwargs
        self.assertIn(self.mapping.device, args)
        self.assertNotIn(self.mapping.share, repr(args))
        self.assertEqual(opts["env"]["RCLONE_CONFIG_MCCLAUDE_URL"],
                         f"http://127.0.0.1:8766{self.mapping.dav_path}/")
        self.assertNotIn("MCCLAUDE_TOKEN", opts["env"])
        self.assertTrue(opts["pass_fds"])

    def test_dead_child_is_not_reported_as_mounted(self):
        write_private_json(self.service.journal, asdict(self.mapping))
        self.service.server = Mock()
        self.service.thread = Mock()
        self.native.process = Mock()
        self.native.process.poll.return_value = 1
        with patch.object(self.native, "target", return_value=self.mapping.device), \
             patch("mount_service.saved_mount_settings", return_value=self.settings):
            self.assertEqual(self.service.status(True)["mount"], "orphaned")

    def test_replacement_is_left_alone(self):
        with patch.object(self.native, "target", return_value="foreign"), \
             patch.object(self.native, "_unmount_tool", return_value="/sbin/umount"), \
             patch("posix_mount.subprocess.run") as run:
            with self.assertRaises(DaemonError):
                self.native.unmount(self.mapping)
            run.assert_not_called()

    def test_busy_cache_keeps_the_journal(self):
        write_private_json(self.service.journal, asdict(self.mapping))
        with patch.object(self.native, "target", return_value=""), \
             patch.object(self.native, "wait_detached", side_effect=DaemonError("busy", "closing")):
            with self.assertRaises(DaemonError):
                self.service.unmount()
        self.assertEqual(read_mapping(self.service.journal), self.mapping)
