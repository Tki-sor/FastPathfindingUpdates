// Offline validation for uninstrumented, aligned loader and official controls.
// The raw pulse intervals or reported sprint times are the source of truth.
import { verifyPortMarkers } from './port-rig.mjs';
import { strict as assert } from 'node:assert';
import { readFileSync,writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { overlapMs,pairedSpread } from './paired.mjs';
import { hotMarkers } from './markers.mjs';

const sum = values=>values.reduce((acc,x)=>acc+x,0);
const mean = values=>sum(values)/values.length;
const change = (before,after)=>(after/before-1)*100;
const pct = (values,q)=>values.toSorted((a,b)=>a-b)[Math.ceil(values.length*q)-1];
function median(values) {
  const a=values.toSorted((x,y)=>x-y);
  return (a[(a.length-1)>>1]+a[a.length>>1])/2;
}
const badFlag=/^(?:-Dfpu\.|-javaagent:|-agentlib:|-agentpath:|-XX:StartFlightRecording)/;
const windows=r=>r.windows ?? [[r.timedStart,r.timedStart+r.wallMs]];

function verifyRun(cfg,row) {
  assert(row && row.mode===cfg.mode && row.target===cfg.target);
  assert(!row.metrics && !row.history && !row.switches && row.wallMs>0);
  assert.equal(row.worldSha256,cfg.worldSha256);
  assert.equal(row.fpuSha256,row.group==='active'?cfg.fpuSha256:null);
  assert(row.timedStart>0 && row.waitMs.warmup>=0 && row.waitMs.ticks>=0);
  if(cfg.rigChecks==='cycles') verifyPortMarkers(cfg,row);
  const log=row.messages.join('\n');
  assert(log.includes('127.0.0.1:0') && log.includes('PORT_READY') && log.includes('PORT_FINISH'));
  assert(!/PORT_INVALID|FPU_INVALID|shadow mismatch/.test(log));
  if (row.group==='active') {
    assert(log.includes('[FPU] '+row.target+' mode=ACTIVE stats=false'));
    assert(log.includes('source=1 check=1 recompute=1 fast=true'));
    for (const hook of hotMarkers(cfg.release,cfg.mc.startsWith('1.')))
      assert.equal(row.messages.filter(line=>line.includes('[FPU] '+hook)).length,1,hook);
  } else {
    assert(!log.includes('[FPU]'));
    if(row.group==='vanilla') assert(!/with Fabric Loader|Forge mod loading/.test(log));
  }
  const commands=['function fpu_bench:trial'];
  if(cfg.mode==='pulse') {
    commands.push(...Array(cfg.samples+cfg.pulseWarmup).fill('function fpu_bench:launch'));
    assert.equal(row.samplesMs.length,cfg.samples);
    assert.equal(row.warmupMs.length,cfg.pulseWarmup);
    assert.equal(row.windows.length,cfg.samples);
    assert.equal(row.timedStart,row.windows[0][0]);
    assert.deepEqual(row.windows.map(([a,b])=>b-a),row.samplesMs);
    assert.equal(row.wallMs,sum(row.samplesMs));
    for(const name of ['BEGIN','END','ACK'])
      assert.equal(row.messages.filter(line=>line.endsWith('PORT_'+name)).length,cfg.samples+cfg.pulseWarmup);
  } else {
    commands.push('tick sprint '+cfg.warmup+'t','function fpu_bench:start','tick sprint '+cfg.ticks+'t','tick query');
    assert.equal(row.wallMs,row.ticks.wallMs);
    assert.equal(row.ticks.ticks,cfg.ticks);
    assert.equal(row.warmup.ticks,cfg.warmup);
    const reports=[...log.matchAll(/Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick/g)];
    assert.equal(reports.length,2);
    for(const [i,phase] of ['warmup','ticks'].entries()) {
      assert.equal(row[phase].gameTps,+reports[i][1]);
      assert.equal(row[phase].gameMeanMspt,+reports[i][2]);
    }
    const recent=/Percentiles: P50: ([\d.]+)ms P95: ([\d.]+)ms P99: ([\d.]+)ms[.,] [Ss]ample: (\d+)/.exec(log);
    assert(recent);
    assert.deepEqual(row.recentMspt,{p50:+recent[1],p95:+recent[2],p99:+recent[3],sample:+recent[4]});
  }
  assert.deepEqual(row.commands,[...commands,'function fpu_bench:finish','stop']);
}

export function summarizePorts(configs,rows,comparisons) {
  let cursor=0,trial=0;
  const seen=new Set(),result=[];
  for(const cfg of configs) {
    const {target,reference,mode,pairs}=cfg;
    assert(!seen.has(target) && pairs>0);
    seen.add(target);
    assert(!cfg.profile && cfg.aligned && cfg.simultaneous);
    assert.equal(mode,cfg.mc==='1.20.1'?'pulse':'sprint');
    assert(['loader','vanilla'].includes(reference));
    assert.deepEqual(cfg.groupOrder.toSorted(),['active',reference]);
    assert(!cfg.args.some(x=>badFlag.test(x)));
    if(reference==='vanilla') {
      assert.deepEqual(cfg.official.args,[...cfg.args.slice(0,3),'-jar','server.jar','nogui']);
      assert.match(cfg.official.sha256,/^[0-9a-f]{64}$/);
    }
    const observations=[],changes=[],overlap=[],all={active:[],[reference]:[]};
    for(let pair=1;pair<=pairs;pair++) {
      const p=comparisons[trial++];
      assert(p && p.pair===pair && p.target===target && p.reference===reference && p.mode===mode);
      assert.deepEqual(p.order,pair%2?cfg.groupOrder:cfg.groupOrder.toReversed());
      const runs={};
      for(const group of p.order) {
        const row=rows[cursor++];
        verifyRun(cfg,row);
        assert(row.group===group && row.pair===pair);
        assert.deepEqual(p[group], mode==='sprint'?
          {wallMs:row.wallMs,gameMeanMspt:row.ticks.gameMeanMspt,recentMspt:row.recentMspt}:
          {wallMs:row.wallMs,p50Ms:pct(row.samplesMs,.5)});
        runs[group]=row;
        all[group].push(row);
      }
      const b=runs[reference],a=runs.active;
      const ms=overlapMs(windows(b),windows(a));
      assert.deepEqual(p.window,{startDeltaMs:a.timedStart-b.timedStart,overlapMs:ms});
      assert.equal(p.wallTimeChangePercent,change(b.wallMs,a.wallMs));
      observations.push({before:b.wallMs,after:a.wallMs,first:p.order[0]});
      changes.push(p.wallTimeChangePercent);
      overlap.push(100*ms/Math.min(b.wallMs,a.wallMs));
    }
    const metrics=arr=>{
      const wallMs=sum(arr.map(r=>r.wallMs));
      if(mode==='sprint') return {wallMs,ticks:pairs*cfg.ticks,meanMspt:mean(arr.map(r=>r.ticks.gameMeanMspt)),
        recentMedian:Object.fromEntries(['p50','p95','p99'].map(k=>[k,median(arr.map(r=>r.recentMspt[k]))]))};
      const samples=arr.flatMap(r=>r.samplesMs);
      return {wallMs,samples:samples.length,changes:samples.length*cfg.changes,meanMs:wallMs/samples.length,
        p50:pct(samples,.5),p95:pct(samples,.95),p99:pct(samples,.99)};
    };
    const before=metrics(all[reference]),after=metrics(all.active);
    result.push({target,reference,mode,pairs,[reference]:before,active:after,
      faster:changes.filter(x=>x<0).length,wallTimeChangePercent:change(before.wallMs,after.wallMs),
      stability:pairedSpread(observations),minOverlapPercent:Math.min(...overlap),pairedPercent:changes});
  }
  assert(result.length>0);
  assert.equal(cursor,rows.length);
  assert.equal(trial,comparisons.length);
  return result;
}

export function readPorts(dir,write=false) {
  const read=name=>readFileSync(join(dir,name),'utf8').trim();
  const {configs}=JSON.parse(read('config.json'));
  const rows=read('runs.ndjson').split(/\r?\n/).map(s=>JSON.parse(s));
  const {comparisons}=JSON.parse(read('comparison.json'));
  const results=summarizePorts(configs,rows,comparisons);
  const summary={
    method:'Wall change uses both sums. Paired percent uses one ratio per pair. Sprint mean MSPT comes from game output. Recent median summarizes the short tick query samples across trials. Pulse percentiles are nearest ranks of individual batch durations. Pulse overlap excludes time outside the measured batch intervals.',
    results
  };
  if(write)writeFileSync(join(dir,'summary.json'),JSON.stringify(summary,null,2)+'\n');
  else assert.deepEqual(JSON.parse(read('summary.json')),summary);
  return results;
}
if(import.meta.main) {
  const [dir,action]=process.argv.slice(2);
  assert(dir && (!action || action==='--write'));
  for(const row of readPorts(dir,action==='--write'))
    console.log(row.target,row.mode,row.faster+'/'+row.pairs,row.wallTimeChangePercent.toFixed(2)+'%',
      row.pairedPercent.map(v=>v.toFixed(1)).join(','));
}
