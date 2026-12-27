// Run from the root after: gradlew build auditPorts
// node tools/release-check.mjs --record  (publish the verified audit files)
// node tools/release-check.mjs           (check all shipped evidence and artifacts)
import { strict as assert } from 'node:assert';
import { createHash } from 'node:crypto';
import { gunzipSync } from 'node:zlib';
import * as fs from 'node:fs';
import { join } from 'node:path';
import { checkWindowArchive } from './bench/window-report.mjs';
import { hotMarkers } from './bench/markers.mjs';
import { passengerSummary } from './bench/vehicle.mjs';
import { speciesTable, addSpecies } from './bench/species.mjs';
const args=process.argv.slice(2);
assert(!args.length || (args.length===1 && args[0]==='--record'));
const record=!!args.length;
const read=path=>fs.readFileSync(path,'utf8').replace(/^\uFEFF/,'').replaceAll('\r','');
const json=path=>JSON.parse(read(path));
const digest=path=>createHash('sha256').update(fs.readFileSync(path)).digest('hex');
const write=(path,value)=>{
  if (record) fs.writeFileSync(path,value);
  else assert.equal(read(path),value,path);
};
const release=read('build.gradle').match(/^version\s*=\s*['"]([^'"]+)['"]/m)[1];
const root=join('evidence','build',release);
const targets=['1.20.1','1.21.1','26.1.2','26.4.1','26.4'].flatMap(mc=>[(mc==='1.20.1'?'forge':'neoforge')+'-'+mc,'fabric-'+mc]);
const jar=target=>'fastpathfindingupdates-'+target+'-'+release+'.jar';
const hashes=new Map(targets.map(t=>[t,digest(join('build','libs',jar(t)))]));
assert.equal(new Set(hashes.values()).size,targets.length);

function rows(path) {
  const [head,...lines]=read(path).trimEnd().split('\n');
  const cols=head.split(',');
  assert.equal(new Set(cols).size,cols.length,path);
  const rows=lines.map(row=>{
    const values=row.split(',');
    assert.equal(values.length,cols.length,path);
    return Object.fromEntries(cols.map((col,i)=>[col,values[i]]));
  });
  assert.deepEqual(rows.map(r=>r.target).sort(),targets.toSorted(),path);
  for (const row of rows) assert.equal(row.sha256,hashes.get(row.target),path+' mismatched '+row.target);
  return rows;
}
const reports={
  'loader-audit.csv': row=>{
    assert.equal(+row.fastQueryHooks,1);
    assert.equal(+row.queryHooks,5);
    assert.equal(+row.callbackWrites,2);
    assert(+row.mobs>=79);
    const [loader,game]=row.target.split('-');
    const suffix=game.startsWith('1.') && loader==='fabric'?'-fabric':'';
    const approved=read('versions/'+game+suffix+'-navigations.txt').trim().split('\n');
    assert.equal(+row.navigations,game.startsWith('1.')?10:12);
    assert.equal(new Set(approved).size,+row.navigations);
    assert.equal(approved.length,+row.navigations);
  },
  'gate-audit.csv':row=>{
    assert.equal(+row.gateHooks,4);
    for(const key of ['runOne','tryAll','sameTraversal','requirementsHook','originalFallback','duplicateRejected'])
      assert.equal(+row[key],1);
  },
  'shape-audit.csv':row=>{
    assert.equal(+row.pairs,8192);
    assert(+row.gridSame>0 && +row.gridDifferent>0 && +row.gridFallback>0);
    assert.equal(+row.gridSame + +row.gridDifferent + +row.gridFallback,+row.pairs);
    const limited=row.target.startsWith('fabric-26.');
    assert.equal(row.mode,limited?'gridOnly':'gridAndAccessor');
    assert.equal(+row.entryChecks,limited?0:8192);
  },
  'pending-check.csv':row=>{
    for(const key of ['original','fast','measured']) assert.equal(+row[key],2);
    assert.equal(+row.editChecks,6);
    assert.equal(+row.stackChecks,12);
    assert.equal(+row.repeatedInstallsRejected,6);
  },
  'mutation-negatives.csv':row=>{
    assert.equal(+row.repeatedInstallsRejected,4);
    const writes=Object.values(row).slice(2,-2).map(Number);
    assert(writes.every(x=>x>0));
    assert.equal(+row.missingWritesRejected,writes.reduce((a,b)=>a+b,0));
  }
};
const sources=new Map();
for(const [name,check] of Object.entries(reports)) {
  const path=join(record?'build':root,name);
  for(const row of rows(path)) check(row);
  sources.set(name,read(path));
}
if(record) fs.mkdirSync(root,{recursive:true});
for(const [name,data] of sources) write(join(root,name),data);
write('tools/loaders/links.csv',sources.get('loader-audit.csv'));
write('evidence/mutations/negatives.csv',sources.get('mutation-negatives.csv'));
const sums=targets.map(t=>hashes.get(t)+'  '+jar(t)+'\n').join('');
for(const path of ['evidence/build/SHA256SUMS',join(root,'SHA256SUMS')]) write(path,sums);
console.log('Verified',hashes.size,'artifacts and',sources.size,'matching runtime audits for',release);
if (record) process.exit(0);

const matrix=join('evidence','matrix-'+release);
for(const row of rows(join(matrix,'summary.csv'))) {
  assert(+row.shadowQueries>0 && +row.activeQueries>0 && +row.activeChecks<+row.activeSize);
  assert.equal(+row.defaultFiles,0);
  assert.equal(+row.defaultLinks,1);
  assert.equal(+row.togetherLinks,0);
}
const runs=json(join(matrix,'runs.json'));
assert.equal(runs.length,targets.length*6);
for (const target of targets) {
  const subset=runs.filter(r=>r.target===target);
  assert.deepEqual(subset.map(r=>r.mode).sort(),['active','control','default','shadow','together','vanilla']);
  for (const r of subset) {
    assert(r.ok);
    if(r.mode!=='control' && r.mode!=='vanilla') assert.equal(r.jars[jar(target)],hashes.get(target));
    if(r.mode==='default'||r.mode==='active') {
      for (const marker of hotMarkers(release,target.includes('-1.')))
        assert(r.messages.some(l=>l.includes('[FPU] '+marker)),target+' '+marker);
    }
    if (r.mode==='shadow'||r.mode==='active') {
      const data=gunzipSync(fs.readFileSync(join(matrix,target,r.mode,'queries.csv.gz'))).toString();
      const [columns,...values]=data.trim().split(/\r?\n/);
      assert(columns.endsWith(',columnPlan'));
      assert.equal(values.length,r.results.updates);
      for(const v of values) {
        const [,n,c,k,h,,,,,,reason]=v.split(',');
        assert(+n>=96 && +h<=+c && +c<=+n && reason!=='mismatch');
        assert.equal(+k,+(r.mode==='active'?c:n));
      }
    }
  }
}

const client=json('evidence/client-'+release+'.json');
assert(client.ok);
assert.equal(client.mod,jar('fabric-1.21.1'));
assert.equal(client.modSha256,hashes.get('fabric-1.21.1'));
for (const [suite,population] of [['monsters','hostile'],['mixed','mixed'],['specialized','specialized']]) {
  const dir=join('evidence',suite+'-'+release),cfg=json(join(dir,'summary.json'));
  assert.equal(cfg.modSha256,hashes.get('fabric-26.4.1'));
  assert.equal(cfg.population,population);
  assert.deepEqual(cfg.results.map(r=>r.mode),['shadow','active']);
  for (const trial of cfg.results) {
    const species=speciesTable(cfg.arenas),repeated=speciesTable(cfg.arenas);
    const [columns,...records]=gunzipSync(fs.readFileSync(join(dir,trial.mode+'.csv.gz'))).toString().trim().split(/\r?\n/);
    assert(columns.endsWith(',columnPlan,species'));
    assert.equal(records.length,cfg.arenas.length*(cfg.cycles*cfg.updatesPerPulse+cfg.repeatedPerColumn));
    let columnsSeen=0;
    for(const record of records) {
      const parts=record.split(','),[,n,c,k,h,,,,,,reason,,x,y,z]=parts;
      const column=+z===0 && cfg.arenas.some(a=>+x===a.x+9);
      assert.equal(+y,100);
      assert.equal(+n,cfg.count*cfg.arenas.length);
      if(column) columnsSeen+=+parts.at(-2);
      addSpecies(column?repeated:species,parts.at(-1),{
        count:cfg.count,checks:+k,candidates:+c,hits:+h,mode:trial.mode,reason
      });
    }
    assert.equal(columnsSeen,trial.repeated.columns);
    assert.deepEqual(repeated,trial.repeated.species);
    assert.deepEqual(species,trial.species);
    assert(species.every(s=>s.indexedHits>0));
    if(population==='specialized') {
      const [header,...lines]=gunzipSync(fs.readFileSync(join(dir,trial.mode+'-vehicle.csv.gz'))).toString().trim().split(/\r?\n/);
      assert.equal(header,columns);
      assert.deepEqual(passengerSummary(lines,trial.mode,cfg.arenas.length*cfg.count,trial.messages),trial.vehicle);
    }
  }
}
console.log('Verified 60 launch records, singleplayer, ten mob types and their per-query class counters');

const duel=json('evidence/duel-combined-'+release+'.json');
assert.equal(duel.fpuSha256,hashes.get('fabric-26.4.1'));
assert.deepEqual(duel.results.map(row=>row.scene).sort(),['array','split']);
for(const result of duel.results) {
  assert(result.rounds>=5 && result.trials.length===result.rounds);
  for(const side of ['baseline','active']) assert.equal(result[side+'Ms'],
    result.trials.reduce((s,t)=>s+t[side+'WallMs'],0));
  assert.equal(result.faster,result.trials.filter(t=>t.activeWallMs<t.baselineWallMs).length);
}
for(const name of ['ports','official']) {
  const base=join('evidence',name+'-'+release);
  const configs=json(join(base,'config.json')).configs;
  const pairs=json(join(base,'comparison.json')).comparisons;
  if (name==='ports') assert.deepEqual(configs.map(c=>c.target).sort(),targets.toSorted());
  for(const cfg of configs) {
    assert(!cfg.profile && cfg.release===release && cfg.aligned);
    assert.equal(cfg.reference,name==='ports'?'loader':'vanilla');
    assert.equal(cfg.fpuSha256,hashes.get(cfg.target));
    assert(!cfg.args.some(arg=>/^-Dfpu\.|^-javaagent:|^-XX:StartFlightRecording/.test(arg)));
    const series=pairs.filter(p=>p.target===cfg.target);
    assert.equal(series.length,cfg.pairs);
    for(const row of series) {
      assert.deepEqual(row.order,row.pair%2?cfg.groupOrder:cfg.groupOrder.toReversed());
      assert.equal(row.reference,cfg.reference);
      assert(row.window.overlapMs>=0);
      assert.equal(row.wallTimeChangePercent,(row.active.wallMs/row[cfg.reference].wallMs-1)*100);
    }
  }
}
console.log('Verified official-server and loader-only comparisons');

const windows=checkWindowArchive(join('evidence','window-'+release));
for(const cfg of windows) {
  assert.equal(cfg.fpuSha256,hashes.get(cfg.target));
  assert.equal(cfg.release,release);
  assert.equal(cfg.reference,'vanilla');
  assert(cfg.pairs>=3);
}
for(const scene of ['split','array'])
  assert(windows.some(cfg=>cfg.scene===scene && cfg.target==='fabric-1.20.1'));
console.log('Verified local 1.20.1 server timing windows and compressed raw samples');
