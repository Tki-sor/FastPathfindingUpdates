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
import { commands, failures, finish, readTrial, selected, sha, validateConfig, verifyWorld, worldHash } from './instrument-report.mjs';

const {values:flags} = parseArgs({options:{
  ...Object.fromEntries(['java','server','mod','reuse','out','scenes','pairs','warmup','ticks'].map(k=>[k,{type:'string'}])),
  plan:{type:'boolean'}
}});
assert(flags.mod && flags.reuse && (flags.out || flags.plan),
  'node tools/bench/instrument.mjs --mod <jar> --reuse <sprint batches> --out <new folder> [--java <java25>] [--plan]');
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
  version:'26.4.1', seed:'12001384', purpose:'instrumented', modes:['off','active'],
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
  ...jvm,...(mode==='off' ? ['-Dfpu.mode=off'] : []),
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
fs.mkdirSync(dirname(out),{recursive:true});
fs.mkdirSync(out);
fs.mkdirSync(evidence);
fs.writeFileSync(join(evidence,'config.json'),serialize(cfg));
for (const scene of cfg.scenes)
  fs.writeFileSync(join(evidence,scene+'-world.json.gz'),gzipSync(serialize(proofs[scene])));
for (const mode of cfg.modes) {
  const dir=join(out,'runtime-'+mode);
  fs.mkdirSync(dir);
  for (const sub of ['libs','mods']) fs.mkdirSync(join(dir,sub));
  for (const file of ['server.jar','eula.txt']) fs.copyFileSync(join(template,file),join(dir,file));
  assert.equal(digest(join(dir,'server.jar')),cfg.serverSha256);
  for (const [name,hash] of Object.entries(cfg.libraries)) {
    const file=join(dir,'libs',name);
    fs.copyFileSync(join(template,'libs',name),file);
    assert.equal(digest(file),hash);
  }
  fs.copyFileSync(mod,join(dir,'mods',cfg.mod));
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
    fs.mkdirSync(raw);
    fs.mkdirSync(archive);
    assert(!fs.existsSync(world));
    fs.cpSync(snapshots[scene],world,{recursive:true,filter:p=>{assert(!fs.lstatSync(p).isSymbolicLink());return true;}});
    const worldSha256=worldHash(manifest(world));
    assert.equal(worldSha256,cfg.worlds[scene]);
    assert.deepEqual(fs.readdirSync(join(dir,'mods')),[cfg.mod]);
    const fpuSha256=digest(join(dir,'mods',cfg.mod));
    assert.equal(fpuSha256,cfg.fpuSha256);
    assert(!fs.existsSync(logs) || !fs.readdirSync(logs).some(s=>s.startsWith('fpu-')),'Stale diagnostic files');
    fs.writeFileSync(join(dir,'server.properties'),properties(name,cfg.seed));
    const row={scene,pair,mode,worldSha256,fpuSha256,args:cfg.args[mode],commands:[]};
    console.log(new Date().toISOString(),name);
    await run(dir,join(raw,'console.log'),row);
    for (const file of fs.readdirSync(logs).filter(s=>s.startsWith('fpu-'))) {
      assert(file==='fpu-ticks.csv' || (mode==='active' && file==='fpu-queries.csv'),'Unexpected '+file);
      fs.renameSync(join(logs,file),join(raw,file));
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
