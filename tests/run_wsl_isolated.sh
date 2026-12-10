#!/usr/bin/env bash
set -euo pipefail
scratch=$(mktemp -d /tmp/mcclaude-review.XXXXXX)
trap 'rm -rf -- "$scratch"' EXIT
python3 -m venv --without-pip "$scratch/venv"
curl --fail --silent --show-error --location https://bootstrap.pypa.io/get-pip.py -o "$scratch/get-pip.py"
"$scratch/venv/bin/python" "$scratch/get-pip.py" --no-cache-dir >/dev/null
repo=$(cd "$(dirname "$0")/.." && pwd)
"$scratch/venv/bin/python" -m pip install --quiet --no-cache-dir -r "$repo/dist/requirements.txt"
cd "$repo"
"$scratch/venv/bin/python" -m unittest discover -s tests -p 'test_*.py'
