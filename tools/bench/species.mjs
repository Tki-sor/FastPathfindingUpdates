// Validate the link between the original membership, ordered plan and live
// predicate. Use fully qualified runtime classes, independent of coordinates.
import {strict as assert} from 'node:assert';

export function speciesTable(arenas) {
  return arenas.map(({mob,type,navigation})=>({
    mob,type,navigation,checks:0,planned:0,hits:0,indexedHits:0,observed:0
  }));
}

export function addSpecies(table,field,{count,checks,candidates,hits,mode,reason}) {
  const seen=new Set();
  let k=0,c=0,r=0;
  assert.equal(typeof field,'string');
  for(const token of field?field.split(' '):[]) {
    const m=/^([\w.$]+)@([\w.$]+)=(\d+)\/(\d+)\/(\d+)$/.exec(token);
    assert(m,'Malformed species record '+token);
    const row=table.find(x=>x.type===m[1] && x.navigation===m[2]);
    assert(row && !seen.has(row),'Unexpected or repeated mob/navigation combination '+token);
    seen.add(row);
    const checked=+m[3],planned=+m[4],matched=+m[5];
    assert(checked>0 && checked<=count && planned<=checked && matched<=planned,token);
    if(mode==='shadow') assert.equal(checked,count,token);
    else assert.equal(checked,planned,token);
    row.checks+=checked;
    row.planned+=planned;
    row.hits+=matched;
    if (reason===mode) row.indexedHits+=matched;
    row.observed++;
    k+=checked;
    c+=planned;
    r+=matched;
  }
  assert.equal(k,checks,'Species checks');
  assert.equal(c,candidates,'Species candidates');
  assert.equal(r,hits,'Species hits');
  if(mode==='shadow') assert.equal(seen.size,table.length,'Incomplete shadow roster');
}
