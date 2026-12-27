// Verify one completed run.mjs batch before writing an evidence-only copy.
import { strict as assert } from 'node:assert';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { gzipSync } from 'node:zlib';
import { report } from './report.mjs';
import { scenes } from './scenes.mjs';

const [input, output] = process.argv.slice(2);
if (!input || !output) throw Error('node tools/bench/archive.mjs <run directory> <new evidence directory>');
const root = resolve(input);
const dest = resolve(output);
const read = file => readFileSync(join(root, file), 'utf8').trim();
const json = value => JSON.stringify(value, null, 2) + '\n';
const cfg = JSON.parse(read('config.json'));
const links = readFileSync(new URL('../loaders/links.csv', import.meta.url), 'utf8');
const matches = links.trim().split(/\r?\n/).slice(1).map(s => s.split(','))
  .filter(([target, hash]) => target.endsWith('-' + cfg.version) && hash === cfg.fpuSha256);
assert.equal(matches.length, 1, 'Benchmark JAR does not match the verified release in tools/loaders/links.csv');
const [[target]] = matches;

const runs = read('runs.ndjson').split(/\r?\n/).map(s => JSON.parse(s));
assert(Number.isSafeInteger(cfg.pairs) && cfg.pairs > 0);
assert.equal(runs.length, cfg.scenes.length * cfg.pairs * cfg.modes.length, 'Incomplete run set');
const files = new Map();
const seen = new Set();
const scrub = arg => /(?:[a-z]:[\\/]|\\\\|(?:^|[=@:;])\/|~[\\/])/i.test(arg) ? '<local-path>' : arg;

for (const row of runs) {
  const { scene, pair, mode, wallMs, ...metrics } = row;
  assert(Object.hasOwn(scenes, scene) && cfg.scenes.includes(scene));
  assert(Number.isSafeInteger(pair) && pair >= 1 && pair <= cfg.pairs);
  assert(['observe','active','off','shadow','without'].includes(mode) && cfg.modes.includes(mode));
  assert(Number.isFinite(wallMs) && wallMs > 0);
  const name = [scene, pair, mode].join('-');
  assert(!seen.has(name), 'Duplicate trial ' + name);
  seen.add(name);
  const dir = join(root, name);
  const command = JSON.parse(read(join(name, 'command.json')));
  const overrides = command.filter(a => /^-Dfpu\.mode(?:=|$)/.test(a));
  const explicit = mode !== 'active' && mode !== 'without';
  assert.deepEqual(overrides, explicit ? ['-Dfpu.mode=' + mode] : [], name + ' unexpected mode flags');
  const log = read(join(name, 'console.log'));
  const start = log.indexOf('FPU_START');
  const end = log.indexOf('FPU_FINISH');
  assert(start > 0 && end > start && /Stopping server/i.test(log.slice(end)), name + ' incomplete shutdown');
  assert(!/FPU_INVALID|shadow mismatch|Exception in server tick loop|Failed to start the minecraft server/i.test(log), name);
  if (mode !== 'without') {
    const status = '[FPU] ' + target + ' mode=' + mode.toUpperCase() + ' stats=true';
    assert(log.includes(status), name + ' wrong target, mode or diagnostics');
    const hooks = (log.match(/\[FPU\] linked /g) ?? []).length;
    assert.equal(hooks, Number(mode !== 'off' && !cfg.yielded), name + ' hook count');
  }
  // JSON round-trip normalizes report()'s prototype-free reason counters.
  const measured = report(dir, { ...cfg, scene, mode });
  assert.deepEqual(metrics, JSON.parse(JSON.stringify(measured)), name + ' metrics differ from CSV');
  files.set(join(name, 'command.json'), json(command.slice(1).map(scrub)));
  for (const csv of ['fpu-queries.csv', 'fpu-ticks.csv']) {
    const path = join(dir, csv);
    if (existsSync(path)) files.set(join(name, csv + '.gz'), gzipSync(readFileSync(path)));
  }
}

const compare = fileURLToPath(new URL('compare.mjs', import.meta.url));
const comparison = execFileSync(process.execPath, [compare, root], {
  windowsHide: true, encoding: 'utf8', maxBuffer: 16 * 1024 * 1024
});
files.set('comparison.json', json(JSON.parse(comparison)));
// Only keep benchmark settings. In particular, never copy the absolute snapshot path.
const config = { target, launch: cfg.launch.map(scrub), reusedSnapshot: Boolean(cfg.reuse) };
for (const key of ['version','seed','heap','pairs','warmup','ticks','grid','scenes','modes',
  'yielded','trace','fpuSha256','otherMods']) config[key] = cfg[key];
config.java = cfg.java.split(/\r?\n/).map(scrub).join('\n');
files.set('config.json', json(config));
files.set('runs.ndjson', runs.map(row => JSON.stringify(row)).join('\n') + '\n');

if (existsSync(dest)) assert.equal(readdirSync(dest).length, 0, 'Use a new evidence directory');
for (const [path, data] of files) {
  mkdirSync(join(dest, path, '..'), { recursive: true });
  writeFileSync(join(dest, path), data, { flag: 'wx' });
}
console.log(`Archived ${runs.length} verified ${target} trials in ${files.size} files`);
