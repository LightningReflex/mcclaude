import { openSync, readSync, closeSync, fstatSync, constants } from "node:fs";
import { join, isAbsolute } from "node:path";
import { gunzipSync } from "node:zlib";
import { setTimeout as sleep } from "node:timers/promises";
import { ViewError } from "./bluemap-provider.js";
import { refreshFor } from "./bluemap-refresh.js";

interface View {
  world_id: string; map_id: string; camera: { focus: number[] };
  framed_change_bounds?: { min: number[]; max: number[] };
}

// BlueMap 5.31's file storage uses gzip NBT with one 64x64 array of
// region completion seconds. Never use the file mtime for an individual region.
const prefix = Buffer.from("0a00000b00116c6173742d7570646174652d74696d657300001000","hex");
function read(path: string, header = false) {
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const stat = fstatSync(fd);
    if (!stat.isFile() || (header ? stat.size < 8192 : stat.size > 32768)) throw Error();
    const buf = Buffer.alloc(header ? 8192 : stat.size);
    if (readSync(fd, buf, 0, buf.length, 0) !== buf.length) throw Error();
    return buf;
  } finally { closeSync(fd); }
}

export function regionTime(compressed: Buffer, x: number, z: number) {
  const bytes = gunzipSync(compressed, { maxOutputLength: 16412 });
  if (bytes.length !== 16412 || bytes.at(-1) !== 0 || !bytes.subarray(0,prefix.length).equals(prefix)) throw Error();
  return bytes.readUInt32BE(prefix.length + 4 * ((z & 63) * 64 + (x & 63)));
}

export function snapshot(root: string, view: View) {
  const {min, max} = view.framed_change_bounds ?? {min:view.camera.focus, max:view.camera.focus};
  const chunk = (x: number) => Math.floor(x / 16);
  const x0 = chunk(min[0]), z0 = chunk(min[2]), x1 = chunk(max[0]), z1 = chunk(max[2]);
  if (x1 < x0 || z1 < z0 || x1-x0 > 11 || z1-z0 > 11) throw Error();
  const states = new Map<string, Buffer>();
  const regions = new Map<string, Buffer>();
  const stamps = [];
  let newest = 0, oldest = Infinity, behind = false;
  const now = Math.floor(Date.now()/1000);
  for (let z=z0; z<=z1; z++) for (let x=x0; x<=x1; x++) {
    const rx = x >> 5, rz = z >> 5;
    const state = join(root,"bluemap/web/maps/world/rstate/regions","x"+(rx>>6),"z"+(rz>>6)+".regions.dat");
    const file = join(root,"world/dimensions/minecraft/overworld/region","r."+rx+"."+rz+".mca");
    if (!states.has(state)) states.set(state, read(state));
    if (!regions.has(file)) regions.set(file, read(file,true));
    const head = regions.get(file)!;
    const offset = 4*((z&31)*32+(x&31));
    const saved = head.readUInt32BE(4096+offset);
    const processed = regionTime(states.get(state)!,rx,rz);
    if (!head.readUInt32BE(offset) || !saved || saved>now+1 || processed>now+1) throw Error();
    if (processed<=saved) behind=true;
    stamps.push([head.readUInt32BE(offset),saved]);
    newest=Math.max(newest,saved);
    oldest=Math.min(oldest,processed);
  }
  return { behind, stamps:JSON.stringify(stamps), newest, oldest, count:stamps.length };
}

export async function savedView(server: string, view: View, signal: AbortSignal, wait: number) {
  const root = process.env.MCCLAUDE_BLUEMAP_LOCAL_ROOT;
  if (!root || server !== process.env.MCCLAUDE_BLUEMAP_SERVER?.toLowerCase() ||
      view.world_id !== process.env.MCCLAUDE_BLUEMAP_LOCAL_WORLD || view.map_id !== "world") return null;
  const end = Date.now()+wait;
  do {
    signal.throwIfAborted();
    if (refreshFor(server)?.recoveryRequired) {
      throw new ViewError("bluemap_reconciliation_required", "Unattributed native edit, rejected replay or tracking overflow. Never replay a native edit automatically. Reconcile signed requests if possible. Otherwise verify all writes stopped, save and wait for BlueMap, then reconnect this MCP process.");
    }
    if (refreshFor(server)?.unresolved) {
      throw new ViewError("bluemap_edit_unconfirmed", "A write reply was lost. Reconcile it with the original arguments and idempotency key before capture.");
    }
    try {
      if (!isAbsolute(root)) throw Error();
      const state = snapshot(root,view);
      if (!refreshFor(server)?.pending && !state.behind) return state;
    } catch {
      throw new ViewError("bluemap_freshness_unavailable","Cannot verify the local saved chunks and BlueMap 5.31 region state.");
    }
    if (Date.now()>=end) break;
    await sleep(Math.min(500,Math.max(1,end-Date.now())),undefined,{signal});
  } while (true);
  throw new ViewError("bluemap_refresh_pending","An edit or saved region is awaiting BlueMap. Retry capture after rendering catches up.");
}
