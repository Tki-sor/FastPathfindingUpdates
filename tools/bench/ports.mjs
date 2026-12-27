// Node 22+. Dedicated-server port checks from the repository root.
// node tools/bench/ports.mjs --out .servers/ports05 --targets forge-1.20.1,fabric-1.21.1
// node tools/bench/ports.mjs --report evidence/ports-0.5.0 .servers/ports05 [other batches...]
// --plan creates only snapshots/config. 1.20.1 has no native tick sprint.
// Its single-tick pulse is a separate workload and has no whole-server MSPT.
import { windowPack } from './window-pack.mjs';
import { windowReport } from './window-report.mjs';
import { tickWindow, stride } from './history.mjs';
import { PairGate, overlapMs } from './paired.mjs';
import { threadMetrics } from './thread-metrics.mjs';
import { hotMarkers } from './markers.mjs';
import { strict as assert } from 'node:assert';
import { spawn, execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import * as fs from 'node:fs';
import { delimiter, dirname, join, relative, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { parseArgs } from 'node:util';
import { writePack, properties, scenes } from './scenes.mjs';

const { values: flags, positionals } = parseArgs({ allowPositionals:true, options:{
  ...Object.fromEntries(['targets','out','warmup','ticks','pulse-warmup','samples','changes',
    'heap','processors','pairs','order','version','snapshots','report','profile','study','reference','artifacts','scene'].map(k=>[k,{type:'string'}])),
  'window-report':{type:'string'},plan:{type:'boolean'}, simultaneous:{type:'boolean'}
}});
import {versions,rigChecks,cycleChecks,verifyPortMarkers} from './port-rig.mjs';
const targets = Object.keys(versions).flatMap(mc=>[(mc==='1.20.1'?'forge':'neoforge')+'-'+mc,'fabric-'+mc]);
const read = path => fs.readFileSync(path,'utf8');
const digest = path => createHash('sha256').update(fs.readFileSync(path)).digest('hex');
const save = (path,data) => fs.writeFileSync(path,JSON.stringify(data,null,2)+'\n');
const release = flags.version ?? read('build.gradle').match(/^version\s*=\s*['"]([^'"]+)['"]/m)?.[1];
assert(/^[\w.+-]+$/.test(release) && release !== undefined);
const jarName = target => 'fastpathfindingupdates-'+target+'-'+release+'.jar';
assert(!flags.artifacts || flags.profile,'Only diagnostics may use a separate artifact directory');
const modPath = target => join(flags.artifacts ?? 'build/libs',jarName(target));
const installed = group => group!=='loader' && group!=='vanilla';
function vanillaSource(mc) {
  const path=join('.servers','fabric-'+mc,'server.jar');
  const official=JSON.parse(read(join('.cache/mc',mc+'.json')));
  assert.equal(official.id,mc);
  const sha1=createHash('sha1').update(fs.readFileSync(path)).digest('hex');
  assert.equal(sha1,official.downloads.server.sha1,'Unexpected official server');
  return {path,sha1,sha256:digest(path)};
}
const env = {...process.env};
for (const key of Object.keys(env)) {
  if (/^(?:_JAVA_OPTIONS|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|CLASSPATH)$/i.test(key)) delete env[key];
}
const javaPath = version => {
  const major = versions[version][0], home = process.env['JAVA'+major+'_HOME'];
  assert(home, 'Set JAVA'+major+'_HOME');
  return fs.realpathSync(join(home,'bin',process.platform==='win32'?'java.exe':'java'));
};
const number = (key,fallback,max=1e6) => {
  const n=Number(flags[key] ?? fallback);
  assert(Number.isInteger(n) && n>0 && n<=max,'Invalid --'+key);
  return n;
};
function newFolder(path) {
  fs.mkdirSync(dirname(path),{recursive:true});
  fs.mkdirSync(path);
}
function copy(from,to,skip=[]) {
  fs.cpSync(from,to,{recursive:true,filter:file=>{
    assert(!fs.lstatSync(file).isSymbolicLink(),'Unexpected symlink '+file);
    return !skip.includes(relative(from,file));
  }});
}
function tree(dir) {
  const sum = createHash('sha256');
  function visit(path) {
    const file=join(dir,path), stat=fs.lstatSync(file);
    assert(!stat.isSymbolicLink(),'Symlink in snapshot');
    if (stat.isDirectory()) for (const name of fs.readdirSync(file).sort()) visit(path?path+'/'+name:name);
    else {
      assert(stat.isFile());
      sum.update(path).update('\0').update(digest(file));
    }
  }
  visit('');
  return sum.digest('hex');
}
const seed = '12001384';
const modeOf = mc => mc==='1.20.1'?'pulse':'sprint';
const gameDir = (base,target) => join(base,target+'-vanilla','test-world');
const datapack = (world,mc) => join(world,'datapacks/fpu_bench/data/fpu_bench',mc==='1.20.1'?'functions':'function');
function prepareWorld(world, cfg) {
  const source=cfg.mode==='window'?join(flags.snapshots,'runtime','initial-'+cfg.scene)
    :gameDir(flags.snapshots ?? '.servers/smoke-b',cfg.target);
  if (cfg.mode==='window') {
    const original=JSON.parse(read(join(flags.snapshots,'config.json')));
    assert.equal(original.version,cfg.mc);
    assert.equal(original.seed,seed);
    assert.equal(original.fpuSha256,undefined);
    assert.deepEqual(original.modes,['without']);
  }
  const sourceBuild = read(join(datapack(source,cfg.mc),'build.mcfunction'));
  assert.equal(sourceBuild.match(/^summon minecraft:villager /gm)?.length,cfg.scene==='array'?288:96,'Unexpected village population');
  copy(source,world,['session.lock','level.dat_old','datapacks']);
  assert(fs.existsSync(join(world,'level.dat')));
  if (cfg.loader==='forge') {
    fs.mkdirSync(join(world,'serverconfig'),{recursive:true});
    fs.writeFileSync(join(world,'serverconfig/forge-server.toml'),'[server]\nadvertiseDedicatedServerToLan = false\n');
  }
  writePack(world,{version:cfg.mc,scene:cfg.scene??'split',warmup:cfg.warmup,ticks:cfg.ticks});
  const directory=datapack(world,cfg.mc);
  if (cfg.mode==='window') return windowPack(directory,cfg);
  const fn = (name,lines)=>fs.writeFileSync(join(directory,name+'.mcfunction'),lines.join('\n')+'\n');
  const {centers,villagers}=scenes.split;
  const loaded=centers.flatMap(x=>[-24,-8,8,24].flatMap(dx=>[-24,-8,8,24].map(z=>'if loaded '+(x+dx)+' 100 '+z))).join(' ');
  const census=centers.map((x,i)=>'execute store result score #v'+i+' fpubench run execute if entity @e[type=minecraft:villager,x='+(x-32)+',y=98,z=-32,dx=63,dy=15,dz=63]');
  const population=centers.map((_,i)=>'if score #v'+i+' fpubench matches '+villagers).join(' ');
  const check=[...census,...centers.map((_,i)=>'execute unless score #v'+i+' fpubench matches '+villagers+' run say PORT_INVALID_POPULATION_'+i)];
  const ai='execute if entity @e[type=minecraft:villager,nbt={NoAI:1b}] run say PORT_INVALID_AI';
  const reset=['wait','on','off','start','finish','ready'].map(name=>'schedule clear fpu_bench:'+name);
  // Smoke worlds are saved after the trial. Cancel pending old pulses before
  // bringing up the test rig. Neither AI nor the level clock is ever frozen.
  fn('load',reset);
  fn('trial',[...reset,...centers.map(x=>'forceload add '+(x-32)+' -32 '+(x+31)+' 31'),
    'scoreboard players set #stable fpubench 0','schedule function fpu_bench:ready 20t replace']);
  fn('ready',[...census,'scoreboard players set #pass fpubench 0',
    'execute '+loaded+' '+population+' run scoreboard players set #pass fpubench 1',
    'execute if score #pass fpubench matches 1 run scoreboard players add #stable fpubench 1',
    'execute unless score #pass fpubench matches 1 run scoreboard players set #stable fpubench 0',
    'execute if score #stable fpubench matches 3 run function fpu_bench:armed',
    'execute unless score #stable fpubench matches 3 run schedule function fpu_bench:ready 5t replace']);
  fn('armed',['fill -6 98 0 5 98 0 minecraft:air','schedule function fpu_bench:begin 10t replace']);
  fn('begin',[...check,ai,'execute unless block 1 100 1 minecraft:stone run say PORT_INVALID_FLOOR',
    ...rigChecks('split'),
    ...(cfg.mode==='sprint'?['schedule function fpu_bench:on 20t replace']:[]),'say PORT_READY']);
  const cycles=cfg.mode==='sprint'?cycleChecks(directory,'split'):{start:[],finish:[]};
  fn('start',[...check,ai,...cycles.start,'say PORT_START']);
  fn('finish',[...check,ai,...cycles.finish,'say PORT_FINISH']);
  if (cfg.mode==='pulse') {
    fn('launch',['schedule function fpu_bench:burst 1t replace']);
    fn('burst',[...check,'execute store result score #a fpubench run time query gametime','say PORT_BEGIN',
      ...Array.from({length:cfg.changes},(_,i)=>'setblock 1 100 1 minecraft:'+(i%2?'stone':'stone_slab[type=top]')),
      'say PORT_END','execute store result score #b fpubench run time query gametime',
      'execute unless score #a fpubench = #b fpubench run say PORT_INVALID_TICK',
      'execute unless block 1 100 1 minecraft:stone run say PORT_INVALID_FINAL',
      'schedule function fpu_bench:ack 1t replace']);
    fn('ack',['say PORT_ACK']);
  }
}
// Extra groups are diagnostics only. A release comparison never sets a feature switch.
const parts={
  loader:{},vanilla:{},active:{},nav:{brain:false,collisions:false},brain:{collisions:false},
  collision:{brain:false},noPending:{pending:false},noRequirements:{requirements:false},noShapes:{shapes:false},noColumns:{columns:false}
};
const groupArgs=group=>Object.keys(parts[group]).map(key=>'-Dfpu.'+key+'=false');
function launchArgs(cfg,group='loader') {
  const os=process.platform==='win32'?'win':'unix';
  const launch=group==='vanilla'?['-jar','server.jar']:cfg.loader==='fabric'?['-cp','libs/*'+delimiter+'server.jar','net.fabricmc.loader.impl.launch.knot.KnotServer']
    :['@libraries/net/'+(cfg.loader==='forge'?'minecraftforge':'neoforged')+'/'+cfg.loader+'/'+versions[cfg.mc][1]+'/'+os+'_args.txt'];
  const diagnostic=cfg.profile==='jfr' ? [
    '-XX:FlightRecorderOptions=stackdepth=96',
    '-XX:StartFlightRecording=filename=ticks.jfr,settings=profile,jdk.ExecutionSample#period=2ms,jdk.ObjectAllocationSample#throttle=500/s,jdk.ThreadCPULoad#period=100ms'
  ] : cfg.profile==='meter'?['-javaagent:thread-meter.jar']:
    cfg.profile==='window'?['-javaagent:tick-window.jar']:[];
  return ['-Xms'+cfg.heap,'-Xmx'+cfg.heap,'-XX:ActiveProcessorCount='+cfg.processors,...diagnostic,...launch,'nogui'];
}
function loaderJar(cfg) {
  const version=versions[cfg.mc][1];
  return cfg.loader==='fabric'?'libs/fabric-loader-0.20.1.jar'
    :'libraries/net/'+(cfg.loader==='forge'?'minecraftforge':'neoforged')+'/'+cfg.loader+'/'+version+'/'+cfg.loader+'-'+version+'-universal.jar';
}
function runtime(dir,cfg,group,world) {
  const template=join('.servers',cfg.target);
  fs.mkdirSync(dir);
  if (group==='vanilla') {
    const server=vanillaSource(cfg.mc);
    assert.equal(server.sha256,cfg.official.sha256);
    copy(server.path,join(dir,'server.jar'));
  }
  const inputs=group==='vanilla'?['eula.txt']:cfg.loader==='fabric'?['eula.txt','libraries','libs','server.jar','versions','.fabric']:['eula.txt','libraries'];
  for (const name of inputs) {
    const src=join(template,name);
    // Fabric unpacks these caches from server.jar on the first launch.
    if (cfg.loader==='fabric' && ['.fabric','libraries','versions'].includes(name) && !fs.existsSync(src)) continue;
    copy(src,join(dir,name));
  }
  if (cfg.loader==='neoforge' && group!=='vanilla') {
    fs.mkdirSync(join(dir,'config'));
    const config=cfg.mc.startsWith('26.4')?'neoforge-synced.toml':'neoforge-server.toml';
    fs.writeFileSync(join(dir,'config',config),'advertiseDedicatedServerToLan = false\n');
  }
  if (cfg.profile==='window') {
    copy('build/tick-window.jar',join(dir,'tick-window.jar'));
    assert.equal(digest(join(dir,'tick-window.jar')),cfg.windowSha256);
  }
  if (cfg.profile==='meter') {
    copy('build/thread-meter.jar',join(dir,'thread-meter.jar'));
    assert.equal(digest(join(dir,'thread-meter.jar')),cfg.meterSha256);
  }
  fs.mkdirSync(join(dir,'mods'));
  if (installed(group)) copy(modPath(cfg.target),join(dir,'mods',cfg.jar));
  copy(world,join(dir,'test-world'));
  assert.equal(tree(join(dir,'test-world')),cfg.worldSha256,'Different starting world');
  fs.writeFileSync(join(dir,'server.properties'),serverProperties(cfg));
  verifyInputs(dir,cfg,group);
}
function serverProperties(cfg) {
  return properties('test-world',seed)+(cfg.profile==='window'?'enable-jmx-monitoring=true\n':'');
}
function verifyInputs(dir,cfg,group) {
  assert.deepEqual(fs.readdirSync(join(dir,'mods')).filter(n=>n.endsWith('.jar')),installed(group)?[cfg.jar]:[]);
  if (installed(group)) assert.equal(digest(join(dir,'mods',cfg.jar)),cfg.fpuSha256);
  assert.equal(read(join(dir,'server.properties')),serverProperties(cfg));
  verifyRuntime(dir,cfg,group);
}
function verifyRuntime(dir,cfg,group) {
  if (group==='vanilla') {
    assert.equal(digest(join(dir,'server.jar')),cfg.official.sha256);
    return;
  }
  assert.equal(digest(join(dir,cfg.entry)),cfg.entrySha256);
  assert.equal(digest(join(dir,loaderJar(cfg))),cfg.loaderSha256);
}
const invalid=/PORT_INVALID|FPU_INVALID|Exception in server tick loop|shadow mismatch|Unknown function.*fpu_bench|Failed to load function|Interrupted the current tick sprint|Unknown or incomplete command/;
const sprintResult=/Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick/;
const percentiles=/Percentiles: P50: ([\d.]+)ms P95: ([\d.]+)ms P99: ([\d.]+)ms[.,] [Ss]ample: (\d+)/;
const queryMatch = match => ({p50:+match[1],p95:+match[2],p99:+match[3],sample:+match[4]});
const markers=/\[FPU\]|PORT_|FPU_TICKS_|The game is sprinting|Sprint completed|Percentiles:|Starting Minecraft server on|Starting [Mm]inecraft server version |Stopping server|mod loading, version|Loading Minecraft .* with Fabric Loader/;
function markerLines(log) { return log.split(/\r?\n/).filter(line=>markers.test(line)); }
async function run(base,cfg,pair,group,gate) {
  const name=cfg.target+'-'+pair+'-'+group, dir=join(base,name);
  console.log(new Date().toISOString(),name,cfg.mode);
  runtime(dir,cfg,group,join(base,'seed-'+cfg.target));
  const row={target:cfg.target,pair,group,mode:cfg.mode,worldSha256:cfg.worldSha256,
    fpuSha256:installed(group)?cfg.fpuSha256:null,commands:[]};
  if (cfg.profile) row.switches=groupArgs(group);
  if (gate) {
    row.waitMs={};
    if (cfg.mode==='pulse') row.windows=[];
  }
  const log=[],pulses=[];
  await new Promise((done,reject)=>{
    const child=spawn(javaPath(cfg.mc),[...groupArgs(group),...(group==='vanilla'?cfg.official.args:cfg.args)],{cwd:dir,env,windowsHide:true});
    let stage='boot',problem,force,began,elapsed,timeout,bound;
    function send(command) {
      row.commands.push(command);
      child.stdin.write(command+'\n');
    }
    function stop(error) {
      problem??=error;
      if (force) return;
      clearTimeout(timeout);
      if (child.stdin.writable) send('stop');
      force=setTimeout(()=>child.kill(),60_000);
    }
    function enter(next,ms=90_000) {
      clearTimeout(timeout);
      stage=next;
      timeout=setTimeout(()=>stop('Timeout during '+stage),ms);
    }
    function align(phase,start) {
      if (!gate) return start();
      const waiting=performance.now();
      enter('align-'+phase,780_000);
      gate.arrive(group,phase,()=>{
        if (force) return;
        row.waitMs[phase]=performance.now()-waiting;
        start();
      },stop);
    }
    function pulse() {
      enter('pulse',120_000+10_000*(cfg.samples+cfg.pulseWarmup));
      send('function fpu_bench:launch');
    }
    function sprint(phase) {
      enter(phase,120_000+cfg[phase]*250);
      send('tick sprint '+cfg[phase]+'t');
    }
    const interrupt=()=>stop('Interrupted');
    process.once('SIGINT',interrupt);
    process.once('SIGTERM',interrupt);
    child.on('error',e=>stop(e.message));
    child.stdin.on('error',e=>stop(e.message));
    enter('boot',720_000);
    function onLine(line) {
      const now=performance.now();
      log.push(line);
      if (force) return;
      if (invalid.test(line)) return stop(line);
      if (/Starting Minecraft server on /.test(line)) {
        if (!line.includes('Starting Minecraft server on 127.0.0.1:0')) return stop('Unexpected bind '+line);
        bound=true;
      }
      if (stage==='boot' && /Done \([\d.,]+s\)!/.test(line)) {
        if (!bound) return stop('No loopback startup marker');
        enter('loading');
        send('function fpu_bench:trial');
      } else if (stage==='loading' && line.endsWith('PORT_READY')) {
        if (cfg.mode==='window') align('warmup',()=>{
          enter('settle',180_000+cfg.warmup*450);
          send('function fpu_bench:run');
        });
        else align('warmup',cfg.mode==='sprint'?()=>sprint('warmup'):pulse);
      } else if (stage==='settle' && line.endsWith('PORT_WARM')) {
        align('ticks',()=>{
          enter('window',180_000+cfg.ticks*450);
          send('function fpu_bench:go');
        });
      } else if (stage==='window') {
        if (line.endsWith('FPU_TICKS_BEGIN')) {
          if (row.timedStart!==undefined) return stop('Repeated time window');
          row.timedStart=now;
        } else if (line.endsWith('FPU_TICKS_END')) {
          if (!row.timedStart) return stop('Missing time window start');
          row.wallMs=now-row.timedStart;
          enter('finishing');
          send('function fpu_bench:finish');
        }
      } else if (stage==='pulse') {
        if (line.endsWith('PORT_BEGIN')) {
          if (began!==undefined) return stop('Double begin');
          began=now;
        } else if (line.endsWith('PORT_END')) {
          if (began===undefined || elapsed!==undefined) return stop('Unexpected pulse end');
          elapsed=now-began;
          if (gate && pulses.length>=cfg.pulseWarmup) {
            row.timedStart??=began;
            row.windows.push([began,now]);
          }
        } else if (line.endsWith('PORT_ACK')) {
          if (!(elapsed>0)) return stop('Incomplete pulse');
          pulses.push(elapsed);
          began=elapsed=undefined;
          if (pulses.length===cfg.samples+cfg.pulseWarmup) {
            row.warmupMs=pulses.slice(0,cfg.pulseWarmup);
            row.samplesMs=pulses.slice(cfg.pulseWarmup);
            row.wallMs=row.samplesMs.reduce((a,b)=>a+b,0);
            enter('finishing');
            send('function fpu_bench:finish');
          } else if (pulses.length===cfg.pulseWarmup && gate) align('ticks',pulse);
          else send('function fpu_bench:launch');
        }
      } else if (stage==='warmup' || stage==='ticks') {
        if (line.includes('The game is sprinting')) {
          began=now;
          if (cfg.simultaneous && stage==='ticks') row.timedStart=now;
        }
        const match=sprintResult.exec(line);
        if (!match) return;
        if (began===undefined) return stop('Missing sprint start marker');
        row[stage]={ticks:cfg[stage],wallMs:now-began,gameTps:+match[1],gameMeanMspt:+match[2]};
        began=undefined;
        if (stage==='warmup') {
          enter('checking');
          send('function fpu_bench:start');
        } else {
          row.wallMs=row.ticks.wallMs;
          enter('finishing');
          send('tick query');
          send('function fpu_bench:finish');
        }
      } else if (stage==='checking' && line.endsWith('PORT_START')) align('ticks',()=>sprint('ticks'));
      else if (stage==='finishing') {
        const match=percentiles.exec(line);
        if (match) row.recentMspt=queryMatch(match);
        if (line.endsWith('PORT_FINISH')) {
          stage='complete';
          stop();
        }
      }
    }
    for (const stream of [child.stdout,child.stderr]) createInterface({input:stream}).on('line',onLine);
    child.once('close',code=>{
      clearTimeout(timeout); clearTimeout(force);
      process.off('SIGINT',interrupt); process.off('SIGTERM',interrupt);
      fs.writeFileSync(join(dir,'console.log'),log.join('\n')+'\n');
      if (problem || stage!=='complete' || code!==0) reject(Error(name+' '+stage+' '+(problem ?? code)+' in '+dir));
      else done();
    });
  });
  row.messages=markerLines(log.join('\n'));
  const file=join(dir,'console.log');
  row.consoleSha256=digest(file);
  if (cfg.profile==='window') {
    const windowFile=join(dir,'tick-window.csv');
    row.windowSha256=digest(windowFile);
    row.history=tickWindow(read(windowFile),cfg.ticks);
    console.log(name,'server tick ms',row.history.all);
  }
  if (cfg.profile==='meter') {
    row.metrics=threadMetrics(join(dir,'thread-meter.csv'),cfg);
    console.log(name,'Server CPU ms',row.metrics.cpuMs.toFixed(2),'allocated MiB',(row.metrics.bytes/1048576).toFixed(2));
  }
  checkRun(base,cfg,row);
  console.log(name,row.wallMs.toFixed(2)+' ms',row.ticks?.gameMeanMspt ?? cfg.mode,row.recentMspt ?? '');
  return row;
}

function checkRun(base,cfg,row) {
  const {pair,group}=row;
  const dir=join(base,cfg.target+'-'+pair+'-'+group);
  const file=join(dir,'console.log'),text=read(file);
  const active=installed(group);
  assert.equal(row.mode,cfg.mode);
  assert.equal(row.worldSha256,cfg.worldSha256);
  assert.equal(row.fpuSha256,active?cfg.fpuSha256:null);
  assert.equal(row.consoleSha256,digest(file));
  verifyRuntime(dir,cfg,group);
  if (cfg.aligned) {
    assert(Number.isFinite(row.timedStart) && row.timedStart>=0);
    for (const phase of ['warmup','ticks']) assert(Number.isFinite(row.waitMs[phase]) && row.waitMs[phase]>=0);
  }
  if (!cfg.profile) assert(!row.metrics && !row.switches && !fs.existsSync(join(dir,'thread-meter.jar')));
  assert.deepEqual(row.messages,markerLines(text));
  if(cfg.rigChecks==='cycles') verifyPortMarkers(cfg,row);
  assert(!invalid.test(text));
  const loader=cfg.loader==='fabric'?'Loading Minecraft '+cfg.mc+' with Fabric Loader 0.20.1'
    :(cfg.loader==='forge'?'Forge mod loading, version 47.4.10':'NeoForge mod loading, version '+versions[cfg.mc][1]);
  if (group==='vanilla') {
    assert(!text.includes('Fabric Loader') && !text.includes('Forge mod loading') && !text.includes('ModLauncher'),dir);
    assert(text.toLowerCase().includes('starting minecraft server version '+cfg.mc), dir+' no game version');
  } else assert(text.includes(loader),dir+' missing '+loader);
  for (const marker of ['Starting Minecraft server on 127.0.0.1:0','PORT_READY','PORT_FINISH','Stopping server'])
    assert(text.includes(marker),dir+' missing '+marker);
  assert.equal(text.includes('[FPU]'),active);
  if (active) {
    assert(text.includes('[FPU] '+cfg.target+' mode=ACTIVE stats=false'),dir+' no default status');
    assert(text.includes('source=1 check=1 recompute=1 fast=true'),dir+' no fast path');
    assert.equal(text.match(/\[FPU\] linked /g)?.length,1);
    const part=parts[group];
    for (const flag of ['brain','collisions'])
      assert(text.includes(flag+'='+(part[flag]!==false)),dir+' missing '+flag+' flag');
    if (hotMarkers(cfg.release).includes('shape anchors=1')) {
      for (const [flag,expected] of Object.entries({
        requirements:part.brain!==false && part.requirements!==false,
        shapes:part.collisions!==false && part.shapes!==false,
        columns:part.columns!==false,pending:part.pending!==false
      })) assert(text.includes(flag+'='+expected),dir+' missing '+flag+' flag');
    }
    const hooks=hotMarkers(cfg.release,cfg.mc.startsWith('1.'),part);
    for (const hook of hotMarkers(cfg.release,cfg.mc.startsWith('1.')))
      if (!hooks.includes(hook)) assert(!text.includes('[FPU] '+hook),dir+' unexpected '+hook);
    for (const hook of hooks) assert.equal(row.messages.filter(line=>line.includes('[FPU] '+hook)).length,1,dir+' '+hook);
    assert.equal(digest(join(dir,'mods',cfg.jar)),cfg.fpuSha256);
  }
  assert(!fs.readdirSync(join(dir,'logs')).some(file=>file.startsWith('fpu-')),dir+' unexpected metrics');
  assert.deepEqual(fs.readdirSync(join(dir,'mods')).filter(n=>n.endsWith('.jar')),active?[cfg.jar]:[]);
  assert(row.wallMs>0);
  const commands=['function fpu_bench:trial'];
  if (cfg.mode==='window') {
    commands.push('function fpu_bench:run','function fpu_bench:go');
    const windowFile=join(dir,'tick-window.csv');
    assert.equal(row.windowSha256,digest(windowFile));
    assert.deepEqual(row.history,tickWindow(read(windowFile),cfg.ticks));
    assert.equal(digest(join(dir,'tick-window.jar')),cfg.windowSha256);
    assert(text.includes(cfg.scene==='array'?'PORT_RIG 288 256':'PORT_RIG 96 12'));
    for(const m of ['PORT_WARM','FPU_TICKS_BEGIN','FPU_TICKS_END'])
      assert.equal(row.messages.filter(l=>l.endsWith(m)).length,1);
    assert.equal(row.messages.filter(l=>l.endsWith('FPU_TICKS_SAMPLE')).length,cfg.ticks/stride-1);
  } else if (cfg.mode==='pulse') {
    commands.push(...Array(cfg.samples+cfg.pulseWarmup).fill('function fpu_bench:launch'));
    for (const marker of ['PORT_BEGIN','PORT_END','PORT_ACK'])
      assert.equal(row.messages.filter(line=>line.endsWith(marker)).length,cfg.samples+cfg.pulseWarmup);
    if (cfg.aligned) {
      assert.equal(row.windows.length,cfg.samples);
      assert.equal(row.windows[0][0],row.timedStart);
      assert.deepEqual(row.windows.map(([start,stop])=>stop-start),row.samplesMs);
    }
    assert.equal(row.samplesMs.length,cfg.samples);
    assert.equal(row.warmupMs.length,cfg.pulseWarmup);
    assert([...row.samplesMs,...row.warmupMs].every(x=>x>0));
    assert.equal(row.wallMs,row.samplesMs.reduce((a,b)=>a+b,0));
  } else {
    commands.push('tick sprint '+cfg.warmup+'t','function fpu_bench:start','tick sprint '+cfg.ticks+'t','tick query');
    assert(text.includes('PORT_START'));
    assert.equal(row.messages.filter(s=>s.includes('The game is sprinting')).length,2);
    const reports=row.messages.map(s=>sprintResult.exec(s)).filter(Boolean);
    assert.equal(reports.length,2);
    for (const [i,k] of ['warmup','ticks'].entries()) {
      assert.equal(row[k].gameTps,+reports[i][1]);
      assert.equal(row[k].gameMeanMspt,+reports[i][2]);
      assert.equal(row[k].ticks,cfg[k]);
      assert(row[k].wallMs>0);
    }
    assert.equal(row.wallMs,row.ticks.wallMs);
    if (cfg.simultaneous) assert(Number.isFinite(row.timedStart) && row.timedStart>=0);
    const recent=percentiles.exec(text);
    assert(recent,dir+' missing recent tick query');
    assert.deepEqual(row.recentMspt,queryMatch(recent));
  }
  assert.deepEqual(row.commands,[...commands,'function fpu_bench:finish','stop']);
}
function configure(base,target) {
  assert(targets.includes(target),'Unknown target '+target);
  const [loader,mc]=target.split('-'), major=versions[mc][0],mode=flags.profile==='window'?'window':modeOf(mc);
  const template=join('.servers',target);
  assert(/^eula=true\s*$/mi.test(read(join(template,'eula.txt'))),'Requires EULA-approved '+target+' test template');
  const java=execFileSync(javaPath(mc),['--version'],{encoding:'utf8',env,windowsHide:true}).trim();
  assert(java.split(' ')[1].split('.')[0]===String(major),'Wrong Java version for '+target);
  const reference=flags.reference ?? 'loader';
  assert(['loader','vanilla'].includes(reference));
  const groupOrder=(flags.study ?? flags.order ?? reference+',active').split(',');
  if (flags.study!==undefined) {
    assert(flags.profile && !flags.order,'--study requires --profile and sets its own order');
    assert.equal(new Set(groupOrder).size,groupOrder.length);
    for (const name of groupOrder) assert(Object.hasOwn(parts,name),'Unknown diagnostic group '+name);
  } else assert.deepEqual(groupOrder.toSorted(),['active',reference]);
  const jar=jarName(target);
  const cfg={target,loader,mc,java,mode,jar,release,groupOrder,seed,rigChecks:'cycles',pairs:number('pairs',1,100),
    heap:flags.heap ?? '2G',processors:number('processors',3,128),
    warmup:number('warmup',1200),ticks:number('ticks',6000),
    changes:number('changes',5000,60000),pulseWarmup:number('pulse-warmup',24,500),
    samples:number('samples',40,1000),fpuSha256:flags.plan && !fs.existsSync(modPath(target))?null:digest(modPath(target))};
  if (flags.profile) {
    assert(['jfr','meter','window'].includes(flags.profile));
    if (flags.profile==='window') {
      assert.equal(mc,'1.20.1');
      assert(flags.snapshots && !flags.study && cfg.ticks%stride===0 && cfg.warmup>=100);
      cfg.scene=flags.scene??'split';
      cfg.windowSha256=digest('build/tick-window.jar');
    }
    if (flags.profile==='meter') cfg.meterSha256=digest('build/thread-meter.jar');
    assert(!flags.simultaneous || flags.profile==='window');
    cfg.profile=flags.profile;
  }
  if (flags.scene) assert.equal(flags.profile,'window');
  if (flags.simultaneous) {
    cfg.simultaneous=true;
    cfg.aligned=true;
  }
  assert(/^\d+[GM]$/i.test(cfg.heap));
  assert.equal(cfg.changes%2,0);
  cfg.reference=reference;
  cfg.args=launchArgs(cfg);
  if (groupOrder.includes('vanilla')) {
    const {sha1,sha256}=vanillaSource(mc);
    cfg.official={sha1,sha256,args:launchArgs(cfg,'vanilla')};
  }
  cfg.entry=cfg.loader==='fabric'?'server.jar':cfg.args.at(-2).substring(1);
  cfg.entrySha256=digest(join(template,cfg.entry));
  cfg.loaderSha256=digest(join(template,loaderJar(cfg)));
  const seedDir=join(base,'seed-'+target);
  prepareWorld(seedDir,cfg);
  cfg.worldSha256=tree(seedDir);
  return cfg;
}
function comparison(cfg,pair,rows) {
  const reference=cfg.reference ?? 'loader';
  const loader=rows.find(row=>row.group===reference),active=rows.find(row=>row.group==='active');
  const values=row=>row.mode==='sprint'?{wallMs:row.wallMs,gameMeanMspt:row.ticks.gameMeanMspt,recentMspt:row.recentMspt}
    :{wallMs:row.wallMs,p50Ms:row.samplesMs.toSorted((a,b)=>a-b)[Math.ceil(cfg.samples/2)-1]};
  const window=cfg.simultaneous ? {
    startDeltaMs:active.timedStart-loader.timedStart,
    overlapMs:overlapMs(loader.windows ?? [[loader.timedStart,loader.timedStart+loader.wallMs]],
      active.windows ?? [[active.timedStart,active.timedStart+active.wallMs]])
  } : undefined;
  return {target:cfg.target,pair,mode:cfg.mode,order:rows.map(r=>r.group),window,reference,[reference]:values(loader),active:values(active),
    wallTimeChangePercent:(active.wallMs/loader.wallMs-1)*100};
}
function verifyConfiguration(base,cfg) {
  assert(targets.includes(cfg.target));
  assert.equal(cfg.target,cfg.loader+'-'+cfg.mc);
  assert.equal(cfg.release,release);
  assert.equal(cfg.jar,jarName(cfg.target));
  assert.equal(cfg.fpuSha256,digest(modPath(cfg.target)));
  assert.equal(cfg.worldSha256,tree(join(base,'seed-'+cfg.target)));
  assert.deepEqual(cfg.args,launchArgs(cfg));
  const reference=cfg.reference ?? 'loader';
  assert(['loader','vanilla'].includes(reference));
  assert.deepEqual(cfg.groupOrder.toSorted(),['active',reference]);
  if (reference==='vanilla') {
    const {sha1,sha256}=vanillaSource(cfg.mc);
    assert.deepEqual(cfg.official,{sha1,sha256,args:launchArgs(cfg,'vanilla')});
  }
}
function report() {
  assert(positionals.length>0 && !flags.out && !flags.plan);
  const configs=[],rows=[],comparisons=[],seen=new Set();
  for (const batch of positionals) {
    const base=fs.realpathSync(batch);
    const plan=JSON.parse(read(join(base,'config.json')));
    assert.equal(plan.plan,false);
    const data=read(join(base,'runs.ndjson')).trim().split(/\r?\n/).map(s=>JSON.parse(s));
    let cursor=0;
    for (const cfg of plan.configs) {
      // A batch may have stopped before the next target booted. Do not
      // discard a partial pair or permit holes in the validated sequence.
      if (cursor === data.length) {
        console.warn('No completed trial for '+cfg.target+' in '+batch+'; seeking a separate batch');
        continue;
      }
      assert(targets.includes(cfg.target) && !seen.has(cfg.target),'Duplicate or invalid target '+cfg.target);
      seen.add(cfg.target);
      assert(!cfg.profile,'Do not mix profiled JVMs into performance results');
      assert.equal(cfg.mode,modeOf(cfg.mc));
      verifyConfiguration(base,cfg);
      configs.push(cfg);
      for (let pair=1;pair<=cfg.pairs;pair++) {
        const pairRows=[];
        for (const group of pair%2?cfg.groupOrder:cfg.groupOrder.toReversed()) {
          const row=data[cursor++];
          assert(row && row.target===cfg.target && row.group===group && row.pair===pair,'Unexpected or incomplete batch '+batch);
          checkRun(base,cfg,row);
          rows.push(row);pairRows.push(row);
        }
        comparisons.push(comparison(cfg,pair,pairRows));
      }
    }
    assert.equal(cursor,data.length);
  }
  for (const batch of positionals) {
    for (const cfg of JSON.parse(read(join(batch,'config.json'))).configs)
      assert(seen.has(cfg.target), 'Missing paired results for '+cfg.target);
  }
  const dest=resolve(flags.report);
  newFolder(dest);
  save(join(dest,'config.json'),{configs});
  fs.writeFileSync(join(dest,'runs.ndjson'),rows.map(r=>JSON.stringify(r)+'\n').join(''));
  save(join(dest,'comparison.json'),{
    method:'New JVM per trial. Each reference is the empty loader or the unmodified Minecraft server. Wall change is (active/reference - 1) * 100. Aligned pairs synchronize console commands before warmup and measurement without freezing either world. Sprint covers a fixed number of live ticks. Recent percentiles are limited to the native sample. Pulse sums external clock intervals for the measured block batches only.',
    comparisons
  });
  for (const row of comparisons) console.log(row.target,row.mode,row.pair,row[row.reference].wallMs.toFixed(2),row.active.wallMs.toFixed(2),row.wallTimeChangePercent.toFixed(2)+'%');
}
if (flags['window-report']) {
  assert(!flags.report && !flags.out && !flags.plan && !flags.artifacts);
  windowReport(positionals,resolve(flags['window-report']),{verifyConfiguration,checkRun});
} else if (flags.report) report();
else {
  assert(flags.out && !positionals.length,'Expected --out <fresh folder> or --report <new evidence folder> <batches...>');
  const base=resolve(flags.out);
  const selected=flags.targets?flags.targets.split(','):targets;
  assert.equal(new Set(selected).size,selected.length);
  newFolder(base);
  const configs=selected.map(target=>configure(base,target));
  save(join(base,'config.json'),{plan:!!flags.plan,configs});
  for (const cfg of configs) {
    console.log(cfg.target,cfg.mode,'snapshot',cfg.worldSha256);
    if (flags.plan) continue;
    for (let pair=1;pair<=cfg.pairs;pair++) {
      const groups=pair%2?cfg.groupOrder:cfg.groupOrder.toReversed();
      const rows=[];
      if (cfg.simultaneous) {
        const gate=new PairGate();
        const done=await Promise.allSettled(groups.map(group=>
          run(base,cfg,pair,group,gate).catch(error=>{gate.abort(error);throw error;})));
        for (const entry of done) {
          if (entry.status==='rejected') throw entry.reason;
          rows.push(entry.value);
        }
      } else {
        for (const group of groups) {
          const row=await run(base,cfg,pair,group);
          if (cfg.profile) fs.appendFileSync(join(base,'diagnostics.ndjson'),JSON.stringify(row)+'\n');
          rows.push(row);
        }
      }
      fs.appendFileSync(join(base,'runs.ndjson'),rows.map(row=>JSON.stringify(row)+'\n').join(''));
    }
  }
}
