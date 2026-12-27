// Combine independently validated sprint-report batches with alternating launch order.
// node tools/bench/combine.mjs evidence/duel-0.5.0 evidence/duel-more-0.5.0
import { pairedSpread } from './paired.mjs';
import { strict as assert } from 'node:assert';
import { basename, join } from 'node:path';
import { readFileSync } from 'node:fs';

const paths = process.argv.slice(2);
assert(paths.length>0, 'Supply at least one sprint-report evidence directory');
const groups = new Map();
const times = new Set();
let shared,baseline;
for (const path of paths) {
  const read = name => readFileSync(join(path,name), 'utf8').trim();
  const { modes, pairs, ...cfg } = JSON.parse(read('config.json'));
  const report = JSON.parse(read('comparison.json'));
  const raw = read('runs.ndjson').split(/\r?\n/).map(line => JSON.parse(line));
  assert(!cfg.profile && cfg.lanes==='auto');
  baseline??=modes.find(mode=>mode!=='active');
  assert(['vanilla','fabric'].includes(baseline));
  assert.deepEqual(modes.toSorted(), ['active',baseline]);
  assert.equal(pairs, report.pairs);
  assert.equal(cfg.ticks, report.ticks);
  assert.equal(cfg.warmup, report.warmup);
  assert.equal(raw.length, cfg.scenes.length * 2 * pairs);
  shared ??= cfg;
  assert.deepEqual(cfg, shared, 'Cannot combine different JARs, worlds or runtime settings');
  for (const scene of cfg.scenes) {
    const trials = groups.get(scene) ?? [];
    const series = report.comparisons.find(row => row.scene===scene && row.baseline===baseline);
    assert.equal(series.pairs.length, pairs);
    for (let pair=1; pair<=pairs; pair++) {
      const rows = raw.filter(row => row.scene===scene && row.pair===pair).sort((a,b)=>a.lane-b.lane);
      assert.deepEqual(rows.map(r=>r.lane), [0,1]);
      const order = trials.length%2 ? ['active',baseline] : [baseline,'active'];
      assert.deepEqual(rows.map(r=>r.mode), order, 'Launch order must alternate within each scene');
      const ref = series.pairs[pair-1];
      const [a,b]=['active',baseline].map(key=>rows.find(r=>r.mode===key));
      const [ta,tb]=[a.timedStart,b.timedStart];
      assert.equal(ref.startOffsetMs,ta-tb);
      assert.equal(ref.overlapMs,Math.max(0,Math.min(ta+a.ticks.wallMs,tb+b.ticks.wallMs)-Math.max(ta,tb)));
      assert.equal(ref.deltaGameMeanMspt,a.ticks.gameMeanMspt-b.ticks.gameMeanMspt);
      assert.equal(ref.deltaWallMs,a.ticks.wallMs-b.ticks.wallMs);
      assert.equal(ref.deltaWallPercent,(a.ticks.wallMs/b.ticks.wallMs-1)*100);
      assert.equal(ref.pair, pair);
      for (const row of rows) {
        assert(row.timedStart>0 && !times.has([scene,row.mode,row.timedStart].join('/')), 'Repeated trial');
        times.add([scene,row.mode,row.timedStart].join('/'));
        const prefix = row.mode==='active' ? 'active' : 'baseline';
        assert.equal(row.ticks.ticks, cfg.ticks);
        assert.equal(row.ticks.wallMs, ref[prefix+'WallMs']);
        assert.equal(row.ticks.gameMeanMspt, ref[prefix+'GameMeanMspt']);
        assert(row.recentMspt.sample>0);
        if(cfg.rigChecks==='extended') {
          assert.equal(!!cfg.aligned,!cfg.independentStarts);
          if(cfg.independentStarts) assert.deepEqual(row.waitMs,{warmup:0,ticks:0});
          const log=row.messages.join('\n');
          const reports=[...log.matchAll(/Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick/g)];
          assert.equal(reports.length,2);
          for (const [i,phase] of ['warmup','ticks'].entries()) {
            const run=row[phase];
            assert.equal(run.ticks,cfg[phase]);
            assert.equal(run.gameTps,+reports[i][1]);
            assert.equal(run.gameMeanMspt,+reports[i][2]);
            assert(run.wallMs>0 && run.commandToReportMs>=run.wallMs);
          }
          const samples=[...log.matchAll(/Percentiles: P50: ([\d.]+)ms P95: ([\d.]+)ms P99: ([\d.]+)ms\. Sample: (\d+)/g)];
          assert.equal(samples.length,1);
          const [,p50,p95,p99,sample]=samples[0];
          assert.deepEqual(row.recentMspt,{p50:+p50,p95:+p95,p99:+p99,sample:+sample});
        }
      }
      trials.push({ ...ref, batch:basename(path), round:trials.length+1, order,
        recent:Object.fromEntries(rows.map(r=>[r.mode,r.recentMspt])) });
    }
    groups.set(scene,trials);
  }
}
const results=[];
for (const [scene, trials] of groups) {
  const sum = key => trials.reduce((total,r)=>total+r[key],0);
  const baselineMs=sum('baselineWallMs'), activeMs=sum('activeWallMs');
  results.push({scene, rounds:trials.length, ticksPerMode:trials.length*shared.ticks,
    baselineMs, activeMs, wallChange:(activeMs/baselineMs-1)*100,
    baselineMspt:sum('baselineGameMeanMspt')/trials.length,
    activeMspt:sum('activeGameMeanMspt')/trials.length,
    faster:trials.filter(t=>t.activeWallMs<t.baselineWallMs).length,
    lowerMean:trials.filter(t=>t.activeGameMeanMspt<t.baselineGameMeanMspt).length,
    lowerRecentP99:trials.filter(t=>t.recent.active.p99<t.recent[baseline].p99).length,
    stability:pairedSpread(trials.map(r=>({before:r.baselineWallMs,after:r.activeWallMs,first:r.order[0]}))),
    trials});
}
console.log(JSON.stringify({mod:shared.mod,fpuSha256:shared.fpuSha256,...(baseline==='fabric'?{baseline}:{}),results},null,2));
