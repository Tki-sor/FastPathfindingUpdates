import { strict as assert } from 'node:assert';
import { readFileSync } from 'node:fs';

// Deliberately separate from the uninstrumented benchmark. Read only exact
// phase boundaries logged synchronously by the server's own thread.
export function threadMetrics(path,cfg) {
  const [header,...lines] = readFileSync(path,'utf8').trim().split(/\r?\n/);
  assert.equal(header,'marker,serverThread,threadId,elapsedNanos,cpuNanos,allocatedBytes');
  const pulse=cfg.mode==='pulse';
  const count=pulse?cfg.pulseWarmup+cfg.samples:2;
  assert.equal(lines.length,2*count,'Unexpected number of thread-meter events');
  let thread;
  const events=lines.map((line,i)=>{
    const [kind,server,id,wall,cpu,bytes]=line.split(',');
    thread??=id;
    assert.equal(kind,(pulse?['begin','end']:['sprint','complete'])[i%2]);
    assert.equal(server,'true','Asynchronous logging, CPU values are invalid');
    assert.equal(id,thread);
    return [BigInt(wall),BigInt(cpu),BigInt(bytes)];
  });
  const samples=[];
  for(let i=0;i<events.length;i+=2) {
    const [nanos,cpuNanos,allocated]=events[i+1].map((v,j)=>Number(v-events[i][j]));
    assert(nanos>0 && cpuNanos>=0 && allocated>=0);
    samples.push({wallMs:nanos/1e6,cpuMs:cpuNanos/1e6,allocated});
  }
  const measured=samples.slice(pulse?cfg.pulseWarmup:1);
  const sum=key=>measured.reduce((a,b)=>a+b[key],0);
  assert(sum('cpuMs')>0 && sum('allocated')>0);
  return {wallMs:sum('wallMs'),cpuMs:sum('cpuMs'),bytes:sum('allocated'),samples};
}
