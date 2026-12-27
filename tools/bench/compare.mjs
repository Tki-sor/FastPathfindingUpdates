// Derive costs from individual rows before taking percentiles. Summing percentiles is invalid.
import {readFileSync,existsSync} from 'node:fs'
import {join} from 'node:path'
import {strict as assert} from 'node:assert'
import {stats,report} from './report.mjs'
const [root]=process.argv.slice(2)
if(!root)throw Error('node tools/bench/compare.mjs <benchmark output directory>')
const read=f=>readFileSync(join(root,f),'utf8').trim()
const cfg=JSON.parse(read('config.json'))
const runs=read('runs.ndjson').split(/\r?\n/).map(line=>JSON.parse(line))
const pairs=[]
const stages=['maintenanceNanos','lookupNanos','sortNanos','checkNanos','recomputeNanos']
function cost(scene,pair,mode){
  const name=[scene,pair,mode].join('-')
  const dir=join(root,name)
  const before=runs.filter(r=>r.scene===scene&&r.mode===mode&&r.pair===pair)
  assert.equal(before.length,1,name)
  const {ticks,queries,start,endExclusive}=report(dir,{...cfg,scene,mode})
  assert.deepEqual(ticks,before[0].ticks,name+' unexpected tick data')
  const result={mode,wallMs:before[0].wallMs,msptNanos:ticks.msptNanos,usedHeap:ticks.usedBytes}
  if(!queries)return result
  assert.equal(queries.count,before[0].queries.count)
  const totals=[],selection=[]
  result.updates=queries.count
  result.checks=queries.checks?.total??0
  result.recomputes=queries.recomputes?.total??0
  if(existsSync(join(dir,'fpu-queries.csv'))){
    const [header,...lines]=read(name+'/fpu-queries.csv').split(/\r?\n/)
    const columns=header.split(',')
    const indices=stages.map(stage=>columns.indexOf(stage))
    assert(!indices.includes(-1),name+' missing a timing stage')
    for(const line of lines){
      const cells=line.split(',')
      const tick=Number(cells[columns.indexOf('tick')])
      if(tick<start||tick>=endExclusive)continue
      const data=indices.map(i=>Number(cells[i]))
      const recompute=data.pop()
      const select=data.reduce((a,b)=>a+b,0)
      selection.push(select)
      totals.push(select+recompute)
    }
  }
  assert.equal(totals.length,queries.count)
  return {...result,selectionNanos:stats(selection),includingRecomputeNanos:stats(totals)}
}
for(const scene of cfg.scenes){
  for(let pair=1;pair<=cfg.pairs;pair++){
    const sequence=pair%2?cfg.modes:cfg.modes.toReversed()
    assert.deepEqual(runs.filter(r=>r.scene===scene&&r.pair===pair).map(r=>r.mode),sequence)
    assert(sequence.includes('observe') && sequence.includes('active'),'Expected observe and active runs')
    const original=cost(scene,pair,'observe')
    const active=cost(scene,pair,'active')
    const delta={p99MsptNanos:active.msptNanos.p99-original.msptNanos.p99}
    if(original.updates&&active.updates){
      delta.selectionNanos=active.selectionNanos.total-original.selectionNanos.total
      delta.includingRecomputeNanos=active.includingRecomputeNanos.total-original.includingRecomputeNanos.total
    }
    pairs.push({scene,pair,sequence,original,active,activeMinusOriginal:delta})
  }
}
console.log(JSON.stringify({
  sample:{warmup:cfg.warmup,ticks:cfg.ticks,pairs:cfg.pairs,trace:cfg.trace,grid:cfg.grid},
  meetsSamplingMinimum:cfg.ticks>=6000&&cfg.pairs>=5&&!cfg.trace&&cfg.modes.length===2&&!cfg.yielded,
  pairs
},null,2))
