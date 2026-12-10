"""One disabled, triggerless, uniquely named Task Scheduler COM readback proof."""

import json
import os
import sys
import tempfile
import uuid
from pathlib import Path

os.environ["MCCLAUDE_CONFIG_DIR"] = tempfile.mkdtemp(prefix="mcclaude-task-proof-config-")
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "user-client"))
import windows_install as wi

name = f"org.mcclaude.client.proof.{uuid.uuid4().hex}"
scheduler = wi.Scheduler(task_name=name)
try:
    assert scheduler.get() is None, "Disposable task name unexpectedly exists"
    print(f"ABSENT_BEFORE {name}")
    with tempfile.TemporaryDirectory(prefix="mcclaude-task-proof-") as temporary:
        scheduler.register(Path(temporary), enabled=False, trigger=False)
        task = scheduler.get()
        if task is None:
            raise AssertionError("COM registration did not read back")
        snapshot = wi._task_snapshot(task)
        print(json.dumps({"task_name": name, "readback": snapshot}, sort_keys=True))
        assert not snapshot["enabled"] and snapshot["trigger_type"] == -1
        assert snapshot["action_type"] == 0 and snapshot["hidden"]
        assert snapshot["logon_type"] == 3 and snapshot["run_level"] == 0
finally:
    try:
        if scheduler.get() is not None:
            scheduler.delete()
        assert scheduler.get() is None, "Disposable task cleanup did not read back absent"
        print(f"CLEANED {name}")
    finally:
        import shutil
        shutil.rmtree(os.environ["MCCLAUDE_CONFIG_DIR"], ignore_errors=True)
