import assert from 'node:assert/strict';
import { compareWindows } from './sprint-window-report.mjs';
import { createHash } from 'node:crypto';
import { passengerSummary } from './vehicle.mjs';
import { windowSummary } from './window-report.mjs';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { formats, properties, scenes, writePack } from './scenes.mjs';
import { history, pooledTicks, stride, tickWindow } from './history.mjs';
test('tick-budget counts use raw nanoseconds with strict cutoffs',()=>{
  const r=pooledTicks([49999999,50000000,50000001,100000000,110000000]);
  assert.equal(r.over50ms,3);
  assert.equal(r.over100ms,1);
  assert.equal(r.excessOver50ms,110.000001);
  assert.equal(r.ticks,5);
});
import { windowPack } from './window-pack.mjs';
import { PairGate,overlapMs } from './paired.mjs';
import { speciesTable,addSpecies } from './species.mjs';
import { threadMetrics } from './thread-metrics.mjs';
import { hotMarkers,verifySceneHooks } from './markers.mjs';
import { sprintData } from './sprint-data.mjs';

test('a cow-only world can leave villager classes unloaded but cannot hide a broken or repeated hook',()=>{
  const all=hotMarkers('0.6.0').map(m=>'[FPU] '+m);
  const cows=all.filter(m=>!/(competitor|requirements|gate) anchors/.test(m));
  for(const scene of ['split','array','dense','small','moving']) verifySceneHooks('0.6.0',scene,all);
  verifySceneHooks('0.6.0','moving',cows);
  verifySceneHooks('0.6.0','moving',[],false);
  for(const scene of ['split','array','dense','small'])assert.throws(()=>verifySceneHooks('0.6.0',scene,cows));
  for(const line of all)assert.throws(()=>verifySceneHooks('0.6.0','moving',[...all,line]));
  for(const line of cows)assert.throws(()=>verifySceneHooks('0.6.0','moving',cows.filter(m=>m!==line)));
  assert.throws(()=>verifySceneHooks('0.6.0','moving',[...cows,'[FPU] gate anchors=2']));
  assert.throws(()=>verifySceneHooks('0.6.0','moving',['[FPU] gate anchors=4'],false));
});

test('continuation requires identical worlds and JVMs and cannot replace any completed pair',t=>{
  const first=scratch(t),tail=scratch(t);
  const cfg={scenes:['dense','moving','small'],pairs:1,modes:['fabric','active'],
    worlds:{dense:'d',moving:'m',small:'s'},fpuSha256:'jar',args:{fabric:['run'],active:['run']}};
  const rest={...cfg,scenes:['moving','small'],worlds:{moving:'m',small:'s'}};
  const rows=cfg.scenes.flatMap(scene=>cfg.modes.map(mode=>({scene,mode,pair:1})));
  function save(dir,c,rows) {
    writeFileSync(join(dir,'config.json'),JSON.stringify(c));
    writeFileSync(join(dir,'runs.ndjson'),rows.map(r=>JSON.stringify(r)).join('\n')+'\n');
  }
  save(first,cfg,rows.slice(0,3));
  save(tail,rest,rows.slice(2));
  const result=sprintData(first,tail);
  assert.deepEqual(result.rows,rows);
  assert.deepEqual(result.retry.unpaired,[rows[2]]);
  assert.equal(result.source('moving'),tail);
  assert.equal(result.source('dense'),first);
  for(const bad of [{pairs:2},{fpuSha256:'other'},{worlds:{...rest.worlds,moving:'b'}},{args:{}}]) {
    save(tail,{...rest,...bad},rows.slice(2));
    assert.throws(()=>sprintData(first,tail));
  }
  save(tail,rest,rows.slice(2));
  save(first,cfg,rows.slice(0,4));
  assert.throws(()=>sprintData(first,tail));
});
import { report, stats } from './report.mjs';

function scratch(t) {
  const dir = mkdtempSync(join(tmpdir(), 'fpu-bench-'));
  t.after(() => rmSync(dir, { recursive: true }));
  return dir;
}

function runScript(name, ...args) {
  const script = fileURLToPath(new URL(name, import.meta.url));
  return spawnSync(process.execPath, [script, ...args], { encoding: 'utf8', windowsHide: true });
}

test('combined reports require identical inputs, unique trials and alternating starts', t => {
  const dir = scratch(t);
  function batch(name, modes, offset, hash='matched') {
    const path = join(dir,name);
    mkdirSync(path);
    const scene = 'split';
    const config = {modes,pairs:1,lanes:'auto',ticks:6000,warmup:1200,scenes:[scene],worlds:{split:hash}};
    const rows = modes.map((mode,lane)=>({
      scene,pair:1,lane,mode,timedStart:offset+lane, recentMspt:{sample:100,p99:5},
      ticks:{ticks:6000,wallMs:mode==='active'?12000:18000,gameMeanMspt:mode==='active'?2:3}
    }));
    const pairs=[{pair:1,baselineWallMs:18000,activeWallMs:12000,baselineGameMeanMspt:3,activeGameMeanMspt:2,
      deltaGameMeanMspt:-1,deltaWallMs:-6000,deltaWallPercent:(12000/18000-1)*100,
      startOffsetMs:modes[0]==='active'?-1:1,overlapMs:modes[0]==='active'?11999:12000}];
    writeFileSync(join(path,'runs.ndjson'),rows.map(row=>JSON.stringify(row)).join('\n'));
    writeFileSync(join(path,'config.json'),JSON.stringify(config));
    writeFileSync(join(path,'comparison.json'),JSON.stringify({
      ...config, comparisons:[{scene,baseline:modes.find(x=>x!=='active'),pairs}]
    }));
    return path;
  }
  const first = batch('first',['vanilla','active'],1);
  const second = batch('second',['active','vanilla'],30000);
  const other = batch('other',['active','vanilla'],40000,'different');
  const fabric=batch('fabric',['fabric','active'],10000);
  const fabricReport=runScript('combine.mjs',fabric);
  assert.equal(fabricReport.status,0,fabricReport.stderr);
  assert.equal(JSON.parse(fabricReport.stdout).baseline,'fabric');
  assert.notEqual(runScript('combine.mjs',fabric,second).status,0);
  const combined = runScript('combine.mjs',first,second);
  assert.equal(combined.status,0,combined.stderr);
  const [row] = JSON.parse(combined.stdout).results;
  assert.equal(row.ticksPerMode,12000);
  assert.equal(row.faster,2);
  assert.equal(row.activeMs,24000);
  assert.equal(row.baselineMs,36000);
  assert.match(runScript('combine.mjs',first,first).stderr,/Launch order/);
  assert.match(runScript('combine.mjs',first,second,first).stderr,/Repeated trial/);
  assert.match(runScript('combine.mjs',first,other).stderr,/Cannot combine/);
});

test('pulse plans use the current project version or an explicit older release', t => {
  const root = scratch(t);
  const template = join(root, 'template');
  mkdirSync(template);
  const current = readFileSync(new URL('../../build.gradle', import.meta.url), 'utf8')
    .match(/^version\s*=\s*['"]([^'"]+)['"]/m)[1];
  for (const [name, version, flags] of [['default', current, []], ['old', '0.3.0', ['--version','0.3.0']]]) {
    const dir = join(root, name);
    const result = runScript('pulse.mjs', '--plan', '--out', dir, '--template', template, '--changes', '4', ...flags);
    assert.equal(result.status, 0, result.stderr);
    const cfg = JSON.parse(readFileSync(join(dir, 'config.json')));
    assert.equal(cfg.version, version);
    assert.equal(cfg.mode, 'external clock');
  }
});

test('sprint reports validate the installed release and its expected hooks', t => {
  const dir = scratch(t);
  mkdirSync(join(dir, 'runtime-active', 'logs'), { recursive: true });
  mkdirSync(join(dir, 'split-1-active'));
  const phase = ticks => ({ ticks, gameTps: 100, gameMeanMspt: 10, wallMs: ticks*10, commandToReportMs: ticks*10+1 });
  const row = { scene: 'split', mode: 'active', pair: 1, warmup: phase(10), ticks: phase(20),
    commands: ['function fpu_bench:trial', 'tick sprint 10t', 'function fpu_bench:start', 'tick sprint 20t',
      'tick query', 'function fpu_bench:finish', 'stop'] };
  writeFileSync(join(dir, 'runs.ndjson'), JSON.stringify(row));
  const sprint = 'Sprint completed with 100 ticks per second, or 10.00 ms per tick';
  const hooks = ['behavior order installed','gate anchors=3','competitor anchors=6','collision anchors=7'];
  function replay(version, markers, { loaded = version, stats = false } = {}) {
    const cfg = { version: '26.4.1', scenes: ['split'], modes: ['active'], pairs: 1, warmup: 10, ticks: 20,
      args: { active: [] }, mod: 'fastpathfindingupdates-fabric-26.4.1-' + version + '.jar' };
    writeFileSync(join(dir, 'config.json'), JSON.stringify(cfg));
    const log = ['Loading Minecraft 26.4.1 with Fabric Loader', '\t- fastpathfindingupdates ' + loaded,
      '[FPU] fabric-26.4.1 mode=ACTIVE stats=' + stats + ' reuse=true' + (markers ? ' brain=true collisions=true' : ''),
      '[FPU] linked ServerLevel.sendBlockUpdated source=1 check=1 recompute=1 fast=true',
      ...(markers ?? []).map(marker => '[STDOUT]: [FPU] ' + marker), 'Starting Minecraft server on 127.0.0.1:0',
      'FPU_READY 96', sprint, 'FPU_START', sprint, 'FPU_FINISH', 'Stopping server'];
    writeFileSync(join(dir, 'split-1-active', 'console.log'), log.join('\r\n'));
    return runScript('sprint-report.mjs', dir);
  }
  const old = replay('0.3.0');
  assert.equal(old.status, 0, old.stderr);
  for (const version of ['0.4.0','0.5.0']) {
    const full = replay(version, hooks);
    assert.equal(full.status, 0, full.stderr);
    assert.match(replay(version, hooks.slice(0,-1)).stderr, /expected one collision anchors=7/);
  }
  assert.match(replay('0.5.0', [...hooks, hooks[1]]).stderr, /expected one gate anchors=3/);
  assert.match(replay('0.5.0', hooks, { loaded: '0.4.0' }).stderr, /wrong FPU version/);
  assert.notEqual(replay('0.5.0', hooks, { stats: true }).status, 0);
  const refined = hooks.map(x=>x==='gate anchors=3'?'gate anchors=4':x).concat('pending anchors=3','requirements anchors=1','shape grid access installed','shape anchors=1');
  assert.equal(replay('0.6.0',refined).status,0);
  assert.match(replay('0.6.0',refined.filter(x=>!x.includes('requirements'))).stderr,/expected one requirements anchors=1/);
  assert.match(replay('0.6.0',hooks).stderr,/expected one gate anchors=4/);
  assert.match(replay('0.6.0',refined.slice(0,-1)).stderr,/expected one shape anchors=1/);
});

test('partial diagnostic groups validate only enabled, version-matched hooks', () => {
  const old = hotMarkers('0.5.0',true);
  assert(old.includes('legacy job site lookup installed'));
  assert(!old.some(x=>x.includes('shape')));
  assert.deepEqual(hotMarkers('0.6.0',false,{brain:false,collisions:false,pending:false}),[]);
  assert.deepEqual(hotMarkers('0.6.0',true,{brain:false,shapes:false}),['collision anchors=7','pending anchors=3']);
  assert.deepEqual(hotMarkers('0.6.0',false,{collisions:false,requirements:false}),
    ['behavior order installed','competitor anchors=6','gate anchors=4','pending anchors=3']);
});

test('CPU and allocation diagnostics require synchronous ordered Server thread events', t => {
  const file=join(scratch(t),'thread-meter.csv');
  const read=(extra='', cfg={mode:'pulse',pulseWarmup:1,samples:1})=>{
    const events=[
      'begin,true,5,1000000,100,10','end,true,5,2000000,200,30',
      'begin,true,5,4000000,200,40',extra || 'end,true,5,6400000,1250200,101'
    ];
    if (cfg.mode==='sprint') for(let i=0;i<4;i++)
      events[i]=events[i].replace('begin','sprint').replace('end','complete');
    writeFileSync(file,['marker,serverThread,threadId,elapsedNanos,cpuNanos,allocatedBytes',...events].join('\r\n'));
    return threadMetrics(file,cfg);
  };
  const data=read();
  assert.equal(data.samples.length,2);
  assert.equal(data.wallMs,2.4);
  assert.equal(data.cpuMs,1.25);
  assert.equal(data.bytes,61);
  assert.deepEqual(data,read('',{mode:'sprint'}));
  assert.throws(()=>read('end,false,5,6400000,1250200,101'),/Asynchronous/);
  assert.throws(()=>read('end,true,6,6400000,1250200,101'));
  assert.throws(()=>read('begin,true,5,6400000,1250200,101'));
  assert.throws(()=>read('end,true,5,6400000,-1,101'));
  assert.throws(()=>read('end,true,5,6400000,1250200,39'));
});

test('two isolated servers synchronize commands and measure only actual intersection',()=>{
  let calls=[];
  const gate=new PairGate();
  const stop=why=>calls.push('stopped '+why);
  gate.arrive('a','warmup',()=>calls.push('a'),stop);
  assert.deepEqual(calls,[]);
  gate.arrive('b','warmup',()=>calls.push('b'),stop);
  assert.deepEqual(calls,['a','b']);
  gate.arrive('b','ticks',()=>calls.push('unexpected'),stop);
  gate.abort('peer failed');
  gate.arrive('a','ticks',()=>calls.push('unexpected'),stop);
  assert.deepEqual(calls,['a','b','stopped peer failed','stopped peer failed']);
  assert.equal(overlapMs([[4,7],[9,11],[16,21]],[[0,3],[5,10],[17,18],[19,23]]),6);
  assert.equal(overlapMs([[0,5]],[[5,10]]),0);
  assert.throws(()=>overlapMs([[0,3],[2,4]],[[1,4]]));
  assert.throws(()=>overlapMs([[0,NaN]],[[1,4]]));
});

test('per-class evidence preserves exact hit, candidate and check counts',()=>{
  const roster=speciesTable([{mob:'cow',type:'x.Cow',navigation:'nav.Ground'},
    {mob:'cod',type:'x.Cod',navigation:'nav.Water'}]);
  const summary={count:32,checks:64,candidates:6,hits:2,mode:'shadow',reason:'shadow'};
  const row='x.Cow@nav.Ground=32/4/2 x.Cod@nav.Water=32/2/0';
  addSpecies(roster,row,summary);
  assert.deepEqual(roster.map(v=>[v.checks,v.planned,v.indexedHits]),[[32,4,2],[32,2,0]]);
  assert.throws(()=>addSpecies(roster,row.replace('x.Cod','x.Cow'),summary));
  assert.throws(()=>addSpecies(roster,row.replace('32/4/2','32/1/2'),summary));
  assert.throws(()=>addSpecies(roster,row,{...summary,mode:'active'}));
  addSpecies(roster,'',{...summary,mode:'active',checks:0,candidates:0,hits:0});
  assert.throws(()=>addSpecies(roster,'',{...summary,checks:0,candidates:0,hits:0}));
});

test('generate complete functions for each supported target and scene', t => {
  const root = scratch(t);
  for (const [version, format] of Object.entries(formats)) {
    for (const [scene, data] of Object.entries(scenes)) {
      const dir = join(root, version, scene);
      writePack(dir, { version, scene, warmup: 1200, ticks: 6000 });
      const pack = join(dir, 'datapacks', 'fpu_bench');
      const { pack: info } = JSON.parse(readFileSync(join(pack, 'pack.mcmeta')));
      assert.equal(info.pack_format ?? info.min_format, format);
      const folder = version === '1.20.1' ? 'functions' : 'function';
      const fn = name => readFileSync(join(pack, 'data', 'fpu_bench', folder, name + '.mcfunction'), 'utf8');
      assert.match(fn('load'), /#ready fpubench matches 1/);
      assert.match(fn('trial'), /finish 7200t/);
      assert.equal(fn('trial').match(/^forceload add /gm).length, data.centers.length);
      assert.match(fn('prepare'), version.startsWith('26.') ? /minecraft:spawn_mobs/ : /doMobSpawning/);
      assert.equal(fn('build').match(/^summon /gm).length, data.centers.length * (data.villagers ?? data.cows));
      assert.doesNotMatch(fn('build'), /NoAI|no_ai|tick freeze/);
      if (data.pistons) {
        assert.match(fn('on'), /redstone_block/);
        assert.match(fn('off'), /extended=true/);
      } else {
        assert.doesNotMatch(fn('trial'), /fpu_bench:on/);
      }
    }
  }
  assert.match(properties('test', '42'), /^server-ip=127\.0\.0\.1$/m);
  assert.match(properties('test', '42'), /^enable-rcon=false$/m);
});

test('nearest rank, exact window, raw counters, no fake samples', t => {
  const dir = scratch(t);
  const cfg = { warmup: 1, ticks: 3, scene: 'split', mode: 'observe' };
  const rows = 'tick,msptNanos,usedBytes\n1,999,8\n2,10,5\n3,30,6\n4,20,5\n5,888,9\n';
  writeFileSync(join(dir, 'fpu-ticks.csv'), rows);
  assert.deepEqual(stats(Array.from({ length: 100 }, (_, i) => 100 - i)),
    { total: 5050, mean: 50.5, p50: 50, p95: 95, p99: 99 });
  assert.equal(report(dir, { ...cfg, mode: 'without' }).ticks, undefined);
  assert.equal(report(dir, { ...cfg, mode: 'off' }).ticks.msptNanos.p50, 20);
  assert.equal(report(dir, { ...cfg, scene: 'moving' }).queries.count, 0);
  assert.throws(() => report(dir, cfg), /No updates/);
  const query = join(dir, 'fpu-queries.csv');
  writeFileSync(query, 'tick,size,candidates,checks,recomputes,sortNanos,reason\n2,42,8,8,1,5,active\n2,12,5,5,2,9,active\n');
  const data = report(dir, cfg);
  assert.equal(data.ticks.msptNanos.total, 60);
  assert.equal(data.queries.checks.total, 13);
  assert.equal(data.queries.sortNanos.p95, 9);
  assert.equal(data.queries.reducedChecks, 2);
  assert.equal(data.queries.reasons.active, 2);
  assert.throws(() => report(dir, { ...cfg, trace: true }), /Missing trace/);
  assert.throws(() => report(dir, { ...cfg, yielded: true }), /Unexpected query/);
  assert.throws(() => report(dir, { ...cfg, scene: 'moving' }), /Unexpected block/);
  writeFileSync(query, 'tick,size,candidates,checks,recomputes,reason\n2,42,8,8,1,shadow\n');
  assert.throws(() => report(dir, cfg), /Unexpected check count/);
  writeFileSync(query, 'tick,size,candidates,checks,recomputes,reason\n1,42,8,42,1,mismatch\n');
  assert.throws(() => report(dir, cfg), /Shadow mismatch/);
  writeFileSync(query, 'tick,size,candidates,checks,recomputes\n2,42,,8,1\n');
  assert.throws(() => report(dir, cfg), /Invalid candidates/);
  writeFileSync(join(dir, 'fpu-ticks.csv'), rows.replace('3,30', '4,30'));
  assert.throws(() => report(dir, cfg), /Gap/);
});

// Generate frames from a producer that writes one duration after each tick.
function syntheticHistory(start,windows=6,repeatAt=[]) {
  const ring=Array.from({length:100},(_,i)=>(1+i)*10000);
  const frames=[['begin',...ring]],ticks=[];
  for (let n=0;n<windows*stride;n++) {
    const k=(start+n)%100;
    if (!repeatAt.includes(n)) ring[k]=(n+200)*12345;
    ticks.push(ring[k]);
    if (n%stride===stride-1) frames.push([n+1===windows*stride?'end':'sample',...ring]);
  }
  return {frames,ticks};
}
const serialize=frames=>frames.map(row=>row.join(',')).join('\n')+'\n';
test('1.20.1 tick history recovers every ring phase, wraps and equal time slots',()=>{
  for (let phase=0;phase<100;phase++) {
    const {frames,ticks}=syntheticHistory(phase,7,[0,39,44,141,264]);
    assert.deepEqual(history(serialize(frames),ticks.length),{phase,times:ticks});
  }
  const {frames,ticks}=syntheticHistory(73,4);
  const summary=tickWindow(serialize(frames),ticks.length);
  assert.equal(summary.all.ticks,160);
  assert.equal(summary.all.p95,ticks[151]/1e6);
  assert.equal(summary.all.max,ticks.at(-1)/1e6);
  assert.equal(summary.withoutMarkers.ticks,156);
  assert.equal(summary.withoutMarkers.totalNanos,ticks.reduce((s,x,i)=>s+(i%40===0?0:x),0));
});
test('1.20.1 history refuses ambiguous, missing, stale, malformed and out-of-band writes',()=>{
  const {frames,ticks}=syntheticHistory(27);
  const reject=change=>{const copy=structuredClone(frames);change(copy);assert.throws(()=>history(serialize(copy),ticks.length));};
  reject(f=>f.pop());
  reject(f=>f.push(f.at(-1)));
  reject(f=>f[1][0]='begin');
  reject(f=>f[2]=f[1]);
  reject(f=>f[2].pop());
  reject(f=>f[2][1]=0);
  reject(f=>f[2][1]='3.1');
  reject(f=>f[1][1]++);
  reject(f=>f[4]=f[5]);
  const tied=syntheticHistory(91,1,[0,39]);
  assert.throws(()=>history(serialize(tied.frames),40),/Ambiguous ring phase/);
});
test('1.20.1 timing pack uses live AI, checks every piston and rejects fractional windows',t=>{
  for (const scene of ['array','split']) {
    const base=scratch(t);
    writePack(base,{version:'1.20.1',scene,warmup:1200,ticks:6000});
    const opts={mc:'1.20.1',scene,warmup:600,ticks:1200};
    const folder=join(base,'datapacks/fpu_bench/data/fpu_bench/functions');
    const read=id=>readFileSync(join(folder,id+'.mcfunction'),'utf8');
    windowPack(folder,opts);
    assert.equal(read('armed').match(/run say PORT_INVALID_RIG/g)?.length,scene==='array'?256:12);
    assert.match(read('armed'),scene==='array'?/PORT_RIG 288 256/:/PORT_RIG 96 12/);
    for(const stage of ['armed','warm','finish']) assert(read(stage).includes('NoAI:1b'));
    assert.match(read('run'),/function fpu_bench:on 20t/);
    assert.match(read('run'),/function fpu_bench:warm 600t/);
    assert.match(read('warm'),/#cycles fpubench 0/);
    assert.equal(read('off').split('scoreboard players add #cycles fpubench 1').length,2);
    assert(read('finish').includes('#period fpubench '+(scene==='array'?8:20)));
    assert.match(read('finish'),/PORT_INVALID_CYCLES/);
    assert.match(read('finish'),/PORT_CYCLES_OK/);
    assert.match(read('sample'),/#gap fpubench matches 40/);
    assert.match(read('sample'),/#part fpubench matches 30 run say FPU_TICKS_END/);
    assert.throws(()=>windowPack(folder,{...opts,ticks:41}));
    assert.throws(()=>windowPack(folder,{...opts,mc:'1.21.1'}));
  }
});

test('mounted plan invalidates in the same tick and only comes back on the exact cart',()=>{
  const messages=['INITIAL','BEFORE','BOAT','AFTER'].map(k=>'server FPU_SEAT_'+k);
  for (const mode of ['active','shadow']) {
    const reasons=[mode,mode,'passenger',mode==='active'?'bypass':'passenger',mode,mode];
    const lines=reasons.map((reason,i)=>{
      const c=reason===mode?8:128;
      return [90+(i>=4?2:0),128,c,mode==='shadow'?128:c,0,0,0,0,0,0,reason,1,394,100,6,4000+i,0,0,0,0,0,''].join(',');
    });
    const summary=passengerSummary(lines,mode,128,messages);
    assert.equal(summary[1].candidates,8);
    assert.equal(summary[2].candidates,128);
    assert.equal(summary[5].candidates,8);
    assert.throws(()=>passengerSummary(lines,mode,128,messages.slice(1)));
    for(const [index,field,value] of [[2,10,mode],[2,16,1],[2,18,1],[2,20,1],[3,0,91],[5,2,128]]) {
      const corrupt=lines.slice(),fields=corrupt[index].split(',');
      fields[field]=value;
      corrupt[index]=fields.join(',');
      assert.throws(()=>passengerSummary(corrupt,mode,128,messages));
    }
  }
});

test('tick comparison needs matching artifacts, paired order, raw history and overlapping windows',()=>{
  const cfg={mc:'1.20.1',target:'fabric-1.20.1',scene:'array',reference:'vanilla',
    mode:'window',profile:'window',aligned:true,simultaneous:true,pairs:2,ticks:120,warmup:200,
    groupOrder:['vanilla','active'],args:['-javaagent:tick-window.jar'],official:{args:['-javaagent:tick-window.jar']},
    worldSha256:'original',fpuSha256:'release'};
  const rows=[],files=new Map();
  for (const pair of [1,2]) {
    for(const group of pair===1?cfg.groupOrder:cfg.groupOrder.toReversed()) {
      const {frames}=syntheticHistory(pair*10,3);
      if(group==='vanilla') for(const frame of frames)
        for(let i=1;i<=100;i++) frame[i]*=2;
      const csv=serialize(frames),data=Buffer.from(csv);
      const hash=createHash('sha256').update(data).digest('hex');
      files.set('fabric-1.20.1-array-vanilla-'+pair+'-'+group+'.csv.gz',data);
      rows.push({pair,group,worldSha256:cfg.worldSha256,fpuSha256:group==='active'?cfg.fpuSha256:null,
        reference:cfg.reference,scene:cfg.scene,mode:cfg.mode,target:cfg.target,
        timedStart:5000*pair+rows.length,wallMs:6000,switches:[],windowSha256:hash,history:tickWindow(csv,cfg.ticks)});
    }
  }
  const validate=input=>windowSummary([cfg],input,name=>files.get(name))[0];
  const result=validate(rows);
  assert.equal(result.meanChangePercent,-50);
  assert.equal(result.faster,2);
  assert.equal(result.active.ticks,240);
  assert.equal(result.withoutMarkers.active.ticks,234);
  for(const change of [r=>r.pop(),r=>r.reverse(),r=>r[1].switches.push('-Dfpu.stats=true'),
    r=>r[0].history.all.p95++,r=>r[1].windowSha256='bad',r=>r[1].timedStart+=8000,
    r=>r[2].fpuSha256='other',r=>r[2].worldSha256='different']) {
    const damaged=structuredClone(rows);
    change(damaged);
    assert.throws(()=>validate(damaged));
  }
});

test('independent sprint histories bind game markers, agent hash and exact tick range',()=>{
  const base=['-Xms2G','-Xmx2G','-XX:ActiveProcessorCount=3','-javaagent:tick-window.jar'];
  const cfg={version:'26.4.1',scenes:['split'],modes:['vanilla','active'],pairs:1,
    mod:'fastpathfindingupdates-fabric-26.4.1-0.6.0.jar',profile:'window',independentStarts:true,aligned:false,
    lanes:'auto',rigChecks:'extended',initialTimes:{split:82},windowSha256:'e'.repeat(64),warmup:1200,ticks:120,
    serverSha256:'ca9ff6a1b27e603d4abb3660eb00884019675471f8cfe99a4f4659d2c79ffa96',
    heap:'2G',processors:3,args:{active:[...base,'-cp','libs/*;server.jar','net.fabricmc.loader.impl.launch.knot.KnotServer','nogui'],
      vanilla:[...base,'-jar','server.jar','nogui']}};
  const rows=[],raw=new Map();
  const command='tick sprint 120t',clock='time query gametime';
  const gameTime='The game time is 2000 tick(s)',sprint='The game is sprinting';
  const completion='Sprint completed with 100 ticks per second, or 10.00 ms per tick';
  for(const [lane,mode] of cfg.modes.entries()) {
    const bytes=Buffer.from(serialize(syntheticHistory(19,3).frames));
    raw.set(mode,bytes);
    const messages=['Starting Minecraft server on 127.0.0.1:0','FPU_READY 96',sprint,completion,
      'FPU_RIG 96 12','FPU_START',gameTime,sprint,gameTime,'FPU_TICKS_BEGIN','FPU_TICKS_SAMPLE',
      'FPU_TICKS_SAMPLE',completion,'FPU_TICKS_END','FPU_RIG 96 12','FPU_FINISH'];
    if(mode==='active') messages.unshift('Loading Minecraft 26.4.1 with Fabric Loader',
      '[FPU] fabric-26.4.1 mode=ACTIVE stats=false','[FPU] linked source=1 check=1 recompute=1 fast=true',
      ...hotMarkers('0.6.0').map(h=>'[FPU] '+h));
    const measure=ticks=>({ticks,gameTps:100,gameMeanMspt:10,wallMs:ticks*10});
    rows.push({scene:'split',mode,pair:1,lane,timedStart:700+lane*11,
      waitMs:{warmup:0,ticks:0},warmup:measure(1200),ticks:measure(120),messages,
      commands:['function fpu_bench:trial','tick sprint 1200t','function fpu_bench:start',
        clock,'schedule function fpu_bench:capture 1t replace',command,clock,'tick query','function fpu_bench:finish','stop'],
      windowSha256:createHash('sha256').update(bytes).digest('hex'),history:tickWindow(bytes.toString(),cfg.ticks)});
  }
  const run=(c,r)=>compareWindows(c,r,item=>raw.get(item.mode))[0];
  const found=run(cfg,rows);
  assert.equal(found.all.vanilla.ticks,120);
  assert.equal(found.withoutMarkers.active.ticks,117);
  assert.equal(found.trials[0].overlapMs,1189);
  for (const edit of [
    c=>c.args.active.unshift('-Dfpu.stats=true'),
    (c,r)=>r[1].history.all.p99++,(c,r)=>r[0].messages[8]='The game time is 2001 tick(s)',
    (c,r)=>r[0].messages.splice(10,1),(c,r)=>r[0].messages[4]='FPU_RIG 96 11',
    c=>c.initialTimes.split++,
    (c,r)=>r[0].messages.splice(12,2,'FPU_TICKS_END',completion),
    (c,r)=>r[0].messages.splice(11,2,completion,'FPU_TICKS_SAMPLE'),
    (c,r)=>r[1].waitMs.ticks=1,(c,r)=>r[1].commands[4]='wrong schedule'
  ]) {
    const copy=structuredClone([cfg,rows]);
    edit(...copy);
    assert.throws(()=>run(...copy));
  }
});
