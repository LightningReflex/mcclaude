import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import { allowedResource, Assets, provider, validatePng, validateTexturePack } from "../mcp-server/dist/bluemap-provider.js";

const serverId = "12345678-1234-1234-1234-123456789abc";
const env = { MCCLAUDE_BLUEMAP_SERVER: serverId, MCCLAUDE_BLUEMAP_ORIGIN: "http://127.0.0.1:8123",
  MCCLAUDE_BLUEMAP_CHROMIUM: "chromium" };
const configured = provider(serverId, env);
for (const origin of ["http://localhost:8123", "http://127.1:8123", "http://127.0.0.1:8123/", "http://[::1]:8123",
  "http://user:pass@127.0.0.1:8123", "https://127.0.0.1:8123", "http://127.0.0.1:65536"]) {
  assert.throws(() => provider(serverId, { ...env, MCCLAUDE_BLUEMAP_ORIGIN: origin }), { code: "bluemap_private_provider_invalid" });
}
assert.throws(() => provider("other", env), { code: "bluemap_private_provider_not_configured" });
assert.equal(allowedResource(`${configured.origin}/index.html`, configured, "world"), "/index.html");
assert.equal(allowedResource(`${configured.origin}/maps/world/tiles/0/x-1/z0.prbm?reload=1`, configured, "world"),
  "/maps/world/tiles/0/x-1/z0.prbm");
for (const target of ["/maps/other/settings.json", "/maps/world/live/players.json", "/maps/world/tiles/1/x0/z0.png",
  "/assets/custom.js", "/maps/world/%2e%2e/settings.json", "file:///test", "http://127.0.0.1:8124/index.html"]) {
  assert.equal(allowedResource(new URL(target, configured.origin).href, configured, "world"), null, target);
}
assert.throws(() => validatePng("data:image/png;base64,AAAA", 320, 256), { code: "bluemap_png_invalid" });
assert.throws(() => validateTexturePack(Buffer.from('[{"texture":"http://127.0.0.1:8123/private.png"}]')),
  { code: "bluemap_texture_unsupported" });
const oversized = Buffer.from("89504e470d0a1a0a0000000d494844520000100000001000000000", "hex");
assert.throws(() => validateTexturePack(Buffer.from(JSON.stringify([{ texture: `data:image/png;base64,${oversized.toString("base64")}` }]))),
  { code: "bluemap_resource_limit" });

let requests = 0;
const http = createServer((request, response) => {
  requests++;
  if (request.url === "/index.html") {
    response.writeHead(302, { Location: "/arbitrary" }).end();
  } else if (request.url === "/assets/index-C9G9M4iE.js") {
    response.end("unknown script");
  } else {
    response.end("unused");
  }
});
http.listen(0, "127.0.0.1");
await once(http, "listening");
const assets = new Assets({ ...configured, port: http.address().port }, AbortSignal.timeout(2000));
try {
  await assert.rejects(assets.load("/index.html"), { code: "bluemap_provider_unavailable" });
  assert.equal(requests, 1, "Redirect must never reach the provider");
  await assert.rejects(assets.load("/assets/index-C9G9M4iE.js"), { code: "bluemap_webapp_unverified" });

  const beforeCapture = requests;
  const capture = new Assets({ ...configured, port: http.address().port }, AbortSignal.timeout(10000));
  const first = capture.load("/settings.json");
  for (let i = 0; i < 500; i++) assert.equal(capture.load("/settings.json"), first);
  const cached = await first;
  assert.equal(requests - beforeCapture, 1);
  for (let i = 0; i < 319; i++) {
    await capture.load(`/maps/world/tiles/0/x${String(i).split("").join("/")}/z0.prbm`);
  }
  assert.equal(requests - beforeCapture, 320);
  assert.equal(await capture.load("/settings.json"), cached);
  assert.equal(requests - beforeCapture, 320);
  assert.throws(() => capture.load("/maps/world/settings.json"), { code: "bluemap_resource_limit" });
  assert.equal(requests - beforeCapture, 320, "The 321st distinct path must not reach the provider");
} finally {
  http.close();
}
console.log("Private provider origin, path, redirect, asset pin, PNG bounds and distinct asset budget passed");
