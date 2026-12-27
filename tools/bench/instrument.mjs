// Paired, sequential 26.4.1 diagnostics. Reuse a verified sprint world byte for byte.
import { strict as assert } from 'node:assert';
import { execFileSync, spawn } from 'node:child_process';
import * as fs from 'node:fs';
import { basename, delimiter, dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { pipeline } from 'node:stream/promises';
import { parseArgs } from 'node:util';
import { createGzip, gzipSync } from 'node:zlib';
import { properties } from './scenes.mjs';
import {setTimeout as delay} from 'node:timers/promises';
import {gunzipSync} from 'node:zlib';
import { commands, failures, finish, levelTime, readTrial, selected, sha, validateConfig, verifyConsole, verifyWorld, worldHash } from './instrument-report.mjs';

const {values:flags} = parseArgs({options:{
  ...Object.fromEntries(['java','server','mod','reuse','out','scenes','pairs','warmup','ticks'].map(k=>[k,{type:'string'}])),
  plan:{type:'boolean'},shadow:{type:'boolean'},resume:{type:'boolean'}
}});
assert(flags.mod && flags.reuse && (flags.out || flags.plan),
  'node tools/bench/instrument.mjs --mod <jar> --reuse <sprint batches> --out <new folder> [--java <java25>] [--shadow] [--plan] [--resume]');
const read = file => fs.readFileSync(file,'utf8');
const digest = file => sha(fs.readFileSync(file));
const serialize = obj => JSON.stringify(obj,null,2)+'\n';
const template = fs.realpathSync(flags.server ?? '.servers/fabric-26.4.1');
const mod = fs.realpathSync(flags.mod);
const config = path => JSON.parse(read(join(path,'config.json')));
const batches = flags.reuse.split(',').map(path => {
  const dir=fs.realpathSync(path);
  return {dir,source:config(dir)};
});
const source = batches[0].source;
const cfg = {
  version:'26.4.1', seed:'12001384', purpose:flags.shadow?'shadow':'instrumented', modes:flags.shadow?['shadow']:['off','active'],
  pairs:Number(flags.pairs ?? 1), warmup:Number(flags.warmup ?? 1200), ticks:Number(flags.ticks ?? 6000),
  scenes:flags.scenes?.split(',') ?? selected, worlds:{}, args:{}, sources:{},
  heap:source.heap, processors:source.processors, java:source.java,
  mod:basename(mod), release:basename(mod).slice('fastpathfindingupdates-fabric-26.4.1-'.length,-4),
  fpuSha256:digest(mod), serverSha256:digest(join(template,'server.jar')), libraries:{}
};
assert(cfg.ticks<=1e6 && cfg.warmup<=1e6 && cfg.pairs<=1000);
assert.match(read(join(template,'eula.txt')),/^eula=true\s*$/mi);
for (const key of ['JAVA_TOOL_OPTIONS','_JAVA_OPTIONS','JDK_JAVA_OPTIONS'])
  assert.doesNotMatch(process.env[key]??'',/-Dfpu\.|-javaagent:|-agent(path|lib):|StartFlightRecording/,key);
for (const lib of fs.readdirSync(join(template,'libs')).filter(f=>f.endsWith('.jar')).sort())
  cfg.libraries[lib]=digest(join(template,'libs',lib));
const jvm = ['-Xms'+cfg.heap,'-Xmx'+cfg.heap,'-XX:ActiveProcessorCount='+cfg.processors];
const launch = ['-cp','libs/*'+delimiter+'server.jar','net.fabricmc.loader.impl.launch.knot.KnotServer','nogui'];
for (const mode of cfg.modes) cfg.args[mode] = [
  ...jvm,...(mode==='active' ? [] : ['-Dfpu.mode='+mode]),
  '-Dfpu.stats=true','-Dfpu.sampleRate=1','-Dfpu.trace=false','-Dfpu.species=false',...launch
];
validateConfig(cfg);

function manifest(dir) {
  const files=[];
  function visit(path) {
    const full=join(dir,path), stat=fs.lstatSync(full);
    assert(!stat.isSymbolicLink(),'Symlink in world');
    if (stat.isDirectory()) {
      for (const item of fs.readdirSync(full).sort()) visit(path ? path+'/'+item : item);
    } else {
      assert(stat.isFile());
      files.push([path,digest(full)]);
    }
  }
  visit('');
  return files;
}

const snapshots = {}, proofs = {}, initial = {};
for (const scene of cfg.scenes) {
  const batch = batches.find(b=>b.source.scenes?.includes(scene) && b.source.worlds?.[scene]);
  assert(batch,'Missing sprint snapshot for '+scene);
  const {dir,source} = batch;
  assert.equal(source.rigChecks,'extended','Require extended AI and room checks');
  assert(!source.profile && source.modes.includes('active'),'Require a production sprint batch');
  assert.deepEqual(source.args.active,[...jvm,...launch],'Different or instrumented source JVM arguments');
  for (const key of ['version','seed','serverSha256','java','libraries'])
    assert.deepEqual(source[key],cfg[key],scene+' source mismatch '+key);
  assert(/^[0-9a-f]{64}$/.test(source.fpuSha256));
  cfg.sources[scene]={configSha256:digest(join(dir,'config.json')),mod:source.mod,fpuSha256:source.fpuSha256};
  if (source.fpuSha256!==cfg.fpuSha256) console.warn(scene,'reuses a world from a different FPU build',source.fpuSha256);
  cfg.worlds[scene]=source.worlds[scene];
  const world = snapshots[scene] = join(dir,'initial-'+scene);
  const folder = join(world,'datapacks/fpu_bench/data/fpu_bench/function');
  const proof = proofs[scene] = {
    files:manifest(world),level:fs.readFileSync(join(world,'level.dat')).toString('base64'),
    functions:Object.fromEntries(fs.readdirSync(folder).filter(s=>s.endsWith('.mcfunction'))
      .map(s=>[basename(s,'.mcfunction'),read(join(folder,s))]))
  };
  initial[scene]=verifyWorld(scene,proof,cfg.worlds[scene]);
  console.log('Verified',scene,'world',cfg.worlds[scene],'Data.Time',initial[scene]);
}
if (flags.plan) {
  console.log(serialize(cfg));
  process.exit(0);
}

const java = fs.realpathSync(flags.java ?? join(process.env.JAVA25_HOME ?? '', 'bin',process.platform==='win32'?'java.exe':'java'));
assert.equal(execFileSync(java,['--version'],{encoding:'utf8',windowsHide:true}).trim(),cfg.java);
const out=resolve(flags.out), evidence=join(out,'evidence');
const previous=[];
if(flags.resume) {
  assert.equal(fs.realpathSync(out),out);
  assert.equal(fs.realpathSync(evidence),evidence);
  assert.deepEqual(config(evidence),cfg,'Changed run configuration');
  assert(!fs.existsSync(join(evidence,'summary.json')),'The batch is already complete');
  for (const scene of cfg.scenes) {
    const saved=JSON.parse(gunzipSync(fs.readFileSync(join(evidence,scene+'-world.json.gz'))));
    assert.deepEqual(saved,proofs[scene]);
  }
  const log=join(evidence,'runs.ndjson');
  if(fs.existsSync(log))previous.push(...read(log).trim().split(/\r?\n/).map(s=>JSON.parse(s)));
  assert(previous.length<=cfg.scenes.length*cfg.pairs*cfg.modes.length);
} else {
  fs.mkdirSync(dirname(out),{recursive:true});
  fs.mkdirSync(out);
  fs.mkdirSync(evidence);
  fs.writeFileSync(join(evidence,'config.json'),serialize(cfg));
  for (const scene of cfg.scenes)
    fs.writeFileSync(join(evidence,scene+'-world.json.gz'),gzipSync(serialize(proofs[scene])));
}
for (const mode of cfg.modes) {
  const dir=join(out,'runtime-'+mode);
  if(!flags.resume) {
    fs.mkdirSync(dir);
    for (const sub of ['libs','mods']) fs.mkdirSync(join(dir,sub));
    for(const file of Object.keys(cfg.libraries))fs.copyFileSync(join(template,'libs',file),join(dir,'libs',file));
    for (const file of ['server.jar','eula.txt']) fs.copyFileSync(join(template,file),join(dir,file));
    fs.copyFileSync(mod,join(dir,'mods',cfg.mod));
  }
  assert.equal(fs.realpathSync(dir),dir);
  assert.equal(digest(join(dir,'server.jar')),cfg.serverSha256);
  assert.equal(digest(join(dir,'eula.txt')),digest(join(template,'eula.txt')));
  assert.deepEqual(fs.readdirSync(join(dir,'libs')).filter(f=>f.endsWith('.jar')).sort(),Object.keys(cfg.libraries).sort());
  for (const [name,hash] of Object.entries(cfg.libraries)) {
    const file=join(dir,'libs',name);
    assert.equal(digest(file),hash);
  }
}

// Readers on Windows can briefly block a rename after the server exits.
// Never start another JVM while the completed run's files are unaccounted for.
async function collectFile(from,to) {
  for(let attempt=0;;attempt++) {
    assert(!fs.existsSync(to),'Duplicate diagnostics file');
    try {fs.renameSync(from,to);return;}
    catch(error) {
      if(attempt>=60 || !['EBUSY','EPERM','EACCES'].includes(error.code))throw error;
      await delay(1000);
    }
  }
}

function run(dir,log,row) {
  const batches=commands(cfg);
  const replies=[/Done \([\d.,]+s\)!/,/FPU_READY \d+$/, /Sprint completed with /,
    /FPU_START$/, /Sprint completed with /, /FPU_FINISH$/];
  const timeouts=[120000,120000+cfg.warmup*250,120000,120000+cfg.ticks*250,120000,60000];
  return new Promise((resolve,reject)=>{
    const child=spawn(java,row.args,{cwd:dir,windowsHide:true});
    let stage=0, failure, kill, timer;
    const times=[];
    function abort(message) {
      failure ??= message;
      if (kill) return;
      if (stage<replies.length && child.stdin.writable) child.stdin.write('stop\n');
      kill=setTimeout(()=>child.kill(),60000);
    }
    function timeout(ms) {
      clearTimeout(timer);
      timer=setTimeout(()=>abort('Timeout at step '+stage),ms);
    }
    const interrupt=()=>abort('Interrupted');
    process.once('SIGINT',interrupt);
    process.once('SIGTERM',interrupt);
    child.on('error',e=>abort(e.message));
    child.stdin.on('error',e=>abort(e.message));
    timeout(720000);
    for (const input of [child.stdout,child.stderr]) createInterface({input}).on('line',line=>{
      fs.appendFileSync(log,line+'\n');
      if (failure) return;
      if (failures.test(line)) return abort(line);
      const time=/The game time is (\d+) tick\(s\)$/.exec(line.trimEnd());
      if (time) {
        const n=times.push(+time[1]);
        if ((n===2 || n===5) && times.at(-1)!==times.at(-2)) return abort('Sprint command straddled two game ticks');
      }
      if (!replies[stage]?.test(line.trimEnd())) return;
      // Submit each command sandwich in one write. Its game times MUST agree
      // around the sprint command. The offline verifier enforces that too.
      const group=batches[stage];
      row.commands.push(group);
      child.stdin.write(group.join('\n')+'\n');
      timeout(timeouts[stage++]);
    });
    child.on('close',code=>{
      clearTimeout(timer);
      clearTimeout(kill);
      process.off('SIGINT',interrupt);
      process.off('SIGTERM',interrupt);
      if (failure || code!==0 || stage!==replies.length)
        reject(Error('Trial failed at step '+stage+' ('+(failure??code)+'). See '+log));
      else resolve();
    });
  });
}

const rows=[];
for (const scene of cfg.scenes) for (let pair=1;pair<=cfg.pairs;pair++) {
  for (const mode of pair%2 ? cfg.modes : cfg.modes.toReversed()) {
    const name=[scene,pair,mode].join('-');
    const dir=join(out,'runtime-'+mode), world=join(dir,name), logs=join(dir,'logs');
    const raw=join(out,name), archive=join(evidence,name);
    if(rows.length<previous.length) {
      const saved=previous[rows.length];
      assert.deepEqual([saved.scene,saved.pair,saved.mode],[scene,pair,mode]);
      assert.deepEqual(saved,{...saved,...await readTrial(evidence,cfg,saved,initial[scene])});
      rows.push(saved);
      console.log('Verified existing',name);
      continue;
    }
    assert.deepEqual(fs.readdirSync(join(dir,'mods')),[cfg.mod]);
    const fpuSha256=digest(join(dir,'mods',cfg.mod));
    assert.equal(fpuSha256,cfg.fpuSha256);
    const row={scene,pair,mode,worldSha256:cfg.worlds[scene],fpuSha256,args:cfg.args[mode],commands:[]};
    if(flags.resume && fs.existsSync(raw)) {
      // The JVM must already have stopped. Never infer timing from an incomplete file.
      for(const path of [raw,archive,logs,world])assert.equal(fs.realpathSync(path),path);
      assert.deepEqual(fs.readdirSync(archive),[],'Partial archive requires separate inspection');
      const text=read(join(raw,'console.log'));
      assert(text.includes('Saving worlds') && text.includes('Stopping server'));
      const savedProperties=read(join(dir,'server.properties')).split(/\r?\n/);
      for(const key of ['level-name='+name,'server-ip=127.0.0.1','server-port=0','enable-rcon=false','online-mode=true'])
        assert(savedProperties.includes(key),'Wrong saved server property '+key);
      const final=levelTime(fs.readFileSync(join(world,'level.dat')));
      verifyConsole(text,cfg,scene,mode,initial[scene],final);
      row.commands=commands(cfg);
      row.recovery={stage:'after-stop',commands:'fixed script verified against console markers'};
      console.log('Collecting previously stopped trial',name);
    } else {
      fs.mkdirSync(raw);
      fs.mkdirSync(archive);
      assert(!fs.existsSync(world));
      fs.cpSync(snapshots[scene],world,{recursive:true,filter:p=>{assert(!fs.lstatSync(p).isSymbolicLink());return true;}});
      assert.equal(worldHash(manifest(world)),cfg.worlds[scene]);
      assert(!fs.existsSync(logs) || !fs.readdirSync(logs).some(s=>s.startsWith('fpu-')),'Stale diagnostic files');
      fs.writeFileSync(join(dir,'server.properties'),properties(name,cfg.seed));
      console.log(new Date().toISOString(),name);
      await run(dir,join(raw,'console.log'),row);
    }
    for (const file of fs.readdirSync(logs).filter(s=>s.startsWith('fpu-'))) {
      assert(file==='fpu-ticks.csv' || (mode!=='off' && file==='fpu-queries.csv'),'Unexpected '+file);
      await collectFile(join(logs,file),join(raw,file));
    }
    fs.copyFileSync(join(world,'level.dat'),join(archive,'level.dat.gz'));
    for (const file of fs.readdirSync(raw)) await pipeline(
      fs.createReadStream(join(raw,file)),createGzip({level:1}),fs.createWriteStream(join(archive,file+'.gz')));
    Object.assign(row,await readTrial(evidence,cfg,row,initial[scene]));
    fs.appendFileSync(join(evidence,'runs.ndjson'),JSON.stringify(row)+'\n');
    rows.push(row);
    console.log(name,row.count,'ticks, mean',row.mspt.mean,'ms, P99',row.mspt.p99,'ms, queries',row.queries?.count??'n/a');
  }
}
finish(evidence,cfg,rows);
console.log('Evidence',evidence);
