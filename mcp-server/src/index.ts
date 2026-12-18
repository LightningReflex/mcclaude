#!/usr/bin/env node

import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import {
  listServers,
  readConsole,
  tailConsole,
  waitForConsole,
  getServerInfo,
  getServerMetrics,
  listPlugins,
  getPlayerInfo,
  getOpenInventory,
  guiOpen,
  guiRead,
  guiDiff,
  guiAcknowledge,
  guiSet,
  guiClose,
  closeGuiObservers,
  searchSkriptSyntax,
  skriptEval,
  skriptRuntime,
  worldEditOperation,
} from "./api.js";
import type { OperationRpc, PlanRpc } from "./operation-identity.js";
import { worldEditAnalysis, worldEditSeed, worldEditSteps } from "./worldedit-schemas.js";
import { captureInput, privateViewVerified, renderView, resolvedView, withPrivateRenderer } from "./bluemap-renderer.js";
import { savedView } from "./bluemap-freshness.js";
import { nativeCommand, observeEdit, closeRefresh, refreshFor } from "./bluemap-refresh.js";
import { ViewError } from "./bluemap-provider.js";

const viewLifetime = new AbortController();
import {
  guiAcknowledgeInput, guiAcknowledgeOutput, guiDiffInput, guiDiffOutput, metricsInput, metricsOutput,
  withOptionalFeatureCapabilities,
} from "./feature-schemas.js";

// ── Helpers ─────────────────────────────────────────────────────────

function hasUnquotedNewlines(code: string): boolean {
  let inQuotes = false;
  let escaped = false;
  for (const ch of code) {
    if (escaped) { escaped = false; continue; }
    if (ch === "\\") { escaped = true; continue; }
    if (ch === '"') { inQuotes = !inQuotes; }
    else if (ch === "\n" && !inQuotes) { return true; }
  }
  return false;
}

function textResult(data: unknown) {
  const text = typeof data === "string" ? data : JSON.stringify(data, null, 2);
  return { content: [{ type: "text" as const, text }] };
}

function errorResult(message: string) {
  return { content: [{ type: "text" as const, text: `Error: ${message}` }], isError: true as const };
}

function structuredResult(data: Record<string, unknown>) {
  return { ...textResult(data), structuredContent: data, isError: data.success === false };
}

function featureError(code: string, message: string) {
  return structuredResult({ success: false, error: { code, message } });
}

function responseFrameError(data: unknown) {
  if (typeof data === "object" && data !== null && "error_code" in data && "error" in data
      && (data.error_code === "rpc_response_too_large" || data.error_code === "rpc_response_encoding_invalid")
      && typeof data.error === "string") {
    return featureError(data.error_code, data.error);
  }
}

async function handleWorldEditOperation(server: string, type: OperationRpc | PlanRpc,
                                        input: string | Record<string, unknown>,
                                        signal: AbortSignal) {
  const write = ["worldedit_execute_plan", "worldedit_undo_operation", "worldedit_redo_operation"].includes(type);
  const end = write ? refreshFor(server)?.submission(JSON.stringify([type,input])) : undefined;
  let outcome: "lost" | "admitted" | "rejected" = "lost";
  try {
    const res = await worldEditOperation(server, type, input, signal);
    if (res.ok && res.data && typeof res.data === "object") {
      if (write) {
        const response = res.data as Record<string, unknown>;
        if (response.success === true && typeof response.operation_id === "string") {
          observeEdit(server, response);
          outcome = "admitted";
        } else if (response.success === false) outcome = "rejected";
      }
      else if (type === "worldedit_operation_status" || type === "worldedit_cancel_operation") {
        refreshFor(server)?.receiveStatus(res.data as Record<string, unknown>);
      }
    }
    if (res.ok && typeof res.data === "object" && res.data !== null && "success" in res.data) {
      return structuredResult(res.data as Record<string, unknown>);
    }
    if (typeof res.data === "object" && res.data !== null && "error" in res.data
        && res.data.error === `Unknown message type: ${type}`) {
      return featureError("worldedit_capability_unavailable", "The server plugin does not support operation tracking.");
    }
  } catch {
    // Transport loss does not tell us whether the server handled a cancellation request.
  } finally { end?.(outcome); }
  return featureError("worldedit_operation_request_unconfirmed",
    "The response could not be verified. Retry a start with identical parameters and the same idempotency key.");
}

async function handleFeature(tool: "gui_diff" | "gui_acknowledge" | "get_server_metrics", fn: () => ReturnType<typeof guiDiff>) {
  const prefix = tool === "get_server_metrics" ? "metrics" : tool;
  try {
    const res = await fn();
    const frameError = responseFrameError(res.data);
    if (frameError) return frameError;
    if (res.ok && typeof res.data === "object" && res.data !== null && "success" in res.data) {
      if (tool === "gui_diff" && res.data.success === true && !("comparison_complete" in res.data)) {
        return featureError("gui_diff_capability_unavailable", "The server plugin needs the GUI read receipt protocol");
      }
      return structuredResult(res.data as Record<string, unknown>);
    }
    if (typeof res.data === "object" && res.data !== null && "error" in res.data
        && res.data.error === `Unknown message type: ${tool}`) {
      return featureError(`${prefix}_capability_unavailable`, `The server's McClaude plugin does not implement ${tool}.`);
    }
    return featureError(`${prefix}_request_failed`, `The RPC returned HTTP ${res.status} without a tool response.`);
  } catch (error) {
    if (error instanceof Error && error.name === "AbortError") {
      return featureError(`${prefix}_cancelled`, "The request was cancelled");
    }
    return featureError(`${prefix}_request_failed`, "Could not complete the encrypted RPC");
  }
}

async function handleGui(fn: () => ReturnType<typeof guiRead>) {
  try {
    const res = await fn();
    if (res.ok && typeof res.data === "object" && res.data !== null && "success" in res.data
        && res.data.success === false) {
      return structuredResult(res.data as Record<string, unknown>);
    }
    return handleApi(async () => res);
  } catch (error) {
    return errorResult(error instanceof Error ? error.message : "The GUI request failed");
  }
}

async function handleApi(
  fn: () => Promise<{ ok: boolean; status: number; data: unknown }>
) {
  try {
    const res = await fn();
    if (!res.ok) {
      const frameError = responseFrameError(res.data);
      if (frameError) return frameError;
      const msg =
        typeof res.data === "object" && res.data !== null && "error" in res.data
          ? String((res.data as Record<string, unknown>).error)
          : JSON.stringify(res.data);
      return errorResult(`HTTP ${res.status}: ${msg}`);
    }
    return textResult(res.data);
  } catch (err: unknown) {
    const message =
      err instanceof Error ? err.message : "Unknown error occurred";
    return errorResult(message);
  }
}

async function handleSkriptRuntime(fn: () => ReturnType<typeof skriptRuntime>, capabilityServer?: string) {
  try {
    const res = await fn();
    if (res.ok && typeof res.data === "object" && res.data !== null && "success" in res.data) {
      // Older McClaude plugins return the original Skript-only shape. Preserve it and
      // make the missing optional feature support explicit to new MCP clients.
      const data = capabilityServer !== undefined
        ? withPrivateRenderer(withOptionalFeatureCapabilities(res.data as Record<string, unknown>), capabilityServer)
        : res.data as Record<string, unknown>;
      return {
        ...textResult(data),
        structuredContent: data,
        isError: data.success === false,
      };
    }
    if (typeof res.data === "object" && res.data !== null && "error" in res.data
        && typeof res.data.error === "string" && res.data.error.startsWith("Unknown message type: ")) {
      const data = {
        success: false,
        error: {
          code: "skript_capability_unavailable",
          message: "The server's McClaude plugin does not implement Skript runtime tools.",
        },
      };
      return { ...textResult(data), structuredContent: data, isError: true as const };
    }
    return handleApi(async () => res);
  } catch (err) {
    return errorResult(err instanceof Error ? err.message : "The Skript runtime request failed");
  }
}

async function handleConsole(fn: () => ReturnType<typeof tailConsole>) {
  try {
    const res = await fn();
    if (res.ok && typeof res.data === "object" && res.data !== null && "success" in res.data) {
      return {
        ...textResult(res.data),
        structuredContent: res.data as Record<string, unknown>,
        isError: res.data.success === false,
      };
    }
    if (typeof res.data === "object" && res.data !== null && "error" in res.data
        && (res.data.error === "Unknown message type: console_tail"
            || res.data.error === "Unknown message type: console_wait")) {
      const data = {
        success: false,
        error: {
          code: "console_capability_unavailable",
          message: "The server's McClaude plugin does not implement console observation tools.",
        },
      };
      return { ...textResult(data), structuredContent: data, isError: true as const };
    }
    return handleApi(async () => res);
  } catch (err) {
    return errorResult(err instanceof Error ? err.message : "The console request failed");
  }
}

// ── Server setup ────────────────────────────────────────────────────

const server = new McpServer({
  name: "mcclaude",
  version: "1.0.0",
});

// ── Tool registrations ──────────────────────────────────────────────

server.tool(
  "list_servers",
  "List all Minecraft servers the user has access to, along with their online status and server IDs. Use this to get the server ID needed for other mcclaude tools.",
  {},
  async () => handleApi(() => listServers())
);

server.tool(
  "read_console",
  "Read recent formatted console output. Use tail_console to resume from a cursor or wait_for_console to wait for new output.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
    lines: z.number().optional().describe("Number of lines to return (default 50)"),
    filter: z.string().optional().describe("Case-insensitive literal substring of a formatted console line"),
  },
  async ({ server: serverId, lines, filter }) =>
    handleApi(() => readConsole(serverId, lines, filter))
);

const consoleQuery = {
  server: z.string().describe("Server ID from list_servers"),
  cursor: z.number().int().min(0).max(Number.MAX_SAFE_INTEGER).optional()
    .describe("Last processed sequence from next_cursor. Defaults to 0."),
  stream_id: z.string().max(36).min(1).optional().describe("Stream ID from the previous result. Detects server restarts."),
  limit: z.number().int().min(1).max(100).optional().describe("Maximum matching entries to return, default 50"),
  contains: z.string().min(1).max(128).optional().describe("Case-insensitive literal substring of the message"),
  level: z.enum(["TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL"]).optional().describe("Exact log level"),
};

server.registerTool(
  "tail_console",
  {
    description: "Read console entries after a sequence cursor. Returns ordered entries, a resume cursor, and any retention gap.",
    inputSchema: z.strictObject(consoleQuery),
  },
  async ({ server: serverId, ...query }, { signal }) => handleConsole(() => tailConsole(serverId, query, signal)),
);

server.registerTool(
  "wait_for_console",
  {
    description: "Wait for matching console entries or a retention gap after a cursor, with a bounded timeout.",
    inputSchema: z.strictObject({
      ...consoleQuery,
      timeout_ms: z.number().int().min(0).max(20_000).optional().describe("Wait time in milliseconds, default 10000"),
    }),
  },
  async ({ server: serverId, ...query }, { signal }) => handleConsole(() => waitForConsole(serverId, query, signal)),
);

server.tool(
  "send_command",
  "Execute a command on a live Minecraft server (e.g. tps, say, give, tp). This is the ONLY way to run server commands. Do NOT use this for file operations — use your local file or shell tools on the mounted drive instead.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
    command: z.string().describe("Command to execute (without leading /)"),
  },
  async ({ server: serverId, command }) =>
    handleConsole(() => nativeCommand(serverId, command))
);

server.tool(
  "send_command_as",
  "Execute a command AS a specific online player (the player is the command sender, not the console). Use this when a command's behavior depends on the sender being a player — e.g. plugin commands that check sender.hasPermission(), `sender instanceof Player`, or that act on the sender's location/inventory. This replaces Skript's `make player(x) execute command` with proper output capture. " +
    "IMPORTANT: only console output is captured. Messages the command sends directly to the player's chat (player.sendMessage / message expressions in Skript) are NOT visible to McClaude — output may come back empty even when the command worked. Do not run active interactions on real players unless the user has explicitly authorized that player. See the mounted server's CLAUDE.md or AGENTS.md for guidance.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
    player: z.string().describe("Exact name of an ONLINE player to run the command as. Errors if the player is offline."),
    command: z.string().describe("Command to execute (without leading /)"),
  },
  async ({ server: serverId, player, command }) =>
    handleConsole(() => nativeCommand(serverId, command, player))
);

server.tool(
  "get_server_info",
  "Get live status of a Minecraft server: version, TPS, player count, MOTD. This queries the running server in real-time.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
  },
  async ({ server: serverId }) =>
    handleApi(() => getServerInfo(serverId))
);

server.registerTool(
  "get_server_metrics",
  {
    description: "Get a bounded server, JVM, and world metrics snapshot. TPS is in ticks/second, MSPT is in milliseconds/tick, JVM time is in milliseconds, and heap sizes are in bytes.",
    inputSchema: metricsInput,
    outputSchema: metricsOutput,
    annotations: { readOnlyHint: true },
  },
  async ({ server: serverId, ...options }, { signal }) =>
    handleFeature("get_server_metrics", () => getServerMetrics(serverId, options, signal))
);

server.tool(
  "list_plugins",
  "List all plugins installed on a Minecraft server, including name, version, enabled status, and dependencies.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
  },
  async ({ server: serverId }) =>
    handleApi(() => listPlugins(serverId))
);

server.tool(
  "get_player_info",
  "Get detailed info about online players. Without a player name, returns all online players. With a name, returns that player's details including health, location, gamemode, armor, held item, cursor item, and active effects.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
    player: z.string().optional().describe("Player name (omit for all online players)"),
    inventory: z.boolean().optional().describe("Include full inventory contents (default false, can be large)"),
    styled: z.boolean().optional().describe("If true, also include `name_styled` and `lore_styled` fields on items containing &-codes (e.g. `&aDiamond`). Default false (plain text only)."),
  },
  async ({ server: serverId, player, inventory, styled }) =>
    handleApi(() => getPlayerInfo(serverId, player, inventory, styled))
);

server.tool(
  "get_open_inventory",
  "Read the inventory/GUI a player currently has open (chest, plugin GUI, anvil, etc.). Returns the type, title, size, and the contents of every non-empty slot with material, amount, display name, lore, and enchantments. Use this to verify GUI layouts you've built (e.g. /buy menus, custom shop UIs) without screenshots, or to see what slot a player has selected. " +
    "If the player has no GUI open (just their own inventory via E), `open` is `false` and `type` is `crafting`. For the player's own inventory contents, use `get_player_info` with `inventory: true` instead. Read-only, safe under Player safety rules.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
    player: z.string().describe("Exact name of an ONLINE player. Errors if the player is offline."),
    styled: z.boolean().optional().describe("If true, also include `name_styled`, `lore_styled`, and `title_styled` fields with &-codes preserved (e.g. `&aDiamond`). Useful for verifying color-meaningful GUIs (red=locked, green=available). Default false."),
  },
  async ({ server: serverId, player, styled }) =>
    handleApi(() => getOpenInventory(serverId, player, styled))
);

// ── GUI Designer tools ──────────────────────────────────────────────

server.tool(
  "gui_open",
  "Open a GUI design canvas for a player. Items are freely movable — this is a collaborative workspace, not a functional GUI. " +
    "The player can rearrange items in-game, and you can read/modify the layout with gui_read and gui_set. " +
    "The session persists even if the player closes the inventory (they can reopen with /mcclaude gui). " +
    "Use gui_close to end the session and get the final layout. Subject to Player safety rules.",
  {
    server: z.string().describe("Server ID"),
    player: z.string().describe("Online player to open the design GUI for"),
    type: z.string().optional().describe("Inventory type (default 'chest'). Options: chest (rows×9 slots), hopper (5), dispenser/dropper (9), furnace/blast_furnace/smoker (3), anvil (3), brewing (5), enchanting (2), workbench (10), beacon (1), grindstone (3), smithing (3), stonecutter (2), cartography (3), loom (4)"),
    rows: z.number().int().min(1).max(6).optional().describe("Number of rows for chest type (default 3). Ignored for hopper/dispenser."),
    title: z.string().max(256).describe("GUI title with &-codes (e.g. '&6Shop Menu')"),
    slots: z.string().max(524288).optional().describe("JSON array of initial slot objects. Uses the same format as gui_set."),
  },
  async ({ server: serverId, player, type, rows, title, slots }) => {
    const parsedSlots = slots ? JSON.parse(slots) : undefined;
    return handleGui(() => guiOpen(serverId, player, type, rows, title, parsedSlots));
  }
);

server.tool(
  "gui_read",
  "Read the current state of a player's design GUI, including a bounded item projection. Pass read_receipt to gui_acknowledge to refresh the diff baseline. Pass write_revision to gui_set to edit this revision.",
  {
    server: z.string().describe("Server ID"),
    player: z.string().describe("Player with an active design session"),
  },
  async ({ server: serverId, player }, { signal }) =>
    handleGui(() => guiRead(serverId, player, signal))
);

server.registerTool(
  "gui_acknowledge",
  {
    description: "Confirm a received GUI read receipt and use exactly that snapshot as your diff baseline.",
    inputSchema: guiAcknowledgeInput,
    outputSchema: guiAcknowledgeOutput,
  },
  async ({ server: serverId, player, read_receipt }, { signal }) =>
    handleFeature("gui_acknowledge", () => guiAcknowledge(serverId, player, read_receipt, signal))
);

server.registerTool(
  "gui_diff",
  {
    description: "Compare this design session with your last acknowledged read. Returns sorted added, removed, changed and unavailable slots, or a session/baseline status.",
    inputSchema: guiDiffInput,
    outputSchema: guiDiffOutput,
    annotations: { readOnlyHint: true },
  },
  async ({ server: serverId, ...options }, { signal }) =>
    handleFeature("gui_diff", () => guiDiff(serverId, options, signal))
);

server.tool(
  "gui_set",
  "Set specific slots in a player's design GUI (incremental — unspecified slots are untouched). " +
    "Pass expected_revision from a delivered gui_open, gui_read or gui_set response. A stale revision returns {conflict: true}. An incomplete comparison blocks the write. " +
    "Think of this as the Edit tool for GUI design. Set type to 'air' to clear a slot. " +
    "Item format is the same as gui_read output — you can take items from a read and pass them back with modifications.",
  {
    server: z.string().describe("Server ID"),
    player: z.string().describe("Player with an active design session"),
    expected_revision: z.string().uuid().optional().describe("write_revision from the delivered GUI response. Omit only with a legacy plugin."),
    slots: z.string().max(524288).describe("JSON array of slot objects. Each has slot and type, with optional amount, name, lore, styled fields, enchantments, written-book fields, container_items for shulkers, or custom_data string values."),
  },
  async ({ server: serverId, player, slots, expected_revision }) => {
    const parsedSlots = JSON.parse(slots);
    return handleGui(() => guiSet(serverId, player, parsedSlots, expected_revision));
  }
);

server.tool(
  "gui_close",
  "End a design session and return the final layout. Closes the GUI for the player. " +
    "The returned layout contains all slot data — use it to write the final implementation (Skript script, Java plugin code, YAML config, etc.).",
  {
    server: z.string().describe("Server ID"),
    player: z.string().describe("Player with an active design session"),
  },
  async ({ server: serverId, player }) =>
    handleGui(() => guiClose(serverId, player))
);

// ── Skript tools ───────────────────────────────────────────────────

const serverInput = z.string().describe("Server ID (get this from list_servers)");

const operationIdInput = z.string().length(73)
  .regex(/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/)
  .describe("Operation ID returned by this server");
const worldEditOperationInput = { server: z.uuid().describe("Server ID from list_servers"), operation_id: operationIdInput };

server.tool(
  "worldedit_operation_status",
  "Read the status of an operation owned by this McClaude installation.",
  worldEditOperationInput,
  async ({ server, operation_id }, { signal }) =>
    handleWorldEditOperation(server.toLowerCase(), "worldedit_operation_status", operation_id, signal),
);

server.tool(
  "worldedit_cancel_operation",
  "Request that an operation owned by this McClaude installation stop. Check status for confirmation.",
  worldEditOperationInput,
  async ({ server, operation_id }, { signal }) =>
    handleWorldEditOperation(server.toLowerCase(), "worldedit_cancel_operation", operation_id, signal),
);

const editServer = z.uuid().describe("Server ID from list_servers");
const editStart = {
  server: editServer,
  idempotency_key: z.uuid().describe("Fresh UUID for this action. Reuse it with identical parameters if the reply is lost"),
  timeout_ms: z.int().min(250).max(120_000).optional().describe("Deadline from admission. Defaults to 30000 ms"),
};

server.tool(
  "worldedit_preview_plan",
  "Preview bounded ordered edits, terrain, geometry, clipboard placements, paired doors or a final connectivity pass. Preview does not sample the world. Copy must be the only step.",
  { server: editServer, world_id: z.uuid().describe("Loaded world UUID from get_server_capabilities"),
    steps: worldEditSteps, seed: worldEditSeed },
  async ({ server, world_id, steps, seed }, { signal }) => handleWorldEditOperation(
    server.toLowerCase(), "worldedit_preview_plan", { world_id: world_id.toLowerCase(), steps, ...(seed === undefined ? {} : { seed }) }, signal),
);

server.tool(
  "worldedit_analyze_region",
  "Sample top non-air block heights and surface material counts in a bounded loaded region. Read-only and non-atomic. Air-only samples are null.",
  { server: editServer, world_id: z.uuid().describe("Loaded world UUID from get_server_capabilities"), ...worldEditAnalysis },
  async ({ server, world_id, bounds, spacing }, { signal }) => handleWorldEditOperation(
    server.toLowerCase(), "worldedit_analyze_region", { world_id: world_id.toLowerCase(), bounds, spacing }, signal),
);

server.tool(
  "worldedit_get_context",
  "Read metadata for this installation's temporary clipboards and recent WorldEdit operations.",
  { server: editServer },
  async ({ server }, { signal }) => handleWorldEditOperation(server.toLowerCase(), "worldedit_get_context", {}, signal),
);

server.tool(
  "worldedit_list_schematics",
  "List bounded .schem metadata from the editor's configured schematic directory.",
  { server: editServer },
  async ({ server }, { signal }) => handleWorldEditOperation(server.toLowerCase(), "worldedit_list_schematics", {}, signal),
);

const schematicStart = {
  ...editStart,
  epoch: z.uuid().describe("Current operation_registry.epoch from get_server_capabilities or worldedit_get_context"),
  name: z.string().regex(/^[a-zA-Z0-9][a-zA-Z0-9_-]{0,62}\.schem$/).describe("Exact .schem filename in the editor's schematic directory"),
};

server.tool(
  "worldedit_load_schematic",
  "With the user's explicit permission for this named schematic, load a supported Sponge v3 file into a temporary clipboard. Poll the returned operation ID.",
  schematicStart,
  async ({ server, name, epoch, idempotency_key, timeout_ms = 30_000 }, { signal }) =>
    handleWorldEditOperation(server.toLowerCase(), "worldedit_load_schematic",
      { name, epoch: epoch.toLowerCase(), idempotency_key: idempotency_key.toLowerCase(), timeout_ms }, signal),
);

server.tool(
  "worldedit_save_schematic",
  "With the user's explicit permission for this named destination, save an installation-owned clipboard as a new Sponge v3 file. Existing names are refused.",
  { ...schematicStart, clipboard_id: operationIdInput },
  async ({ server, name, epoch, clipboard_id, idempotency_key, timeout_ms = 30_000 }, { signal }) =>
    handleWorldEditOperation(server.toLowerCase(), "worldedit_save_schematic",
      { name, epoch: epoch.toLowerCase(), clipboard_id, idempotency_key: idempotency_key.toLowerCase(), timeout_ms }, signal),
);

server.tool(
  "worldedit_execute_plan",
  "Admit work from a single-use preview. Poll the returned operation ID, or reuse the same idempotency key and arguments after a lost reply. Create a fresh preview for new work.",
  { ...editStart, plan_id: operationIdInput },
  async ({ server, plan_id, idempotency_key, timeout_ms = 30_000 }, { signal }) => handleWorldEditOperation(
    server.toLowerCase(), "worldedit_execute_plan", { plan_id, idempotency_key: idempotency_key.toLowerCase(), timeout_ms }, signal),
);

server.tool(
  "worldedit_undo_operation",
  "Start an undo of a retained edit or redo operation. Conflicting block states stop the undo.",
  { ...editStart, operation_id: operationIdInput },
  async ({ server, operation_id, idempotency_key, timeout_ms = 30_000 }, { signal }) => handleWorldEditOperation(
    server.toLowerCase(), "worldedit_undo_operation", { operation_id, idempotency_key: idempotency_key.toLowerCase(), timeout_ms }, signal),
);

server.tool(
  "worldedit_redo_operation",
  "Reverse a retained undo. Supply the undo operation ID returned by worldedit_undo_operation.",
  { ...editStart, operation_id: operationIdInput },
  async ({ server, operation_id, idempotency_key, timeout_ms = 30_000 }, { signal }) => handleWorldEditOperation(
    server.toLowerCase(), "worldedit_redo_operation", { operation_id, idempotency_key: idempotency_key.toLowerCase(), timeout_ms }, signal),
);

server.tool(
  "capture_world_view",
  "Capture a PNG from the optional private BlueMap 5.31 webapp. Set a world and camera or frame retained changes you own. On paired local maps wait for saved focus or operation chunks to be processed. Other maps have unknown freshness.",
  { server: editServer, ...captureInput },
  async ({ server, ...input }, { signal }) => {
    try {
      const deadline = AbortSignal.any([signal, viewLifetime.signal, AbortSignal.timeout(39_000)]);
      const id = server.toLowerCase();
      const response = await worldEditOperation(id, "capture_world_view", input, deadline);
      const data = typeof response.data === "object" && response.data !== null
        ? response.data as Record<string, unknown> : null;
      if (response.ok && data?.success === false) return structuredResult(data);
      if (data?.error === "Unknown message type: capture_world_view") {
        return featureError("bluemap_capture_unavailable", "This plugin does not support signed view resolution.");
      }
      const resolved = resolvedView.safeParse(response.ok ? response.data : null);
      if (!resolved.success || resolved.data.width !== input.width || resolved.data.height !== input.height) {
        return featureError("bluemap_view_unverified", "The server did not return a verified view.");
      }
      const generation = refreshFor(id)?.revision;
      const before = await savedView(id, resolved.data, deadline, 15000);
      const { image, coverage, capturedAt } = await renderView(id, resolved.data, deadline);
      // Recheck the authority after rendering. A reload, disabled API or consumed history can invalidate an in-flight view.
      const confirmation = await worldEditOperation(id, "capture_world_view", input, deadline);
      const confirmed = resolvedView.safeParse(confirmation.ok ? confirmation.data : null);
      if (!confirmed.success || JSON.stringify(confirmed.data) !== JSON.stringify(resolved.data)) {
        return featureError("bluemap_view_stale", "The server, map or retained view changed during capture.");
      }
      deadline.throwIfAborted();
      const after = await savedView(id, resolved.data, deadline, 0);
      if (before?.stamps !== after?.stamps || generation !== refreshFor(id)?.revision) {
        return featureError("bluemap_view_stale", "Saved chunks changed during capture. Retry after rendering.");
      }
      privateViewVerified(id);
      const meta = {
        success: true, world_id: resolved.data.world_id, world_name: resolved.data.world_name,
        map_id: resolved.data.map_id, camera: resolved.data.camera, coverage, captured_at: capturedAt,
        width: resolved.data.width, height: resolved.data.height,
        freshness: after ? {
          status: "saved_region_checked", includes_referenced_edit: null,
          scope: resolved.data.framed_change_bounds ? "operation_bounds" : "focus_chunk",
          chunks: after.count, latest_save_s: after.newest, earliest_region_completion_s: after.oldest,
          detail: "BlueMap processed each checked region after its checked chunk saves. Unsaved blocks, specific edits, distant terrain and pixel visibility are unverified.",
        } : { status: "unknown", includes_referenced_edit: null,
          detail: "BlueMap updates its tiles separately. This image does not verify the current world or a particular edit." },
      };
      return { content: [{ type: "image" as const, data: image, mimeType: "image/png" }, ...textResult(meta).content],
        structuredContent: meta };
    } catch (error) {
      if (error instanceof ViewError) return featureError(error.code, error.message);
      if (error instanceof Error && error.name === "TimeoutError") {
        return featureError("bluemap_capture_timeout", "The private capture exceeded its deadline.");
      }
      return featureError(signal.aborted ? "bluemap_capture_cancelled" : "bluemap_capture_unavailable",
        signal.aborted ? "The capture was cancelled." : "The private capture could not be completed.");
    }
  },
);

server.tool(
  "get_server_capabilities",
  "Check Skript, WorldEdit/FAWE plan editing and optional BlueMap detection.",
  { server: serverInput },
  async ({ server }) => handleSkriptRuntime(() => skriptRuntime(server, "get_server_capabilities"), server.toLowerCase()),
);

server.tool(
  "list_skripts",
  "Compare the Skript scripts-folder tree with the live Skript registry. Includes disabled files, load outcomes McClaude observed, and drift such as loaded scripts whose files are missing. Use the mounted drive to read or edit source. Requires Skript 2.17.2.",
  { server: serverInput },
  async ({ server }) => handleSkriptRuntime(() => skriptRuntime(server, "list_skripts")),
);

const scriptInput = {
  server: serverInput,
  path: z.string().min(1).describe("Script path relative to Skript's scripts folder, with its .sk extension (e.g. quests/daily.sk). Use the path from list_skripts."),
};

server.tool(
  "reload_skript",
  "Unload and reload an enabled .sk file, or load it if it is only on disk. Returns Skript diagnostics and the resulting live state. Requires Skript 2.17.2.",
  scriptInput,
  async ({ server, path }) => handleSkriptRuntime(() => skriptRuntime(server, "reload_skript", path)),
);

server.tool(
  "enable_skript",
  "Enable one script by removing its disabled filename prefix and loading it. Returns Skript diagnostics and the resulting live state. Requires Skript 2.17.2.",
  scriptInput,
  async ({ server, path }) => handleSkriptRuntime(() => skriptRuntime(server, "enable_skript", path)),
);

server.tool(
  "disable_skript",
  "Disable one script by adding its disabled filename prefix and unloading it. If the file is missing but the script is still loaded, unload the orphaned script. Requires Skript 2.17.2.",
  scriptInput,
  async ({ server, path }) => handleSkriptRuntime(() => skriptRuntime(server, "disable_skript", path)),
);

server.tool(
  "skript_eval",
  "Execute Skript effect(s) on the server in real-time. Only works if Skript is installed. Use for testing Skript code, debugging, or running one-off effects. " +
    "Pass `code` for a single effect, or `codes` for a batch of effects executed sequentially (local variables and imports persist within the batch). Each code string must be a single effect — no newlines outside of quoted strings.",
  {
    server: z.string().describe("Server ID (get this from list_servers)"),
    code: z.string().optional().describe("Single Skript effect to execute (e.g. 'send \"hello\" to all players')"),
    codes: z.array(z.string()).optional().describe("Batch of Skript effects to execute sequentially. Local variables persist across the batch (e.g. ['set {_x} to 5', 'send \"%{_x}%\"'])"),
  },
  async ({ server: serverId, code, codes }) => {
    if (!code && (!codes || codes.length === 0)) {
      return errorResult("Provide either `code` (single) or `codes` (batch)");
    }
    const toValidate = codes ?? [code!];
    for (let i = 0; i < toValidate.length; i++) {
      if (hasUnquotedNewlines(toValidate[i])) {
        const label = codes ? `codes[${i}]` : "code";
        return errorResult(
          `${label} contains a newline outside of quotes. Each effect must be a single line. ` +
          `Split into separate strings: ${JSON.stringify(toValidate[i].split("\n"))}`
        );
      }
    }
    if (codes) {
      return handleApi(() => skriptEval(serverId, undefined, codes));
    }
    return handleApi(() => skriptEval(serverId, code!));
  }
);

server.tool(
  "search_skript_syntax",
  "Search the SkriptHub syntax database for Skript effects, expressions, conditions, events, etc. Use this to find the correct syntax for Skript scripts. Does NOT require a server connection — queries SkriptHub API directly.",
  {
    query: z.string().describe("Search query (e.g. 'teleport', 'send message', 'on join')"),
    addon: z.string().optional().describe("Filter by addon name (e.g. 'Skript', 'skript-reflect')"),
    type: z.string().optional().describe("Filter by syntax type: 'effect', 'expression', 'condition', 'event'"),
    limit: z.number().optional().describe("Max results (default 20)"),
  },
  async ({ query, addon, type, limit }) =>
    handleApi(() => searchSkriptSyntax(query, addon, type, limit))
);

// ── Start ───────────────────────────────────────────────────────────

async function main() {
  const transport = new StdioServerTransport();
  let closing = false;
  const closeInput = () => {
    if (closing) return;
    closing = true;
    process.stdin.off("end", closeInput);
    process.stdin.off("close", closeInput);
    viewLifetime.abort();
    closeRefresh();
    const cleanupGui = closeGuiObservers();
    void Promise.all([server.close(), cleanupGui]).catch(error => {
      console.error("[mcclaude-mcp] Failed to close MCP transport:", error);
      process.exitCode = 1;
    });
  };
  process.stdin.once("end", closeInput);
  process.stdin.once("close", closeInput);
  console.error("[mcclaude-mcp] Starting MCP server...");
  await server.connect(transport);
  console.error("[mcclaude-mcp] Server connected and ready.");
}

main().catch((err) => {
  console.error("[mcclaude-mcp] Fatal error:", err);
  process.exit(1);
});
