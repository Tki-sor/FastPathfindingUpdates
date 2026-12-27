import { strict as assert } from 'node:assert';

// Hold only the next console command. The two isolated game servers continue
// to tick normally, with their own clocks and RNGs. Neither server is frozen.
export class PairGate {
  #pending;
  #problem;
  arrive(group,phase,start,stop) {
    if (this.#problem) return stop(this.#problem);
    const first=this.#pending;
    if (!first) {
      this.#pending={group,phase,start,stop};
      return;
    }
    this.#pending=undefined;
    if (first.phase!==phase || first.group===group) {
      this.#problem='Paired phase mismatch';
      first.stop(this.#problem);
      stop(this.#problem);
      return;
    }
    first.start();
    start();
  }
  abort(reason) {
    this.#problem??=String(reason);
    const first=this.#pending;
    this.#pending=undefined;
    if (first) first.stop(this.#problem);
  }
}

// The intervening tick, acknowledgement and command gaps are never counted
// as overlap. A pulse can intersect zero, one, or multiple opposite pulses.
export function overlapMs(left,right) {
  for (const windows of [left,right]) {
    assert(windows.length);
    let until=0;
    for (const [begin,end] of windows) {
      assert(begin>=until && end>begin && Number.isFinite(end));
      until=end;
    }
  }
  let i=0,j=0,overlap=0;
  while(i<left.length && j<right.length) {
    const a=left[i],b=right[j];
    overlap+=Math.max(0,Math.min(a[1],b[1])-Math.max(a[0],b[0]));
    if (a[1]<=b[1]) i++;
    else j++;
  }
  return overlap;
}

/**
 * Describe whole pairs, never individual ticks as independent trials.
 * The range obtained by removing one pair at a time is a sensitivity
 * check, not a confidence interval. Preserve both launch orders.
 */
export function pairedSpread(observations) {
  assert(observations.length);
  let baseline=0,active=0;
  const groups=new Map(),ratios=[];
  const change=(a,b)=>(b/a-1)*100;
  for (const item of observations) {
    const {before,after,first}=item;
    assert(Number.isFinite(before) && before>0 && Number.isFinite(after) && after>0);
    assert(['vanilla','loader','fabric','active'].includes(first));
    const group=groups.get(first)??{pairs:0,faster:0,baseline:0,active:0};
    group.pairs++;
    if (after<before) group.faster++;
    group.baseline+=before;
    group.active+=after;
    groups.set(first,group);
    baseline+=before;
    active+=after;
    ratios.push(change(before,after));
  }
  const span=values=>({min:Math.min(...values),max:Math.max(...values)});
  ratios.sort((a,b)=>a-b);
  const count=ratios.length;
  return {
    pairPercent:{...span(ratios),median:(ratios[(count-1)>>1]+ratios[count>>1])/2},
    leaveOneOutPercent:count===1?null:span(observations.map(r=>change(baseline-r.before,active-r.after))),
    firstLaunched:Object.fromEntries([...groups].map(([name,g])=>[name,{
      pairs:g.pairs,faster:g.faster,wallChange:change(g.baseline,g.active)
    }]))
  };
}
