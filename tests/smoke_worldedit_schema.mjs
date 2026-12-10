import assert from "node:assert/strict";
import { Client } from "../mcp-server/node_modules/@modelcontextprotocol/sdk/dist/esm/client/index.js";
import { StdioClientTransport } from "../mcp-server/node_modules/@modelcontextprotocol/sdk/dist/esm/client/stdio.js";
import { worldEditSteps } from "../mcp-server/dist/worldedit-schemas.js";

const client = new Client({ name: "worldedit-schema-smoke", version: "1" });
try {
  await client.connect(new StdioClientTransport({ command: process.execPath, args: ["mcp-server/dist/index.js"], stderr: "pipe" }));
  const { tools } = await client.listTools();
  const schema = tools.find(tool => tool.name === "worldedit_preview_plan").inputSchema;
  const nodes = [];
  function collect(value) {
    if (value === null || typeof value !== "object") return;
    if (value.properties?.type && value.required?.includes("type")) nodes.push(value);
    for (const child of Object.values(value)) collect(child);
  }
  collect(schema);
  const typeNames = new Set(nodes.map(node => node.properties.type.const ?? node.properties.type.enum?.[0]));
  for (const name of ["set", "replace", "conditional", "simplex", "block", "material", "simplex_threshold", "y_range", "existing"]) {
    assert(typeNames.has(name), name);
  }
  assert(nodes.every(node => node.additionalProperties === false));
  assert.match(JSON.stringify(schema), /"\$ref":/);
  assert(JSON.stringify(schema).length < 20_000, "Published recursion must be compact");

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
  console.log("Published strict recursive WorldEdit plan schema passed");
} finally {
  await client.close();
}
