// Short, real dedicated-server smoke test. The result is NOT a performance sample.
import {spawn} from 'node:child_process'
import {createInterface} from 'node:readline'
import {createHash} from 'node:crypto'
import * as fs from 'node:fs'
import {join, resolve} from 'node:path'
import {properties, writePack} from './bench/scenes.mjs'

const mc = ['1.20.1','1.21.1','26.1.2','26.4.1','26.4']
const neo = ['1.20.1-47.4.10','21.1.268','26.1.2.130','26.4.1.0-beta','26.4.0.34-beta']
const targets = mc.flatMap((v,i)=>[(i?'neoforge-':'forge-')+v,'fabric-'+v])
const [run, modes, ...names] = process.argv.slice(2)
if(!run || !/^[a-z0-9-]+$/.test(run) || !modes) throw Error('node tools/smoke.mjs <new-run> default,active,shadow,together [targets...]')
const work=resolve('.servers','smoke-'+run)
const hash = path=>createHash('sha256').update(fs.readFileSync(path)).digest('hex')
const text = path=>fs.readFileSync(path,'utf8')
const release = text('build.gradle').match(/^version\s*=\s*['"]([^'"]+)['"]/m)?.[1]
if(!release) throw Error('Missing release version in build.gradle')
const choose = names.length ? names : targets
const queue = modes.split(',').flatMap(mode=>choose.map(target=>({mode,target})))
for(const {mode,target} of queue) {
  if(!targets.includes(target) || !['off','observe','shadow','active','default','control','together','vanilla'].includes(mode)) throw Error('Unsupported target or test')
}
if(new Set(queue.map(({mode,target})=>target+'-'+mode)).size!==queue.length) throw Error('Duplicate target or mode')
fs.mkdirSync(work)
const summary = []

// Link immutable runtime inputs only. Writable caches, settings and builds that
// Gradle might replace get their own files, even when everything is on one disk.
function copy(src,dst,immutable=false){
  fs.cpSync(src,dst,{recursive:true,filter:(from,to)=>{
    const file=fs.lstatSync(from)
    if(file.isSymbolicLink())return false
    if(immutable && file.isFile() && from.endsWith('.jar')){
      try{fs.linkSync(from,to);return false}
      catch(e){
        if(!['EXDEV','ENOSYS','ENOTSUP','EOPNOTSUPP','EPERM','EACCES','EMLINK','EINVAL'].includes(e.code))throw e
      }
    }
    return true
  }})
}

async function launch({target,mode}) {
  const [loader, version] = target.split('-')
  const i = mc.indexOf(version)
  const fabric = loader==='fabric'
  const java = process.env['JAVA'+[17,21,25,25,25][i]+'_HOME']
  if(!java) throw Error('Specify JAVA17_HOME / JAVA21_HOME / JAVA25_HOME')
  const dir = join(work,target+'-'+mode)
  const template = resolve('.servers',target)
  if(!/^eula=true\s*$/mi.test(text(join(template,'eula.txt')))) throw Error('Requires an EULA-approved test template')
  fs.mkdirSync(dir)
  const keep = ['libraries','eula.txt',...(fabric ? ['libs','server.jar','versions','.fabric'] : [])]
  for(const path of keep) if(fs.existsSync(join(template,path))){
    const immutable=path==='server.jar' || path==='libs' || (!fabric && path==='libraries')
    copy(join(template,path),join(dir,path),immutable)
  }
  const mods=join(dir,'mods')
  fs.mkdirSync(mods)
  const hasMod = mode!=='control' && mode!=='vanilla'
  const compat = mode==='together'||mode==='control'
  const stats = hasMod && mode!=='default' && mode!=='together'
  const effective = (mode==='default' || mode==='together') ? 'active' : mode
  if(hasMod){
    const jar='fastpathfindingupdates-'+target+'-'+release+'.jar'
    copy(join('build/libs',jar),join(mods,jar))
  }
  if(compat){
    const base=join('.cache/compat',target)
    const jars=fs.readdirSync(base).filter(f=>f.endsWith('.jar'))
    if(jars.length!==1) throw Error('Expected exactly one control mod')
    copy(join(base,jars[0]),join(mods,jars[0]))
  }
  const jars=Object.fromEntries(fs.readdirSync(mods).map(f=>[f,hash(join(mods,f))]))
  fs.writeFileSync(join(dir,'server.properties'),properties('test-world',12001384))
  if(!fabric){
    const config=i===0 ? join(dir,'test-world/serverconfig') : join(dir,'config')
    fs.mkdirSync(config,{recursive:true})
    fs.writeFileSync(join(config,loader+(i>=3?'-synced':'-server')+'.toml'),(i===0?'[server]\n':'')+'advertiseDedicatedServerToLan = false\n')
  }
  writePack(join(dir,'test-world'),{version,scene:'split',warmup:50,ticks:60})
  const os = process.platform==='win32' ? 'win' : 'unix'
  const entry = fabric ? ['-cp','libs/*'+(os==='win'?';':':')+'server.jar','net.fabricmc.loader.impl.launch.knot.KnotServer']
      : ['@libraries/net/'+(i?'neoforged':'minecraftforge')+'/'+loader+'/'+neo[i]+'/'+os+'_args.txt']
  const args = ['-Xms512M','-Xmx1700M','-XX:TieredStopAtLevel=1','-XX:ActiveProcessorCount=3',
    ...(stats && mode!=='active' ? ['-Dfpu.mode='+mode] : []),
    ...(stats ? ['-Dfpu.stats=true','-Dfpu.trace=false'] : []),...entry,'nogui']
  fs.writeFileSync(join(dir,'command.json'),JSON.stringify({jars,args}))
  console.log(new Date().toISOString(),target,mode,'starting')
  const log=join(dir,'console.log')
  await new Promise((ok,fail)=>{
    const child=spawn(join(java,'bin/java'),args,{cwd:dir,windowsHide:true})
    let prep,trial,start,finish,error,kill
    function stop(msg){
      error??=msg
      if(kill)return
      if(child.stdin.writable)child.stdin.write('stop\n')
      kill=setTimeout(()=>child.kill(),60000)
    }
    const timeout=setTimeout(()=>stop('startup/scene timeout'),900_000)
    child.on('error',e=>stop(e.message))
    child.stdin.on('error',e=>stop(e.message))
    for(const stream of [child.stdout, child.stderr]){
      createInterface({input:stream}).on('line',line=>{
        fs.appendFileSync(log,line+'\n')
        if(/FPU_INVALID|shadow mismatch|Failed to load function fpu_bench/.test(line))stop(line)
        if(!prep && /Done \([\d.,]+s\)!/.test(line)){
          prep=true
          child.stdin.write('function fpu_bench:prepare\n')
        }
        if(!trial && line.includes('FPU_BUILT')){
          trial=true
          child.stdin.write('function fpu_bench:trial\n')
        }
        if(line.includes('FPU_START'))start=true
        if(line.includes('FPU_FINISH')){finish=true;stop()}
      })
    }
    child.on('close',code=>{
      clearTimeout(timeout);clearTimeout(kill)
      if(code!==0||error||!start||!finish)fail(Error(error??'exit '+code))
      else ok()
    })
  })
  const output=text(log)
  const messages=output.split(/\r?\n/).filter(x=>x.includes('[FPU]')||/FPU_(BUILT|START|FINISH)|Done \([\d.,]+s\)!/.test(x))
  const hooked = hasMod && !compat && mode!=='off'
  const links=messages.filter(x=>x.includes('[FPU] linked')).length
  if(links!==Number(hooked))throw Error('Incorrect link count '+links)
  const status=messages.filter(x=>x.includes('[FPU] '+target+' mode='))
  if(status.length!==Number(hasMod) || (hasMod && !status[0].includes('mode='+effective.toUpperCase()+' stats='+stats)))throw Error('Unexpected FPU status '+status)
  if(mode==='together' && !status[0].includes('yielding navigation loop to '+(loader==='forge'?'canary':'lithium')))throw Error('Missing compatibility diagnostic')
  if(hooked && !messages.some(x=>x.includes('[FPU] linked')&&x.includes('source=1 check=1 recompute=1')))throw Error('Unexpected hook counts')
  const logs=join(dir,'logs')
  const files=fs.readdirSync(logs).filter(f=>f.startsWith('fpu-')).sort()
  const expected=stats ? (hooked ? ['fpu-queries.csv','fpu-ticks.csv'] : ['fpu-ticks.csv']) : []
  if(files.join()!==expected.join())throw Error('Unexpected diagnostic files '+JSON.stringify(files))
  if(stats && text(join(logs,'fpu-ticks.csv')).trim().split(/\r?\n/).length<111)throw Error('Missing tick evidence')
  const csv=join(logs,'fpu-queries.csv')
  const results={updates:0,original:0,candidates:0,checks:0,recomputes:0,reasons:{}}
  if(hooked && stats){
    for(const line of text(csv).trim().split(/\r?\n/).slice(1)){
      const [,n,c,k,r,,,,,,reason]=line.split(',')
      if(+n<96)continue
      results.updates++
      results.original+=+n
      results.candidates+=+c
      results.checks+=+k
      results.recomputes+=+r
      results.reasons[reason]=(results.reasons[reason]||0)+1
    }
    if(!results.updates || !results.reasons[mode]) throw Error('No '+mode+' evidence '+JSON.stringify(results))
    if(mode==='active' && results.checks>=results.original) throw Error('No actual pruning')
    if(mode!=='active' && results.checks!==results.original) throw Error('Original loop was shortened')
  }
  return {target,mode,ok:true,jars,links,messages,files,...(hooked && stats?{results}:{})}
}
async function worker(){
  while(queue.length){
    const item=queue.shift()
    let record
    try{record=await launch(item)}
    catch(e){record={...item,ok:false,error:e.message};process.exitCode=1}
    console.log(new Date().toISOString(),record.target,record.mode,record.ok?'PASS':'FAIL',record.error??record.results??'')
    summary.push(record)
    fs.writeFileSync(join(work,'summary.json'),JSON.stringify(summary,null,2)+'\n')
  }
}
await Promise.all(Array.from({length:Math.min(4,Number(process.env.FPU_WORKERS||2))},worker))
