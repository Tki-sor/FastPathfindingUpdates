// A run may stop before recording both sides of a pair. Only a fresh run
// starting with that first incomplete scene can supply the remaining scenes.
import {strict as assert} from 'node:assert';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {createHash} from 'node:crypto';

const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
function batch(dir) {
  const config=readFileSync(join(dir,'config.json'));
  const raw=readFileSync(join(dir,'runs.ndjson'));
  const lines=raw.toString().trim().split(/\r?\n/);
  const rows=lines.map(line=>JSON.parse(line));
  return {cfg:JSON.parse(config),lines,rows,digests:{configSha256:sha(config),rowsSha256:sha(raw)}};
}

export function sprintData(dir,continuation) {
  const first=batch(dir);
  const {cfg}=first;
  if(!continuation) return {...first,source:()=>dir};
  const tail=batch(continuation);
  assert(!cfg.profile && cfg.modes.length===2);
  const remaining=tail.cfg.scenes;
  const prior=cfg.scenes.slice(0,cfg.scenes.length-remaining.length);
  assert(prior.length && remaining.length);
  assert.deepEqual([...prior,...remaining],cfg.scenes);
  assert.deepEqual(tail.cfg,{...cfg,scenes:remaining,
    worlds:Object.fromEntries(remaining.map(scene=>[scene,cfg.worlds[scene]]))});
  // Do not replace an already completed trial pair. The first partial pair
  // may have a single row if the other JVM failed its post-run checks.
  const n=prior.length*2*cfg.pairs;
  assert([n,n+1].includes(first.rows.length));
  assert(first.rows.slice(0,n).every(row=>prior.includes(row.scene)));
  const incomplete=first.rows.slice(n);
  assert(incomplete.every(row=>row.scene===remaining[0] && row.pair===1 && cfg.modes.includes(row.mode)));
  assert.equal(tail.rows.length,remaining.length*2*cfg.pairs);
  assert(tail.rows.every(row=>remaining.includes(row.scene)));
  const retry={completedScenes:prior,continuedScenes:remaining,first:first.digests,continuation:tail.digests,
    unpaired:incomplete};
  return {cfg,rows:[...first.rows.slice(0,n),...tail.rows],lines:[...first.lines.slice(0,n),...tail.lines],
    retry,source:scene=>remaining.includes(scene)?continuation:dir};
}
