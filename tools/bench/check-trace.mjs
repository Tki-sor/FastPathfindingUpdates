import { createReadStream } from 'node:fs';
import { join } from 'node:path';
import { createInterface } from 'node:readline';

// Both rows are appended under the same lock, in completion order (also for
// reentrant updates). A navigation shared by two distinct members is valid.
async function* records(file) {
  const reader = createInterface({ input: createReadStream(file), crlfDelay: Infinity });
  for await (const row of reader) yield row.split(',');
}

for (const dir of process.argv.slice(2)) {
  const queries = records(join(dir, 'fpu-queries.csv'));
  const trace = records(join(dir, 'fpu-trace.csv'));
  const columns = (await queries.next()).value;
  const names = (await trace.next()).value;
  if (!names || names.join(',') !== 'world,query,tick,checksInOrder') throw Error('Unexpected trace header');
  let count = 0;
  let checks = 0;
  let recomputes = 0;
  for await (const query of queries) {
    const q = Object.fromEntries(columns.map((name, i) => [name, query[i]]));
    const [world, serial, tick, ids] = (await trace.next()).value ?? [];
    if (world !== q.world || serial !== q.query || tick !== q.tick || ids === undefined) {
      throw Error(`Trace differs at query ${q.query} in ${dir}`);
    }
    const members = new Set();
    let hits = 0;
    for (const entry of ids.trim() ? ids.trim().split(' ') : []) {
      const match = /^(-?\d+@-?\d+)\/(-?\d+)([+-])$/.exec(entry);
      if (!match) throw Error(`Malformed trace entry ${entry} at query ${serial}`);
      const identity = match[1].split('@')[1];
      if (members.has(identity)) throw Error(`Repeated identity hash at query ${serial}, check for duplicates or hash collisions`);
      members.add(identity);
      if (match[3] === '+') hits++;
    }
    if (members.size !== Number(q.checks) || hits !== Number(q.recomputes) || q.reason === 'mismatch') {
      throw Error(`Invalid trace counters at query ${serial}`);
    }
    count++;
    checks += members.size;
    recomputes += hits;
  }
  if (!count || !(await trace.next()).done) throw Error(`Dangling or empty trace in ${dir}`);
  console.log(JSON.stringify({ dir, count, checks, recomputes }));
}
