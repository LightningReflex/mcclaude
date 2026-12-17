import { gzipSync } from "node:zlib";
import { createRequire } from "node:module";
import { statSync } from "node:fs";
import { isAbsolute } from "node:path";
import { z } from "zod";
import { allowedResource, Assets, BLUE_MAP_VERSION, provider, validatePixels, validatePng, validateTexturePack, ViewError,
  WEBAPP_ENTRY } from "./bluemap-provider.js";

const require = createRequire(import.meta.url);
const MAX_TIME = 16_000;
const VERIFIED_FOR = 60_000;
const VIEW_SCOPED_ERRORS = new Set([
  "bluemap_map_unavailable", "bluemap_map_unsupported", "bluemap_map_data_unavailable",
  "bluemap_view_no_terrain", "bluemap_texture_unsupported", "bluemap_resource_limit",
]);
const PAIR = z.tuple([z.int().min(-30_000_000).max(30_000_000), z.int().min(-30_000_000).max(30_000_000)]);
const coordinate = z.int().min(-30_000_000).max(30_000_000);
const focus = z.tuple([coordinate, coordinate, coordinate]);
const mapId = z.string().regex(/^[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}$/);
const cameraFields = {
  focus, distance: z.int().min(24).max(160), yaw: z.int().min(-179).max(179), pitch: z.int().min(25).max(85),
};
export const captureInput = {
  view: z.discriminatedUnion("kind", [
    z.strictObject({ kind: z.literal("camera"), world_id: z.uuid(), ...cameraFields }),
    z.strictObject({ kind: z.literal("operation"),
      operation_id: z.string().regex(/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/) }),
  ]),
  map_id: mapId.optional(),
  width: z.int().min(256).max(960).default(640),
  height: z.int().min(256).max(640).default(480),
};
export const resolvedView = z.object({
  success: z.literal(true), world_id: z.uuid(), world_name: z.string().max(128), map_id: mapId,
  version: z.literal(BLUE_MAP_VERSION), camera: z.strictObject(cameraFields),
  server_epoch: z.uuid(), policy_revision: z.string().regex(/^[0-9]+$/),
  width: captureInput.width.unwrap(), height: captureInput.height.unwrap(),
  framed_change_bounds: z.strictObject({ min: focus, max: focus }).optional(),
});
type View = z.infer<typeof resolvedView>;

// The optional operator-provisioned module is deliberately outside the installed MCP bundle.
interface Route {
  request(): { url(): string; method(): string };
  abort(): Promise<void>;
  fulfill(data: { status?: number; body: Buffer | string; contentType: string; headers?: Record<string, string> }): Promise<void>;
}
interface Page {
  goto(url: string, opts: { waitUntil: "domcontentloaded"; timeout: number }): Promise<unknown>;
  waitForFunction<T>(fn: (value: T) => unknown, value: T, opts: { timeout: number }): Promise<unknown>;
  evaluate<T, R>(fn: (value: T) => R, value: T): Promise<Awaited<R>>;
}
interface Browser {
  close(): Promise<void>;
  isConnected(): boolean;
  newContext(opts: object): Promise<{
    route(pattern: string, handler: (route: Route) => Promise<void>): Promise<void>;
    routeWebSocket(pattern: string, handler: (route: { close(): Promise<void> }) => void): Promise<void>;
    newPage(): Promise<Page>;
  }>;
}
interface Chromium { launch(opts: object): Promise<Browser> }

function browserFor(executable: string): Chromium {
  try {
    if (!isAbsolute(executable) || !statSync(executable).isFile()
        || require("playwright-core/package.json").version !== "1.66.0") throw new Error("Unverified executable or library.");
    return (require("playwright-core") as { chromium: Chromium }).chromium;
  } catch {
    throw new ViewError("bluemap_browser_unavailable", "The optional private Chromium and Playwright core are unavailable.");
  }
}

function browserEnvironment(): Record<string, string> {
  const result: Record<string, string> = {};
  for (const [name, value] of Object.entries(process.env)) {
    if (value && /^(path|systemroot|windir|systemdrive|temp|tmp|tmpdir|home|localappdata|xdg_runtime_dir)$/i.test(name)) {
      result[name] = value;
    }
  }
  return result;
}

function untilStopped<T>(work: Promise<T>, signal: AbortSignal): Promise<T> {
  let stop: () => void;
  const interrupted = new Promise<never>((_, reject) => {
    stop = () => reject(signal.reason);
    if (signal.aborted) stop();
    else signal.addEventListener("abort", stop, { once: true });
  });
  return Promise.race([work, interrupted]).finally(() => signal.removeEventListener("abort", stop));
}

// No cookies, markers, add-on scripts, external endpoints or live updates in this context.
function viewSettings(map: string) {
  return { version: BLUE_MAP_VERSION, maps: [map], mapDataRoot: "maps", liveDataRoot: "maps", useCookies: false,
    clientDecompression: true, resolutionDefault: 1, hiresSliderDefault: 0, lowresSliderDefault: 0,
    minZoomDistance: 24, maxZoomDistance: 160, scripts: [], styles: [] };
}
const mapSettings = z.object({
  perspectiveView: z.literal(true),
  hires: z.object({ tileSize: z.tuple([z.int().min(32).max(128), z.int().min(32).max(128)]),
    scale: z.tuple([z.literal(1), z.literal(1)]), translate: PAIR }),
  // Accept only the standard 5.31 grid. Ignore other layouts and higher levels.
  lowres: z.object({ tileSize: z.tuple([z.literal(500), z.literal(500)]),
    lodFactor: z.literal(5), lodCount: z.int().positive() }).optional().catch(undefined),
  skyColor: z.array(z.number().min(0).max(1)).min(3).max(4).optional(),
  ambientLight: z.number().min(0).max(1).optional(),
  skyLight: z.number().min(0).max(1).optional(),
});
const siteSettings = z.object({
  version: z.literal(BLUE_MAP_VERSION), maps: z.array(mapId).max(64), mapDataRoot: z.literal("maps"),
  clientDecompression: z.literal(false),
});

// Project a grid of rays through 5.31's 75-degree vertical field of view.
// Sampling several elevations prioritizes visible valleys as well as the focus
// plane. This is a fetch heuristic only. The viewer owns projection and drawing.
export function planTerrain({ camera, width, height }: Pick<View, "camera" | "width" | "height">,
  grid: z.infer<typeof mapSettings>["hires"], hasDistant: boolean) {
  const { focus: [x, , z], distance, yaw, pitch } = camera;
  const [sx, sz] = grid.tileSize, [dx, dz] = grid.translate;
  const tileX = (v: number) => Math.floor((v - dx) / sx);
  const tileZ = (v: number) => Math.floor((v - dz) / sz);
  const tx = tileX(x), tz = tileZ(z);
  const base = distance + 64;
  const count = (2 * Math.floor(base / sx) + 1) * (2 * Math.floor(base / sz) + 1);
  // Keep the original rectangle for small views and maps without a fallback.
  const prioritize = hasDistant && count > 25;
  const radius = prioritize ? Math.min(224, base + 64) : base;
  const rx = Math.floor(radius / sx), rz = Math.floor(radius / sz);
  const scores = new Map<string, number>();
  const rad = Math.PI / 180;
  const sin = Math.sin(pitch * rad), cos = Math.cos(pitch * rad);
  const fx = Math.sin(yaw * rad), fz = -Math.cos(yaw * rad);
  const half = Math.tan(37.5 * rad);
  if (prioritize) {
    for (const drop of [0, 24, 48]) {
      for (let row = -24; row <= 24; row++) {
        const up = row * half / 24;
        const down = sin - up * cos;
        if (down <= 0) continue;
        const depth = (distance * sin + drop) / down;
        const forward = depth * (cos + up * sin) - distance * cos;
        for (let col = -32; col <= 32; col++) {
          const side = col * half * width / (32 * height) * depth;
          const a = tileX(x + forward * fx - side * fz);
          const b = tileZ(z + forward * fz + side * fx);
          const key = `x${a}z${b}`;
          scores.set(key, (scores.get(key) ?? 0) + 1);
        }
      }
    }
  }
  const candidates = [];
  for (let a = tx - rx; a <= tx + rx; a++) {
    for (let b = tz - rz; b <= tz + rz; b++) {
      const ring = Math.max(Math.abs(a - tx), Math.abs(b - tz));
      const key = `x${a}z${b}`;
      const score = scores.get(key) ?? 0;
      if (!prioritize || ring <= 2 || score) candidates.push({ a, b, key, ring, score });
    }
  }
  candidates.sort((a, b) => Number(b.ring <= 2) - Number(a.ring <= 2) || b.score - a.score || a.ring - b.ring);
  return { tx, tz, rx, rz, radius, selected: candidates.slice(0, prioritize ? Math.min(count, 56) : count) };
}

interface Vector { x: number; y: number; z: number; set(x: number, y: number, z: number): void }
interface Tile { model?: { geometry?: { attributes?: { position?: { count: number } } } } }
interface TileManager {
  currentlyLoading: number; loadTimeout: number | null; tiles: Map<string, Tile>;
  tryLoadTile(x: number, z: number): boolean;
  scene: { position: Vector; updateMatrixWorld(): void };
}
interface Viewer {
  data: { mapState: string };
  controlsManager: { controls: null; position: Vector; distance: number; rotation: number; angle: number;
    tilt: number; ortho: number; updateCamera(): void };
  map?: { data: { id: string }; loadedTextures: { image: { complete: boolean; naturalWidth: number } }[];
    hiresTileManager?: TileManager; lowresTileManager: TileManager[] };
  camera: { updateMatrixWorld(): void };
  raycaster: { setFromCamera(point: { x: number; y: number }, camera: Viewer["camera"]): void;
    intersectObjects(objects: unknown[]): { point: Vector }[] };
  renderer: { domElement: { width: number; height: number; toDataURL(type: string): string } };
  render(delta: number): void;
  loadMapArea(x: number, z: number, hi: number, lo: number): void;
}
type BrowserGlobals = typeof globalThis & {
  bluemap?: { mapViewer: Viewer };
  pinCaptureCamera?: () => void;
};

// Playwright serializes this function into the pinned 5.31 viewer.
export function terrainReady({ tx, tz, rx, rz, distant }: { distant?: boolean; tx: number; tz: number; rx: number; rz: number }) {
  const map = (globalThis as BrowserGlobals).bluemap?.mapViewer.map;
  const tiles = distant ? map?.lowresTileManager[0] : map?.hiresTileManager;
  // The last request in a batch can finish before the next batch starts.
  if (!map || !tiles || tiles.currentlyLoading || tiles.loadTimeout !== null) return false;
  // BlueMap's spiral stops before the last negative-Z row. Use its deduplicating
  // loader within the same tile bounds and eight-request concurrency limit.
  for (let x = tx - rx; x <= tx + rx && tiles.currentlyLoading < 8; x++) {
    tiles.tryLoadTile(x, tz - rz);
  }
  return tiles.currentlyLoading === 0
    && (distant || (tiles.tiles.get(`x${tx}z${tz}`)?.model?.geometry?.attributes?.position?.count ?? 0) > 0)
    && map.loadedTextures.every(texture => texture.image.complete && texture.image.naturalWidth > 0);
}

// Keep both browser callbacks self-contained for Playwright serialization.
export function startTerrain({ x, y, z, yaw, angle, distance, radius, keys }: {
  x: number; y: number; z: number; yaw: number; angle: number; distance: number; radius: number; keys: string[];
}) {
  const globals = globalThis as BrowserGlobals;
  const viewer = globals.bluemap!.mapViewer;
  // Start with both sliders at zero. Filter the viewer spiral before its
  // first load, and independently enforce the same paths in the route.
  const manager = viewer.map!.hiresTileManager!;
  const load = manager.tryLoadTile.bind(manager);
  const allowed = new Set(keys);
  manager.tryLoadTile = (a, b) => allowed.has(`x${a}z${b}`) && load(a, b);
  globals.pinCaptureCamera = () => {
    const control = viewer.controlsManager;
    control.controls = null;
    control.position.set(x, y, z);
    control.rotation = yaw;
    control.angle = angle;
    control.distance = distance;
    control.tilt = control.ortho = 0;
    control.updateCamera();
  };
  globals.pinCaptureCamera();
  viewer.loadMapArea(x, z, radius, 0);
}

export function readTerrain() {
  const globals = globalThis as BrowserGlobals;
  const viewer = globals.bluemap!.mapViewer;
  // Startup can adjust focus height after the first pin. Draw and read back in
  // one browser task so neither interactive controls nor a stale frame can win.
  globals.pinCaptureCamera!();
  viewer.render(0);
  const manager = viewer.map!.hiresTileManager!;
  const meshes = [...manager.tiles.values()].map(tile => tile.model).filter(Boolean);
  const canvas = viewer.renderer.domElement;
  // The pinned viewer raycaster verifies rendered terrain at the image centre, rather than a sky-only PNG.
  viewer.camera.updateMatrixWorld();
  manager.scene.position.set(0, 0, 0);
  manager.scene.updateMatrixWorld();
  viewer.raycaster.setFromCamera({ x: 0, y: 0 }, viewer.camera);
  const hit = viewer.raycaster.intersectObjects(meshes)[0]?.point;
  return { data: hit ? canvas.toDataURL("image/png") : "", tiles: meshes.length,
    distant: [...(viewer.map!.lowresTileManager[0]?.tiles.values() ?? [])].filter(tile => tile.model).length,
    hit: hit ? [hit.x, hit.y, hit.z] : null };
}

let busy = false;
let last: { server: string; origin: string; at: number; code: string | null } | undefined;

export function privateViewVerified(server: string) {
  last = { server, origin: provider(server).origin, at: Date.now(), code: null };
}

export function withPrivateRenderer(data: Record<string, unknown>, server: string): Record<string, unknown> {
  const features = data.features as Record<string, unknown> | undefined;
  const rendering = features?.rendering as Record<string, unknown> | undefined;
  if (!features || !rendering || rendering.capture_protocol !== 1 || rendering.api_available !== true
      || rendering.version !== BLUE_MAP_VERSION) return data;
  let reason: string | null = "bluemap_renderer_unverified";
  try {
    const config = provider(server);
    browserFor(config.executable);
    if (last?.server === server && last.origin === config.origin
        && (last.code === "bluemap_renderer_cleanup_unverified" || Date.now() - last.at < VERIFIED_FOR)) reason = last.code;
  } catch (error) {
    reason = error instanceof ViewError ? error.code : "bluemap_browser_unavailable";
  }
  return { ...data, features: { ...features, rendering: { ...rendering, private_renderer: {
    available: reason === null, private: true, unavailable_reason: reason,
  } } } };
}

export async function renderView(server: string, view: View, signal: AbortSignal) {
  if (busy) throw new ViewError("bluemap_renderer_busy", "One private capture is already in progress.");
  const config = provider(server);
  const chromium = browserFor(config.executable);
  const timeout = AbortSignal.timeout(MAX_TIME);
  const lifetime = AbortSignal.any([signal, timeout]);
  const assets = new Assets(config, lifetime);
  const rendering = AbortSignal.any([lifetime, assets.stop.signal]);
  const within = <T>(work: Promise<T>) => untilStopped(work, rendering);
  const mapRoot = `/maps/${view.map_id}`;

  let browser: Browser | undefined;
  const close = () => { if (browser) void browser.close().catch(() => undefined); };
  busy = true;
  lifetime.addEventListener("abort", close, { once: true });
  assets.stop.signal.addEventListener("abort", close, { once: true });
  try {
    const site = await assets.load("/settings.json");
    const rawSettings = siteSettings.safeParse(site.status === 200 ? JSON.parse(site.body.toString("utf8")) : null);
    if (!rawSettings.success) throw new ViewError("bluemap_webapp_unverified", "The provider settings do not match the supported 5.31 webapp.");
    if (!rawSettings.data.maps.includes(view.map_id)) throw new ViewError("bluemap_map_unavailable", "The private webapp does not serve the resolved map.");
    const settings = await assets.load(`${mapRoot}/settings.json`);
    if (settings.status === 404) throw new ViewError("bluemap_map_unavailable", "The private provider has no settings for this map.");
    const checkedMap = mapSettings.safeParse(JSON.parse(settings.body.toString("utf8")));
    if (!checkedMap.success) throw new ViewError("bluemap_map_unsupported", "The map does not offer a supported high-resolution perspective view.");
    const [x, y, z] = view.camera.focus;
    const distant = checkedMap.data.lowres;
    const { tx, tz, rx, rz, radius, selected } = planTerrain(view, checkedMap.data.hires, !!distant);
    const lx = Math.floor(x / 500), lz = Math.floor(z / 500);
    const tilePath = (a: number, b: number, level = 0) => `${mapRoot}/tiles/${level}/x${String(a).replaceAll(/([0-9])/g, "$1/")}z${String(b).replaceAll(/([0-9])(?!$)/g, "$1/")}.${level ? "png" : "prbm"}`;
    const central = await assets.load(tilePath(tx, tz));
    if (central.status !== 200 || central.decodedLength === 0) {
      throw new ViewError("bluemap_map_data_unavailable", "BlueMap has no high-resolution tile at the focus.");
    }
    const textures = await assets.load(`${mapRoot}/textures.json`);
    if (textures.status !== 200) throw new ViewError("bluemap_map_data_unavailable", "BlueMap has no usable map textures.");
    validateTexturePack(textures.body);
    const packedTextures = gzipSync(textures.body);
    // Validate the actual executable page before it can enter the browser.
    const webapp = await Promise.all([assets.load(WEBAPP_ENTRY), assets.load("/assets/index-C9G9M4iE.js"),
      assets.load("/assets/index-C6zAnFcX.css")]);
    if (webapp.some(asset => asset.status !== 200)) {
      throw new ViewError("bluemap_webapp_unverified", "The private provider is missing required BlueMap 5.31 assets.");
    }
    lifetime.throwIfAborted();
    browser = await chromium.launch({ executablePath: config.executable, headless: true, chromiumSandbox: true,
      timeout: 5000, env: browserEnvironment(), args: [
        "--disable-background-networking", "--disable-component-update", "--disable-sync", "--use-gl=angle",
        "--use-angle=swiftshader", "--enable-unsafe-swiftshader",
      ] });
    lifetime.throwIfAborted();
    const context = await within(browser.newContext({ viewport: { width: view.width, height: view.height }, deviceScaleFactor: 1,
      offline: true, locale: "en-US", serviceWorkers: "block", acceptDownloads: false }));
    await within(context.routeWebSocket("**/*", route => { void route.close().catch(() => undefined); }));
    const tiles = new Set(selected.map(({ a, b }) => tilePath(a, b)));
    if (distant) {
      for (let a = lx - 1; a <= lx + 1; a++) {
        for (let b = lz - 1; b <= lz + 1; b++) tiles.add(tilePath(a, b, 1));
      }
    }
    let routeFailure: unknown;
    await within(context.route("**/*", async route => {
      try {
        const request = route.request();
        // Only the offline viewer sees .gz aliases. Never forward them to the provider.
        const url = new URL(request.url());
        if (url.pathname.endsWith(".prbm.gz") || url.pathname === `${mapRoot}/textures.json.gz`) {
          url.pathname = url.pathname.slice(0, -3);
        }
        const path = request.method() === "GET" ? allowedResource(url.href, config, view.map_id) : null;
        if (!path || path.startsWith(`${mapRoot}/tiles/`) && !tiles.has(path)) return await route.abort();
        if (path === "/settings.json") {
          return await route.fulfill({ contentType: "application/json", body: JSON.stringify(viewSettings(view.map_id)) });
        }
        if (path === `${mapRoot}/settings.json`) {
          return await route.fulfill({ contentType: "application/json", body: JSON.stringify({
            ...checkedMap.data, name: view.map_id, startPos: [x, z], lowres: distant ? { ...distant, lodCount: 1 } : { lodCount: 0 },
          }) });
        }
        if (path === `${mapRoot}/textures.json`) {
          return await route.fulfill({ body: packedTextures, contentType: "application/octet-stream" });
        }
        const { status, body, type } = await assets.load(path);
        // The level-one PNG stacks colour and height data, including a one-pixel border.
        if (status === 200 && path.startsWith(`${mapRoot}/tiles/1/`)) validatePixels(body, 501, 1002);
        const headers = path === WEBAPP_ENTRY ? { "Content-Security-Policy":
          "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'; img-src 'self' data: blob:; connect-src 'self'; base-uri 'none'; form-action 'none'" } : undefined;
        await route.fulfill({ status, body, contentType: type, headers });
      } catch (error) {
        routeFailure ??= error;
        await route.abort().catch(() => undefined);
      }
    }));
    const page = await within(context.newPage());
    const yaw = view.camera.yaw * Math.PI / 180;
    const angle = (90 - view.camera.pitch) * Math.PI / 180;
    // BlueMap 5.31's public share URL format uses orbit angles in radians.
    await within(page.goto(`${config.origin}${WEBAPP_ENTRY}#${view.map_id}:${x}:${y}:${z}:${view.camera.distance}:${yaw}:${angle}:0:0:perspective`,
      { waitUntil: "domcontentloaded", timeout: 5000 }));
    await within(page.waitForFunction(map => {
      const viewer = (globalThis as BrowserGlobals).bluemap?.mapViewer;
      return viewer?.map?.data.id === map && viewer.data.mapState === "loaded";
    }, view.map_id, { timeout: 6000 }));
    await within(page.evaluate(startTerrain, { x, y, z, yaw, angle, distance: view.camera.distance,
      radius, keys: selected.map(tile => tile.key) }));
    await within(page.waitForFunction(terrainReady, {
      tx, tz, rx, rz,
    }, { timeout: MAX_TIME }));
    if (distant) {
      // Start the second queue after the first to preserve the eight-load bound.
      await within(page.evaluate(({ x, z, radius }) => {
        (globalThis as BrowserGlobals).bluemap!.mapViewer.loadMapArea(x, z, radius, 500);
      }, { x, z, radius }));
      await within(page.waitForFunction(terrainReady, { tx: lx, tz: lz, rx: 1, rz: 1, distant: true },
        { timeout: MAX_TIME }));
    }
    const captured = await within(page.evaluate(readTerrain, undefined));
    if (routeFailure) throw routeFailure;
    lifetime.throwIfAborted();
    if (!captured.hit) throw new ViewError("bluemap_view_no_terrain", "No rendered terrain is visible at the centre of this camera.");
    const image = validatePng(captured.data, view.width, view.height);
    return { image, capturedAt: new Date().toISOString(), coverage: {
      requested_tile_radius_blocks: radius, loaded_high_resolution_tiles: captured.tiles,
      loaded_low_resolution_tiles: captured.distant, center_hit: captured.hit, framed_change_bounds: view.framed_change_bounds ?? null } };
  } catch (error) {
    const viewError = assets.stop.signal.reason instanceof ViewError ? assets.stop.signal.reason
      : timeout.aborted || signal.reason?.name === "TimeoutError"
        ? new ViewError("bluemap_capture_timeout", "The private capture exceeded its deadline.")
      : signal.aborted ? new ViewError("bluemap_capture_cancelled", "The capture was cancelled.")
      : error instanceof ViewError ? error : new ViewError("bluemap_renderer_unready", "The private renderer could not verify a usable map view.");
    if (!signal.aborted && !VIEW_SCOPED_ERRORS.has(viewError.code)) {
      last = { server, origin: config.origin, at: Date.now(), code: viewError.code };
    }
    throw viewError;
  } finally {
    lifetime.removeEventListener("abort", close);
    assets.stop.signal.removeEventListener("abort", close);
    assets.stop.abort();
    try {
      if (browser) await untilStopped(browser.close(), AbortSignal.timeout(2500));
    } catch {
      if (browser?.isConnected()) {
        const code = "bluemap_renderer_cleanup_unverified";
        last = { server, origin: config.origin, at: Date.now(), code };
        throw new ViewError(code, "Browser closure could not be verified. Restart the MCP process before capturing again.");
      }
    } finally {
      busy = browser?.isConnected() ?? false;
    }
  }
}
