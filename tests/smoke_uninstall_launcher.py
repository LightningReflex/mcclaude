"""Prove installed-command cleanup occurs after its release process exits."""

import json
import os
import subprocess
import sys
import tempfile
import time
import venv
from pathlib import Path

_config = tempfile.TemporaryDirectory(prefix="mcclaude-launcher-proof-config-")
os.environ["MCCLAUDE_CONFIG_DIR"] = _config.name
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "user-client"))
import windows_install as wi

with tempfile.TemporaryDirectory(prefix="mcclaude-launcher-proof-") as temporary:
    root = Path(temporary) / "McClaude"
    version = "0" * 64
    transaction_id = "a" * 32
    tombstone = Path(temporary) / (".McClaude-removing-" + transaction_id)
    journal = Path(_config.name) / "install-transaction.json"
    proof = Path(_config.name) / "transactions" / transaction_id / "tombstone.json"
    release = root / "releases" / version
    venv.EnvBuilder(with_pip=False).create(root / "bootstrap")
    venv.EnvBuilder(with_pip=False).create(release / "venv")
    (release / "mcclaude.py").write_text(
        "import json,os\nfrom pathlib import Path\n"
        "r=Path(__file__).resolve().parents[2]\n"
        "(r / 'cleanup-pending').write_text(json.dumps({'tombstone':str(r.parent / '.McClaude-removing-" + transaction_id + "'), 'journal':str(Path(os.environ['MCCLAUDE_CONFIG_DIR']) / 'install-transaction.json')}))\n",
        encoding="utf-8",
    )
    (root / "launcher.py").write_text(wi.LAUNCHER, encoding="utf-8")
    (root / "current.json").write_text(json.dumps({"version": version}), encoding="utf-8")
    journal.write_text(json.dumps({"schema": 1, "transaction_id": transaction_id,
                                   "operation": "uninstall", "phase": "cleanup",
                                   "root": str(root.resolve()), "tombstone": str(tombstone)}), encoding="utf-8")
    proof.parent.mkdir(parents=True)
    proof.write_text(json.dumps({"schema": 1, "transaction_id": transaction_id,
                                 "kind": "tombstone", "root": str(root.resolve()),
                                 "target": str(tombstone), "name": tombstone.name,
                                 "digest": None, "file_id": root.stat().st_ino}), encoding="utf-8")
    result = subprocess.run([str(root / "bootstrap" / "Scripts" / "python.exe"), str(root / "launcher.py"), "uninstall"],
                            capture_output=True, text=True, timeout=30,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    assert result.returncode == 0, result.stderr
    deadline = time.monotonic() + 35
    while (root.exists() or tombstone.exists()) and time.monotonic() < deadline:
        time.sleep(0.1)
    assert not root.exists(), "Deferred cleanup did not remove the disposable installation"
    assert not tombstone.exists()
    assert not journal.exists() and not proof.exists()
    print("PASS installed launcher deferred cleanup removed the release and bootstrap after exit")
