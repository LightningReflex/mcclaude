#!/usr/bin/env bash
set -euo pipefail

if [[ $(uname -s) != Darwin || $# != 3 ]]; then
    printf 'Usage on macOS: bash %s /abs/path/purpur.jar /abs/path/fawe.jar /abs/path/worldedit.jar\n' "$0" >&2
    exit 2
fi

repo=$(cd "$(dirname "$0")/.." && pwd)
cd "$repo"
for jar in "$@"; do
    [[ $jar = /* && -f $jar ]] || { printf 'All jar arguments must be existing absolute paths.\n' >&2; exit 2; }
done
java_version=$(java -version 2>&1)
[[ $java_version == *'version "25.'* ]] || { printf 'Use Java 25 to launch the disposable servers.\n' >&2; exit 2; }

scratch=$(mktemp -d "${MCCLAUDE_DARWIN_TEMP_PARENT:-${TMPDIR:-/tmp}}/mcclaude-darwin.XXXXXX")
scratch=$(cd "$scratch" && pwd -P)
trap 'rm -rf -- "$scratch"' EXIT
# The optional probe must traverse the disposable parent and read its public control.
if [[ -n ${MCCLAUDE_DARWIN_SECOND_PRINCIPAL_PROBE:-} ]]; then
    chmod 0711 "$scratch"
fi
export TMPDIR="$scratch"
export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Djava.io.tmpdir=\"$scratch\""

# Requires Gradle 9.8.x and an installed Java 21 Gradle toolchain, plus Java 25 on PATH.
"${GRADLE:-gradle}" -p minecraft-plugin test --tests '*DarwinSchematicTest' --rerun-tasks
"${GRADLE:-gradle}" -p minecraft-plugin build
npm --prefix mcp-server ci
npm --prefix mcp-server run build
npm --prefix intermediate-server ci
npm --prefix intermediate-server run build

# Watch the real server explicitly refuse the still-quarantined production route.
for backend in fawe worldedit; do
    python3 tests/smoke_worldedit_capabilities.py \
        --server "$1" --fawe "$2" --worldedit "$3" --case "$backend" --darwin-quarantine --accept-eula
done
