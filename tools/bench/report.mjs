import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

// All FPU columns used here are nonnegative integers. Do not turn missing
// values into zero or estimate tick cost from the wall time between markers.
function columns(file, required, start, end, perTick = false) {
  const rows = readFileSync(file, 'utf8').trim().split(/\r?\n/);
  const header = rows.shift();
  const fields = header.split(',');
  const keys = [...required, ...fields.filter(k => k.endsWith('Nanos') && !required.includes(k))];
  const indices = ['tick', ...keys].map(k => fields.indexOf(k));
  if (indices.includes(-1)) throw Error(`Unexpected columns in ${file}: ${header}`);
  const series = keys.map(() => []);
  const reason = fields.indexOf('reason');
  const reasons = Object.create(null);
  let reducedChecks = 0;
  let count = 0;
  for (const row of rows) {
    const cells = row.split(',');
    const tick = Number(cells[indices[0]]);
    if (!Number.isSafeInteger(tick) || !cells[indices[0]]) throw Error(`Invalid tick in ${file}`);
    if (reason >= 0 && cells[reason] === 'mismatch') throw Error(`Shadow mismatch in ${file} at tick ${tick}`);
    if (tick < start || tick >= end) continue;
    if (perTick && tick !== start + count) throw Error(`Gap or duplicate at tick ${tick} in ${file}`);
    keys.forEach((key, i) => {
      const v = cells[indices[i + 1]];
      if (!/^\d+$/.test(v) || !Number.isSafeInteger(+v)) throw Error(`Invalid ${key}=${v} at tick ${tick}`);
      series[i].push(+v);
    });
    if (!perTick) {
      const [size, candidates, checks, recomputes] = series;
      if (checks[count] > size[count] || candidates[count] > size[count] || recomputes[count] > checks[count]) {
        throw Error(`Inconsistent query counters in ${file} at tick ${tick}`);
      }
      const expected = (cells[reason] === 'active' || cells[reason] === 'baseline') ? candidates[count] : size[count];
      if (reason >= 0 && checks[count] !== expected) {
        throw Error(`Unexpected check count in ${file} at tick ${tick}`);
      }
      if (checks[count] < size[count]) reducedChecks++;
      if (reason >= 0) reasons[cells[reason]] = 1 + (reasons[cells[reason]] ?? 0);
    }
    count++;
  }
  if (perTick && count !== end - start) throw Error(`Only ${count} ticks found in ${file}`);
  const details = perTick ? {} : { reducedChecks, reasons };
  return { count, ...details, ...Object.fromEntries(keys.map((k, i) => [k, stats(series[i])])) };
}

export function stats(values) {
  if (values.length === 0) return null;
  values.sort((a, b) => a - b);
  const total = values.reduce((s, n) => s + n, 0);
  const nth = p => values[Math.ceil(p * values.length) - 1];
  return { total, mean: total / values.length, p50: nth(.50), p95: nth(.95), p99: nth(.99) };
}

export function report(dir, { warmup, ticks, scene, mode, yielded, trace }) {
  if (mode === 'without') return { diagnostics: 'not-installed' };
  const start = warmup + 1;
  const end = start + ticks;
  const result = {
    start, endExclusive: end,
    ticks: columns(join(dir, 'fpu-ticks.csv'), ['msptNanos', 'usedBytes'], start, end, true)
  };
  const csv = join(dir, 'fpu-queries.csv');
  if (mode === 'off' || yielded) {
    if (existsSync(csv) && readFileSync(csv, 'utf8').trim().includes('\n')) {
      throw Error(`Unexpected query hook in ${dir}`);
    }
    result.diagnostics = mode === 'off' ? 'disabled' : 'bypassed';
    return result;
  }
  result.queries = existsSync(csv)
    ? columns(csv, ['size', 'candidates', 'checks', 'recomputes'], start, end)
    : { count: 0 };
  if (scene !== 'moving' && result.queries.count === 0) throw Error(`No updates in ${dir}`);
  if (scene === 'moving' && result.queries.count !== 0) throw Error(`Unexpected block updates in ${dir}`);
  if (trace && result.queries.count && !existsSync(join(dir, 'fpu-trace.csv'))) {
    throw Error(`Missing trace in ${dir}`);
  }
  return result;
}
