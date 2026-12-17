import assert from "node:assert/strict";
import { Client } from "../mcp-server/node_modules/@modelcontextprotocol/sdk/dist/esm/client/index.js";
import { StdioClientTransport } from "../mcp-server/node_modules/@modelcontextprotocol/sdk/dist/esm/client/stdio.js";
import Ajv from "../mcp-server/node_modules/ajv/dist/ajv.js";
import addFormats from "../mcp-server/node_modules/ajv-formats/dist/index.js";
import { worldEditAnalysis, worldEditSteps } from "../mcp-server/dist/worldedit-schemas.js";
import { captureInput } from "../mcp-server/dist/bluemap-renderer.js";

const client = new Client({ name: "worldedit-schema-smoke", version: "1" });
try {
  await client.connect(new StdioClientTransport({ command: process.execPath, args: ["mcp-server/dist/index.js"], stderr: "pipe" }));
  const { tools } = await client.listTools();
  const ajv = addFormats(new Ajv());
  const validators = new Map();
  // Draft-07 allows tuple items, but Codex skips the entire tool if items is an array.
  function checkDiscovery(node, name) {
    if (!node || typeof node !== "object") return;
    assert(!Array.isArray(node.items), name + " publishes tuple items");
    for (const child of Object.values(node)) checkDiscovery(child, name);
  }
  for (const { name, inputSchema } of tools) {
    checkDiscovery(inputSchema, name);
    validators.set(name, ajv.compile(inputSchema));
  }
  const server = "12345678-1234-4234-8234-123456789abc";
  for (const [focus, valid] of [
    [[1, 2, 3], true], [[1, 2], false], [[1, 2, 3, 4], false],
    [[1, 2.5, 3], false], [[1, 2, 30_000_001], false],
  ]) {
    const view = { kind: "camera", world_id: server, focus, distance: 28, yaw: 35, pitch: 85 };
    const bounds = { min: focus, max: [4, 5, 6] };
    const steps = [{ type: "copy", bounds }];
    assert.equal(captureInput.view.safeParse(view).success, valid);
    assert.equal(worldEditAnalysis.bounds.safeParse(bounds).success, valid);
    assert.equal(worldEditSteps.safeParse(steps).success, valid);
    assert.equal(validators.get("capture_world_view")({ server, view }), valid);
    assert.equal(validators.get("worldedit_analyze_region")({ server, world_id: server, bounds, spacing: 1 }), valid);
    assert.equal(validators.get("worldedit_preview_plan")({ server, world_id: server, steps }), valid);
  }
  const schema = tools.find(tool => tool.name === "worldedit_preview_plan").inputSchema;
  const nodes = [];
  function collect(value) {
    if (value === null || typeof value !== "object") return;
    if (value.properties?.type && value.required?.includes("type")) nodes.push(value);
    for (const child of Object.values(value)) collect(child);
  }
  collect(schema);
  const typeNames = new Set(nodes.map(node => node.properties.type.const ?? node.properties.type.enum?.[0]));
  for (const name of ["set", "replace", "copy", "paste", "conditional", "simplex", "block", "material", "simplex_threshold",
    "y_range", "existing", "shape", "repeat", "connect", "door", "terrain", "cuboid", "walls", "floor", "sphere", "ellipsoid",
    "cylinder", "cone", "pyramid", "polyline", "spline", "polygon"]) {
    assert(typeNames.has(name), name);
  }
  assert(nodes.every(node => node.additionalProperties === false));
  assert.match(JSON.stringify(schema), /"\$ref":/);
  assert(JSON.stringify(schema).length < 32_000, "Published recursion must be compact");

  const step = {
    type: "replace", bounds: { min: [0, 100, 0], max: [1, 101, 1] },
    mask: { type: "all", masks: [{ type: "y_range", min_y: 100, max_y: 101 }, { type: "existing" }] },
    pattern: { type: "conditional", mask: { type: "simplex_threshold", scale: 15, seed: 7, min: 0, max: 1000 },
      then: { type: "block", block: { id: "minecraft:orange_wool" } }, else: { type: "existing" } },
  };
  assert(worldEditSteps.safeParse([step]).success);
  assert(!worldEditSteps.safeParse([{ ...step, mask: { type: "air", extra: true } }]).success);
  assert(!worldEditSteps.safeParse([{ ...step, mask: { type: "block_state" } }]).success);
  assert(!worldEditSteps.safeParse([{ ...step, pattern: { ...step.pattern, else: undefined } }]).success);
  const clip = "12345678-1234-1234-1234-123456789abc.12345678-1234-1234-1234-123456789abc";
  const paste = { type: "paste", clipboard_id: clip, destination: [0, 100, 0], rotation: 90, mirror: "x", ignore_air: true };
  assert(worldEditSteps.safeParse([paste]).success);
  assert(!worldEditSteps.safeParse([{ ...paste, rotation: 45 }]).success);
  assert(!worldEditSteps.safeParse([{ ...paste, ignore_air: "false" }]).success);
  const repeat = { ...paste, type: "repeat", count: 2, stride: [1, 0, 0], alternate_mirror: "z" };
  assert(worldEditSteps.safeParse([repeat]).success);
  assert(!worldEditSteps.safeParse([{ ...repeat, count: 9 }]).success);
  const sphere = { type: "shape", fill: "shell", shape: { type: "sphere", center: [2, 100, 4], radius: 5 }, pattern: step.pattern };
  assert(worldEditSteps.safeParse([sphere]).success);
  assert(!worldEditSteps.safeParse([{ ...sphere, shape: { ...sphere.shape, radius: 32 } }]).success);
  assert(!worldEditSteps.safeParse([{ type: "door", base: [3, 100, 4],
    block: { id: "minecraft:oak_door", properties: { half: "top" } } }]).success);
  const analysis = tools.find(tool => tool.name === "worldedit_analyze_region").inputSchema;
  assert(analysis.required.includes("spacing") && analysis.required.includes("bounds"));
  const terrain = { type: "terrain", bounds: step.bounds, mode: "raise", foundation: { type: "block", block: { id: "minecraft:stone" } },
    noise: { seed: 1, scale: 13, base_height: 101, amplitude: 10, octaves: 3, persistence_milli: 500,
      lacunarity_milli: 2000, falloff: 2, smooth: 1, profile: "ridge" }, layers: [] };
  assert(worldEditSteps.safeParse([terrain]).success);
  const layer = { depth: [0, 1], height: [50, 100], slope: [0, 10], pattern: terrain.foundation };
  assert(worldEditSteps.safeParse([{ ...terrain, layers: [layer] }]).success);
  for (const depth of [[0], [0, 1, 2], [0, 64]]) {
    assert(!worldEditSteps.safeParse([{ ...terrain, layers: [{ ...layer, depth }] }]).success);
  }
  assert(!worldEditSteps.safeParse([{ ...terrain, noise: { ...terrain.noise, smooth: 4 } }]).success);
  assert(!worldEditSteps.safeParse([{ ...terrain, mode: "implicit_carve" }]).success);
  console.log("Published strict recursive WorldEdit plan schema passed");
} finally {
  await client.close();
}
