import { strict as assert } from 'node:assert';
import test from 'node:test';
import { summarizePorts } from './port-summary.mjs';
import { pairedSpread } from './paired.mjs';
import { hotMarkers } from './markers.mjs';
import { verifyPortMarkers } from './port-rig.mjs';

test('port records prove exact server and loader versions, population and active schedules',()=>{
  for(const [mc,loader,version] of [
    ['1.20.1','forge','Forge mod loading, version 47.4.10, for MC 1.20.1 with MCP 20230612.114412'],
    ['1.21.1','fabric','Loading Minecraft 1.21.1 with Fabric Loader 0.20.1'],
    ['26.4','neoforge','NeoForge mod loading, version 26.4.0.34-beta, for MC 26.4']
  ]) {
    const cfg={mc,loader,mode:'sprint',target:loader+'-'+mc};
    const vanilla=['Starting minecraft server version '+mc,'Starting Minecraft server on 127.0.0.1:0',
      'PORT_RIG 96 12','PORT_READY','PORT_CYCLES_OK','PORT_FINISH','Stopping server'];
    const check=(messages,group='vanilla')=>verifyPortMarkers(cfg,{messages,group});
    check(vanilla);
    check([version,...vanilla],'loader');
    for(const m of vanilla) assert.throws(()=>check(vanilla.filter(v=>v!==m)));
    assert.throws(()=>check([vanilla[0]+'.1',...vanilla.slice(1)]));
    assert.throws(()=>check([version,...vanilla]));
    assert.throws(()=>check([version+'.1',...vanilla],'loader'));
    assert.throws(()=>check([version,...vanilla],'active'));
    assert.throws(()=>check([...vanilla,'PORT_CYCLES_OK']));
    assert.throws(()=>check([...vanilla,'PORT_INVALID_CYCLES']));
  }
});

test('summaries expose a launch-order effect and a win driven by a single pair',()=>{
  const items=[{before:16,after:20,first:'vanilla'},{before:16,after:18,first:'active'},
    {before:128,after:64,first:'vanilla'}];
  const s=pairedSpread(items);
  assert.deepEqual(s.pairPercent,{min:-50,median:12.5,max:25});
  assert.equal(s.leaveOneOutPercent.max,18.75);
  assert(s.firstLaunched.active.wallChange>0 && s.firstLaunched.vanilla.wallChange<0);
  assert.equal(pairedSpread(items.slice(0,1)).leaveOneOutPercent,null);
  assert.throws(()=>pairedSpread([]));
  assert.throws(()=>pairedSpread([{before:0,after:5,first:'loader'}]));
});

function fixture(mode,reference) {
  const mc=mode==='pulse'?'1.20.1':'26.4.1',target='fabric-'+mc;
  const jvm=['-Xms2G','-Xmx2G','-XX:ActiveProcessorCount=3'];
  const cfg={target,mc,mode,reference,release:'0.6.0',pairs:2,aligned:true,simultaneous:true,
    worldSha256:'world',fpuSha256:'mod',groupOrder:[reference,'active'],args:[...jvm,'-cp','launcher','nogui'],
    official:{args:[...jvm,'-jar','server.jar','nogui'],sha256:'a'.repeat(64)},
    ticks:6000,warmup:1200,samples:2,pulseWarmup:1,changes:5000};
  const rows=[],comparisons=[];
  for(const pair of [1,2]) {
    const order=pair===1?cfg.groupOrder:cfg.groupOrder.toReversed();
    const comparison={target,reference,mode,pair,order,wallTimeChangePercent:-25,
      window:{startDeltaMs:0,overlapMs:mode==='pulse'?6:45000}};
    for (const group of order) {
      const active=group==='active';
      const row={target,mode,pair,group,worldSha256:'world',fpuSha256:active?'mod':null,
        waitMs:{warmup:1,ticks:1},timedStart:10,commands:['function fpu_bench:trial'],
        messages:['Starting Minecraft server on 127.0.0.1:0','PORT_READY']};
      if(active)row.messages.push('[FPU] '+target+' mode=ACTIVE stats=false',
        '[FPU] linked source=1 check=1 recompute=1 fast=true',
        ...hotMarkers('0.6.0',mode==='pulse').map(s=>'[FPU] '+s));
      if(mode==='pulse') {
        const n=active?3:4;
        row.windows=[[10,10+n],[30,30+n]];
        row.warmupMs=[10];
        row.samplesMs=[n,n];
        row.wallMs=2*n;
        for(let i=0;i<3;i++) {
          row.messages.push('PORT_BEGIN','PORT_END','PORT_ACK');
          row.commands.push('function fpu_bench:launch');
        }
        comparison[group]={wallMs:2*n,p50Ms:n};
      } else {
        const tps=active?133:100,ms=active?7.5:10;
        row.wallMs=ms*6000;
        row.warmup={ticks:1200,gameTps:85,gameMeanMspt:11.75};
        row.ticks={ticks:6000,wallMs:row.wallMs,gameTps:tps,gameMeanMspt:ms};
        row.recentMspt={sample:100,p50:6,p95:9,p99:12};
        row.messages.push('Sprint completed with 85 ticks per second, or 11.75 ms per tick',
          'Sprint completed with '+tps+' ticks per second, or '+ms+' ms per tick',
          'Percentiles: P50: 6ms P95: 9ms P99: 12ms. Sample: 100');
        row.commands.push('tick sprint 1200t','function fpu_bench:start','tick sprint 6000t','tick query');
        comparison[group]={wallMs:row.wallMs,gameMeanMspt:ms,recentMspt:row.recentMspt};
      }
      row.commands.push('function fpu_bench:finish','stop');
      row.messages.push('PORT_FINISH');
      rows.push(row);
    }
    comparisons.push(comparison);
  }
  return [[cfg],rows,comparisons];
}

for(const mode of ['pulse','sprint']) for(const reference of ['vanilla','loader'])
  test(mode+' '+reference+' summary recomputes timing and cross-checks raw logs',()=>{
    const input=fixture(mode,reference);
    const [summary]=summarizePorts(...input);
    assert.equal(summary.wallTimeChangePercent,-25);
    assert.equal(summary.faster,2);
    assert.equal(summary.minOverlapPercent,100);
    if(mode==='pulse')assert.equal(summary.active.changes,20000);
    else assert.equal(summary.active.meanMspt,7.5);
    for (const mutate of [
      ([cfg])=>cfg[0].args.push('-Dfpu.stats=true'),([,rows])=>rows[0].pair++,
      ([,rows])=>rows[0].worldSha256='another',([,rows])=>rows[1].messages.pop(),
      ([,,p])=>p[0].window.overlapMs++,([,,p])=>p[1].active.wallMs++,
      ([,rows])=>{if(mode==='pulse')rows[2].windows[0][1]++;else rows[2].ticks.gameMeanMspt++;}
    ]) {
      const damaged=structuredClone(input);
      mutate(damaged);
      assert.throws(()=>summarizePorts(...damaged));
    }
  });
