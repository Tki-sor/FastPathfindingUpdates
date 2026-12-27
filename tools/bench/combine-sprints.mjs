// Combine paired external-clock trials only when workload and VM settings match.
import {strict as assert} from 'node:assert'
import {join,resolve} from 'node:path'
import {readFileSync,writeFileSync} from 'node:fs'

const [destination,...batches]=process.argv.slice(2)
assert(destination && batches.length,'Usage: combine-sprints.mjs <summary.json> <verified-batch> ...')
let settings
const trials=[],unique=new Set()
for(const path of batches){
  assert(!unique.has(resolve(path)),'Repeated batch')
  unique.add(resolve(path))
  const read=name=>readFileSync(join(path,name),'utf8').trim()
  const cfg=JSON.parse(read('config.json'))
  const report=JSON.parse(read('comparison.json'))
  const {modes,pairs,args,...common}=cfg
  assert.equal(cfg.scenes.length,1)
  assert(modes.includes('active') && modes.includes('vanilla'))
  const workload={...common,active:args.active,vanilla:args.vanilla}
  settings??=workload
  assert.deepEqual(workload,settings,'Different world, mod, VM or sampling settings')
  const rows=read('runs.ndjson').split(/\r?\n/).map(x=>JSON.parse(x))
  assert.equal(rows.length,pairs*modes.length)
  const checked=report.comparisons.find(c=>c.baseline==='vanilla')
  for(let i=1;i<=pairs;i++){
    const sample=rows.filter(r=>r.pair===i)
    const values=Object.fromEntries(sample.map(r=>[r.mode,r.ticks.wallMs]))
    const order=sample.map(r=>r.mode).filter(x=>x!=='fabric')
    const n=trials.length+1
    assert.deepEqual(order,n%2?['vanilla','active']:['active','vanilla'])
    const {active,vanilla}=values
    assert(active>0 && vanilla>0)
    assert.equal(active-vanilla,checked.pairs[i-1].deltaWallMs)
    trials.push({pair:n,order,wallMs:values,percentChange:100*(active/vanilla-1)})
  }
}
function median(values){
  const sorted=values.toSorted((x,y)=>x-y)
  const mid=sorted.length>>1
  return sorted.length%2?sorted[mid]:(sorted[mid-1]+sorted[mid])/2
}
const summary={}
for(const key of ['vanilla','active']){
  const values=trials.map(t=>t.wallMs[key])
  const totalMs=values.reduce((x,y)=>x+y)
  summary[key]={totalMs,medianMs:median(values),wallMsPerTick:totalMs/(trials.length*settings.ticks)}
}
summary.faster=trials.filter(t=>t.percentChange<0).length
summary.pairedMedianPercentChange=median(trials.map(t=>t.percentChange))
summary.totalPercentChange=100*(summary.active.totalMs/summary.vanilla.totalMs-1)
const data={ticksPerTrial:settings.ticks,warmup:settings.warmup,worlds:settings.worlds,
  modSha256:settings.fpuSha256,trials,summary}
writeFileSync(destination,JSON.stringify(data,null,2)+'\n')
console.log(JSON.stringify(summary,null,2))
