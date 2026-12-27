// Additional per-tick evidence for 26.4.1. Both VMs use the same local
// history reader. Never merge instrumented runs into sprint-report.mjs.
import {strict as assert} from 'node:assert';
import * as fs from 'node:fs';
import {join} from 'node:path';
import {createHash} from 'node:crypto';
import {gzipSync,gunzipSync} from 'node:zlib';
import {stride,history,distribution,tickWindow} from './history.mjs';
import {levelTime} from './instrument-report.mjs';
import {overlapMs} from './paired.mjs';
import {scenes} from './scenes.mjs';
import {hotMarkers} from './markers.mjs';

const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
const read=(dir,name)=>fs.readFileSync(join(dir,name),'utf8');
const save=(dir,name,data)=>fs.writeFileSync(join(dir,name),JSON.stringify(data,null,2)+'\n');
const id=r=>[r.scene,r.pair,r.mode].join('-');
const ratio=(a,b)=>(b/a-1)*100;
const spans=r=>[[r.timedStart,r.timedStart+r.ticks.wallMs]];
function check(cfg,row,bytes) {
  const {scene,mode,messages}=row;
  assert.equal(row.windowSha256,sha(bytes));
  assert.deepEqual(row.history,tickWindow(bytes.toString('utf8'),cfg.ticks));
  assert.deepEqual(row.commands,[
    'function fpu_bench:trial','tick sprint '+cfg.warmup+'t','function fpu_bench:start',
    'time query gametime','schedule function fpu_bench:capture 1t replace','tick sprint '+cfg.ticks+'t',
    'time query gametime','tick query','function fpu_bench:finish','stop']);
  const log=messages.join('\n');
  assert(!/FPU_INVALID|shadow mismatch|Interrupted the current tick sprint/.test(log));
  assert(log.includes('Starting Minecraft server on 127.0.0.1:0'));
  assert.equal(log.includes('[FPU]'),mode==='active');
  assert.equal(log.includes('with Fabric Loader'),mode==='active');
  if (mode==='active') {
    assert(log.includes('[FPU] fabric-26.4.1 mode=ACTIVE stats=false'));
    assert(log.includes('source=1 check=1 recompute=1 fast=true'));
    for(const hook of hotMarkers(cfg.mod.slice('fastpathfindingupdates-fabric-26.4.1-'.length,-4)))
      assert.equal(messages.filter(s=>s.includes('[FPU] '+hook)).length,1,hook);
  }
  const p=scenes[scene],size=(p.villagers??p.cows)*p.centers.length;
  const rig='FPU_RIG '+size+' '+p.pistons*(p.rows??1);
  assert.equal(messages.filter(s=>s.endsWith(rig)).length,2);
  for(const m of ['FPU_READY '+size,'FPU_START','FPU_FINISH','FPU_TICKS_BEGIN','FPU_TICKS_END'])
    assert.equal(messages.filter(s=>s.endsWith(m)).length,1,m);
  assert.equal(messages.filter(s=>s.endsWith('FPU_TICKS_SAMPLE')).length,cfg.ticks/stride-1);
  const times=[...log.matchAll(/The game time is (\d+) tick\(s\)/g)];
  assert.equal(times.length,2);
  assert.equal(times[0][1],times[1][1]);
  if (cfg.initialTimes) {
    const time=cfg.initialTimes[scene];
    assert(Number.isSafeInteger(time) && time>=0 && Number(times[0][1])-time>=cfg.warmup);
    assert.equal(row.history.phase,(Number(times[0][1])-time+1)%100);
  }
  const reports=[...log.matchAll(/Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick/g)];
  assert.equal(reports.length,2);
  for(const [i,k] of ['warmup','ticks'].entries()) {
    assert.equal(row[k].ticks,cfg[k]);
    assert.equal(row[k].gameMeanMspt,+reports[i][2]);
    assert.equal(row[k].gameTps,+reports[i][1]);
    assert(row[k].wallMs>0 && row.waitMs[k]===0);
  }
  const order=[reports[0].index,log.indexOf('FPU_START'),times[0].index,log.lastIndexOf('The game is sprinting'),
    times[1].index,log.indexOf('FPU_TICKS_BEGIN'),...Array.from(log.matchAll(/FPU_TICKS_SAMPLE/g),m=>m.index),
    reports[1].index,log.indexOf('FPU_TICKS_END'),log.indexOf('FPU_FINISH')];
  assert(order.every((x,i)=>x>=0 && (!i || x>order[i-1])));
  return history(bytes.toString('utf8'),cfg.ticks).times;
}

export function compareWindows(cfg,rows,getCsv) {
  assert(cfg.version==='26.4.1' && cfg.profile==='window' && !cfg.aligned && cfg.independentStarts && cfg.lanes==='auto' && cfg.rigChecks==='extended');
  assert.match(cfg.windowSha256,/^[0-9a-f]{64}$/);
  assert.equal(cfg.serverSha256,'ca9ff6a1b27e603d4abb3660eb00884019675471f8cfe99a4f4659d2c79ffa96');
  assert.deepEqual(cfg.modes.toSorted(),['active','vanilla']);
  assert(cfg.scenes.length && new Set(cfg.scenes).size===cfg.scenes.length);
  assert.equal(rows.length,cfg.pairs*2*cfg.scenes.length);
  for (const mode of cfg.modes) {
    const args=cfg.args[mode];
    const boot=mode==='active'?['-cp',args.at(-3),'net.fabricmc.loader.impl.launch.knot.KnotServer']:['-jar','server.jar'];
    if (mode==='active') assert.match(boot[1],/^libs\/\*[;:]server\.jar$/);
    assert.deepEqual(args,['-Xms'+cfg.heap,'-Xmx'+cfg.heap,'-XX:ActiveProcessorCount='+cfg.processors,
      '-javaagent:tick-window.jar',...boot,'nogui']);
  }
  return cfg.scenes.map(scene=>{
    assert(Object.hasOwn(scenes,scene));
    const all={active:[],vanilla:[]},noMarker={active:[],vanilla:[]},trials=[];
    for (let pair=1;pair<=cfg.pairs;pair++) {
      const group=rows.filter(r=>r.scene===scene && r.pair===pair).sort((a,b)=>a.lane-b.lane);
      assert.deepEqual(group.map(r=>r.lane),[0,1]);
      const order=pair%2?cfg.modes:cfg.modes.toReversed();
      assert.deepEqual(group.map(r=>r.mode),order);
      for(const row of group) {
        const times=check(cfg,row,getCsv(row));
        for(const [i,x] of times.entries()) {
          all[row.mode].push(x);
          if(i%stride!==0)noMarker[row.mode].push(x);
        }
      }
      const b=group.find(r=>r.mode==='vanilla'),a=group.find(r=>r.mode==='active');
      const overlap=overlapMs(spans(b),spans(a));
      trials.push({pair,order,startDeltaMs:a.timedStart-b.timedStart,overlapMs:overlap,
        vanilla:b.history.all,active:a.history.all});
    }
    const metrics=series=>{
      const vanilla=distribution(series.vanilla),active=distribution(series.active);
      const changes=Object.fromEntries(['meanMs','p50','p95','p99'].map(k=>[k,ratio(vanilla[k],active[k])]));
      return {vanilla,active,changes};
    };
    return {scene,pairs:cfg.pairs,all:metrics(all),withoutMarkers:metrics(noMarker),
      lowerP99:trials.filter(t=>t.active.p99<t.vanilla.p99).length,trials};
  });
}

export function sprintWindows(dir,output) {
  const cfg=JSON.parse(read(dir,'config.json'));
  const rows=read(dir,'runs.ndjson').trim().split(/\r?\n/).map(s=>JSON.parse(s));
  const batches=new Map();
  if(output) cfg.initialTimes=Object.fromEntries(cfg.scenes.map(scene=>
    [scene,levelTime(fs.readFileSync(join(dir,'initial-'+scene,'level.dat')))]));
  assert.deepEqual(Object.keys(cfg.initialTimes).sort(),cfg.scenes.toSorted());
  const results=compareWindows(cfg,rows,r=>{
    const name=id(r);
    if(!output) return gunzipSync(fs.readFileSync(join(dir,name+'.csv.gz')));
    const log=read(join(dir,name),'console.log');
    for(const marker of r.messages)assert(log.includes(marker));
    assert(log.includes('Stopping server') && !/FPU_INVALID|shadow mismatch|Exception in server tick loop/.test(log));
    const runtime=join(dir,'runtime-'+r.mode);
    assert.equal(sha(fs.readFileSync(join(runtime,'tick-window.jar'))),cfg.windowSha256);
    assert.equal(sha(fs.readFileSync(join(runtime,'server.jar'))),cfg.serverSha256);
    assert(!fs.readdirSync(join(runtime,'logs')).some(f=>f.startsWith('fpu-')));
    if(r.mode==='active')assert.equal(sha(fs.readFileSync(join(runtime,'mods',cfg.mod))),cfg.fpuSha256);
    const bytes=fs.readFileSync(join(dir,name,'tick-window.csv'));
    batches.set(name,gzipSync(bytes,{level:9}));
    return bytes;
  });
  if(output) {
    fs.mkdirSync(output);
    save(output,'config.json',cfg);
    fs.copyFileSync(join(dir,'runs.ndjson'),join(output,'runs.ndjson'));
    for (const [name,raw] of batches) fs.writeFileSync(join(output,name+'.csv.gz'),raw);
    save(output,'summary.json',{method:'MBean tickTimes on 26.4.1. Game sprint, FPU stats off. Independent phase starts to avoid extra ticking while waiting for the other JVM. Both VMs use an identical local read-only probe. All ticks pooled by mode, then recomputed excluding each marked tick. Do not pool with the uninstrumented trials.',results});
    return sprintWindows(output);
  }
  assert.deepEqual(results,JSON.parse(read(dir,'summary.json')).results);
  return {cfg,results};
}

if(import.meta.main) {
  const {results}=sprintWindows(...process.argv.slice(2));
  for(const r of results)console.log(r.scene,r.lowerP99+'/'+r.pairs, r.all.changes,r.withoutMarkers.changes);
}
