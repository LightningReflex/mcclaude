"""Run the encrypted feature-1 smoke test against disposable Paper and Skript 2.17.2."""

import argparse
import json
import os
from pathlib import Path
from queue import Queue
import re
import secrets
import shutil
import socket
import subprocess
import tempfile
from threading import Thread
import time
from uuid import UUID
from zipfile import ZipFile

from process_test_support import WINDOWLESS


ROOT = Path(__file__).resolve().parents[1]
ALIAS = Path("plugins/Skript/scripts")
SCRIPT = 'on join:\n    send "smoke fixture"\n'
TOOLS = {"get_server_capabilities", "list_skripts", "enable_skript", "disable_skript", "reload_skript"}


def write(path, content=""):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def directory_link(link, target):
    if os.name == "nt":
        subprocess.run(["cmd.exe", "/d", "/c", "mklink", "/J", str(link), str(target)], check=True, **WINDOWLESS)
    else:
        link.symlink_to(target, target_is_directory=True)


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_for(predicate, description, timeout=100):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if value := predicate():
            return value
        time.sleep(0.1)
    raise AssertionError(f"Timed out waiting for {description}")


class Mcp:
    def __init__(self, process):
        self.process = process
        self.responses = Queue()
        self.request_id = 0
        self.server = None
        Thread(target=self._receive, daemon=True).start()
        self.call("initialize", {
            "protocolVersion": "2025-11-25",
            "capabilities": {},
            "clientInfo": {"name": "skript-runtime-smoke", "version": "1"},
        })
        self.send("notifications/initialized", notification=True)

    def _receive(self):
        for line in self.process.stdout:
            self.responses.put(json.loads(line))
        self.responses.put({"error": "MCP process closed"})

    def send(self, method, params=None, *, notification=False):
        message = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            message["params"] = params
        if not notification:
            self.request_id += 1
            message["id"] = self.request_id
        self.process.stdin.write(json.dumps(message) + "\n")
        self.process.stdin.flush()
        return message.get("id")

    def collect(self, *requests):
        responses = {}
        for _ in requests:
            message = self.responses.get(timeout=35)
            assert "error" not in message, message
            responses[message["id"]] = message["result"]
        assert responses.keys() == set(requests), responses
        return responses

    def call(self, method, params=None):
        request = self.send(method, params)
        return self.collect(request)[request]

    def send_tool(self, name, /, **kwargs):
        return self.send("tools/call", {"name": name, "arguments": {"server": self.server, **kwargs}})

    def tool(self, name, /, *, error=None, **kwargs):
        request = self.send_tool(name, **kwargs)
        result = self.collect(request)[request]
        assert bool(result.get("isError")) == (error is not None), result
        structured = result["structuredContent"]
        if error is not None:
            assert structured["error"]["code"] == error, structured
        return structured


def mounted_request(args, work, env, server_id, request):
    probe = work / "mount-probe.mjs"
    if not probe.exists():
        crypto = (ROOT / "mcp-server/dist/crypto.js").as_uri()
        write(probe, f'''
import {{ createHash }} from "node:crypto";
import {{ decryptRaw, encryptRaw }} from {json.dumps(crypto)};
const [server, request] = process.argv.slice(2);
const token = process.env.MCCLAUDE_TOKEN;
const res = await fetch(process.env.MCCLAUDE_URL + "/api/servers/" + server + "/rpc", {{
  method: "POST",
  headers: {{ "Content-Type": "application/octet-stream", "X-Token-Hash": createHash("sha256").update(token).digest("hex") }},
  body: encryptRaw(token, Buffer.from(request)),
}});
const data = res.ok ? JSON.parse(decryptRaw(token, Buffer.from(await res.arrayBuffer())).toString()) : await res.json();
console.log(JSON.stringify(data));
''')
    return json.loads(subprocess.check_output(
        [args.node, str(probe), server_id, json.dumps(request)], env=env, text=True, timeout=35, **WINDOWLESS,
    ))


def check_internal_mount(mcp, scripts, server, mount):
    prefix = ALIAS.as_posix()
    outside = server / "link-target"
    write(outside / "linked.sk", SCRIPT)
    if os.name == "nt":
        directory_link(outside / "broken", server / "missing")
    else:
        (outside / "broken").symlink_to("linked.sk/missing")
    source = scripts / "directory"
    source.mkdir()
    directory_link(source / "link", outside)
    listed = mount("file_list", path=f"{prefix}/directory")
    assert {entry["name"] for entry in listed["result"]["entries"]} == {"link"}, listed
    result = mount("file_rename", **{"from": f"{prefix}/directory", "to": f"{prefix}/new/moved"})
    assert result.get("result", {}).get("success"), result
    read = mount("file_read", path=f"{prefix}/new/moved/link/linked.sk")
    assert read["result"]["size"] == (outside / "linked.sk").stat().st_size, read
    assert "new/moved/link/linked.sk" not in {row["path"] for row in mcp.tool("list_skripts")["scripts"]}

    cycle = scripts / "cycle"
    parent = scripts / "parent"
    cycle.mkdir()
    parent.mkdir()
    directory_link(cycle / "through", outside)
    directory_link(outside / "back", parent)
    result = mount("file_rename", **{"from": f"{prefix}/cycle", "to": f"{prefix}/parent/moved"})
    assert result.get("error"), result
    assert cycle.is_dir() and not (parent / "moved").exists()

    if os.name == "nt":
        (outside / "back").rmdir()
        directory_link(outside / "back", parent / "moved")
        result = mount("file_rename", **{"from": f"{prefix}/cycle", "to": f"{prefix}/parent/moved"})
        assert result.get("error"), result
        assert cycle.is_dir() and not (parent / "moved").exists()

    if os.name != "nt":
        (server / "plain").mkdir()
        stationary = server / "stationary"
        stationary.mkdir()
        (stationary / "back").symlink_to("moved/..", target_is_directory=True)
        result = mount("file_rename", **{"from": "plain", "to": "stationary/moved"})
        assert result.get("error"), result
        assert (server / "plain").is_dir() and not (stationary / "moved").exists()

        tree = server / "old/staging/tree"
        write(tree / "target.txt", "linked mount fixture")
        (tree / "relative.txt").symlink_to("../../staging/tree/target.txt")
        result = mount("file_rename", **{"from": "old/staging/tree", "to": "new/staging/tree"})
        assert result.get("result", {}).get("success"), result
        assert (server / "new/staging/tree/relative.txt").read_text() == "linked mount fixture"


def check_console(mcp, fixture, mount, online, args, work, env):
    schemas = {row["name"]: row["inputSchema"] for row in mcp.call("tools/list")["tools"]}
    fields = {"server", "cursor", "stream_id", "limit", "contains", "level"}
    assert set(schemas["tail_console"]["properties"]) == fields
    assert set(schemas["wait_for_console"]["properties"]) == fields | {"timeout_ms"}
    assert schemas["wait_for_console"]["required"] == ["server"]
    initial = mcp.tool("tail_console")
    stream_id = initial["stream_id"]
    newest = initial["newest_sequence"]
    assert UUID(stream_id) and newest > 0

    marker = secrets.token_hex(8)
    waits = [mcp.send_tool("wait_for_console", cursor=newest, stream_id=stream_id,
                           contains=marker, level=level) for level in ("INFO", "WARN")]
    command = mcp.send_tool("send_command", command=f"mcclaude-smoke-console 1 {marker}")
    replies = mcp.collect(*waits, command)
    result = replies[command]["structuredContent"]
    assert result["success"] and UUID(result["request_id"]), result
    window = result["console_range"]
    assert window["stream_id"] == stream_id and window["gap"] is None, window
    for request, level in zip(waits, ("INFO", "WARN")):
        page = replies[request]["structuredContent"]
        row, = page["entries"]
        assert page["status"] == "ready" and row["level"] == level and marker in row["message"], page
        assert window["start_cursor"] < row["sequence"] <= window["end_cursor"], (row, window)
        assert row["timestamp_ms"] > 0 and row["logger"] and row["kind"] == "message", row
    assert any("independent" in line for line in result["output"]), result
    offline = mcp.tool("send_command_as", player="OfflineFixture", command="version")
    assert offline["success"] and offline["player"] == "OfflineFixture" and UUID(offline["request_id"])
    assert "not online" in offline["output"][0] and offline["console_range"]["stream_id"] == stream_id

    burst = "burst-" + marker
    command = mcp.tool("send_command", command=f"mcclaude-smoke-console 520 {burst}")
    window = command["console_range"]
    assert window["gap"]["missed"] >= 20 and window["end_cursor"] >= window["start_cursor"] + 520, window
    assert any(f"{burst} 519" in line for line in command["output"]), command
    page = mcp.tool("tail_console", cursor=window["start_cursor"], stream_id=stream_id, limit=3, contains=burst)
    assert page["gap"] == {"from_sequence": window["start_cursor"] + 1,
                           "to_sequence": page["oldest_sequence"] - 1,
                           "missed": page["oldest_sequence"] - window["start_cursor"] - 1}, page
    seen = [entry["sequence"] for entry in page["entries"]]
    assert seen == sorted(set(seen)) and len(seen) == 3 and page["has_more"], page
    resumed = mcp.tool("tail_console", cursor=page["next_cursor"], stream_id=stream_id, limit=3, contains=burst)
    assert resumed["entries"][0]["sequence"] > seen[-1] and resumed["gap"] is None, resumed
    legacy = mount("console_read", lines=25, filter=burst.upper())["result"]
    assert set(legacy) == {"lines", "total"} and legacy["total"] == 500, legacy
    assert any(f"{burst} 519" in line for line in legacy["lines"]), legacy
    legacy_mcp = mcp.call("tools/call", {"name": "read_console", "arguments": {
        "server": mcp.server, "lines": 25, "filter": burst}})
    assert json.loads(legacy_mcp["content"][0]["text"])["total"] == 500

    large = "large-" + marker
    before_large = mcp.tool("tail_console")["newest_sequence"]
    quiet = mcp.send_tool("wait_for_console", cursor=before_large, contains="capture-independent-" + marker, timeout_ms=1500)
    massive = mcp.send_tool("send_command", command=f"mcclaude-smoke-console 500 {large} long")
    responses = mcp.collect(quiet, massive)
    assert responses[quiet]["structuredContent"]["status"] == "timeout", responses[quiet]
    captured = responses[massive]["structuredContent"]
    assert captured["response_truncated"] and any(f"{large} 499" in line for line in captured["output"])
    large_range = captured["console_range"]
    large_page = mcp.tool("tail_console", cursor=large_range["start_cursor"], limit=100, contains=large)
    assert large_page["response_truncated"] and large_page["has_more"]
    assert large_page["next_cursor"] == large_page["entries"][-1]["sequence"]
    if large_page["gap"]:
        assert large_page["gap"]["missed"] == large_page["oldest_sequence"] - large_range["start_cursor"] - 1
    next_page = mcp.tool("tail_console", cursor=large_page["next_cursor"], limit=1, contains=large)
    last_message = large_page["entries"][-1]["message"].rstrip("\u2028")
    next_index = int(last_message.rsplit(" ", 1)[1]) + 1
    assert next_page["entries"][0]["message"].rstrip("\u2028").endswith(f"{large} {next_index}")
    recent = mount("console_read", lines=500, filter=large)["result"]
    assert set(recent) == {"lines", "total"} and "omitted" in recent["lines"][0] and recent["total"] == 500
    assert any(f"{large} 499" in line for line in recent["lines"])

    before_wait = mcp.tool("tail_console")["newest_sequence"]
    timeout = mcp.tool("wait_for_console", cursor=before_wait, stream_id=stream_id,
                       contains="absent-" + marker, timeout_ms=40)
    assert timeout["status"] == "timeout" and not timeout["entries"], timeout
    bad = mount("console_wait", cursor=before_wait, contains=[])
    assert bad["result"]["error"]["code"] == "console_invalid_options", bad
    for data in ([], None):
        bad = mounted_request(args, work, env, mcp.server, {"type": "console_tail", "data": data})
        assert bad["result"]["error"]["code"] == "console_invalid_options", bad
    invalid = mcp.call("tools/call", {"name": "wait_for_console", "arguments": {
        "server": mcp.server, "regex": "unsupported"}})
    assert invalid["isError"], invalid
    mcp.tool("tail_console", error="console_cursor_unavailable", stream_id=str(UUID(int=0)))

    if args.relay_entry.resolve() != (ROOT / "intermediate-server/dist/index.js").resolve():
        return

    def fill_wait_slots():
        cursor = mcp.tool("tail_console")["newest_sequence"]
        pending = {mcp.send_tool("wait_for_console", cursor=cursor, stream_id=stream_id,
                                 contains="absent-" + marker, timeout_ms=20_000) for _ in range(5)}
        busy = mcp.responses.get(timeout=5)
        assert busy["id"] in pending and busy["result"]["structuredContent"]["error"]["code"] == "console_wait_limit", busy
        pending.remove(busy["id"])
        return cursor, pending

    cursor, pending = fill_wait_slots()
    mcp.send("notifications/cancelled", {"requestId": pending.pop(), "reason": "disposable cancellation test"},
             notification=True)

    def slot_freed():
        request = mcp.send_tool("wait_for_console", cursor=cursor, stream_id=stream_id,
                                contains="absent-" + marker, timeout_ms=50)
        reply = mcp.collect(request)[request]["structuredContent"]
        return reply.get("status") == "timeout"

    wait_for(slot_freed, "cancelled HTTP wait to free its plugin slot", timeout=5)
    write(fixture / "reconnect")
    wait_for(lambda: (fixture / "reconnected").exists(), "configuration reload", timeout=15)
    assert all(value["isError"] for value in mcp.collect(*pending).values())
    wait_for(online, "relay connection after configuration reload", timeout=15)
    after = mcp.tool("tail_console", cursor=cursor, stream_id=stream_id)
    assert after["stream_id"] == stream_id and after["newest_sequence"] >= cursor, after

    cursor = mcp.tool("tail_console")["newest_sequence"]
    subprocess.run([args.node, str(ROOT / "tests/smoke_console_eof.mjs"), mcp.server, stream_id, str(cursor),
                    str(args.mcp_entry.resolve())], env=env, check=True, timeout=110, **WINDOWLESS)

    cursor, pending = fill_wait_slots()
    args.stop_relay()
    assert all(value["isError"] for value in mcp.collect(*pending).values())
    args.restart_relay()
    wait_for(online, "plugin reconnect after forced relay outage", timeout=20)
    recovered = mcp.tool("tail_console", cursor=cursor, stream_id=stream_id)
    assert recovered["stream_id"] == stream_id and recovered["newest_sequence"] >= cursor

    cursor, pending = fill_wait_slots()
    args.stop_paper()
    assert all(value["isError"] for value in mcp.collect(*pending).values())
    args.restart_paper()
    wait_for(online, "replacement Paper plugin instance", timeout=100)
    changed = mcp.tool("tail_console", error="console_cursor_unavailable", cursor=cursor, stream_id=stream_id)
    assert changed["stream_id"] != stream_id
    stream_id = changed["stream_id"]
    assert mcp.tool("tail_console", stream_id=stream_id)["stream_id"] == stream_id

    # Paper can close the disabled instance's classloader archive. Refuse to connect with it.
    cursor, pending = fill_wait_slots()
    paper_log = work / "paper.log"
    terminal = "McClaude is offline after a same-instance re-enable. Restart the server to reconnect."
    log = lambda: paper_log.read_text(encoding="utf-8", errors="replace")
    connection_attempts = log().count("Connecting to WebSocket:")
    write(fixture / "reenable")
    wait_for(lambda: (fixture / "reenabled").exists(), "same-instance re-enable", timeout=15)
    assert all(value["isError"] for value in mcp.collect(*pending).values())
    wait_for(lambda: terminal in log(), "terminal restart-required state", timeout=10)
    assert online() is None

    args.stop_relay()
    args.restart_relay()

    def relay_listening():
        try:
            with socket.create_connection(("127.0.0.1", int(env["PORT"])), timeout=0.5):
                return True
        except OSError:
            return False

    wait_for(relay_listening, "relay listener after terminal re-enable", timeout=20)
    (fixture / "reconnected").unlink(missing_ok=True)
    write(fixture / "reconnect")
    wait_for(lambda: (fixture / "reconnected").exists(), "reload attempt in terminal state", timeout=15)
    wait_for(lambda: log().count(terminal) >= 2, "terminal reload reply", timeout=10)
    time.sleep(3)  # The fixture reconnect interval is one second.
    assert online() is None
    assert log().count("Connecting to WebSocket:") == connection_attempts
    assert "zip file closed" not in log()


def assert_disable_clean(work):
    log = (work / "paper.log").read_text(encoding="utf-8", errors="replace")
    trace = (work / "jvm-exceptions.log").read_text(encoding="utf-8", errors="replace")
    assert "same-instance re-enable. Restart the server" in log
    problems = ("zip file closed", "The plugin classloader for McClaude has thrown a zip file error",
                "could not confirm relay dispatcher shutdown", "could not confirm Skript callback quiescence")
    matches = [line for line in (log + trace).splitlines() if any(problem in line for problem in problems)]
    assert not matches, matches[:12]
    assert "NoClassDefFoundError" not in log


def check_disable_upgrade(fixture, work):
    wait_for(lambda: (work / "upgrade-held").exists(), "held WebSocket upgrade", timeout=45)
    wait_for(lambda: (fixture / "startup-entered").exists(), "async startup barrier", timeout=45)
    assert not (work / "upgrade-cancelled").exists()
    write(fixture / "reenable")
    wait_for(lambda: (fixture / "reenabled").exists(), "disable during held HTTP upgrade", timeout=10)
    wait_for(lambda: (work / "upgrade-cancelled").exists(), "client to cancel the held upgrade", timeout=5)
    write(fixture / "startup-release")
    wait_for(lambda: (fixture / "final-entered").exists(), "native startup to proceed independently", timeout=15)
    write(fixture / "final-release")
    wait_for(lambda: "Finished loading." in (work / "paper.log").read_text(encoding="utf-8", errors="replace"),
             "Skript startup to finish", timeout=15)
    assert_disable_clean(work)


def check_disable_first_load(mcp, fixture, scripts, work, online):
    write(scripts / "first-disable.sk", "mcclaude smoke reload barrier\n")
    request = mcp.send_tool("reload_skript", path="first-disable.sk")
    wait_for(lambda: (fixture / "reload-entered").exists(), "first native reload to enter the barrier", timeout=10)
    write(fixture / "reenable")
    wait_for(lambda: (fixture / "reenabled").exists(), "disable during cold native reload", timeout=10)
    failed = mcp.collect(request)[request]
    assert failed["isError"] and "operation may have run" in failed["content"][0]["text"].lower(), failed
    assert online() is None
    write(fixture / "reload-release")
    wait_for(lambda: (fixture / "cold-load-registered").exists(), "Skript to register the script independently", timeout=15)
    time.sleep(2)  # Keep Paper alive while the native future drains its completion stack.
    assert_disable_clean(work)


def check(mcp, fixture, scripts, args, work, env):
    def online():
        result = mcp.call("tools/call", {"name": "list_servers", "arguments": {}})
        if result.get("isError"):
            return None
        servers = json.loads(result["content"][0]["text"])["servers"]
        return next((server["id"] for server in servers if server["online"]), None)

    wait_for(lambda: (fixture / "startup-entered").exists(), "async startup to reach the barrier")
    if args.startup_case == "late":
        write(fixture / "attach")
        wait_for(lambda: (fixture / "attached").exists(), "late McClaude enable", timeout=15)
    mcp.server = wait_for(online, "encrypted relay connection", timeout=10)
    schemas = {tool["name"]: set(tool["inputSchema"].get("required", [])) for tool in mcp.call("tools/list")["tools"]}
    assert TOOLS <= schemas.keys(), schemas
    assert all(schemas[name] == ({"server", "path"} if name.split("_")[0] in {"enable", "disable", "reload"}
                                 else {"server"}) for name in TOOLS), schemas

    def capabilities():
        return mcp.tool("get_server_capabilities")["skript"]

    startup_error = "skript_startup_unobserved" if args.startup_case == "late" else "skript_startup_unknown"
    assert capabilities()["unavailable_reason"] == startup_error
    blocked_startup = mcp.tool("reload_skript", path="startup.sk", error=startup_error)
    if args.startup_case != "late":
        assert blocked_startup["retryable"]
    write(fixture / "startup-release")
    wait_for(lambda: (fixture / "final-entered").exists(), "last script's own load hook", timeout=10)
    assert capabilities()["unavailable_reason"] == startup_error
    mcp.tool("reload_skript", path="startup.sk", error=startup_error)
    if args.startup_case == "late":
        write(fixture / "restore-async")
        wait_for(lambda: (fixture / "async-restored").exists(), "async loader settings restored", timeout=10)
        assert capabilities()["unavailable_reason"] == startup_error
    write(fixture / "final-release")
    if args.startup_case == "failed":
        wait_for(lambda: (fixture / "startup-failed").exists(), "startup fixture to throw", timeout=10)
    if args.startup_case != "normal":
        assert capabilities()["unavailable_reason"] == startup_error
        mcp.tool("reload_skript", path="startup.sk", error=startup_error)
        return
    ready = wait_for(lambda: (caps if (caps := capabilities())["unavailable_reason"] != startup_error else None),
                     "Skript startup completion", timeout=10)
    if args.disable_case == "first-load":
        check_disable_first_load(mcp, fixture, scripts, work, online)
        return
    def mount(operation, **data):
        return mounted_request(args, work, env, mcp.server, {"type": operation, "data": data})

    if args.console_only:
        check_console(mcp, fixture, mount, online, args, work, env)
        return

    if args.case == "internal":
        assert ready["unavailable_reason"] is None, ready
        check_internal_mount(mcp, scripts, work / "server", mount)
        return

    parent_list = mount("file_list", path=ALIAS.parent.as_posix())
    mount_list = mount("file_list", path=ALIAS.as_posix())
    if args.case != "authorized":
        assert ready["unavailable_reason"] == "skript_access_denied", ready
        mcp.tool("list_skripts", error="skript_access_denied")
        mcp.tool("reload_skript", path="startup.sk", error="skript_access_denied")
        assert mount_list.get("error"), mount_list
        if args.case == "excluded":
            assert parent_list.get("error"), parent_list
        else:
            names = {entry["name"] for entry in parent_list["result"]["entries"]}
            assert {ALIAS.name, scripts.name}.isdisjoint(names), parent_list
        return

    parent_entries = {entry["name"]: entry for entry in parent_list["result"]["entries"]}
    assert ALIAS.name in parent_entries and scripts.name not in parent_entries, parent_list
    alias_entry = parent_entries[ALIAS.name]
    assert alias_entry["type"] == "directory", alias_entry
    assert alias_entry["modified"] == scripts.stat().st_mtime_ns // 1_000_000, alias_entry
    assert mount("file_list", path=(ALIAS.parent / scripts.name).as_posix()).get("error")
    assert not mount_list.get("error"), mount_list
    assert "startup.sk" in {entry["name"] for entry in mount_list["result"]["entries"]}
    denied = mounted_request(args, work, env, mcp.server,
                            {"type": "file_read", "data": {"path": f"{ALIAS.as_posix()}/blocked.sk"}})
    assert denied.get("error"), denied
    written = mounted_request(args, work, env, mcp.server, {"type": "file_write", "data": {
        "path": f"{ALIAS.as_posix()}/mount-fixture.txt", "content": "disposable test fixture",
    }})
    assert written["result"]["success"] and (scripts / "mount-fixture.txt").is_file(), written
    write(scripts / "directory" / "good.txt", "a disposable fixture")
    write(scripts / "directory" / "blocked.sk", "# this fixture must survive")
    config = work / "server" / "plugins/McClaude/config.yml"
    original_config = config.read_bytes()
    ordinary = "plugins/McClaude/notes.txt"
    assert mount("file_write", path=ordinary, content="ordinary plugin file")["result"]["success"]
    listing = mount("file_list", path="plugins/McClaude")
    assert {entry["name"] for entry in listing["result"]["entries"]} == {"notes.txt"}, listing
    assert mount("file_read", path=ordinary)["result"]["size"] == len("ordinary plugin file")
    secret = "plugins/McClaude/config.yml"
    assert mount("file_read", path=secret).get("error")
    assert mount("file_write", path=secret, content="must be denied").get("error")
    assert mount("file_delete", path=secret).get("error")
    assert mount("file_rename", **{"from": secret, "to": "exposed.yml"}).get("error")
    assert mount("file_rename", **{"from": ordinary, "to": secret}).get("error")
    assert mount("file_delete", path="plugins/McClaude").get("error")
    assert mount("file_rename", **{"from": "plugins/McClaude", "to": "plugins/Moved"}).get("error")
    assert mount("file_rename", **{"from": ordinary, "to": "plugins/McClaude/moved.txt"})["result"]["success"]
    assert mount("file_delete", path="plugins/McClaude/moved.txt")["result"]["success"]
    assert config.read_bytes() == original_config

    mount_dir = f"{ALIAS.as_posix()}/directory"
    listed = mount("file_list", path=mount_dir)
    assert {entry["name"] for entry in listed["result"]["entries"]} == {"good.txt"}, listed
    assert mount("file_delete", path=mount_dir).get("error")
    assert mount("file_rename", **{"from": mount_dir, "to": f"{ALIAS.as_posix()}/moved"}).get("error")
    assert (scripts / "directory" / "good.txt").is_file()
    assert (scripts / "directory" / "blocked.sk").is_file()
    assert mount("file_delete", path="plugins/Skript").get("error")
    assert mount("file_rename", **{"from": "plugins", "to": "moved-plugins"}).get("error")
    assert (work / "server" / ALIAS).is_dir()
    if os.name == "nt":
        for prefix, root in (("", work / "server"), (f"{ALIAS.as_posix()}/", scripts)):
            write(root / "rename-source.txt", "a disposable fixture")
            for spelling in ("gate-reserved.txt.", "GATE-RESERVED.TXT...", "gate-reserved.txt. "):
                assert mount("file_write", path=prefix + spelling, content="must remain absent").get("error")
                assert mount("file_rename", **{"from": prefix + "rename-source.txt", "to": prefix + spelling}).get("error")
            assert mount("file_mkdir", path=prefix + "gate-reserved-dir.").get("error")
            assert mount("file_write", path=prefix + "gate-reserved-dir./child.txt", content="denied").get("error")
            assert (root / "rename-source.txt").is_file()
            assert not (root / "gate-reserved.txt").exists()
            assert not (root / "gate-reserved-dir").exists()
    else:
        tree = work / "server" / "mount-tree"
        write(tree / "target.txt", "linked mount fixture")
        (tree / "relative.txt").symlink_to("target.txt")
        moved = mount("file_rename", **{"from": "mount-tree", "to": "mount-moved"})
        assert moved.get("result", {}).get("success"), moved
        assert (work / "server" / "mount-moved" / "relative.txt").read_text() == "linked mount fixture"
        back = work / "server" / "in-world"
        write(back / "secret.txt", "must not be accessible through the alias")
        (scripts / "back").symlink_to(back, target_is_directory=True)
        assert mount("file_read", path=f"{ALIAS.as_posix()}/back/secret.txt").get("error")
        listing = mount("file_list", path=ALIAS.as_posix())
        assert {"back", "escape"}.isdisjoint({entry["name"] for entry in listing["result"]["entries"]}), listing
    (scripts / "orphan.sk").unlink()
    rows = {row["path"]: row for row in mcp.tool("list_skripts")["scripts"]}
    assert {"blocked.sk", "escape/escape.sk"}.isdisjoint(rows), rows
    assert rows["startup.sk"]["drift"] == "in_sync", rows
    assert rows["orphan.sk"]["filesystem"]["state"] == "missing" and rows["orphan.sk"]["runtime"]["loaded"], rows
    assert rows["off.sk"]["filesystem"]["state"] == "disabled", rows
    assert "disabled_indexed" in rows["off.sk"]["runtime"], rows

    if os.name == "nt":
        for name in ("enable_skript", "disable_skript", "reload_skript"):
            assert ready["per_tool"][name]["unavailable_reason"] == "skript_secure_directory_unavailable", ready
            mcp.tool(name, path="off.sk", error="skript_secure_directory_unavailable")
        assert (scripts / "-off.sk").exists()
        return

    assert set(ready["tools"]) == TOOLS - {"get_server_capabilities"}, ready
    mcp.tool("reload_skript", path="blocked.sk", error="skript_access_denied")
    mcp.tool("disable_skript", path="protected.sk", error="skript_access_denied")
    assert (scripts / "protected.sk").is_file() and not (scripts / "-protected.sk").exists()
    mcp.tool("reload_skript", path="escape/escape.sk", error="unsafe_path")
    mcp.tool("disable_skript", path="orphan.sk")
    mcp.tool("enable_skript", path="off.sk")
    disabled = mcp.tool("disable_skript", path="off.sk")
    assert disabled["script"]["runtime"] == {"loaded": False, "disabled_indexed": True}, disabled

    write(scripts / "conflicting.sk", SCRIPT)
    write(scripts / "-conflicting.sk", SCRIPT)
    pair = mcp.tool("reload_skript", path="conflicting.sk", error="path_conflict")
    assert pair["script"]["filesystem"]["state"] == "conflict" and not pair["changed"], pair

    write(scripts / "broken.sk", "on join:\n    this is an invalid effect\n")
    failed = mcp.tool("reload_skript", path="broken.sk", error="load_failed")
    assert failed["script"]["runtime"]["loaded"] and failed["load_outcome"] == "failed", failed
    assert any(log["severity"] == "error" and log.get("line") == 2 for log in failed["diagnostics"]), failed

    write(scripts / "parser-exception.sk", "mcclaude smoke parser exception\n")
    write(scripts / "init-exception.sk", SCRIPT)
    for kind in ("parser-exception", "init-exception"):
        partial = mcp.tool("reload_skript", path=f"{kind}.sk")
        assert (fixture / kind).exists(), partial
        assert partial["loader_completed"] and partial["registration_verified"], partial
        assert partial["load_outcome"] == "unknown", partial
        assert partial["script"]["last_observed_load"]["status"] == "unknown", partial

    write(scripts / "load-callback-exception.sk", SCRIPT)
    failed_callback = mcp.tool("reload_skript", path="load-callback-exception.sk", error="load_failed")
    assert (fixture / "load-callback-exception").exists(), failed_callback
    assert failed_callback["runtime_state_changed"] and failed_callback["script"]["runtime"]["loaded"], failed_callback
    assert not failed_callback["loader_completed"], failed_callback
    observation = failed_callback["script"]["last_observed_load"]
    assert observation["status"] == "failed", failed_callback
    assert observation["generation_verified"] == failed_callback["registration_verified"], failed_callback
    assert failed_callback["changed"] is (True if failed_callback["registration_verified"] else None), failed_callback

    write(scripts / "wait.sk", SCRIPT)
    assert mcp.tool("reload_skript", path="wait.sk")["registration_verified"]
    carriers = list((work / "java-temp").glob("mcclaude-skript-*/carrier.sk"))
    assert len(carriers) == 1, carriers
    write(scripts / "wait.sk", "mcclaude smoke reload barrier\n")
    active = mcp.send_tool("reload_skript", path="wait.sk")
    wait_for(lambda: (fixture / "reload-entered").exists(), "load to reach its barrier", timeout=10)
    listing = mcp.send_tool("list_skripts")
    mutation = mcp.send_tool("disable_skript", path="wait.sk")
    legacy = mcp.send_tool("get_server_info")
    capabilities_request = mcp.send_tool("get_server_capabilities")
    responses = mcp.collect(listing, mutation, legacy, capabilities_request)
    for request in (listing, mutation):
        busy = responses[request]["structuredContent"]
        assert busy["error"]["code"] == "skript_busy" and busy["active_operation"] == "reload_skript", busy
    assert not responses[legacy].get("isError"), responses
    assert responses[capabilities_request]["structuredContent"]["skript"]["active_operation"] == "reload_skript"
    deadline = mcp.collect(active)[active]["structuredContent"]
    assert deadline["error"]["code"] == "skript_operation_pending", deadline
    assert deadline["operation_pending"] and deadline["changed"] and deadline["unload_completed"], deadline
    assert not deadline["registration_verified"] and not deadline["state_known"], deadline
    assert capabilities()["operation_overdue"]

    def active_connection():
        request = mcp.send_tool("get_server_capabilities")
        reply = mcp.collect(request)[request].get("structuredContent", {}).get("skript")
        return reply and reply["active_operation"] == "reload_skript"

    write(fixture / "reconnect")
    wait_for(lambda: (fixture / "reconnected").exists(), "configuration reload", timeout=10)
    wait_for(active_connection, "active native load after configuration reload", timeout=15)
    mcp.tool("disable_skript", path="wait.sk", error="skript_busy")
    write(fixture / "reload-release")
    wait_for(lambda: not capabilities()["active_operation"], "retained native operation to settle", timeout=10)
    write(scripts / "wait.sk", SCRIPT)
    assert mcp.tool("reload_skript", path="wait.sk")["registration_verified"]
    assert list((work / "java-temp").glob("mcclaude-skript-*/carrier.sk")) == carriers

    # A relay outage keeps the WebSocketClient instance but changes its socket.
    (fixture / "reload-release").unlink()
    (fixture / "reload-entered").unlink()
    write(scripts / "wait.sk", "mcclaude smoke reload barrier\n")
    stale = mcp.send_tool("reload_skript", path="wait.sk")
    wait_for(lambda: (fixture / "reload-entered").exists(), "stale reply barrier", timeout=10)

    def relay_text():
        return re.sub(r"\x1b\[[0-9;]*m", "", (work / "relay.log").read_text(encoding="utf-8"))

    stale_id = re.findall(r"RPC request:\s+([0-9a-f]{8})\b", relay_text())[-1]
    args.stop_relay()
    assert mcp.collect(stale)[stale]["isError"]
    args.restart_relay()
    wait_for(online, "relay after native load disconnect", timeout=15)
    wait_for(active_connection, "original native load still active", timeout=10)
    write(fixture / "reload-release")
    wait_for(lambda: not capabilities()["active_operation"], "stale native load to settle", timeout=10)
    assert mcp.tool("reload_skript", path="wait.sk")["registration_verified"]
    assert not re.search(rf"Stream start:\s+{stale_id}\b", relay_text()), stale_id


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--paper", type=Path, required=True)
    parser.add_argument("--skript", type=Path, required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--node", default="node")
    parser.add_argument("--mcp-entry", type=Path, default=ROOT / "mcp-server/dist/index.js")
    parser.add_argument("--relay-entry", type=Path, default=ROOT / "intermediate-server/dist/index.js")
    parser.add_argument("--case", choices=("authorized", "internal", "unapproved", "mismatched", "excluded"),
                        default="authorized")
    parser.add_argument("--startup-case", choices=("normal", "failed", "late"), default="normal")
    parser.add_argument("--console-only", action="store_true", help="Exercise console and command RPCs after normal startup")
    parser.add_argument("--disable-case", choices=("upgrade", "first-load"), help="Disable during a held operation")
    parser.add_argument("--log-parent", type=Path, default=Path(tempfile.gettempdir()))
    parser.add_argument("--accept-eula", action="store_true", required=True, help="Accept the Minecraft EULA for the disposable server")
    args = parser.parse_args()
    if args.console_only and args.startup_case != "normal":
        parser.error("--console-only requires normal startup")
    if args.disable_case and (args.console_only or args.case != "authorized" or args.startup_case != "normal"):
        parser.error("--disable-case requires normal authorized startup")
    if args.disable_case == "upgrade":
        args.relay_entry = ROOT / "tests/hold_websocket_upgrade.mjs"
    work = Path(tempfile.mkdtemp(prefix="mcclaude-skript-smoke-", dir=args.log_parent)).resolve()
    server = work / "server"
    alias = server / ALIAS
    scripts = alias if args.case == "internal" else work / "external"
    scripts.mkdir(parents=True)
    if scripts != alias:
        alias.parent.mkdir(parents=True)
        directory_link(alias, scripts)
    if scripts != alias and os.name != "nt":
        write(work / "outside" / "escape.sk", "# detached fixture")
        (scripts / "escape").symlink_to(work / "outside", target_is_directory=True)
    for name in ("orphan", "protected", "blocked", "-off"):
        write(scripts / f"{name}.sk", SCRIPT)
    write(scripts / "startup.sk", "mcclaude smoke startup barrier\n")

    server_port, relay_port = free_port(), free_port()
    token = secrets.token_hex(24)
    write(server / "eula.txt", "eula=true\n")
    write(server / "server.properties", f"server-ip=127.0.0.1\nserver-port={server_port}\n"
          "online-mode=false\nlevel-type=minecraft:normal\nview-distance=3\nsimulation-distance=3\n")
    with ZipFile(args.skript) as jar:
        skript_config = jar.read("config.sk").decode("utf-8").replace("\r\n", "\n")
    assert "script loader thread size: 0" in skript_config
    write(server / "plugins/Skript/config.sk", skript_config
          .replace("check for new version: true", "check for new version: false")
          .replace("script loader thread size: 0", "script loader thread size: 1"))
    allowed = "world" if args.case == "excluded" else ""
    external_root = "" if args.case in ("internal", "unapproved") else str(work if args.case == "mismatched" else scripts)
    write(server / "plugins/McClaude/config.yml", f"server-url: ws://127.0.0.1:{relay_port}/ws/plugin\n"
          f"server-token: '{token}'\nserver-name: disposable-smoke\nallowed-paths: ['{allowed}']\n"
          "reconnect-delay-seconds: 1\n"
          f"skript:\n  external-root: {json.dumps(external_root)}\n"
          "blocked-files: ['blocked.sk', '-protected.sk', 'gate-reserved.txt', 'gate-reserved-dir']\nmax-file-size-kb: 1024\n")
    jars = ROOT / "minecraft-plugin/build/libs"
    for jar in (args.skript, jars / "SkriptSmokeHooks.jar"):
        shutil.copyfile(jar, server / "plugins" / jar.name)
    fixture = server / "plugins/SkriptSmokeHooks"
    if args.startup_case == "late":
        fixture.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(jars / "McClaude.jar", fixture / "late.jar")
    else:
        shutil.copyfile(jars / "McClaude.jar", server / "plugins/McClaude.jar")
    if args.startup_case == "failed":
        write(fixture / "fail-startup")
    env = {**os.environ, "PORT": str(relay_port), "MCCLAUDE_URL": f"http://127.0.0.1:{relay_port}", "MCCLAUDE_TOKEN": token}
    if args.disable_case:
        env["SMOKE_WORK"] = str(work)
    if not args.console_only:
        env["LOG_LEVEL"] = "2"
    java = [args.java, "-Xms512M", "-Xmx1G", "-Dterminal.ansi=false", "-Dterminal.jline=false"]
    if args.disable_case:
        java.append("-Xlog:exceptions=info:file=../jvm-exceptions.log")
    java_temp = work / "java-temp"
    java_temp.mkdir()
    java.append(f"-Djava.io.tmpdir={java_temp}")
    if args.case == "mismatched":
        # A stale launch option must never override the configured boundary.
        java.append(f"-Dmcclaude.skript.external-root={scripts}")
    java += ["-jar", str(args.paper.resolve()), "--nogui"]
    print(f"Smoke artifacts in {work}", flush=True)
    with (work / "relay.log").open("w") as relay_log, (work / "paper.log").open("w") as paper_log, \
            (work / "mcp.log").open("w") as mcp_log:
        def start_relay():
            return subprocess.Popen([args.node, str(args.relay_entry.resolve())],
                                    stdout=relay_log, stderr=subprocess.STDOUT, env=env, **WINDOWLESS)

        def start_paper():
            return subprocess.Popen(java, cwd=server, stdin=subprocess.PIPE,
                                    stdout=paper_log, stderr=subprocess.STDOUT, text=True, **WINDOWLESS)

        relay, paper = start_relay(), start_paper()

        def stop_relay():
            if relay.poll() is None:
                relay.terminate()
                relay.wait(timeout=10)

        def restart_relay():
            nonlocal relay
            relay = start_relay()

        def stop_paper():
            if paper.poll() is None:
                try:
                    paper.communicate("stop\n", timeout=30)
                except subprocess.TimeoutExpired:
                    paper.kill()
                    paper.wait(timeout=5)

        def restart_paper():
            nonlocal paper
            paper = start_paper()

        args.stop_relay, args.restart_relay = stop_relay, restart_relay
        args.stop_paper, args.restart_paper = stop_paper, restart_paper
        mcp = None
        try:
            if args.disable_case == "upgrade":
                check_disable_upgrade(fixture, work)
            else:
                mcp = subprocess.Popen([args.node, str(args.mcp_entry.resolve())],
                                       stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=mcp_log,
                                       env=env, text=True, encoding="utf-8", **WINDOWLESS)
                check(Mcp(mcp), fixture, scripts, args, work, env)
        finally:
            for phase in ("startup", "final", "reload"):
                write(fixture / f"{phase}-release")
            if mcp is not None:
                mcp.terminate()
                mcp.wait(timeout=10)
            stop_paper()
            stop_relay()
    if args.disable_case:
        print(f"PASS {os.name}: disable during {args.disable_case} on Paper with JVM exception tracing")
    else:
        feature = "Console observation" if args.console_only else "Skript 2.17.2"
        print(f"PASS {os.name} {args.case} {args.startup_case}: {feature} through Paper, encrypted relay, and MCP")


if __name__ == "__main__":
    main()
