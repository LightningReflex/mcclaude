"""Entry point for the portable McClaude client and daemon commands."""

import argparse
import json
import sys

from config import ConfigError
from daemon import daemon_mount, daemon_start, daemon_status, daemon_stop, daemon_unmount, describe_mount, serve_daemon
from mount_service import DaemonError, run_relay_probe
from windows_install import InstallFailure, autostart, install, uninstall, login_bootstrap


_EXIT_CODES = {
    "config_required": 3, "invalid_config": 3,
    "unsupported_platform": 4, "mount_dependency": 4,
    "drive_conflict": 5, "port_unavailable": 5,
    "busy": 6, "session_mismatch": 6, "webdav_draining": 6,
    "startup_timeout": 7, "shutdown_timeout": 7, "unresponsive": 7, "request_expired": 7,
    "operation_pending": 7, "relay_timeout": 7, "relay_unavailable": 8,
}

def cli_main(argv: list[str] | None = None) -> int:
    argv = sys.argv[1:] if argv is None else argv
    if not argv:
        from tui import McclaudeApp

        McclaudeApp().run()
        return 0
    if argv == ["_check_relay"]:
        return run_relay_probe()
    if argv and argv[0] == "_serve":
        try:
            return serve_daemon(float(argv[1]) if len(argv) == 2 else None)
        except Exception:
            print("Could not start the McClaude daemon.", file=sys.stderr)
            return 1
    if argv == ["_login"]:
        return 0 if login_bootstrap()["ok"] else 1
    parser = argparse.ArgumentParser(prog="mcclaude", description="Manage the McClaude background daemon and mounted server files.")
    commands = parser.add_subparsers(dest="command", required=True)
    control = commands.add_parser("daemon", help="Manage the background daemon")
    control.add_argument("action", choices=("start", "status", "stop"))
    control.add_argument("--json", action="store_true", help="Print machine-readable status")
    commands.add_parser("mount", help="Mount or refresh the drive").add_argument("--json", action="store_true")
    commands.add_parser("unmount", help="Unmount the drive").add_argument("--json", action="store_true")
    commands.add_parser("tui", help="Open the dashboard")
    installation = commands.add_parser("install", help="Install for this Windows user")
    choice = installation.add_mutually_exclusive_group()
    choice.add_argument("--autostart", action="store_true", help="Start daemon and mount at login")
    choice.add_argument("--no-autostart", action="store_true", help="Do not create a login task")
    installation.add_argument("--json", action="store_true")
    removal = commands.add_parser("uninstall", help="Remove the per-user installation")
    removal.add_argument("--stop", action="store_true", help="Compatibility flag; uninstall always stops and unmounts")
    removal.add_argument("--purge-config", action="store_true", help="Also delete saved settings")
    removal.add_argument("--json", action="store_true")
    startup = commands.add_parser("autostart", help="Manage login startup")
    startup.add_argument("action", choices=("enable", "disable", "status"))
    startup.add_argument("--json", action="store_true")
    args = parser.parse_args(argv)
    if args.command == "tui":
        from tui import McclaudeApp

        McclaudeApp().run()
        return 0
    if args.command in {"install", "uninstall", "autostart"}:
        try:
            if args.command == "install":
                if args.autostart:
                    enabled = True
                elif args.no_autostart:
                    enabled = False
                elif sys.stdin.isatty():
                    answer = input("Start daemon and mount at Windows login? [Y/n] ").strip().lower()
                    enabled = answer not in {"n", "no"}
                else:
                    enabled = True
                result = install(enable_autostart=enabled)
            elif args.command == "uninstall":
                if args.purge_config and sys.stdin.isatty():
                    if input("Delete saved McClaude settings and credentials? Type DELETE: ").strip() != "DELETE":
                        raise InstallFailure("cancelled", "Configuration purge was cancelled.")
                result = uninstall(stop=args.stop, purge=args.purge_config)
            else:
                result = autostart(args.action)
        except (InstallFailure, ConfigError, DaemonError) as exc:
            result = {"ok": False, "code": exc.code, "message": str(exc)}
        except Exception:
            result = {"ok": False, "code": "install_failed", "message": "McClaude could not change the installation. Check permissions and retry."}
        if args.json:
            print(json.dumps(result, sort_keys=True))
        else:
            print(result.get("message", f"McClaude {result['code']}.") , file=sys.stdout if result["ok"] else sys.stderr)
        return 0 if result["ok"] else _EXIT_CODES.get(result["code"], 1)
    commands_by_action = {
        "start": daemon_start, "status": daemon_status, "stop": daemon_stop,
        "mount": daemon_mount, "unmount": daemon_unmount,
    }
    try:
        result = commands_by_action[args.action if args.command == "daemon" else args.command]()
        if fault := result.get("config_error"):
            result = {**result, **fault, "ok": False}
    except (ConfigError, DaemonError) as exc:
        result = {**getattr(exc, "state", {}), "ok": False, "code": exc.code, "message": str(exc)}
    except OSError:
        result = {"ok": False, "code": "data_access", "message": "Could not access the McClaude data directory or launch the daemon."}
    if args.json:
        print(json.dumps(result, sort_keys=True))
    elif result["ok"]:
        pid = f" (PID {result['pid']})" if result["pid"] else ""
        print(f"McClaude daemon {result['daemon']}{pid}. {describe_mount(result)}.")
    else:
        partial = f" {describe_mount(result)}." if result.get("mount") else ""
        print(f"McClaude {result['code']}: {result['message']}{partial}", file=sys.stderr)
    return 0 if result["ok"] else _EXIT_CODES.get(result["code"], 1)


if __name__ == "__main__":
    raise SystemExit(cli_main())
