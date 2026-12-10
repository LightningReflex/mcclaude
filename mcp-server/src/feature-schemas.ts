import { z } from "zod";

/** Preserve legacy Skript capability fields while labeling optional features absent on old plugins. */
export function withOptionalFeatureCapabilities(data: Record<string, unknown>): Record<string, unknown> {
  if (data.success !== true || data.features) return data;
  return {
    ...data,
    schema_version: 2,
    features: {
      worldedit: { available: false, unavailable_reason: "worldedit_capability_unavailable" },
      rendering: { available: false, unavailable_reason: "rendering_capability_unavailable" },
    },
  };
}

const server = z.string().describe("Server ID from list_servers");
const player = z.string().min(1).max(64).describe("Exact Minecraft player name");
const sessionId = z.string().uuid();
const count = z.number().int().nonnegative();
const measurement = z.number().nonnegative().nullable();
const reason = z.record(z.string(), z.string()).optional();

export const metricsInput = z.object({
  server,
  world_offset: count.max(2147483647).optional().describe("World page offset, default 0"),
  world_limit: count.min(1).max(64).optional().describe("Maximum worlds in this page, default 16"),
}).strict();
export type MetricsQuery = Omit<z.infer<typeof metricsInput>, "server">;

const page = <Item extends z.ZodType>(item: Item) => z.object({
  total: count,
  offset: count,
  limit: count,
  returned: count,
  truncated: z.boolean(),
  next_offset: count.nullable(),
  items: z.array(item),
});

export const metricsOutput = z.object({
  success: z.literal(true),
  captured_at: z.string().describe("UTC timestamp of the server-thread snapshot"),
  server: z.object({
    implementation: z.string(),
    version: z.string(),
    bukkit_version: z.string(),
    minecraft_version: z.string().nullable(),
    unavailable: reason,
  }),
  tick: z.object({
    tps: z.object({
      one_minute: measurement,
      five_minutes: measurement,
      fifteen_minutes: measurement,
      unavailable: reason,
    }),
    mspt: measurement.describe("Paper average milliseconds per tick"),
    unavailable: reason,
  }),
  players: z.object({ online: count, max: count }),
  plugins: z.object({ enabled: count, total: count }),
  worlds: page(z.object({
    id: z.string().uuid(),
    name: z.string().nullable(),
    environment: z.string(),
    loaded_chunks: count.nullable(),
    players: count.nullable(),
    entities: count.nullable(),
    unavailable: reason,
  })),
  jvm: z.object({
    uptime_ms: count,
    runtime: z.object({
      java_version: z.string().nullable(),
      java_vendor: z.string().nullable(),
      vm_name: z.string().nullable(),
      vm_version: z.string().nullable(),
      available_processors: count,
      unavailable: reason,
    }),
    heap: z.object({
      used_bytes: count.nullable(),
      committed_bytes: count.nullable(),
      max_bytes: count.nullable(),
      unavailable: reason,
    }),
    threads: z.object({ live: count, daemon: count, peak: count }),
    gc: page(z.object({
      name: z.string(),
      collection_count: count.nullable(),
      collection_time_ms: count.nullable(),
      unavailable: reason,
    })),
  }),
});

export const guiDiffInput = z.object({
  server,
  player,
  session_id: sessionId.optional().describe("Expected session ID from gui_open or gui_read"),
}).strict();
export type GuiDiffQuery = Omit<z.infer<typeof guiDiffInput>, "server">;

const item = z.object({
  type: z.string(),
  amount: z.number().int(),
  name: z.string().optional(),
  name_styled: z.string().optional(),
  lore: z.array(z.string()).optional(),
  lore_styled: z.array(z.string()).optional(),
  enchantments: z.record(z.string(), z.number().int()).optional(),
  details_truncated: z.literal(true).optional(),
  comparison_unavailable: z.literal("item_metadata_unverified").optional(),
  book_title: z.string().optional(),
  book_author: z.string().optional(),
  book_pages: z.array(z.string()).optional(),
  container_items: z.array(z.record(z.string(), z.unknown())).optional(),
  custom_data: z.record(z.string(), z.string()).optional(),
});
const change = z.object({
  slot: count.max(53),
  source: z.enum(["agent", "player_interaction", "unknown", "mixed"]),
});

export const guiDiffOutput = z.object({
  success: z.literal(true),
  status: z.enum(["changed", "unchanged", "comparison_unavailable", "no_snapshot", "session_reset", "session_closed", "no_session", "player_offline"]),
  player,
  session_id: sessionId.nullable(),
  reference_session_id: sessionId.nullable(),
  version: count.nullable(),
  baseline_version: count.nullable(),
  comparison_complete: z.boolean(),
  title: z.string().optional(),
  type: z.string().optional(),
  rows: count.optional(),
  size: count.optional(),
  end_reason: z.enum(["gui_closed", "player_disconnected", "gui_replaced"]).nullable().optional(),
  player_interaction_since_baseline: z.boolean().optional(),
  added: z.array(change.extend({ before: z.null(), after: item })).optional(),
  removed: z.array(change.extend({ before: item, after: z.null() })).optional(),
  changed: z.array(change.extend({ before: item, after: item, unrepresented_change: z.boolean() })).optional(),
  unavailable_slots: z.array(z.object({
    slot: count.max(53),
    before: item.nullable(),
    after: item.nullable(),
    reason: z.literal("item_metadata_unverified"),
  })).optional(),
});

export const guiAcknowledgeInput = z.object({ server, player, read_receipt: sessionId }).strict();
export const guiAcknowledgeOutput = z.object({
  success: z.literal(true),
  session_id: sessionId,
  baseline_version: count,
  comparison_complete: z.boolean(),
});
