import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createHash } from "node:crypto";
import { once } from "node:events";
import { createInterface } from "node:readline";
import { setTimeout as delay } from "node:timers/promises";
import { encryptRaw, decryptRaw } from "../mcp-server/dist/crypto.js";

// The caller supplies the ID and cursor of its disposable Paper fixture.
const [server, stream_id, current, entry] = process.argv.slice(2);
const token = process.env.MCCLAUDE_TOKEN;
const url = process.env.MCCLAUDE_URL + "/api/servers/" + server + "/rpc";
const hash = createHash("sha256").update(token).digest("hex");
const cursor = Number(current);
const riskFreeFilter = "no-output-for-the-eof-fixture";
const bootDeadline = AbortSignal.timeout(45_000);
let deadline;
const fillers = new AbortController();
const child = spawn(process.execPath, ["--import", "data:text/javascript,setInterval(()=>{},1000)", entry], {
  windowsHide: true,
  stdio: ["pipe", "pipe", "inherit"],
});
const lines = createInterface({ input: child.stdout });
let ready;
const initialized = new Promise(resolve => { ready = resolve; });
const busy = new Set();
lines.on("line", line => {
  const message = JSON.parse(line);
  if (message.id === 1) ready();
  if (message.result?.structuredContent?.error?.code === "console_wait_limit") busy.add(message.id);
});

function send(message) {
  child.stdin.write(JSON.stringify({ jsonrpc: "2.0", ...message }) + "\n");
}

async function wait(client_id, timeout_ms, signal = deadline) {
  const rpc = { type: "console_wait", data: { stream_id, cursor, client_id, timeout_ms, contains: riskFreeFilter } };
  const response = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/octet-stream", "X-Token-Hash": hash },
    body: encryptRaw(token, Buffer.from(JSON.stringify(rpc))),
    signal,
  });
  assert.equal(response.status, 200);
  return JSON.parse(decryptRaw(token, Buffer.from(await response.arrayBuffer())).toString()).result;
}

async function observe(predicate) {
  while (!deadline.aborted) {
    const page = await wait("eof-probe", 40);
    if (predicate(page)) return;
    await delay(20);
  }
  throw new Error("Wait slot state did not change");
}

let settled = 0;
let pending = [];
const busyReply = page => page.error?.code === "console_wait_limit";
let requestId = 1;
function sendWait() {
  send({ id: ++requestId, method: "tools/call", params: {
    name: "wait_for_console", arguments: { server, stream_id, cursor, timeout_ms: 20_000, contains: riskFreeFilter },
  } });
}

try {
  send({ id: 1, method: "initialize", params: {
    protocolVersion: "2025-03-26", capabilities: {}, clientInfo: { name: "eof-fixture", version: "0" },
  } });
  await Promise.race([initialized, once(child, "exit", { signal: bootDeadline }).then(() => {
    throw new Error("MCP exited before initialization");
  })]);
  deadline = AbortSignal.timeout(12_000);
  send({ method: "notifications/initialized" });
  sendWait();
  pending = Array.from({ length: 15 }, (_, i) => (async () => {
    const requestSignal = AbortSignal.any([deadline, fillers.signal]);
    while (busyReply(await wait("eof-filler-" + Math.floor(i / 4), 20_000, requestSignal))) {
      await delay(50, undefined, { signal: requestSignal });
    }
  })().catch(error => error).finally(() => settled++));
  // The hard limit proves all 15 direct waits and the MCP child's wait are installed.
  await observe(page => {
    if (busyReply(page)) return true;
    if (busy.has(requestId)) sendWait();
    return false;
  });
  child.stdin.end();
  await observe(page => page.status === "timeout");
  assert.equal(settled, 0, "A filler timed out before EOF freed the MCP slot");
  assert.equal(child.exitCode, null, "The child must stay alive due to the independent keepalive");
} finally {
  fillers.abort();
  lines.close();
  child.kill();
  await Promise.allSettled(pending);
}

const ordinary = spawn(process.execPath, [entry], { stdio: ["pipe", "ignore", "inherit"], windowsHide: true });
try {
  const exit = once(ordinary, "exit", { signal: AbortSignal.timeout(45_000) });
  ordinary.stdin.end();
  const [code] = await exit;
  assert.equal(code, 0);
} finally {
  if (ordinary.exitCode === null) ordinary.kill();
}
console.log("PASS stdin EOF frees a live plugin slot with the MCP process held alive, and permits ordinary exit");
