import { createHash } from "node:crypto";
import { get } from "node:http";
import { gunzipSync, gzipSync, inflateSync } from "node:zlib";

export class ViewError extends Error {
  constructor(readonly code: string, message: string) { super(message); }
}

export const BLUE_MAP_VERSION = "5.31";
export const WEBAPP_ENTRY = "/index.html";
export const MAX_IMAGE_BYTES = 2_000_000;
const MAX_ASSETS = 320;
const MAX_ASSET_BYTES = 2 * 1024 * 1024;
const MAX_EXPANDED_BYTES = 8 * 1024 * 1024;
// Dense 5.31 terrain can exceed 8 MiB per tile and 140 MiB across a single view.
// Keep the larger allowance specific to terrain and cap all response bodies together.
const MAX_TILE_BYTES = 12 * 1024 * 1024;
const MAX_WIRE_BYTES = 36 * 1024 * 1024;
const MAX_BODY_BYTES = 160 * 1024 * 1024;

// Exact shipped HTML and executable assets from the BlueMap 5.31 Paper webapp.zip.
const verified = new Map([
  [WEBAPP_ENTRY, "4354a5c762f15fd4972090c94572064c4f8d32c21153d7d4c835e02e2bf47ac7"],
  ["/assets/index-C9G9M4iE.js", "45c9a75eeb4a631663d2b579c443a40ffe047446eb312234799c47c446a9d8d9"],
  ["/assets/index-C6zAnFcX.css", "d636ff1f765594f23adcfab5c21baed9edd93d1f42b209261fa643307cbcecfd"],
]);
const extras = new Set([
  "/assets/logo.png", "/assets/logoCircle512.png", "/assets/logoCircle64.png", "/assets/favicon-DEN7TZ5X.png",
  "/assets/Quicksand-BuVPtn-J.ttf", "/assets/manifest-vz4Wm4Dd.webmanifest", "/lang/en.conf", "/lang/settings.conf",
]);
const mime = new Map([
  [".js", "text/javascript"], [".css", "text/css"], [".json", "application/json"], [".png", "image/png"],
  [".ttf", "font/ttf"], [".webmanifest", "application/manifest+json"], [".prbm", "application/octet-stream"], [".conf", "text/plain"],
]);

export interface Provider {
  readonly origin: string;
  readonly port: number;
  readonly executable: string;
}

export function provider(server: string, env = process.env): Provider {
  if (env.MCCLAUDE_BLUEMAP_SERVER?.toLowerCase() !== server.toLowerCase() || !env.MCCLAUDE_BLUEMAP_ORIGIN) {
    throw new ViewError("bluemap_private_provider_not_configured", "No private BlueMap provider is configured for this server.");
  }
  const origin = env.MCCLAUDE_BLUEMAP_ORIGIN;
  const match = /^http:\/\/127\.0\.0\.1:([1-9][0-9]{0,4})$/.exec(origin);
  if (!match || Number(match[1]) > 65535) {
    throw new ViewError("bluemap_private_provider_invalid", "The private provider must be an explicit IPv4 loopback HTTP origin.");
  }
  if (!env.MCCLAUDE_BLUEMAP_CHROMIUM) {
    throw new ViewError("bluemap_browser_unavailable", "No optional Chromium executable is configured.");
  }
  return { origin: new URL(origin).origin, port: Number(match[1]), executable: env.MCCLAUDE_BLUEMAP_CHROMIUM };
}

export function mapResource(path: string, map: string): boolean {
  const root = `/maps/${map}/`;
  if (!path.startsWith(root)) return false;
  const relative = path.slice(root.length);
  return relative === "settings.json" || relative === "textures.json"
    || /^tiles\/1\/x-?(?:[0-9]\/){1,7}z-?(?:[0-9]\/){0,6}[0-9]\.png$/.test(relative)
    || /^tiles\/0\/x-?(?:[0-9]\/){1,7}z-?(?:[0-9]\/){0,6}[0-9]\.prbm$/.test(relative);
}

export function allowedResource(raw: string, configured: Provider, map: string): string | null {
  const url = new URL(raw);
  if (url.origin !== configured.origin || url.username || url.password) return null;
  // The viewer may revalidate the same resource with a query. It never needs a query at the provider.
  const path = url.pathname;
  return verified.has(path) || extras.has(path) || path === "/settings.json" || mapResource(path, map) ? path : null;
}

export interface Resource { status: number; body: Buffer; type: string; decodedLength: number }

// BlueMap textures arrive as inline PNGs. Bound browser decode work and reject URL-backed textures.
export function validateTexturePack(body: Buffer) {
  const entries: unknown = JSON.parse(body.toString("utf8"));
  if (!Array.isArray(entries) || entries.length === 0 || entries.length > 4096) {
    throw new ViewError("bluemap_resource_limit", "The map's texture pack exceeds its entry budget.");
  }
  const prefix = "data:image/png;base64,";
  let pixels = 0;
  for (const entry of entries) {
    const texture = entry?.texture;
    if (typeof texture !== "string" || !texture.startsWith(prefix) || texture.length > 128_000) {
      throw new ViewError("bluemap_texture_unsupported", "The map contains an unsupported or oversized texture.");
    }
    const header = Buffer.from(texture.slice(prefix.length, prefix.length + 36), "base64");
    if (header.length < 24 || header.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a"
        || header.toString("ascii", 12, 16) !== "IHDR") {
      throw new ViewError("bluemap_texture_unsupported", "The map contains an invalid PNG texture.");
    }
    const width = header.readUInt32BE(16), height = header.readUInt32BE(20);
    if (width < 1 || height < 1 || width > 512 || height > 2048) {
      throw new ViewError("bluemap_resource_limit", "The map contains a texture outside its dimension budget.");
    }
    pixels += width * height;
    if (pixels > 8_000_000) {
      throw new ViewError("bluemap_resource_limit", "The map's texture pack exceeds its pixel budget.");
    }
  }
}

export class Assets {
  private count = 0;
  private wireBytes = 0;
  private bodyBytes = 0;
  private readonly cache = new Map<string, Promise<Resource>>();
  readonly stop = new AbortController();

  constructor(private readonly configured: Provider, private readonly signal: AbortSignal) {}

  private stopForLimit(budget: string, limit: number): ViewError {
    const error = new ViewError("bluemap_resource_limit", `The private view exceeded its ${budget} limit (${limit}).`);
    this.stop.abort(error);
    return error;
  }

  load(path: string): Promise<Resource> {
    const existing = this.cache.get(path);
    if (existing) return existing;
    if (++this.count > MAX_ASSETS) throw this.stopForLimit("distinct asset path", MAX_ASSETS);
    const promise = this.fetch(path);
    this.cache.set(path, promise);
    return promise;
  }

  private fetch(path: string): Promise<Resource> {
    return new Promise((resolve, reject) => {
      // Direct numeric loopback only, no DNS, redirects, proxies, caller headers or ambient credentials.
      const request = get({ hostname: "127.0.0.1", port: this.configured.port, path, agent: false,
        signal: AbortSignal.any([this.signal, this.stop.signal]),
        headers: { "Accept-Encoding": "gzip, identity" } }, response => {
        const status = response.statusCode ?? 502;
        const type = path === WEBAPP_ENTRY ? "text/html" : mime.get(path.slice(path.lastIndexOf("."))) ?? "application/octet-stream";
        if (status !== 200) {
          response.destroy();
          // BlueMap's file provider returns 204 for tiles that have never been rendered.
          if (status === 404 || status === 204) resolve({ status: 404, body: Buffer.alloc(0), decodedLength: 0, type });
          else reject(new ViewError("bluemap_provider_unavailable", `The private provider did not return a usable resource (HTTP ${status}).`));
          return;
        }
        const buffers: Buffer[] = [];
        let length = 0;
        response.on("error", reject);
        response.on("data", (chunk: Buffer) => {
          length += chunk.length;
          this.wireBytes += chunk.length;
          if (length > MAX_ASSET_BYTES || this.wireBytes > MAX_WIRE_BYTES) {
            reject(length > MAX_ASSET_BYTES ? this.stopForLimit("single asset wire bytes", MAX_ASSET_BYTES)
              : this.stopForLimit("total wire bytes", MAX_WIRE_BYTES));
            response.destroy();
          } else {
            buffers.push(chunk);
          }
        });
        response.on("end", () => {
          const tile = path.endsWith(".prbm");
          const maximum = tile ? MAX_TILE_BYTES : MAX_EXPANDED_BYTES;
          const remaining = MAX_BODY_BYTES - this.bodyBytes;
          const limit = Math.min(maximum, remaining);
          const tooLarge = () => remaining < maximum ? this.stopForLimit("total decoded bytes", MAX_BODY_BYTES)
            : this.stopForLimit(tile ? "single terrain tile decoded bytes" : "single asset decoded bytes", maximum);
          try {
            let body = Buffer.concat(buffers, length);
            const encoding = response.headers["content-encoding"];
            if (encoding === "gzip") {
              // Synchronous decode reserves the remaining allowance across concurrent responses.
              body = gunzipSync(body, { maxOutputLength: Math.max(1, limit) });
            } else if (encoding && encoding !== "identity") {
              throw new ViewError("bluemap_provider_unavailable", "The private provider returned an unsupported encoding.");
            }
            if (body.length > limit) throw tooLarge();
            this.bodyBytes += body.length;
            const digest = verified.get(path);
            if (digest && createHash("sha256").update(body).digest("hex") !== digest) {
              throw new ViewError("bluemap_webapp_unverified", "The private webapp does not match the supported BlueMap 5.31 assets.");
            }
            // Cache and transport terrain in the viewer's native gzip format. Repack
            // exactly the bytes checked above, including for identity responses.
            resolve({ status, body: tile ? gzipSync(body, { level: 1 }) : body, decodedLength: body.length, type });
          } catch (error) {
            const code = error instanceof Error && "code" in error ? error.code : null;
            reject(code === "ERR_BUFFER_TOO_LARGE" ? tooLarge() : error);
          }
        });
      });
      request.on("error", reject);
    });
  }
}

export function validatePng(image: string, width: number, height: number): string {
  const prefix = "data:image/png;base64,";
  if (image.startsWith(prefix) && image.length > prefix.length + Math.ceil(MAX_IMAGE_BYTES / 3) * 4) {
    throw new ViewError("bluemap_resource_limit", `The private view exceeded its PNG byte limit (${MAX_IMAGE_BYTES}).`);
  }
  if (!image.startsWith(prefix)) {
    throw new ViewError("bluemap_png_invalid", "The browser did not produce a bounded PNG.");
  }
  const data = image.slice(prefix.length);
  const png = Buffer.from(data, "base64");
  if (png.length > MAX_IMAGE_BYTES) {
    throw new ViewError("bluemap_resource_limit", `The private view exceeded its PNG byte limit (${MAX_IMAGE_BYTES}).`);
  }
  if (png.toString("base64") !== data) throw new ViewError("bluemap_png_invalid", "Invalid PNG encoding.");
  validatePixels(png, width, height);
  return data;
}

export function validatePixels(png: Buffer, width: number, height: number) {
  if (png.length < 45
      || png.subarray(0, 8).toString("hex") !== "89504e470d0a1a0a"
      || png.readUInt32BE(8) !== 13 || png.toString("ascii", 12, 16) !== "IHDR"
      || png.readUInt32BE(16) !== width || png.readUInt32BE(20) !== height
      || png.subarray(-12).toString("hex") !== "0000000049454e44ae426082") {
    throw new ViewError("bluemap_png_invalid", "The browser PNG did not match the requested dimensions or format.");
  }
  const bits = png[24], color = png[25];
  if (bits !== 8 || color !== 2 && color !== 6 || png[26] !== 0 || png[27] !== 0 || png[28] !== 0) {
    throw new ViewError("bluemap_png_invalid", "The browser PNG uses an unsupported pixel format.");
  }
  const pixelData: Buffer[] = [];
  let cursor = 33;
  while (cursor < png.length - 12) {
    if (cursor + 12 > png.length - 12) break;
    const length = png.readUInt32BE(cursor);
    const kind = png.toString("ascii", cursor + 4, cursor + 8);
    if (kind === "IDAT" && length > 0) pixelData.push(png.subarray(cursor + 8, cursor + 8 + length));
    cursor += 12 + length;
  }
  if (!pixelData.length || cursor !== png.length - 12) {
    throw new ViewError("bluemap_png_invalid", "The browser PNG contains incomplete image data.");
  }
  const row = width * (color === 6 ? 4 : 3) + 1;
  try {
    const scanlines = inflateSync(Buffer.concat(pixelData), { maxOutputLength: row * height });
    if (scanlines.length !== row * height) throw new Error("Incomplete PNG scanlines.");
    for (let y = 0; y < height; y++) if (scanlines[y * row] > 4) throw new Error("Unsupported PNG scanline filter.");
  } catch {
    throw new ViewError("bluemap_png_invalid", "The browser PNG has invalid compressed pixels.");
  }
}
