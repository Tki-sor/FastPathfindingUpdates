// Extra evidence for ports.mjs. Keep old archives distinguishable from
// trials that checked every piston and the recurring schedule.
import {strict as assert} from 'node:assert';
import {appendFileSync} from 'node:fs';
import {join} from 'node:path';
import {scenes} from './scenes.mjs';

export const versions = {
  '1.20.1':[17,'1.20.1-47.4.10'], '1.21.1':[21,'21.1.268'],
  '26.1.2':[25,'26.1.2.130'], '26.4.1':[25,'26.4.1.0-beta'], '26.4':[25,'26.4.0.34-beta']
};

export function rigChecks(scene) {
  const {pistons,rows=1,centers,villagers}=scenes[scene];
  const tests=[];
  for (let n=0;n<pistons;n++) for (let r=0;r<rows;r++)
    tests.push('execute unless block '+(n-Math.floor(pistons/2))+' 99 '+(r-Math.floor(rows/2))+' minecraft:sticky_piston[facing=up,extended=false] run say PORT_INVALID_RIG');
  tests.push('say PORT_RIG '+centers.length*villagers+' '+pistons*rows);
  return tests;
}

export function cycleChecks(folder,scene) {
  // Each completed on/off cycle contributes exactly one increment. Elapsed
  // game ticks include the wait for the other JVM and the finish command.
  // Ignore a partial cycle at the two ends of the interval.
  const period=2*scenes[scene].interval;
  assert(Number.isSafeInteger(period) && period>0);
  appendFileSync(join(folder,'off.mcfunction'),'scoreboard players add #cycles fpubench 1\n');
  return {
    start:['scoreboard players set #cycles fpubench 0',
      'execute store result score #since fpubench run time query gametime'],
    finish:[
      'execute store result score #elapsed fpubench run time query gametime',
      'scoreboard players operation #elapsed fpubench -= #since fpubench',
      'scoreboard players set #period fpubench '+period,
      'scoreboard players operation #cycles fpubench *= #period fpubench',
      'scoreboard players operation #elapsed fpubench -= #cycles fpubench',
      'execute unless score #elapsed fpubench matches -'+period+'..'+period+' run say PORT_INVALID_CYCLES',
      'execute if score #elapsed fpubench matches -'+period+'..'+period+' run say PORT_CYCLES_OK'
    ]
  };
}

export function verifyPortMarkers(cfg,row) {
  const {mc,loader,mode}=cfg;
  const lines=row.messages;
  const only=end=>assert.equal(lines.filter(l=>l.endsWith(end)).length,1,end);
  assert.deepEqual(lines.map(line=>/Starting minecraft server version (\S+)\s*$/i.exec(line)?.[1]).filter(Boolean),[mc]);
  assert(!lines.some(line=>/PORT_INVALID|FPU_INVALID|shadow mismatch/.test(line)));
  only('Starting Minecraft server on 127.0.0.1:0');
  only('Stopping server');
  only('PORT_READY');
  only('PORT_FINISH');
  only(cfg.scene==='array'?'PORT_RIG 288 256':'PORT_RIG 96 12');
  if (mode!=='pulse') only('PORT_CYCLES_OK');
  const loaded=lines.filter(l=>/with Fabric Loader|Forge mod loading, version/.test(l));
  if (row.group==='vanilla') assert.deepEqual(loaded,[]);
  else {
    assert.equal(loaded.length,1);
    if (loader==='fabric') only('Loading Minecraft '+mc+' with Fabric Loader 0.20.1');
    else if (loader==='forge') only('Forge mod loading, version 47.4.10, for MC 1.20.1 with MCP 20230612.114412');
    else only('NeoForge mod loading, version '+versions[mc][1]+', for MC '+mc);
  }
  if (row.group==='active') {
    assert(lines.some(l=>l.includes('[FPU] '+cfg.target+' mode=ACTIVE stats=false')));
    assert(lines.some(l=>l.includes('source=1 check=1 recompute=1 fast=true')));
  }
  if (['vanilla','loader'].includes(row.group)) assert(!lines.some(l=>l.includes('[FPU]')));
}
