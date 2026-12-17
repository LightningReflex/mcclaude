import assert from "node:assert/strict";
import { terrainReady } from "../mcp-server/dist/bluemap-renderer.js";

const area = { tx: -1, tz: 1, rx: 4, rz: 4 };
const key = "x-1z1";
const model = { geometry: { attributes: { position: { count: 3 } } } };
const requests = [];
const manager = {
  currentlyLoading: 0, loadTimeout: 1, tiles: new Map([[key, { model }]]),
  tryLoadTile(x, z) {
    const id = `x${x}z${z}`;
    if (this.tiles.has(id)) return false;
    this.tiles.set(id, {});
    this.currentlyLoading++;
    requests.push([x, z]);
    return true;
  },
};
const image = { complete: false, naturalWidth: 16 };
globalThis.bluemap = { mapViewer: { map: { hiresTileManager: manager, loadedTextures: [{ image }] } } };
try {
  assert.equal(terrainReady(area), false, "A pending batch is not idle");
  assert.equal(requests.length, 0);
  manager.loadTimeout = null;
  assert.equal(terrainReady(area), false);
  assert.equal(manager.currentlyLoading, 8);
  assert.equal(terrainReady(area), false);
  assert.equal(requests.length, 8);
  manager.currentlyLoading = 0;
  assert.equal(terrainReady(area), false);
  assert.deepEqual(requests, Array.from({ length: 9 }, (_, i) => [i - 5, -3]));
  manager.currentlyLoading = 0;
  assert.equal(terrainReady(area), false, "Textures are still loading");
  image.complete = true;
  assert.equal(terrainReady(area), true);
  assert.equal(requests.length, 9);
  const low = { ...manager, tiles: new Map(), loadTimeout: 1 };
  globalThis.bluemap.mapViewer.map.lowresTileManager = [low];
  const distant = { ...area, rx: 1, rz: 1, distant: true };
  assert.equal(terrainReady(distant), false);
  low.loadTimeout = null;
  assert.equal(terrainReady(distant), false);
  assert.deepEqual(requests.slice(9), [[-2, 0], [-1, 0], [0, 0]]);
  low.currentlyLoading = 0;
  assert.equal(terrainReady(distant), true, "Missing distant terrain is optional");
  manager.tiles.delete(key);
  assert.equal(terrainReady(area), false, "The central mesh is required");
} finally {
  delete globalThis.bluemap;
}
console.log("BlueMap tile queue, edge coverage, textures and central mesh passed");
