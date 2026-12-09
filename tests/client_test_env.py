"""Isolate the Python suite before its first client import."""

import os
import sys
import tempfile
from pathlib import Path

CLIENT = Path(__file__).resolve().parents[1] / "user-client"
_suite_config = tempfile.TemporaryDirectory(prefix="mcclaude-client-suite-")
SUITE_CONFIG = Path(_suite_config.name).resolve()
os.environ["MCCLAUDE_CONFIG_DIR"] = str(SUITE_CONFIG)
sys.path.insert(0, str(CLIENT))

import config

assert config.CONFIG_DIR == SUITE_CONFIG, "Client configuration was imported before test isolation."
