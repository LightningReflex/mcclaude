import { z } from "zod";

const coordinate = z.tuple([z.int(), z.int(), z.int()]).describe("Absolute [x, y, z] block coordinates");
const coordinateLimit = z.int().min(-30_000_000).max(30_000_000);
const bounds = z.strictObject({ min: coordinate, max: coordinate });
const blockId = z.string().regex(/^minecraft:[a-z0-9_]{1,63}$/);
const property = z.string().regex(/^[a-z0-9_]{1,32}$/);
const block = z.strictObject({ id: blockId, properties: z.record(property, property).optional() });
const entries = z.array(z.strictObject({ block, weight: z.int().min(1).max(100) })).min(1).max(16);
const seed = z.int().min(-2_147_483_648).max(2_147_483_647);
const scale = z.int().min(1).max(128);
const radius = z.int().min(1).max(4);
const threshold = z.int().min(-1000).max(1000);
const offset = z.int().min(-8).max(8);

const mask: z.ZodType = z.lazy(() => z.discriminatedUnion("type", [
  z.strictObject({ type: z.literal("material"), materials: z.array(blockId).min(1).max(32) }),
  z.strictObject({ type: z.literal("air") }),
  z.strictObject({ type: z.literal("existing") }),
  z.strictObject({ type: z.literal("solid") }),
  z.strictObject({ type: z.literal("surface") }),
  z.strictObject({ type: z.literal("y_range"), min_y: coordinateLimit, max_y: coordinateLimit }),
  z.strictObject({ type: z.literal("simplex_threshold"), scale, seed, min: threshold, max: threshold }),
  z.strictObject({ type: z.literal("not"), mask }),
  z.strictObject({ type: z.literal("all"), masks: z.array(mask).min(1).max(8) }),
  z.strictObject({ type: z.literal("any"), masks: z.array(mask).min(1).max(8) }),
]));

const pattern: z.ZodType = z.lazy(() => z.discriminatedUnion("type", [
  z.strictObject({ type: z.literal("block"), block }),
  z.strictObject({ type: z.literal("existing") }),
  z.strictObject({ type: z.literal("weighted"), entries, seed }),
  z.strictObject({ type: z.literal("simplex"), entries, scale, seed }),
  z.strictObject({ type: z.literal("linear_2d"), entries }),
  z.strictObject({ type: z.literal("linear_3d"), entries }),
  z.strictObject({ type: z.literal("conditional"), mask, then: pattern, else: pattern }),
  z.strictObject({ type: z.literal("offset"), offset: z.tuple([offset, offset, offset]), pattern }),
  z.strictObject({ type: z.literal("spread"), radius, seed, pattern }),
  z.strictObject({ type: z.literal("surface_spread"), radius, seed, pattern }),
]));

export const worldEditSteps = z.array(z.discriminatedUnion("type", [
  z.strictObject({ type: z.literal("set"), bounds, pattern }),
  z.strictObject({ type: z.literal("replace"), bounds, mask, pattern }),
])).min(1).max(8);
