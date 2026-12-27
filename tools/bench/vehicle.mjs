// A single mounted villager in an otherwise ordinary world is enough to
// exercise passenger admission and roster invalidation for the entire set.
import { strict as assert } from 'node:assert';

const rider='@e[tag=fpu_rider,limit=1]';
const cart='@e[tag=fpu_cart,limit=1]';
const boat='@e[tag=fpu_boat,limit=1]';
const requireSeat=(name,vehicle)=>[
  'execute as '+vehicle+' on passengers if entity @s[tag=fpu_rider] run say FPU_SEAT_'+name
];

export function addPassenger(build,fn,x) {
  // Remove the normal spawn for this single villager at its source. Mounting
  // is explicit, with no AI or movement flags changed.
  build.push('summon minecraft:villager '+x+' 101 8 {PersistenceRequired:1b,Tags:["fpu_rider"]}',
    'summon minecraft:minecart '+x+' 101 8 {Tags:["fpu_cart"]}',
    'ride '+rider+' mount '+cart,...requireSeat('INITIAL',cart));
  const toggle=['stone_slab[type=top]','stone'].map(s=>'setblock '+(x+10)+' 100 6 minecraft:'+s);
  fn('transition',[
    ...requireSeat('BEFORE',cart),...toggle,
    'ride '+rider+' dismount',
    'summon minecraft:oak_boat '+(x-4)+' 101 8 {Tags:["fpu_boat"]}',
    'ride '+rider+' mount '+boat,...requireSeat('BOAT',boat),...toggle,
    'schedule function fpu_monsters:restore 2t'
  ]);
  fn('restore',[
    'ride '+rider+' dismount','kill '+boat,'ride '+rider+' mount '+cart,
    ...requireSeat('AFTER',cart),...toggle,'function fpu_monsters:finish'
  ]);
}

export function passengerSummary(lines,mode,size,messages) {
  assert(['active','shadow'].includes(mode));
  for(const name of ['INITIAL','BEFORE','BOAT','AFTER'])
    assert.equal(messages.filter(line=>line.endsWith('FPU_SEAT_'+name)).length,1,'Unverified seat '+name);
  assert.equal(lines.length,6,'Missing same-tick vehicle transition');
  const records=lines.map(line=>{
    const [tick,n,c,k,h,,,,,,reason,,x,y,z,serial,roster,,reused,plan,column]=line.split(',');
    assert.equal(+n,size);
    assert.equal(+y,100);
    assert.equal(+z,6);
    assert.equal(+k,mode==='active'?+c:size);
    assert(+h>=0 && +h<=+c && +c<=size);
    return {tick:+tick,x:+x,serial:+serial,reason,candidates:+c,checks:+k,hits:+h,
      rosterReused:+roster,indexReused:+reused,planReused:+plan,columnPlan:+column};
  });
  const first=records[0];
  for (const [i,r] of records.entries()) {
    assert.equal(r.tick,first.tick+(i<4?0:2));
    assert.equal(r.x,first.x);
    if (i) assert(r.serial>records[i-1].serial);
  }
  for(const index of [1,5]) {
    assert.equal(records[index].reason,mode);
    assert(records[index].candidates<size);
  }
  // Two checks are in the same game tick and column as the valid cart plan.
  for (const i of [2,3]) {
    const r=records[i];
    assert.equal(r.reason,i===2 || mode==='shadow'?'passenger':'bypass');
    assert.equal(r.candidates,size);
    assert.equal(r.checks,size);
    assert.equal(r.rosterReused+r.indexReused+r.planReused+r.columnPlan,0);
  }
  return records;
}
