// The game writes one entry after tickChildren at tickCount % 100, in ns.
// At the synchronous in-tick marker we see the preceding completed tick.
// Reconstruct using one consistent ring phase for the whole world. Ties are
// allowed inside a window. All other cells must be byte-for-byte unchanged.
import {strict as assert} from 'node:assert';
export const stride=40;

export function history(csv,ticks) {
  assert(ticks>=stride && ticks%stride===0);
  const rows=csv.trim().split(/\r?\n/);
  assert.equal(rows.length,1+ticks/stride,'Missing or extra time snapshot');
  const frames=rows.map((row,i)=>{
    const [marker,...values]=row.split(',');
    assert.equal(marker,i===0?'begin':i===rows.length-1?'end':'sample');
    assert.equal(values.length,100);
    assert(values.every(v=>/^\d+$/.test(v) && Number.isSafeInteger(+v) && +v>0));
    return values.map(Number);
  });
  let phases=Array.from({length:100},(_,i)=>i);
  for (let i=1;i<frames.length;i++) {
    const changed=[];
    for (let j=0;j<100;j++) if(frames[i-1][j]!==frames[i][j]) changed.push(j);
    // A whole identical 40-tick sequence is indistinguishable from a stale
    // duplicate, even if the other windows happen to identify the phase.
    assert(changed.length,'Repeated snapshot at window '+i);
    phases=phases.filter(phase=>{
      const start=(phase+(i-1)*stride)%100;
      return changed.every(j=>(j+100-start)%100<stride);
    });
    assert(phases.length,'Inconsistent time history at window '+i);
  }
  assert.equal(phases.length,1,'Ambiguous ring phase');
  const phase=phases[0];
  const times=Array.from({length:ticks},(_,i)=>frames[1+Math.floor(i/stride)][(i+phase)%100]);
  return {phase,times};
}

export function distribution(times) {
  const sorted=times.toSorted((a,b)=>a-b);
  const rank=q=>sorted[Math.ceil(q*sorted.length)-1]/1e6;
  const total=times.reduce((sum,t)=>sum+t,0);
  assert(times.length>0 && Number.isSafeInteger(total));
  return {ticks:times.length,totalNanos:total,meanMs:total/times.length/1e6,
    p50:rank(0.5),p95:rank(0.95),p99:rank(0.99),max:rank(1)};
}

// 50 ms is the nominal budget at 20 TPS. These counters describe
// individual completed ticks, not observed TPS or missed schedules.
export function pooledTicks(times) {
  let over50ms=0,over100ms=0,excessNanos=0;
  for(const n of times) {
    if (n>50_000_000) {
      over50ms++;
      excessNanos+=n-50_000_000;
    }
    if(n>100_000_000)over100ms++;
  }
  return {...distribution(times),over50ms,over100ms,excessOver50ms:excessNanos/1e6};
}

export function tickWindow(csv,ticks) {
  const {phase,times}=history(csv,ticks);
  return {phase,all:distribution(times),withoutMarkers:distribution(times.filter((_,i)=>i%stride!==0))};
}
