"""Read-only capability matrix on disposable Purpur/Paper instances (requires --accept-eula)."""

import argparse
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
from uuid import uuid4

from smoke_skript_runtime import Mcp, free_port, wait_for, write
from process_test_support import WINDOWLESS


ROOT = Path(__file__).resolve().parents[1]


def run_case(name, server_jar, extra_jars, legacy_plugin=None):
    work = Path(tempfile.mkdtemp(prefix=f"mcclaude-we-{name}-"))
    server = work / "server"
    server.mkdir()
    port, relay_port = free_port(), free_port()
    if name == "bluemap":
        web_port = free_port()
        write(server / "plugins/BlueMap/webserver.conf", f'enabled: false\nip: "127.0.0.1"\nport: {web_port}\n')
        write(server / "plugins/BlueMap/core.conf", "accept-download: true\nrender-thread-count: 1\n")
    token = "disposable-" + os.urandom(24).hex()
    write(server / "eula.txt", "eula=true\n")
    write(server / "server.properties", f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\n"
          "view-distance=3\nsimulation-distance=3\n")
    write(server / "plugins/McClaude/config.yml", f"server-url: ws://127.0.0.1:{relay_port}/ws/plugin\n"
          f"server-token: '{token}'\nserver-name: disposable-{name}\n"
          "allowed-paths: ['']\nblocked-files: []\nblocked-commands: []\n")
    shutil.copyfile(legacy_plugin or ROOT / "minecraft-plugin/build/libs/McClaude.jar", server / "plugins/McClaude.jar")
    for jar in extra_jars:
        shutil.copyfile(jar, server / "plugins" / jar.name)
    identity = work / "identity.json"
    with os.fdopen(os.open(identity, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as stream:
        json.dump({"seed": os.urandom(32).hex()}, stream)
    env = {**os.environ, "PORT": str(relay_port), "MCCLAUDE_URL": f"http://127.0.0.1:{relay_port}",
           "MCCLAUDE_TOKEN": token, "MCCLAUDE_OPERATION_IDENTITY_FILE": str(identity)}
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
            if legacy_plugin:
                assert "skript" in mcp.tool("get_server_capabilities")
                for operation in ("worldedit_operation_status", "worldedit_cancel_operation"):
                    mcp.tool(operation, error="worldedit_capability_unavailable", operation_id=f"{uuid4()}.{uuid4()}")
                print("legacy plugin: existing capabilities work and operation tools report unavailable")
                return

            def read_inventory(previous=None):
                try:
                    result = mcp.tool("get_server_capabilities")
                except AssertionError:
                    return None  # The relay can be reconnecting during a config reload.
                stamp = result["features"]["worldedit"]["inventory_refreshed_at"]
                return result if stamp and stamp != previous else None

            capabilities = wait_for(read_inventory, "jar inventory refresh")
            we = capabilities["features"]["worldedit"]
            expected = {"none": ("worldedit_not_installed", None),
                        "fawe": (None, "fawe"), "worldedit": (None, "worldedit"),
                        "both": ("worldedit_conflicting_plugins", None),
                        "bluemap": ("worldedit_not_installed", None)}[name]
            assert (we["unavailable_reason"], we["implementation"]) == expected, we
            assert capabilities["schema_version"] == 2, capabilities
            assert we["operation_registry"]["identity_protocol"] == 1
            assert not we["operation_registry"]["start_available"]
            epoch = we["operation_registry"]["epoch"]
            unregistered = f"{epoch}.{uuid4()}"
            mcp.tool("worldedit_operation_status", error="worldedit_operation_not_found", operation_id=unregistered)
            unavailable = f"{uuid4()}.{uuid4()}"
            for operation in ("worldedit_operation_status", "worldedit_cancel_operation"):
                result = mcp.tool(operation, error="worldedit_operation_epoch_unavailable", operation_id=unavailable)
                assert "request_nonce" not in result, result
            if name == "bluemap":
                assert capabilities["features"]["rendering"]["detected"], capabilities["features"]["rendering"]

                def rendering_ready():
                    rendering = mcp.tool("get_server_capabilities")["features"]["rendering"]
                    return rendering if rendering["api_health"] == "ready" else None

                rendering = wait_for(rendering_ready, "BlueMap API readiness", timeout=130)
                assert rendering["detected"] and rendering["api_available"], rendering
                assert not rendering["private_renderer"]["available"], rendering
                with socket.socket() as sock:
                    assert sock.connect_ex(("127.0.0.1", web_port)) != 0, "BlueMap webserver opened its test port"
                print(f"BlueMap {rendering['version']}, API {rendering['api_version']} ready with webserver disabled")
            else:
                assert capabilities["features"]["rendering"]["unavailable_reason"] == "bluemap_not_installed"
            if name == "fawe":
                def reload_inventory(previous):
                    minecraft.stdin.write("mcclaude reload\n")
                    minecraft.stdin.flush()
                    result = wait_for(lambda: read_inventory(previous), "new inventory after config reload")
                    return result["features"]["worldedit"]

                corrupt = server / "plugins/unverifiable.jar"
                corrupt.write_bytes(b"not a jar")
                denied = reload_inventory(we["inventory_refreshed_at"])
                assert denied["unavailable_reason"] == "worldedit_jar_inventory_unavailable", denied
                corrupt.unlink()
                restored = reload_inventory(denied["inventory_refreshed_at"])
                assert restored["implementation"] == "fawe" and restored["available"], restored
                assert restored["operation_registry"]["epoch"] == epoch
                mcp.tool("worldedit_operation_status", error="worldedit_operation_not_found", operation_id=unregistered)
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
    parser.add_argument("--bluemap", type=Path, help="Also test BlueMap with its built-in webserver disabled")
    parser.add_argument("--legacy-plugin", type=Path, help="Also test a phase 1 McClaude jar")
    parser.add_argument("--accept-eula", action="store_true", required=True)
    args = parser.parse_args()
    for name, jars in (("none", []), ("fawe", [args.fawe]),
                       ("worldedit", [args.worldedit]), ("both", [args.fawe, args.worldedit])):
        run_case(name, args.server, jars)
    if args.bluemap:
        run_case("bluemap", args.server, [args.bluemap])
    if args.legacy_plugin:
        run_case("legacy", args.server, [], args.legacy_plugin)


if __name__ == "__main__":
    main()
