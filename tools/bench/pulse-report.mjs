// node tools/bench/pulse-report.mjs .servers/pulse030 evidence/pulse-0.3.0
// The second argument is optional for a read-only audit.
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { gunzipSync, inflateSync } from 'node:zlib'

const [root,out] = process.argv.slice(2)
assert(root, 'Expected pulse directory and optional new evidence directory')
const read = (...p) => readFileSync(join(...p),'utf8').trim()
const digest = (file,algo='sha256') => createHash(algo).update(readFileSync(file)).digest('hex')
const select = (row,keys) => Object.fromEntries(keys.map(k=>[k,row[k]]))
const cfg = select(JSON.parse(read(root,'config.json')),[
  'mode','order','version','changes','warmup','samples','rounds','heap','cpu','mc','pos','villages',
  'villagers','burstSha256','java','serverSha1','modSha256','loaderSha256','worldSha256'
])
const groups = ['vanilla','fabric','fpu']
assert.equal(cfg.mode,'external clock')
assert.deepEqual(cfg.order.toSorted(),groups.toSorted())
assert.equal(cfg.mc,'1.20.1')
assert.equal(cfg.pos,'1 100 1')
assert.deepEqual(cfg.villages,[0,192,384])
assert.equal(cfg.villagers,288)
assert.equal(cfg.serverSha1,'84194a2f286ef7c14ed7ce0090dba59902951553')
assert.match(cfg.version,/^[\w.+-]+$/)
assert.match(cfg.heap,/^\d+[GM]$/i)
assert.match(cfg.java,/^(?:java|openjdk) 17\b/)
cfg.java = cfg.java.split(/\r?\n/).filter(line=>/^[\w .+(),-]+$/.test(line)).join('\n')
assert(cfg.java)
for (const n of [cfg.rounds,cfg.changes,cfg.samples,cfg.cpu]) assert(Number.isSafeInteger(n) && n>0)
assert(Number.isSafeInteger(cfg.warmup) && cfg.warmup>=0)
assert.equal(cfg.changes%2,0)
const runs = read(root,'runs.ndjson').split(/\r?\n/).map(line=>JSON.parse(line))
assert.equal(runs.length,3*cfg.rounds,'Incomplete pulse run set')
assert.equal(readdirSync(root).filter(n=>/^\d+-(vanilla|fabric|fpu)$/.test(n)).length,runs.length)
const seed = join(root,'seed')
function tree(dir) {
  const hash=createHash('sha256')
  for (const name of readdirSync(dir,{recursive:true}).sort()) {
    const file=join(dir,name)
    if (statSync(file).isFile()) hash.update(name.replaceAll('\\','/')).update(digest(file))
  }
  return hash.digest('hex')
}
assert.equal(tree(seed),cfg.worldSha256,'Starting snapshot changed')
const functions=join(seed,'datapacks/fpu_bench/data/fpu_pulse/functions')
const prepare=read(functions,'prepare.mcfunction')
const ready=read(functions,'ready.mcfunction')
cfg.settling={
  initialTicks:Number(prepare.match(/schedule function fpu_pulse:ready (\d+)t/)[1]),
  retryTicks:Number(ready.match(/schedule function fpu_pulse:ready (\d+)t/)[1]),
  loadedChunkChecks:(ready.match(/if loaded /g)??[]).length,
  consecutiveChecks:Number(ready.match(/if score #stable pulse matches (\d+)/)?.[1]??1)
}
const burst=join(functions,'burst.mcfunction')
assert.equal(digest(burst),cfg.burstSha256)
const body=read(burst).split(/\r?\n/)
const begin=body.indexOf('say PULSE_BEGIN'), end=body.indexOf('say PULSE_END')
assert(begin>=0 && end-begin-1===cfg.changes)
assert.equal(body[begin-1],'execute store result score #t0 pulse run time query gametime')
assert.equal(body[end+1],'execute store result score #t1 pulse run time query gametime')
assert.equal(body[end+2],'execute unless score #t0 pulse = #t1 pulse run say PULSE_INVALID_TICK')
for (let i=0;i<cfg.changes;i++) assert.equal(body[begin+i+1],
  'setblock '+cfg.pos+' minecraft:'+(i%2?'stone':'stone_slab[type=top]'))

// Read only small, local Java Edition level and entity NBT records. Skip numeric
// payloads we don't use. Nested UUIDs from attributes aren't entity identities.
function nbt(buf) {
  let at=0
  const take=n=>{ assert(n>=0 && at+n<=buf.length,'Truncated NBT'); at+=n; return at-n }
  const byte=()=>buf.readUInt8(take(1)), count=()=>buf.readUInt32BE(take(4))
  function string() {
    const n=buf.readUInt16BE(take(2))
    const start=take(n)
    return buf.toString('utf8',start,at)
  }
  function value(type) {
    if (type===1) return byte()
    if (type===4) return buf.readBigInt64BE(take(8))
    if (type===8) return string()
    if (type===9) {
      const entry=byte(), n=count()
      assert(n<=buf.length)
      return Array.from({length:n},()=>value(entry))
    }
    if (type===10) {
      const result=Object.create(null)
      for (let tag=byte();tag;tag=byte()) result[string()]=value(tag)
      return result
    }
    if (type===11) {
      const start=take(count()*4)
      return buf.toString('hex',start,at)
    }
    if (type===7 || type===12) { take(count()*(type===7?1:8)); return }
    const width=({2:2,3:4,5:4,6:8})[type]
    assert(width,'Invalid NBT tag')
    take(width)
  }
  assert.equal(byte(),10)
  string()
  return value(10)
}

// The server rewrites region and level files. Compare persistent identities,
// generation seed and unmodified datapacks with the archived source digest.
function worldProof(dir) {
  const level=nbt(gunzipSync(readFileSync(join(dir,'level.dat')))).Data
  assert.equal(level.LevelName,'initial-large')
  assert.equal(level.WorldGenSettings.seed,12001384n)
  const ids=[]
  for (const name of readdirSync(join(dir,'entities')).filter(n=>n.endsWith('.mca'))) {
    const region=readFileSync(join(dir,'entities',name))
    for (let slot=0;slot<4096;slot+=4) {
      const start=region.readUIntBE(slot,3)*4096
      if (!start) continue
      const size=region.readUInt32BE(start)
      assert.equal(region[start+4],2,'Expected zlib entity chunk')
      const data=inflateSync(region.subarray(start+5,start+4+size))
      for (const entity of nbt(data).Entities) if (entity.id==='minecraft:villager') {
        assert(!entity.NoAI)
        assert.match(entity.UUID,/^[0-9a-f]{32}$/)
        ids.push(entity.UUID)
      }
    }
  }
  assert.equal(ids.length,cfg.villagers)
  assert.equal(new Set(ids).size,cfg.villagers)
  return { seed:Number(level.WorldGenSettings.seed), villagers:ids.length,
    villagerIdsSha256:createHash('sha256').update(ids.sort().join('')).digest('hex'),
    datapacksSha256:tree(join(dir,'datapacks')) }
}
const identity=worldProof(seed)

function stats(values) {
  const a=values.toSorted((x,y)=>x-y), n=a.length
  const p=q=>a[Math.ceil(n*q)-1]/1e6
  return {n,p50Ms:p(.50),p95Ms:p(.95),p99Ms:p(.99),medianMs:median(a)/1e6,totalMs:a.reduce((x,y)=>x+y,0)/1e6}
}
function median(values) {
  const a=values.toSorted((x,y)=>x-y), n=a.length
  return (a[(n-1)>>1]+a[n>>1])/2
}
const pctKeys=['p50Ms','p95Ms','p99Ms']
const expected=['READY',...Array(cfg.warmup+cfg.samples).fill(['LAUNCH','BEGIN','END','OK']).flat()]
function verifyLog(log,name,group) {
  assert(!/PULSE_INVALID|Failed to load function|Unknown function|Exception in server tick loop|shadow mismatch|Picked up .*JAVA.*OPTIONS|-Dfpu\.|stats=true|fast=false/.test(log),name)
  const markers=[...log.matchAll(/from function 'fpu_pulse:launch'|PULSE_(\w+)/g)].map(m=>m[1]??'LAUNCH')
  assert.deepEqual(markers,expected,name+' incomplete pulse sequence')
  const lines=['Starting minecraft server version 1.20.1','Starting Minecraft server on 127.0.0.1:0',
    'Preparing level "world"','Done (',"from function 'fpu_pulse:prepare'",'PULSE_READY','PULSE_OK',
    'Stopping server','ThreadedAnvilChunkStorage: All dimensions are saved']
  let pos=-1
  for (const text of lines) {
    const next=log.indexOf(text)
    assert(next>pos,name+' missing or misplaced '+text)
    pos=next
  }
  assert(log.lastIndexOf('PULSE_OK')<log.indexOf('Stopping server'))
  assert.equal(log.includes('with Fabric Loader'),group!=='vanilla',name)
  if (group!=='vanilla') {
    assert(log.includes('Loading Minecraft 1.20.1 with Fabric Loader 0.20.1'),name)
    assert(log.includes('Loading '+(group==='fpu'?5:4)+' mods:'),name)
    assert.equal(log.includes('- fastpathfindingupdates '),group==='fpu',name)
    if (group==='fpu') assert(log.split(/\r?\n/).some(line=>line.trim()==='- fastpathfindingupdates '+cfg.version),name)
  }
}

let java,libsSha256
const audits=[]
for (const [i,row] of runs.entries()) {
  const round=Math.floor(i/3)+1, run=i+1, group=cfg.order[round%2?i%3:2-i%3]
  const name=String(run).padStart(3,'0')+'-'+group, dir=join(root,name)
  const {warmupNs,samplesNs}=row
  assert.equal(warmupNs.length,cfg.warmup)
  assert.equal(samplesNs.length,cfg.samples)
  for (const ns of [...warmupNs,...samplesNs]) assert(Number.isSafeInteger(ns) && ns>0,name)
  assert.deepEqual(row,{round,group,run,warmupNs,samplesNs,...select(stats(samplesNs),pctKeys)},name+' invalid row')
  const [executable,...args]=JSON.parse(read(dir,'command.json'))
  assert.match(executable,/(?:^|[\\/])java(?:\.exe)?$/i)
  java??=executable
  assert.equal(executable,java,name+' changed Java')
  const vanilla=group==='vanilla', modded=group==='fpu'
  const classpath=args[4]==='libs/*:server.jar'?args[4]:'libs/*;server.jar'
  const launch=vanilla?['-jar','server.jar']:['-cp',classpath,'net.fabricmc.loader.impl.launch.knot.KnotServer']
  assert.deepEqual(args,['-Xms'+cfg.heap,'-Xmx'+cfg.heap,'-XX:ActiveProcessorCount='+cfg.cpu,...launch,'nogui'],name)
  const log=read(dir,'console.log')
  verifyLog(log,name,group)
  verifyLog(read(dir,'logs/latest.log'),name,group)
  assert.equal(log.includes('[FPU]'),modded,name)
  if (modded) {
    assert(log.includes('[FPU] fabric-1.20.1 mode=ACTIVE stats=false reuse=true'),name)
    assert.equal((log.match(/\[FPU\] linked .* source=1 check=1 recompute=1 fast=true/g)??[]).length,1,name)
  }
  assert(!readdirSync(join(dir,'logs')).some(n=>/^fpu-/i.test(n)),name+' diagnostic files found')
  const props=read(dir,'server.properties').split(/\r?\n/)
  for (const p of ['server-ip=127.0.0.1','server-port=0','level-seed=12001384','level-name=world',
    'enable-query=false','enable-rcon=false']) assert(props.includes(p),name+' missing '+p)
  assert.equal(digest(join(dir,'server.jar'),'sha1'),cfg.serverSha1,name)
  const mods=join(dir,'mods'), jar='fastpathfindingupdates-fabric-1.20.1-'+cfg.version+'.jar'
  assert.deepEqual(existsSync(mods)?readdirSync(mods):[],modded?[jar]:[],name)
  if (modded) assert.equal(digest(join(mods,jar)),cfg.modSha256,name)
  if (!vanilla) {
    assert.equal(digest(join(dir,'libs/fabric-loader-0.20.1.jar')),cfg.loaderSha256,name)
    const libs=tree(join(dir,'libs'))
    libsSha256??=libs
    assert.equal(libs,libsSha256,name+' changed Fabric classpath')
  }
  const world=worldProof(join(dir,'world'))
  assert.deepEqual(world,identity,name+' world differs from source')
  const markers=log.split(/\r?\n/).map(line=>line.trim()).filter(line=>
    /^(?:\[FPU\] fabric-1\.20\.1 mode=ACTIVE stats=false reuse=true|- fastpathfindingupdates [\w.+-]+)$/.test(line) ||
    /^\[\d\d:\d\d:\d\d\] \[(?:main|Server thread)\/INFO\]: (?:Loading Minecraft 1\.20\.1 with Fabric Loader 0\.20\.1|Starting minecraft server version 1\.20\.1|Starting Minecraft server on 127\.0\.0\.1:0|Stopping server)$/.test(line))
  audits.push({round,run,group,args,markers,world,serverSha1:cfg.serverSha1,libsSha256:vanilla?null:libsSha256,
    modSha256:modded?cfg.modSha256:null,consoleSha256:digest(join(dir,'console.log')),
    gameLogSha256:digest(join(dir,'logs/latest.log')),completePulses:cfg.warmup+cfg.samples,
    diagnostics:false,fastHook:modded})
}

function compare(rows) {
  const ratios={}
  for (const group of ['vanilla','fabric']) {
    const delta={}
    for (const k of [...pctKeys,'medianMs','totalMs','medianOfMediansMs']) {
      if (rows.fpu[k]===undefined) continue
      const ratio=rows.fpu[k]/rows[group][k]
      delta[k]={ratio,changePercent:100*(ratio-1)}
    }
    ratios[group]=delta
  }
  return ratios
}
const rounds=[]
for (let r=1;r<=cfg.rounds;r++) {
  const data=Object.fromEntries(runs.filter(row=>row.round===r).map(row=>[
    row.group,{run:row.run,...stats(row.samplesNs)}]))
  rounds.push({round:r,groups:data,fpuVs:compare(data)})
}
const overall=Object.fromEntries(groups.map(group=>[group,{
  ...stats(runs.filter(row=>row.group===group).flatMap(row=>row.samplesNs)),
  medianOfMediansMs:median(rounds.map(r=>r.groups[group].medianMs))
}]))
const report={
  method:'External elapsed time from receipt of PULSE_BEGIN to PULSE_END per fixed batch. All measured samples are included. Warmups are retained separately and excluded from comparisons. p50/p95/p99 use nearest rank. Median averages the middle pair for even counts. Overall percentiles pool measured samples. Median of medians weights each round equally. Ratios are FPU divided by baseline. Negative changePercent means less elapsed time. The totalMs ratios use summed measured times.',
  verification:'The seed tree is hashed before comparison. Saved worlds are checked by generation seed, datapacks and the original set of villager UUIDs. Server saves change region files. Markers verify pulse counts and order, not independent nanosecond timing.',
  snapshot:identity,rounds,overall:{groups:overall,fpuVs:compare(overall)}
}
if (out) {
  const json=o=>JSON.stringify(o,null,2)+'\n'
  const lines=rows=>rows.map(row=>JSON.stringify(row)).join('\n')+'\n'
  const files={'config.json':json(cfg),'runs.ndjson':lines(runs),'audit.ndjson':lines(audits),'comparison.json':json(report)}
  for (const data of Object.values(files)) assert(!/eula|[a-z]:[\\/]|\\\\|\/(?:home|Users)\//i.test(data),'Unexpected private data')
  if (existsSync(out)) assert.equal(readdirSync(out).length,0,'Use a new evidence directory')
  mkdirSync(out,{recursive:true})
  for (const [name,data] of Object.entries(files)) writeFileSync(join(out,name),data,{flag:'wx'})
}
console.log(JSON.stringify(report.overall,null,2))
