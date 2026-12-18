import { tailConsole, sendCommandAs, sendCommand, worldEditOperation } from "./api.js";
import { setTimeout as sleep } from "node:timers/promises";

// Explicit local-operator opt-in only. BlueMap watches saved regions and coalesces
// the incremental updates. Never force-render a whole region after a small edit.
export class EditRefresh {
  private timer?: NodeJS.Timeout;
  private running = false;
  private failed = false;
  private readonly lifetime = new AbortController();
  private readonly lost = new Map<string, boolean>();
  private overflow = false;
  private nativeUnknown = false;
  private readonly uncertain = new Set<string>();
  private retries = 0;
  private submitting = 0;
  private generation = 0;
  private watching = 0;
  private first = 0;
  private due = 0;
  private readonly settled = new Set<string>();
  private readonly tracking = new Set<string>();
  constructor(private readonly save: () => Promise<boolean>, private readonly delay = 4000) {}

  get revision() { return this.generation; }

  begin() {
    this.submitting++;
    this.generation++;
    return () => { this.submitting--; };
  }

  // Only a signed replay of the same request can resolve a missing admission.
  // Never replay it here: admission belongs to the caller.
  submission(key: string) {
    const end = this.begin();
    return (outcome: "lost" | "admitted" | "rejected") => {
      if (outcome === "admitted") this.lost.delete(key);
      if (outcome === "lost" && !this.lost.has(key)) {
        if (this.lost.size < 1024) this.lost.set(key, false);
        else this.overflow = true;
      }
      if (outcome === "rejected" && this.lost.has(key)) this.lost.set(key, true);
      end();
    };
  }

  get recoveryRequired() { return this.nativeUnknown || this.overflow || [...this.lost.values()].includes(true); }

  get unresolved() { return this.nativeUnknown || this.overflow || this.lost.size > 0; }

  close() {
    this.lifetime.abort();
    clearTimeout(this.timer);
  }

  get pending() { return this.unresolved || this.submitting > 0 || this.uncertain.size > 0 || this.watching > 0 || this.running || this.failed || !!this.timer || this.tracking.size > 0; }

  changed() {
    if (this.lifetime.signal.aborted) return;
    this.generation++;
    this.retries = 0;
    this.first ||= Date.now();
    this.due = Math.min(this.first + 30000, Date.now() + this.delay);
    this.schedule();
  }

  private schedule() {
    if (this.lifetime.signal.aborted || this.running || this.timer) return;
    this.timer = setTimeout(async () => {
      this.timer = undefined;
      if (Date.now() < this.due) return this.schedule();
      this.running = true;
      this.due = this.first = 0;
      try { this.failed = !(await this.save()); }
      catch { this.failed = true; }
      finally {
        this.running = false;
        if (this.failed && !this.due && ++this.retries <= 2) this.due = Date.now() + 5000 * this.retries;
        if (this.due) this.schedule();
      }
    }, Math.max(0, this.due - Date.now()));
  }

  async dispatchNative<T extends {ok: boolean; data?: unknown}>(server: string, send: () => Promise<T>): Promise<T> {
    const end = this.begin();
    try {
      const result = await send();
      if (result.ok) void this.native(server, result.data);
      else this.nativeUnknown = true;
      return result;
    } catch (error) {
      this.nativeUnknown = true;
      throw error;
    } finally { end(); }
  }

  async native(server: string, receipt: unknown) {
    const row = receipt as { success?: boolean; output?: string[]; console_range?: { stream_id: string; end_cursor: number } };
    if (row?.success !== true) { this.nativeUnknown = true; return; }
    if (Array.isArray(row.output) && row.output.some(completed)) {
      if (row.output.some(changedBlocks)) this.changed();
      return;
    }
    const range = row.console_range;
    if (!range || this.watching >= 4) { this.nativeUnknown = true; return; }
    let received = false;
    this.watching++;
    try {
      let cursor = range.end_cursor;
      for (let n = 0; n < 15; n++) {
        await sleep(Math.min(3000, 400 * (n + 1)), undefined, { signal: this.lifetime.signal });
        const result = await tailConsole(server, { cursor, stream_id: range.stream_id, limit: 64 }, AbortSignal.timeout(4000));
        const page = result.data as { stream_id: string; next_cursor: number; entries: { message: string }[] };
        if (!result.ok || page?.stream_id !== range.stream_id || !Array.isArray(page.entries)) return;
        if (page.entries.some(entry => completed(entry.message))) {
          received = true;
          if (page.entries.some(entry => changedBlocks(entry.message))) this.changed();
          return;
        }
        cursor = page.next_cursor;
      }
    } catch { /* BlueMap still watches normal server saves. */ }
    finally { if (!received) this.nativeUnknown = true; this.watching--; }
  }

  receiveStatus(data: Record<string, unknown>) {
    const id = data.operation_id;
    if (typeof id === "string" && data.quiesced === true && (this.tracking.has(id) || this.uncertain.has(id))) {
      void this.observe(data, async () => null);
    }
  }

  async observe(data: Record<string, unknown>, lookup: (id: string) => Promise<unknown>) {
    const id = data.operation_id;
    if (data.success !== true || typeof id !== "string" || this.settled.has(id)) return;
    if (data.quiesced === true) {
      this.uncertain.delete(id);
      this.settled.add(id);
      if (this.settled.size > 256) this.settled.delete(this.settled.values().next().value!);
      if (data.changed_blocks !== 0) this.changed();
      return;
    }
    if (this.tracking.has(id)) return;
    if (this.tracking.size >= 4) {
      if (this.uncertain.has(id) || this.uncertain.size < 1024) this.uncertain.add(id);
      else this.overflow = true;
      return;
    }
    this.tracking.add(id);
    try {
      for (let i = 0; i < 60 && !this.settled.has(id); i++) {
        await sleep(Math.min(5000, 500 * (i + 1)), undefined, { signal: this.lifetime.signal });
        if (this.settled.has(id)) return;
        const result = await lookup(id) as Record<string, unknown> | null;
        if (result?.success === true && result.operation_id === id && result.quiesced === true) {
          await this.observe(result, lookup);
          return;
        }
      }
    } catch { /* an explicit status result can still resolve this job */ }
    finally {
      this.tracking.delete(id);
      if (!this.settled.has(id)) {
        if (this.uncertain.has(id) || this.uncertain.size < 1024) this.uncertain.add(id);
        else this.overflow = true;
      }
    }
  }
}

let active: EditRefresh | undefined;
export function closeRefresh() { active?.close(); }
export function refreshFor(server: string) {
  if (process.env.MCCLAUDE_BLUEMAP_AUTOSAVE !== "1" ||
      !server || process.env.MCCLAUDE_BLUEMAP_SERVER?.toLowerCase() !== server.toLowerCase()) return;
  return active ??= new EditRefresh(async () => {
    const result = await sendCommand(server, "save-all", AbortSignal.timeout(10000));
    const data = result.data as { success?: boolean; output?: string[] } | null;
    return result.ok && data?.success === true && Array.isArray(data.output)
      && data.output.some(line => /Saved the game/.test(line));
  });
}

export function observeEdit(server: string, data: Record<string, unknown>) {
  void refreshFor(server)?.observe(data, async id => {
    const result = await worldEditOperation(server, "worldedit_operation_status", id, AbortSignal.timeout(8000));
    return result.ok ? result.data : null;
  });
}

export function nativeEdit(command: string) {
  return /^\/{1,2}(set|replace|generate|gen|g|move|stack|paste|cut|undo|redo|smooth|overlay|naturalize|walls|faces|line|curve|sphere|cyl|pyramid|deform|forest|flora|regen|hollow|replacenear|removenear|fill)(?:\s|$)/i.test(command.trim());
}


const receipt = /(?:^|: )(?:Operation completed \(([0-9,]+)\)|([0-9,]+) blocks? (?:moved|changed|replaced|(?:have|has) been (?:created|replaced)|affected))\.?(?: Undo with \/\/undo)?$/i;

export function completed(line: string) {
  return typeof line === "string" && receipt.test(line.trim());
}

function changedBlocks(line: string) {
  const match = typeof line === "string" ? receipt.exec(line.trim()) : null;
  return !!match && /[1-9]/.test(match[1] ?? match[2]);
}

export async function nativeCommand(server: string, command: string, player?: string): ReturnType<typeof sendCommand> {
  const refresh = nativeEdit(command) ? refreshFor(server) : undefined;
  const send = () => player === undefined ? sendCommand(server, command) : sendCommandAs(server, player, command);
  return refresh ? refresh.dispatchNative(server, send) : send();
}
