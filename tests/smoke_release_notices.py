"""Verify notice packaging in the built shaded JAR and Windows portable runner."""

import base64
import re
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from build import PORTABLE_JS_LICENSES, portable_notices  # noqa: E402


def verify_jar():
    jar = ROOT / "minecraft-plugin/build/libs/McClaude.jar"
    prefix = "META-INF/licenses/"
    sources = {"mcclaude/LICENSE": ROOT / "LICENSE"}
    for file in (ROOT / "notices/java").rglob("*"):
        if file.is_file():
            sources[file.relative_to(ROOT / "notices/java").as_posix()] = file
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        included = [name.removeprefix(prefix) for name in names if name.startswith(prefix) and not name.endswith("/")]
        assert sorted(included) == sorted(sources), included
        for relative, source in sources.items():
            assert archive.read(prefix + relative) == source.read_bytes(), relative
        for retained in ("META-INF/LICENSE", "META-INF/LICENSE-Unicode-Data.txt",
                         "com/mcclaude/libs/okhttp3/internal/publicsuffix/NOTICE",
                         "com/mcclaude/libs/okhttp3/internal/publicsuffix/publicsuffixes.gz"):
            assert retained in names, retained
        external = ("com/fastasyncworldedit/", "com/sk89q/worldedit/", "de/bluecolored/bluemap/",
                    "org/bukkit/", "io/papermc/", "ch/njol/skript/", "org/skriptlang/", "org/apache/logging/log4j/")
        assert not any(name.endswith(".class") and name.startswith(external) for name in names)


def verify_portable():
    dist = ROOT / "dist"
    runner = (dist / "mcclaude.py").read_text(encoding="utf-8")
    assert portable_notices() in runner
    for package, (version, _) in PORTABLE_JS_LICENSES.items():
        assert runner.count(f"# --- {package}@{version} ---") == 1
    assert len(PORTABLE_JS_LICENSES) == 8
    encoded = re.search(r'^_MCP_SERVER_JS_B64 = "([A-Za-z0-9+/=]+)"$', runner, re.MULTILINE)
    assert encoded is not None
    assert base64.b64decode(encoded[1], validate=True) == (ROOT / "mcp-server/dist/bundle-full.js").read_bytes()
    compile(runner, str(dist / "mcclaude.py"), "exec")
    for tag in ("312", "313", "314"):
        lock = Path("locks") / f"win-amd64-cp{tag}.txt"
        assert (dist / lock).read_bytes() == (ROOT / lock).read_bytes(), lock


if __name__ == "__main__":
    verify_jar()
    verify_portable()
    print("Release notices, shaded class boundaries, embedded MCP payload and Windows locks passed")
