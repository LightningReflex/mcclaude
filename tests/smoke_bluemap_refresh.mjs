import assert from "node:assert/strict";
import {setTimeout as sleep} from "node:timers/promises";
import {EditRefresh, completed, nativeEdit} from "../mcp-server/dist/bluemap-refresh.js";
assert(nativeEdit("//set air"));
assert(nativeEdit("/generate -r sand x"));
assert(!nativeEdit("//pos1 0,1,0"));
assert(!nativeEdit("say //set air"));
assert(completed("[12:34:12 INFO] []: 25 blocks have been created."));
assert(completed("Operation completed (1)."));
assert(!completed("Position already set."));
let saves = 0;
const clock = new EditRefresh(async () => { saves++; return true; }, 25);
const start = { success:true, operation_id:"a", quiesced:true, changed_blocks:4 };
await clock.observe(start);
await clock.observe(start);
await clock.native("example",{success:true,output:["15 blocks moved."]});
assert(clock.pending);
await sleep(70);
assert.equal(saves,1);
await clock.observe(start);
await clock.observe({...start,operation_id:"b",changed_blocks:0});
assert(!clock.pending);
await clock.observe({...start,operation_id:"c",quiesced:false},async()=>({...start,operation_id:"c"}));
await sleep(70);
assert.equal(saves,2);
const end = clock.begin();
assert(clock.pending);
end();
assert(!clock.pending);
await clock.observe({...start,operation_id:"d",quiesced:false},async()=>{throw Error("transport");});
assert(clock.pending);
clock.receiveStatus({...start,operation_id:"d"});
await sleep(70);
assert.equal(saves,3);
assert(!clock.pending);
clock.changed();
clock.close();
await sleep(70);
assert.equal(saves,3);
const replace = new EditRefresh(async()=>true,25);
await replace.native("example",{success:true,output:["[17:56:19 INFO] []: 0 blocks have been replaced."]});
assert(!replace.pending);
await replace.native("example",{success:true,output:["[17:56:19 INFO] []: 15 blocks have been replaced."]});
assert(replace.pending);
assert(completed("120 blocks changed. Undo with //undo"));
replace.close();
assert(nativeEdit("//stack 2 east"));
for (const suffix of ["changed. Undo with //undo","have been created."]) {
  let hints=0;
  const stack = new EditRefresh(async()=>{hints++;return true;},10);
  for (const n of [0,1926]) {
    await stack.dispatchNative("example",async()=>({ok:true,data:{success:true,output:[`[00:43:49] [AsyncNotifyKeyedQueue - 2/INFO]: ${n} blocks ${suffix}`]}}));
    await sleep(40);
    assert.equal(hints,Number(n>0));
    assert(stack.recoveryRequired && stack.pending);
  }
  stack.close();
}

// Slow command A never finishes. B contributes an unrelated global line.
for (const n of [0,42]) {
  const message=`${n} blocks changed. Undo with //undo`;
  let reads=0;
  const delayed=new EditRefresh(async()=>true,10,async()=>{
    reads++;
    return {ok:true,data:{stream_id:"s",next_cursor:2,entries:[{message}]}};
  });
  await delayed.dispatchNative("a",async()=>({ok:true,data:{success:true,output:[],console_range:{stream_id:"s",end_cursor:1}}}));
  await sleep(550);
  assert.equal(reads,1);
  assert(delayed.recoveryRequired && delayed.pending);
  delayed.close();
}
