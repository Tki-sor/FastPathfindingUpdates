import { spawn, execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  appendFileSync, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync,
  readFileSync, readdirSync, realpathSync, renameSync, writeFileSync
} from 'node:fs';
import { basename, dirname, join, relative, resolve, sep } from 'node:path';
import { createInterface } from 'node:readline';
import { parseArgs } from 'node:util';
import { formats, properties, scenes, writePack } from './scenes.mjs';
import { report } from './report.mjs';

const options = Object.fromEntries([
  'server', 'java', 'version', 'mod', 'out', 'scenes', 'modes', 'pairs',
  'warmup', 'ticks', 'seed', 'heap', 'grid', 'reuse'
].map(name => [name, { type: 'string' }]));
const { values: flags, positionals: launch } = parseArgs({
  options: { ...options, 'prepare-only': {type:'boolean'}, plan: { type: 'boolean' }, yielded: { type: 'boolean' }, trace: { type: 'boolean' } },
  allowPositionals: true
});
function numberFlag(name, fallback, min) {
  const n = Number(flags[name] ?? fallback);
  if (!Number.isSafeInteger(n) || n < min || n > 1_000_000) throw Error(`Invalid --${name}`);
  return n;
}
function selection(value, choices) {
  const list = value.split(',');
  if (new Set(list).size !== list.length || list.some(x => !choices.includes(x))) {
    throw Error(`Choose from ${choices.join(',')}, got ${value}`);
  }
  return list;
}

const version = flags.version;
if (!Object.hasOwn(formats, version) || !flags.out) throw Error('Need --version and new --out directory');
const cfg = {
  version, launch, seed: flags.seed ?? '12001384', heap: flags.heap ?? '2G',
  pairs: numberFlag('pairs', 5, 1), warmup: numberFlag('warmup', 1200, 40),
  ticks: numberFlag('ticks', 6000, 1), grid: numberFlag('grid', 32, 1),
  scenes: selection(flags.scenes ?? 'split,dense,moving,small', Object.keys(scenes)),
  modes: selection(flags.modes ?? 'observe,active', ['observe', 'active', 'shadow', 'off', 'without']),
  yielded: flags.yielded ?? false, trace: flags.trace ?? false
};
if (!/^-?\d{1,18}$/.test(cfg.seed) || !/^\d+[MG]$/i.test(cfg.heap)) throw Error('Invalid seed or heap');
if (![16, 32, 64].includes(cfg.grid)) throw Error('Expected --grid 16, 32 or 64');
console.log(JSON.stringify(cfg));
const out = resolve(flags.out);
const runtime = join(out, 'runtime');
const json = (file, obj) => writeFileSync(file, JSON.stringify(obj, null, 2) + '\n');
const digest = path => createHash('sha256').update(readFileSync(path)).digest('hex');
let java, mod, modName;
function rejectLink(path) {
  if (lstatSync(path).isSymbolicLink()) throw Error(`Symlink in template: ${path}`);
  return true;
}

// Always start in a new directory. Copy only server runtime files. No original
// worlds, access lists, network settings, logs or launcher scripts are reused.
function provision() {
  if (!flags.server || !flags.java || !launch.length) throw Error('Need --server --java and -- <launch args>');
  const template = realpathSync(flags.server);
  const eula = readFileSync(join(template, 'eula.txt'), 'utf8');
  if (!/^eula=true\s*$/mi.test(eula)) throw Error('The server template requires an already accepted EULA');
  if (launch.some(a => /^--?(world|universe|port|server-ip|config|serverId)(=|$)/i.test(a))) {
    throw Error('Remove world and network overrides from launch arguments');
  }
  java = realpathSync(flags.java);
  const info = execFileSync(java, ['--version'], {
    stdio: ['ignore', 'pipe', 'pipe'], encoding: 'utf8', windowsHide: true
  }).trim();
  const major = version === '1.20.1' ? 17 : version === '1.21.1' ? 21 : 25;
  if (!new RegExp(`^(?:java|openjdk) ${major}\\b`, 'm').test(info)) throw Error(`Expected Java ${major}: ${info}`);
  cfg.java = info;
  if (cfg.modes.some(m => m !== 'without')) {
    if (!flags.mod || !flags.mod.endsWith('.jar')) throw Error('Specify --mod <FPU jar>');
    mod = join(out, 'fpu-artifact.jar');
    modName = basename(flags.mod);
    copyFileSync(flags.mod, mod);
    cfg.fpuSha256 = digest(mod);
  }
  mkdirSync(runtime);
  const allow = new Set(['libraries', 'libs', 'versions', '.fabric', 'mods', 'config',
    'defaultconfigs', 'eula.txt', 'fabric-server-launcher.properties']);
  for (const item of readdirSync(template)) {
    if (!allow.has(item) && !item.endsWith('.jar')) continue;
    const source = join(template, item);
    if (!relative(source, out).startsWith('..' + sep) && !relative(source, out).includes(':')) {
      throw Error(`Choose output outside ${source}`);
    }
    cpSync(source, join(runtime, item), {
      recursive: true, filter: path => {
        rejectLink(path);
        if (item === 'mods' && path.endsWith('.jar') && mod && digest(path) === cfg.fpuSha256) return false;
        if (item === 'mods' && /fastpathfindingupdates.*\.jar$/i.test(basename(path))) {
          throw Error(`Remove other FPU builds from template: ${path}`);
        }
        return true;
      }
    });
  }
  const mods = join(runtime, 'mods');
  mkdirSync(mods, { recursive: true });
  if (mod && existsSync(join(mods, modName))) throw Error('FPU filename collision');
  cfg.otherMods = Object.fromEntries(readdirSync(mods).filter(f => f.endsWith('.jar'))
    .map(f => [f, digest(join(mods, f))]));
}

function server(dir, mode, world, preparing) {
  const args = [`-Xms${cfg.heap}`, `-Xmx${cfg.heap}`];
  if (version === '1.20.1' && launch.some(s => s.includes('minecraftforge'))) {
    const file = join(runtime, world, 'serverconfig', 'forge-server.toml');
    const defaults = join(runtime, 'defaultconfigs', 'forge-server.toml');
    const source = existsSync(file) ? file : defaults;
    const toml = existsSync(source) ? readFileSync(source, 'utf8') : '[server]\n';
    const flag = 'advertiseDedicatedServerToLan = false';
    const existing = /^([ \t]*)advertiseDedicatedServerToLan[ \t]*=.*$/m;
    const isolated = existing.test(toml) ? toml.replace(existing, '$1' + flag)
      : toml.includes('[server]') ? toml.replace('[server]', '[server]\n' + flag)
      : toml + '\n[server]\n' + flag + '\n';
    mkdirSync(dirname(file), { recursive: true });
    writeFileSync(file, isolated);
  }
  if (mod) {
    const installed = join(runtime, 'mods', modName);
    if (mode === 'without' && existsSync(installed)) renameSync(installed, mod);
    if (mode !== 'without' && existsSync(mod)) renameSync(mod, installed);
  }
  if (mode !== 'without' && mode !== 'active') args.push(`-Dfpu.mode=${mode}`);
  if (mode !== 'without') args.push('-Dfpu.stats=true',
    '-Dfpu.sampleRate=1', `-Dfpu.grid=${cfg.grid}`, `-Dfpu.trace=${cfg.trace}`);
  args.push(...launch);
  json(join(dir, 'command.json'), [java, ...args]);
  writeFileSync(join(runtime, 'server.properties'), properties(world, cfg.seed));
  return new Promise((resolve, reject) => {
    const child = spawn(java, args, { cwd: runtime, windowsHide: true });
    let error, started, stopped, finish, forced, prepared;
    const stop = problem => {
      error ??= problem;
      if (stopped) return;
      stopped = true;
      if (child.stdin.writable) child.stdin.write('stop\n');
      forced = setTimeout(() => { child.kill(); }, 60_000);
    };
    const timer = setTimeout(() => stop('Timed out'), 240_000 + (cfg.warmup + cfg.ticks) * 250);
    const interrupt = () => stop('Benchmark interrupted');
    process.once('SIGINT', interrupt);
    process.once('SIGTERM', interrupt);
    child.on('error', e => stop(e.message));
    child.stdin.on('error', e => stop(e.message));
    for (const stream of [child.stdout, child.stderr]) {
      createInterface({ input: stream }).on('line', line => {
        appendFileSync(join(dir, 'console.log'), line + '\n');
        const actual = /Starting minecraft server version ([\d.]+)/i.exec(line);
        if (actual && actual[1] !== version) stop(`Expected ${version}, launched ${actual[1]}`);
        if (line.includes('FPU_INVALID_') || line.includes('[FPU] shadow mismatch') ||
            /Unknown function.*fpu_bench|Failed to load function fpu_bench/i.test(line)) {
          stop(line);
        }
        if (preparing) {
          if (!prepared && /Done \([\d.,]+s\)!/.test(line)) {
            prepared = true;
            child.stdin.write('function fpu_bench:prepare\n');
          }
          if (line.includes('FPU_BUILT')) stop();
        } else {
          if (line.includes('FPU_START')) started = performance.now();
          if (line.includes('FPU_FINISH')) {
            finish = performance.now();
            stop(started ? undefined : 'Missing start marker');
          }
        }
      });
    }
    child.on('close', code => {
      process.off('SIGINT', interrupt);
      process.off('SIGTERM', interrupt);
      clearTimeout(timer);
      clearTimeout(forced);
      const logs = join(runtime, 'logs');
      if (existsSync(logs)) {
        for (const name of readdirSync(logs)) {
          if (name.startsWith('fpu-')) renameSync(join(logs, name), join(dir, name));
        }
      }
      if (code !== 0 || error || !stopped) {
        return reject(Error(`${dir}: ${error ?? 'Unexpected exit'} (${code}), see console.log`));
      }
      resolve(preparing ? null : finish - started);
    });
  });
}

mkdirSync(dirname(out), { recursive: true });
mkdirSync(out);
if (flags.reuse) {
  cfg.reuse = realpathSync(flags.reuse);
  const previous = JSON.parse(readFileSync(join(cfg.reuse, 'config.json'), 'utf8'));
  if (previous.seed !== cfg.seed || previous.version !== cfg.version) {
    throw Error('Only reuse an initial world with the same version and seed');
  }
}
if (!flags.plan) provision();
json(join(out, 'config.json'), cfg);
for (const scene of cfg.scenes) {
  const template = `initial-${scene}`;
  const initial = join(runtime, template);
  if (cfg.reuse) {
    const snapshot = join(cfg.reuse, 'runtime', template);
    if (!existsSync(join(snapshot, 'level.dat'))) throw Error(`Missing initial world: ${snapshot}`);
    cpSync(snapshot, initial, { recursive: true, filter: rejectLink });
  }
  writePack(initial, { ...cfg, scene });
  if (flags.plan) continue;
  if (!cfg.reuse) {
    const setup = join(out, template);
    mkdirSync(setup);
    console.log(`Preparing ${scene}`);
    await server(setup, mod ? 'off' : 'without', template, true);
  }
  if (!existsSync(join(initial, 'level.dat'))) throw Error('World was not saved');
  if (flags['prepare-only']) continue;
  for (let pair = 1; pair <= cfg.pairs; pair++) {
    const modes = pair % 2 ? cfg.modes : cfg.modes.toReversed();
    for (const mode of modes) {
      const name = `${scene}-${pair}-${mode}`;
      const dir = join(out, name);
      console.log(name);
      mkdirSync(dir);
      cpSync(initial, join(runtime, name), { recursive: true });
      const wallMs = await server(dir, mode, name, false);
      const row = { scene, pair, mode, wallMs, ...report(dir, { ...cfg, scene, mode }) };
      json(join(dir, 'summary.json'), row);
      appendFileSync(join(out, 'runs.ndjson'), JSON.stringify(row) + '\n');
      console.log(`wall=${Math.round(wallMs)}ms ticks=${row.ticks?.count ?? '-'} queries=${row.queries?.count ?? '-'}`);
    }
  }
}
