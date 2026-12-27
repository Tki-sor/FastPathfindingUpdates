// Supplemental real-time tick measurements. Imported by ports.mjs only for
// --window-report. Do not add console intervals to these in-game durations.
import { verifyPortMarkers } from './port-rig.mjs';
import { strict as assert } from 'node:assert';
import { createHash } from 'node:crypto';
import * as fs from 'node:fs';
import { join } from 'node:path';
import { gzipSync,gunzipSync } from 'node:zlib';
import { overlapMs } from './paired.mjs';
import { history,pooledTicks,tickWindow,stride } from './history.mjs';

const read=file=>fs.readFileSync(file,'utf8');
const digest=bytes=>createHash('sha256').update(bytes).digest('hex');
const seriesKey=cfg=>cfg.target+'-'+cfg.scene+'-'+cfg.reference;
const identifier=(cfg,row)=>seriesKey(cfg)+'-'+row.pair+'-'+row.group+'.csv.gz';
const ratio=(before,after)=>(after/before-1)*100;
const serialize=results=>JSON.stringify(results,null,2)+'\n';

export function windowSummary(configs,rows,raw) {
  const summaries=[],seen=new Set();
  let next=0;
  for (const cfg of configs) {
    const id=seriesKey(cfg);
    assert(!seen.has(id),'Duplicate measurement series '+id);
    seen.add(id);
    const {reference,scene,target}=cfg;
    assert.equal(cfg.mc,'1.20.1');
    assert.equal(cfg.mode,'window');
    assert.equal(cfg.profile,'window');
    assert(['forge-1.20.1','fabric-1.20.1'].includes(target));
    assert(['split','array'].includes(scene));
    assert(['vanilla','loader'].includes(reference));
    assert(cfg.aligned && cfg.simultaneous && cfg.pairs>0 && cfg.warmup>=100);
    assert.deepEqual(cfg.groupOrder.toSorted(),['active',reference]);
    for (const args of [cfg.args,...(reference==='vanilla'?[cfg.official.args]:[])]) {
      assert.deepEqual(args.filter(s=>/^-javaagent:|^-Dfpu\.|^-XX:StartFlightRecording/.test(s)),['-javaagent:tick-window.jar']);
    }
    const all={[reference]:[],active:[]},withoutMarkers={[reference]:[],active:[]},trials=[];
    for (let pair=1;pair<=cfg.pairs;pair++) {
      const order=pair%2?cfg.groupOrder:cfg.groupOrder.toReversed(),runs={};
      for (const group of order) {
        const row=rows[next++];
        assert(row && row.pair===pair && row.group===group && row.target===target && row.mode==='window');
        assert(row.scene===scene && row.reference===reference);
        assert(row.wallMs>0 && Number.isFinite(row.timedStart) && row.timedStart>=0);
        assert.equal(row.worldSha256,cfg.worldSha256);
        assert.equal(row.fpuSha256,group==='active'?cfg.fpuSha256:null);
        assert.deepEqual(row.switches,[]);
        if(cfg.rigChecks==='cycles') verifyPortMarkers(cfg,row);
        const bytes=raw(identifier(cfg,row));
        assert.equal(digest(bytes),row.windowSha256);
        const csv=bytes.toString('utf8');
        assert.deepEqual(row.history,tickWindow(csv,cfg.ticks));
        const {times}=history(csv,cfg.ticks);
        for (const [i,n] of times.entries()) {
          all[group].push(n);
          if(i%stride!==0) withoutMarkers[group].push(n);
        }
        runs[group]=row;
      }
      const b=runs[reference],a=runs.active;
      const overlap=overlapMs([[b.timedStart,b.timedStart+b.wallMs]],[[a.timedStart,a.timedStart+a.wallMs]]);
      assert(overlap>0,'No overlapping measurement time');
      const before=b.history.all,after=a.history.all;
      trials.push({pair,order,startDeltaMs:a.timedStart-b.timedStart,overlapMs:overlap,
        [reference]:before,active:after,meanChangePercent:ratio(before.meanMs,after.meanMs)});
    }
    const b=pooledTicks(all[reference]),a=pooledTicks(all.active);
    const bx=pooledTicks(withoutMarkers[reference]),ax=pooledTicks(withoutMarkers.active);
    summaries.push({target,scene,reference,pairs:cfg.pairs,[reference]:b,active:a,
      meanChangePercent:ratio(b.meanMs,a.meanMs),faster:trials.filter(r=>r.meanChangePercent<0).length,
      p95ChangePercent:ratio(b.p95,a.p95),p99ChangePercent:ratio(b.p99,a.p99),
      lowerP99:trials.filter(r=>r.active.p99<r[reference].p99).length,
      withoutMarkers:{[reference]:bx,active:ax,meanChangePercent:ratio(bx.meanMs,ax.meanMs)},trials});
  }
  assert.equal(next,rows.length,'Unexpected additional rows');
  assert(summaries.length);
  return summaries;
}

export function checkWindowArchive(dir) {
  const {configs}=JSON.parse(read(join(dir,'config.json')));
  const rows=read(join(dir,'runs.ndjson')).trim().split(/\r?\n/).map(s=>JSON.parse(s));
  const raw=name=>gunzipSync(fs.readFileSync(join(dir,name)));
  const summary=windowSummary(configs,rows,raw);
  assert.deepEqual(JSON.parse(read(join(dir,'comparison.json'))).comparisons,summary);
  assert.equal(fs.readdirSync(dir).filter(f=>f.endsWith('.csv.gz')).length,rows.length);
  return configs;
}

export function windowReport(batches,dest,{verifyConfiguration,checkRun}) {
  assert(batches.length>0);
  const configs=[],rows=[],archive=new Map();
  for (const batch of batches) {
    const base=fs.realpathSync(batch);
    const plan=JSON.parse(read(join(base,'config.json')));
    assert.equal(plan.plan,false);
    const data=read(join(base,'runs.ndjson')).trim().split(/\r?\n/).map(s=>JSON.parse(s));
    let cursor=0;
    for (const cfg of plan.configs) {
      verifyConfiguration(base,cfg);
      assert.equal(cfg.windowSha256,digest(fs.readFileSync('build/tick-window.jar')));
      configs.push(cfg);
      for(let pair=1;pair<=cfg.pairs;pair++) {
        for (const group of pair%2?cfg.groupOrder:cfg.groupOrder.toReversed()) {
          const row=data[cursor++];
          assert(row && row.target===cfg.target && row.pair===pair && row.group===group);
          checkRun(base,cfg,row);
          const file=join(base,cfg.target+'-'+pair+'-'+group,'tick-window.csv');
          archive.set(identifier(cfg,row),fs.readFileSync(file));
          rows.push({...row,scene:cfg.scene,reference:cfg.reference});
        }
      }
    }
    assert.equal(cursor,data.length);
  }
  const comparisons=windowSummary(configs,rows,file=>archive.get(file));
  fs.mkdirSync(dest);
  fs.writeFileSync(join(dest,'config.json'),serialize({configs}));
  fs.writeFileSync(join(dest,'runs.ndjson'),rows.map(r=>JSON.stringify(r)+'\n').join(''));
  for(const [name,bytes] of archive) fs.writeFileSync(join(dest,name),gzipSync(bytes,{level:9}));
  fs.writeFileSync(join(dest,'comparison.json'),serialize({
    method:'Minecraft 1.20.1, normal server tick rate. A test-only Java agent in both JVMs reads the local tickTimes history at synchronous 40-tick markers. No bytecode changes or remote JMX. Elapsed times in the game tick loop exclude sleep. First tick of each window includes a marker. Primary metric includes all ticks. Secondary check omits all marker ticks. Vanilla and loader controls are separate.',
    comparisons
  }));
  checkWindowArchive(dest);
  for(const item of comparisons) console.log(item.target,item.scene,item.reference,item.faster+'/'+item.pairs,
    item.meanChangePercent.toFixed(2)+'%',item.withoutMarkers.meanChangePercent.toFixed(2)+'% without markers');
}
