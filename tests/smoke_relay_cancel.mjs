import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createHash, randomUUID } from "node:crypto";
import { on, once } from "node:events";
import { createServer } from "node:net";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath } from "node:url";
import { WebSocket } from "../intermediate-server/node_modules/ws/wrapper.mjs";
import { encryptRaw, decryptRaw } from "../mcp-server/dist/crypto.js";

const relayEntry = fileURLToPath(new URL("../intermediate-server/dist/index.js", import.meta.url));
const addressProbe = createServer().listen(0, "127.0.0.1");
await once(addressProbe, "listening");
const { port } = addressProbe.address();
await new Promise(resolve => addressProbe.close(resolve));

const relay = spawn(process.execPath, [relayEntry], {
  env: { ...process.env, PORT: String(port) }, windowsHide: true,
});
const terminal = new AbortController();
const deadline = setTimeout(() => terminal.abort(), 10_000);
const signal = terminal.signal;
const http = "http://127.0.0.1:" + port;
const headers = { "X-Token-Hash": "disposable-fixture", "Content-Type": "application/octet-stream" };

function plugin(name, headers = {}, tokenHash = "disposable-fixture") {
  const url = new URL("/ws/plugin", http.replace("http", "ws"));
  url.searchParams.set("token_hash", tokenHash);
  url.searchParams.set("name", name);
  return new WebSocket(url, { headers });
}

async function check(supportsCancel) {
  const ws = plugin(supportsCancel ? "current" : "legacy", supportsCancel ? { "X-McClaude-Rpc-Cancel": "1" } : {});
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
    const url = http + "/api/servers/" + servers.find(server => server.name === (supportsCancel ? "current" : "legacy")).id + "/rpc";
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

async function checkOwnership() {
  const owner = randomUUID();
  const incumbent = plugin("duplicate", { "X-McClaude-Owner": owner });
  const incumbentFrames = on(incumbent, "message", { signal });
  let replacement;
  try {
    await once(incumbent, "open", { signal });
    for (const competing of [{}, { "X-McClaude-Owner": randomUUID() }, {}]) {
      const [code] = await once(plugin("duplicate", competing), "close", { signal });
      assert.equal(code, 4009);
      assert.equal(incumbent.readyState, WebSocket.OPEN);
    }
    const { servers } = await fetch(http + "/api/servers", { headers, signal }).then(res => res.json());
    const url = http + "/api/servers/" + servers.find(server => server.name === "duplicate").id + "/rpc";
    const request = () => fetch(url, { method: "POST", headers, signal, body: Buffer.from([1]) });
    const readId = async frames => {
      const { value: [start, isBinary] } = await frames.next();
      assert.equal(isBinary, false);
      assert.equal((await frames.next()).value[1], true);
      return JSON.parse(start).id;
    };
    const sendFrameGroup = (socket, id, byte) => {
      socket.send(JSON.stringify({ id, stream: "start" }));
      socket.send(Buffer.from([byte]));
      socket.send(JSON.stringify({ id, stream: "end" }));
    };

    const oldRequest = request();
    const oldId = await readId(incumbentFrames);
    // Keep the old socket from observing or acknowledging the close handshake.
    incumbent.pause();
    const superseded = once(incumbent, "close", { signal });
    replacement = plugin("duplicate", { "X-McClaude-Owner": owner });
    const replacementFrames = on(replacement, "message", { signal });
    await once(replacement, "open", { signal });
    const retired = await oldRequest;
    assert.equal(retired.status, 502);
    assert.match((await retired.json()).error, /replaced.*may have run/i);
    assert.equal(incumbent.readyState, WebSocket.OPEN);

    const newRequest = request();
    const newId = await readId(replacementFrames);
    sendFrameGroup(incumbent, oldId, 1);
    sendFrameGroup(replacement, newId, 2);
    const routed = await newRequest;
    assert.equal(routed.status, 200);
    assert.deepEqual(Buffer.from(await routed.arrayBuffer()), Buffer.from([2]));

    incumbent.resume();
    assert.equal((await superseded)[0], 4008);
    const active = await fetch(http + "/api/servers", { headers, signal }).then(res => res.json());
    assert.equal(active.servers.find(server => server.name === "duplicate").online, true);
    await replacementFrames.return();
  } finally {
    incumbent.resume();
    incumbent.terminate();
    replacement?.terminate();
    await incumbentFrames.return();
  }
}

async function checkUnsupportedPlugin() {
  const token = "old-plugin-fixture";
  const hash = createHash("sha256").update(token).digest("hex");
  const ws = plugin("old", {}, hash);
  let child;
  let id;
  ws.on("message", (frame, binary) => {
    if (!binary) {
      id = JSON.parse(frame).id;
      return;
    }
    const { type } = JSON.parse(decryptRaw(token, frame).toString());
    const reply = encryptRaw(token, Buffer.from(JSON.stringify({ result: null, error: "Unknown message type: " + type })));
    ws.send(JSON.stringify({ id, stream: "start" }));
    ws.send(reply);
    ws.send(JSON.stringify({ id, stream: "end" }));
  });
  try {
    await once(ws, "open", { signal });
    const { servers } = await fetch(http + "/api/servers", { headers: { "X-Token-Hash": hash }, signal }).then(res => res.json());
    const entry = fileURLToPath(new URL("../mcp-server/dist/index.js", import.meta.url));
    child = spawn(process.execPath, [entry], {
      windowsHide: true,
      env: { ...process.env, MCCLAUDE_URL: http, MCCLAUDE_TOKEN: token }, stdio: ["pipe", "pipe", "ignore"],
    });
    const lines = createInterface({ input: child.stdout });
    const send = message => child.stdin.write(JSON.stringify({ jsonrpc: "2.0", ...message }) + "\n");
    send({ id: 1, method: "initialize", params: {
      protocolVersion: "2025-03-26", capabilities: {}, clientInfo: { name: "fixture", version: "0" },
    } });
    send({ method: "notifications/initialized" });
    for (const [offset, name] of ["tail_console", "wait_for_console"].entries()) {
      send({ id: offset + 2, method: "tools/call", params: { name, arguments: { server: servers[0].id } } });
    }
    let responses = 0;
    for await (const [line] of on(lines, "line", { signal })) {
      const reply = JSON.parse(line);
      if (reply.id === 1) continue;
      assert.equal(reply.result.isError, true);
      assert.equal(reply.result.structuredContent.error.code, "console_capability_unavailable");
      if (++responses === 2) break;
    }
    lines.close();
  } finally {
    child?.kill();
    ws.terminate();
  }
}

try {
  for await (const [chunk] of on(relay.stdout, "data", { signal })) {
    if (chunk.toString().includes("Listening on port")) break;
  }
  await check(false);
  await check(true);
  await checkOwnership();
  await checkUnsupportedPlugin();
  console.log("PASS legacy framing, negotiated cancellation, duplicate ownership, and unsupported console capability");
} finally {
  clearTimeout(deadline);
  relay.kill();
}
