"""Exercise feature 4 with disposable loopback Paper, a real player, relay and MCP."""

import argparse
from contextlib import contextmanager
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
from queue import Empty, Queue
import secrets
import shutil
import subprocess
import tempfile
from threading import Event, Thread
import time
from urllib.error import HTTPError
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


def baseline(mcp, *, player=PLAYER):
    seen = text_tool(mcp, "gui_read", player=player)
    mcp.tool("gui_acknowledge", player=player, read_receipt=seen["read_receipt"])
    return seen


class HeldReply(ThreadingHTTPServer):
    def __init__(self, target):
        super().__init__(("127.0.0.1", 0), self.Handler)
        self.target = target
        self.gates = Queue()
        Thread(target=self.serve_forever, daemon=True).start()

    @contextmanager
    def hold_next(self):
        arrived, release = Event(), Event()
        self.gates.put((arrived, release))
        try:
            yield arrived
        finally:
            release.set()

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = self.rfile.read(int(self.headers["Content-Length"]))
            request = Request(self.server.target + self.path, data=body, headers={
                "Content-Type": self.headers["Content-Type"], "X-Token-Hash": self.headers["X-Token-Hash"],
            })
            try:
                reply = urlopen(request, timeout=32)
            except HTTPError as error:
                reply = error
            with reply:
                payload = reply.read()
                try:
                    arrived, release = self.server.gates.get_nowait()
                except Empty:
                    pass
                else:
                    arrived.set()
                    release.wait(timeout=15)
                    return
                self.send_response(reply.status)
                self.send_header("Content-Type", reply.headers["Content-Type"])
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                try:
                    self.wfile.write(payload)
                except (BrokenPipeError, ConnectionResetError):
                    pass

        def log_message(self, *_):
            pass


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


def check_gui(a, b, player, command, paper_log, raw, held, first_observer, relay_requests):
    revisions = {}

    def render(tool, mcp=a, **params):
        return text_tool(mcp, tool, player=PLAYER, **params)

    def read(mcp=a):
        seen = baseline(mcp)
        revisions[mcp] = seen["write_revision"]
        return seen

    def edit(slots, mcp=a):
        params = {"slots": json.dumps(slots)}
        if revisions.get(mcp):
            params["expected_revision"] = revisions[mcp]
        result = render("gui_set", mcp, **params)
        if not result["conflict"]:
            revisions[mcp] = result["write_revision"]
        return result

    def diff(mcp=a, **params):
        return mcp.tool("gui_diff", player=PLAYER, **params)

    assert diff()["status"] == "no_session"
    initial = [{"slot": 0, "type": "diamond"}, {"slot": 1, "type": "paper", "name_styled": "&aLabel"}]
    first = raw("gui_open", player=PLAYER, title="Feature 4 Smoke", rows=6, slots=initial)["result"]
    session = first["session_id"]
    assert diff()["status"] == "no_snapshot"
    legacy_read = raw("gui_read", player=PLAYER)["result"]
    assert legacy_read["session_id"] == session and "read_receipt" not in legacy_read
    missing_revision = raw("gui_set", player=PLAYER, slots=[{"slot": 0, "type": "stone"}])["result"]
    assert missing_revision["success"] is False
    assert missing_revision["error"]["code"] == "gui_revision_required", missing_revision
    assert missing_revision["error"]["client_upgrade_required"] is True
    assert missing_revision["error"]["required_field"] == "expected_revision"
    a.tool("gui_set", player=PLAYER, slots='[{"slot":0,"type":"stone"}]', error="gui_revision_required")

    # This process has no prior GUI calls. Paper offers its first read before the proxy drops the reply.
    with held.hold_next() as offered:
        lost = first_observer.send_tool("gui_read", player=PLAYER)
        assert offered.wait(timeout=10)
        first_observer.send("notifications/cancelled", {"requestId": lost}, notification=True)
        first_observer.tool("get_server_metrics")
        for index in range(3):
            rejected = first_observer.send("tools/call", {
                "name": "gui_read", "arguments": {"server": f"missing-first-{index}", "player": PLAYER},
            })
            assert first_observer.collect(rejected)[rejected]["isError"]
        previous = relay_requests()
        first_observer.process.stdin.close()
        first_observer.process.wait(timeout=10)
        assert first_observer.process.returncode == 0
        assert relay_requests() == previous + 1, "The first undelivered read did not get an EOF cleanup RPC"

    seen = render("gui_read")
    assert diff()["status"] == "no_snapshot" and seen["version"] == 0
    a.tool("gui_acknowledge", player=PLAYER, read_receipt=seen["read_receipt"])
    revisions[a] = seen["write_revision"]
    assert diff()["status"] == "unchanged"
    assert not edit([{"slot": 0, "type": "diamond", "amount": 2}, {"slot": 1, "type": "air"},
                     {"slot": 2, "type": "gold_ingot"}])["conflict"]
    beta = read(b)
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

    # Hold the reply after Paper and the relay have completed it, then cancel before MCP receives bytes.
    with held.hold_next() as offered:
        lost = a.send_tool("gui_read", player=PLAYER)
        assert offered.wait(timeout=10)
        a.send("notifications/cancelled", {"requestId": lost}, notification=True)
        assert diff()["baseline_version"] == 0
        assert edit([{"slot": 5, "type": "stone"}])["conflict"]

    read()
    assert diff()["status"] == "unchanged"
    player.send("move", 0, 4)
    moved = wait_for(lambda: result if (result := diff())["status"] == "changed" else None, "player move")
    assert moved["player_interaction_since_baseline"]
    assert moved["removed"][0]["slot"] == 0 and moved["added"][0]["slot"] == 4, moved
    assert moved["added"][0]["source"] == moved["removed"][0]["source"] == "player_interaction", moved
    read(b)
    assert edit([{"slot": 5, "type": "stone"}])["conflict"]

    read()
    player.send("close")
    assert diff()["status"] == "unchanged"
    command(f"op {PLAYER}")
    wait_for(lambda: f"Made {PLAYER} a server operator" in paper_log(), "smoke player permissions")
    player.send("chat", "/mcclaude gui")
    player.send("move", 4, 6)
    wait_for(lambda: diff()["status"] == "changed", "player move after reopening the window")
    read()
    command(f"mcclaude-smoke-gui-metrics same-tick {PLAYER}")
    wait_for(lambda: "gui-same-tick-complete" in paper_log(), "same-tick click and drag")
    simultaneous = diff()
    assert simultaneous["removed"][0]["slot"] == 6 and simultaneous["removed"][0]["source"] == "player_interaction"
    assert {row["slot"]: row["source"] for row in simultaneous["added"]} == {
        14: "unknown", 15: "player_interaction", 16: "player_interaction", 17: "unknown",
    }, simultaneous

    def book(page):
        return {"slot": 9, "type": "written_book", "book_title": "Fixture", "book_author": "Smoke",
                "book_pages": [page]}

    def box(item):
        return {"slot": 10, "type": "shulker_box", "container_items": [{"slot": 0, "type": item}]}

    read()
    assert not edit([book("page A"), box("diamond"),
                     {"slot": 11, "type": "paper", "custom_data": {"an": "one", "c0": "two"}}])["conflict"]
    read()
    command(f"mcclaude-smoke-gui-metrics reordered {PLAYER}")
    wait_for(lambda: "gui-reordered-metadata" in paper_log(), "reordered item data")
    assert diff()["status"] == "unchanged"
    assert not edit([book("page B"), box("emerald")])["conflict"]
    modified = diff()
    assert [row["slot"] for row in modified["changed"]] == [9, 10], modified
    assert modified["changed"][0]["after"]["book_pages"] == ["page B"]
    assert modified["changed"][1]["after"]["container_items"][0]["type"] == "emerald"

    read()
    large = {"slot": 5, "type": "paper", "lore": ["X" * 500, "Y" * 500]}
    assert not edit([large])["conflict"]
    bounded = diff()
    assert bounded["added"][0]["after"]["details_truncated"]
    assert len(json.dumps(bounded).encode()) < 128 * 1024
    a.tool("gui_set", player=PLAYER, error="gui_invalid_request", expected_revision=revisions[a],
           slots=json.dumps([{"slot": 5, "type": "paper", "name": "X" * 66_000}]))
    nested = {"slot": 0, "type": "paper"}
    for _ in range(4):
        nested = {"slot": 0, "type": "shulker_box", "container_items": [nested]}
    a.tool("gui_set", player=PLAYER, error="gui_invalid_request", expected_revision=revisions[a],
           slots=json.dumps([nested]))

    width_cases = [
        {"slot": 21, "type": "paper", "amount": 1, "name": "x" * 485},
        {"slot": 22, "type": "paper", "amount": 1, "name": "日" * 161 + "xy"},
    ]
    assert not edit(width_cases)["conflict"]
    layout = {item["slot"]: item for item in read()["slots"]}
    assert all(layout[slot]["details_truncated"] for slot in (21, 22))
    assert not edit([{**item, "amount": 10} for item in width_cases])["conflict"]
    digits = diff()
    assert [row["slot"] for row in digits["changed"]] == [21, 22]
    for row in digits["changed"]:
        assert len(json.dumps(row["before"], ensure_ascii=False, separators=(",", ":")).encode()) == 1024
        assert row["after"]["amount"] == 10 and row["after"]["details_truncated"], row
        assert len(json.dumps(row["after"], ensure_ascii=False, separators=(",", ":")).encode()) <= 1024

    raw_id = str(uuid4())
    raw_read = raw("gui_read", player=PLAYER, client_id=raw_id)["result"]
    assert raw("gui_diff", player=PLAYER, client_id=raw_id)["result"]["status"] == "no_snapshot"
    assert raw("gui_acknowledge", player=PLAYER, client_id=raw_id,
               read_receipt=raw_read["read_receipt"])["result"]["success"]
    assert raw("gui_diff", player=PLAYER, client_id=raw_id)["result"]["status"] == "unchanged"
    assert raw("gui_read", player=PLAYER)["result"]["session_id"] == session
    assert raw("gui_observer_close", client_id=raw_id)["result"]["success"]
    assert raw("gui_diff", player=PLAYER, client_id=raw_id)["result"]["error"]["code"] == "gui_observer_closed"
    assert raw("gui_diff", player=PLAYER)["result"]["error"]["code"] == "gui_invalid_request"
    assert raw("get_server_metrics", world_limit=65)["result"]["error"]["code"] == "metrics_invalid_request"

    read()
    command(f"mcclaude-smoke-gui-metrics meta {PLAYER} 2")
    wait_for(lambda: "gui-meta-changed" in paper_log(), "unknown item data")
    command(f"mcclaude-smoke-gui-metrics remember {PLAYER}")
    wait_for(lambda: "gui-hidden-remembered" in paper_log(), "design fixture reference")
    player.send("close")
    command("mcclaude-smoke-gui-metrics oversized")
    wait_for(lambda: "gui-hidden-oversized" in paper_log(), "external oversized items")
    partial = diff()
    assert partial["status"] == "comparison_unavailable" and not partial["comparison_complete"], partial
    assert [row["slot"] for row in partial["unavailable_slots"]] == [2, 19, 20], partial
    assert all("source" not in row for row in partial["unavailable_slots"])
    a.tool("gui_set", player=PLAYER, error="gui_comparison_unavailable", expected_revision=revisions[a],
           slots='[{"slot":5,"type":"stone"}]')
    partial_read = read()
    assert partial_read["write_revision"] is None and not partial_read["comparison_complete"], partial_read
    assert diff()["status"] == "comparison_unavailable"
    assert "Failed to encode packet" not in paper_log()

    assert raw("gui_close", player=PLAYER)["result"]["session_id"] == session
    closed = diff()
    assert closed["status"] == "session_closed" and closed["end_reason"] == "gui_closed", closed
    next_design = render("gui_open", title="Second design")
    reopened = next_design["session_id"]
    revisions[a] = next_design["write_revision"]
    assert reopened != session and diff()["status"] == "session_reset"
    assert diff(b, session_id=session)["status"] == "session_reset"
    assert diff(session_id=reopened)["status"] == "no_snapshot"
    assert not edit([{"slot": 0, "type": "apple"}])["conflict"]
    assert diff()["status"] == "session_reset"
    read()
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
        def start(command, output, *, stdin=None, stdout=None, cwd=work, options=env):
            process = subprocess.Popen(command, cwd=cwd, env=options, stdin=stdin, stdout=stdout or output,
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

        def mcp(url=None):
            options = {**env, "MCCLAUDE_URL": url} if url else env
            return Mcp(start([args.node, str(args.mcp_entry.resolve())], mcp_log,
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE, options=options))

        def player():
            return Player(start([args.node, str(ROOT / "tests/gui_smoke_player.mjs"), str(args.mineflayer.resolve()),
                                 str(game_port), args.minecraft_version, PLAYER], player_log,
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE))

        def paper_text():
            return paper_path.read_text(encoding="utf-8", errors="replace")

        def relay_requests():
            return (work / "relay.log").read_text(encoding="utf-8", errors="replace").count("RPC request:")

        relay = start_relay()
        paper = start_paper()
        held = HeldReply(env["MCCLAUDE_URL"])
        try:
            proxy_url = f"http://127.0.0.1:{held.server_port}"
            a, b, first_observer = mcp(proxy_url), mcp(), mcp(proxy_url)
            a.server = b.server = first_observer.server = wait_for(lambda: locate_server(env), "relay registration")
            wait_for(lambda: 'Done (' in paper_text(), "Paper startup")
            public = {tool["name"]: tool for tool in a.call("tools/list")["tools"]}
            assert all(public[tool]["outputSchema"] for tool in ("get_server_metrics", "gui_diff", "gui_acknowledge"))
            original = check_metrics(a)

            def command(value):
                paper.stdin.write(value + "\n")
                paper.stdin.flush()

            def raw(operation, **data):
                return mounted_request(args, work, env, a.server, {"type": operation, "data": data})

            actor = player()
            check_metrics(a, online=1)
            session = check_gui(a, b, actor, command, paper_text, raw, held, first_observer, relay_requests)
            print("PASS GUI receipts, legacy cutover, same-tick provenance, projection caps and first-read EOF", flush=True)

            page = b.tool("get_server_metrics", world_limit=2)["worlds"]
            assert page["total"] == 3 and page["next_offset"] == 2, page
            command("mcclaude-smoke-gui-metrics unload world_nether")
            wait_for(lambda: "metrics-world-unloaded=true" in paper_text(), "nether unload")
            continued = b.tool("get_server_metrics", world_offset=page["next_offset"])["worlds"]
            assert continued["total"] == 2 and continued["returned"] == 0 and continued["next_offset"] is None

            command("mcclaude-smoke-gui-metrics stall")
            wait_for(lambda: "metrics-stall-start" in paper_text(), "server-thread stall")
            calls = [b.send_tool("get_server_metrics") for _ in range(5)]
            errors = [reply["structuredContent"]["error"]["code"] for reply in b.collect(*calls).values()]
            assert sorted(errors) == ["metrics_busy"] + ["metrics_timeout"] * 4, errors
            wait_for(lambda: "metrics-stall-end" in paper_text(), "server-thread recovery")

            command("mcclaude-smoke-gui-metrics short-stall")
            wait_for(lambda: "metrics-short-stall-start" in paper_text(), "short server-thread stall")
            abandoned = [b.send_tool("get_server_metrics") for _ in range(4)]
            time.sleep(0.25)
            b.tool("get_server_metrics", error="metrics_busy")
            for request in abandoned:
                b.send("notifications/cancelled", {"requestId": request}, notification=True)
            time.sleep(0.25)
            replacements = [b.send_tool("get_server_metrics") for _ in range(4)]
            assert all(reply["structuredContent"]["success"] for reply in b.collect(*replacements).values())

            for index in range(130):
                request = b.send("tools/call", {
                    "name": "gui_read", "arguments": {"server": f"missing-{index}", "player": PLAYER},
                })
                assert b.collect(request)[request]["isError"]
            previous = relay_requests()
            b.process.stdin.close()
            b.process.wait(timeout=10)
            assert b.process.returncode == 0
            assert relay_requests() == previous + 1

            stop(relay)
            relay = start_relay()
            a.server = wait_for(lambda: locate_server(env), "relay reconnection")
            assert a.tool("gui_diff", player=PLAYER, session_id=session)["status"] == "no_snapshot"
            baseline(a)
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
            print("PASS metrics units, world unload, disabled plugin, timeout and reuse of all four cancelled slots", flush=True)

            if args.legacy_plugin:
                stop(paper, "stop\n")
                wait_for(lambda: not locate_server(env), "legacy restart disconnect")
                shutil.copyfile(args.legacy_plugin, server / "plugins/McClaude.jar")
                paper = start_paper()
                a.server = wait_for(lambda: locate_server(env), "older plugin registration")
                actor = player()
                a.tool("get_server_metrics", error="metrics_capability_unavailable")
                a.tool("gui_diff", player=PLAYER, error="gui_diff_capability_unavailable")
                a.tool("gui_acknowledge", player=PLAYER, read_receipt=str(uuid4()),
                       error="gui_acknowledge_capability_unavailable")
                assert text_tool(a, "get_server_info")["players"] == 1
                assert text_tool(a, "gui_open", player=PLAYER, title="Legacy")["title"] == "Legacy"
                assert "session_id" not in text_tool(a, "gui_read", player=PLAYER)
                a.tool("gui_set", player=PLAYER, slots='[{"slot":0,"type":"stone"}]',
                       expected_revision=str(uuid4()), error="gui_set_capability_unavailable")
                assert text_tool(a, "gui_set", player=PLAYER, slots='[{"slot":0,"type":"diamond"}]')["success"]
                assert text_tool(a, "gui_close", player=PLAYER)["final_layout"][0]["type"] == "diamond"
                actor.send("quit")
                print("PASS older plugin capability errors and legacy GUI/server info compatibility", flush=True)
        finally:
            held.shutdown()
            held.server_close()
            stop(paper, "stop\n")
            for process in reversed(processes):
                stop(process)


if __name__ == "__main__":
    main()
