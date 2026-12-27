// Merge completed batches in argument order. Each later run replaces the
// earlier result for the same target and mode, including a failed rerun.
import * as fs from 'node:fs'
import {basename,dirname,join,resolve} from 'node:path'
import {strict as assert} from 'node:assert'
import {createHash} from 'node:crypto'
import {gzipSync} from 'node:zlib'
const [output,...batches]=process.argv.slice(2)
if(!output || !batches.length)throw Error('Usage: node tools/collect.mjs <output directory> <smoke dirs...>')
const text=p=>fs.readFileSync(p,'utf8')
const fileHash=p=>createHash('sha256').update(fs.readFileSync(p)).digest('hex')
const release=text('build.gradle').match(/^version\s*=\s*['"]([^'"]+)['"]/m)?.[1]
assert(release,'Missing release version in build.gradle')
const data = new Map()
const attempts = []
const audit = text('tools/loaders/links.csv').trim().split(/\r?\n/).slice(1).map(l=>l.split(','))
const modes=['vanilla','control','default','together','shadow','active']
function merge(input,allowed){
  const batch=basename(input)==='summary.json'?dirname(input):input
  for(const item of JSON.parse(text(join(batch,'summary.json')))){
    if(!allowed.includes(item.mode))continue
    const key=item.target+'-'+item.mode
    const src=join(batch,key)
    if(!item.ok) {
      // Keep the first failure when a later batch supplies a clean retry.
      // Archive only bounded diagnostic fields, never a full crash report.
      const log=join(src,'console.log')
      const raw=fs.existsSync(log)?text(log):''
      const watchdog=/[Ss]ingle server tick took ([0-9.]+) seconds/.exec(raw)
      const jar='fastpathfindingupdates-'+item.target+'-'+release+'.jar'
      const file=join(src,'mods',jar)
      attempts.push({batch:basename(batch),target:item.target,mode:item.mode,
        exit:/^exit \d+$/.test(item.error)?item.error:'incomplete',
        consoleSha256:raw?fileHash(log):null,fpuSha256:fs.existsSync(file)?fileHash(file):null,
        watchdogSeconds:watchdog?+watchdog[1]:null})
    }
    data.set(key,{...item,src,batch:basename(batch)})
  }
}
// Only these two cases have no dependency on the release being verified.
const prior=join('.servers','smoke-b')
if(fs.existsSync(join(prior,'summary.json')))merge(prior,['vanilla','control'])
for(const batch of batches)merge(batch,modes)
const rows=[],results=[],raw=[]
for(const [target,sha] of audit){
  const name='fastpathfindingupdates-'+target+'-'+release+'.jar'
  assert.equal(fileHash(join('build/libs',name)),sha,target+' has changed since link verification')
  const test={}
  for(const mode of modes){
    const record=data.get(target+'-'+mode)
    assert(record?.ok,target+' missing successful '+mode)
    const {src,...entry}=record
    const log=text(join(src,'console.log'))
    for(const mark of ['FPU_BUILT','FPU_START','FPU_FINISH'])assert(log.includes(mark),src+' missing '+mark)
    assert(!/FPU_INVALID|shadow mismatch|Exception in server tick loop|Failed to start the minecraft server/i.test(log),src)
    assert(log.includes('Starting Minecraft server on 127.0.0.1:0'),src+' unexpected bind address')
    entry.diagnostics={
      nettyDebugAppender:log.includes('An exception occurred processing Appender DebugFile'),
      authService:log.includes('MinecraftClientException')||log.includes('Failed to request yggdrasil public key'),
      lanWarning:/LanServerPinger.*WARN/.test(log),
      behind:log.includes("Can't keep up!")
    }
    const cmd=JSON.parse(text(join(src,'command.json')))
    assert.deepEqual(cmd.jars,entry.jars)
    const mods=join(src,'mods')
    const actual=Object.fromEntries(fs.readdirSync(mods).filter(f=>f.endsWith('.jar')).map(f=>[f,fileHash(join(mods,f))]))
    assert.deepEqual(actual,cmd.jars,src+' runtime jars changed')
    const hasMod=!['control','vanilla'].includes(mode)
    const compat=mode==='control'||mode==='together'
    assert.equal(Object.keys(actual).length,Number(hasMod)+Number(compat),src+' unexpected mod count')
    if(hasMod)assert.equal(entry.jars[name],sha,src+' different FPU build')
    const measured=mode==='active'||mode==='shadow'
    const hooked=measured||mode==='default'
    const flags=cmd.args.filter(arg=>arg.startsWith('-Dfpu.'))
    const expected=measured?['-Dfpu.stats=true','-Dfpu.trace=false']:[]
    if(mode==='shadow')expected.unshift('-Dfpu.mode=shadow')
    assert.deepEqual(flags,expected,src+' unexpected FPU overrides')
    const messages=log.split(/\r?\n/).filter(line=>line.includes('[FPU]'))
    const status=messages.filter(line=>line.includes('[FPU] '+target+' mode='))
    assert.equal(status.length,Number(hasMod),src+' startup status')
    if(hasMod){
      const effective=mode==='shadow'?'SHADOW':'ACTIVE'
      const parsed=status[0].match(/\bmode=(\w+) stats=(true|false)\b/)
      assert(parsed && parsed[1]===effective && parsed[2]===String(measured),src+' wrong mode or statistics')
      assert(status[0].includes('reuse='+hooked),src+' unexpected mutation tracking')
      const extended = mode==='default'||mode==='active'
      assert(status[0].includes('brain='+extended+' collisions='+extended+' shapes='+extended) && status[0].includes('requirements='+extended) && status[0].includes('pending='+extended),src+' incorrect environment gate')
      assert.equal(messages.filter(line=>line.includes('[FPU] legacy job site lookup installed')).length,
        Number(extended && target.includes('-1.')),src+' incorrect job site adapter')
      for(const marker of ['behavior order installed','competitor anchors=6','gate anchors=4','pending anchors=3','requirements anchors=1','collision anchors=7','shape grid access installed','shape anchors=1']){
        assert.equal(messages.filter(line=>line.includes('[FPU] '+marker)).length, Number(extended),src+' '+marker)
      }
      entry.runtimeMode=parsed[1]
      entry.stats=parsed[2]==='true'
    }
    const links=messages.filter(line=>line.includes('[FPU] linked'))
    assert.equal(links.length,Number(hooked),src+' inconsistent hook count')
    if(hooked)assert(links[0].includes('source=1 check=1 recompute=1'),src+' missing anchors')
    if(hooked)assert(links[0].includes('fast='+(mode==='default')),src+' unexpected query path')
    assert.equal(entry.links,Number(hooked),src)
    if(mode==='together')assert(status[0].includes('yielding navigation loop to '+(target.startsWith('forge-')?'canary':'lithium')),src+' expected conflict bypass')
    else assert(!log.includes('yielding navigation loop to'),src+' unexpected conflict bypass')
    const logs=join(src,'logs')
    const csv=join(logs,'fpu-queries.csv')
    const files=fs.readdirSync(logs).filter(f=>f.startsWith('fpu-')).sort()
    assert.deepEqual(files,measured?['fpu-queries.csv','fpu-ticks.csv']:[],src+' diagnostic files')
    entry.files=files
    if(measured){
      const ticks=fs.readFileSync(join(logs,'fpu-ticks.csv'))
      assert(ticks.toString().trim().split(/\r?\n/).length>=111,src+' missing ticks')
      raw.push([target+'/'+mode+'/ticks.csv',ticks])
      const lines=text(csv).trim().split(/\r?\n/)
      const valid=[lines[0]]
      assert(lines[0].endsWith(',rosterReused,pathsReused,indexReused,planReused,columnPlan'),src+' missing reuse metrics')
      let rosterReused=0, pathsReused=0, columnPlans=0
      let reduced=0, hits=0, total=0, checks=0, candidates=0, indexReused=0, planReused=0
      const reasons={}
      for(const line of lines.slice(1)){
        const [,n,c,k,r,,,,,,reason]=line.split(',')
        assert([n,c,k,r].every(value=>/^\d+$/.test(value)),src+' invalid query counters')
        assert(reason && reason!=='mismatch' && +k<=+n && +c<=+n && +r<=+k,src)
        if(+n<96)continue
        const [roster,paths,index,plan,column]=line.split(',').slice(-5)
        assert(['0','1'].includes(column) && +index>=+column,src+' invalid column plan')
        columnPlans+=+column
        assert(['0','1'].includes(roster) && ['0','1'].includes(paths) && +roster>=+paths &&
          +roster + +index <= 1,src+' invalid roster metrics')
        rosterReused+=+roster
        pathsReused+=+paths
        assert(['0','1'].includes(index) && ['0','1'].includes(plan) && +index>=+plan,src+' invalid reuse metrics')
        indexReused+=+index
        planReused+=+plan
        valid.push(line)
        reasons[reason]=(reasons[reason]||0)+1
        assert.equal(+k,mode==='shadow'?+n:+c)
        if(+k<+n)reduced++
        total+=+n
        candidates+=+c
        checks+=+k
        hits+=+r
      }
      const s=entry.results
      assert(reasons[mode]>0,src+' no '+mode+' evidence')
      assert.deepEqual(s.reasons,reasons)
      assert.equal(valid.length-1,s.updates)
      assert.equal(s.original,total)
      assert.equal(s.candidates,candidates)
      assert.equal(s.checks,checks)
      assert.equal(s.recomputes,hits)
      if(mode==='shadow')assert.equal(s.reasons.shadow,s.updates)
      else assert(reduced>0)
      s.reducedQueries=reduced
      assert(planReused>0,src+' no plan reuse')
      assert(rosterReused>0,src+' no roster reuse')
      Object.assign(s,{indexReused,planReused,rosterReused,pathsReused,columnPlans})
      raw.push([target+'/'+mode+'/queries.csv',Buffer.from(valid.join('\n')+'\n')])
    }
    test[mode]=entry
    results.push({...entry,args:cmd.args})
  }
  const comp=Object.keys(test.control.jars)
  assert.equal(comp.length,1)
  assert.equal(test.control.jars[comp[0]],test.together.jars[comp[0]])
  const {shadow,active}=test
  const a=active.results, s=shadow.results
  rows.push([target,comp[0],s.updates,s.recomputes,a.updates,a.original,a.checks,a.reducedQueries,a.recomputes,sha,
    test.default.runtimeMode,test.default.links,test.default.files.length,test.together.runtimeMode,test.together.links,test.together.files.length,
    a.indexReused,a.planReused,s.indexReused,s.planReused,a.rosterReused,a.pathsReused,s.rosterReused,s.pathsReused,a.columnPlans,s.columnPlans])
}
assert.equal(rows.length,10)
assert.equal(new Set(rows.map(row=>row[0])).size,10)
const root=resolve(output)
fs.mkdirSync(root,{recursive:true})
fs.writeFileSync(join(root,'summary.csv'),['target,control,shadowQueries,shadowHits,activeQueries,activeSize,activeChecks,reducedQueries,activeRecomputes,sha256,defaultMode,defaultLinks,defaultFiles,togetherMode,togetherLinks,togetherFiles,activeIndexReused,activePlanReused,shadowIndexReused,shadowPlanReused,activeRosterReused,activePathsReused,shadowRosterReused,shadowPathsReused,activeColumnPlans,shadowColumnPlans',...rows.map(row=>row.join(','))].join('\n')+'\n')
fs.writeFileSync(join(root,'runs.json'),JSON.stringify(results,null,2)+'\n')
for(const trial of attempts) {
  const accepted=data.get(trial.target+'-'+trial.mode)
  assert(accepted?.ok && accepted.batch!==trial.batch)
  trial.passedOn=accepted.batch
}
fs.writeFileSync(join(root,'retried.json'),JSON.stringify(attempts,null,2)+'\n')
for(const [path,content] of raw){
  const dir=join(root,path,'..')
  fs.mkdirSync(dir,{recursive:true})
  fs.writeFileSync(join(root,path+'.gz'),gzipSync(content))
}
console.log('Verified',results.length,'dedicated-server runs and',raw.length,'raw series')
