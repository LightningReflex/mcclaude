"""Read-only capability matrix on disposable Purpur/Paper instances (requires --accept-eula)."""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

from smoke_skript_runtime import Mcp, free_port, wait_for, write
from process_test_support import WINDOWLESS


ROOT = Path(__file__).resolve().parents[1]


def run_case(name, server_jar, extra_jars):
    work = Path(tempfile.mkdtemp(prefix=f"mcclaude-we-{name}-"))
    server = work / "server"
    server.mkdir()
    port, relay_port = free_port(), free_port()
    token = "disposable-" + os.urandom(24).hex()
    write(server / "eula.txt", "eula=true\n")
    write(server / "server.properties", f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\n"
          "view-distance=3\nsimulation-distance=3\n")
    write(server / "plugins/McClaude/config.yml", f"server-url: ws://127.0.0.1:{relay_port}/ws/plugin\n"
          f"server-token: '{token}'\nserver-name: disposable-{name}\n"
          "allowed-paths: ['']\nblocked-files: []\nblocked-commands: []\n")
    shutil.copyfile(ROOT / "minecraft-plugin/build/libs/McClaude.jar", server / "plugins/McClaude.jar")
    for jar in extra_jars:
        shutil.copyfile(jar, server / "plugins" / jar.name)
    env = {**os.environ, "PORT": str(relay_port), "MCCLAUDE_URL": f"http://127.0.0.1:{relay_port}",
           "MCCLAUDE_TOKEN": token}
    with ((work / "relay.log").open("w") as relay_log,
          (work / "server.log").open("w") as server_log,
          (work / "mcp.log").open("w") as mcp_log):
        relay = subprocess.Popen(["node", str(ROOT / "intermediate-server/dist/index.js")],
                                 cwd=work, env=env, stdout=relay_log, stderr=subprocess.STDOUT, **WINDOWLESS)
        minecraft = subprocess.Popen(["java", "-Xms512M", "-Xmx1500M", "-Dterminal.ansi=false",
                                      "-Dterminal.jline=false", "-jar", str(server_jar.resolve()), "nogui"],
                                     cwd=server, env=env, stdin=subprocess.PIPE, stdout=server_log,
                                     stderr=subprocess.STDOUT, text=True, **WINDOWLESS)
        mcp_process = subprocess.Popen(["node", str(ROOT / "mcp-server/dist/index.js")],
                                       cwd=work, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                       stderr=mcp_log, text=True, **WINDOWLESS)
        try:
            mcp = Mcp(mcp_process)
            def online():
                try:
                    result = mcp.call("tools/call", {"name": "list_servers", "arguments": {}})
                    servers = json.loads(result["content"][0]["text"])["servers"]
                    return next((s["id"] for s in servers if s["name"] == f"disposable-{name}" and s["online"]), None)
                except Exception:
                    return None
            mcp.server = wait_for(online, f"{name} server online", timeout=130)
            capabilities = mcp.tool("get_server_capabilities")
            we = capabilities["features"]["worldedit"]
            expected = {"none": ("worldedit_not_installed", None),
                        "fawe": (None, "fawe"), "worldedit": (None, "worldedit"),
                        "both": ("worldedit_conflicting_plugins", None)}[name]
            assert (we["unavailable_reason"], we["implementation"]) == expected, we
            assert capabilities["schema_version"] == 2, capabilities
            assert capabilities["features"]["rendering"]["unavailable_reason"] == "bluemap_not_installed"
            print(f"{name}: {we['implementation']} {we['version']} {we['unavailable_reason']}")
        except Exception:
            print(f"Disposable logs: {work}")
            raise
        finally:
            if minecraft.poll() is None:
                minecraft.stdin.write("stop\n")
                minecraft.stdin.flush()
                try: minecraft.wait(timeout=25)
                except subprocess.TimeoutExpired: minecraft.kill()
            for process in (mcp_process, relay):
                if process.poll() is None:
                    process.terminate()
                    try: process.wait(timeout=10)
                    except subprocess.TimeoutExpired: process.kill()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server", type=Path, required=True)
    parser.add_argument("--fawe", type=Path, required=True)
    parser.add_argument("--worldedit", type=Path, required=True)
    parser.add_argument("--accept-eula", action="store_true", required=True)
    args = parser.parse_args()
    for name, jars in (("none", []), ("fawe", [args.fawe]),
                       ("worldedit", [args.worldedit]), ("both", [args.fawe, args.worldedit])):
        run_case(name, args.server, jars)


if __name__ == "__main__":
    main()
