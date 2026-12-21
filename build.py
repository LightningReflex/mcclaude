"""
Build script for McClaude.

Bundles the MCP server JS and all Python modules into a single mcclaude.py.

Usage: python build.py
Output: dist/mcclaude.py with license notices + dist/requirements.txt + dist/locks/
"""

import json
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).parent
MCP_DIR = ROOT / "mcp-server"
CLIENT_DIR = ROOT / "user-client"
DIST_DIR = ROOT / "dist"

PORTABLE_JS_LICENSES = {
    "@modelcontextprotocol/sdk": ("1.29.0", "modelcontextprotocol-sdk-1.29.0.txt"),
    "ajv": ("8.18.0", "ajv-8.18.0.txt"),
    "ajv-formats": ("3.0.1", "ajv-formats-3.0.1.txt"),
    "fast-deep-equal": ("3.1.3", "fast-deep-equal-3.1.3.txt"),
    "fast-uri": ("3.1.0", "fast-uri-3.1.0.txt"),
    "json-schema-traverse": ("1.0.0", "json-schema-traverse-1.0.0.txt"),
    "zod": ("4.3.6", "zod-4.3.6.txt"),
    "zod-to-json-schema": ("3.25.2", "zod-to-json-schema-3.25.2.txt"),
}

MODULES = ["crypto", "config", "installer", "api", "drive", "mount_service", "posix_mount", "daemon", "windows_install", "tui", "cli"]

HEADER = '''
"""
McClaude — Let Claude Code or Codex develop Minecraft plugins on a live server.

Single-file portable script. Run with: py mcclaude.py
Requirements: pip install -r requirements.txt
"""
from __future__ import annotations
'''

def check_bundle_notices(metafile: Path):
    """Verify coverage against esbuild's nonempty inputs, rather than the npm manifest."""
    outputs = json.loads(metafile.read_text(encoding="utf-8"))["outputs"]
    inputs = outputs["dist/bundle-full.js"]["inputs"]
    bundled = set()
    checked_packages = set()
    for source, stats in inputs.items():
        parts = (MCP_DIR / source).parts
        if not stats["bytesInOutput"] or "node_modules" not in parts:
            continue
        start = len(parts) - parts[::-1].index("node_modules")
        end = start + (2 if parts[start].startswith("@") else 1)
        package_dir = Path(*parts[:end])
        if package_dir in checked_packages:
            continue
        checked_packages.add(package_dir)
        package = json.loads((package_dir / "package.json").read_text(encoding="utf-8"))
        name, version = package["name"], package["version"]
        notice = PORTABLE_JS_LICENSES.get(name)
        if notice is None or notice[0] != version:
            raise ValueError(f"No reviewed portable notice for {name}@{version}")
        license_path = ROOT / "notices" / "portable-js" / notice[1]
        if license_path.read_bytes() != (package_dir / "LICENSE").read_bytes():
            raise ValueError(f"Portable notice differs from the bundled {name}@{version} license")
        bundled.add(name)
    if extra := sorted(PORTABLE_JS_LICENSES.keys() - bundled):
        raise ValueError(f"Portable notices include packages outside the bundle: {', '.join(extra)}")


def build_mcp_bundle() -> str:
    """Bundle MCP server TypeScript into a single JS file."""
    print("[1/4] Bundling MCP server JS...")
    npx = "npx.cmd" if sys.platform == "win32" else "npx"
    with tempfile.TemporaryDirectory(prefix="mcclaude-bundle-") as directory:
        metafile = Path(directory) / "bundle.json"
        result = subprocess.run(
            [npx, "esbuild", "src/index.ts", "--bundle", "--platform=node",
             "--target=node18", "--format=esm", "--external:dotenv",
             "--outfile=dist/bundle-full.js", f"--metafile={metafile}"],
            cwd=str(MCP_DIR), capture_output=True, text=True,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if result.returncode != 0:
            print(f"  esbuild failed: {result.stderr}")
            sys.exit(1)
        check_bundle_notices(metafile)

    js = (MCP_DIR / "dist" / "bundle-full.js").read_text(encoding="utf-8")
    print(f"  Bundled: {len(js) // 1024}KB")
    return js


def portable_notices() -> str:
    """Carry the licenses in the single-file runner as readable Python comments."""
    licenses = [("McClaude", ROOT / "LICENSE")]
    licenses.extend(
        (f"{name}@{version}", ROOT / "notices" / "portable-js" / filename)
        for name, (version, filename) in PORTABLE_JS_LICENSES.items()
    )
    lines = ["# BEGIN PORTABLE LICENSE NOTICES"]
    for label, path in licenses:
        lines.append(f"# --- {label} ---")
        lines.extend(f"# {line}" if line else "#" for line in path.read_text(encoding="utf-8").splitlines())
        lines.append("#")
    lines.append("# END PORTABLE LICENSE NOTICES")
    return "\n".join(lines)


def read_module(name: str) -> str:
    """Read a Python module and strip cross-module imports."""
    path = CLIENT_DIR / f"{name}.py"
    if not path.exists():
        print(f"  Warning: {path} not found")
        return ""

    lines = []
    skip_main_block = False
    for line in path.read_text(encoding="utf-8").splitlines():
        # Skip imports that reference the mcclaude package (will be in same file)
        stripped = line.lstrip()
        # Skip cross-module imports (everything is in one file when built)
        local_modules = tuple(MODULES)
        is_local = (
            stripped.startswith("from mcclaude.") or stripped.startswith("import mcclaude.")
            or any(stripped.startswith(f"from {m} import") for m in local_modules)
            or any(stripped == f"import {m}" for m in local_modules)
        )
        if is_local:
            indent = line[:len(line) - len(stripped)]
            lines.append(f"{indent}pass  # [merged] {stripped}")
            continue
        if line.startswith("from __future__"):
            continue
        # Strip if __name__ == "__main__" blocks (build script adds its own)
        if line.strip().startswith("if __name__"):
            skip_main_block = True
            continue
        if skip_main_block:
            if line and not line[0].isspace():
                skip_main_block = False
            else:
                continue
        lines.append(line)

    return "\n".join(lines)


def build():
    DIST_DIR.mkdir(exist_ok=True)

    # 1. Bundle MCP JS
    js_code = build_mcp_bundle()

    # 2. Read modules
    print("[2/4] Reading Python modules...")
    modules = {}
    for name in MODULES:
        modules[name] = read_module(name)
        lines = modules[name].count("\n")
        print(f"  {name}.py: {lines} lines")

    # 3. Assemble
    print("[3/4] Assembling mcclaude.py...")

    # Collect all unique stdlib/3rd-party imports from all modules
    parts = [HEADER, portable_notices(), ""]

    # Embed the MCP JS
    # Use triple-quoted raw string to avoid escaping issues
    parts.append("# " + "═" * 68)
    parts.append(f"# Embedded MCP Server JS ({len(js_code) // 1024}KB)")
    parts.append("# " + "═" * 68)
    parts.append("")
    # Write JS as a base64 blob to avoid string escaping nightmares
    import base64
    js_b64 = base64.b64encode(js_code.encode("utf-8")).decode("ascii")
    parts.append("import base64 as _b64")
    parts.append(f'_MCP_SERVER_JS_B64 = "{js_b64}"')
    parts.append("_MCP_SERVER_JS = _b64.b64decode(_MCP_SERVER_JS_B64).decode('utf-8')")
    parts.append("")

    # Add each module with a section header
    for name in MODULES:
        parts.append("# " + "═" * 68)
        parts.append(f"# Module: {name}")
        parts.append("# " + "═" * 68)
        parts.append("")
        parts.append(modules[name])
        parts.append("")

    # Wire the embedded JS into the install function
    parts.append("# Wire embedded JS into installer")
    parts.append("install_mcp_server._embedded_js = _MCP_SERVER_JS")
    parts.append("DAEMON_ENTRY = Path(__file__).resolve()")
    parts.append("")

    # Entry point
    parts.append("# " + "═" * 68)
    parts.append("# Entry Point")
    parts.append("# " + "═" * 68)
    parts.append("")
    parts.append("if __name__ == '__main__':")
    parts.append("    raise SystemExit(cli_main())")
    parts.append("")

    combined = "\n".join(parts)

    out_path = DIST_DIR / "mcclaude.py"
    out_path.write_text(combined, encoding="utf-8", newline="\n")
    print(f"  Output: {out_path} ({len(combined) // 1024}KB, {combined.count(chr(10))} lines)")

    # 4. Requirements
    print("[4/4] Writing requirements.txt...")
    req_path = DIST_DIR / "requirements.txt"
    req_path.write_text(
        "textual>=0.50.0\n"
        "requests>=2.28.0\n"
        "cryptography>=41.0.0\n"
        "wsgidav>=4.3.0\n"
        "cheroot>=10.0.0\n"
        "pywin32>=306; sys_platform == 'win32'\n"
        "tomlkit>=0.13.0,<1\n",
        encoding="utf-8", newline="\n",
    )
    lock_out = DIST_DIR / "locks"
    lock_out.mkdir(exist_ok=True)
    for lock in sorted((ROOT / "locks").glob("win-amd64-cp3*.txt")):
        shutil.copyfile(lock, lock_out / lock.name)

    print()
    print(f"Done! Ship:")
    print(f"  dist/mcclaude.py       ({len(combined) // 1024}KB)")
    print(f"  dist/requirements.txt")
    print(f"  dist/locks/           (hashed Windows wheel locks)")


if __name__ == "__main__":
    build()
