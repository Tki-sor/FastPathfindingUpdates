// Node 22+, Minecraft 1.20.1, Java 17. Run from the repository root.
// node tools/bench/pulse.mjs --java <java17> --out .servers/pulse-1 --order vanilla,fabric,fpu
// The default is the project version. Pass --version 0.3.0 to benchmark an older build.
// node tools/bench/pulse.mjs --java <java17> --out .servers/pulse-check --verify-count
import { hotMarkers } from './markers.mjs';
import { spawn, execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import * as fs from 'node:fs'
import { join, resolve, relative, delimiter, basename } from 'node:path'
import { createInterface } from 'node:readline'
import { parseArgs } from 'node:util'
import { properties } from './scenes.mjs'

const strings = ['template','java','out','order','version','warmup','samples','rounds','changes','heap','cpu']
const {values: args} = parseArgs({options:{
  ...Object.fromEntries(strings.map(key => [key, {type:'string'}])),
  'verify-count':{type:'boolean'}, plan:{type:'boolean'}
}})
function check(ok, reason) { if (!ok) throw Error(reason) }
function number(key, fallback, min, max) {
  const n = Number(args[key] ?? fallback)
  check(Number.isSafeInteger(n) && n >= min && n <= max, 'Invalid --'+key)
  return n
}
const verify = !!args['verify-count']
const release = args.version ?? fs.readFileSync(new URL('../../build.gradle',import.meta.url),'utf8')
  .match(/^version\s*=\s*['"]([^'"]+)['"]/m)?.[1]
const cfg = {
  mode:verify ? 'query validation only' : 'external clock',
  order:(args.order ?? (verify ? 'fpu' : 'vanilla,fabric,fpu')).split(','),
  version:release, changes:number('changes',5000,2,60000),
  warmup:number('warmup', verify ? 0 : 8, 0, 500), samples:number('samples',verify ? 1 : 20,1,1000),
  rounds:number('rounds',1,1,100), heap:args.heap ?? '2G', cpu:number('cpu',3,1,128),
  mc:'1.20.1', pos:'1 100 1', villages:[0,192,384], villagers:288
}
check(args.out && cfg.changes % 2 === 0,'Use --out <new directory> and an even --changes')
check(cfg.order.every(x => ['vanilla','fabric','fpu'].includes(x)), 'Use --order vanilla,fabric,fpu')
check(!verify || (cfg.order.join() === 'fpu' && cfg.rounds === 1),'--verify-count requires only fpu and one round')
check(/^\d+\.\d+\.\d+(?:[-+][\w.+-]+)?$/.test(cfg.version) && /^\d+[GM]$/i.test(cfg.heap), 'Invalid version or heap')
const out = resolve(args.out)
const template = fs.realpathSync(args.template ?? '.servers/large020/runtime')
const source = join(template,'initial-large')
check(!/^(?!\.\.[\\/])[^:]*$/.test(relative(template,out)), 'Keep output outside the template')
const digest = (path,algorithm='sha256') => createHash(algorithm).update(fs.readFileSync(path)).digest('hex')
const json = (file,obj) => fs.writeFileSync(file,JSON.stringify(obj,null,2)+'\n')
const write = (file,str) => { fs.mkdirSync(resolve(file,'..'),{recursive:true}); fs.writeFileSync(file,str+'\n') }
const copy = (from,to,skip = []) => fs.cpSync(from,to,{recursive:true, filter:path=>{
  check(!fs.lstatSync(path).isSymbolicLink(),'Unexpected symlink '+path)
  return !skip.includes(relative(from,path))
}})
fs.mkdirSync(resolve(out,'..'),{recursive:true})
fs.mkdirSync(out)

// One static function executes the entire alternating sequence in one tick.
// A top slab changes the occupied volume but keeps the floor's walking height.
function pack(world) {
  const root = join(world,'datapacks','fpu_bench')
  write(join(root,'pack.mcmeta'),JSON.stringify({pack:{pack_format:15,description:'Collision update pulse'}}))
  const fn = (name,commands) => write(join(root,'data','fpu_pulse','functions',name+'.mcfunction'),commands.join('\n'))
  const census = cfg.villages.flatMap((x,i)=>[
    'execute store result score #v'+i+' pulse run execute if entity @e[type=minecraft:villager,x='+(x-32)+',y=98,z=-32,dx=63,dy=15,dz=63]'
  ])
  const villagers = cfg.villages.map((_,i)=>'if score #v'+i+' pulse matches 96').join(' ')
  const loaded = cfg.villages.flatMap(x => [-24,-8,8,24].flatMap(dx =>
    [-24,-8,8,24].map(z => 'if loaded '+(x+dx)+' 100 '+z))).join(' ')
  fn('prepare',[
    'scoreboard objectives add pulse dummy',
    ...cfg.villages.map(x=>'forceload add '+(x-32)+' -32 '+(x+31)+' 31'),
    'scoreboard players set #stable pulse 0',
    'schedule function fpu_pulse:ready 120t replace'
  ])
  fn('ready',[...census,
    'scoreboard players set #ready pulse 0',
    'execute '+loaded+' '+villagers+' run scoreboard players set #ready pulse 1',
    'execute if score #ready pulse matches 1 run scoreboard players add #stable pulse 1',
    'execute unless score #ready pulse matches 1 run scoreboard players set #stable pulse 0',
    'execute if score #stable pulse matches 3 run function fpu_pulse:confirm',
    'execute unless score #stable pulse matches 3 run schedule function fpu_pulse:ready 10t replace'
  ])
  fn('confirm',[
    'execute if entity @e[type=minecraft:villager,nbt={NoAI:1b}] run say PULSE_INVALID_NOAI',
    'execute unless block '+cfg.pos+' minecraft:stone run say PULSE_INVALID_FLOOR',
    'say PULSE_READY'
  ])
  fn('launch',['schedule function fpu_pulse:burst 1t replace'])
  fn('burst',[
    ...census,
    ...cfg.villages.map((_,i)=>'execute unless score #v'+i+' pulse matches 96 run say PULSE_INVALID_VILLAGE_'+i),
    'execute store result score #t0 pulse run time query gametime',
    'say PULSE_BEGIN',
    ...Array.from({length:cfg.changes},(_,i)=>'setblock '+cfg.pos+' minecraft:'+(i%2 ? 'stone' : 'stone_slab[type=top]')),
    'say PULSE_END',
    'execute store result score #t1 pulse run time query gametime',
    'execute unless score #t0 pulse = #t1 pulse run say PULSE_INVALID_TICK',
    'execute unless block '+cfg.pos+' minecraft:stone run say PULSE_INVALID_FINAL',
    'schedule function fpu_pulse:ack 1t replace'
  ])
  fn('ack',['say PULSE_OK'])
  return digest(join(root,'data','fpu_pulse','functions','burst.mcfunction'))
}
cfg.burstSha256 = pack(join(out,'seed'))
if (args.plan) { json(join(out,'config.json'),cfg); process.exit(0) }

const env = {...process.env}
for (const key of Object.keys(env)) if (/^(?:_JAVA_OPTIONS|JAVA_TOOL_OPTIONS|JDK_JAVA_OPTIONS|CLASSPATH)$/i.test(key)) delete env[key]
const java = fs.realpathSync(args.java ?? join(process.env.JAVA17_HOME ?? '', 'bin',process.platform==='win32'?'java.exe':'java'))
cfg.java = execFileSync(java,['--version'],{encoding:'utf8',env,windowsHide:true}).trim()
check(/^(?:java|openjdk) 17\b/.test(cfg.java),'Expected Java 17')
check(/^eula=true\s*$/mi.test(fs.readFileSync(join(template,'eula.txt'),'utf8')),'Requires an approved isolated server template')
cfg.serverSha1 = digest(join(template,'server.jar'),'sha1')
check(cfg.serverSha1==='84194a2f286ef7c14ed7ce0090dba59902951553','Expected the official Minecraft 1.20.1 server')
const artifact = resolve('build/libs/fastpathfindingupdates-fabric-1.20.1-'+cfg.version+'.jar')
if (cfg.order.includes('fpu')) cfg.modSha256 = digest(artifact)
cfg.loaderSha256 = digest(join(template,'libs','fabric-loader-0.20.1.jar'))
copy(source,join(out,'seed'),['datapacks','session.lock','level.dat_old'])
const seed = join(out,'seed')
const tree = createHash('sha256')
for (const name of fs.readdirSync(seed,{recursive:true}).sort()) {
  if (fs.statSync(join(seed,name)).isFile()) tree.update(name.replaceAll('\\','/')).update(digest(join(seed,name)))
}
cfg.worldSha256 = tree.digest('hex')
json(join(out,'config.json'),cfg)

function verifyQueries(dir) {
  const [header,...rows]=fs.readFileSync(join(dir,'logs','fpu-queries.csv'),'utf8').trim().split(/\r?\n/)
  const columns=header.split(',')
  const byTick=new Map()
  for (const line of rows) {
    const row=line.split(',')
    const get=key=>row[columns.indexOf(key)]
    if (['x','y','z'].map(get).join(' ')!==cfg.pos) continue
    const tick=get('tick')
    if (!byTick.has(tick)) byTick.set(tick,{tick,queries:0,minSize:Infinity,maxSize:0,checks:0,recomputes:0,reasons:{}})
    const s=byTick.get(tick)
    s.queries++
    s.minSize=Math.min(s.minSize,+get('size'))
    s.maxSize=Math.max(s.maxSize,+get('size'))
    s.checks+=Number(get('checks'))
    s.recomputes+=Number(get('recomputes'))
    const reason=get('reason')
    s.reasons[reason]=(s.reasons[reason] ?? 0)+1
  }
  const data=[...byTick.values()]
  json(join(dir,'validation.json'),data)
  check(data.length===cfg.samples+cfg.warmup && data.every(x=>x.queries===cfg.changes && x.minSize>=cfg.villagers),
        'Unexpected number of updates, inspect '+join(dir,'validation.json'))
  return data
}

async function measure(group,run) {
  const dir=join(out,String(run).padStart(3,'0')+'-'+group)
  fs.mkdirSync(dir)
  for (const name of ['eula.txt','server.jar','libraries','versions']) copy(join(template,name),join(dir,name))
  copy(seed,join(dir,'world'))
  const jvm=['-Xms'+cfg.heap,'-Xmx'+cfg.heap,'-XX:ActiveProcessorCount='+cfg.cpu]
  if (verify) jvm.push('-Dfpu.stats=true')
  if (group==='vanilla') jvm.push('-jar','server.jar','nogui')
  else {
    copy(join(template,'libs'),join(dir,'libs'))
    copy(join(template,'.fabric','remappedJars'),join(dir,'.fabric','remappedJars'))
    fs.mkdirSync(join(dir,'mods'))
    if (group==='fpu') {
      const mod=join(dir,'mods',basename(artifact))
      copy(artifact,mod)
      check(digest(mod)===cfg.modSha256,'Mod changed during the experiment')
    }
    jvm.push('-cp','libs/*'+delimiter+'server.jar','net.fabricmc.loader.impl.launch.knot.KnotServer','nogui')
  }
  const props=properties('world','12001384')
  check(/^server-ip=127\.0\.0\.1$/m.test(props)&&/^server-port=0$/m.test(props),'Unsafe bind address')
  fs.writeFileSync(join(dir,'server.properties'),props)
  json(join(dir,'command.json'),[java,...jvm])
  console.log('Starting',run,group)
  const durations=[],log=[]
  await new Promise((done,reject)=>{
    const child=spawn(java,jvm,{cwd:dir,env,windowsHide:true})
    let problem,stopping,force,prepared,ready,start,end,bound
    function stop(error) {
      problem??=error
      if (stopping) return
      stopping=true
      if (child.stdin.writable) child.stdin.write('stop\n')
      force=setTimeout(()=>child.kill(),60000)
    }
    const timeout=setTimeout(()=>stop('Timeout waiting for pulse'),240000+10000*(cfg.samples+cfg.warmup))
    const interrupt=()=>stop('Interrupted')
    process.once('SIGINT',interrupt)
    process.once('SIGTERM',interrupt)
    child.on('error',e=>stop(e.message))
    child.stdin.on('error',e=>stop(e.message))
    for (const stream of [child.stdout,child.stderr]) {
      createInterface({input:stream}).on('line',line=>{
        const now=process.hrtime.bigint()
        log.push(line)
        if (stopping) return
        if (/PULSE_INVALID|Failed to load function|Unknown function.*fpu_pulse|Exception in server tick loop|disabling CSV diagnostics/.test(line)) return stop(line)
        if (/Starting Minecraft server on /i.test(line)) {
          if (!/127\.0\.0\.1:0\s*$/.test(line)) return stop('Unexpected bind '+line)
          bound=true
        }
        if (!prepared && /Done \([\d.,]+s\)!/.test(line)) {
          if (!bound) return stop('No loopback startup marker')
          prepared=true
          child.stdin.write('function fpu_pulse:prepare\n')
        } else if (/PULSE_READY\s*$/.test(line)) {
          if (!prepared || ready) return stop('Unexpected ready marker')
          ready=true
          child.stdin.write('function fpu_pulse:launch\n')
        } else if (/PULSE_BEGIN\s*$/.test(line)) {
          if (!ready || start) return stop('Unexpected begin marker')
          start=now
        } else if (/PULSE_END\s*$/.test(line)) {
          if (!start || end) return stop('Unexpected end marker')
          end=now
        } else if (/PULSE_OK\s*$/.test(line)) {
          if (!start || !end) return stop('Missing pulse markers')
          durations.push(Number(end-start))
          start=end=undefined
          if (durations.length===cfg.warmup+cfg.samples) stop()
          else child.stdin.write('function fpu_pulse:launch\n')
        }
      })
    }
    child.once('close',code=>{
      clearTimeout(timeout); clearTimeout(force)
      process.off('SIGINT',interrupt); process.off('SIGTERM',interrupt)
      fs.writeFileSync(join(dir,'console.log'),log.join('\n')+'\n')
      if (problem || code!==0 || durations.length!==cfg.samples+cfg.warmup)
        reject(Error((problem ?? 'Unexpected exit '+code)+' in '+dir))
      else done()
    })
  })
  const loaded=log.filter(x=>x.trim().startsWith('- fastpathfindingupdates '))
  if (group==='fpu') {
    check(loaded.length===1 && loaded[0].trim()==='- fastpathfindingupdates '+cfg.version, 'Wrong FPU version in '+dir)
    check(log.some(x=>x.includes('[FPU] fabric-1.20.1 mode=ACTIVE stats='+verify)) &&
          log.some(x=>x.includes('[FPU] linked') && x.includes('source=1 check=1 recompute=1 fast='+!verify)),
          'Unexpected FPU load state in '+dir)
    // The AI and collision hooks were ported to 1.20.1 in 0.5.0.
    const [major,minor]=cfg.version.split('.').map(Number)
    if (major>0 || minor>=5) {
      check(log.some(x=>x.includes('brain=true collisions=true')), 'Disabled optimizations in '+dir)
      for (const marker of hotMarkers(cfg.version,true))
        check(log.filter(x=>x.trimEnd().endsWith('[FPU] '+marker)).length===1,'Expected one '+marker+' in '+dir)
    }
  } else check(!loaded.length && !log.some(x=>x.includes('[FPU]')), 'Unexpected FPU in '+dir)
  if (verify) return {group,run,validation:verifyQueries(dir)}
  check(!fs.readdirSync(join(dir,'logs')).some(x=>x.startsWith('fpu-')),'Unexpected in-process metrics')
  const warmupNs=durations.slice(0,cfg.warmup), samplesNs=durations.slice(cfg.warmup)
  const sorted=samplesNs.toSorted((a,b)=>a-b)
  const pct=q=>sorted[Math.ceil(sorted.length*q)-1]/1e6
  return {group,run,warmupNs,samplesNs,p50Ms:pct(.50),p95Ms:pct(.95),p99Ms:pct(.99)}
}

const results=[]
for (let round=1;round<=cfg.rounds;round++) {
  for (const group of round%2 ? cfg.order : cfg.order.toReversed()) {
    const result={round,...await measure(group,results.length+1)}
    results.push(result)
    fs.appendFileSync(join(out,'runs.ndjson'),JSON.stringify(result)+'\n')
    console.log(JSON.stringify(result))
  }
}
