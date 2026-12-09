"""Exercise feature 4 with disposable loopback Paper, a real player, relay and MCP."""

import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
from queue import Queue
import secrets
import shutil
import subprocess
import tempfile
from threading import Thread
from urllib.request import Request, urlopen
from uuid import uuid4

from smoke_skript_runtime import ROOT, Mcp, free_port, mounted_request, wait_for, write

PLAYER = "MetricsSmoke"
LIBS = ROOT / "minecraft-plugin/build/libs"


def text_tool(mcp, tool, **kwargs):
    request = mcp.send_tool(tool, **kwargs)
    result = mcp.collect(request)[request]
    assert not result.get("isError"), result
    return json.loads(result["content"][0]["text"])


def locate_server(env):
    try:
        request = Request(env["MCCLAUDE_URL"] + "/api/servers",
                          headers={"X-Token-Hash": sha256(env["MCCLAUDE_TOKEN"].encode()).hexdigest()})
        with urlopen(request, timeout=1) as response:
            servers = json.load(response)["servers"]
        return next((server["id"] for server in servers if server["online"]), None)
    except OSError:
        return None


def check_metrics(mcp, world_count=3, online=0):
    data = mcp.tool("get_server_metrics")
    assert data["server"]["implementation"] == "Paper", data
    assert data["captured_at"].endswith("Z") and data["server"]["minecraft_version"]
    assert all(value > 0 for value in data["tick"]["tps"].values()), data
    assert 0 < data["tick"]["mspt"] < 1000, data
    assert data["players"] == {"online": online, "max": 7}, data
    worlds = data["worlds"]
    assert worlds["total"] == worlds["returned"] == world_count and not worlds["truncated"], worlds
    assert {row["environment"] for row in worlds["items"]} == {"NORMAL", "NETHER", "THE_END"}, worlds
    assert sum(row["players"] for row in worlds["items"]) == online
    assert all(row["loaded_chunks"] >= 0 and row["entities"] is None
               and row["unavailable"]["entities"] == "no_bounded_entity_count_api" for row in worlds["items"]), worlds
    first = mcp.tool("get_server_metrics", world_limit=1)["worlds"]
    assert first["next_offset"] == 1 and first["truncated"] and first["items"][0]["id"] == worlds["items"][0]["id"], first
    last = mcp.tool("get_server_metrics", world_offset=1, world_limit=64)["worlds"]
    assert last["returned"] == world_count - 1 and last["next_offset"] is None and last["truncated"], last
    empty = mcp.tool("get_server_metrics", world_offset=2147483647)["worlds"]
    assert empty["returned"] == 0 and empty["next_offset"] is None, empty
    jvm = data["jvm"]
    assert jvm["uptime_ms"] >= 1000 and jvm["runtime"]["available_processors"] > 0, jvm
    assert 0 < jvm["heap"]["used_bytes"] <= jvm["heap"]["committed_bytes"] <= jvm["heap"]["max_bytes"], jvm
    assert 0 < jvm["threads"]["daemon"] <= jvm["threads"]["peak"] and jvm["threads"]["live"] > 0, jvm
    assert len(jvm["gc"]["items"]) >= 1, jvm
    assert all(row["collection_count"] >= 0 and row["collection_time_ms"] >= 0 for row in jvm["gc"]["items"]), jvm
    encoded = json.dumps(data).encode()
    assert len(encoded) < 96 * 1024 and b"smoke-private-argument" not in encoded
    assert set(text_tool(mcp, "get_server_info")) == {
        "version", "bukkitVersion", "players", "maxPlayers", "motd", "tps", "onlinePlayers",
    }
    return data


class Player:
    def __init__(self, process):
        self.process = process
        self.responses = Queue()
        Thread(target=self._receive, daemon=True).start()
        self.expect("ready")

    def _receive(self):
        for line in self.process.stdout:
            try:
                self.responses.put(json.loads(line))
            except json.JSONDecodeError:
                continue
        self.responses.put({"status": "closed"})

    def expect(self, status):
        response = self.responses.get(timeout=20)
        assert response["status"] == status, response

    def send(self, *args):
        self.process.stdin.write(json.dumps(args) + "\n")
        self.process.stdin.flush()
        if args[0] != "quit":
            self.expect("ok")


def check_gui(a, b, player, command, paper_log, raw):
    def render(tool, mcp=a, **params):
        return text_tool(mcp, tool, player=PLAYER, **params)

    def edit(slots, mcp=a):
        return render("gui_set", mcp, slots=json.dumps(slots))

    def diff(mcp=a, **params):
        return mcp.tool("gui_diff", player=PLAYER, **params)

    assert diff()["status"] == "no_session"
    initial = [{"slot": 0, "type": "diamond"}, {"slot": 1, "type": "paper", "name_styled": "&aLabel"}]
    first = render("gui_open", title="Feature 4 Smoke", rows=6, slots=json.dumps(initial))
    session = first["session_id"]
    assert diff()["status"] == "no_snapshot"
    assert render("gui_read")["version"] == 0
    assert diff()["status"] == "unchanged"
    assert not edit([{"slot": 0, "type": "diamond", "amount": 2}, {"slot": 1, "type": "air"},
                     {"slot": 2, "type": "gold_ingot"}])["conflict"]
    beta = render("gui_read", b)
    result = diff(session_id=session)
    assert [row["slot"] for row in result["added"]] == [2]
    assert [row["slot"] for row in result["removed"]] == [1]
    assert [row["slot"] for row in result["changed"]] == [0]
    assert result["removed"][0]["before"]["name_styled"] == "&aLabel"
    assert result["changed"][0]["before"]["amount"] == 1 and result["changed"][0]["after"]["amount"] == 2
    assert all(result[field][0]["source"] == "agent" for field in ("added", "removed", "changed"))
    assert result == diff(session_id=session) and diff(b)["status"] == "unchanged"
    assert beta["version"] == result["version"]
    assert not edit([{"slot": 3, "type": "stone"}], b)["conflict"]
    rejected = edit([{"slot": 5, "type": "stone"}])
    assert rejected["conflict"] and rejected["last_read_version"] == beta["version"]
    assert diff()["baseline_version"] == 0

    render("gui_read")
    assert diff()["status"] == "unchanged"
    player.send("move", 0, 4)
    moved = wait_for(lambda: (result if (result := diff())["status"] == "changed" else None), "player move")
    assert moved["player_interaction_since_baseline"]
    assert moved["removed"][0]["slot"] == 0 and moved["added"][0]["slot"] == 4, moved
    assert moved["added"][0]["source"] == moved["removed"][0]["source"] == "player_interaction", moved
    render("gui_read", b)
    assert edit([{"slot": 5, "type": "stone"}])["conflict"]
    render("gui_read")
    command(f"mcclaude-smoke-gui-metrics meta {PLAYER} 2")
    wait_for(lambda: "gui-meta-changed" in paper_log(), "hidden item mutation")
    hidden = diff()["changed"][0]
    assert hidden["slot"] == 2 and hidden["source"] == "unknown" and hidden["unrepresented_change"], hidden
    assert edit([{"slot": 5, "type": "stone"}])["conflict"]
    render("gui_read")

    player.send("close")
    assert diff()["status"] == "unchanged"
    command(f"op {PLAYER}")
    wait_for(lambda: f"Made {PLAYER} a server operator" in paper_log(), "smoke player permissions")
    player.send("chat", "/mcclaude gui")
    player.send("move", 4, 6)
    wait_for(lambda: diff()["status"] == "changed", "player move after reopening the window")
    render("gui_read")
    large_items = [{"slot": i, "type": "paper", "lore": ["X" * 1400]} for i in range(54)]
    assert not edit(large_items)["conflict"]
    bounded = diff()
    assert len(bounded["added"]) + len(bounded["changed"]) == 54, bounded["status"]
    assert all(row["after"].get("details_truncated") for field in ("added", "changed") for row in bounded[field])
    assert len(json.dumps(bounded).encode()) < 128 * 1024

    raw_id = str(uuid4())
    raw("gui_read", player=PLAYER, client_id=raw_id)
    assert raw("gui_diff", player=PLAYER, client_id=raw_id)["result"]["status"] == "unchanged"
    assert raw("gui_read", player=PLAYER)["result"]["session_id"] == session
    assert raw("gui_observer_close", client_id=raw_id)["result"]["success"]
    assert raw("gui_diff", player=PLAYER, client_id=raw_id)["result"]["error"]["code"] == "gui_observer_closed"
    assert raw("gui_diff", player=PLAYER)["result"]["error"]["code"] == "gui_invalid_request"
    assert raw("get_server_metrics", world_limit=65)["result"]["error"]["code"] == "metrics_invalid_request"
    assert diff()["status"] == "changed"

    assert render("gui_close")["session_id"] == session
    closed = diff()
    assert closed["status"] == "session_closed" and closed["end_reason"] == "gui_closed", closed
    reopened = render("gui_open", title="Second design")["session_id"]
    assert reopened != session and diff()["status"] == "session_reset"
    assert diff(b, session_id=session)["status"] == "session_reset"
    assert diff(session_id=reopened)["status"] == "no_snapshot"
    assert not edit([{"slot": 0, "type": "apple"}])["conflict"]
    assert diff()["status"] == "session_reset"
    render("gui_read")
    return reopened


def stop(process, line=None):
    if process.poll() is not None:
        return
    if line is None:
        process.terminate()
    else:
        try:
            process.stdin.write(line)
            process.stdin.flush()
        except OSError:
            pass
    try:
        process.wait(timeout=25)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--paper", type=Path, required=True)
    parser.add_argument("--skript", type=Path, required=True)
    parser.add_argument("--mineflayer", type=Path, required=True)
    parser.add_argument("--legacy-plugin", type=Path)
    parser.add_argument("--java", default="java")
    parser.add_argument("--node", default="node")
    parser.add_argument("--mcp-entry", type=Path, default=ROOT / "mcp-server/dist/index.js")
    parser.add_argument("--minecraft-version", default="1.21.8")
    parser.add_argument("--accept-eula", action="store_true", required=True)
    args = parser.parse_args()

    work = Path(tempfile.mkdtemp(prefix="mcclaude-gui-metrics-smoke-"))
    print(f"Smoke artifacts in {work}", flush=True)
    server, paper_path = work / "server", work / "paper.log"
    relay_port, game_port = free_port(), free_port()
    while game_port == relay_port:
        game_port = free_port()
    token = secrets.token_hex(24)
    env = {**os.environ, "PORT": str(relay_port), "MCCLAUDE_URL": f"http://127.0.0.1:{relay_port}",
           "MCCLAUDE_TOKEN": token, "LOG_LEVEL": "2"}
    write(server / "eula.txt", "eula=true\n")
    write(server / "server.properties", f"server-ip=127.0.0.1\nserver-port={game_port}\nonline-mode=false\n"
          "view-distance=3\nsimulation-distance=3\nmax-players=7\n"
          "pause-when-empty-seconds=-1\nenforce-secure-profile=false\n")
    write(server / "plugins/McClaude/config.yml", f"server-url: ws://127.0.0.1:{relay_port}/ws/plugin\n"
          f"server-token: '{token}'\nserver-name: disposable-gui-metrics\nreconnect-delay-seconds: 1\n")
    for jar in (args.skript, LIBS / "SkriptSmokeHooks.jar", LIBS / "McClaude.jar"):
        shutil.copyfile(jar, server / "plugins" / jar.name)
    cache = args.paper.resolve().parent / "cache"
    if cache.is_dir():
        shutil.copytree(cache, server / "cache")
    processes = []

    with (work / "relay.log").open("w", encoding="utf-8") as relay_log, \
            paper_path.open("w", encoding="utf-8") as paper_log, \
            (work / "mcp.log").open("w", encoding="utf-8") as mcp_log, \
            (work / "player.log").open("w", encoding="utf-8") as player_log:
        def start(command, output, *, stdin=None, stdout=None, cwd=work):
            process = subprocess.Popen(command, cwd=cwd, env=env, stdin=stdin, stdout=stdout or output,
                                       stderr=output, text=True, encoding="utf-8")
            processes.append(process)
            return process

        def start_relay():
            return start([args.node, str(ROOT / "intermediate-server/dist/index.js")], relay_log)

        def start_paper():
            return start([args.java, "-Xms512M", "-Xmx1G", "-XX:ActiveProcessorCount=4",
                          "-Dterminal.ansi=false", "-Dterminal.jline=false",
                          "-Dsmoke.arg=smoke-private-argument", "-jar", str(args.paper.resolve()), "--nogui"],
                         paper_log, stdin=subprocess.PIPE, cwd=server)

        def mcp():
            return Mcp(start([args.node, str(args.mcp_entry.resolve())], mcp_log,
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE))

        def player():
            return Player(start([args.node, str(ROOT / "tests/gui_smoke_player.mjs"), str(args.mineflayer.resolve()),
                                 str(game_port), args.minecraft_version, PLAYER], player_log,
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE))

        def paper_text():
            return paper_path.read_text(encoding="utf-8", errors="replace")

        relay = start_relay()
        paper = start_paper()
        try:
            a, b = mcp(), mcp()
            a.server = b.server = wait_for(lambda: locate_server(env), "relay registration")
            wait_for(lambda: 'Done (' in paper_text(), "Paper startup")
            public = {tool["name"]: tool for tool in a.call("tools/list")["tools"]}
            assert public["get_server_metrics"]["outputSchema"] and public["gui_diff"]["outputSchema"]
            original = check_metrics(a)

            def command(value):
                paper.stdin.write(value + "\n")
                paper.stdin.flush()

            def raw(operation, **data):
                return mounted_request(args, work, env, a.server, {"type": operation, "data": data})

            actor = player()
            check_metrics(a, online=1)
            session = check_gui(a, b, actor, command, paper_text, raw)
            b.process.stdin.close()
            b.process.wait(timeout=10)
            assert b.process.returncode == 0
            print("PASS GUI diffs, full item comparisons, observer isolation, conflicts, and explicit cleanup", flush=True)

            text_tool(a, "gui_set", player=PLAYER, slots='[{"slot":1,"type":"stone"}]')
            before_cancel = a.tool("gui_diff", player=PLAYER)
            assert before_cancel["status"] == "changed", before_cancel
            command("mcclaude-smoke-gui-metrics stall")
            wait_for(lambda: "metrics-stall-start" in paper_text(), "server-thread stall")

            def relay_requests():
                return (work / "relay.log").read_text(encoding="utf-8").count("RPC request:")

            count = relay_requests()
            cancelled = a.send_tool("gui_read", player=PLAYER)
            wait_for(lambda: relay_requests() > count, "scheduled GUI read", timeout=1)
            a.send("notifications/cancelled", {"requestId": cancelled}, notification=True)
            calls = [a.send_tool("get_server_metrics") for _ in range(5)]
            errors = [reply["structuredContent"]["error"]["code"] for reply in a.collect(*calls).values()]
            assert sorted(errors) == ["metrics_busy"] + ["metrics_timeout"] * 4, errors
            wait_for(lambda: "metrics-stall-end" in paper_text(), "server-thread recovery")
            assert a.tool("gui_diff", player=PLAYER) == before_cancel

            stop(relay)
            relay = start_relay()
            a.server = wait_for(lambda: locate_server(env), "relay reconnection")
            assert a.tool("gui_diff", player=PLAYER, session_id=session)["status"] == "no_snapshot"
            text_tool(a, "gui_read", player=PLAYER)
            actor.send("quit")
            actor.process.wait(timeout=10)
            closed = wait_for(lambda: current if (current := a.tool("gui_diff", player=PLAYER))["status"]
                              == "session_closed" else None, "player disconnect cleanup")
            assert closed["end_reason"] == "player_disconnected", closed

            command("mcclaude-smoke-gui-metrics disable")
            wait_for(lambda: "Disabling SkriptSmokeHooks" in paper_text(), "fixture plugin disable")
            current = a.tool("get_server_metrics")
            assert current["plugins"]["total"] == original["plugins"]["total"]
            assert current["plugins"]["enabled"] + 1 == original["plugins"]["enabled"]
            print("PASS metrics units, world pages, disabled plugin, timeout recovery, and cancelled GUI read", flush=True)

            if args.legacy_plugin:
                stop(paper, "stop\n")
                wait_for(lambda: not locate_server(env), "legacy restart disconnect")
                shutil.copyfile(args.legacy_plugin, server / "plugins/McClaude.jar")
                paper = start_paper()
                a.server = wait_for(lambda: locate_server(env), "older plugin registration")
                actor = player()
                a.tool("get_server_metrics", error="metrics_capability_unavailable")
                a.tool("gui_diff", player=PLAYER, error="gui_diff_capability_unavailable")
                assert text_tool(a, "get_server_info")["players"] == 1
                assert text_tool(a, "gui_open", player=PLAYER, title="Legacy")["title"] == "Legacy"
                assert "session_id" not in text_tool(a, "gui_read", player=PLAYER)
                assert text_tool(a, "gui_set", player=PLAYER, slots='[{"slot":0,"type":"diamond"}]')["success"]
                assert text_tool(a, "gui_close", player=PLAYER)["final_layout"][0]["type"] == "diamond"
                actor.send("quit")
                print("PASS older plugin capability errors and legacy GUI/server info compatibility", flush=True)
        finally:
            stop(paper, "stop\n")
            for process in reversed(processes):
                stop(process)


if __name__ == "__main__":
    main()
