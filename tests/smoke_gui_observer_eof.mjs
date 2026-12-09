import assert from "node:assert/strict";
import { decryptRaw, encryptRaw } from "../mcp-server/dist/crypto.js";

const token = "disposable-gui-observer-test";
process.env.MCCLAUDE_TOKEN = token;
process.env.MCCLAUDE_URL = "http://127.0.0.1:1";
const closed = [];
let dispatched;
const started = new Promise(resolve => { dispatched = resolve; });
globalThis.fetch = async (url, init) => {
  const [, id] = url.match(/\/servers\/([^/]+)\/rpc$/u);
  const { type } = JSON.parse(decryptRaw(token, Buffer.from(init.body)).toString());
  if (type === "gui_observer_close") closed.push(id);
  if (type === "gui_read") {
    if (id.startsWith("missing-")) return Response.json({ error: "Server not found" }, { status: 404 });
    if (id === "offline") return Response.json({ error: "Server offline" }, { status: 503 });
    if (id === "relay-timeout") return Response.json({ error: "The operation may have run." }, { status: 502 });
    if (id === "first-cancelled") {
      dispatched();
      return new Promise((_, reject) => {
        init.signal.addEventListener("abort", () => reject(init.signal.reason), { once: true });
      });
    }
    assert.notEqual(id, "already-cancelled");
  }
  const payload = JSON.stringify({ result: { session_id: "fixture", slots: [] }, error: null });
  return new Response(encryptRaw(token, Buffer.from(payload)));
};

const api = await import("../mcp-server/dist/api.js");
assert.equal((await api.guiRead("successful-0", "Smoke")).ok, true);
const controller = new AbortController();
const cancelled = api.guiRead("first-cancelled", "Smoke", controller.signal);
await started;
controller.abort();
await assert.rejects(cancelled, { name: "AbortError" });
await assert.rejects(api.guiRead("already-cancelled", "Smoke", controller.signal), { name: "AbortError" });
assert.equal((await api.guiRead("relay-timeout", "Smoke")).ok, false);
assert.equal((await api.guiRead("offline", "Smoke")).ok, false);
for (let i = 0; i < 160; i++) {
  assert.equal((await api.guiRead(`missing-${i}`, "Smoke")).ok, false);
}
for (let i = 1; i < 126; i++) {
  assert.equal((await api.guiRead(`successful-${i}`, "Smoke")).ok, true);
}
const refused = await api.guiRead("successful-126", "Smoke");
assert.equal(refused.data.error.code, "gui_observer_limit");
await api.closeGuiObservers();
assert.equal(closed.length, 128);
assert.deepEqual(new Set(closed), new Set([
  ...Array.from({ length: 126 }, (_, i) => `successful-${i}`), "first-cancelled", "relay-timeout",
]));
console.log("PASS graceful EOF retains confirmed and uncertain observers after failed requests");
