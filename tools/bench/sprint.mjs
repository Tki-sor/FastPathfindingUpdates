// Console-only measurements on unmodified 26.4.1 and Fabric. Each trial
// gets a fresh JVM and a fresh copy of the same loaded scenario.
import { timingFunctions } from './window-pack.mjs';
import { stride,tickWindow } from './history.mjs';
import { PairGate } from './paired.mjs';
import { hotMarkers } from './markers.mjs';
import { strict as assert } from 'node:assert';
import { execFileSync, spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  appendFileSync, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync,
  readFileSync, readdirSync, realpathSync, renameSync, writeFileSync
} from 'node:fs';
import { basename, delimiter, dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { parseArgs } from 'node:util';
import { properties, scenes, writePack } from './scenes.mjs';

const { values: flags } = parseArgs({ options: Object.fromEntries(
  ['server','java','mod','out','reuse','scenes','modes','pairs','warmup','ticks','heap','processors','profile','lanes']
    .map(k => [k, { type: 'string' }]).concat([['independent', { type: 'boolean' }]])
) });
const read = p => readFileSync(p, 'utf8');
const json = (p, data) => writeFileSync(p, JSON.stringify(data, null, 2) + '\n');
const digest = (p, algorithm = 'sha256') => createHash(algorithm).update(readFileSync(p)).digest('hex');
function number(key, fallback) {
  const value = Number(flags[key] ?? fallback);
  assert(Number.isInteger(value) && value > 0 && value <= 1_000_000, 'Invalid --' + key);
  return value;
}
function list(input, options) {
  const values = input.split(',');
  assert(values.every(s => options.includes(s)) && new Set(values).size === values.length, 'Invalid selection ' + input);
  return values;
}
if (!flags.out) throw Error('node tools/bench/sprint.mjs --java <java25> --mod <FPU jar> --out <new directory> [--reuse <batch,...>]');
const out = resolve(flags.out);
const java = realpathSync(flags.java ?? join(process.env.JAVA25_HOME ?? '', 'bin', process.platform === 'win32' ? 'java.exe' : 'java'));
const template = realpathSync(flags.server ?? '.servers/fabric-26.4.1');
const snapshots = (flags.reuse ?? '.servers/bench-fab26').split(',').map(p => realpathSync(p));
const server = join(template, 'server.jar');
const cfg = {
  version: '26.4.1', seed: '12001384', rigChecks: 'extended',
  java: execFileSync(java, ['--version'], { encoding: 'utf8', windowsHide: true }).trim(),
  heap: flags.heap ?? '2G', processors: number('processors', 3),
  pairs: number('pairs', 5), warmup: number('warmup', 1200), ticks: number('ticks', 6000),
  scenes: list(flags.scenes ?? 'split', Object.keys(scenes)),
  modes: list(flags.modes ?? 'fabric,active', ['fabric','active','vanilla']),
  serverSha256: digest(server), libraries: {}, worlds: {}, args: {}
};
assert(/^(?:java|openjdk) 25\b/m.test(cfg.java), 'Expected Java 25');
assert(/^\d+[MG]$/i.test(cfg.heap), 'Invalid heap');
// Optional simultaneous comparison. Swap launch order every pair. The default
// scheduler remains in control unless two explicit Windows masks are given.
if (flags.lanes) {
  assert.equal(cfg.modes.length, 2);
  assert(!flags.profile || flags.profile==='window');
  cfg.lanes = flags.lanes;
  cfg.aligned = true;
}
if (flags.independent) {
  assert(flags.lanes==='auto' && !flags.profile, 'Use --independent with --lanes auto and no profile');
  cfg.aligned=false;
  cfg.independentStarts=true;
}
if (flags.lanes && flags.lanes !== 'auto') {
  assert.equal(process.platform, 'win32');
  cfg.lanes = flags.lanes.split(',').map(Number);
  assert.equal(cfg.lanes.length, 2);
  for (const mask of cfg.lanes) {
    assert(Number.isInteger(mask) && mask > 0 && mask < 2**31);
    assert.equal(mask.toString(2).replaceAll('0','').length, cfg.processors);
  }
  assert.equal(cfg.lanes[0] & cfg.lanes[1], 0);
}
if (flags.profile) {
  assert(['window','jfr'].includes(flags.profile));
  if(flags.profile==='window') {
    assert(flags.lanes==='auto' && cfg.ticks%stride===0 && cfg.warmup>=100);
    assert.deepEqual(cfg.modes.toSorted(),['active','vanilla']);
    cfg.windowSha256=digest('build/tick-window.jar');
    // Complement the shared-start trials: both JVMs launch together but
    // each proceeds as soon as its own rig and warmup have passed. A
    // faster warmup cannot add dozens of seconds of uncounted AI ticks.
    cfg.aligned=false;
    cfg.independentStarts=true;
  }
  cfg.profile = flags.profile;
}
assert(/^eula=true\s*$/mi.test(read(join(template, 'eula.txt'))), 'Use an EULA-approved server template');
assert.equal(digest(server, 'sha1'), '20079a472e74225dc17f924ae69eb7710b372f58', 'Expected official Minecraft 26.4.1 server');
for (const name of ['JAVA_TOOL_OPTIONS','_JAVA_OPTIONS','JDK_JAVA_OPTIONS']) {
  assert(!process.env[name]?.includes('-Dfpu.'), name + ' overrides default FPU settings');
  assert(!/StartFlightRecording|-javaagent:|-agent(path|lib):/.test(process.env[name] ?? ''), 'Instrumentation in ' + name);
}
if (cfg.modes.includes('active')) {
  assert(flags.mod?.endsWith('.jar'), 'Need --mod <FPU jar>');
  cfg.mod = basename(flags.mod);
  cfg.fpuSha256 = digest(flags.mod);
}

// Hash names and contents, including entity and POI regions, not timestamps.
function treeDigest(dir) {
  const sum = createHash('sha256');
  function visit(path) {
    const file = join(dir, path);
    const stat = lstatSync(file);
    assert(!stat.isSymbolicLink(), 'Symlink in benchmark snapshot');
    if (stat.isDirectory()) {
      for (const child of readdirSync(file).sort()) visit(path ? path + '/' + child : child);
    } else {
      assert(stat.isFile());
      sum.update(path).update('\0').update(digest(file));
    }
  }
  visit('');
  return sum.digest('hex');
}

// Keep the generator's pulse, bed and population checks. Replace just its
// timed start/finish gates. The console starts each phase after confirmation.
function sprintPack(world, scene) {
  writePack(world, { ...cfg, scene });
  const folder = join(world, 'datapacks/fpu_bench/data/fpu_bench/function');
  const fn = (name, lines) => writeFileSync(join(folder, name + '.mcfunction'), lines.join('\n') + '\n');
  const p = scenes[scene];
  const count = p.centers.length * (p.villagers ?? p.cows);
  const trial = read(join(folder, 'trial.mcfunction')).trim().split(/\r?\n/);
  const counter = read(join(folder, 'start.mcfunction')).split(/\r?\n/)[0];
  const loaded = p.centers.flatMap(x => [-24,-8,8,24].flatMap(dx =>
    [-24,-8,8,24].map(z => `if loaded ${x+dx} 100 ${z}`))).join(' ');
  // Check every expected piston and room outside the timed sprint. During it,
  // retain the game's scheduled pulses and the original extension sentinel.
  const rig=[];
  const animals=p.cows?'cow':'villager';
  rig.push('execute if entity @e[type=minecraft:'+animals+',nbt={NoAI:1b}] run say FPU_INVALID_AI');
  for (const [i,x] of p.centers.entries()) {
    rig.push('execute store result score #room'+i+' fpubench run execute if entity @e[type=minecraft:'+animals+
      ',x='+(x-32)+',y=98,z=-32,dx=63,dy=15,dz=63]');
    rig.push('execute unless score #room'+i+' fpubench matches '+(p.villagers ?? p.cows)+' run say FPU_INVALID_ROOM_'+i);
  }
  for(let n=0;n<p.pistons;n++) for(let z=0;z<(p.rows??1);z++) {
    const px=n-Math.floor(p.pistons/2),pz=z-Math.floor((p.rows??1)/2);
    rig.push('execute unless block '+px+' 99 '+pz+' minecraft:sticky_piston[facing=up,extended=true] run say FPU_INVALID_RIG');
  }
  rig.push('say FPU_RIG '+count+' '+(p.pistons*(p.rows??1)));
  fn('rig',rig);
  for (const name of ['start','finish']) {
    const checks=read(join(folder,name+'.mcfunction')).trim().split(/\r?\n/);
    // During retraction the base itself can be a moving_piston. Synchronize
    // census with a settled head, then require ALL bases to be extended.
    // This one-shot poll operates outside both measurement intervals.
    if (p.pistons) {
      const x=-Math.floor(p.pistons/2);
      const ready='block '+x+' 99 0 minecraft:sticky_piston[facing=up,extended=true]';
      const head='block '+x+' 100 0 minecraft:piston_head[facing=up,type=sticky]';
      fn(name,['schedule function fpu_bench:'+name+' 1t replace',
        'execute if '+ready+' if '+head+' run function fpu_bench:validated_'+name]);
      fn('validated_'+name,['schedule clear fpu_bench:'+name,'function fpu_bench:rig',...checks]);
    } else fn(name,['function fpu_bench:rig',...checks]);
  }
  if(cfg.profile==='window') timingFunctions(fn,cfg.ticks,'capture');
  fn('load', ['# Started by the external controller after server initialization.']);
  fn('trial', [...trial.filter(s => s.startsWith('forceload add ')), 'schedule function fpu_bench:ready 20t']);
  fn('ready', [
    'schedule function fpu_bench:ready 5t', counter,
    `execute ${loaded} if score #n fpubench matches ${count} run function fpu_bench:begin`
  ]);
  fn('begin', [
    'schedule clear fpu_bench:ready',
    ...trial.filter(s => s.startsWith('schedule function fpu_bench:on ')),
    `say FPU_READY ${count}`
  ]);
}

mkdirSync(dirname(out), { recursive: true });
mkdirSync(out);
for (const scene of cfg.scenes) {
  const name = 'initial-' + scene;
  const source = snapshots.flatMap(dir => [join(dir, 'runtime', name), join(dir, name)])
    .find(dir => existsSync(join(dir, 'level.dat')));
  assert(source, 'Missing saved initial world for ' + scene);
  const world = join(out, name);
  cpSync(source, world, { recursive: true, filter: file => {
    assert(!lstatSync(file).isSymbolicLink(), 'Symlink in source world');
    return true;
  } });
  sprintPack(world, scene);
  cfg.worlds[scene] = treeDigest(world);
}
for (const mode of cfg.modes) {
  const dir = join(out, 'runtime-' + mode);
  mkdirSync(dir);
  copyFileSync(server, join(dir, 'server.jar'));
  copyFileSync(join(template, 'eula.txt'), join(dir, 'eula.txt'));
  const args = [`-Xms${cfg.heap}`, `-Xmx${cfg.heap}`, `-XX:ActiveProcessorCount=${cfg.processors}`];
  if(cfg.profile==='window') {
    copyFileSync('build/tick-window.jar',join(dir,'tick-window.jar'));
    assert.equal(digest(join(dir,'tick-window.jar')),cfg.windowSha256);
    args.push('-javaagent:tick-window.jar');
  }
  if (mode === 'vanilla') {
    args.push('-jar', 'server.jar');
  } else {
    mkdirSync(join(dir, 'libs'));
    const libs = join(template, 'libs');
    for (const name of readdirSync(libs).filter(n => n.endsWith('.jar')).sort()) {
      const path = join(dir, 'libs', name);
      copyFileSync(join(libs, name), path);
      const sha = digest(path);
      assert(!cfg.libraries[name] || cfg.libraries[name] === sha);
      cfg.libraries[name] = sha;
    }
    mkdirSync(join(dir, 'mods'));
    if (mode === 'active') copyFileSync(flags.mod, join(dir, 'mods', cfg.mod));
    args.push('-cp', 'libs/*' + delimiter + 'server.jar', 'net.fabricmc.loader.impl.launch.knot.KnotServer');
  }
  cfg.args[mode] = [...args, 'nogui'];
}
json(join(out, 'config.json'), cfg);

async function trial(scene, pair, mode, lane, gate) {
  const name = [scene,pair,mode].join('-');
  const dir = join(out, 'runtime-' + mode);
  const evidence = join(out, name);
  mkdirSync(evidence);
  const world = join(dir, name);
  cpSync(join(out, 'initial-' + scene), world, { recursive: true });
  assert.equal(treeDigest(world), cfg.worlds[scene], 'Snapshot changed');
  const history=cfg.profile==='window';
  if(history) assert(!existsSync(join(dir,'tick-window.csv')),'Stale timing snapshots');
  writeFileSync(join(dir, 'server.properties'),properties(name,cfg.seed)+(history?'enable-jmx-monitoring=true\n':''));
  if (mode !== 'vanilla') {
    assert.deepEqual(readdirSync(join(dir, 'mods')).filter(f => f.endsWith('.jar')), mode === 'active' ? [cfg.mod] : []);
    if (mode === 'active') assert.equal(digest(join(dir,'mods',cfg.mod)), cfg.fpuSha256);
  }
  const log = join(evidence, 'console.log');
  const row = { scene, pair, mode, commands: [], messages: [] };
  console.log(new Date().toISOString(), name);
  await new Promise((resolve, reject) => {
    const args = cfg.args[mode].slice();
    if (flags.profile==='jfr') {
      args.unshift('-XX:FlightRecorderOptions=stackdepth=96',
        '-XX:StartFlightRecording=settings=profile,jdk.ExecutionSample#period=2ms,dumponexit=true,filename=../' + name + '/ticks.jfr');
    }
    const child = spawn(java, args, { cwd: dir, windowsHide: true });
    let state = 'boot', sent, began, timer, kill, failure;
    function send(...commands) {
      row.commands.push(...commands);
      child.stdin.write(commands.join('\n') + '\n');
    }
    function stop(error) {
      failure ??= error;
      if (kill) return;
      if (child.stdin.writable) send('stop');
      kill = setTimeout(() => child.kill(), 60_000);
    }
    function timeout(ms) {
      clearTimeout(timer);
      timer = setTimeout(() => stop('Timeout during ' + state), ms);
    }
    const interrupt = () => stop('Interrupted');
    process.once('SIGINT', interrupt);
    process.once('SIGTERM', interrupt);
    child.on('error', e => stop(e.message));
    child.stdin.on('error', e => stop(e.message));
    if (cfg.lanes) {
      row.lane = lane;
      row.waitMs = {};
    }
    function align(phase) {
      if (!gate) return sprint(phase);
      if (cfg.independentStarts) {
        row.waitMs[phase]=0;
        return sprint(phase);
      }
      const waiting = performance.now();
      state = 'align-' + phase;
      timeout(780_000);
      gate.arrive(mode,phase,()=>{
        if (kill) return;
        row.waitMs[phase] = performance.now() - waiting;
        sprint(phase);
      },stop);
    }
    function bindLane() {
      try {
        assert(Number.isSafeInteger(child.pid) && child.pid > 0);
        const mask = cfg.lanes[lane];
        const applied = execFileSync('powershell.exe', ['-NoProfile','-NonInteractive','-Command',
          `$p=Get-Process -Id ${child.pid} -ErrorAction Stop; $p.ProcessorAffinity=[IntPtr]${mask}; $p.Refresh(); $p.ProcessorAffinity.ToInt64()`],
          { encoding: 'utf8', windowsHide: true, timeout: 20000 });
        assert.equal(Number(applied.trim()), mask);
        row.mask = mask;
      } catch (error) {
        stop(error.message);
      }
    }
    timeout(720_000);
    function sprint(phase) {
      state = phase;
      began = undefined;
      timeout(120_000 + cfg[phase] * 250);
      sent = performance.now();
      const command='tick sprint '+cfg[phase]+'t';
      if(history && phase==='ticks') {
        // DedicatedServer receives this batch after the level tick. Starting
        // the capture on the next tick aligns it with the first sprint tick.
        send('time query gametime','schedule function fpu_bench:capture 1t replace',command,'time query gametime');
      } else send(command);
    }
    function line(s) {
      const now = performance.now();
      appendFileSync(log, s + '\n');
      if (kill) return;
      if (/FPU_INVALID|shadow mismatch|Failed to load function fpu_bench|Unknown function.*fpu_bench|Interrupted the current tick sprint|Exception in server tick loop/.test(s)) return stop(s);
      if (/\[FPU\]|FPU_(READY|RIG|START|FINISH)|The game is sprinting|Sprint completed|Percentiles:|Starting Minecraft server on|Loading Minecraft 26\.4\.1 with Fabric Loader/.test(s)) row.messages.push(s.trim());
      if(history && /FPU_TICKS_|The game time is /.test(s)) row.messages.push(s.trim());
      if (state === 'boot' && /Done \([\d.,]+s\)!/.test(s)) {
        state = 'loading';
        timeout(60_000);
        if (Array.isArray(cfg.lanes)) bindLane();
        if (!kill) send('function fpu_bench:trial');
      } else if (state === 'loading' && s.includes('FPU_READY ')) {
        align('warmup');
      } else if (state === 'warmup' || state === 'ticks') {
        if (s.includes('The game is sprinting')) {
          began = now;
          if (cfg.lanes && state === 'ticks') row.timedStart = performance.timeOrigin + now;
        }
        const result = /Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick/.exec(s);
        if (!result) return;
        if (began === undefined) return stop('Missing sprint start marker');
        row[state] = {
          ticks: cfg[state], gameTps: +result[1], gameMeanMspt: +result[2],
          wallMs: now - began, commandToReportMs: now - sent
        };
        const warm = state === 'warmup';
        state = warm ? 'checking' : 'finishing';
        timeout(120_000);
        if (!warm) send('tick query');
        send('function fpu_bench:' + (warm ? 'start' : 'finish'));
      } else if (state === 'checking' && s.includes('FPU_START')) {
        align('ticks');
      } else if (state === 'finishing') {
        const result = /Percentiles: P50: ([\d.]+)ms P95: ([\d.]+)ms P99: ([\d.]+)ms\. Sample: (\d+)/.exec(s);
        if (result) row.recentMspt = { p50: +result[1], p95: +result[2], p99: +result[3], sample: +result[4] };
        if (s.includes('FPU_FINISH')) {
          state = 'complete';
          stop();
        }
      }
    }
    for (const stream of [child.stdout, child.stderr]) createInterface({ input: stream }).on('line', line);
    child.on('close', code => {
      clearTimeout(timer);
      clearTimeout(kill);
      process.off('SIGINT', interrupt);
      process.off('SIGTERM', interrupt);
      if (failure || code !== 0 || state !== 'complete') reject(Error(`${name} failed during ${state}: ${failure ?? code}. See ${log}`));
      else resolve();
    });
  });
  const output = read(log);
  assert(output.includes('Starting Minecraft server on 127.0.0.1:0'), name + ' bind address');
  assert.equal(row.messages.filter(x=>x.includes('FPU_RIG ')).length,2,name+' rig checks');
  assert.equal(/Loading Minecraft 26\.4\.1 with Fabric Loader/.test(output), mode !== 'vanilla', name);
  assert.equal(output.includes('[FPU]'), mode === 'active', name + ' mod list');
  if (mode === 'active') {
    assert(output.includes('[FPU] fabric-26.4.1 mode=ACTIVE stats=false'), name + ' FPU status');
    assert.equal((output.match(/\[FPU\] linked /g) ?? []).length, 1, name + ' hook count');
    assert(output.includes('source=1 check=1 recompute=1'), name + ' hook counts');
    assert(output.includes('fast=true'), name + ' diagnostic hook');
    if (output.includes('brain=')) {
      for (const marker of ['brain=true collisions=true',...hotMarkers(cfg.mod.slice('fastpathfindingupdates-fabric-26.4.1-'.length,-4))])
        assert(output.includes(marker), name + ' missing ' + marker);
    }
  }
  assert(!readdirSync(join(dir, 'logs')).some(f => f.startsWith('fpu-')), 'Unexpected diagnostic files');
  assert(row.recentMspt?.sample > 0, 'Missing tick query feedback');
  if(history) {
    const times=[...output.matchAll(/The game time is (\d+) tick\(s\)/g)].map(m=>+m[1]);
    assert.equal(times.length,2);
    assert.equal(times[0],times[1],'Sprint command straddled two ticks');
    const file=join(evidence,'tick-window.csv');
    renameSync(join(dir,'tick-window.csv'),file);
    row.windowSha256=digest(file);
    row.history=tickWindow(read(file),cfg.ticks);
    console.log(name,'tick p95/p99',row.history.all.p95,row.history.all.p99);
  }
  json(join(evidence, 'result.json'), row);
  appendFileSync(join(out, 'runs.ndjson'), JSON.stringify(row) + '\n');
  console.log(name, row.ticks);
  return row;
}

for (const scene of cfg.scenes) {
  for (let pair = 1; pair <= cfg.pairs; pair++) {
    const order = pair % 2 ? cfg.modes : cfg.modes.toReversed();
    if (!cfg.lanes) {
      for (const mode of order) await trial(scene,pair,mode);
    } else {
      const gate = new PairGate();
      const results = await Promise.allSettled(order.map((mode,lane) =>
        trial(scene,pair,mode,lane,gate).catch(error=>{gate.abort(error);throw error;})));
      for (const result of results) if (result.status === 'rejected') throw result.reason;
    }
  }
}
