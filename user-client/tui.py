"""
McClaude TUI — Terminal User Interface for managing Minecraft servers.

Launch the portable client without arguments to open the TUI.
"""

from __future__ import annotations

import hashlib
import sys
import time
from collections.abc import Callable

from textual.app import App, ComposeResult
from textual.containers import Container, Horizontal
from textual.widgets import Header, Footer, Static, Button, Input, Label, DataTable, Checkbox
from rich.markup import escape
from textual.screen import Screen, ModalScreen
from textual import work

from api import McclaudeAPI
from config import ClientConfig, ConfigError, load_config, save_config, CONFIG_FILE
from installer import AGENT_NAMES, selected_agents, install_mcp_server, _get_mcp_js_path, _find_mcp_source, codex_config_path
from daemon import daemon_mount, daemon_status, daemon_stop, daemon_unmount, describe_mount
from mount_service import DaemonError, mount_folder
from windows_install import InstallFailure, autostart


# ── MCP Server Installation ────────────────────────────────────────

def _installation_status(results: dict) -> str:
    return " | ".join(
        f"[{'green' if result['ok'] else 'red'}]{AGENT_NAMES[agent]}: "
        f"{escape(result['message'])}[/{'green' if result['ok'] else 'red'}]"
        for agent, result in results.items()
    )


def _checked_agents(screen: Screen) -> list[str]:
    return [agent for agent in AGENT_NAMES if screen.query_one(f"#{agent}-check", Checkbox).value]


def _install_from_config(cfg: dict) -> dict:
    options = {"codex_home": cfg["codex_home"]} if cfg.get("codex_home") else {}
    agents = selected_agents(cfg)
    token = _setting_text(cfg, "token")
    try:
        results = install_mcp_server(token, _setting_text(cfg, "api_url"), agents, **options)
        if token:
            for result in results.values():
                for key in ("message", "config_path"):
                    if key in result:
                        result[key] = result[key].replace(token, "[redacted]")
        return results
    except Exception:
        return {agent: {"ok": False, "message": "Could not install the MCP integration."} for agent in agents}


_WINDOWS_LOGIN = sys.platform == "win32"


def _save_client_choices(url: str, token: str, agents: list[str], codex_home: str,
                         mount_path: str | None = None) -> dict:
    try:
        cfg = ClientConfig(load_config())
    except ConfigError as exc:
        if exc.code != "invalid_config":
            raise
        cfg = ClientConfig()
    cfg.update(api_url=url, token=token, agents=agents, codex_home=codex_home)
    if mount_path is not None:
        cfg["mount_path"] = mount_path
    save_config(cfg)
    return cfg


def _ui_config() -> dict:
    try:
        return load_config()
    except ConfigError:
        return ClientConfig()


def _setting_text(cfg: dict, key: str, default: str = "") -> str:
    value = cfg.get(key)
    return value if isinstance(value, str) else default


_SAVE_ERROR = "[red]Could not securely save McClaude settings. Check the settings file and retry.[/red]"


def _notify_installation(app: App, results: dict) -> None:
    for agent, result in results.items():
        message = result["message"]
        if result.get("config_path"):
            message += "\n" + result["config_path"]
        app.notify(escape(message), title=AGENT_NAMES[agent],
                   severity="information" if result["ok"] else "error", timeout=15)


# ── Setup Screen ───────────────────────────────────────────────────

class SetupScreen(Screen):
    """First-run setup — enter token and server URL."""

    CSS = """
    SetupScreen { align: center middle; }
    #setup-box {
        width: 64;
        height: auto;
        max-height: 100%;
        overflow-y: auto;
        border: solid $accent;
        padding: 2 4;
        background: $surface;
    }
    .setup-label { margin: 1 0 0 0; color: $text-muted; }
    .setup-input { margin: 0 0 1 0; }
    #setup-title { text-align: center; margin-bottom: 1; }
    #setup-status { margin-top: 1; min-height: 1; }
    #setup-buttons { margin-top: 1; }
    #setup-buttons Button { margin-right: 1; }
    """

    def compose(self) -> ComposeResult:
        cfg = _ui_config()
        with Container(id="setup-box"):
            yield Static("[b]McClaude[/b]", id="setup-title")
            yield Label("Server URL", classes="setup-label")
            yield Input(value="http://localhost:3000", id="url-input", classes="setup-input")
            yield Label("Token (from plugins/McClaude/config.yml)", classes="setup-label")
            yield Input(placeholder="paste token here", password=True, id="token-input", classes="setup-input")
            yield Label("Install integration in", classes="setup-label")
            for agent, name in AGENT_NAMES.items():
                yield Checkbox(name, value=agent in selected_agents(cfg), id=f"{agent}-check")
            yield Label("Codex configuration folder", classes="setup-label")
            yield Input(value=str(codex_config_path(_setting_text(cfg, "codex_home")).parent), id="codex-home-input", classes="setup-input")
            yield Static("[dim]Select your agents, then press Connect to install.[/dim]")
            with Horizontal(id="setup-buttons"):
                yield Button("Connect", classes="btn-primary",id="connect-btn")
                yield Button("Quit", classes="btn-quit",id="quit-btn")
            yield Static("", id="setup-status")

    def on_button_pressed(self, event: Button.Pressed) -> None:
        if event.button.id == "quit-btn":
            self.app.exit()
        elif event.button.id == "connect-btn":
            self.run_setup()

    @work(thread=True)
    def run_setup(self) -> None:
        url = self.query_one("#url-input", Input).value.strip()
        token = self.query_one("#token-input", Input).value.strip()
        status = self.query_one("#setup-status", Static)
        agents = _checked_agents(self)

        if not url or not token:
            self.app.call_from_thread(status.update, "[red]Both fields are required[/red]")
            return

        if not agents:
            self.app.call_from_thread(status.update, "[red]Select at least one agent[/red]")
            return

        self.app.call_from_thread(status.update, "Connecting...")

        try:
            api = McclaudeAPI(url, token)
            servers = api.list_servers()
        except Exception:
            self.app.call_from_thread(status.update, "[red]Connection failed. Check the relay URL and token.[/red]")
            return

        self.app.call_from_thread(status.update, f"Found {len(servers)} server(s). Installing MCP...")

        try:
            cfg = _save_client_choices(url, token, agents, self.query_one("#codex-home-input", Input).value.strip())
        except Exception:
            self.app.call_from_thread(status.update, _SAVE_ERROR)
            return
        results = _install_from_config(cfg)

        self.app.call_from_thread(status.update, _installation_status(results))
        self.app.call_from_thread(_notify_installation, self.app, results)
        self.app.call_from_thread(status.scroll_visible)
        if not all(result["ok"] for result in results.values()):
            return
        time.sleep(1.5)
        def go_main():
            try:
                self.app.uninstall_screen("main")
            except KeyError:
                pass
            self.app.install_screen(MainScreen(), "main")
            self.app.switch_screen("main")
        self.app.call_from_thread(go_main)


# ── Main Screen ────────────────────────────────────────────────────

class MainScreen(Screen):
    """Dashboard — server list, mount controls, status."""

    CSS = """
    #server-table { height: 1fr; margin: 1 2; }
    .btn-row { height: auto; margin: 0 1; padding: 0 0 1 0; }
    .btn-row Button { width: 1fr; margin: 0 1; }
    #status { dock: bottom; height: auto; min-height: 1; background: $surface; padding: 0 2; }
    """

    _mount_state = "unmounted"
    _unmount_first = False
    _action_pending = False
    _quit_in_progress = False

    def compose(self) -> ComposeResult:
        yield Header(show_clock=True)
        yield DataTable(id="server-table")
        with Horizontal(classes="btn-row"):
            yield Button("Mount (M:)" if _WINDOWS_LOGIN else "Mount", id="mount-btn", classes="btn-blue")
            yield Button("Refresh", id="refresh-btn")
            yield Button("Settings", id="settings-btn")
        with Horizontal(classes="btn-row"):
            yield Button("Repair MCP", id="repair-btn")
            yield Button("Reset", id="reset-btn", classes="btn-pink")
            yield Button("Quit", id="quit-btn", classes="btn-quit")
            yield Button("Quit & Unmount", id="quit-unmount-btn", classes="btn-quit")
        yield Static("Checking daemon...", id="mount-status")
        yield Static("Loading...", id="status")
        yield Footer()

    def on_mount(self) -> None:
        table = self.query_one(DataTable)
        table.add_columns("Name", "Status", "ID")
        self.refresh_servers()
        self.refresh_daemon()
        self.set_interval(5, self.refresh_servers)
        self.set_interval(2, self.refresh_daemon)
        self.check_mcp_update()

    @work(thread=True)
    def refresh_servers(self) -> None:
        try:
            cfg = load_config()
            if not cfg.get("token"):
                return
            api = McclaudeAPI(cfg["api_url"], cfg["token"])
            servers = api.list_servers()
        except Exception:
            self.app.call_from_thread(
                self.query_one("#status", Static).update,
                "[red]Connection failed — check server[/red]"
            )
            return

        def update():
            table = self.query_one(DataTable)
            table.clear()
            for s in servers:
                st = "[green]online[/green]" if s.get("online") else "[red]offline[/red]"
                table.add_row(s.get("name", "?"), st, s.get("id", "?")[:12])

            self.query_one("#status", Static).update(f"{len(servers)} server(s)")

        self.app.call_from_thread(update)

    def on_button_pressed(self, event: Button.Pressed) -> None:
        if self._quit_in_progress:
            return
        bid = event.button.id
        if bid == "quit-btn":
            self.app.action_quit()
        elif bid == "quit-unmount-btn":
            self.app.push_screen(QuitConfirmModal(on_confirm=lambda: self._start_daemon_action("quit")))
        elif bid == "mount-btn":
            self._start_daemon_action("unmount" if self._unmount_first or self._mount_state in {"mounted", "recovery_required"} else "mount")
        elif bid == "refresh-btn":
            self.refresh_servers()
            self.refresh_daemon()
        elif bid == "settings-btn":
            self.app.push_screen(SettingsScreen())
        elif bid == "repair-btn":
            self.do_repair()
        elif bid == "reset-btn":
            self._start_daemon_action("reset")

    @work(thread=True)
    def refresh_daemon(self) -> None:
        try:
            status = daemon_status()
        except DaemonError as exc:
            if "mount" in exc.state and "daemon" in exc.state:
                self.app.call_from_thread(self._show_daemon_status, exc.state)
            self.app.call_from_thread(self._show_daemon_error, str(exc))
        except (ConfigError, OSError):
            self.app.call_from_thread(self._show_daemon_error, "Could not read daemon status.")
        else:
            self.app.call_from_thread(self._show_daemon_status, status)

    def _show_daemon_error(self, message: str) -> None:
        if not self._action_pending:
            self.query_one("#mount-status", Static).update(f"[red]{escape(message)}[/red]")

    def _show_daemon_status(self, status: dict) -> None:
        if self._action_pending:
            return
        self._mount_state = status["mount"]
        button = self.query_one("#mount-btn", Button)
        verb = {
            "mounted": "Unmount", "config_changed": "Remount",
            "mapping_lost": "Reconnect", "orphaned": "Recover",
            "recovery_required": "Unmount",
        }.get(self._mount_state, "Mount")
        self._unmount_first = status.get("unmount_first", False)
        if self._unmount_first:
            verb = "Unmount"
        button.label = f"{verb} ({status.get('drive', 'M:')})" if _WINDOWS_LOGIN else verb
        button.set_class(self._mount_state == "mounted", "btn-yellow")
        button.set_class(self._mount_state != "mounted", "btn-blue")
        button.disabled = self._mount_state in {"unsupported", "other_session", "busy", "draining"}
        self.query_one("#mount-status", Static).update(
            escape(f"Daemon {status['daemon']} | {describe_mount(status)}")
        )

    def _start_daemon_action(self, action: str) -> None:
        if self._action_pending or self._quit_in_progress:
            return
        self._action_pending = True
        self._quit_in_progress = action == "quit"
        mount_button = self.query_one("#mount-btn", Button)
        was_disabled = mount_button.disabled
        mount_button.disabled = True
        status = self.query_one("#mount-status", Static)
        status.update("Working with the daemon...")
        try:
            self.manage_daemon(action)
        except Exception:
            self._action_pending = self._quit_in_progress = False
            mount_button.disabled = was_disabled
            status.update("[red]Could not start the daemon action. Try again.[/red]")

    @work(thread=True)
    def manage_daemon(self, action: str) -> None:
        try:
            if action == "mount":
                status = daemon_mount()
            elif action == "unmount":
                status = daemon_unmount()
            else:
                status = daemon_stop()
                if action == "reset":
                    CONFIG_FILE.unlink(missing_ok=True)
        except (ConfigError, DaemonError) as exc:
            self.app.call_from_thread(self._finish_daemon_action, action, error=str(exc))
        except OSError:
            self.app.call_from_thread(self._finish_daemon_action, action, error="Could not access McClaude data.")
        else:
            self.app.call_from_thread(self._finish_daemon_action, action, status)

    def _finish_daemon_action(self, action: str, status: dict | None = None, error: str = "") -> None:
        self._action_pending = False
        self.query_one("#mount-btn", Button).disabled = False
        if error:
            self._quit_in_progress = False
            self.query_one("#status", Static).update(f"[red]{escape(error)}[/red]")
            self.refresh_daemon()
        elif action == "quit":
            if status["daemon"] != "stopped" or status["mount"] not in {"unmounted", "unsupported"}:
                self._quit_in_progress = False
                self._show_daemon_status(status)
                self.query_one("#status", Static).update(
                    "[yellow]Shutdown is incomplete. Check status and retry Quit & Unmount.[/yellow]"
                )
            elif status.get("webdav") not in {None, "drained"}:
                self._show_daemon_status(status)
                warning = (
                    "WebDAV requests were interrupted during shutdown."
                    if status["webdav"] == "interrupted" else "WebDAV cleanup did not report completion."
                )
                self.app.push_screen(
                    QuitConfirmModal(warning=f"{warning} Check any file operation that was in progress."),
                    lambda confirmed: self.app.exit() if confirmed else None,
                )
            else:
                self.app.exit()
        elif action == "reset":
            try:
                self.app.uninstall_screen("setup")
            except KeyError:
                pass
            self.app.install_screen(SetupScreen(), "setup")
            self.app.switch_screen("setup")
        else:
            self._show_daemon_status(status)

    @work(thread=True)
    def do_repair(self) -> None:
        cfg = _ui_config()
        if not cfg:
            return
        status = self.query_one("#status", Static)
        self.app.call_from_thread(status.update, "Reinstalling MCP server...")
        results = _install_from_config(cfg)
        self.app.call_from_thread(status.update, _installation_status(results))
        self.app.call_from_thread(_notify_installation, self.app, results)

    def check_mcp_update(self) -> None:
        """Check if installed MCP server JS is outdated vs what we have."""
        js_path = _get_mcp_js_path()
        # Get the source JS (dev or embedded)
        source = _find_mcp_source()
        if source:
            source_hash = hashlib.md5(source.read_bytes()).hexdigest()
        elif hasattr(install_mcp_server, "_embedded_js"):
            source_hash = hashlib.md5(install_mcp_server._embedded_js.encode()).hexdigest()
        else:
            return

        installed_hash = hashlib.md5(js_path.read_bytes()).hexdigest() if js_path.exists() else None

        if source_hash != installed_hash:
            def handle_update(confirmed: bool) -> None:
                if confirmed:
                    cfg = _ui_config()
                    if cfg:
                        results = _install_from_config(cfg)
                        self.query_one("#status", Static).update(_installation_status(results))
                        _notify_installation(self.app, results)
                    else:
                        self.query_one("#status", Static).update("[red]No config. Run setup first.[/red]")
            self.app.push_screen(UpdateModal(), handle_update)


# ── Settings Screen ────────────────────────────────────────────────

class SettingsScreen(Screen):
    """Edit configuration."""

    CSS = """
    SettingsScreen { align: center middle; }
    #settings-box {
        width: 64;
        height: auto;
        max-height: 100%;
        overflow-y: auto;
        border: solid $accent;
        padding: 1 3;
        background: $surface;
    }
    .settings-label { margin: 0; color: $text-muted; }
    .settings-input { margin: 0; }
    #settings-buttons { margin-top: 1; }
    #settings-buttons Button { margin-right: 1; }
    #settings-status { margin-top: 1; min-height: 1; }
    """

    def compose(self) -> ComposeResult:
        cfg = _ui_config()
        with Container(id="settings-box"):
            yield Static("[b]Settings[/b]")
            yield Label("Server URL", classes="settings-label")
            yield Input(value=_setting_text(cfg, "api_url", "http://localhost:3000"), id="url-input", classes="settings-input")
            yield Label("Token", classes="settings-label")
            yield Input(value=_setting_text(cfg, "token"), password=True, id="token-input", classes="settings-input")
            yield Label("Install/update integration in", classes="settings-label")
            for agent, name in AGENT_NAMES.items():
                yield Checkbox(name, value=agent in selected_agents(cfg), id=f"{agent}-check")
            yield Label("Codex configuration folder", classes="settings-label")
            yield Input(value=str(codex_config_path(_setting_text(cfg, "codex_home")).parent), id="codex-home-input", classes="settings-input")
            yield Static("[dim]Unchecking stops config updates; existing integrations stay installed.[/dim]")
            if _WINDOWS_LOGIN:
                yield Checkbox("Start daemon and mount at login", id="autostart-check")
                yield Button("Apply login startup", id="autostart-apply")
                yield Static("Checking login startup...", id="autostart-status")
            elif sys.platform in ("linux", "darwin"):
                yield Label("Mount folder (untested)", classes="settings-label")
                yield Input(value=_setting_text(cfg, "mount_path", "~/McClaude"),
                            id="mount-path-input", classes="settings-input")
                yield Static("[dim]Requires rclone and FUSE. Unmount before changing the folder.[/dim]")
            with Horizontal(id="settings-buttons"):
                yield Button("Save & Install", classes="btn-primary",id="save-btn")
                yield Button("Back", id="back-btn")
            yield Static("", id="settings-status")

    def on_mount(self) -> None:
        if _WINDOWS_LOGIN:
            self._refresh_autostart()

    def _refresh_autostart(self) -> None:
        label = self.query_one("#autostart-status", Static)
        try:
            state = autostart("status")
            self.query_one("#autostart-check", Checkbox).value = state["enabled"]
            if state.get("code") == "stale_install":
                label.update("[yellow]Login task needs installation repair.[/yellow]")
            elif state.get("code") in {"cleanup_pending", "quarantine_cleanup_pending", "recovery_required"}:
                label.update("[yellow]Installation recovery is pending. Run mcclaude install or uninstall to retry.[/yellow]")
            elif state["enabled"] and (state.get("last_bootstrap") or {}).get("code") in {"relay_unavailable", "relay_timeout"}:
                label.update("[yellow]Enabled; relay was unavailable at last login. Mount to retry.[/yellow]")
            else:
                label.update("[green]Enabled at login[/green]" if state["enabled"] else "Disabled at login")
        except InstallFailure as exc:
            label.update(f"[red]{escape(str(exc))}[/red]")
        except Exception:
            label.update("[red]Could not check login startup. Retry by reopening Settings.[/red]")

    def on_button_pressed(self, event: Button.Pressed) -> None:
        if event.button.id == "back-btn":
            self.app.pop_screen()
        elif event.button.id == "autostart-apply":
            desired = self.query_one("#autostart-check", Checkbox).value
            try:
                autostart("enable" if desired else "disable")
            except InstallFailure as exc:
                self.query_one("#autostart-status", Static).update(f"[red]{escape(str(exc))}[/red]")
                try:
                    self.query_one("#autostart-check", Checkbox).value = autostart("status")["enabled"]
                except Exception:
                    pass
            except Exception:
                self.query_one("#autostart-status", Static).update("[red]Could not change login startup. Retry.[/red]")
                try:
                    self.query_one("#autostart-check", Checkbox).value = autostart("status")["enabled"]
                except Exception:
                    pass
            else:
                self._refresh_autostart()
        elif event.button.id == "save-btn":
            url = self.query_one("#url-input", Input).value.strip()
            token = self.query_one("#token-input", Input).value.strip()
            agents = _checked_agents(self)
            status = self.query_one("#settings-status", Static)
            if not url or not token or not agents:
                status.update("[red]Enter URL and token and select at least one agent[/red]")
                return
            try:
                folder = None
                if not _WINDOWS_LOGIN and sys.platform in ("linux", "darwin"):
                    folder = self.query_one("#mount-path-input", Input).value.strip() or "~/McClaude"
                    mount_folder(folder)
                cfg = _save_client_choices(url, token, agents, self.query_one("#codex-home-input", Input).value.strip(), folder)
            except DaemonError as exc:
                status.update(escape(str(exc)))
                return
            except Exception:
                status.update(_SAVE_ERROR)
                return
            results = _install_from_config(cfg)
            status.update(_installation_status(results))
            _notify_installation(self.app, results)
            status.scroll_visible()


# ── App ────────────────────────────────────────────────────────────

class UpdateModal(ModalScreen[bool]):
    """Prompt to update the MCP server JS."""

    CSS = """
    UpdateModal { align: center middle; }
    #update-dialog {
        width: 55;
        height: auto;
        border: solid #d77757;
        padding: 2 4;
        background: #111111;
    }
    #update-dialog Static { margin-bottom: 1; }
    #update-buttons { margin-top: 1; }
    #update-buttons Button { margin-right: 1; }
    """

    def compose(self) -> ComposeResult:
        with Container(id="update-dialog"):
            yield Static("[b]MCP Server Update Available[/b]")
            yield Static("A newer version of the MCP server is available. Update now to get the latest tools and fixes.")
            names = ", ".join(AGENT_NAMES[agent] for agent in selected_agents(load_config()))
            yield Static(f"[dim]Restart {names} after updating.[/dim]")
            with Horizontal(id="update-buttons"):
                yield Button("Update", classes="btn-primary", id="confirm-update")
                yield Button("Skip", id="cancel-update")

    def on_button_pressed(self, event: Button.Pressed) -> None:
        self.dismiss(event.button.id == "confirm-update")


class QuitConfirmModal(ModalScreen[bool]):
    """Confirm shutdown or acknowledge an unfinished WebDAV drain."""

    CSS = """
    QuitConfirmModal {
        align: center middle;
    }
    #quit-dialog {
        width: 50;
        height: auto;
        border: solid #ff6b80;
        padding: 2 4;
        background: #111111;
    }
    #quit-dialog Static {
        margin-bottom: 1;
    }
    #quit-buttons {
        margin-top: 1;
    }
    #quit-buttons Button {
        margin-right: 1;
    }
    """

    def __init__(self, *, on_confirm: Callable[[], None] | None = None, warning: str | None = None):
        super().__init__()
        self._on_confirm = on_confirm
        self.warning = warning

    def compose(self) -> ComposeResult:
        with Container(id="quit-dialog"):
            if self.warning:
                yield Static("[b]Daemon stopped[/b]")
                yield Static(self.warning, id="shutdown-warning")
                yield Button("Close Dashboard", classes="btn-quit", id="close-after-shutdown")
            else:
                yield Static("[b]Stop McClaude?[/b]")
                yield Static("This unmounts the drive, stops the daemon, and closes the dashboard.")
                with Horizontal(id="quit-buttons"):
                    yield Button("Quit & Unmount", classes="btn-quit", id="confirm-quit")
                    yield Button("Cancel", id="cancel-quit")

    def on_button_pressed(self, event: Button.Pressed) -> None:
        if self.warning:
            if event.button.id == "close-after-shutdown":
                self.dismiss(True)
        else:
            confirmed = event.button.id == "confirm-quit"
            if confirmed and self._on_confirm is not None:
                # Arm the dashboard's quit guard before Textual pops the modal.
                self._on_confirm()
            self.dismiss(confirmed)


class McclaudeApp(App):
    """McClaude TUI Application."""

    TITLE = "McClaude"
    BINDINGS = [("q", "quit", "Quit")]
    CSS = """
    Screen {
        background: #000000;
    }
    Header {
        background: #1a1a1a;
        color: #d77757;
    }
    Footer {
        background: #1a1a1a;
        color: #888888;
    }
    Button {
        background: #2a2a2a;
        color: #cccccc;
    }
    Button:hover {
        background: #3a3a3a;
    }
    .btn-primary {
        background: #d77757;
        color: #000000;
    }
    .btn-primary:hover {
        background: #e08868;
    }
    DataTable {
        background: #111111;
    }
    DataTable > .datatable--header {
        background: #1a1a1a;
        color: #d77757;
    }
    DataTable > .datatable--cursor {
        background: #2a2a2a;
    }
    Input {
        background: #111111;
        border: solid #333333;
        color: #cccccc;
    }
    Input:focus {
        border: solid #d77757;
    }
    #status {
        background: #111111;
        color: #888888;
    }
    #setup-box, #settings-box {
        background: #111111;
        border: solid #333333;
    }
    .setup-label, .settings-label {
        color: #888888;
    }
    #setup-title {
        color: #d77757;
    }
    .btn-blue {
        background: #4a7fd4;
        color: #000000;
    }
    .btn-blue:hover {
        background: #5a8fe4;
    }
    .btn-yellow {
        background: #d4a94a;
        color: #000000;
    }
    .btn-yellow:hover {
        background: #e4b95a;
    }
    .btn-pink {
        background: #d77757;
        color: #000000;
    }
    .btn-pink:hover {
        background: #e08868;
    }
    .btn-quit {
        background: #ff6b80;
        color: #000000;
    }
    .btn-quit:hover {
        background: #ff7b90;
    }
    Button:focus {
        text-style: none;
    }
    """

    def on_mount(self) -> None:
        cfg = _ui_config()
        if _setting_text(cfg, "token"):
            self.install_screen(MainScreen(), "main")
            self.push_screen("main")
        else:
            self.install_screen(SetupScreen(), "setup")
            self.push_screen("setup")

    def action_quit(self) -> None:
        # Priority quit bindings still reach the app with a modal open.
        if any(isinstance(screen, MainScreen) and screen._quit_in_progress for screen in self.screen_stack):
            return
        self.exit()


def main():
    McclaudeApp().run()


if __name__ == "__main__":
    main()
