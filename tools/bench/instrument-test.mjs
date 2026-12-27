import { strict as assert } from 'node:assert';
import { test } from 'node:test';
import { gzipSync } from 'node:zlib';
import { hotMarkers } from './markers.mjs';
import { aggregate, levelTime, queryHeader, queryStats, tickStats, verifyConsole, summary } from './instrument-report.mjs';

test('diagnostic summaries pool raw timed ticks and weight queries by actual work',()=>{
  const opts={ticks:2,pairs:2,scenes:['split'],modes:['off','active']};
  const window={first:2,last:3,initial:128,final:132};
  const rows=[];
  for(const pair of [1,2])for(const mode of opts.modes){
    const ms=pair===1?[1,2]:[7,9];
    const csv=['tick,msptNanos,usedBytes','1,900000000,9000',
      '2,'+ms[0]*1e6+','+10*pair,'3,'+ms[1]*1e6+','+20*pair,'4,999000000,8000'].join('\n');
    const queries=mode==='off'?null:{count:pair,busyTicks:1,reduced:pair,
      sums:{size:10*pair,checks:pair===1?10:2,maintenanceNanos:50*pair}};
    rows.push({scene:'split',mode,csv,window,queries,...tickStats(csv,window)});
  }
  const [r]=aggregate(opts,rows,row=>row.csv).results;
  assert.deepEqual(r.off,r.active);
  assert.equal(r.off.ticks,4);
  assert.deepEqual(r.active.mspt,{total:19,mean:4.75,p50:2,p95:9,p99:9});
  assert.equal(r.active.usedHeapBytes.p50,20);
  assert.equal(r.queries.count,3);
  assert.equal(r.queries.mean.checks,4);
  assert.equal(r.queries.checkReductionPercent,60);
  rows[0].mspt.p50++;
  assert.throws(()=>aggregate(opts,rows,row=>row.csv));
});

const cfg={release:'0.6.0',warmup:3,ticks:6000,scenes:['split'],pairs:1};
function log(active) {
  const time = n => 'System chat: The game time is '+n+' tick(s)';
  const sprint = (start,end,measured=false) => [
    time(start),'System chat: The game is sprinting',time(start),
    'System chat: Sprint completed with 210 ticks per second, or 4.76 ms per tick',time(end),
    ...(measured?['Percentiles: P50: 2.2ms P95: 4.3ms P99: 9.1ms. Sample: 100']:[]),
    '[Not Secure] [Server] FPU_RIG 96 12'
  ];
  return [
    'Loading Minecraft 26.4.1 with Fabric Loader 0.20.1','Loading 5 mods:',
    '  - fabricloader 0.20.1','   \\-- mixinextras 0.5.5','  - fastpathfindingupdates 0.6.0','  - java 25','  - minecraft 26.4.1',
    '[FPU] fabric-26.4.1 mode='+(active?'ACTIVE':'OFF')+' stats=true reuse='+active+
    ' brain='+active+' collisions='+active+' shapes='+active+' columns='+active+' requirements='+active+' pending='+active,
    ...(active ? ['[FPU] linked net/minecraft/server/level/ServerLevel.sendBlockUpdated(...)V source=1 check=1 recompute=1 fast=false',
      ...hotMarkers(cfg.release).map(m=>'[STDOUT]: [FPU] '+m)] : []),
    'Starting minecraft server version 26.4.1','Starting Minecraft server on 127.0.0.1:0',
    'FPU_READY 96',...sprint(51,57),'FPU_START',...sprint(60,6061,true),'FPU_FINISH',time(6065),'Stopping server'
  ].join('\n');
}
const read = (text,mode='active') => verifyConsole(text,cfg,'split',mode,41,6065);

test('the two clocks around each sprint must agree and both groups must be distinct',()=>{
  const active = log(true);
  const window = read(active);
  assert.deepEqual(read(log(false),'off'),window);
  assert.deepEqual([window.first,window.last,window.postTicks],[20,6019,5]);
  for (const bad of [log(false),active.replace('60 tick','59 tick'),active.replace('6061 tick','6060 tick'),
    active.replace('reuse=true','reuse=false'),active.replace('stats=true','stats=false'),
    active.replace('fast=false','fast=true'),active.replace('FPU_RIG 96 12','FPU_RIG 95 12'),
    active.replace('pending anchors=3',''),active+'\nFPU_INVALID_AI']) assert.throws(()=>read(bad));
});

test('exactly 6000 consecutive measured ticks, excluding both ordinary tails',()=>{
  const window=read(log(true));
  const lines=['tick,msptNanos,usedBytes'];
  for (let i=1;i<=6024;i++) lines.push([i,(i>=20 && i<=6019 ? i : 10000)*1e6,i+10].join(','));
  const r=tickStats(lines.join('\n'),window);
  assert.equal(r.count,6000);
  assert.deepEqual([r.mspt.min,r.mspt.p50,r.mspt.p95,r.mspt.p99,r.mspt.max],[20,3019,5719,5959,6019]);
  assert.equal(r.usedHeapBytes.first,30);
  assert.throws(()=>tickStats(lines.slice(0,-1).join('\n'),window));
  lines[600]=lines[599];
  assert.throws(()=>tickStats(lines.join('\n'),window));
});

test('Data.Time must be a unique top-level long in the Data compound',()=>{
  const named = Buffer.from([4,0,4,84,105,109,101,0,0,0,0,0,0,0,41]);
  const prefix = Buffer.from([10,0,0,10,0,4,68,97,116,97]);
  const level = (...tags) => gzipSync(Buffer.concat([prefix,...tags,Buffer.from([0,0])]));
  assert.equal(levelTime(level(named)),41);
  assert.throws(()=>levelTime(level()));
  assert.throws(()=>levelTime(level(named,named)));
});

test('only measured queries count, nested serials may finish out of order',async()=>{
  const window=read(log(true));
  const q=(tick,id)=>[tick,50,2,2,1,11,12,13,14,15,'active',9876,-3,100,0,id,1,1,1,0,0].join(',');
  const rows=[queryHeader,q(19,1),q(20,3),q(20,2),q(6019,4),q(6020,5)];
  const r=await queryStats(rows,window,'split');
  assert.deepEqual([r.count,r.busyTicks,r.reduced,r.sums.size,r.sums.checks,r.sums.recomputes],[3,2,3,150,6,3]);
  assert.equal(r.sums.maintenanceNanos,33);
  assert.equal(r.mean.recomputeNanos,15);
  assert.equal((await queryStats(null,window,'moving')).count,0);
  for (const bad of [null,[queryHeader,q(20,2)],[queryHeader,q(20,1),q(21,1)],
    [queryHeader,q(20,1).replace('50,2,2,1','50,2,3,1')]]) await assert.rejects(queryStats(bad,window,'split'));
  await assert.rejects(queryStats(rows,window,'moving'));
});

test('shadow verifies the full vanilla iteration and reports warmup separately',async()=>{
  const logText=log(false).replace('mode=OFF stats=true reuse=false','mode=SHADOW stats=true reuse=true')
    .replace('columns=false','columns=true')+'\n'+log(true).split('\n').find(l=>l.startsWith('[FPU] linked'));
  const w=read(logText,'shadow');
  for (const bad of [logText.replace('columns=true','columns=false'),logText+'\nshadow mismatch',
                     logText+'\n[FPU] behavior order installed',logText.replace('reuse=true','reuse=false')])
    assert.throws(()=>read(bad,'shadow'));
  const valid='20,96,2,96,1,20,10,0,15,18,shadow,9,-1,101,0,2,1,1,1,1,0';
  const warm='19,96,96,96,3,1,3,0,2,5,first,9,-1,101,0,1,0,0,0,0,0';
  const check=line=>queryStats([queryHeader,warm,line],w,'split','shadow');
  const queries=await check(valid);
  assert.equal(queries.reduced,1);
  assert.deepEqual(queries.outside,{queries:1,recomputes:3});
  assert.equal(queries.sums.checks,96);
  assert.equal(queries.sums.candidates,2);
  for(const bad of [valid.replace(',2,96,1,',',2,2,1,'),valid.replace(',2,96,1,',',2,96,3,'),
      valid.replace('shadow','active'),valid.replace('shadow','mismatch'),valid.replace('shadow','fallback')])
    await assert.rejects(check(bad));
  const row={pair:1,mode:'shadow',scene:'split',queries,count:6000};
  const settings={...cfg,purpose:'shadow'};
  assert.equal(summary(settings,[row]).results[0].queries.count,1);
  assert.throws(()=>summary(settings,[{...row,mode:'off'}]));
  assert.throws(()=>summary(settings,[]));
});

test('missing and reversed pairs cannot enter a summary',()=>{
  const row=mode=>({mode,scene:'split',pair:1,count:6000,mspt:{mean:4,p50:4,p95:5,p99:6}});
  assert.equal(summary(cfg,[row('off'),row('active')]).pairs[0].changePercent.mean,0);
  assert.throws(()=>summary(cfg,[row('off')]));
  assert.throws(()=>summary(cfg,[row('active'),row('off')]));
});
