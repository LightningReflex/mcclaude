# McClaude

Let Claude Code or Codex develop on a live Minecraft server.

McClaude gives your agent access to the server console through MCP. You can also mount the server files locally, so the agent can edit a Skript, reload it and read the errors itself.

> My shop opens fine but clicking the sword does nothing. Check the menu I have open, fix shops.sk and reload just that file.

## Building with WorldEdit

I drew two lines across a screenshot and sent it to Codex.

> can we bridge this

| My screenshot | Shepherd’s Crossing |
| --- | --- |
| [![Two red lines marking the proposed crossing between the mountains](readme/bridge-sketch.png)](readme/bridge-sketch.png) | [![The finished suspension bridge between the two ridges](gallery/shepherds-crossing.jpg)](gallery/shepherds-crossing.jpg) |

The finished bridge is four blocks wide and joins the trails on either side. It took another pass to get the supports all the way down into the rock.

The valley eventually grew into a 2,048 × 2,048 map. We used McClaude with GPT-6.3 Astra (High) and FastAsyncWorldEdit (FAWE) 2.16.3.

| The Crown | The full map at midnight |
| --- | --- |
| [![Cherry trees lining the road to the castle](gallery/the-crown.jpg)](gallery/the-crown.jpg) | [![The original valley, fjords, Highlands and capital lit up at midnight](gallery/minecraft-midnight.png)](gallery/minecraft-midnight.png) |

[View all 11 screenshots](gallery/README.md)

*Minecraft Java Edition 26.3 with Complementary Reimagined r5.9.3 shaders.*

The agent uses **BlueMap** to see what it’s building. You’ll need BlueMap configured for `capture_world_view`, which returns a PNG from the map.

## Architecture

```text
MCP server      --- HTTPS ---> Relay <--- WSS --- Paper plugin
                                 ^
Drive client    --- HTTPS -------+
```

Claude Code or Codex starts the MCP server on your computer. The drive client handles file requests for the mounted drive. The Paper plugin opens the connection to the relay, so you can keep the Minecraft console off the public internet.

### Security

McClaude encrypts commands, file contents and replies end to end with AES-256-GCM. The relay uses a SHA-256 hash to route traffic and never receives the encryption key.

## Quick start

If someone else hosts your server, ask them for the relay URL and server token. Keep the token private. Anyone with it can run console commands.

### Windows

Install Node.js 20+ and 64-bit Python 3.12, 3.13 or 3.14. Keep `mcclaude.py`, `requirements.txt` and `locks/` together. Run these commands in PowerShell from that folder.

```powershell
python -m pip install -r requirements.txt
python mcclaude.py install
```

1. Open a new terminal and run `mcclaude`.
2. Enter the relay URL and token. Select Claude Code, Codex or both, then choose **Connect**.
3. Restart your agent and ask it to list your servers.
4. To edit files, choose **Mount** and open `M:\<server-name>` in your editor.

### Linux and macOS

**Folder mounting is untested on both platforms.** Install Node.js 20+ and Python 3.10+ for the client. For mounting, install [rclone with mount support](https://rclone.org/commands/rclone_mount/) and FUSE. Linux needs `fusermount3` or `fusermount` and access to `/dev/fuse`. On macOS use [macFUSE](https://macfuse.github.io/) and the [official rclone binary](https://rclone.org/downloads/).

Run these commands from the portable client folder.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r requirements.txt
python mcclaude.py
```

Connect to the relay and choose **Mount**. Open `~/McClaude/<server-name>` in your editor. You can choose another empty folder in **Settings → Mount folder**. Unmount before changing it.

Close your files and confirm the server received your changes before disconnecting. **Quit** leaves the mount running. **Quit & Unmount** disconnects it.

## MCP tools

You can ask for what you want in plain English. These are the tools McClaude gives your agent.

### Server and console

> The server feels slow. Check the tick times and see if anything showed up in the console when I joined.

| Tool | What it does |
| --- | --- |
| `list_servers` | Lists the servers your token can access and returns their IDs. |
| `get_server_info` | Gets the server version, MOTD, player count and TPS. |
| `get_server_metrics` | Checks tick times, JVM memory usage, loaded chunks and entity counts by world when available. |
| `list_plugins` | Lists installed plugins, versions, dependencies and which ones are enabled. |
| `get_server_capabilities` | Reports which Skript, WorldEdit, FAWE and BlueMap features are available. |
| `read_console` | Reads recent console output, starting with the last 50 lines by default. |
| `tail_console` | Continues from a saved console position and reports gaps in the log. |
| `wait_for_console` | Waits for a matching log entry, such as a plugin error when you click an item. |
| `send_command` | Runs a command from the server console. Leave off the leading slash. |
| `send_command_as` | Runs a command as an online player, using their location and permissions. Only console output is captured. |

### Skript

> Which scripts are disabled? Check whether rewards.sk is actually running before changing anything.

| Tool | What it does |
| --- | --- |
| `list_skripts` | Compares the files on disk with the scripts Skript has loaded. |
| `reload_skript` | Loads or reloads one enabled file and returns any errors. |
| `enable_skript` | Removes the disabled filename prefix and loads the script. |
| `disable_skript` | Unloads the script and marks its file as disabled. |
| `skript_eval` | Runs a single effect or a batch of effects that share local variables. |
| `search_skript_syntax` | Looks up events, effects, conditions and expressions on SkriptHub. Works without a Minecraft server. |

The agent edits `.sk` and `.yml` files through its usual file tools on the mounted drive. Saving a script and reloading it are separate steps.

### Players and menus

> Open a three-row chest for me. I’ll put the items where I want them. When I’m done, turn it into a Skript menu.

You can close the design screen and reopen it with `/mcclaude gui`. The items are movable while you work on the layout.

| Tool | What it does |
| --- | --- |
| `get_player_info` | Checks a player’s location, health, game mode, equipment and effects. It can also read their inventory. |
| `get_open_inventory` | Reads the title, slots and items in the menu a player is looking at, including plugin menus. |
| `gui_open` | Starts a shared design session for a player. |
| `gui_read` | Reads the current layout and returns a receipt and, when available, a revision for editing. |
| `gui_acknowledge` | Marks a layout the agent has seen as the starting point for the next comparison. |
| `gui_diff` | Shows which slots have changed since that layout. |
| `gui_set` | Updates selected slots and checks the revision so a recent player edit won’t get overwritten. |
| `gui_close` | Ends the session and returns the finished layout for the agent to use in code. |

### WorldEdit and FAWE

> Check the slope behind the inn. Plan a path three blocks wide down to the road. Show me where it’ll go before you build it.

The agent can check the slope with `worldedit_analyze_region` and validate the path with `worldedit_preview_plan`. Once you’re happy with the route, it can run the plan and check the result when BlueMap updates.

| Tool | What it does |
| --- | --- |
| `worldedit_analyze_region` | Samples surface heights and materials in loaded chunks. |
| `worldedit_preview_plan` | Checks the proposed edits and returns a temporary plan ID without changing the world. |
| `worldedit_execute_plan` | Starts the approved plan and returns an operation ID. |
| `worldedit_operation_status` | Checks the progress or result of an operation. |
| `worldedit_cancel_operation` | Requests a stop. Check the status to confirm it stopped. |
| `worldedit_undo_operation` | Reverses a retained edit or redo. Stops if the blocks have changed since the operation. |
| `worldedit_redo_operation` | Reapplies an edit using the ID of the undo operation. |
| `worldedit_get_context` | Lists temporary clipboards and recent operations from this McClaude installation. |
| `worldedit_list_schematics` | Lists `.schem` files in the editor’s schematic folder. |
| `worldedit_load_schematic` | Loads an approved Sponge v3 schematic into a temporary clipboard. |
| `worldedit_save_schematic` | Saves a clipboard as a new Sponge v3 schematic and leaves existing files alone. |
| `capture_world_view` | Takes a BlueMap screenshot from a chosen angle or frames a recent edit. |

## Components

| Folder | What’s in it |
| --- | --- |
| `minecraft-plugin/` | The Java plugin that runs commands, reads the console and talks to other plugins. |
| `mcp-server/` | The TypeScript MCP server that gives Claude Code and Codex the tools above. |
| `intermediate-server/` | The Node.js relay between the client and the Minecraft plugin. |
| `user-client/` | The Python dashboard, command-line client and drive mount. |
| `build.py` | Builds the portable client in `dist/`. |

## Hosting your own server

### Start the relay

With Node.js 20+ installed, run these commands from the repository root.

```sh
npm install
npm start
```

The relay listens on port 3000 by default.

### Install the plugin

Build the plugin with Gradle and a Java 21 toolchain in a second terminal.

```sh
gradle -p minecraft-plugin shadowJar
```

Copy `minecraft-plugin/build/libs/McClaude.jar` into the `plugins/` folder on your Paper 1.21+ server. Start the server once to generate `plugins/McClaude/config.yml`.

For a local test, leave `server-url` at `ws://localhost:3000/ws/plugin`. In the dashboard, enter `http://localhost:3000` and the generated `server-token`. If you host the relay remotely, use its `wss://` plugin endpoint and the matching `https://` client URL.

Install Skript for the script tools. For building, use either FAWE 2.16.3 or WorldEdit 7.4.6. Configure BlueMap if you want the agent to take map screenshots.

### Build the client

Run `python build.py` from the repository root, then follow the [quick start](#quick-start) from the `dist/` folder.

See the [technical reference](docs/reference.md) for configuration, tool limits and development setup.

## Contributing

Issues and pull requests are welcome. If a plugin behaves differently on your server, include the Minecraft and plugin versions and a small example that reproduces it.

McClaude was built with help from Claude Code and Codex.

MIT licensed.
