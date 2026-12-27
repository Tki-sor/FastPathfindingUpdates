// Verify the native console evidence. Percentiles from tick query cover
// only its bounded sample, never the whole sprint.
import { sprintData } from './sprint-data.mjs';
import { scenes } from './scenes.mjs';
import { verifySceneHooks } from './markers.mjs';
import { strict as assert } from 'node:assert';
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';

const [input, output, continuation] = process.argv.slice(2);
assert(process.argv.length<=5);
if (!input) throw Error('node tools/bench/sprint-report.mjs <sprint directory> [new evidence directory] [continued run]');
const {cfg,rows:runs,source,lines:rawLines,retry}=sprintData(input,continuation);
assert(!cfg.profile, 'Profiled runs are diagnostic only');
const data = new Map();
for (const row of runs) {
  const { scene, pair, mode, commands } = row;
  const name = [scene,pair,mode].join('-');
  assert(cfg.scenes.includes(scene) && cfg.modes.includes(mode) && Number.isInteger(pair));
  assert(!data.has(name), 'Duplicate result ' + name);
  data.set(name, row);
  assert(!cfg.args[mode].some(a => /^(?:-Dfpu\.|-javaagent:|-agentlib:|-agentpath:|-XX:StartFlightRecording)/.test(a)), 'Unexpected instrumentation');
  if (cfg.independentStarts) {
    assert(cfg.lanes==='auto' && cfg.aligned===false);
    assert.deepEqual(row.waitMs,{warmup:0,ticks:0});
  }
  if (cfg.aligned) {
    assert(cfg.lanes);
    for (const phase of ['warmup','ticks']) assert(Number.isFinite(row.waitMs[phase]) && row.waitMs[phase]>=0);
  }
  assert.deepEqual(commands, [
    'function fpu_bench:trial', `tick sprint ${cfg.warmup}t`, 'function fpu_bench:start',
    `tick sprint ${cfg.ticks}t`, 'tick query', 'function fpu_bench:finish', 'stop'
  ]);
  const log = readFileSync(join(source(scene),name,'console.log'),'utf8').trim();
  assert(!/FPU_INVALID|Interrupted the current tick sprint|Exception in server tick loop|shadow mismatch/.test(log), name);
  assert(log.includes('Starting Minecraft server on 127.0.0.1:0') && log.includes('Stopping server'), name);
  for (const marker of ['FPU_READY ', 'FPU_START', 'FPU_FINISH']) assert(log.includes(marker), name + ' missing ' + marker);
  if (cfg.rigChecks) {
    const p=scenes[scene];
    const rig='FPU_RIG '+(p.centers.length*(p.villagers??p.cows))+' '+(p.pistons*(p.rows??1));
    assert.equal(log.split(/\r?\n/).filter(line=>line.endsWith(rig)).length,2,name+' incomplete rig checks');
    assert.equal(row.messages.filter(line=>line.endsWith(rig)).length,2,name+' missing rig markers');
  }
  assert.equal(log.includes('Loading Minecraft 26.4.1 with Fabric Loader'), mode !== 'vanilla', name);
  assert.equal(log.includes('[FPU]'), mode === 'active', name);
  const loaded = [...log.matchAll(/^[ \t]*- fastpathfindingupdates (\S+)\s*$/gm)];
  assert.equal(loaded.length, mode === 'active' ? 1 : 0, name + ' unexpected Fabric mod list');
  if (mode === 'active') {
    const version = loaded[0][1];
    assert.equal(cfg.mod, 'fastpathfindingupdates-fabric-26.4.1-' + version + '.jar', name + ' wrong FPU version');
    assert.match(version, /^\d+\.\d+\.\d+(?:[-+][\w.+-]+)?$/);
    const [major, minor] = version.split('.').map(Number);
    assert(log.includes('[FPU] fabric-26.4.1 mode=ACTIVE stats=false'), name);
    assert(/\[FPU\] linked .* source=1 check=1 recompute=1 fast=true\b/.test(log), name + ' missing fast path');
    // Fabric 26.4.1 first acquired the AI and collision hooks in 0.4.0.
    if (major > 0 || minor >= 4) {
      assert(log.includes('brain=true collisions=true'), name + ' disabled optimizations');
      const lines = log.split(/\r?\n/);
      verifySceneHooks(version,scene,lines);
    }
  }
  if (cfg.rigChecks==='extended') {
    for (const marker of row.messages) assert(log.includes(marker),name+' unmatched log marker');
    const samples=[...log.matchAll(/Percentiles: P50: ([\d.]+)ms P95: ([\d.]+)ms P99: ([\d.]+)ms\. Sample: (\d+)/g)];
    assert.equal(samples.length,1);
    const [,p50,p95,p99,sample]=samples[0];
    assert.deepEqual(row.recentMspt,{p50:+p50,p95:+p95,p99:+p99,sample:+sample});
  }
  const reports = [...log.matchAll(/Sprint completed with (\d+) ticks per second, or ([\d.]+) ms per tick/g)];
  assert.equal(reports.length, 2, name);
  for (const [i,phase] of ['warmup','ticks'].entries()) {
    const measure = row[phase];
    assert.equal(measure.ticks, cfg[phase]);
    assert.equal(measure.gameTps, +reports[i][1]);
    assert.equal(measure.gameMeanMspt, +reports[i][2]);
    assert(measure.wallMs > 0 && measure.commandToReportMs >= measure.wallMs, name + ' invalid elapsed time');
  }
  const logs = join(source(scene),'runtime-' + mode,'logs');
  assert(!readdirSync(logs).some(n => n.startsWith('fpu-')), name + ' diagnostic data present');
}
assert.equal(runs.length, cfg.scenes.length * cfg.modes.length * cfg.pairs);

function stats(values) {
  const sorted = [...values].sort((a,b) => a-b);
  const n = sorted.length;
  const median = (sorted[(n-1)>>1] + sorted[n>>1])/2;
  return { median, mean: sorted.reduce((sum,x) => sum+x,0)/n, min: sorted[0], max: sorted[n-1] };
}
const comparisons = [];
for (const scene of cfg.scenes) {
  const rows = runs.filter(r => r.scene === scene);
  for (let pair=1; pair<=cfg.pairs; pair++) {
    const trials = rows.filter(r => r.pair === pair);
    if (cfg.lanes) {
      trials.sort((a,b) => a.lane-b.lane);
      assert.deepEqual(trials.map(r => r.lane),[0,1]);
      if (Array.isArray(cfg.lanes)) assert.deepEqual(trials.map(r => r.mask),cfg.lanes);
      assert(trials.every(r => r.timedStart > 0));
    }
    assert.deepEqual(trials.map(r => r.mode), pair % 2 ? cfg.modes : cfg.modes.toReversed());
  }
  if (!cfg.modes.includes('active')) continue;
  for (const baseline of cfg.modes.filter(m => m !== 'active')) {
    const pairs = [];
    for (let pair=1; pair<=cfg.pairs; pair++) {
      const a = data.get([scene,pair,'active'].join('-')).ticks;
      const b = data.get([scene,pair,baseline].join('-')).ticks;
      const ta = data.get([scene,pair,'active'].join('-')).timedStart;
      const tb = data.get([scene,pair,baseline].join('-')).timedStart;
      pairs.push({
        ...(cfg.lanes ? { startOffsetMs: ta-tb,
          overlapMs: Math.max(0,Math.min(ta+a.wallMs,tb+b.wallMs)-Math.max(ta,tb)) } : {}),
        pair, baselineWallMs: b.wallMs, activeWallMs: a.wallMs,
        deltaWallMs: a.wallMs-b.wallMs, deltaWallPercent: (a.wallMs/b.wallMs-1)*100,
        baselineGameMeanMspt: b.gameMeanMspt, activeGameMeanMspt: a.gameMeanMspt,
        deltaGameMeanMspt: a.gameMeanMspt-b.gameMeanMspt
      });
    }
    const summary = Object.fromEntries(Object.keys(pairs[0]).filter(k => k !== 'pair').map(k => [k,stats(pairs.map(p => p[k]))]));
    const total = key => pairs.reduce((s,p) => s+p[key],0);
    const activeMs = total('activeWallMs'), baselineMs = total('baselineWallMs');
    const aggregate = { activeMs, baselineMs, totalTicksPerMode: cfg.ticks * pairs.length,
      wallTimeChangePercent: (activeMs/baselineMs-1)*100,
      fasterPairs: pairs.filter(p => p.deltaWallMs < 0).length,
      lowerGameMeanPairs: pairs.filter(p => p.deltaGameMeanMspt < 0).length };
    comparisons.push({ scene, baseline, pairs, summary, aggregate });
  }
}
const report = {
  method: 'Each delta is active minus baseline. Wall time spans receipt of sprint start through receipt of its completion report. Native game means are rounded to 0.01 ms. Recent percentiles only cover the sample printed by tick query.',
  warmup: cfg.warmup, ticks: cfg.ticks, pairs: cfg.pairs, lanes: cfg.lanes, comparisons
};
if (output) {
  const dest = resolve(output);
  if (existsSync(dest)) assert.equal(readdirSync(dest).length, 0, 'Use a fresh evidence directory');
  mkdirSync(dest, { recursive: true });
  writeFileSync(join(dest,'config.json'),readFileSync(join(input,'config.json')));
  writeFileSync(join(dest,'runs.ndjson'),rawLines.join('\n')+'\n');
  if(retry)writeFileSync(join(dest,'continuation.json'),JSON.stringify(retry,null,2)+'\n');
  writeFileSync(join(dest,'comparison.json'), JSON.stringify(report,null,2) + '\n');
}
console.log(JSON.stringify(report,null,2));
