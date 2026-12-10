import assert from "node:assert/strict";
import { withOptionalFeatureCapabilities } from "../mcp-server/dist/feature-schemas.js";

const legacy = { success: true, skript: { version: "2.17.2", available: true } };
const extended = withOptionalFeatureCapabilities(legacy);
assert.deepEqual(extended.skript, legacy.skript);
assert.equal(extended.schema_version, 2);
assert.equal(extended.features.worldedit.unavailable_reason, "worldedit_capability_unavailable");
assert.equal(extended.features.rendering.unavailable_reason, "rendering_capability_unavailable");
assert.equal(legacy.features, undefined);

const current = { ...extended, features: { worldedit: { available: true } } };
assert.equal(withOptionalFeatureCapabilities(current), current);
console.log("Capability compatibility smoke passed");
