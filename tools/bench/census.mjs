// node tools/bench/census.mjs .servers/duel06f .servers/duel06fmore
// Offline only. UUIDs are compared in memory and never included in the report.
import assert from 'node:assert/strict';
import {lstatSync,readFileSync,readdirSync} from 'node:fs';
import {join} from 'node:path';
import {inflateSync} from 'node:zlib';
import {levelTime,sha,worldHash} from './instrument-report.mjs';
import {sprintData} from './sprint-data.mjs';
import {scenes} from './scenes.mjs';

// Bounded NBT reader for the small entity chunks in the two test worlds.
function entities(bytes) {
  let i=0,budget=100000;
  function take(n) {
    assert(n>=0 && i+n<=bytes.length,'Truncated entity NBT');
    i+=n;
    return i-n;
  }
  const byte=()=>bytes.readUInt8(take(1));
  function string() {
    const length=bytes.readUInt16BE(take(2));
    const start=take(length);
    return bytes.toString('utf8',start,i);
  }
  const number=[null,'readInt8','readInt16BE','readInt32BE','readBigInt64BE','readFloatBE','readDoubleBE'];
  function tag(type,depth=0) {
    assert(depth<=40 && --budget>=0 && type>=1 && type<=12,'Invalid entity NBT');
    if(type<=6) return bytes[number[type]](take([0,1,2,4,8,4,8][type]));
    if(type===8) return string();
    if(type===10) {
      const result=Object.create(null);
      for(let kind; (kind=byte())!==0;) {
        const key=string();
        assert(!Object.hasOwn(result,key),'Repeated NBT field');
        result[key]=tag(kind,depth+1);
      }
      return result;
    }
    const child=type===9?byte():0;
    const n=bytes.readInt32BE(take(4));
    assert(n>=0 && n<=bytes.length);
    if(type===9) {
      assert(n<=budget);
      return Array.from({length:n},()=>tag(child,depth+1));
    }
    const offset=take(n*({7:1,11:4,12:8})[type]);
    if(type===11 && n===4) return bytes.subarray(offset,i);
  }
  assert.equal(byte(),10);
  string();
  const root=tag(10);
  assert(i===bytes.length && Array.isArray(root.Entities));
  return root.Entities;
}

function* region(bytes) {
  assert(bytes.length>=8192 && bytes.length%4096===0);
  let remaining=32*1024*1024;
  for(let slot=0;slot<4096;slot+=4) {
    const base=bytes.readUIntBE(slot,3)*4096,sectors=bytes[slot+3];
    if(!base && !sectors) continue;
    assert(base>=8192 && sectors>0 && base+sectors*4096<=bytes.length);
    const size=bytes.readUInt32BE(base);
    assert(size>1 && size+4<=sectors*4096 && bytes[base+4]===2,'Expected an inline zlib chunk');
    const chunk=inflateSync(bytes.subarray(base+5,base+4+size),{maxOutputLength:4*1024*1024});
    remaining-=chunk.length;
    assert(remaining>=0);
    yield* entities(chunk);
  }
}

function census(dir,scene) {
  const {centers,villagers,cows}=scenes[scene];
  const type=cows?'minecraft:cow':'minecraft:villager';
  const ids=new Set(),files=[];
  const counts={rooms:centers.map(()=>0),ai:0,homes:0,jobs:0,cartographers:0};
  let time,remaining=128*1024*1024;
  function visit(path) {
    const file=join(dir,path),stat=lstatSync(file);
    assert(!stat.isSymbolicLink() && path.split('/').length<=24);
    if(stat.isDirectory()) {
      for(const child of readdirSync(file).sort()) visit(path?path+'/'+child:child);
      return;
    }
    remaining-=stat.size;
    assert(stat.isFile() && remaining>=0 && stat.size<=16*1024*1024);
    const data=readFileSync(file);
    files.push([path,sha(data)]);
    if(path==='level.dat') time=levelTime(data);
    if(!/^dimensions\/minecraft\/overworld\/entities\/r\.-?\d+\.-?\d+\.mca$/.test(path)) return;
    for(const e of region(data)) {
      assert(e.id===type && Buffer.isBuffer(e.UUID));
      const key=e.UUID.toString('hex');
      assert(!ids.has(key),'Repeated member');
      ids.add(key);
      assert((e.NoAI??0)===0 && Number.isFinite(e.Health) && e.Health>0 && (e.DeathTime??0)===0,'Inactive member');
      assert(Array.isArray(e.Pos) && e.Pos.length===3 && e.Pos.every(Number.isFinite),'Invalid position');
      const [x,y,z]=e.Pos;
      const room=centers.findIndex(cx=>x>=cx-32 && x<cx+32);
      assert(room>=0 && y>=98 && y<114 && z>=-32 && z<32,'Outside the test area');
      counts.rooms[room]++;
      counts.ai++;
      if(e.Brain?.memories?.['minecraft:home']) counts.homes++;
      if(e.Brain?.memories?.['minecraft:job_site']) counts.jobs++;
      if(e.VillagerData?.profession==='minecraft:cartographer') counts.cartographers++;
    }
  }
  visit('');
  assert(Number.isSafeInteger(time) && counts.rooms.every(n=>n===(villagers??cows)),'Incomplete world');
  return {ids,report:{worldSha256:worldHash(files),time,...counts}};
}

function audit(dir,index,continuation) {
  const {cfg,rows,source}=sprintData(dir,continuation);
  const {warmup,ticks,pairs}=cfg;
  assert(cfg.version==='26.4.1' && [warmup,ticks,pairs].every(n=>Number.isSafeInteger(n) && n>0));
  assert.equal(cfg.modes.length,2);
  assert(cfg.modes.includes('active') && cfg.modes.some(m=>m==='vanilla'||m==='fabric'));
  assert(cfg.scenes.length>0 && new Set(cfg.scenes).size===cfg.scenes.length);
  assert.equal(rows.length,cfg.scenes.length*2*pairs);
  const results=cfg.scenes.map(scene=>{
    assert(Object.hasOwn(scenes,scene));
    const initial=census(join(source(scene),'initial-'+scene),scene);
    assert.equal(initial.report.worldSha256,cfg.worlds[scene]);
    const trials=[];
    for(let pair=1;pair<=pairs;pair++) for(const mode of pair%2?cfg.modes:cfg.modes.toReversed()) {
      const row=rows.find(r=>r.scene===scene && r.pair===pair && r.mode===mode);
      assert(row && row.warmup.ticks===warmup && row.ticks.ticks===ticks);
      const {ids,report}=census(join(source(scene),'runtime-'+mode,[scene,pair,mode].join('-')),scene);
      assert(ids.size===initial.ids.size && [...ids].every(id=>initial.ids.has(id)),'Entity set changed');
      const delta=report.time-initial.report.time;
      // Includes startup, alignment waits, rig checks, and shutdown.
      const extraTicks=delta-warmup-ticks;
      assert(extraTicks>=0);
      trials.push({pair,mode,...report,matched:ids.size,delta,extraTicks});
    }
    return {scene,initial:initial.report,trials};
  });
  return {batch:index+1,warmup,ticks,results};
}

const dirs=process.argv.slice(2);
assert(dirs.length,'Supply one or more completed 26.4.1 sprint directories');
const continued=dirs.indexOf('--continuation');
assert(continued===-1 || (continued===1 && dirs.length===3));
const batches=continued<0?dirs.map((dir,i)=>audit(dir,i)):[audit(dirs[0],0,dirs[2])];
console.log(JSON.stringify({batches},null,2));
