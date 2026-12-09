// Try loading .env for dev mode, skip if not available (bundled mode)
try {
  const { config } = await import("dotenv");
  const { fileURLToPath } = await import("url");
  const { dirname, resolve } = await import("path");
  const __filename = fileURLToPath(import.meta.url);
  const __dirname = dirname(__filename);
  config({ path: resolve(__dirname, "..", ".env"), quiet: true });
} catch {
  // No dotenv — env vars come from the coding agent's MCP configuration
}

import { createHash, randomUUID } from "crypto";
import { encryptRaw, decryptRaw } from "./crypto.js";
import type { GuiDiffQuery, MetricsQuery } from "./feature-schemas.js";

const API_URL = (process.env.MCCLAUDE_URL || process.env.MCCLAUDE_API_URL || "http://localhost:3000").replace(
  /\/$/,
  ""
);
export const TOKEN = process.env.MCCLAUDE_TOKEN || process.env.MCCLAUDE_API_KEY || "";
const TOKEN_HASH = TOKEN
  ? createHash("sha256").update(TOKEN).digest("hex")
  : "";
const OBSERVER_ID = randomUUID();

if (!TOKEN) {
  console.error(
    "[mcclaude-mcp] Warning: MCCLAUDE_TOKEN is not set. Requests will fail."
  );
}

interface ApiResponse {
  ok: boolean;
  status: number;
  data: unknown;
}

async function request(
  method: string,
  path: string,
  body?: Record<string, unknown>
): Promise<ApiResponse> {
  const url = `${API_URL}${path}`;

  const headers: Record<string, string> = {
    "X-Token-Hash": TOKEN_HASH,
    "Content-Type": "application/json",
  };

  const init: RequestInit = { method, headers };
  if (body !== undefined) {
    init.body = JSON.stringify(body);
  }

  const res = await fetch(url, init);
  const text = await res.text();

  let data: unknown;
  try {
    data = JSON.parse(text);
  } catch {
    data = text;
  }

  return { ok: res.ok, status: res.status, data };
}

async function rpc(server: string, rpcRequest: Record<string, unknown>, signal?: AbortSignal): Promise<ApiResponse> {
  const payload = Buffer.from(JSON.stringify(rpcRequest));
  const encrypted = encryptRaw(TOKEN, payload);

  const res = await fetch(`${API_URL}/api/servers/${server}/rpc`, {
    method: "POST",
    headers: {
      "Content-Type": "application/octet-stream",
      "X-Token-Hash": TOKEN_HASH,
    },
    body: new Uint8Array(encrypted),
    signal,
  });

  if (!res.ok) {
    return { ok: false, status: res.status, data: await res.json().catch(() => null) };
  }

  const responseBytes = Buffer.from(await res.arrayBuffer());
  const decrypted = decryptRaw(TOKEN, responseBytes);
  const result = JSON.parse(decrypted.toString());

  if (result.error) {
    return { ok: false, status: 502, data: { error: result.error } };
  }

  return { ok: true, status: 200, data: result.result ?? result };
}

// ── Public API methods ──────────────────────────────────────────────

export async function listServers(): Promise<ApiResponse> {
  return request("GET", "/api/servers");
}

export async function readConsole(
  server: string,
  lines?: number,
  filter?: string
): Promise<ApiResponse> {
  const data: Record<string, unknown> = {};
  if (lines !== undefined) data.lines = lines;
  if (filter !== undefined) data.filter = filter;
  return rpc(server, { type: "console_read", data });
}

interface ConsoleQuery {
  cursor?: number;
  stream_id?: string;
  limit?: number;
  contains?: string;
  level?: string;
}

export function tailConsole(server: string, data: ConsoleQuery, signal: AbortSignal): Promise<ApiResponse> {
  return rpc(server, { type: "console_tail", data }, signal);
}

export function waitForConsole(
  server: string, data: ConsoleQuery & { timeout_ms?: number }, signal: AbortSignal,
): Promise<ApiResponse> {
  return rpc(server, { type: "console_wait", data: { ...data, client_id: OBSERVER_ID } }, signal);
}

export async function sendCommand(
  server: string,
  command: string
): Promise<ApiResponse> {
  return rpc(server, { type: "command", data: { command } });
}

export async function sendCommandAs(
  server: string,
  player: string,
  command: string
): Promise<ApiResponse> {
  return rpc(server, { type: "command_as_player", data: { player, command } });
}

export async function getServerInfo(server: string): Promise<ApiResponse> {
  return rpc(server, { type: "server_info", data: {} });
}

export function getServerMetrics(server: string, data: MetricsQuery, signal?: AbortSignal): Promise<ApiResponse> {
  return rpc(server, { type: "get_server_metrics", data }, signal);
}

export async function listPlugins(server: string): Promise<ApiResponse> {
  return rpc(server, { type: "plugins_list", data: {} });
}

export async function getPlayerInfo(server: string, player?: string, inventory?: boolean, styled?: boolean): Promise<ApiResponse> {
  const data: Record<string, unknown> = {};
  if (player) data.player = player;
  if (inventory) data.inventory = true;
  if (styled) data.styled = true;
  return rpc(server, { type: "player_info", data });
}

export async function getOpenInventory(server: string, player: string, styled?: boolean): Promise<ApiResponse> {
  const data: Record<string, unknown> = { player };
  if (styled) data.styled = true;
  return rpc(server, { type: "open_inventory", data });
}

export async function skriptEval(server: string, code?: string, codes?: string[]): Promise<ApiResponse> {
  const data: Record<string, unknown> = {};
  if (code) data.code = code;
  if (codes) data.codes = codes;
  return rpc(server, { type: "skript_eval", data });
}

export async function skriptRuntime(
  server: string,
  type: "get_server_capabilities" | "list_skripts" | "reload_skript" | "enable_skript" | "disable_skript",
  path?: string,
): Promise<ApiResponse> {
  return rpc(server, { type, data: path === undefined ? {} : { path } });
}

// ── GUI Designer ───────────────────────────────────────────────────

const guiServers = new Set<string>();
const guiReservations = new Map<string, number>();
const MAX_GUI_SERVERS = 128;
let closingGuiObservers = false;

async function guiRequest(server: string, type: string, data: Record<string, unknown>, signal?: AbortSignal): Promise<ApiResponse> {
  if (closingGuiObservers) throw new Error("The GUI observer is closing");
  const reserve = (type === "gui_open" || type === "gui_read") && !guiServers.has(server);
  if (reserve) {
    const active = guiReservations.get(server);
    if (active === undefined && guiServers.size + guiReservations.size >= MAX_GUI_SERVERS) {
      return { ok: true, status: 200, data: {
        success: false,
        error: { code: "gui_observer_limit", message: "This MCP process already tracks 128 GUI servers" },
      } };
    }
    guiReservations.set(server, (active ?? 0) + 1);
  }
  try {
    const response = await rpc(server, { type, data: { ...data, client_id: OBSERVER_ID } }, signal);
    if (reserve && response.ok && response.data !== null && typeof response.data === "object"
        && "session_id" in response.data && typeof response.data.session_id === "string") {
      if (!closingGuiObservers) guiServers.add(server);
      guiReservations.delete(server);
    }
    return response;
  } finally {
    if (reserve) {
      const active = guiReservations.get(server);
      if (active === 1) guiReservations.delete(server);
      else if (active !== undefined) guiReservations.set(server, active - 1);
    }
  }
}

export async function closeGuiObservers(): Promise<void> {
  closingGuiObservers = true;
  const signal = AbortSignal.timeout(1500);
  const servers = new Set([...guiServers, ...guiReservations.keys()]);
  await Promise.allSettled(Array.from(servers, server =>
    rpc(server, { type: "gui_observer_close", data: { client_id: OBSERVER_ID } }, signal)));
  guiServers.clear();
  guiReservations.clear();
}

export async function guiOpen(server: string, player: string, invType: string | undefined, rows: number | undefined, title: string, slots?: Record<string, unknown>[]): Promise<ApiResponse> {
  const data: Record<string, unknown> = { player, title };
  if (invType) data.type = invType;
  if (rows !== undefined) data.rows = rows;
  if (slots) data.slots = slots;
  return guiRequest(server, "gui_open", data);
}

export async function guiRead(server: string, player: string, signal?: AbortSignal): Promise<ApiResponse> {
  return guiRequest(server, "gui_read", { player }, signal);
}

export function guiDiff(server: string, data: GuiDiffQuery, signal?: AbortSignal): Promise<ApiResponse> {
  return guiRequest(server, "gui_diff", data, signal);
}

export function guiAcknowledge(server: string, player: string, readReceipt: string, signal?: AbortSignal): Promise<ApiResponse> {
  return guiRequest(server, "gui_acknowledge", { player, read_receipt: readReceipt }, signal);
}

export async function guiSet(
  server: string, player: string, slots: Record<string, unknown>[], expectedRevision?: string,
): Promise<ApiResponse> {
  const response = await guiRequest(server, expectedRevision ? "gui_set_checked" : "gui_set",
    { player, slots, expected_revision: expectedRevision });
  if (expectedRevision && !response.ok && response.data !== null && typeof response.data === "object"
      && "error" in response.data && response.data.error === "Unknown message type: gui_set_checked") {
    return { ok: true, status: 200, data: { success: false, error: {
      code: "gui_set_capability_unavailable", message: "The server plugin does not support checked GUI writes",
    } } };
  }
  return response;
}

export async function guiClose(server: string, player: string): Promise<ApiResponse> {
  return guiRequest(server, "gui_close", { player });
}

// ── SkriptHub syntax API (local, no MC server needed) ──────────────

interface SkriptSyntax {
  id: number;
  title: string;
  description: string;
  syntax_pattern: string;
  syntax_type: string;
  return_type: string | null;
  addon: { name: string };
}

let skriptSyntaxCache: SkriptSyntax[] | null = null;
let skriptSyntaxFetchedAt = 0;
const SKRIPT_CACHE_TTL = 3600000; // 1 hour

async function fetchSkriptSyntax(): Promise<SkriptSyntax[]> {
  if (skriptSyntaxCache && Date.now() - skriptSyntaxFetchedAt < SKRIPT_CACHE_TTL) {
    return skriptSyntaxCache;
  }
  const res = await fetch("https://skripthub.net/api/v1/addonsyntaxlist/", {
    headers: { Accept: "application/json" },
  });
  if (!res.ok) throw new Error(`SkriptHub API error: ${res.status}`);
  skriptSyntaxCache = await res.json() as SkriptSyntax[];
  skriptSyntaxFetchedAt = Date.now();
  return skriptSyntaxCache;
}

export async function searchSkriptSyntax(
  query: string,
  addonFilter?: string,
  typeFilter?: string,
  limit = 20,
): Promise<ApiResponse> {
  try {
    const all = await fetchSkriptSyntax();
    const lower = query.toLowerCase();
    let results = all.filter((s) => {
      const matches =
        s.title?.toLowerCase().includes(lower) ||
        s.syntax_pattern?.toLowerCase().includes(lower) ||
        s.description?.toLowerCase().includes(lower);
      if (!matches) return false;
      if (addonFilter && s.addon?.name?.toLowerCase() !== addonFilter.toLowerCase()) return false;
      if (typeFilter && s.syntax_type?.toLowerCase() !== typeFilter.toLowerCase()) return false;
      return true;
    });
    results = results.slice(0, limit);
    const data = results.map((s) => ({
      title: s.title,
      pattern: s.syntax_pattern?.replace(/\\r\\n/g, "\n"),
      type: s.syntax_type,
      addon: s.addon?.name,
      description: s.description?.slice(0, 200),
      return_type: s.return_type,
    }));
    return { ok: true, status: 200, data: { results: data, total: results.length } };
  } catch (err: any) {
    return { ok: false, status: 502, data: { error: err.message } };
  }
}
