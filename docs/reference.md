# McClaude reference

Let Claude Code or Codex develop on a live Minecraft server.

[Folder mounting on Linux and macOS](#mounting-a-folder) is **untested**.

## Install for one Windows user

From a portable release (`dist/mcclaude.py` with `dist/requirements.txt` and `dist/locks/`) or
the source checkout, run `python dist/mcclaude.py install` or
`python user-client/cli.py install`. The source command builds the portable bundle first. Installation
places an independent Python environment, release bundle, and `mcclaude.cmd`
under `%LOCALAPPDATA%\McClaude`. Each SHA-256 release directory contains its
own private venv, bundle, hashed dependency lock, and integrity manifest;
`current.json` selects the active release after verification. A separate
stable bootstrap venv contains no McClaude dependencies. The current user's PATH gains only that bin
directory, so new shells can run `mcclaude`. Restart the shell after installing.

When upgrading a running installation, McClaude records the authenticated
daemon and mount state, stages the new release, stops the old daemon, switches
`current.json`, and starts the new release. It remounts when the previous drive
was mounted and verifies the daemon's reported release digest. A failed cutover
restores the old pointer and attempts to restart and remount the old release.
An incomplete rollback is reported explicitly for manual recovery.

Interactive installation asks **Start daemon and mount at Windows login?** and
defaults to yes. For scripts, use `install --autostart` or
`install --no-autostart`; the default without a terminal is yes.
`mcclaude autostart enable|disable|status` manages the same per-user task, and Settings has a
matching toggle. The task runs the stable `pythonw.exe` launcher with `_login`
and only reads credentials from the protected saved settings. It makes one
bounded mount attempt per login; if the relay is unavailable, the next login
or a manual `mcclaude mount` retries. `mcclaude` and `mcclaude tui` open the
dashboard on demand. Closing it leaves the daemon and drive running;
**Quit & Unmount** stops both.

`mcclaude uninstall` first stops the daemon and unmounts, then removes owned
MCP registrations, task, PATH entry, shim, runtime, and releases while preserving
saved settings. The old `--stop` flag remains accepted; stopping is now always
required. Close other installed TUIs before uninstalling. When invoked through
the installed command, final file cleanup runs just after that command exits;
`uninstall_pending` reports this handoff. Add `--purge-config`
to delete saved settings as well. A foreign
task using McClaude's task name is never replaced or removed.

Installer transactions are recorded in the protected roaming McClaude config
directory. A crash during integration changes is rolled back on the next
install or uninstall; a crash during final file cleanup is resumed from an
owned tombstone. Journal paths and release names are validated before recovery;
protected proofs under the roaming config's `transactions/` directory record
the exact owned target, transaction ID, digest, and directory identity. The
proof stays outside the tree being removed, so cleanup can retry after a
partial deletion. Proofs are removed after the target is absent and the
transaction is finalized.
Previously existing inactive releases remain available after rollback.
`autostart status` reports pending cleanup. MCP registrations
are checked against the exact prior owned entry, including command, arguments,
and environment. A legacy registration is adopted only if it matches the
saved credentials, a known McClaude bundle, and the current canonical Node
executable. Codex's optional `enabled = true` is accepted and recorded as part
of that exact registration; `enabled = false` requires you to enable the entry
explicitly in Codex before adoption. Later changes to `enabled`, command,
arguments, or environment cause install and uninstall to refuse that entry.
PATH entries present before
installation remain untouched; duplicate or reordered owned entries require
manual review. Windows Task Scheduler has no compare-and-delete operation, so
a same-user task replacement in the final instant after the ownership reread
remains a residual race; the private random task identity and per-user mutex
reduce that window.

Windows release locks support 64-bit CPython 3.12, 3.13, and 3.14. To update
them, use `pip download --no-cache-dir --only-binary=:all:` with
`--platform win_amd64 --implementation cp`, matching `--python-version` and
`--abi`, and `-r dist/requirements.txt` into separate `cp312`, `cp313`, and
`cp314` folders. Run `python tools/generate_windows_lock.py <parent-folder>`;
review and commit the resulting exact versions and SHA-256 wheel hashes in
`locks/`, then run `python build.py`. The installer uses `pip --require-hashes`
and refuses unsupported interpreters, missing locks, and mismatched releases.

McClaude bridges Claude Code or Codex and a running Minecraft server so your agent can read the console, run commands, and edit plugin files like Skript scripts in real time, without ever leaving the IDE. Install the integration in either agent or both, then use whichever you prefer.

## What your agent can do

| Tool | Purpose |
|------|---------|
| `list_servers` | Get all servers reachable with the current token |
| `read_console` | Read recent console output (50 lines by default) |
| `tail_console` | Read ordered console entries after a sequence cursor |
| `wait_for_console` | Wait for matching console entries or a retention gap |
| `send_command` | Execute a server command as console (no leading slash) |
| `send_command_as` | Execute a command as a specific online player (proper sender, captures console output — chat-only output is not captured) |
| `get_server_info` | Live TPS, MOTD, player count, version |
| `get_server_metrics` | Read bounded tick, JVM, player, plugin, and per-world metrics |
| `list_plugins` | Installed plugins with versions |
| `get_player_info` | Player details: health, location, gamemode, armor, effects (optional full inventory; optional `styled` for `&`-coded names/lore) |
| `get_open_inventory` | Read the GUI/inventory a player currently has open (slots, items, title) — useful for verifying custom GUIs without screenshots |
| `gui_open` | Open a collaborative GUI design canvas for a player (free item movement). Supports all inventory types: chest, hopper, anvil, furnace, workbench, etc. Session persists when closed — reopen with `/mcclaude gui` |
| `gui_read` | Read the layout and receive a diff receipt and, when available, a write revision |
| `gui_acknowledge` | Confirm a received read receipt to refresh your diff baseline |
| `gui_diff` | Compare the current design layout with your last acknowledged read |
| `gui_set` | Set specific slots incrementally using the expected write revision |
| `gui_close` | End design session, return final layout for conversion to code |
| `get_server_capabilities` | Check Skript, WorldEdit/FAWE and optional BlueMap capability and reasons |
| `worldedit_operation_status` | Read a retained operation owned by this McClaude installation |
| `worldedit_cancel_operation` | Request stop for an operation owned by this McClaude installation |
| `worldedit_preview_plan` | Validate bounded build steps and get an expiring plan ID |
| `worldedit_analyze_region` | Sample loaded region surface heights and materials |
| `capture_world_view` | Capture an optional private BlueMap view as a PNG |
| `worldedit_execute_plan` | Admit a preview for execution and get an operation ID |
| `worldedit_undo_operation` | Undo a retained edit or redo, with block state conflict checks |
| `worldedit_redo_operation` | Reverse a retained undo by its operation ID |
| `worldedit_get_context` | Inspect installation-owned clipboards and recent operation metadata |
| `worldedit_list_schematics` | List bounded metadata from the editor's configured schematic directory |
| `worldedit_load_schematic` | Load an approved file into a temporary clipboard and return an operation ID |
| `worldedit_save_schematic` | Save an approved new file by clipboard ID and return an operation ID |
| `list_skripts` | Compare files in Skript's scripts tree with Skript's live registry |
| `reload_skript` | Load or reload one enabled script and return its diagnostics |
| `enable_skript` | Remove a script's disabled filename prefix and load it |
| `disable_skript` | Add a script's disabled filename prefix and unload it, or unload a missing script |
| `skript_eval` | Run Skript effect(s) — single (`code`) or batch (`codes` array, local variables persist across the batch). Validates no unquoted newlines before sending. Captures `send`/`broadcast` output directly (Skript only) |
| `search_skript_syntax` | Query SkriptHub for Skript syntax (no server needed) |

In addition to these tools, the client can mount the server files as a Windows drive or a folder on Linux and macOS, so your agent reads and edits plugin files (`.sk`, `.yml`, etc.) using local file or shell tools. The drive root and each server's mounted root expose virtual, read-only `CLAUDE.md` and `AGENTS.md` files with equivalent guidance. Server instructions describe installed plugins (Skript, skript-reflect, skript-gui, Citizens, PlaceholderAPI, TAB, FancyHolograms, LuckPerms, Vault, etc.) and how to work with them. These generated files take precedence over same-named remote files at those roots; the remote files are not modified.

### Console observation

Both tools take a `server` ID from `list_servers`. They accept an optional nonnegative safe integer `cursor` (default 0), `stream_id`, and integer `limit` (1–100, default 50). Use the previous response's `next_cursor` and `stream_id` to resume. The cursor is exclusive. Filters accept `contains` (a literal substring of the message, 1–128 characters, using default Unicode 17.0 simple case folding) and `level` (exactly `TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`, or `FATAL`). Regex is unsupported.

- Entries have a stable `sequence`, `timestamp_ms` in Unix milliseconds, `level`, `logger`, `message`, `kind` (`message` or `exception`), and `text_truncated`. The plugin retains 500 entries, each with a message of at most 8,192 UTF-16 code units.
- Results include `oldest_sequence`, `newest_sequence`, `next_cursor`, `has_more`, `gap`, and `response_truncated`. A gap gives the inclusive missing `from_sequence` and `to_sequence` and the number `missed`. The cursor advances over filtered-out entries, including during a wait. `has_more` means unscanned entries remain. When the 512 KiB response budget cuts a page short, `response_truncated` is true and `next_cursor` resumes after the last delivered entry. An empty stream returns cursor 0 with null bounds and gap.
- Capture continues while the plugin is enabled, including during relay disconnects. Relay recovery and `/mcclaude reload` preserve the stream and cursor. A fresh plugin instance starts a new stream, and reaching the safe integer limit rotates the stream before the next entry. If the stream ID differs or the cursor is ahead of the stream, the tool returns `console_cursor_unavailable` and the current stream ID. Resume from 0 to read the new stream. An older plugin that lacks these tools returns `console_capability_unavailable` through the MCP server.
- If Paper re-enables a previously disabled McClaude instance, McClaude reports an offline, restart-required state and leaves the relay disconnected. Paper can close the old classloader archive during disable. Restart the server to reconnect with a fresh instance. Use `/mcclaude reload` for configuration changes on a running instance.
- Closing a relay connection cancels the HTTP upgrade or established socket and drains its dispatcher for up to 1.75 seconds. A failed drain is logged and a configuration reload leaves McClaude offline until restart. Actual disable also retires McClaude's Skript observation before releasing the plugin. A native load that has started can still finish independently, so a client disconnect leaves its outcome uncertain. Paper controls classloader closure if a worker fails to quiesce inside the teardown budget.
- `wait_for_console` also accepts integer `timeout_ms` (0–20,000, default 10,000). It returns `ready` on a match or a retention gap, or `timeout` with the scanned cursor. The plugin allows up to 16 pending waits per server and four per MCP instance. Direct callers without a client identity share four slots. An updated relay forwards abandoned requests by opaque request ID to plugins that advertise cancellation support. A plugin disconnect, disable, or stop cancels pending waits.
- `read_console` keeps its formatted `lines` and retained count `total`. A clipped line or response includes a text marker. Both command tools add `request_id`, `response_truncated`, and `console_range` to their existing response. The range gives the stream ID, exclusive `start_cursor`, inclusive `end_cursor`, and any retention gap. It covers the dispatch and the following five server ticks for console commands or one tick for player commands, and can include unrelated server or addon logs. A boundary rotation marks `stream_reset` and reports the retained interval from the new stream. The byte budget keeps the newest output and reports any omissions independently of the range. The legacy `success` field indicates a handled response. Dispatch failures appear in `output`. Output emitted later or sent directly to a player's chat may be absent. Use the structured Skript runtime tools to determine Skript outcomes.
- Both encrypted and legacy plaintext responses preserve explicit JSON null fields. The plugin checks the JSON byte budget against the send queue before encoding the reply. A payload that exceeds the budget returns `rpc_response_too_large` using reserved queue space, when available. Invalid UTF-16 in a payload returns `rpc_response_encoding_invalid`. These errors can arrive after command execution, so verify server state before repeating an operation.
- An updated relay keeps the first connected instance for a given server identity. That plugin instance can replace its own connection during reload. The relay retires the old socket and fails its pending requests before routing to the replacement. Such failures can arrive after command execution. A different current plugin with the same identity receives a terminal conflict and needs an explicit reconnect after the owner disconnects. Older plugins can retry in the background without displacing the owner.

### GUI snapshots and conflicts

1. Use `gui_open` with an online player. Keep the returned `session_id` if you want to detect a replacement even after reconnecting.
2. Use `gui_read` with that player, then pass the returned `read_receipt` to `gui_acknowledge` with the same `server` and `player`. The acknowledgement makes that snapshot your comparison baseline.
3. Use `gui_diff` with `server`, `player`, and optionally `session_id`. Repeat it against the same baseline, or read and acknowledge again to refresh.
4. To edit, pass a delivered `write_revision` from `gui_read`, `gui_open`, or a successful `gui_set` as `expected_revision` in `gui_set`. A stale token returns `conflict: true` and the current layout. A blocked or conflicting write needs a fresh read. Reading, enqueueing, or cancelling a reply never authorizes an edit on the consumer's behalf.

- A complete comparison has `comparison_complete: true` and status `changed` or `unchanged`. It includes the current `session_id` and `version`, plus `baseline_version`. The slot arrays are sorted by zero-based index. An empty slot is JSON null. `unrepresented_change: true` means the known item changed while the returned before and after fields are equal.
- A partial comparison has status `comparison_unavailable`, `comparison_complete: false`, and `unavailable_slots` with a reason for every unverified slot. The other arrays still show verifiable changes. Outside metadata that cannot match a bounded item is reported with material, amount, and `item_metadata_unverified`. A partial read can serve as a diff baseline and returns a null write revision. A write with any unverified current slot returns `gui_comparison_unavailable`. Simplify those items in-game and read again.
- The plugin compares vanilla defaults and McClaude-built metadata variants through Paper's item equality against a bounded reference item. Input supports 54 slots, up to 16 item nodes and depth three per slot, and up to 64 distinct metadata variants per design. A text field is capped at 512 UTF-16 code units and the aggregate text per root item at 2,048. Optional fields include `book_title`, `book_author`, and `book_pages` for a written book, `container_items` for a shulker box, and `custom_data` for short keys and string values in the `mcclaude` namespace. Each item projection is capped at 1 KiB of compact UTF-8 JSON, including its amount and any slot index. Larger projections keep material, amount, and any slot index with `details_truncated: true`.
- A slot's `source` is `agent` for changes during `gui_set`, `player_interaction` when an event identifies the slot and the observed value matches the expected result, `unknown` for other detected changes, or `mixed` when more than one category was observed. The plugin samples before the event and again before vanilla applies it, so existing and unrelated plugin changes remain unknown. `player_interaction_since_baseline` covers interactions that leave the layout unchanged. Unverified slots carry only comparison reasons.
- When the active session ID differs from the reference, the result is `session_reset`. With a reference and no active session, it is `session_closed`, with an `end_reason` when retained. An active session without a baseline returns `no_snapshot`. Without a reference or active design, the result is `no_session` or `player_offline`. `reference_session_id` identifies the explicit or last observed comparison session. Closing the inventory window keeps the design alive for `/mcclaude gui`. `gui_close` and player disconnect end the design.
- The plugin retains up to 128 observer/player records scoped to the relay connection and MCP instance. Each record can hold the latest pending read and the confirmed baseline. Offers and baselines expire after ten minutes. A newer read replaces an unacknowledged receipt. Ending the design releases both snapshots and keeps temporary session metadata. Graceful MCP shutdown closes confirmed observers and servers that might have queued a first read whose response was lost. Relay disconnect and plugin disable also clear the relevant records. Abrupt MCP exits fall back to lease expiry.
- Deploy the feature-4 plugin and the updated MCP/client together for GUI writes. The updated plugin accepts legacy open, read, and close calls. A write lacking `expected_revision` returns `success: false` and an `error` object with `code: "gui_revision_required"`, `required_field: "expected_revision"`, `client_upgrade_required: true`, and a message explaining how to upgrade and pass a revision.
- An older plugin keeps its legacy `gui_open`, `gui_read`, `gui_set`, and `gui_close` workflow. Omit `expected_revision` when calling `gui_set` on an older plugin. Checked calls to older plugins return `gui_set_capability_unavailable`. A pre-receipt plugin also returns `gui_diff_capability_unavailable` and `gui_acknowledge_capability_unavailable` through the new MCP server.

### Server metrics

Call `get_server_metrics` with a `server` ID. It returns a read-only snapshot with a UTC `captured_at` timestamp.

| Section | Fields and units |
|---|---|
| `server` | Server implementation name, version, Bukkit version, and Minecraft version |
| `tick` | Paper TPS in ticks per second over one, five, and fifteen minutes. `mspt` is Paper's average milliseconds per tick |
| `jvm` | JVM process uptime in milliseconds, Java version and vendor, VM name and version, and available logical processors |
| `jvm.heap` | Used, committed, and maximum JVM heap in bytes |
| `jvm.threads` | Live, daemon, and peak platform-thread counts from the JVM |
| `jvm.gc` | Up to 16 JVM collectors, each with a lifetime collection count and approximate cumulative collection time in milliseconds |
| `players`, `plugins` | Online and maximum player counts, plus enabled and total installed plugin counts |
| `worlds` | World ID, name, environment, loaded chunk count, player count, and entity-count availability |

- `world_offset` defaults to 0. `world_limit` defaults to 16 and accepts integers from 1 to 64. Use `next_offset` to request the next page. `total`, `offset`, `limit`, `returned`, and `truncated` describe each page. World order follows the server's live world list and can change between calls.
- An unavailable measurement is JSON null. Its containing object gives a reason under `unavailable`. Paper's public entity-count method iterates all loaded entities on the server thread, so `worlds.items[].entities` is null with reason `no_bounded_entity_count_api`. Metrics use Paper's chunk and player counters and do not enumerate players or entities, load chunks, or read JVM arguments, environment variables, or file paths.
- Server counters are collected on the server thread. The snapshot takes Bukkit's installed-plugin and loaded-world lists, counts enabled plugins, and reads counters for the requested world page. JVM counters are collected on the RPC thread after admission, so the two samples can differ slightly in time. Each plugin relay client allows four concurrent samples and replies with `metrics_busy` beyond that limit. A sample that misses the five-second server-thread deadline returns `metrics_timeout`. Relay cancellation, socket retirement, and timeout retire pending captures and cancel queued server work. Successful snapshots are capped at 96 KiB before encryption.
- Older plugins return `metrics_capability_unavailable`. `get_server_info` keeps its original fields and remains available to older clients.

### Skript runtime tools

The four script-management tools require Skript **2.17.2**. All five tools take a `server` ID from `list_servers`. The three mutation tools also take a `path` relative to the Skript scripts folder, including its `.sk` extension. Use the logical `path` from `list_skripts`, for example `quests/daily.sk` even when its physical filename is `quests/-daily.sk`.

- `get_server_capabilities` returns the detected and supported Skript versions, availability and reason codes for each tool, and the active Skript operation while one is in progress.
- Capability responses keep the original Skript fields and add `schema_version: 2` with `features.worldedit` and `features.rendering`. WorldEdit reports FAWE or standalone WorldEdit detection, tested version and linkage status, loaded worlds (up to 16), resource limits, and implemented tool and node availability. Old plugins receive explicit `worldedit_capability_unavailable` and `rendering_capability_unavailable` sections through a new MCP server.
- `worldedit.enabled` is the global backend toggle and defaults to `true`. Capability reporting and authenticated status/cancel remain callable so existing operations can be reconciled. `worldedit.version-policy` defaults to `tested-only` for FAWE 2.16.3 or standalone WorldEdit 7.4.6. `compatible-api` accepts a newer patch release on the same major/minor API line after linkage succeeds and reports `support_status: untested`; plan editing requires a tested editor release on Minecraft 26.3. The default world policy allows all loaded worlds. Explicit cuboids must fit within world height and border and their chunks must already be loaded.
- The version policy accepts stable `major.minor.patch` versions and the metadata formats in the Bukkit releases: FAWE `+<7 lowercase hex digits>` and WorldEdit `+<build number>-<7 lowercase hex digits>`. Prereleases and extra version components are unsupported.
- FAWE declares Bukkit `provides: [WorldEdit]`, so its alias resolves to the same plugin instance. Purpur can hide a distinct WorldEdit jar from the loaded plugin registry. McClaude scans top-level plugin jar descriptions on a worker during enable and `/mcclaude reload`. The capability reports `inventory_refreshed_at` in UTC, or `null` while the refresh is pending. A pending scan, unreadable jar or broken link returns `worldedit_jar_inventory_unavailable`. The scan inspects at most 4,096 directory entries and 512 jar candidates, with limits of 256 MiB per archive and 64 KiB per description. Restart the server after changing installed jars so the loaded registry and physical inventory agree.
- BlueMap detection is independent of WorldEdit. Plugin presence and API readiness come from the server. The MCP process reports the status of its separately configured private browser renderer. Absence yields `bluemap_not_installed` and an optional recommendation. McClaude leaves installation and webserver settings to the operator.
- The plugin compiles against pinned FAWE 2.16.3 Core/Bukkit artifacts from Maven Central, standalone WorldEdit 7.4.6 Core/Bukkit artifacts from EngineHub in a resolution-only compatibility configuration, and BlueMap API 2.7.8 from BlueColored. The BlueMap 2.8.x artifact requires Java 25; the 2.7.8 public probe API keeps the existing Java 21 build while Blogs runs Java 25. These are `compileOnly`/resolution-only: the McClaude production jar contains none of their classes. FAWE replaces WorldEdit and must be deployed alone. FAWE and WorldEdit are GPLv3; review obligations of linking and distributing McClaude with either API before distributing this integration. [FAWE releases](https://github.com/IntellectualSites/FastAsyncWorldEdit/releases/tag/2.16.3), [FAWE installation](https://github.com/IntellectualSites/documentation/blob/main/fastasyncworldedit/installation/installation.md), [WorldEdit 7.4.6](https://hangar.papermc.io/EngineHub/WorldEdit/versions/7.4.6), [BlueMap API](https://github.com/BlueMap-Minecraft/BlueMapAPI).

#### WorldEdit operation identity and lifecycle

- The installer provisions a private Ed25519 seed beside the MCP bundle. Claude and Codex share the identity when they use the same installed bundle. Registration updates and credential changes preserve it. Put development fixtures in a private file and set `MCCLAUDE_OPERATION_IDENTITY_FILE` to its path. Keep the identity file private and backed up if it is needed to recover ownership. A missing or unreadable seed disables these two MCP tools until registration repair. Legacy RPCs still use their existing authentication.
- Each operation RPC signs a protocol marker, locally derived server ID, action, operation ID, timestamp and nonce. The plugin verifies the signature and uses the public key's SHA-256 fingerprint as the owner. It accepts a 60-second request age and five seconds of future clock skew, with a bounded 4,096-entry replay cache held across transport reconnects. The shared server token remains the access gate. The relay forwards the signed request; its request ID and caller labels cannot confer ownership. Replies use existing transport trust and echo a nonce for request correlation. The protocol is not a new confidentiality boundary against holders of the shared transport credential or administrators.
- `worldedit_operation_status` and `worldedit_cancel_operation` take `server` and `operation_id`. Unknown, expired and foreign IDs in the current lifetime return the same not-found error. IDs carry a server lifetime epoch. After restart, a prior epoch returns `worldedit_operation_epoch_unavailable` because its outcome cannot be recovered. Relay disconnect, HTTP timeout and configuration reload leave the registry intact. The same installation can use a fresh signed status request after reconnect.
- The registry retains up to 256 records, keeping terminal records for 15 minutes. A retained idempotency key is scoped to its owner and bound to the validated request digest. A different payload cannot reuse it. Admission reserves concurrency until terminal quiescence. Stop requests for claimed work are cooperative. A timeout or cancel request alone leaves `quiesced: false`; an executor can still report completion. A terminal cancellation means work was prevented from starting or the executor confirmed it stopped. Neither result promises rollback. Plugin disable closes admission and requests stop for outstanding work.
- Plan RPCs use protocol v2 and sign the digest of the exact JSON payload as well as action, server, timestamp, and nonce. The plugin strictly parses that signed JSON and derives the admission digest from the validated plan or history, target, action, and current policy. A preview admits one operation. Admission consumes it; a different key requires a new preview. An identical signed retry with a fresh nonce and the same idempotency key returns the retained operation after consumption or expiry. Do not retry an uncertain start with a new key.

#### WorldEdit build plans

1. Read `get_server_capabilities` and choose a loaded world UUID. Plan steps contain `type` (`set` or `replace`), inclusive `bounds: {min:[x,y,z],max:[x,y,z]}` and `pattern`. A `replace` also requires a `mask`.
2. Preview the plan. The preview validates the editor, composed nodes, bounds and loaded chunks, without sampling editable block contents. It reports affected bounds, read bounds, deduplicated chunk count, expanded steps and upper bounds on visits, work and write attempts. Overlaps count toward visits and work. A write estimate includes candidates that could match, even if they already have the desired state. The signed preview belongs to its installation, exact world instance, editor, policy revision and server lifetime. An optional 32-bit plan `seed` is XORed with explicit noise, palette and spread seeds. The default is zero. Up to 32 previews can remain available for 120 seconds. An admitted job keeps its immutable resources until it finishes.
3. Execute by `plan_id` and `idempotency_key` and poll status. The server allows at most 8 steps, 64 blocks per axis, 64 unique loaded chunks, and 32,768 block visits or the lower configured `worldedit.max-operation-volume`. Composed node work is capped at 524,288 units and limited by depth and node count. A request is capped at 16 KiB. Admission uses `worldedit.max-concurrent-operations` (default 1, range 1–8) and one active job per world. Timeouts run from admission (250–120,000 ms, default 30,000).
4. Undo takes the original edit or redo `operation_id`. Redo takes the undo operation's ID. Each is a new operation with its own idempotency key. A full state check precedes the inverse; the executor rechecks each batch before placement. A detected conflict during placement can leave a partial inverse. The source history is consumed if verified inverse changes were applied. The inverse then has its own history for the changes actually applied.

##### Shapes, modules and connection states

- Use `shape` with a strict `shape` node, `fill` and `pattern`, plus an optional `mask`. Cuboid, walls and floor take a cuboid `bounds`. Walls use its horizontal perimeter at every height. Floor uses its bottom plane. A sphere takes `center` and `radius`, and an ellipsoid takes `center` and `radii:[rx,ry,rz]`. Radii are integral 1–31. Cylinder, cone and square pyramid take `base`, `radius`, and `height`. The base point is the center of the bottom layer. A cone or pyramid tapers to a single block on its last layer. Using `fill:"shell"` selects blocks with at least one of their six neighbors outside the solid. Walls, floors and curves already produce thin structures and use `fill:"solid"`.
- A polyline takes 2–16 absolute `points:[x,y,z][]`. Each segment samples at even steps based on its largest coordinate span, rounding to the nearest block with ties toward increasing coordinates. A spline takes exactly three noncollinear points defining one quadratic Bézier with the middle point as its control. It uses exact rational arithmetic at both endpoints and at evenly spaced subdivisions. The subdivision count is twice the sum of the two control segment spans plus four. The samples may touch diagonally. A polygon takes 3–16 same-Y `vertices` forming a simple loop and a `height` of 1–64. Each layer contains its boundary and all integer block centers inside. Repeated vertices, consecutive collinear corners and touching or crossing non-adjacent edges are rejected.
- A `repeat` step uses the same fields as `paste`, plus a `count` of 2–8, a nonzero `stride:[dx,dy,dz]` (each component −127 to 127), and an `alternate_mirror`. Placement zero starts at `destination`. Even indexes use `mirror` and odd indexes use `alternate_mirror`, then both apply the chosen rotation. Later placements take precedence at overlapping cells they write. A schematic-derived clipboard requires the usual named paste approval before repeating it.
- Use `minecraft:snow_block` for solid snow caps or `minecraft:snow` with a string `layers` property from `"1"` to `"8"` on supported surfaces. Powder snow stays excluded.
- An optional final `connect` step takes `bounds` and distinct `families` from stairs, fences, panes, walls and gates. It uses the states present after earlier plan steps and includes pre-existing members one block outside the supplied bounds horizontally. It reads a second horizontal ring and one layer above, all inside the reported read bounds and preflighted loaded chunks. It derives stair corner states, four-direction fence and pane connections, low wall sides under air, and gate in-wall state. Include the fence runs and gates in this final pass after placing them. Full logs, wood, brick blocks and snow blocks provide solid connection faces. Unverified fence, pane or wall neighborhoods preserve their state. The pass deliberately excludes tall wall/top coverage, general redstone and other physics. Explicit block state properties remain in force unless the pass changes the selected connection property.
- A `door` step takes `base:[x,y,z]` and `block:{id,properties?}`. Door properties can specify `facing`, `hinge` and `open`. Both cells must be air with supported full-block footing. The server prepares matching lower and upper states together and writes them in a single batch. A placement failure can leave a verified partial door. Generic placement skips existing multipart door/bed cells. Beds remain unavailable because their block entities require protected tile state. Other tile entities, entities and biomes stay outside the plan.
- New geometry, repeat, connectivity and door plans also cap their combined read envelope at 128 blocks per axis and 262,144 bounding cells. There are at most 16 expanded steps and 131,072 raster work units. Scanned bounding cells, overlapping placements, connectivity halo cells and rechecks consume the plan's existing visit and work limits. Admission for a new build checks its worst-case writes plus active jobs against a 65,536-row change evidence budget. Retained history has its own budget. Legacy admission keeps its existing limits. Tiling cannot reset any limit.

Preview this `steps` array in a loaded world after checking the coordinates. Execute with the returned plan ID and a new idempotency key. Check `worldedit_operation_status` for `steps_completed`, `steps_total` and the verified result. An expanded clipboard module counts as one step. Use the resulting operation ID in `worldedit_undo_operation` if history is available. One lease covers the ordered steps. Earlier steps or part of the current step can survive a failure or stop, and verified net changes share the same operation history.

```json
[
  {"type":"shape","shape":{"type":"floor","bounds":{"min":[4,100,4],"max":[10,100,10]}},"fill":"solid","pattern":{"type":"block","block":{"id":"minecraft:stone"}}},
  {"type":"shape","shape":{"type":"walls","bounds":{"min":[4,101,4],"max":[10,103,10]}},"fill":"solid","pattern":{"type":"block","block":{"id":"minecraft:oak_planks"}}}
]
```

Supported block patterns accept `block: {id:"minecraft:oak_log",properties:{axis:"x"}}` for block states. Destination materials are simple building blocks listed by the validator, including the concrete, powder, wool, log, and stairs families. Tile entities are excluded from writes and sampling. Palette node `entries` contain `{block,weight}` with positive integer weights. `weighted` chooses by seeded coordinate hash, `simplex` samples seeded 3D noise with a scale of 1–128 blocks, and `linear_2d` / `linear_3d` index the weighted palette by `x+z` / `x+y+z` modulo its total weight. Numeric seeds are signed 32-bit integers.

`existing` samples a supported building block. `offset` samples a nested `pattern` at a bounded `offset:[dx,dy,dz]` (±8 per axis). `spread` uses a seeded offset within `radius` (1–4). `surface_spread` makes up to `radius` seeded cardinal moves, accepting only in-bounds surface positions. Both spreads have `seed` and nested `pattern`. Sampling never changes the destination coordinate or reads outside the step. Out-of-bounds offset/spread samples skip the write. `conditional` takes `mask`, `then`, and `else` patterns.

Masks include `material` with a `materials` list, `air`, `existing` (non-air), `solid`, and `surface` (solid with an in-bounds air neighbor). `y_range` compares absolute Y to inclusive `min_y` and `max_y`. `simplex_threshold` uses `scale` and `seed` from the simplex pattern and compares its clamped noise times 1,000 to inclusive integer `min` and `max` between -1,000 and 1,000. Compose masks using `not` with a `mask` or `all` / `any` with `masks`. Block-state masks and conditional masks are unavailable. The `conditional` pattern consumes a mask. MCP publishes these node shapes, and the server enforces plan limits.

This example replaces orange concrete, orange concrete powder, or orange wool with scale-15 simplex producing orange concrete and orange wool. Adjust the coordinates and use the explicit world UUID.

```json
{
  "type": "replace",
  "bounds": {"min":[0,110,0],"max":[31,110,15]},
  "mask": {"type":"material","materials":["minecraft:orange_concrete","minecraft:orange_concrete_powder","minecraft:orange_wool"]},
  "pattern": {"type":"simplex","scale":15,"seed":7,"entries":[
    {"block":{"id":"minecraft:orange_concrete"},"weight":1},
    {"block":{"id":"minecraft:orange_wool"},"weight":1}
  ]}
}
```

On tested FAWE, terrain and its history operations submit up to 2,048 candidate changes to a dedicated worker. Bukkit snapshots, plan evaluation and readback stay on the main thread. The worker checks expected states, queues edits and closes the session before verification. Cancellation waits for submitted work to settle. Other steps and standalone WorldEdit keep the 64-block synchronous path. Each session closes before block states are reread, and history stores only verified net block-state changes. History is memory-only, capped at 20 entries and 262,144 changed blocks, and expires after 30 minutes or earlier under history pressure. You can use an operation ID for undo or redo after its separate 15-minute status record has expired, while its history is still retained.

An unconfirmed session close leaves the operation uncertain, retains its slot, and keeps a per-world reservation in the JVM platform management registry. A configuration reload, plugin replacement, or new plugin classloader in that JVM cannot clear the reservation. If the editor cannot establish quiescence, a full server process restart is required to edit that world again. Other plugins or players can edit between batches, and comparing block states cannot detect an intervening change that restored the same state. Cancellation does not roll back changes, and stored history does not survive restart.

#### Terrain and sampled region analysis

Use `worldedit_analyze_region` with the loaded `world_id`, inclusive `bounds` and an integer `spacing` in blocks. It samples a grid starting at the minimum corner and scans each selected column from max Y down to its first non-air block inside the vertical window. The heightmap is a flat X-fastest, then Z array of absolute top block Y values. Air-only columns use `null`. The output gives grid dimensions, spacing, the last sampled X/Z, the read bounds, actual and maximum block reads, and min/max/mean surface heights and relief. Surface material counts cover one block per non-air sample, including protected materials and fluids, with the largest 32 counts and an overflow count. There are no block dumps or chunk loads.

Analysis requires a verified editor and the same signed installation access as preview. The server preflights the declared region, including its loaded chunks. Each axis is at most 128 blocks, spacing is 1–32 blocks, and there are at most 256 samples and 32,768 reads. Oversized requests are rejected. The server captures at most 256 reads per tick and allows one queued or active analysis. A matching relay abort or connection retirement stops the capture and releases the slot on the server thread. Invalidation and the 12-second deadline also discard incomplete observations. A completed result combines bounded, non-atomic column observations. It can reflect other changes during capture.

A terrain step generates a heightfield within its declared `bounds`. With `mode:"raise"`, it fills air cells at or below the generated height and leaves existing blocks and all cells above the height alone. `carve` clears eligible cells above the height without filling. `cut_and_fill` explicitly allows both clearing above and replacing or filling below. An optional structured `mask` applies to every candidate. Protected tiles and multipart cells remain outside placement in all modes.

- Noise samples absolute X and Z on a fixed Y=0 simplex plane. Octave frequency starts at `1/scale` and is multiplied by `lacunarity_milli/1000`. Weight starts at one and is multiplied by `persistence_milli/1000`. Each clamped octave contributes to a weighted average. The seed includes the plan seed as in existing patterns and is mixed with the octave index.
- `plain` uses that signed average. `ridge` uses one minus its absolute value, and `valley` uses its absolute value minus one. Up to three synchronous smoothing passes average each signal with its four cardinal neighbors. Queued FAWE with zero falloff samples synthetic noise outside the window by one column plus the smoothing radius. This keeps slopes and heights continuous across adjacent plans with identical noise, seed and Y bounds. Other modes repeat the nearest in-bounds value. Falloff then multiplies the signal by distance to the horizontal footprint edge divided by `falloff`, capped at one. Use zero falloff to omit it. The generator adds the result times amplitude to base height, rounds toward the higher block on ties, and clamps to the declared Y window.
- A layer rule has inclusive `depth`, `height` and `slope` ranges plus a structured `pattern`. Depth is blocks below the generated surface and height is that surface's absolute Y. Slope is the maximum absolute height difference to a cardinal neighbor across one horizontal block, repeating the edge height outside the footprint. The first matching rule wins. Use `foundation` where no layer matches. Pattern sampling can skip a write as usual. Carve always clears to air above the cutoff and ignores the layer palette for those cells.
- One frozen field covers all internal 32×32 horizontal tiles in a terrain step. Smoothing and slope cross tile boundaries. Use zero falloff for continuous queued terrain. Positive falloff intentionally tapers each stage separately. Execution captures one bounded block-data view per stage before its first write. Mask and pattern reads come from that capture, which includes changes made by preceding steps. Snapshot cells may come from different ticks. Candidate placement rechecks its expected state. External edits can invalidate placement or affect the capture, and a stopped or failed plan can leave verified partial changes.
- Read `terrain.async_queue` and the advertised limits before planning. Queued FAWE supports 16,384 columns per stage and plan, 262,144 visits at the default volume and 8,388,608 work units. Lower ordinary volume settings retain the twice-volume cap. Standalone WorldEdit retains 4,096 columns per stage, 8,192 per plan, at most 65,536 visits and 2,097,152 work units.
- Use aligned 64×64×64 or 128×16×128 windows on FAWE. Each plan is limited to 64 loaded chunks, a 128-block axis, 262,144 envelope cells, 64 vertical terrain cells, eight rules, six octaves and 16 expanded steps. Set `timeout_ms` explicitly up to 120000 for large jobs. Poll until quiescent before advancing. Undo is per retained operation and can expire as soon as the next tile finishes.

For a small ridge build, choose a loaded world and adjust this example to the intended terrain window. Analyze its bounds before preview at `spacing:2`. Send this object as one element in the preview's `steps` array.

```json
{
  "type":"terrain",
  "bounds":{"min":[8,60,8],"max":[23,91,23]},
  "mode":"raise",
  "noise":{"seed":73,"scale":13,"base_height":68,"amplitude":23,"octaves":4,"persistence_milli":500,"lacunarity_milli":2000,"falloff":4,"smooth":2,"profile":"ridge"},
  "foundation":{"type":"block","block":{"id":"minecraft:stone"}},
  "layers":[
    {"depth":[0,0],"height":[60,91],"slope":[0,3],"pattern":{"type":"block","block":{"id":"minecraft:grass_block"}}},
    {"depth":[1,3],"height":[60,91],"slope":[0,3],"pattern":{"type":"block","block":{"id":"minecraft:dirt"}}}
  ]
}
```

Review the read and write bounds, maximum candidate visits, snapshot reads and write attempts before executing. The preview does not sample the world. `undo_if_verified` indicates that the plan can retain history if it records verified changes and history is still retained. Poll the operation, then repeat the same analysis to inspect the surface. To refine the build, preview a new plan. To reverse verified changes, use the operation ID with `worldedit_undo_operation`.

#### Private BlueMap view capture

`capture_world_view` returns a PNG as MCP image content plus the resolved world, map, camera, coverage and capture time. Give it a loaded world UUID and a bounded camera, or use `view:{"kind":"operation","operation_id":"…"}` to frame retained, verified WorldEdit changes owned by this installation. The automatic camera uses the retained net change bounds and supports a span up to 160 blocks. For larger areas or unavailable history, give an explicit camera. If the world has several BlueMap maps, supply the intended `map_id`.

The explicit focus is `[x,y,z]` in absolute block coordinates. `distance` ranges from 24 to 160 blocks, `yaw` from −179 to 179 degrees, and downward `pitch` from 25 to 85 degrees. The default resolution is 640×480, with a permitted width of 256–960 and height of 256–640. The renderer requests high-resolution tiles within a bounded radius derived from camera distance, verifies terrain at the image centre, and reports what it loaded. Coverage metadata describes the renderer's sample and the operation bounds when available. It cannot certify full visibility of those bounds.

On BlueMap 5.31 maps with the standard 500×500 low-resolution grid and scale factor 5, the renderer also requests up to nine level-one colour and height tiles around the focus. For views whose original grid exceeds 25 tiles, it samples the camera frustum at several elevations to select up to 56 detailed tiles within a grid radius of at most 224 blocks. Small views and maps without that layout retain the original detail grid. The viewer draws the terrain at the requested camera. Distant shapes are approximate, and missing map data or shallow views can leave black areas. The reported tile counts include loaded meshes even when part or all of a tile is empty or outside the image. Only the centre hit is checked against high-resolution geometry.

```json
{
  "server": "<server UUID>",
  "view": {"kind":"camera","world_id":"<loaded world UUID>","focus":[32,72,48],"distance":48,"yaw":35,"pitch":60},
  "width": 640,
  "height": 480
}
```

For before/after review, use the same explicit camera both times. Capture itself never issues a save or a rerender. Without local evidence, freshness stays `unknown`. Use `worldedit_analyze_region` and direct block checks when exact current terrain matters.

On a trusted local BlueMap 5.31 file-storage installation, set `MCCLAUDE_BLUEMAP_LOCAL_ROOT` to the absolute server directory and `MCCLAUDE_BLUEMAP_LOCAL_WORLD` to the overworld UUID. The paired server and `world` map must use the standard `world/dimensions/minecraft/overworld/region` and `bluemap/web/maps/world/rstate/regions` paths. McClaude compares the focus chunk or all chunks in the retained bounds with each region’s recorded completion second. It waits up to 15 seconds, returns `bluemap_refresh_pending` if still behind, and rechecks the saved headers after rendering. Unreadable state fails closed. `saved_region_checked` is timing evidence only. A save can race an in-progress region render. This check cannot prove the contents of a specific tile, unsaved edits, visibility, or terrain outside the checked chunks.

For automatic updates, BlueMap watches saved region files. On Blogs the render thread count is six, the region update cooldown is five seconds and the fallback check interval is one minute. These are scheduling settings, not latency guarantees. In an operator-controlled MCP launcher, `MCCLAUDE_BLUEMAP_AUTOSAVE=1` opts the paired server into a normal server-wide `save-all` after a burst of McClaude edits. It batches confirmations over four quiet seconds with a 30-second ceiling. Signed execute, undo and redo use settlement status. Recognized native WorldEdit commands use best-effort English console completion messages, which can overlap. Pending tracking is per MCP process. Other clients and edits outside the tool depend on regular server saves. There is no forced map rebuild per edit.

After a lost write response, retry only the same request with the original idempotency key. A rejected replay cannot prove that the original request never ran. A subsequent confirmed admission resolves the tracked key. Every recognized native edit, rejected replay and overflow of either 1,024-entry uncertainty set report `bluemap_reconciliation_required`. Global console lines can trigger a save but cannot identify which edit finished. Prefer signed plans for automated capture. After native edits, impossible reconciliation or overflow, stop submissions, verify all operations have settled on the server, save the world, wait for BlueMap to finish and reconnect the affected MCP process. Reconnecting alone loses tracking information. Never automatically repeat a native command after losing its response.

The optional adapter is verified against the shipped BlueMap 5.31 Paper webapp with the default `maps` file-data layout and server-side HTTP decompression. On the machine running MCP, an operator supplies:

- `MCCLAUDE_BLUEMAP_SERVER` with the exact server ID from `list_servers`.
- `MCCLAUDE_BLUEMAP_ORIGIN` with an HTTP origin such as `http://127.0.0.1:8123` for the private BlueMap webapp of that same server. An operator can supply a private loopback tunnel if BlueMap and MCP run on different machines. The app associates the provider to the server ID and checks that it serves the map resolved by the authenticated server. That pairing must be configured correctly by the operator.
- `MCCLAUDE_BLUEMAP_CHROMIUM` with a trusted, locally installed headless-capable Chromium executable. Provision Playwright Core 1.66.0 separately where the Node runtime can resolve it, for example through its `NODE_PATH`. The ordinary bundle does not require this optional module and McClaude never downloads a browser.

The MCP tool accepts only structured camera inputs. It uses a fresh offline browser context, verifying the shipped webapp assets and allowing bounded static reads from the configured loopback origin. Redirects, arbitrary scripts, live markers, other maps, and external resource loads are excluded. Only one private render per MCP process can be active. Initial signed view resolution can overlap across capture requests. Each capture can fetch up to 320 distinct provider asset paths. Duplicate lookups reuse the cached result. The adapter checks terrain expansion before caching and transferring detailed tiles to the offline viewer as gzip. Allow additional memory per MCP process for decoding, browser transport and Chromium subprocesses. Byte limits do not bound resident memory. The render deadline is 16 seconds, asset traffic is limited to 2 MiB per path and 36 MiB total, and decoded bodies are limited to 12 MiB per terrain tile, 8 MiB per other asset and 160 MiB total. The PNG limit is 2 MB. An installed and API-ready BlueMap can still lack a private provider or viewable tiles. `get_server_capabilities` identifies those conditions separately. Renderer readiness reflects a successful capture in that MCP process within 60 seconds. Each request validates its own map and image and rechecks the signed resolution before returning it. [BlueMap installation and webapp layout](https://github.com/BlueMap-Minecraft/BlueMapWiki/blob/master/wiki/getting-started/Installation.md), [BlueMap webapp settings](https://github.com/BlueMap-Minecraft/BlueMapWiki/blob/master/wiki/configs/Webapp.md), [BlueMap API](https://github.com/BlueMap-Minecraft/BlueMapAPI).

#### WorldEdit clipboards and schematics

1. Use `get_server_capabilities` and `worldedit_get_context` to see the editor, server epoch, owned clipboards and up to 16 recent installation-owned operation summaries. Context exposes metadata only. Native player selections and WorldEdit player clipboards are outside this workflow.
2. Preview and execute a `copy` step with inclusive `bounds` and a loaded world UUID. Copy is the only step in its plan and changes no blocks. The completed operation returns a `clipboard_id`. Capture is sampled across batches, so other edits during capture can change what is recorded. A tile entity or an unsupported building material aborts the copy without publishing a clipboard. A canceled or timed-out copy does not publish an incomplete result.
3. Use a previously published `clipboard_id` in a `paste` step with `destination: [x,y,z]`, `rotation` (0, 90, 180 or 270 clockwise about Y), `mirror` (`none`, `x` or `z`) and `ignore_air`. Mirror reflects the named coordinate axis before rotation. The destination is the transformed cuboid's minimum corner. The same transform is applied to directional block states. Preview reports the exact translated cuboid and charges its full volume, even when air is ignored. With `ignore_air: false`, air clears ordinary blocks. Existing tile entities are skipped. A paste can share a plan with set/replace or another paste. Each source must be an existing immutable clipboard still available at admission. Paste changes use the same undo and redo history. Clipboards expire after five minutes, with up to four per installation, 16 per server and 65,536 cells in the retained pool. They are lost on restart.

Use the mounted drive to transfer files into the editor's configured schematic directory. Its usual default is `plugins/WorldEdit/schematics` or `plugins/FastAsyncWorldEdit/schematics`. The plugin resolves the active editor's `saving.dir` setting and uses that directory directly. Its MCP file tools require an existing real directory, flat names of letters, digits, underscores or hyphens followed by `.schem`, and supported filesystem guards. They never follow symlinks or junctions, traverse into subdirectories, or use a separate McClaude folder. The listing reports candidate names and compressed bytes, without decoding dimensions or file contents. A listing may be truncated. Capability reporting probes the root off the server thread without creating anything. A new or stale result is pending. A fresh probe reports separately whether the root can be read and whether it satisfies the preliminary save checks. Each operation still verifies the actual path and filesystem primitives it uses.

**Agent approval:** Listing schematic metadata needs no approval. Before loading, pasting, saving or overwriting a schematic, ask the user explicitly and name the file and action. Include the destination world, bounds and volume for paste, and the destination file or intended footprint and volume for load or save when relevant and known. Label unknown dimensions as unknown until an approved load completes. Overwrite requires separate explicit permission and is unavailable through these MCP tools. Approval is an agent instruction. There is no consent field.

Load and save are signed tracked operations. Supply the current epoch and an idempotency key and poll the operation ID. The registry orders cancellation or timeout against a single publication decision for copy, load, and save. If stop wins, no clipboard or destination file is published. If publication wins, status reports `publication_admitted` and holds the reservation until it knows the result. A later stop cannot override that result.

Load accepts GZIP Sponge v3 `.schem` with the server's data version, up to 1 MiB compressed, 2 MiB decoded, 64 cells per axis, 32,768 expanded cells and 256 palette entries. The earlier 8 MiB compressed proposal would permit a larger ingress allocation without increasing supported block volume. The 1 MiB limit covers McClaude's bounded writer and typical block-only files, but may reject otherwise valid files with large high-entropy metadata. The independent 2 MiB decoded limit bounds streaming expansion. Nonempty entities or block entities and all biome data are rejected. Clipboard origin is the minimum corner and offsets are normalized away. Save publishes a completed file at a new name without overwrite. [Sponge schematic v3 specification](https://github.com/SpongePowered/Schematic-Specification/blob/master/versions/schematic-3.md).

The 65,536-cell limit covers retained snapshots and reserved copy/load cells, including expired clips pinned by previews, active jobs or saves. The separate 4,096-position transform palette budget covers preview and operation transform caches. The decoder and encoder also use bounded transient buffers for the one I/O worker.

Schematic file tools support compatible Windows and Linux filesystems and native 64-bit Apple Silicon JVMs on local APFS with ownership enforcement. Intel Mac and Rosetta JVMs remain disabled pending verification. On macOS, `darwin_verified` describes the JVM architecture. Check the separate root read and write reasons for its current configured volume. A read-only directory can still support list and load. A volume that ignores ownership or whose policy cannot be verified is refused.

On Apple Silicon, the adapter checks the pinned root, staging directory and payload descriptors with `fstatfs`. It verifies owner-only BSD modes and confirms both staging descriptors have no extended ACL before writing. It rechecks descriptor identity, mount and privacy at publication. A root that grants an inherited ACL to staging can support reads while saves fail their on-use verification. McClaude leaves mount settings and existing ACLs untouched. A concurrent rename can move the configured path after its final check. The save result distinguishes a known commit to the pinned directory from verified publication at the configured path. The file adapter trusts other processes running as the server UID. The optional second-account test requires an already authorized unprivileged login.
- `list_skripts` reports filesystem state and physical relative paths, whether the script is live, whether Skript's disabled index contains it, and how the two views differ. Skript may omit disabled files from its index or retain entries for removed files. An active script whose file was deleted appears as `runtime_only` with `filesystem.state: "missing"` and `runtime.loaded: true`. Source lives on the mounted drive.
- A load response can verify that the loader future completed and that Skript registered the exact script from the request. The clean-load outcome is `unknown` when the public API lacks complete diagnostics, or `failed` when the loader reports a failure. Diagnostics include severity, message, and line number when supplied by Skript. Mutation responses report whether the filename changed and whether the final state is known.
- `runtime_state_changed` records a difference between the runtime snapshots even when `changed` is null because McClaude cannot attribute that difference to the request. `last_observed_load.generation_verified` distinguishes a path-level attempt from an outcome tied to an exact live script generation. Reload returns `path_conflict` if both the enabled and disabled names are authorized regular script files.
- The runtime tools honor `allowed-paths` and `blocked-files`. Only a literal empty allowlist entry grants unrestricted paths. Both the mount and the Skript tools reject descendant links in an external scripts alias. Mounted directory rename and delete check descendants before touching the tree and protect an external alias and its ancestors.
- The Windows mount rejects path components that end in a period or space, along with DOS device names and alternate-stream syntax. Mounted directory rename checks internal relative links against the tree's proposed location.
- Mutations require a filesystem provider with secure directory handles. Standard Windows Java offers authorized listing. Loads also need a private JVM temp directory outside the server and scripts trees. Move scripts out of disabled directories or resolve duplicate enabled and disabled names on the mount before retrying.
- The tools wait for Skript's startup completion notification. An aborted batch can leave readiness unknown. McClaude attached after startup began cannot attest the original load and requires a server restart to observe it.
- The accepted call has a 20-second response deadline. `skript_operation_pending` means the request is still in progress and its final state is unverified. It retains the exclusive lane through settlement, including across relay reconnect and configuration reload. Capabilities and busy replies expose whether the active operation is overdue. A permanently stalled native load requires a server process restart to recover. A call that expires before dispatch is skipped.
- McClaude serializes its mounted file operations with Skript input preparation and renames. The mount still reopens ordinary validated paths, so the policy assumes trusted native writers. Native writers can also change contents during a pinned read or occupy a rename destination before the syscall. JDK secure rename lacks a portable atomic no-replace option.

## Prerequisites

- **Windows** uses the built-in WebClient service. **Linux and macOS mounts are untested** and require rclone and FUSE. The dashboard and MCP tools work without a mount.
- **Java 21+** to build and run the Minecraft plugin.
- **Paper 1.21+** as the server platform.
- **Node.js 20+** to build and run the intermediate server and MCP server.
- **Python 3.10+** to run the user client (or rebuild the bundle).

## Setup

### 1. Build and host the intermediate server

```bash
cd intermediate-server
npm install
npm run build
npm start          # listens on :3000 by default
```

Or deploy to a Node.js host (Pterodactyl, Render, Heroku, etc.). The repo root has a thin `package.json` whose `postinstall` builds `intermediate-server/` and whose `start` runs it. So `git clone` + `npm install` + `npm start` is enough. On Pterodactyl with a generic Node.js egg, enable auto-update on the egg and it'll re-pull + rebuild on every restart.

### 2. Build and install the Minecraft plugin

```bash
cd minecraft-plugin
./gradlew shadowJar
```

Drop `build/libs/McClaude.jar` into your server's `plugins/` folder. On first start it generates `plugins/McClaude/config.yml`. Set the `server-url`, `server-name`, and a fresh `server-token` (any UUID).

The generated configuration disables external Skript roots by default.

```yaml
skript:
  external-root: ''
```

If `plugins/Skript/scripts` points outside the server directory, set `skript.external-root` to its exact absolute, canonical directory. McClaude checks this setting at startup and on `/mcclaude reload`. A missing, empty, invalid, or nonmatching setting leaves the external alias inaccessible. Use this setting in place of the former JVM property.

The mounted drive hides McClaude's own `config.yml` and blocks reads, writes, renames, and deletion of that file. It also prevents deleting or renaming its containing directories. Edit the configuration, including its server token, on the server.

### 3. Run the user client

Keep `dist/mcclaude.py`, `dist/requirements.txt`, and `dist/locks/` together.
The portable runner includes the notices for its bundled JavaScript dependencies:

```bash
pip install -r requirements.txt
python mcclaude.py
```

The TUI walks through setup (server URL + token) and lets you select **Claude Code**, **Codex**, or **both**. It installs one shared MCP bundle and registers it with each selected agent:

- Claude Code: user-level `mcpServers.mcclaude` in `~/.claude.json`.
- Codex: user-level `mcp_servers.mcclaude` in `$CODEX_HOME/config.toml`, defaulting to `~/.codex/config.toml`. This supports the native CLI and IDE extension using that Codex home; the Codex CLI does not have to be installed to write the configuration.

Other agents' registrations and unrelated settings are preserved. Both registrations contain the server token, so treat those configuration files as private. Installation results are shown separately; if one fails, correct its configuration/dependencies and retry with **Repair MCP**.

**Settings** remembers your selection. Press **Save & Install** to apply it; checking a box alone does not install anything. Saving settings, repairing, and accepting MCP updates applies to the selected agents. The **Codex configuration folder** defaults to the inherited `CODEX_HOME` or `~/.codex`, and can be changed to match the Codex client you use. IDEs such as Air may set their own private `CODEX_HOME`; choose your normal `~/.codex` for a standalone Codex client. The chosen folder is remembered, and installation confirms the configuration file written. Older McClaude configurations default to Claude Code. Unchecking an agent does not uninstall its existing registration; it stops updating that agent's configuration. Remove the `mcclaude` entry in that agent if you want to uninstall it. **Reset** resets McClaude's local settings, not agent registrations.

Restart the selected agents after installation or updates. On Windows, use **Mount** to map the live server filesystem to `M:\`, then open `M:\<server-name>` as your agent's working folder so its server instructions are discovered. **Quit** or **q** closes the dashboard and leaves the daemon and drive running. Reopen the dashboard to see the same daemon and mount. **Quit & Unmount** unmaps the drive and stops the daemon. If you start from the drive root, read the target server's instruction file before working there.

On Windows, run Codex natively and allow the mounted server folder under your chosen permissions. If tools connect but files are inaccessible, check whether the Codex execution environment can see the mounted drive; registering MCP does not grant filesystem access. WSL/remote hosts require their own mount and configuration and are not covered by this Windows client. For scripted `codex exec` runs on the non-Git mounted folder, use `--skip-git-repo-check`.

To rebuild the bundle yourself: `python build.py` from the repo root.

#### Mounting a folder

**Linux and macOS mounting is untested.** Install [rclone with mount support](https://rclone.org/commands/rclone_mount/) on your PATH. On Linux you need access to `/dev/fuse` and either `fusermount3` or `fusermount`. On macOS install [macFUSE](https://macfuse.github.io/) and use the macOS binary from [rclone](https://rclone.org/downloads/).

From the portable client folder, install the Python requirements and start the dashboard. The installer and login task are specific to Windows.

```sh
python3 -m venv .venv
. .venv/bin/activate
python -m pip install -r requirements.txt
python mcclaude.py
```

Connect to the relay, choose **Mount** and open `~/McClaude/<server-name>`. To change the folder, unmount first and set **Settings → Mount folder** or edit `mount_path` in `~/.config/mcclaude/config.json`. Use an absolute path or one beginning with `~/`. The parent must exist. McClaude creates the folder if needed. Choose an empty directory you own with no symlinks or group or public write access.

McClaude starts rclone against a private loopback WebDAV collection. No separate rclone remote is needed. The daemon keeps a local write cache under its runtime directory. Close files and confirm changes reached the server before reloading plugins or unmounting. If a mount is interrupted, reconnect with the same settings to recover cached writes. Keep the cache until changes are synced.

Use **Unmount** or `python mcclaude.py unmount` to detach the folder. **Quit** leaves it mounted. **Quit & Unmount** also stops the daemon. If the mount is busy, close editors and terminals using the folder and retry. Status reports the folder path in `drive`. After upgrading from a Windows-only client, stop any old daemon before mounting.

#### Headless control

After setup, use the same portable script from a terminal or automation.

```powershell
python mcclaude.py daemon start
python mcclaude.py mount
python mcclaude.py daemon status --json
python mcclaude.py unmount
python mcclaude.py daemon stop
```

`daemon start` starts the per-user daemon without mounting. `mount` starts it when needed, checks that the saved relay can list servers, and applies the saved mount settings. If the relay check fails, the daemon preserves any existing drive. `unmount` leaves the daemon running. `daemon stop` unmounts and waits for shutdown, including when a previous daemon crashed and left a mapping. The installed MCP integrations keep their own relay connections through their host agents.

The Windows defaults are `M:` and loopback WebDAV port `8766`. The McClaude `config.json` accepts optional `drive_letter` and `dav_port` settings. If the letter or port is occupied, choose a free value. A saved relay change appears as `config_changed` in status until you run `mount` or choose **Remount**. Run `mount` again to recover a missing mapping or reconnect a mapping left by a daemon crash. Mappings are temporary for the Windows logon session. After logout or restart, launch McClaude and mount again. Start it from the same Windows logon and elevation context as the agent that needs the drive.

Windows Explorer shows the drive as **McClaude** when the current user's exact `MountPoints2` key has an empty or missing label. The daemon verifies the mapped UNC, then checks the label immediately before setting it for Explorer's canonical `\\127.0.0.1@<port>\mc-…\McClaude` path. An existing nonempty custom label takes precedence. The label update uses separate registry reads and writes, so a concurrent edit by the same user between the final check and write can be overwritten.

New mounts use the `McClaude` collection below a random `mc-…` segment under `DavWWWRoot`. The opaque parent returns 404 for collection lookup. A normal remount or reconnect of the same mapping reuses its share ID and label. A new mapping gets its own key. Unmount, stop, and replacement leave historical labels in place, including a write that finishes as a mapping changes. The daemon revalidates the target before asking Explorer to repaint the drive letter. This repaint is best effort and can reach a replacement at that letter. Registry writes stay scoped to the exact key. Mount and status calls share one label worker and wait briefly for it. Pending updates and failures appear as structured warnings. A skipped probe leaves an existing warning in effect. A verified custom label appears as `explorer_label: custom_preserved` in JSON status.

An unversioned journal identifies the legacy opaque root. An already-running daemon continues to use the code that started it. When the new daemon mounts over a verified legacy mapping, it serves the committed legacy route first, then attempts a replacement at a fresh opaque ID and the `McClaude` leaf. A failed replacement restores the legacy mapping and keeps its original journal when Windows allows recovery. An interrupted replacement with distinct pending and committed mappings requires `unmount` or `daemon stop` with the new client.

Before downgrading, use the new client to run `daemon stop --json` and verify `daemon: stopped` and `mount: unmounted`. Then restore the legacy client or its unversioned journal. Version 2 journals identify the friendly leaf and older clients reject them. Running status reports `mapping_version` and, for an interrupted replacement, `pending_mapping_version`. Keep the version field with its journal so the same share ID cannot be interpreted as a different UNC.

All commands accept `--json`. Status reports the daemon, mapping, and relay states. `relay: ready` includes the server count, which can be zero. `relay: unavailable` can accompany a drive that is still mapped. After a successful native unmount, `mount: draining` means WebDAV is finishing previous requests in the background. Stop allows a bounded grace period and reports `webdav: interrupted` if the drain does not finish before shutdown. Close open drive files if Windows refuses to unmap it.

An error reports `ok: false`, a stable `code`, and a message. Exit codes are 0 for success, 1 for other operating errors, 2 for command syntax, 3 for missing or invalid settings, 4 for unsupported mounting or a missing mount helper, 5 for drive or port conflicts, 6 for busy, draining, or session mismatch, 7 for timeouts or an operation still in progress, and 8 for an unavailable relay. Check status after a timeout before retrying.

For isolated tests or disposable profiles, set `MCCLAUDE_CONFIG_DIR` to a separate private directory before launching any client command. Windows stores default daemon state under `%LOCALAPPDATA%/mcclaude/runtime`.

## Architecture

```text
MCP server      --- HTTPS ---> Relay <--- WSS --- Paper plugin
                                 ^
Drive client    --- HTTPS -------+
```

Claude Code or Codex starts the MCP server on your computer. The drive client handles file requests for the mounted drive. The Paper plugin opens the connection to the relay, so you can keep the Minecraft console off the public internet.

## Components

| Folder | Language | Role |
|--------|----------|------|
| `minecraft-plugin/` | Java 21 (Paper 1.21+) | Plugin that runs on the MC server. Captures console, executes commands, serves files, evaluates Skript |
| `intermediate-server/` | TypeScript / Node.js | Routes encrypted requests and replies between clients and plugins |
| `mcp-server/` | TypeScript / Node.js | MCP server that exposes tools to Claude Code and Codex over stdio |
| `user-client/` | Python (Textual TUI) | Setup dashboard, headless CLI and daemon, and WebDAV provider for mounted server files |
| `build.py` | Python | Bundles everything into a single portable `dist/mcclaude.py` |

## Security model

McClaude encrypts commands, file contents and replies end to end with AES-256-GCM. The relay uses a SHA-256 hash to route traffic and never receives the encryption key.

## Development

```bash
# Plugin
cd minecraft-plugin && ./gradlew shadowJar

# MCP server (dev)
cd mcp-server && npm install && npm run dev

# Intermediate server (dev)
cd intermediate-server && npm install && npm run dev

# Bundle the user client
python build.py

# Install client dependencies and run its tests (Windows)
pip install -r dist/requirements.txt
python -m unittest discover -s tests -v

# Test the built daemon and dashboard with an isolated Windows drive and test relay
python tests/smoke_headless_client.py

# Test the built daemon through a real Windows Python venv with no drive mapping
python tests/smoke_windows_daemon_launch.py
```

For the real Skript runtime smoke test, build the plugin and fixture with
`gradle build skriptSmokeJar` from `minecraft-plugin`, and run `npm run build`
in both TypeScript projects. From the repository root, run
`python tests/smoke_skript_runtime.py --paper /path/to/paper.jar --skript /path/to/Skript-2.17.2.jar --accept-eula`.
The runner starts an isolated server and relay and prints the directory containing their logs.
Use `--case unapproved`, `--case mismatched`, or `--case excluded` to check denial for an empty setting, a different canonical root, or the mount's path policy.
Use `--case internal` to check mounted directory moves and link handling with a physical in-server Skript folder.
Use `--console-only` to exercise console cursors, waits, and command correlation through the encrypted relay.
Use `--disable-case upgrade` to disable during a held HTTP upgrade, or `--disable-case first-load` to disable during the first native reload on a filesystem with secure directory handles. Both cases record JVM exception traces.
Run `node tests/smoke_relay_cancel.mjs` after building the relay to check legacy framing and cancellation negotiation.
Use `--startup-case failed` or `--startup-case late` to check failure and late plugin attachment.

For the GUI and metrics smoke test, build the same plugin, fixture, and TypeScript projects.
Install Mineflayer outside the repo with `npm install --prefix /path/to/smoke-deps mineflayer`.
Then run `python tests/smoke_gui_metrics.py --paper /path/to/paper.jar --skript /path/to/Skript-2.17.2.jar --mineflayer /path/to/smoke-deps/node_modules/mineflayer --accept-eula`.
The runner starts disposable Paper on loopback, a local relay, independent MCP instances, and an offline-mode player.
Pass `--legacy-plugin /path/to/older/McClaude.jar` to also verify capability errors and legacy tool behavior.

## A note on AI assistance

McClaude was built with substantial help from Claude (the AI). Most of the code was AI-generated and then iterated on. If you spot something weird, awkwardly named, or over-engineered, that's likely why.

## Contributing

PRs are welcome. Whether it's bug fixes, new MCP tools, plugin compatibility notes, deployment guides, or refactoring questionable AI choices, open an issue or send a pull request.

## License

MIT, see `LICENSE`. Third-party notices ship in the shaded JAR under
`META-INF/licenses/` and in the Windows portable runner. The JAR's notice
inventory records the source for its embedded Public Suffix List data.
