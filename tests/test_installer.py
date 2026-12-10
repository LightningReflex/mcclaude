"""Agent registration tests: all writes are confined to temporary directories."""

import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import tomlkit

import client_test_env
import installer


class InstallerTests(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.codex = self.root / "custom codex home"
        self.claude = self.root / ".claude.json"
        for mock in (
            patch.object(installer, "CONFIG_DIR", self.root / "McClaude files"),
            patch.object(Path, "home", return_value=self.root),
            patch.dict(os.environ, {"CODEX_HOME": str(self.codex)}),
            patch.object(installer.shutil, "which", return_value="C:/Program Files/nodejs/node.exe"),
            patch.object(installer.install_mcp_server, "_embedded_js", "// embedded bundle\n", create=True),
        ):
            mock.start()
            self.addCleanup(mock.stop)

    def install(self, agents, token="test-token"):
        return installer.install_mcp_server(token, "https://relay.example", agents)

    def read_codex(self):
        return tomlkit.parse((self.codex / "config.toml").read_text(encoding="utf-8"))

    def test_claude_only_preserves_other_settings(self):
        original = {"theme": "dark", "mcpServers": {"other": {"command": "other"}}}
        self.claude.write_text(json.dumps(original), encoding="utf-8")
        self.assertTrue(self.install(["claude"])["claude"]["ok"])
        config = json.loads(self.claude.read_text(encoding="utf-8"))
        self.assertEqual(config["theme"], "dark")
        self.assertEqual(config["mcpServers"]["other"], original["mcpServers"]["other"])
        server = config["mcpServers"]["mcclaude"]
        self.assertEqual(server["type"], "stdio")
        self.assertEqual(server["env"]["MCCLAUDE_TOKEN"], "test-token")
        self.assertEqual(Path(server["args"][0]).suffix, ".mjs")
        self.assertFalse(self.codex.exists())

    def test_codex_only_preserves_comments_and_repeated_install_updates_credentials(self):
        self.codex.mkdir()
        path = self.codex / "config.toml"
        path.write_text('# Keep my preferences\nmodel = "my-model"\n'
                        '[mcp_servers.other]\ncommand = "other"\n'
                        '[mcp_servers.mcclaude]\ntool_timeout_sec = 90\n'
                        '[mcp_servers.mcclaude.env]\nEXTRA = "keep"\n', encoding="utf-8")
        installer.CONFIG_DIR.mkdir(parents=True, exist_ok=True)
        (installer.CONFIG_DIR / "mcp-ownership.json").write_text(json.dumps({
            "codex": tomlkit.parse(path.read_text(encoding="utf-8"))["mcp_servers"]["mcclaude"].unwrap(),
        }), encoding="utf-8")
        for token in ['first', 'quote"slash\\unicode-é\n']:
            self.assertTrue(self.install(["codex"], token)["codex"]["ok"])
            config = self.read_codex()
            self.assertEqual(config["model"], "my-model")
            self.assertEqual(config["mcp_servers"]["other"]["command"], "other")
            server = config["mcp_servers"]["mcclaude"]
            self.assertEqual(server["tool_timeout_sec"], 90)
            self.assertEqual(server["env"]["EXTRA"], "keep")
            self.assertEqual(server["env"]["MCCLAUDE_TOKEN"], token)
            self.assertIn("# Keep my preferences", path.read_text(encoding="utf-8"))
            self.assertEqual(server["args"], [str(installer._get_mcp_js_path())])
        self.assertFalse(self.claude.exists())

    def test_both_use_same_bundle(self):
        results = self.install(["claude", "codex"])
        self.assertTrue(all(result["ok"] for result in results.values()))
        claude = json.loads(self.claude.read_text(encoding="utf-8"))["mcpServers"]["mcclaude"]
        codex = self.read_codex()["mcp_servers"]["mcclaude"]
        self.assertEqual(claude["args"], codex["args"])
        self.assertEqual(claude["env"], codex["env"])
        self.assertEqual(installer._get_mcp_js_path().read_bytes(), b"// embedded bundle\n")

    def test_registration_repair_preserves_private_operation_identity(self):
        self.assertTrue(self.install(["claude"])["claude"]["ok"])
        path = installer.CONFIG_DIR / "mcp-operation-identity.json"
        original = path.read_bytes()
        seed = json.loads(original)["seed"]
        self.assertRegex(seed, r"^[a-f0-9]{64}$")
        if os.name != "nt":
            self.assertEqual(path.stat().st_mode & 0o077, 0)
        self.assertTrue(self.install(["claude", "codex"], "updated-token")["codex"]["ok"])
        self.assertEqual(path.read_bytes(), original)
        for config in (self.claude, self.codex / "config.toml", installer.CONFIG_DIR / "mcp-ownership.json"):
            self.assertNotIn(seed, config.read_text(encoding="utf-8"))
        path.write_text('{"seed":"broken"}', encoding="utf-8")
        result = self.install(["claude"])["claude"]
        self.assertFalse(result["ok"])
        self.assertEqual(path.read_text(encoding="utf-8"), '{"seed":"broken"}')

    def test_broken_codex_config_does_not_block_claude_or_destroy_config(self):
        self.codex.mkdir()
        path = self.codex / "config.toml"
        broken = 'secret = "DO-NOT-PRINT\n'
        path.write_text(broken, encoding="utf-8")
        results = self.install(["claude", "codex"])
        self.assertTrue(results["claude"]["ok"])
        self.assertFalse(results["codex"]["ok"])
        self.assertNotIn("DO-NOT-PRINT", str(results))
        self.assertEqual(path.read_text(encoding="utf-8"), broken)

    def test_broken_claude_config_does_not_block_codex(self):
        self.claude.write_text("{broken", encoding="utf-8")
        results = self.install(["claude", "codex"])
        self.assertFalse(results["claude"]["ok"])
        self.assertTrue(results["codex"]["ok"])
        self.assertEqual(self.claude.read_text(), "{broken")

    def test_missing_node_does_not_write_config(self):
        with patch.object(installer.shutil, "which", return_value=None):
            results = self.install(["claude", "codex"])
        self.assertTrue(all(not result["ok"] for result in results.values()))
        self.assertFalse(self.claude.exists())
        self.assertFalse(self.codex.exists())

    def test_foreign_named_registration_is_never_overwritten(self):
        foreign = {"mcpServers": {"mcclaude": {"type": "stdio", "command": "foreign.exe",
                                                "args": ["other.js"], "env": {"USER": "keep"}}}}
        self.claude.write_text(json.dumps(foreign), encoding="utf-8")
        js = installer._get_mcp_js_path()
        js.parent.mkdir(parents=True, exist_ok=True)
        js.write_text("old bundle", encoding="utf-8")
        result = self.install(["claude"])
        self.assertFalse(result["claude"]["ok"])
        self.assertEqual(json.loads(self.claude.read_text()), foreign)
        self.assertEqual(js.read_text(encoding="utf-8"), "old bundle")

    def test_default_codex_home(self):
        with patch.dict(os.environ, {"CODEX_HOME": ""}):
            self.assertTrue(self.install(["codex"])["codex"]["ok"])
        self.assertTrue((self.root / ".codex" / "config.toml").is_file())

    def test_explicit_codex_home_overrides_inherited_ide_home(self):
        chosen = self.root / "standalone codex"
        results = installer.install_mcp_server("test", "https://relay.example", ["codex"], str(chosen))
        self.assertTrue(results["codex"]["ok"])
        self.assertEqual(results["codex"]["config_path"], str(chosen / "config.toml"))
        self.assertTrue((chosen / "config.toml").is_file())
        self.assertFalse(self.codex.exists())

    def test_registration_in_out_of_order_toml_tables(self):
        self.codex.mkdir()
        path = self.codex / "config.toml"
        path.write_text('[mcp_servers.one]\ncommand = "one"\n'
                        '[projects."C:/project"]\ntrust_level = "trusted"\n'
                        '[mcp_servers.two]\ncommand = "two"\n', encoding="utf-8")
        self.assertTrue(self.install(["codex"])["codex"]["ok"])
        self.assertEqual(self.read_codex()["mcp_servers"]["mcclaude"]["env"]["MCCLAUDE_TOKEN"], "test-token")
        self.assertEqual(self.read_codex()["projects"]["C:/project"]["trust_level"], "trusted")

    def test_legacy_selection_and_validation(self):
        self.assertEqual(installer.selected_agents({"token": "existing"}), ["claude"])
        self.assertEqual(installer.selected_agents({"agents": ["codex"]}), ["codex"])
        for agents in ([], ["unsupported"]):
            with self.assertRaises(ValueError):
                self.install(agents)


if __name__ == "__main__":
    unittest.main()
