// Create a shareable subset after locally verifying both saves and full logs.
// Keep the measured values, their boundaries and source hashes. No saved
// level.dat, raw gameplay logs, users, addresses or machine paths are exported.
import { strict as assert } from 'node:assert';
import * as fs from 'node:fs';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { createGunzip,gunzipSync,gzipSync } from 'node:zlib';
import { aggregate,commands,queryHeader,queryStats,sha,summary,tickStats,
         validateConfig,verify,verifyConsole } from './instrument-report.mjs';

const read=(dir,name)=>fs.readFileSync(join(dir,name),'utf8');
const readGz=(dir,name)=>gunzipSync(fs.readFileSync(join(dir,name))).toString('utf8');
const rowsAt=dir=>read(dir,'runs.ndjson').trim().split(/\r?\n/).map(line=>JSON.parse(line));
const nameOf=row=>[row.scene,row.pair,row.mode].join('-');
const part=i=>'queries-'+String(i+1).padStart(3,'0')+'.csv.gz';
const limit=125000;
const marker=/Starting minecraft server version |Starting Minecraft server on 127\.0\.0\.1:0|Loading Minecraft 26\.4\.1 with Fabric Loader|Loading 5 mods:|^\s*- (?:minecraft|java|fabricloader|fastpathfindingupdates) |\[FPU\]|FPU_(?:READY|RIG|START|FINISH)|The game (?:time is|is sprinting)|Sprint completed with|Percentiles: P50:|Stopping server$/;
const local=/(?:\b[A-Za-z]:[\\/]|\/home\/|\/Users\/|accessToken|\bBearer |-----BEGIN )/i;

async function exportTrial(input,output,row) {
  const from=join(input,nameOf(row)),dest=join(output,nameOf(row));
  fs.mkdirSync(dest);
  const markers=readGz(from,'console.log.gz').split(/\r?\n/).map(x=>x.trimEnd()).filter(line=>marker.test(line));
  assert(!local.test(markers.join('\n')));
  const ticks='fpu-ticks.csv.gz';
  fs.copyFileSync(join(from,ticks),join(dest,ticks));
  const parts=[];
  if(row.hashes['fpu-queries.csv.gz']) {
    const stream=fs.createReadStream(join(from,'fpu-queries.csv.gz')).pipe(createGunzip());
    const lines=createInterface({input:stream,crlfDelay:Infinity});
    let buffer=[],header=false;
    function flush() {
      const bytes=gzipSync([queryHeader,...buffer].join('\n')+'\n',{level:6});
      fs.writeFileSync(join(dest,part(parts.length)),bytes);
      parts.push({sha256:sha(bytes),rows:buffer.length});
      buffer=[];
    }
    for await(const line of lines) {
      if(!header) {assert.equal(line,queryHeader);header=true;continue;}
      buffer.push(line);
      if(buffer.length===limit) flush();
    }
    assert(header);
    if(buffer.length || !parts.length) flush();
  }
  return {...row,markers,parts};
}

async function* queryLines(dir,parts) {
  yield queryHeader;
  for(const [i,record] of parts.entries()) {
    const bytes=fs.readFileSync(join(dir,part(i)));
    assert.equal(sha(bytes),record.sha256);
    const [header,...lines]=gunzipSync(bytes).toString('utf8').trimEnd().split('\n');
    assert.equal(header,queryHeader);
    assert.equal(lines.length,record.rows);
    assert(i===parts.length-1?record.rows<=limit:record.rows===limit);
    yield* lines;
  }
}

export async function verifyPublic(dir,record=false) {
  const cfg=JSON.parse(read(dir,'config.json'));
  validateConfig(cfg);
  const rows=rowsAt(dir);
  assert.deepEqual(summary(cfg,rows),JSON.parse(read(dir,'summary.json')));
  const initial=new Map();
  for(const r of rows) {
    const {mode,scene,markers,parts,hashes}=r;
    assert.equal(r.fpuSha256,cfg.fpuSha256);
    assert.equal(r.worldSha256,cfg.worlds[scene]);
    assert.deepEqual(r.commands,commands(cfg));
    assert.deepEqual(r.args,cfg.args[mode]);
    if(!initial.has(scene)) initial.set(scene,r.window.initial);
    assert.equal(initial.get(scene),r.window.initial);
    assert(!local.test(markers.join('\n')) && markers.every(line=>marker.test(line)));
    const window=verifyConsole(markers.join('\n'),cfg,scene,mode,r.window.initial,r.window.final);
    assert.deepEqual(r.window,window);
    const root=join(dir,nameOf(r)),file='fpu-ticks.csv.gz';
    assert.deepEqual(fs.readdirSync(root).sort(),[file,...parts.map((_,i)=>part(i))].sort());
    assert.equal(sha(fs.readFileSync(join(root,file))),hashes[file]);
    for(const k of ['console.log.gz','level.dat.gz']) assert.match(hashes[k],/^[a-f0-9]{64}$/);
    const ticks=tickStats(readGz(root,file),window);
    assert.deepEqual(ticks,{count:r.count,mspt:r.mspt,usedHeapBytes:r.usedHeapBytes});
    assert.equal(Boolean(hashes['fpu-queries.csv.gz']),parts.length>0);
    if(mode!=='off')assert.deepEqual(r.queries,await queryStats(parts.length?queryLines(root,parts):null,window,scene,mode));
    else {assert.equal(parts.length,0);assert.equal(r.queries,null);}
  }
  if(cfg.purpose==='instrumented') {
    const pooled=aggregate(cfg,rows,row=>readGz(join(dir,nameOf(row)),'fpu-ticks.csv.gz'));
    if(record)fs.writeFileSync(join(dir,'aggregate.json'),JSON.stringify(pooled,null,2)+'\n',{flag:'wx'});
    else assert.deepEqual(pooled,JSON.parse(read(dir,'aggregate.json')));
  }
  console.log('Recomputed',rows.length,'public trials from timing records and selected markers');
  return cfg;
}

export async function publish(input,output) {
  assert(!fs.existsSync(output),'Use a new destination');
  await verify(input);
  const config=read(input,'config.json');
  assert(!local.test(config));
  fs.mkdirSync(output,{recursive:true});
  fs.writeFileSync(join(output,'config.json'),config);
  fs.copyFileSync(join(input,'summary.json'),join(output,'summary.json'));
  for(const row of rowsAt(input)) {
    const copy=await exportTrial(input,output,row);
    fs.appendFileSync(join(output,'runs.ndjson'),JSON.stringify(copy)+'\n');
  }
  return verifyPublic(output,true);
}

if (import.meta.main) {
  const [input,output]=process.argv.slice(2);
  assert(input,'node tools/bench/instrument-public.mjs <local evidence> [new public folder]');
  if(output)await publish(input,output);
  else await verifyPublic(input);
}
