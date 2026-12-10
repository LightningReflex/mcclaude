import { z } from "zod";

const coordinateLimit = z.int().min(-30_000_000).max(30_000_000);
const coordinate = z.tuple([coordinateLimit, coordinateLimit, coordinateLimit]).describe("Absolute [x, y, z] block coordinates");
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

const geometryRadius = z.int().min(1).max(31);
const height = z.int().min(1).max(64);
const geometry = z.discriminatedUnion("type", [
  z.strictObject({ type: z.literal("cuboid"), bounds }),
  z.strictObject({ type: z.literal("walls"), bounds }),
  z.strictObject({ type: z.literal("floor"), bounds }),
  z.strictObject({ type: z.literal("sphere"), center: coordinate, radius: geometryRadius }),
  z.strictObject({ type: z.literal("ellipsoid"), center: coordinate,
    radii: z.tuple([geometryRadius, geometryRadius, geometryRadius]) }),
  z.strictObject({ type: z.literal("cylinder"), base: coordinate, radius: geometryRadius, height }),
  z.strictObject({ type: z.literal("cone"), base: coordinate, radius: geometryRadius, height: height.min(2) }),
  z.strictObject({ type: z.literal("pyramid"), base: coordinate, radius: geometryRadius, height: height.min(2) }),
  z.strictObject({ type: z.literal("polyline"), points: z.array(coordinate).min(2).max(16) }),
  z.strictObject({ type: z.literal("spline"), points: z.tuple([coordinate, coordinate, coordinate]) }),
  z.strictObject({ type: z.literal("polygon"), vertices: z.array(coordinate).min(3).max(16), height }),
]);
const strideAxis = z.int().min(-127).max(127);
const mirror = z.enum(["none", "x", "z"]);
const pasteFields = {
  clipboard_id: z.string().regex(/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/),
  destination: coordinate,
  rotation: z.union([z.literal(0), z.literal(90), z.literal(180), z.literal(270)]),
  mirror,
  ignore_air: z.boolean(),
};
const terrainNoise = z.strictObject({
  seed, scale: z.int().min(1).max(512), base_height: coordinateLimit, amplitude: z.int().min(0).max(64),
  octaves: z.int().min(1).max(6), persistence_milli: z.int().min(0).max(1000),
  lacunarity_milli: z.int().min(1000).max(3000), falloff: z.int().min(0).max(32),
  smooth: z.int().min(0).max(3), profile: z.enum(["plain", "ridge", "valley"]),
});
const layerCoordinate = z.int().min(0).max(63);
const terrainLayer = z.strictObject({
  depth: z.tuple([layerCoordinate, layerCoordinate]), height: z.tuple([coordinateLimit, coordinateLimit]),
  slope: z.tuple([layerCoordinate, layerCoordinate]), pattern,
});
export const worldEditAnalysis = { bounds, spacing: z.int().min(1).max(32) };

export const worldEditSeed = seed.optional();
export const worldEditSteps = z.array(z.discriminatedUnion("type", [
  z.strictObject({ type: z.literal("set"), bounds, pattern }),
  z.strictObject({ type: z.literal("replace"), bounds, mask, pattern }),
  z.strictObject({ type: z.literal("copy"), bounds }),
  z.strictObject({ type: z.literal("paste"), ...pasteFields }),
  z.strictObject({ type: z.literal("repeat"), ...pasteFields, count: z.int().min(2).max(8),
    stride: z.tuple([strideAxis, strideAxis, strideAxis]), alternate_mirror: mirror }),
  z.strictObject({ type: z.literal("shape"), shape: geometry, fill: z.enum(["solid", "shell"]), pattern, mask: mask.optional() }),
  z.strictObject({ type: z.literal("connect"), bounds,
    families: z.array(z.enum(["stairs", "fences", "panes", "walls", "gates"])).min(1).max(5) }),
  z.strictObject({ type: z.literal("door"), base: coordinate, block: z.strictObject({
    id: z.string().regex(/^minecraft:[a-z0-9_]{1,57}_door$/),
    properties: z.strictObject({
      facing: z.enum(["north", "east", "south", "west"]).optional(),
      hinge: z.enum(["left", "right"]).optional(),
      open: z.enum(["true", "false"]).optional(),
    }).optional(),
  }) }),
  z.strictObject({ type: z.literal("terrain"), bounds, noise: terrainNoise,
    mode: z.enum(["raise", "carve", "cut_and_fill"]), foundation: pattern,
    layers: z.array(terrainLayer).max(8), mask: mask.optional() }),
])).min(1).max(8);
