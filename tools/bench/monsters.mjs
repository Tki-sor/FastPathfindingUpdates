// Functional diagnostics on 26.4.1 Fabric. These runs never supply timing evidence.
// node tools/bench/monsters.mjs --java <java25> --out .servers/monsters06 --evidence evidence/monsters-0.6.0
// --population mixed uses ground, flying and swimming mobs in separate habitats.
// --population specialized puts spiders, bees and villagers in the same level.
import {speciesTable,addSpecies} from './species.mjs'
import {addPassenger,passengerSummary} from './vehicle.mjs'
import {strict as assert} from 'node:assert'
import {execFileSync, spawn} from 'node:child_process'
import {createHash} from 'node:crypto'
import * as fs from 'node:fs'
import {delimiter, dirname, join, resolve} from 'node:path'
import {createInterface} from 'node:readline'
import {parseArgs} from 'node:util'
import {gzipSync} from 'node:zlib'
import {formats, properties} from './scenes.mjs'

const {values:flags}=parseArgs({options:Object.fromEntries(['java','out','evidence','server','population'].map(k=>[k,{type:'string'}]))})
assert(flags.out && flags.evidence, 'Use --out <fresh work dir> --evidence <fresh report dir>')
const work=resolve(flags.out), archive=resolve(flags.evidence)
const java=fs.realpathSync(flags.java ?? join(process.env.JAVA25_HOME ?? '','bin',process.platform==='win32'?'java.exe':'java'))
const template=fs.realpathSync(flags.server ?? '.servers/fabric-26.4.1')
const read=p=>fs.readFileSync(p,'utf8')
const digest=p=>createHash('sha256').update(fs.readFileSync(p)).digest('hex')
const version='26.4.1', seed='12001384'
const release=read('build.gradle').match(/^version\s*=\s*['"]([^'"]+)['"]/m)?.[1]
assert(release)
const jar='fastpathfindingupdates-fabric-'+version+'-'+release+'.jar', source=join('build/libs',jar)
const runtime=execFileSync(java,['--version'],{encoding:'utf8',windowsHide:true}).trim()
assert(/^(?:java|openjdk) 25\b/m.test(runtime))
assert(/^eula=true\s*$/mi.test(read(join(template,'eula.txt'))),'Requires an approved local server template')
for(const name of ['JAVA_TOOL_OPTIONS','_JAVA_OPTIONS','JDK_JAVA_OPTIONS'])
  assert(!process.env[name]?.includes('-Dfpu.'),'Unexpected FPU flags in '+name)
assert(!fs.existsSync(work) && !fs.existsSync(archive),'Use new output directories')
const population=flags.population ?? 'hostile'
assert(['hostile','mixed','specialized'].includes(population))
const ground='GroundPathNavigation'
const arenas=(population==='hostile'
  ? [['zombie','monster.zombie.Zombie',ground],['skeleton','monster.skeleton.Skeleton',ground],
     ['creeper','monster.Creeper',ground]]
  : population==='specialized'
  ? [['spider','monster.spider.Spider','WallClimberNavigation'],
     ['cave_spider','monster.spider.CaveSpider','WallClimberNavigation'],
     ['bee','animal.bee.Bee','animal.bee.Bee$1'],['villager','npc.villager.Villager',ground]]
  : [['cow','animal.cow.Cow',ground],['parrot','animal.parrot.Parrot','FlyingPathNavigation'],
     ['cod','animal.fish.Cod','WaterBoundPathNavigation']])
  .map(([mob,type,navigation],i)=>({x:128*i,mob,type:'net.minecraft.world.entity.'+type,
    navigation:'net.minecraft.world.entity.'+(navigation.includes('.')?'':'ai.navigation.')+navigation}))
const vehicleX=population==='specialized'?arenas.find(a=>a.mob==='villager').x:undefined
const count=32, cycles=population==='specialized'?16:8, size=count*arenas.length
const config={version,seed,runtime,jar,modSha256:digest(source),serverSha256:digest(join(template,'server.jar')),
  difficulty:'normal',time:18000,spawnMobs:false,arenas,population,count,cycles,updatesPerPulse:128,
  repeatedPerColumn:128,
  scope:'Independent diagnostic worlds. Live AI and RNG. Areas count block coordinates. Species and navigation counters come from each actual predicate call. Repeated-column trials are reported separately.'}
fs.mkdirSync(work,{recursive:true})

function pack(world) {
  const root=join(world,'datapacks','fpu_monsters')
  const write=(path,value)=>{
    const file=join(root,path)
    fs.mkdirSync(dirname(file),{recursive:true})
    fs.writeFileSync(file,value+'\n')
  }
  const fn=(name,cmds)=>write('data/fpu_monsters/function/'+name+'.mcfunction',cmds.join('\n'))
  write('pack.mcmeta',JSON.stringify({pack:{description:'FPU navigation checks',min_format:formats[version],max_format:formats[version]}}))
  fn('prepare',[
    'scoreboard objectives add fpumobs dummy',
    'gamerule minecraft:spawn_mobs false','gamerule minecraft:advance_weather false',
    'weather clear','time set 18000',
    ...arenas.map(({x})=>'forceload add '+(x-16)+' -16 '+(x+15)+' 15'),
    'schedule function fpu_monsters:ready 20t'
  ])
  const loaded=arenas.flatMap(({x})=>[-8,8].flatMap(dx=>[-8,8].map(z=>'if loaded '+(x+dx)+' 100 '+z)))
  fn('ready',['schedule function fpu_monsters:ready 10t','execute '+loaded.join(' ')+' run function fpu_monsters:build'])
  const build=['schedule clear fpu_monsters:ready']
  const check=[]
  for(const {x,mob} of arenas) {
    build.push(`fill ${x-12} 100 -12 ${x+12} 104 12 minecraft:stone hollow`)
    if (mob==='cod') build.push(`fill ${x-11} 101 -11 ${x+11} 103 11 minecraft:water`)
    if(x===vehicleX) addPassenger(build,fn,x)
    for(let i=x===vehicleX?1:0;i<count;i++) {
      const mx=x-7.5+2*(i%8), mz=-3.5+2*Math.floor(i/8)
      build.push(`summon minecraft:${mob} ${mx} 101 ${mz} {PersistenceRequired:1b}`)
    }
    const selector=`@e[type=minecraft:${mob},x=${x-12},y=100,z=-12,dx=24,dy=4,dz=24,nbt={PersistenceRequired:1b}]`
    check.push(
      `execute if entity @e[type=minecraft:${mob},nbt={NoAI:1b}] run say FPU_INVALID_AI_${mob}`,
      `execute store result score #${mob} fpumobs run execute if entity ${selector}`,
      `execute unless score #${mob} fpumobs matches ${count} run say FPU_INVALID_COUNT_${mob}`,
      `execute if score #${mob} fpumobs matches ${count} run say FPU_COUNT_${mob}_${count}`
    )
  }
  fn('build',[...build,...check,'say FPU_START','schedule function fpu_monsters:p0 24t'])
  // Stagger rooms so each experiences the first update in a tick.
  // Upper slabs and stone change collision volume but keep the walking surface.
  for(let i=0;i<cycles*arenas.length;i++) {
    const {x}=arenas[i%arenas.length]
    const block=Math.floor(i/arenas.length)%2?'stone':'stone_slab[type=top]'
    const next=i+1===cycles*arenas.length?'c0':'p'+(i+1)
    fn('p'+i,[`fill ${x-8} 100 -4 ${x+7} 100 3 minecraft:${block}`,`schedule function fpu_monsters:${next} 5t`])
  }
  for (const [i,{x}] of arenas.entries()) {
    const next=i+1===arenas.length?(vehicleX===undefined?'finish':'transition'):'c'+(i+1)
    fn('c'+i,[...Array.from({length:config.repeatedPerColumn},(_,j)=>
      'setblock '+(x+9)+' 100 0 minecraft:'+(j%2?'stone':'stone_slab[type=top]')),
      'schedule function fpu_monsters:'+next+' 5t'])
  }
  fn('finish',[...check,'say FPU_FINISH'])
}

function analyze(csv,mode) {
  const [header,...rows]=csv.trim().split(/\r?\n/)
  assert(header.startsWith('tick,size,candidates,checks,recomputes,maintenanceNanos,lookupNanos,sortNanos,checkNanos,recomputeNanos,reason,world,x,y,z,'))
  assert(header.endsWith(',columnPlan,species'))
  const selected=[header], vehicleRows=[]
  const species=speciesTable(arenas)
  const repeated={updates:0,columns:0,checks:0,planned:0,hits:0,species:speciesTable(arenas)}
  const areas=arenas.map(({mob,x})=>({mob,x,updates:0,original:0,candidates:0,checks:0,recomputes:0,
    indexedHits:0,reduced:0,reasons:{},ticks:new Set()}))
  for(const row of rows) {
    const [tick,n,c,k,r,,,,,,reason,,x,y,z]=row.split(',')
    // Ignore world generation and room construction, all before the first
    // complete roster. Under test the upper floor is the sole source of updates.
    if(vehicleX!==undefined && +n===size && +y===100 && +z===6 && +x===vehicleX+10) vehicleRows.push(row)
    if(+n!==size || +y!==100 || +z < -4 || +z > 3) continue
    const room=areas.find(a=>+x>=a.x-8 && +x<a.x+8)
    const column=+z===0 && areas.some(a=>+x===a.x+9)
    if(!room && !column) continue
    assert.equal(+k,mode==='shadow'?size:+c,row)
    assert(+r>=0 && +r<=+c && +c<=size,row)
    if(mode==='shadow') assert.equal(reason,'shadow',row)
    else assert(['active','first','churn','bypass','dense-or-rebuild'].includes(reason),row)
    const [narrow,types]=row.split(',').slice(-2)
    assert(['0','1'].includes(narrow),row)
    addSpecies(column?repeated.species:species,types,{count,checks:+k,candidates:+c,hits:+r,mode,reason})
    if (column) {
      repeated.updates++
      repeated.columns+=+narrow
      repeated.checks+=+k
      repeated.planned+=+c
      repeated.hits+=+r
      selected.push(row)
      continue
    }
    room.reasons[reason]=(room.reasons[reason]??0)+1
    room.ticks.add(+tick)
    room.updates++
    room.original+=size
    room.candidates+=+c
    room.checks+=+k
    room.recomputes+=+r
    if(reason===mode) room.indexedHits+=+r
    if(+c<size) room.reduced++
    selected.push(row)
  }
  for(const a of areas) {
    a.ticks=[...a.ticks]
    const detail=mode+' '+JSON.stringify(a)
    assert.equal(a.updates,cycles*config.updatesPerPulse,detail)
    assert.equal(a.ticks.length,cycles,detail)
    assert(a.reasons[mode]>0 && a.reduced>0 && a.indexedHits>0,detail)
    if(mode==='active') assert(a.checks<a.original,detail)
  }
  assert.equal(repeated.updates,config.repeatedPerColumn*arenas.length)
  for (const row of species) {
    const detail=mode+' '+JSON.stringify(row)
    assert(row.observed>0 && row.hits>=row.indexedHits,detail)
    if (mode==='shadow') assert.equal(row.checks,count*config.updatesPerPulse*cycles*arenas.length)
  }
  return {areas,species,repeated,vehicleRows,selected:selected.join('\n')+'\n'}
}

async function run(mode) {
  const dir=join(work,mode)
  fs.mkdirSync(dir)
  for(const name of ['libs','server.jar','eula.txt']) fs.cpSync(join(template,name),join(dir,name),{recursive:true})
  fs.mkdirSync(join(dir,'mods'))
  fs.copyFileSync(source,join(dir,'mods',jar))
  assert.equal(config.modSha256,digest(join(dir,'mods',jar)))
  assert.equal(config.serverSha256,digest(join(dir,'server.jar')))
  const props=properties('arena',seed).replace('difficulty=peaceful','difficulty=normal')
  assert(props.includes('difficulty=normal') && props.includes('server-ip=127.0.0.1\nserver-port=0'))
  fs.writeFileSync(join(dir,'server.properties'),props)
  pack(join(dir,'arena'))
  const args=['-Xms512M','-Xmx1700M','-XX:TieredStopAtLevel=1','-XX:ActiveProcessorCount=3',
    ...(mode==='shadow'?['-Dfpu.mode=shadow']:[]),'-Dfpu.stats=true','-Dfpu.trace=false','-Dfpu.species=true',
    '-cp','libs/*'+delimiter+'server.jar','net.fabricmc.loader.impl.launch.knot.KnotServer','nogui']
  const log=join(dir,'console.log')
  console.log(new Date().toISOString(),mode,'starting')
  await new Promise((resolve,reject)=>{
    const child=spawn(java,args,{cwd:dir,windowsHide:true})
    let state='boot',failure,kill
    function stop(error) {
      failure??=error
      if(kill)return
      if(child.stdin.writable) child.stdin.write('stop\n')
      kill=setTimeout(()=>child.kill(),60_000)
    }
    const timeout=setTimeout(()=>stop('timeout'),900_000)
    child.on('error',e=>stop(e.message))
    child.stdin.on('error',e=>stop(e.message))
    for(const stream of [child.stdout,child.stderr])createInterface({input:stream}).on('line',line=>{
      fs.appendFileSync(log,line+'\n')
      if(/FPU_INVALID|shadow mismatch|Failed to load function fpu_monsters|Unknown function.*fpu_monsters|Exception in server tick loop/.test(line))stop(line)
      if(kill)return
      if(state==='boot' && /Done \([\d.,]+s\)!/.test(line)) {
        state='prepare'
        child.stdin.write('difficulty\nfunction fpu_monsters:prepare\n')
      } else if(state==='prepare' && line.includes('FPU_START'))state='running'
      else if(state==='running' && line.includes('FPU_FINISH')) { state='complete';stop() }
    })
    child.once('close',code=>{
      clearTimeout(timeout);clearTimeout(kill)
      if(code!==0 || state!=='complete' || failure)reject(Error(`${mode} ${state} ${failure??code}, see ${log}`))
      else resolve()
    })
  })
  const output=read(log)
  assert(output.includes('Starting Minecraft server on 127.0.0.1:0'))
  assert(output.includes('Loading Minecraft 26.4.1 with Fabric Loader'))
  assert(output.includes('mode='+mode.toUpperCase()+' stats=true'))
  assert(output.includes('source=1 check=1 recompute=1 fast=false'))
  for(const {mob} of arenas) assert.equal(output.split('FPU_COUNT_'+mob+'_'+count).length-1,2)
  const logs=join(dir,'logs')
  assert.deepEqual(fs.readdirSync(logs).filter(n=>n.startsWith('fpu-')).sort(),['fpu-queries.csv','fpu-ticks.csv'])
  const {areas,species,repeated,selected,vehicleRows}=analyze(read(join(logs,'fpu-queries.csv')),mode)
  fs.writeFileSync(join(dir,'queries.csv.gz'),gzipSync(selected))
  const messages=output.split(/\r?\n/).filter(l=>/\[FPU\]|FPU_SEAT_|FPU_COUNT_|FPU_START|FPU_FINISH|difficulty is|Starting Minecraft server on|Loading Minecraft 26\.4\.1 with Fabric Loader/.test(l))
  console.log(mode,areas,species,repeated)
  let vehicle
  if (vehicleX!==undefined) {
    vehicle=passengerSummary(vehicleRows,mode,size,messages)
    const vehicleCSV=[selected.split('\n',1)[0],...vehicleRows].join('\n')+'\n'
    fs.writeFileSync(join(dir,'vehicle.csv.gz'),gzipSync(vehicleCSV))
  }
  return {mode,args,areas,species,repeated,messages,vehicle}
}

const results=[]
for(const mode of ['shadow','active'])results.push(await run(mode))
fs.mkdirSync(archive,{recursive:true})
for(const {mode} of results)fs.copyFileSync(join(work,mode,'queries.csv.gz'),join(archive,mode+'.csv.gz'))
if (vehicleX!==undefined) for(const {mode} of results)
  fs.copyFileSync(join(work,mode,'vehicle.csv.gz'),join(archive,mode+'-vehicle.csv.gz'))
fs.writeFileSync(join(archive,'summary.json'),JSON.stringify({...config,results},null,2)+'\n')
console.log('PASS',archive)
