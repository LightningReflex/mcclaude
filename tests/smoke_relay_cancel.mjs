import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { on, once } from "node:events";
import { createServer } from "node:net";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { WebSocket } from "../intermediate-server/node_modules/ws/wrapper.mjs";

const relayEntry = fileURLToPath(new URL("../intermediate-server/dist/index.js", import.meta.url));
const addressProbe = createServer().listen(0, "127.0.0.1");
await once(addressProbe, "listening");
const { port } = addressProbe.address();
await new Promise(resolve => addressProbe.close(resolve));

const relay = spawn(process.execPath, [relayEntry], { env: { ...process.env, PORT: String(port) } });
const terminal = new AbortController();
const deadline = setTimeout(() => terminal.abort(), 10_000);
const signal = terminal.signal;
const http = "http://127.0.0.1:" + port;
const headers = { "X-Token-Hash": "disposable-fixture", "Content-Type": "application/octet-stream" };

async function check(supportsCancel) {
  const ws = new WebSocket(http.replace("http", "ws") + "/ws/plugin?token_hash=disposable-fixture&name=test", {
    headers: supportsCancel ? { "X-McClaude-Rpc-Cancel": "1" } : {},
  });
  let frames = on(ws, "message", { signal });
  const received = async () => (await frames.next()).value;
  const fetchRequest = (url, requestSignal) =>
    fetch(url, { method: "POST", headers, body: Buffer.from([1, 2, 3]), signal: requestSignal });
  const requestId = async () => {
    const [frame, isBinary] = await received();
    assert.equal(isBinary, false);
    const request = JSON.parse(frame);
    assert.equal(request.type, "rpc");
    const [payload, binary] = await received();
    assert.equal(binary, true);
    assert.deepEqual(payload, Buffer.from([1, 2, 3]));
    return request.id;
  };

  try {
    await once(ws, "open", { signal });
    const { servers } = await fetch(http + "/api/servers", { headers, signal }).then(res => res.json());
    const url = http + "/api/servers/" + servers[0].id + "/rpc";
    const cancel = new AbortController();
    const first = fetchRequest(url, AbortSignal.any([signal, cancel.signal])).catch(err => err);
    const id = await requestId();
    cancel.abort();
    assert.equal((await first).name, "AbortError");
    if (supportsCancel) {
      const [frame, isBinary] = await received();
      assert.equal(isBinary, false);
      assert.deepEqual(JSON.parse(frame), { id, type: "rpc_cancel" });
    } else {
      const silent = Symbol("silent");
      assert.equal(await Promise.race([received(), delay(200, silent)]), silent);
      await frames.return();
      frames = on(ws, "message", { signal });
    }

    const second = fetchRequest(url, signal);
    const next = await requestId();
    assert.notEqual(next, id);
    const bytes = Buffer.from([0, 123, 255]);
    ws.send(JSON.stringify({ id: next, stream: "start" }));
    ws.send(bytes);
    ws.send(JSON.stringify({ id: next, stream: "end" }));
    const response = await second;
    assert.equal(response.status, 200);
    assert.deepEqual(Buffer.from(await response.arrayBuffer()), bytes);
  } finally {
    await frames.return();
    ws.terminate();
  }
}

try {
  for await (const [chunk] of on(relay.stdout, "data", { signal })) {
    if (chunk.toString().includes("Listening on port")) break;
  }
  await check(false);
  await check(true);
  console.log("PASS legacy relay framing and negotiated cancellation");
} finally {
  clearTimeout(deadline);
  relay.kill();
}
