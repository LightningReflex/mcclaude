"""
McClaude TUI — Terminal User Interface for managing Minecraft servers.

Replaces the old CLI. Launch with: python -m mcclaude.tui
"""

from __future__ import annotations

import hashlib
import os
import threading
import time

from textual.app import App, ComposeResult
from textual.containers import Container, Horizontal
from textual.widgets import Header, Footer, Static, Button, Input, Label, DataTable, Checkbox
from rich.markup import escape
from textual.screen import Screen, ModalScreen
from textual import work

from api import McclaudeAPI, ApiError
from config import load_config, save_config, CONFIG_FILE
from installer import AGENT_NAMES, selected_agents, install_mcp_server, _get_mcp_js_path, _find_mcp_source, codex_config_path
from drive import McclaudeDAVProvider, DAV_PORT, _win_mount, _win_unmount, _ensure_webclient_running
from wsgidav.wsgidav_app import WsgiDAVApp
from cheroot.wsgi import Server as CherootServer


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
    return install_mcp_server(cfg["token"], cfg["api_url"], selected_agents(cfg), **options)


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
        cfg = load_config()
        with Container(id="setup-box"):
            yield Static("[b]McClaude[/b]", id="setup-title")
            yield Label("Server URL", classes="setup-label")
            yield Input(value="http://localhost:3000", id="url-input", classes="setup-input")
            yield Label("Token (from plugins/McClaude/config.yml)", classes="setup-label")
            yield Input(placeholder="paste token here", id="token-input", classes="setup-input")
            yield Label("Install integration in", classes="setup-label")
            for agent, name in AGENT_NAMES.items():
                yield Checkbox(name, value=agent in selected_agents(cfg), id=f"{agent}-check")
            yield Label("Codex configuration folder", classes="setup-label")
            yield Input(value=str(codex_config_path(cfg.get("codex_home")).parent), id="codex-home-input", classes="setup-input")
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
        except ApiError as e:
            self.app.call_from_thread(status.update, f"[red]{e}[/red]")
            return
        except Exception as e:
            self.app.call_from_thread(status.update, f"[red]Connection failed: {e}[/red]")
            return

        self.app.call_from_thread(status.update, f"Found {len(servers)} server(s). Installing MCP...")

        cfg = load_config()
        cfg.update({"api_url": url, "token": token, "agents": agents,
                    "codex_home": self.query_one("#codex-home-input", Input).value.strip()})
        results = _install_from_config(cfg)
        save_config(cfg)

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

    _mounted: bool = False
    _mounting: bool = False
    _cancelled: bool = False
    _cheroot: object = None

    def compose(self) -> ComposeResult:
        yield Header(show_clock=True)
        yield DataTable(id="server-table")
        with Horizontal(classes="btn-row"):
            yield Button("Mount (M:)", id="mount-btn", classes="btn-blue")
            yield Button("Refresh", id="refresh-btn")
            yield Button("Settings", id="settings-btn")
        with Horizontal(classes="btn-row"):
            yield Button("Repair MCP", id="repair-btn")
            yield Button("Reset", id="reset-btn", classes="btn-pink")
            yield Button("Quit", id="quit-btn", classes="btn-quit")
        yield Static("Loading...", id="status")
        yield Footer()

    def on_mount(self) -> None:
        table = self.query_one(DataTable)
        table.add_columns("Name", "Status", "ID")
        self.refresh_servers()
        self.set_interval(5, self.refresh_servers)
        self.check_mcp_update()

    @work(thread=True)
    def refresh_servers(self) -> None:
        cfg = load_config()
        if not cfg or not cfg.get("token"):
            return

        try:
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

            mount = "[green]M:\\ mounted[/green]" if self._mounted else "[dim]not mounted[/dim]"
            token_preview = cfg["token"][:8] + "..."
            self.query_one("#status", Static).update(
                f" {len(servers)} server(s) | {mount} | token: {token_preview}"
            )

        self.app.call_from_thread(update)

    def on_button_pressed(self, event: Button.Pressed) -> None:
        bid = event.button.id
        if bid == "quit-btn":
            self.app.action_quit()
        elif bid == "mount-btn":
            if self._mounted:
                self._do_unmount()
                btn = self.query_one("#mount-btn", Button)
                btn.label = "Mount (M:)"
                btn.remove_class("btn-yellow")
                btn.add_class("btn-blue")
                self.query_one("#status", Static).update("Unmounted.")
            else:
                self.do_mount()
        elif bid == "refresh-btn":
            self.refresh_servers()
        elif bid == "settings-btn":
            self.app.push_screen(SettingsScreen())
        elif bid == "repair-btn":
            self.do_repair()
        elif bid == "reset-btn":
            self._cancelled = True
            if self._mounted:
                self._do_unmount()
            CONFIG_FILE.unlink(missing_ok=True)
            try:
                self.app.uninstall_screen("setup")
            except KeyError:
                pass
            self.app.install_screen(SetupScreen(), "setup")
            self.app.switch_screen("setup")

    @work(thread=True)
    def do_mount(self) -> None:
        # Disable button immediately to prevent spam
        def disable_mount():
            self.query_one("#mount-btn", Button).disabled = True
        self.app.call_from_thread(disable_mount)

        self._mounting = True

        def _re_enable_mount():
            self._mounting = False
            def reset_btn():
                btn = self.query_one("#mount-btn", Button)
                btn.label = "Mount (M:)"
                btn.disabled = False
                btn.remove_class("btn-yellow")
                btn.add_class("btn-blue")
            self.app.call_from_thread(reset_btn)

        cfg = load_config()
        if not cfg:
            self._set_status("[red]No config found[/red]")
            _re_enable_mount()
            return

        self._set_status("Starting WebDAV server...")

        try:
            api = McclaudeAPI(cfg["api_url"], cfg["token"])
            servers = api.list_servers()
            self._set_status(f"Connected ({len(servers)} servers). Starting WebDAV...")
        except Exception as e:
            self._set_status(f"[red]Cannot connect to server: {e}[/red]")
            _re_enable_mount()
            return

        try:
            provider = McclaudeDAVProvider(api)
            dav_config = {
                "provider_mapping": {"/": provider},
                "host": "127.0.0.1", "port": DAV_PORT,
                "verbose": 0, "logging": {"enable": False},
                "dir_browser": {"enable": False},
                "http_authenticator": {
                    "domain_controller": None,
                    "accept_basic": False,
                    "accept_digest": False,
                },
                "simple_dc": {"user_mapping": {"*": True}},
            }

            app = WsgiDAVApp(dav_config)
            self._cheroot = CherootServer(("127.0.0.1", DAV_PORT), app)
            threading.Thread(target=self._cheroot.start, daemon=True).start()
            time.sleep(1)
            self._set_status("WebDAV running. Mounting drive...")

            if self._cancelled:
                self._cheroot.stop()
                return

            _ensure_webclient_running()
            _win_unmount("M")
            time.sleep(0.3)

            if self._cancelled:
                self._cheroot.stop()
                return

            remote = "\\\\127.0.0.1@" + str(DAV_PORT) + "\\DavWWWRoot"
            err = _win_mount("M", remote)

            if err:
                self._set_status(f"[red]Mount failed: {err}[/red]")
                _re_enable_mount()
                return

            try:
                import win32com.client
                shell = win32com.client.Dispatch("Shell.Application")
                f = shell.NameSpace("M:")
                if f:
                    f.Self.Name = "McClaude"
            except Exception:
                pass

            self._mounted = True
            self._mounting = False

            def update_btns():
                btn = self.query_one("#mount-btn", Button)
                btn.label = "Unmount (M:)"
                btn.disabled = False
                btn.remove_class("btn-blue")
                btn.add_class("btn-yellow")

            self.app.call_from_thread(update_btns)
            self._set_status("[green]Drive mounted at M:\\[/green]")

        except Exception as e:
            self._set_status(f"[red]Mount error: {e}[/red]")
            _re_enable_mount()

    def _set_status(self, text: str) -> None:
        """Thread-safe status bar update."""
        try:
            self.app.call_from_thread(self.query_one("#status", Static).update, text)
        except Exception:
            pass  # screen might be gone

    def _do_unmount(self) -> None:
        _win_unmount("M")
        if self._cheroot:
            try:
                self._cheroot.stop()
            except Exception:
                pass
            self._cheroot = None
        self._mounted = False

    @work(thread=True)
    def do_repair(self) -> None:
        cfg = load_config()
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
                    cfg = load_config()
                    if cfg:
                        results = _install_from_config(cfg)
                        self.query_one("#status", Static).update(_installation_status(results))
                        _notify_installation(self.app, results)
                    else:
                        self._set_status("[red]No config — run setup first[/red]")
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
        padding: 2 4;
        background: $surface;
    }
    .settings-label { margin: 1 0 0 0; color: $text-muted; }
    .settings-input { margin: 0 0 1 0; }
    #settings-buttons { margin-top: 1; }
    #settings-buttons Button { margin-right: 1; }
    #settings-status { margin-top: 1; min-height: 1; }
    """

    def compose(self) -> ComposeResult:
        cfg = load_config() or {}
        with Container(id="settings-box"):
            yield Static("[b]Settings[/b]")
            yield Label("Server URL", classes="settings-label")
            yield Input(value=cfg.get("api_url", "http://localhost:3000"), id="url-input", classes="settings-input")
            yield Label("Token", classes="settings-label")
            yield Input(value=cfg.get("token", ""), id="token-input", classes="settings-input")
            yield Label("Install/update integration in", classes="settings-label")
            for agent, name in AGENT_NAMES.items():
                yield Checkbox(name, value=agent in selected_agents(cfg), id=f"{agent}-check")
            yield Label("Codex configuration folder", classes="settings-label")
            yield Input(value=str(codex_config_path(cfg.get("codex_home")).parent), id="codex-home-input", classes="settings-input")
            yield Static("[dim]Unchecking stops config updates; existing integrations stay installed.[/dim]")
            with Horizontal(id="settings-buttons"):
                yield Button("Save & Install", classes="btn-primary",id="save-btn")
                yield Button("Back", id="back-btn")
            yield Static("", id="settings-status")

    def on_button_pressed(self, event: Button.Pressed) -> None:
        if event.button.id == "back-btn":
            self.app.pop_screen()
        elif event.button.id == "save-btn":
            url = self.query_one("#url-input", Input).value.strip()
            token = self.query_one("#token-input", Input).value.strip()
            agents = _checked_agents(self)
            status = self.query_one("#settings-status", Static)
            if not url or not token or not agents:
                status.update("[red]Enter URL and token and select at least one agent[/red]")
                return
            cfg = load_config()
            cfg.update({"api_url": url, "token": token, "agents": agents,
                        "codex_home": self.query_one("#codex-home-input", Input).value.strip()})
            save_config(cfg)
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
    """Confirmation dialog before quitting with drive mounted."""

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

    def compose(self) -> ComposeResult:
        with Container(id="quit-dialog"):
            yield Static("[b]Drive is active[/b]")
            yield Static("Quitting will unmount the drive and cancel any pending operations.")
            with Horizontal(id="quit-buttons"):
                yield Button("Quit & Unmount", classes="btn-quit",id="confirm-quit")
                yield Button("Cancel", id="cancel-quit")

    def on_button_pressed(self, event: Button.Pressed) -> None:
        if event.button.id == "confirm-quit":
            self.dismiss(True)
        else:
            self.dismiss(False)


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
        cfg = load_config()
        if cfg and cfg.get("token"):
            self.install_screen(MainScreen(), "main")
            self.push_screen("main")
        else:
            self.install_screen(SetupScreen(), "setup")
            self.push_screen("setup")

    def action_quit(self) -> None:
        busy = any(
            isinstance(s, MainScreen) and (s._mounted or s._mounting)
            for s in self.screen_stack
        )
        if busy:
            def handle_result(confirmed: bool) -> None:
                if confirmed:
                    for s in self.screen_stack:
                        if isinstance(s, MainScreen):
                            s._cancelled = True
                            if s._mounted:
                                s._do_unmount()
                    self.exit()
            self.push_screen(QuitConfirmModal(), handle_result)
        else:
            self.exit()


def main():
    McclaudeApp().run()


if __name__ == "__main__":
    main()
