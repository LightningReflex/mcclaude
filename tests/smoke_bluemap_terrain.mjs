import assert from "node:assert/strict";
import { planTerrain, readTerrain, startTerrain, terrainReady } from "../mcp-server/dist/bluemap-renderer.js";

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

const camera = { focus: [-4, 106, 45], distance: 95, yaw: 35, pitch: 42 };
const grid = { tileSize: [32, 32], translate: [2, 2], scale: [1, 1] };
const plan = (overrides = {}, width = 960, distant = true) =>
  planTerrain({ camera: { ...camera, ...overrides }, width, height: 640 }, grid, distant);
const wide = plan();
assert.equal(wide.selected.length, 56);
assert.equal(plan({}, 960, false).selected.length, 81);
assert.equal(plan({ distance: 28 }).selected.length, 25);
assert.notDeepEqual(wide.selected, plan({}, 320).selected);
assert.notDeepEqual(wide.selected, plan({ pitch: 85 }).selected);
for (const yaw of [-90, 90]) {
  const { selected, tx, tz, radius, rx, rz } = plan({ yaw });
  assert.ok(radius <= 224 && selected.length <= 56);
  assert.equal(new Set(selected.map(t => t.key)).size, selected.length);
  assert.ok(selected.every(t => Math.abs(t.a - tx) <= rx && Math.abs(t.b - tz) <= rz));
  assert.ok(selected.some(t => t.a === tx && t.b === tz));
  assert.ok(selected.reduce((sum, t) => sum + t.a - tx, 0) * yaw > 0);
}

const events = [];
const position = { set(x, y, z) { Object.assign(this, { x, y, z }); } };
const high = { ...manager, tiles: new Map([[key, { model }]]),
  scene: { position: { set() {} }, updateMatrixWorld() {} } };
globalThis.bluemap = { mapViewer: {
  map: { hiresTileManager: high, lowresTileManager: [] },
  controlsManager: { position, updateCamera() { events.push(position.y); } },
  loadMapArea() {}, camera: { updateMatrixWorld() {} },
  render() { events.push("draw"); },
  raycaster: { setFromCamera() {}, intersectObjects(objects) {
    assert.deepEqual(objects, [model]);
    return [{ point: position }];
  } },
  renderer: { domElement: { toDataURL() { events.push("read"); return "image"; } } },
} };
try {
  startTerrain({ x: -4, y: 106, z: 45, yaw: 0.6, angle: 0.8, distance: 95,
    radius: wide.radius, keys: wide.selected.map(t => t.key) });
  assert.equal(high.tryLoadTile(100, 100), false);
  position.y = 79; // Simulate the asynchronous startup height correction.
  assert.deepEqual(readTerrain().hit, camera.focus);
  assert.deepEqual(events, [106, 106, "draw", "read"]);
} finally {
  delete globalThis.pinCaptureCamera;
  delete globalThis.bluemap;
}
console.log("BlueMap camera sampling, path filtering and synchronous camera readback passed");
