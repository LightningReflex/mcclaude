"""Install the shared MCP bundle into selected coding agents."""

from __future__ import annotations

import json
import os
import re
import secrets
import shutil
import stat
import tempfile
from pathlib import Path

from config import CONFIG_DIR, private_directory, write_private_json, _private_json_temp, _protect_windows_path


AGENT_NAMES = {"claude": "Claude Code", "codex": "Codex"}
_UNSET = object()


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


def _ensure_operation_identity() -> None:
    """Keep the signing seed across upgrades and registration repairs."""
    private_directory(CONFIG_DIR)
    path = CONFIG_DIR / "mcp-operation-identity.json"
    if not os.path.lexists(path):
        descriptor, temporary = _private_json_temp(CONFIG_DIR)
        try:
            with os.fdopen(descriptor, "w", encoding="utf-8") as stream:
                json.dump({"seed": secrets.token_hex(32)}, stream)
                stream.flush()
                os.fsync(stream.fileno())
            try:
                os.link(temporary, path)
            except FileExistsError:
                pass  # Another installer already provisioned this identity.
        finally:
            Path(temporary).unlink(missing_ok=True)
    metadata = path.lstat()
    if not stat.S_ISREG(metadata.st_mode) or metadata.st_nlink != 1 or metadata.st_size > 512:
        raise InstallError("The private MCP operation identity needs repair.")
    if os.name == "nt":
        _protect_windows_path(path, directory=False)
    elif metadata.st_uid != os.getuid() or metadata.st_mode & 0o077:
        raise InstallError("The private MCP operation identity needs repair.")
    record = json.loads(path.read_text(encoding="utf-8"))
    seed = record.get("seed") if isinstance(record, dict) else None
    if not isinstance(seed, str) or not re.fullmatch(r"[a-f0-9]{64}", seed):
        raise InstallError("The private MCP operation identity needs repair.")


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


def _register_claude(command: str, js_path: Path, env: dict, expected=_UNSET) -> None:
    path = Path.home() / ".claude.json"
    config = json.loads(path.read_text(encoding="utf-8-sig")) if path.exists() else {}
    servers = config.setdefault("mcpServers", {})
    if expected is not _UNSET and servers.get("mcclaude") != expected:
        raise InstallError("The Claude McClaude registration changed; inspect it before updating.")
    servers["mcclaude"] = {
        "type": "stdio", "command": command, "args": [str(js_path)], "env": env,
    }
    _atomic_write(path, json.dumps(config, indent=2) + "\n")


def codex_config_path(codex_home: str | None = None) -> Path:
    return Path(codex_home or os.environ.get("CODEX_HOME") or Path.home() / ".codex").expanduser() / "config.toml"


def _register_codex(command: str, js_path: Path, env: dict, codex_home: str | None = None, expected=_UNSET) -> None:
    # TOMLKit preserves comments and settings belonging to the user/other MCPs.
    import tomlkit

    path = codex_config_path(codex_home)
    config = tomlkit.parse(path.read_text(encoding="utf-8-sig")) if path.exists() else tomlkit.document()
    servers = config.setdefault("mcp_servers", tomlkit.table())
    current = servers.get("mcclaude")
    if expected is not _UNSET and (current.unwrap() if current is not None else None) != expected:
        raise InstallError("The Codex McClaude registration changed; inspect it before updating.")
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
                       codex_home: str | None = None, expected_registrations: dict | None = None) -> dict:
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
            js_content = source.read_text(encoding="utf-8")
        elif hasattr(install_mcp_server, "_embedded_js"):
            js_content = install_mcp_server._embedded_js
        elif not js_path.exists():
            raise InstallError("Build the MCP bundle with python build.py or use the portable release")
        else:
            js_content = None
    except Exception as exc:
        message = str(exc) if isinstance(exc, InstallError) else "Could not prepare the MCP bundle."
        return {agent: {"ok": False, "message": message} for agent in agents}

    env = {"MCCLAUDE_URL": api_url, "MCCLAUDE_TOKEN": token}
    ownership_path = CONFIG_DIR / "mcp-ownership.json"
    try:
        ownership = json.loads(ownership_path.read_text(encoding="utf-8")) if ownership_path.is_file() else {}
        if not isinstance(ownership, dict):
            raise ValueError
    except (OSError, ValueError):
        return {agent: {"ok": False, "message": "The private MCP ownership record needs repair."} for agent in agents}
    for agent in agents:
        expected = (expected_registrations.get(agent, _UNSET) if expected_registrations is not None
                    else ownership.get(agent, None))
        try:
            if agent == "claude":
                path = Path.home() / ".claude.json"
                current = json.loads(path.read_text(encoding="utf-8-sig")).get("mcpServers", {}).get("mcclaude") if path.is_file() else None
            else:
                import tomlkit
                path = codex_config_path(codex_home)
                document = tomlkit.parse(path.read_text(encoding="utf-8-sig")) if path.is_file() else tomlkit.document()
                entry = document.get("mcp_servers", {}).get("mcclaude")
                current = entry.unwrap() if entry is not None else None
        except Exception:
            continue  # The per-agent write below reports a parser failure.
        if expected is not _UNSET and current != expected:
            return {name: {"ok": False, "message": "An unowned or changed McClaude registration exists; inspect it before updating."} for name in agents}
    try:
        _ensure_operation_identity()
        if js_content is not None:
            _atomic_write(js_path, js_content)
    except Exception:
        return {agent: {"ok": False, "message": "Could not prepare the MCP bundle or private operation identity."} for agent in agents}
    results = {}
    for agent in agents:
        try:
            expected = (expected_registrations.get(agent, _UNSET) if expected_registrations is not None
                        else ownership.get(agent, None))
            if agent == "claude":
                _register_claude(command, js_path, env, expected)
                path = Path.home() / ".claude.json"
            else:
                _register_codex(command, js_path, env, codex_home, expected)
                path = codex_config_path(codex_home)
            if agent == "claude":
                entry = json.loads(path.read_text(encoding="utf-8-sig"))["mcpServers"]["mcclaude"]
            else:
                import tomlkit
                entry = tomlkit.parse(path.read_text(encoding="utf-8-sig"))["mcp_servers"]["mcclaude"].unwrap()
            ownership[agent] = entry
            private_directory(CONFIG_DIR)
            write_private_json(ownership_path, ownership)
            results[agent] = {"ok": True, "message": "Installed; restart this agent", "config_path": str(path)}
        except Exception as exc:
            # Parser errors can echo source text containing credentials.
            message = (str(exc) if isinstance(exc, InstallError)
                       else "Could not update config; check its format and dependencies (including tomlkit)")
            results[agent] = {"ok": False, "message": message}
    return results
