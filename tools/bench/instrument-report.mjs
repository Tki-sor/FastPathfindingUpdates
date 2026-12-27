// Offline replay of an instrument.mjs evidence directory. No server or JVM needed.
import { strict as assert } from 'node:assert';
import { createHash } from 'node:crypto';
import { createReadStream, existsSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { createGunzip, gunzipSync } from 'node:zlib';
import { verifySceneHooks } from './markers.mjs';
import { scenes } from './scenes.mjs';
import { stats } from './report.mjs';

export const selected = ['split','array','dense','moving','small'];
export const sha = bytes => createHash('sha256').update(bytes).digest('hex');
export const worldHash = files => sha(files.map(([path,hash]) => path + '\0' + hash).join(''));
export const failures = /FPU_INVALID|shadow mismatch|disabling CSV diagnostics|Failed to load function|Unknown function|Unknown or incomplete command|Incorrect argument|Interrupted the current tick sprint|Exception in server tick loop|Encountered an unexpected exception/i;
const clock = 'time query gametime';
export const commands = cfg => [
  ['function fpu_bench:trial'],
  [clock,'tick sprint ' + cfg.warmup + 't',clock],
  [clock,'function fpu_bench:start'],
  [clock,'tick sprint ' + cfg.ticks + 't',clock],
  [clock,'tick query','function fpu_bench:finish'],
  [clock,'stop']
];

// Read Data.Time from a named, compressed NBT compound, not from an arbitrary
// byte match (e.g. a string tag containing "Time"). This is the overworld clock.
export function levelTime(bytes) {
  const b = gunzipSync(bytes, { maxOutputLength: 2**20 });
  let i = 0, time;
  const str = () => {
    const len = b.readUInt16BE(i);
    i += 2;
    const value = b.toString('utf8',i,i+len);
    i += len;
    return value;
  };
  function visit(type, keys, depth = 0) {
    assert(depth <= 32 && i <= b.length && type >= 1 && type <= 12, 'Invalid NBT');
    if (type === 10) {
      for (let tag; (tag = b.readUInt8(i++)) !== 0;) {
        const key = str();
        visit(tag, [...keys,key], depth + 1);
      }
    } else if (type === 8) str();
    else if ([7,9,11,12].includes(type)) {
      const child = type === 9 ? b.readUInt8(i++) : null;
      const n = b.readInt32BE(i);
      i += 4;
      assert(n >= 0 && n <= b.length);
      if (type === 9) for (let a = 0; a < n; a++) visit(child, [], depth + 1);
      else i += n * ({7:1,11:4,12:8})[type];
    } else {
      if (type === 4 && depth === 2 && keys[0] === 'Data' && keys[1] === 'Time') {
        assert.equal(time, undefined, 'Duplicate Data.Time');
        time = Number(b.readBigInt64BE(i));
      }
      i += [0,1,2,4,8,4,8][type];
    }
  }
  assert.equal(b[i++], 10);
  str();
  visit(10, []);
  assert.equal(i,b.length);
  assert(Number.isSafeInteger(time) && time >= 0 && time < 2147483647, 'Expected unwrapped Data.Time');
  return time;
}

export function verifyWorld(scene, proof, hash) {
  const { files, functions, level } = proof;
  assert.equal(worldHash(files), hash, scene + ' initial world digest');
  const manifest = new Map(files);
  assert.equal(manifest.size, files.length);
  const data = Buffer.from(level,'base64');
  assert.equal(sha(data), manifest.get('level.dat'));
  const fn = key => {
    const body = functions[key];
    assert.equal(sha(body), manifest.get('datapacks/fpu_bench/data/fpu_bench/function/' + key + '.mcfunction'));
    return body.trim().split(/\r?\n/);
  };
  const p = scenes[scene], count = (p.villagers ?? p.cows) * p.centers.length;
  const mob = p.cows ? 'cow' : 'villager';
  const rig = ['execute if entity @e[type=minecraft:' + mob + ',nbt={NoAI:1b}] run say FPU_INVALID_AI'];
  for (const [i,x] of p.centers.entries()) {
    rig.push('execute store result score #room'+i+' fpubench run execute if entity @e[type=minecraft:'+mob+
      ',x='+(x-32)+',y=98,z=-32,dx=63,dy=15,dz=63]');
    rig.push('execute unless score #room'+i+' fpubench matches '+(p.villagers ?? p.cows)+' run say FPU_INVALID_ROOM_'+i);
  }
  const rows = p.rows ?? 1;
  for (let n=0;n<p.pistons;n++) for (let z=0;z<rows;z++) {
    rig.push('execute unless block '+(n-Math.floor(p.pistons/2))+' 99 '+(z-Math.floor(rows/2))+
      ' minecraft:sticky_piston[facing=up,extended=true] run say FPU_INVALID_RIG');
  }
  rig.push('say FPU_RIG '+count+' '+(p.pistons*rows));
  assert.deepEqual(fn('rig'),rig,scene+' rig/AI verification');
  for (const phase of ['start','finish']) {
    if (p.pistons) assert(fn(phase).some(s => s.includes('piston_head[facing=up,type=sticky] run function fpu_bench:validated_'+phase)));
    const gate = fn((p.pistons ? 'validated_' : '') + phase);
    assert(gate.includes('function fpu_bench:rig') && gate.includes('execute unless score #n fpubench matches '+count+' run say FPU_INVALID_COUNT'));
    assert.equal(gate.at(-1),'say FPU_'+phase.toUpperCase());
  }
  if (p.pistons) {
    assert(fn('begin').includes('schedule function fpu_bench:on 20t'));
    assert(fn('on').includes('schedule function fpu_bench:off '+p.interval+'t'));
    assert(fn('off').includes('schedule function fpu_bench:on '+p.interval+'t'));
  }
  return levelTime(data);
}

export function verifyConsole(log, cfg, scene, mode, initial, final) {
  assert.doesNotMatch(log, failures);
  const lines = log.split(/\r?\n/).map(s => s.trimEnd());
  const once = marker => assert.equal(lines.filter(s => s.includes(marker)).length,1,'Expected one '+marker);
  for (const marker of ['Starting minecraft server version 26.4.1','Starting Minecraft server on 127.0.0.1:0',
    'Loading Minecraft 26.4.1 with Fabric Loader','Loading 5 mods:','Stopping server']) once(marker);
  assert.deepEqual([...log.matchAll(/^[ \t]*- (\S+) [^\r\n]+$/gm)].map(m => m[1]).sort(),
    ['fabricloader','fastpathfindingupdates','java','minecraft'],'Unexpected Fabric mod list');
  const release = [...log.matchAll(/^[ \t]*- fastpathfindingupdates (\S+)\s*$/gm)].map(m => m[1]);
  assert.deepEqual(release,[cfg.release]);
  const active = mode === 'active', navigation = active || mode === 'shadow';
  assert(active || mode==='off' || mode==='shadow');
  once('[FPU] fabric-26.4.1 mode=' + mode.toUpperCase() + ' stats=true reuse=' + navigation);
  const status = lines.filter(l => l.includes('[FPU] fabric-26.4.1 mode='));
  assert.equal(status.length,1);
  for (const flag of ['brain','collisions','shapes','columns','requirements','pending']) assert(status[0].includes(' '+flag+'='+(flag==='columns'?navigation:active)),flag);
  const linked = lines.filter(l => l.includes('[FPU] linked '));
  assert.equal(linked.length,navigation ? 1 : 0);
  if (navigation) assert.match(linked[0],/ServerLevel\.sendBlockUpdated.* source=1 check=1 recompute=1 fast=false$/);
  verifySceneHooks(cfg.release,scene,lines,active);

  const p = scenes[scene], count = p.centers.length * (p.villagers ?? p.cows);
  const rig = 'FPU_RIG '+count+' '+(p.pistons * (p.rows ?? 1));
  const events = [], times = [], reports = [];
  let recentSample;
  for (const line of lines) {
    const time = /The game time is (\d+) tick\(s\)$/.exec(line);
    const report = /Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick$/.exec(line);
    const recent = /Percentiles: P50: [\d.]+ms P95: [\d.]+ms P99: [\d.]+ms\. Sample: (\d+)$/.exec(line);
    const marker = /\bFPU_(?:READY|RIG|START|FINISH)\b.*$/.exec(line);
    if (time) { times.push(+time[1]); events.push('time'); }
    if (line.endsWith('The game is sprinting')) events.push('sprint');
    if (report) { reports.push({tps:+report[1],meanMspt:+report[2]}); events.push('completed'); }
    if (recent) { recentSample=+recent[1]; events.push('query'); }
    if (marker) events.push(marker[0]);
    if (line.endsWith('Stopping server')) events.push('stop');
  }
  const sprint = ['time','sprint','time','completed','time'];
  assert.deepEqual(events,['FPU_READY '+count,...sprint,rig,'FPU_START',...sprint,'query',rig,'FPU_FINISH','time','stop']);
  assert(recentSample>0 && reports.every(r=>Number.isFinite(r.meanMspt) && r.meanMspt>0));
  const [warm,confirmWarm,warmEnd,start,confirm,end,stop] = times;
  assert.equal(warm,confirmWarm,'Warmup command straddled ticks');
  assert.equal(start,confirm,'Measurement command straddled ticks');
  assert(warm>initial && warmEnd>warm+cfg.warmup && start>=warmEnd && end>start+cfg.ticks
    && stop>=end && final>=stop, 'Inconsistent game-time markers');
  // DedicatedServer processes the command after the world clock advances.
  // ServerTickRateManager decrements the sprint budget on the NEXT loop.
  const first = start-initial+1, last = first+cfg.ticks-1;
  return {initial,final,times,first,last,preTicks:first-1,postTicks:final-initial-last,
    nativeWarmup:reports[0],nativeSprint:reports[1],recentSample};
}

const uint = s => {
  assert(/^\d+$/.test(s) && Number.isSafeInteger(+s),'Invalid unsigned integer');
  return +s;
};
const distribution = a => {
  const [first,last] = [a[0],a.at(-1)];
  const {mean,p50,p95,p99} = stats(a);
  return {first,last,min:a[0],mean,p50,p95,p99,max:a.at(-1)};
};

export function tickStats(text, window, collect) {
  const lines = text.trimEnd().split(/\r?\n/);
  assert.equal(lines.shift(),'tick,msptNanos,usedBytes');
  assert.equal(lines.length,window.final-window.initial,'Data.Time delta differs from CSV length');
  const ms = [], bytes = [];
  for (const [i,line] of lines.entries()) {
    const row = line.split(',').map(uint);
    assert.equal(row.length,3);
    const [tick,nanos,used] = row;
    assert.equal(tick,i+1,'Tick gap or duplicate');
    assert(nanos>0 && used>0);
    if (tick<window.first || tick>window.last) continue;
    ms.push(nanos/1e6);
    bytes.push(used);
    if(collect)collect(nanos/1e6,used);
  }
  assert.equal(ms.length,window.last-window.first+1);
  return {count:ms.length,mspt:distribution(ms),usedHeapBytes:distribution(bytes)};
}

export const queryHeader = 'tick,size,candidates,checks,recomputes,maintenanceNanos,lookupNanos,sortNanos,checkNanos,recomputeNanos,reason,world,x,y,z,query,rosterReused,pathsReused,indexReused,planReused,columnPlan';
// A piston array can generate millions of rows. Stream them and retain only
// bounded counters and IDs awaiting completion of an enclosing (nested) query.
export async function queryStats(rows, window, scene,mode='active') {
  assert(['active','shadow'].includes(mode));
  const shadow=mode==='shadow';
  const outside={queries:0,recomputes:0};
  const fields = queryHeader.split(',');
  const sums = Object.fromEntries([...fields.slice(1,10),...fields.slice(16)].map(k => [k,0]));
  const worlds = new Map(), reasons = Object.create(null);
  let header = false, count = 0, reduced = 0, lastTick = -1, busyTicks = 0;
  if (rows) for await (const line of rows) {
    if (!header) { assert.equal(line,queryHeader); header=true; continue; }
    const cols = line.split(',');
    assert.equal(cols.length,fields.length);
    const tick = uint(cols[0]), reason = cols[10], world = cols[11], serial = uint(cols[15]);
    assert(tick>=lastTick && tick<=window.final-window.initial && serial>0 && /^-?\d+$/.test(world));
    assert(/^[a-z-]+$/.test(reason) && !['observe',shadow?'active':'shadow','mismatch','baseline','disabled'].includes(reason));
    for (let j=12;j<=14;j++) assert(reason==='position' && !cols[j] || /^-?\d+$/.test(cols[j]));
    if (!worlds.has(world)) worlds.set(world,{next:1,pending:new Set()});
    const sequence = worlds.get(world);
    assert(serial>=sequence.next && !sequence.pending.has(serial),'Duplicate update serial');
    if (serial===sequence.next) {
      sequence.next++;
      while (sequence.pending.delete(sequence.next)) sequence.next++;
    } else sequence.pending.add(serial);
    const inside = tick>=window.first && tick<=window.last;
    for (let j=1;j<fields.length;j++) {
      if (j>=10 && j<=15) continue;
      const value = uint(cols[j]);
      if (j>=16) assert(value<=1);
      if (inside) sums[fields[j]] += value;
    }
    const size = +cols[1], candidates = +cols[2], checks = +cols[3], recomputes = +cols[4];
    assert(candidates<=size && recomputes<=candidates,'Inconsistent candidate coverage');
    if(shadow) {
      assert(checks===size && (reason==='shadow'||candidates===size),'Shadow must run the entire original loop');
      if(!inside){outside.queries++;outside.recomputes+=recomputes;}
    } else assert(checks===candidates && (reason==='active'||checks===size),'Invalid query counters');
    if (inside) {
      count++;
      if (tick!==lastTick) busyTicks++;
      if (candidates<size) reduced++;
      reasons[reason]=(reasons[reason]??0)+1;
    }
    lastTick = tick;
  }
  if (rows) assert(header);
  for (const sequence of worlds.values()) assert.equal(sequence.pending.size,0,'Missing query serial');
  assert.equal(count===0,scene==='moving','Unexpected number of block updates');
  assert(Object.values(sums).every(Number.isSafeInteger));
  return {count,busyTicks,reduced,reasons:{...reasons},sums,...(shadow?{outside}:{}),
    mean:count ? Object.fromEntries(Object.entries(sums).map(([k,v]) => [k,v/count])) : null};
}

export async function readTrial(root, cfg, row, initial) {
  const {scene,pair,mode} = row;
  const dir = join(root,[scene,pair,mode].join('-'));
  assert.equal(row.worldSha256,cfg.worlds[scene]);
  assert.equal(row.fpuSha256,cfg.fpuSha256);
  assert.deepEqual(row.commands,commands(cfg));
  assert.deepEqual(row.args,cfg.args[mode]);
  const names = ['console.log.gz','level.dat.gz','fpu-ticks.csv.gz'];
  if (mode!=='off' && (scene!=='moving' || existsSync(join(dir,'fpu-queries.csv.gz')))) names.push('fpu-queries.csv.gz');
  assert.deepEqual(readdirSync(dir).sort(),names.sort());
  const hashes = {};
  for (const name of names) {
    const sum = createHash('sha256');
    for await (const data of createReadStream(join(dir,name))) sum.update(data);
    hashes[name]=sum.digest('hex');
  }
  const read = name => gunzipSync(readFileSync(join(dir,name+'.gz'))).toString('utf8');
  const final = levelTime(readFileSync(join(dir,'level.dat.gz')));
  const window = verifyConsole(read('console.log'),cfg,scene,mode,initial,final);
  const ticks = tickStats(read('fpu-ticks.csv'),window);
  let queries = null;
  if (mode!=='off') {
    const gz = join(dir,'fpu-queries.csv.gz');
    const stream = existsSync(gz) ? createReadStream(gz).pipe(createGunzip()) : null;
    queries = await queryStats(stream ? createInterface({input:stream,crlfDelay:Infinity}) : null,window,scene,mode);
  }
  return {hashes,window,...ticks,queries};
}

export function summary(cfg, rows) {
  if (cfg.purpose==='shadow') {
    const results=[];
    let i=0;
    for(const scene of cfg.scenes) for(let pair=1;pair<=cfg.pairs;pair++) {
      const r=rows[i++];
      assert.deepEqual([r?.scene,r?.pair,r?.mode,r?.count],[scene,pair,'shadow',cfg.ticks]);
      assert.equal(r.queries.sums.size,r.queries.sums.checks);
      results.push({scene,pair,queries:r.queries});
    }
    assert.equal(i,rows.length);
    return {method:'Functional validation only. Vanilla predicates run once on the original ordered set. Planned candidates are checked against live hits on each update. Counts for warmup and other ticks are separate.',ticks:cfg.ticks,results};
  }
  const pairs = [];
  let i=0;
  for (const scene of cfg.scenes) for (let pair=1;pair<=cfg.pairs;pair++) {
    const results = {};
    for (const mode of pair%2 ? ['off','active'] : ['active','off']) {
      const row = rows[i++];
      assert.deepEqual([row?.scene,row?.pair,row?.mode],[scene,pair,mode]);
      assert.equal(row.count,cfg.ticks);
      const {mspt,usedHeapBytes,queries} = row;
      results[mode] = {mspt,usedHeapBytes,queries};
    }
    const {off,active}=results;
    const changePercent = Object.fromEntries(['mean','p50','p95','p99'].map(k =>
      [k,100*(active.mspt[k]/off.mspt[k]-1)]));
    pairs.push({scene,pair,...results,changePercent});
  }
  assert.equal(i,rows.length);
  return {method:'Diagnostic OFF+stats vs ACTIVE+stats. Both use Fabric and the same FPU JAR. OFF has no query hook. Nearest rank over all measured ticks. Heap usage is not allocation. Do not pool with uninstrumented trials.',ticks:cfg.ticks,pairs};
}

// Pool individual measured ticks, never averages of per-run percentiles.
// readTicks supplies the already verified tick CSV for one trial at a time.
export function aggregate(cfg,rows,readTicks) {
  const results=cfg.scenes.map(scene=>{
    const runs=rows.filter(row=>row.scene===scene);
    const result={scene,pairs:cfg.pairs};
    for(const mode of cfg.modes) {
      const group=runs.filter(row=>row.mode===mode);
      assert.equal(group.length,cfg.pairs);
      const times=[],heap=[];
      for(const row of group) {
        const measured=tickStats(readTicks(row),row.window,(ms,bytes)=>{
          times.push(ms);
          heap.push(bytes);
        });
        assert.equal(measured.count,cfg.ticks);
        assert.deepEqual(measured.mspt,row.mspt);
        assert.deepEqual(measured.usedHeapBytes,row.usedHeapBytes);
      }
      const {total,...usedHeapBytes}=stats(heap);
      result[mode]={ticks:times.length,mspt:stats(times),usedHeapBytes};
    }
    const active=runs.filter(row=>row.mode==='active').map(row=>row.queries);
    const sum=fn=>active.reduce((n,r)=>n+fn(r),0);
    const count=sum(r=>r.count);
    const sums=Object.fromEntries(Object.keys(active[0].sums).map(k=>[k,sum(r=>r.sums[k])]));
    assert(Object.values(sums).every(Number.isSafeInteger));
    result.queries={count,busyTicks:sum(r=>r.busyTicks),reduced:sum(r=>r.reduced),sums,
      mean:count?Object.fromEntries(Object.entries(sums).map(([k,v])=>[k,v/count])):null,
      checkReductionPercent:sums.size?100*(1-sums.checks/sums.size):null};
    return result;
  });
  return {method:'Diagnostics only. Pool measured ticks by scene and mode, then take nearest ranks. Heap is sampled usage in bytes. Query means weight every update equally and only cover the active group.',results};
}

export function validateConfig(cfg) {
  assert.equal(cfg.version,'26.4.1');
  assert.equal(cfg.seed,'12001384');
  assert(['instrumented','shadow'].includes(cfg.purpose));
  assert.equal(cfg.serverSha256,'ca9ff6a1b27e603d4abb3660eb00884019675471f8cfe99a4f4659d2c79ffa96');
  assert.match(cfg.java,/^(?:java|openjdk) 25\b/m);
  assert.match(cfg.heap,/^\d+[MG]$/i);
  assert(Number.isInteger(cfg.processors) && cfg.processors>0);
  assert.deepEqual(cfg.modes,cfg.purpose==='shadow'?['shadow']:['off','active']);
  assert.equal(cfg.mod,'fastpathfindingupdates-fabric-26.4.1-'+cfg.release+'.jar');
  assert.match(cfg.release,/^\d+\.\d+\.\d+(?:[-+][\w.+-]+)?$/);
  assert(/^[0-9a-f]{64}$/.test(cfg.fpuSha256));
  assert(cfg.scenes.length>0 && new Set(cfg.scenes).size===cfg.scenes.length && cfg.scenes.every(s=>selected.includes(s)));
  for (const n of [cfg.warmup,cfg.ticks,cfg.pairs]) assert(Number.isInteger(n) && n>0);
  const cp = cfg.args[cfg.modes.at(-1)].at(-3);
  assert.match(cp,/^libs\/\*[;:]server\.jar$/);
  for (const mode of cfg.modes) assert.deepEqual(cfg.args[mode],[
    '-Xms'+cfg.heap,'-Xmx'+cfg.heap,'-XX:ActiveProcessorCount='+cfg.processors,
    ...(mode==='active'?[]:['-Dfpu.mode='+mode]),'-Dfpu.stats=true','-Dfpu.sampleRate=1','-Dfpu.trace=false','-Dfpu.species=false',
    '-cp',cp,'net.fabricmc.loader.impl.launch.knot.KnotServer','nogui'
  ]);
}

export function finish(root,cfg,rows) {
  writeFileSync(join(root,'summary.json'),JSON.stringify(summary(cfg,rows),null,2)+'\n');
}

export async function verify(root) {
  const read = name => readFileSync(join(root,name),'utf8');
  const cfg = JSON.parse(read('config.json'));
  validateConfig(cfg);
  const rows = read('runs.ndjson').trim().split(/\r?\n/).map(line=>JSON.parse(line));
  assert.deepEqual(summary(cfg,rows),JSON.parse(read('summary.json')));
  const initial = {};
  for (const scene of cfg.scenes) initial[scene] = verifyWorld(scene,
    JSON.parse(gunzipSync(readFileSync(join(root,scene+'-world.json.gz')))),cfg.worlds[scene]);
  for (const row of rows) {
    const result = await readTrial(root,cfg,row,initial[row.scene]);
    assert.deepEqual(row,{...row,...result});
  }
  console.log('Verified',rows.length,'instrumented trials of',cfg.ticks,'ticks each');
}

if (import.meta.main) {
  assert(process.argv[2],'node tools/bench/instrument-report.mjs <evidence directory>');
  await verify(process.argv[2]);
}
