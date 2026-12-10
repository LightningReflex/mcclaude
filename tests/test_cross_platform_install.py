"""Dependency-free non-Windows installer contract."""

import os
import sys
import tempfile
import unittest
from pathlib import Path

_temporary = tempfile.TemporaryDirectory(prefix="mcclaude-cross-platform-")
if "config" not in sys.modules:
    os.environ["MCCLAUDE_CONFIG_DIR"] = _temporary.name
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "user-client"))
import windows_install as wi


@unittest.skipIf(sys.platform == "win32", "non-Windows contract")
class UnsupportedTests(unittest.TestCase):
    def test_autostart_install_uninstall_are_structured_unsupported(self):
        for operation in (lambda: wi.autostart("status"),
                          lambda: wi.install(enable_autostart=False),
                          lambda: wi.uninstall()):
            with self.assertRaises(wi.InstallFailure) as error:
                operation()
            self.assertEqual(error.exception.code, "unsupported_platform")


if __name__ == "__main__":
    unittest.main()
