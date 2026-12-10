#!/usr/bin/env bash
set -euo pipefail

if [[ $(uname -s) != Darwin || $(uname -m) != arm64 || $# != 3 ]]; then
    printf 'Usage on native Apple Silicon: bash %s /abs/path/purpur.jar /abs/path/fawe.jar /abs/path/worldedit.jar\n' "$0" >&2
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
"${GRADLE:-gradle}" -p minecraft-plugin test --tests '*DarwinSchematicTest' --tests '*WorldEditSchematicTest' --rerun-tasks
"${GRADLE:-gradle}" -p minecraft-plugin build worldEditSmokeJar
npm --prefix mcp-server ci
npm --prefix mcp-server run build
npm --prefix intermediate-server ci
npm --prefix intermediate-server run build

# The production relay defaults to a wildcard listener. Isolate only the test process.
export NODE_OPTIONS="${NODE_OPTIONS:+$NODE_OPTIONS }--require=\"$repo/tests/loopback_relay.cjs\""
export MCCLAUDE_SMOKE_BIND_LOG="${MCCLAUDE_SMOKE_BIND_LOG:-$scratch/relay-binds.log}"
mkdir -p "$(dirname "$MCCLAUDE_SMOKE_BIND_LOG")"
for backend in fawe worldedit; do
    python3 tests/smoke_worldedit_capabilities.py \
        --server "$1" --fawe "$2" --worldedit "$3" --case "$backend" --darwin-schematics --accept-eula
done
