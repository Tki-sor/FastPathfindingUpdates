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
