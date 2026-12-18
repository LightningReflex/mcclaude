import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { gzipSync } from "node:zlib";
import { snapshot, savedView, regionTime } from "../mcp-server/dist/bluemap-freshness.js";

const root=mkdtempSync(join(tmpdir(),"mcclaude-regions-"));
try {
  const view={camera:{focus:[-1,70,0]},world_id:"world-id",map_id:"world"};
  const r=join(root,"world/dimensions/minecraft/overworld/region");
  const s=join(root,"bluemap/web/maps/world/rstate/regions");
  mkdirSync(r,{recursive:true});
  for (const rx of [-1,0]) {
    const header=Buffer.alloc(8192);
    header.writeUInt32BE(513,4*(rx&31));
    header.writeUInt32BE(100,4096+4*(rx&31));
    writeFileSync(join(r,"r."+rx+".0.mca"),header);
    mkdirSync(join(s,"x"+rx),{recursive:true});
  }
  function mark(rx,time){
    const data=Buffer.alloc(16412);
    Buffer.from("0a00000b00116c6173742d7570646174652d74696d657300001000","hex").copy(data);
    data.writeUInt32BE(time,27+4*(rx&63));
    writeFileSync(join(s,"x"+rx,"z0.regions.dat"),gzipSync(data));
  }
  mark(-1,100);mark(0,200);
  assert(snapshot(root,view).behind);
  Object.assign(process.env,{MCCLAUDE_BLUEMAP_LOCAL_ROOT:root,MCCLAUDE_BLUEMAP_SERVER:"a",MCCLAUDE_BLUEMAP_LOCAL_WORLD:"world-id"});
  const signal=new AbortController().signal;
  assert.equal(await savedView("b",view,signal,0),null);
  await assert.rejects(savedView("a",view,signal,0),{code:"bluemap_refresh_pending"});
  setTimeout(()=>mark(-1,101),20);
  assert.equal((await savedView("a",view,signal,1000)).newest,100);
  view.framed_change_bounds={min:[-1,0,0],max:[0,80,0]};
  assert.equal(snapshot(root,view).count,2);
  mark(0,90);
  assert(snapshot(root,view).behind);
  assert.throws(()=>regionTime(gzipSync(Buffer.alloc(16413)),0,0));
  assert.throws(()=>regionTime(gzipSync(Buffer.alloc(16412)),0,0));
} finally { rmSync(root,{recursive:true,force:true}); }
import {refreshFor} from "../mcp-server/dist/bluemap-refresh.js";
process.env.MCCLAUDE_BLUEMAP_AUTOSAVE="1";
const guard=refreshFor("a");
const lost=guard.submission("execute:a");
lost("lost");
guard.submission("execute:b")("admitted");
guard.submission("definite")("rejected");
assert(!guard.recoveryRequired);
await assert.rejects(savedView("a",{world_id:"world-id",map_id:"world"},new AbortController().signal,0),{code:"bluemap_edit_unconfirmed"});
guard.submission("execute:a")("rejected");
const recovery=()=>assert.rejects(savedView("a",{world_id:"world-id",map_id:"world"},new AbortController().signal,0),{code:"bluemap_reconciliation_required"});
await recovery();
const replay=guard.submission("execute:a");
const response={success:true,operation_id:"confirmed",quiesced:false};
const pending=guard.observe(response,async()=>({...response,quiesced:true,changed_blocks:1}));
replay("admitted");
assert(!guard.unresolved);
assert(guard.pending);
await pending;
assert(guard.pending);
const {EditRefresh}=await import("../mcp-server/dist/bluemap-refresh.js");
for(const send of [async()=>({ok:false}),async()=>({ok:true,data:{success:true,output:[]}})]) {
  const local=new EditRefresh(async()=>true);
  await local.dispatchNative("a",send);
  assert(local.recoveryRequired && local.pending);
  local.close();
}
for(let i=0;i<257;i++) guard.submission(String(i))("lost");
for(let i=0;i<257;i++) guard.submission(String(i))("admitted");
assert(!guard.unresolved);
let accepted=0;
await assert.rejects(guard.dispatchNative("a",async()=>{accepted++;throw Error("lost reply");}),/lost reply/);
await recovery();
assert.equal(accepted,1);
const capacity=new EditRefresh(async()=>true);
for(let i=0;i<1024;i++) capacity.submission(String(i))("lost");
capacity.submission("1")("lost");
assert(!capacity.recoveryRequired);
capacity.submission("1024")("lost");
for(let i=0;i<1025;i++) capacity.submission(String(i))("admitted");
assert(capacity.recoveryRequired);
capacity.close();
guard.close();
