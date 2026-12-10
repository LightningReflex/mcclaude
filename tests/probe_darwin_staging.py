#!/usr/bin/env python3
"""Run under an existing, separate unprivileged account against a disposable fixture."""

import errno
import os
from pathlib import Path
import sys


def must_be_denied(action):
    try:
        action()
    except OSError as exc:
        if exc.errno in {errno.EACCES, errno.EPERM}:
            return
        raise
    raise SystemExit("The second principal accessed staging.")


def main():
    if sys.platform != "darwin" or len(sys.argv) != 4 or os.geteuid() == 0:
        raise SystemExit("Expected a non-root macOS account and CONTROL STAGE PAYLOAD arguments.")
    control, stage, payload = map(Path, sys.argv[1:])
    if (control.name != "public-control.txt" or not stage.name.startswith(".mcclaude-stage-")
            or payload != stage / "payload.tmp" or control.parent != stage.parent):
        raise SystemExit("Probe only accepts the isolated McClaude fixture layout.")
    if control.read_text(encoding="utf-8") != "McClaude Darwin fixture\n":
        raise SystemExit("The second principal could not read the public fixture control.")

    def read_payload():
        with payload.open("rb") as stream:
            stream.read(1)

    must_be_denied(lambda: os.listdir(stage))
    must_be_denied(read_payload)
    print(f"PASS_SECOND_PRINCIPAL {os.geteuid()}")


if __name__ == "__main__":
    main()
