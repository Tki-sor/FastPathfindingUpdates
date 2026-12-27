// Diagnostic data only. The uninstrumented reports reject these launches.
import {strict as assert} from 'node:assert';
import {createHash} from 'node:crypto';
import * as fs from 'node:fs';
import {join} from 'node:path';
import {gzipSync} from 'node:zlib';
import {threadMetrics} from './thread-metrics.mjs';

const [input,output]=process.argv.slice(2);
assert(input && output && !fs.existsSync(output),'Specify a completed diagnostic run and a new output directory');
const read=p=>fs.readFileSync(join(input,p),'utf8');
const digest=p=>createHash('sha256').update(fs.readFileSync(join(input,p))).digest('hex');
const config=JSON.parse(read('config.json'));
assert.equal(config.plan,false);
const data=read('runs.ndjson').trim().split(/\r?\n/).map(line=>JSON.parse(line));
const summary=[],raw=new Map();
let cursor=0;
for(const cfg of config.configs) {
  assert(['meter','jfr'].includes(cfg.profile));
  assert(!cfg.simultaneous);
  assert(cfg.args.includes(cfg.profile==='meter'?'-javaagent:thread-meter.jar':'-XX:FlightRecorderOptions=stackdepth=96'));
  for(let pair=1;pair<=cfg.pairs;pair++) for(const group of pair%2?cfg.groupOrder:cfg.groupOrder.toReversed()) {
    const row=data[cursor++];
    const name=[cfg.target,pair,group].join('-');
    const installed=!['loader','vanilla'].includes(group);
    assert.deepEqual([row.target,row.pair,row.group,row.mode],[cfg.target,pair,group,cfg.mode]);
    assert.equal(row.worldSha256,cfg.worldSha256);
    assert.equal(row.consoleSha256,digest(join(name,'console.log')));
    assert.equal(row.fpuSha256,installed?cfg.fpuSha256:null);
    if(installed) assert.equal(row.fpuSha256,digest(join(name,'mods',cfg.jar)));
    const consoleText=read(join(name,'console.log'));
    assert.equal(consoleText.includes('mode=ACTIVE stats=false'),installed);
    for(const marker of ['PORT_READY','PORT_FINISH','Starting Minecraft server on 127.0.0.1:0','Stopping server'])
      assert(consoleText.includes(marker),name+' missing '+marker);
    assert(!/PORT_INVALID|FPU_INVALID|shadow mismatch|Exception in server tick loop/.test(consoleText));
    const record={name,mode:cfg.mode,profile:cfg.profile,worldSha256:cfg.worldSha256,
      fpuSha256:row.fpuSha256,switches:row.switches??[],consoleSha256:row.consoleSha256};
    if(cfg.profile==='meter') {
      const path=join(name,'thread-meter.csv');
      assert.equal(digest(join(name,'thread-meter.jar')),cfg.meterSha256);
      assert.deepEqual(row.metrics,threadMetrics(join(input,path),cfg));
      const {cpuMs,wallMs,bytes}=row.metrics;
      const work=cfg.mode==='sprint'?cfg.ticks:cfg.samples*cfg.changes;
      Object.assign(record,{cpuMs,wallMs,bytes,work,nsPerUnit:cpuMs*1e6/work,bytesPerUnit:bytes/work});
      raw.set(name+'.csv.gz',gzipSync(read(path)));
    } else record.recordingSha256=digest(join(name,'ticks.jfr'));
    summary.push(record);
  }
}
assert.equal(cursor,data.length);
fs.mkdirSync(output,{recursive:true});
for(const [name,content] of raw) fs.writeFileSync(join(output,name),content);
fs.writeFileSync(join(output,'summary.json'),JSON.stringify({purpose:'Diagnostics only. JVM instrumentation enabled. Do not pool with production measurements.',config,summary},null,2)+'\n');
console.log('Verified',data.length,'instrumented launches in',input);
