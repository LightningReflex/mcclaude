"""Install the shared MCP bundle into selected coding agents."""

from __future__ import annotations

import json
import os
import shutil
import tempfile
from pathlib import Path

from config import CONFIG_DIR


AGENT_NAMES = {"claude": "Claude Code", "codex": "Codex"}


class InstallError(Exception):
    """Installer messages authored by McClaude."""


def selected_agents(config: dict) -> list[str]:
    """Keep existing installations on Claude unless the user changes selection."""
    agents = config.get("agents", ["claude"])
    if not isinstance(agents, list):
        return []
    return [agent for agent in agents if isinstance(agent, str) and agent in AGENT_NAMES]


def _get_mcp_js_path() -> Path:
    return CONFIG_DIR / "mcp-server.mjs"


def _find_mcp_source() -> Path | None:
    # Distributed single-file builds must use their own embedded bundle.
    if hasattr(install_mcp_server, "_embedded_js"):
        return None
    bundle = Path(__file__).resolve().parent.parent / "mcp-server" / "dist" / "bundle-full.js"
    return bundle if bundle.is_file() else None


def _atomic_write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", newline="\n",
                                         dir=path.parent, delete=False) as stream:
            temporary = Path(stream.name)
            stream.write(content)
        temporary.replace(path)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _register_claude(command: str, js_path: Path, env: dict) -> None:
    path = Path.home() / ".claude.json"
    config = json.loads(path.read_text(encoding="utf-8-sig")) if path.exists() else {}
    servers = config.setdefault("mcpServers", {})
    servers["mcclaude"] = {
        "type": "stdio", "command": command, "args": [str(js_path)], "env": env,
    }
    _atomic_write(path, json.dumps(config, indent=2) + "\n")


def codex_config_path(codex_home: str | None = None) -> Path:
    return Path(codex_home or os.environ.get("CODEX_HOME") or Path.home() / ".codex").expanduser() / "config.toml"


def _register_codex(command: str, js_path: Path, env: dict, codex_home: str | None = None) -> None:
    # TOMLKit preserves comments and settings belonging to the user/other MCPs.
    import tomlkit

    path = codex_config_path(codex_home)
    config = tomlkit.parse(path.read_text(encoding="utf-8-sig")) if path.exists() else tomlkit.document()
    servers = config.setdefault("mcp_servers", tomlkit.table())
    server = servers.setdefault("mcclaude", tomlkit.table())
    if "url" in server:
        raise InstallError("McClaude already uses HTTP in Codex. Remove that registration before installing stdio.")
    server["command"] = command
    server["args"] = [str(js_path)]
    server_env = server.setdefault("env", tomlkit.table())
    server_env.update(env)
    _atomic_write(path, tomlkit.dumps(config))
    written = tomlkit.parse(path.read_text(encoding="utf-8-sig"))
    registered = written.get("mcp_servers", {}).get("mcclaude", {})
    if (registered.get("command") != command or registered.get("args") != [str(js_path)]
            or any(registered.get("env", {}).get(key) != value for key, value in env.items())):
        raise InstallError("Codex registration could not be verified after saving")


def install_mcp_server(token: str, api_url: str, agents: list[str] | None = None,
                       codex_home: str | None = None) -> dict:
    """Return an independent {ok, message} result for every requested agent."""
    agents = list(dict.fromkeys(agents if agents is not None else ["claude"]))
    if not agents or any(agent not in AGENT_NAMES for agent in agents):
        raise ValueError("Select Claude Code, Codex, or both")

    try:
        if not token or not api_url:
            raise InstallError("Server URL and token are required")
        command = shutil.which("node")
        if not command:
            raise InstallError("Install Node.js 20+ and restart McClaude")
        js_path = _get_mcp_js_path()
        source = _find_mcp_source()
        if source:
            _atomic_write(js_path, source.read_text(encoding="utf-8"))
        elif hasattr(install_mcp_server, "_embedded_js"):
            _atomic_write(js_path, install_mcp_server._embedded_js)
        elif not js_path.exists():
            raise InstallError("Build the MCP bundle with python build.py or use the portable release")
    except Exception as exc:
        message = str(exc) if isinstance(exc, InstallError) else "Could not prepare the MCP bundle."
        return {agent: {"ok": False, "message": message} for agent in agents}

    env = {"MCCLAUDE_URL": api_url, "MCCLAUDE_TOKEN": token}
    results = {}
    for agent in agents:
        try:
            if agent == "claude":
                _register_claude(command, js_path, env)
                path = Path.home() / ".claude.json"
            else:
                _register_codex(command, js_path, env, codex_home)
                path = codex_config_path(codex_home)
            results[agent] = {"ok": True, "message": "Installed; restart this agent", "config_path": str(path)}
        except Exception as exc:
            # Parser errors can echo source text containing credentials.
            message = (str(exc) if isinstance(exc, InstallError)
                       else "Could not update config; check its format and dependencies (including tomlkit)")
            results[agent] = {"ok": False, "message": message}
    return results
