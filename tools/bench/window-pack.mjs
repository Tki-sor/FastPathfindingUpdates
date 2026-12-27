// Supplemental 20 TPS measurement on 1.20.1 using its own timing history.
import {strict as assert} from 'node:assert';
import {join} from 'node:path';
import {readFileSync,writeFileSync} from 'node:fs';
import {scenes} from './scenes.mjs';
import {stride} from './history.mjs';

export function windowPack(folder,cfg) {
  assert.equal(cfg.mc,'1.20.1');
  assert(['split','array'].includes(cfg.scene));
  const {centers,villagers,pistons,rows=1}=scenes[cfg.scene];
  const fn=(id,lines)=>writeFileSync(join(folder,id+'.mcfunction'),lines.join('\n')+'\n');
  assert(readFileSync(join(folder,'off.mcfunction'),'utf8').includes('FPU_INVALID_PISTON'));
  const loaded=centers.flatMap(x=>[-24,-8,8,24].flatMap(dx=>[-24,-8,8,24].map(z=>'if loaded '+(x+dx)+' 100 '+z))).join(' ');
  const census=centers.map((x,i)=>'execute store result score #v'+i+' fpubench run execute if entity @e[type=minecraft:villager,x='+(x-32)+',y=98,z=-32,dx=63,dy=15,dz=63]');
  const population=centers.map((_,i)=>'if score #v'+i+' fpubench matches '+villagers).join(' ');
  const check=[...census,...centers.map((_,i)=>'execute unless score #v'+i+' fpubench matches '+villagers+' run say PORT_INVALID_POPULATION_'+i),
    'execute if entity @e[type=minecraft:villager,nbt={NoAI:1b}] run say PORT_INVALID_AI'];
  const test=[];
  for (let n=0;n<pistons;n++) for (let r=0;r<rows;r++)
    test.push('execute unless block '+(n-Math.floor(pistons/2))+' 99 '+(r-Math.floor(rows/2))+' minecraft:sticky_piston[facing=up,extended=false] run say PORT_INVALID_RIG');
  fn('load',['# A new JVM loads the saved unpowered rig. The controller starts the trial.']);
  fn('trial',[...centers.map(x=>'forceload add '+(x-32)+' -32 '+(x+31)+' 31'),
    'scoreboard players set #stable fpubench 0','schedule function fpu_bench:ready 20t replace']);
  fn('ready',[...census,'scoreboard players set #pass fpubench 0',
    'execute '+loaded+' '+population+' run scoreboard players set #pass fpubench 1',
    'execute if score #pass fpubench matches 1 run scoreboard players add #stable fpubench 1',
    'execute unless score #pass fpubench matches 1 run scoreboard players set #stable fpubench 0',
    'execute if score #stable fpubench matches 3 run function fpu_bench:armed',
    'execute unless score #stable fpubench matches 3 run schedule function fpu_bench:ready 5t replace']);
  fn('armed',[...check,...test,'say PORT_RIG '+centers.length*villagers+' '+pistons*rows,'say PORT_READY']);
  fn('run',['schedule function fpu_bench:on 20t replace','schedule function fpu_bench:warm '+cfg.warmup+'t replace']);
  fn('warm',[...check,'say PORT_WARM']);
  fn('go',['schedule function fpu_bench:begin 2t replace']);
  timingFunctions(fn,cfg.ticks,'begin');
  fn('finish',[...check,'say PORT_FINISH']);
}

export function timingFunctions(fn,ticks,first) {
  const parts=ticks/stride;
  assert(Number.isInteger(parts) && parts>0);
  fn(first,['scoreboard players set #part fpubench 0',
    'execute store result score #last fpubench run time query gametime','say FPU_TICKS_BEGIN',
    'schedule function fpu_bench:sample '+stride+'t replace']);
  fn('sample',[
    'execute store result score #now fpubench run time query gametime',
    'scoreboard players operation #gap fpubench = #now fpubench',
    'scoreboard players operation #gap fpubench -= #last fpubench',
    'execute unless score #gap fpubench matches '+stride+' run say '+(first==='begin'?'PORT':'FPU')+'_INVALID_INTERVAL',
    'scoreboard players operation #last fpubench = #now fpubench',
    'scoreboard players add #part fpubench 1',
    'execute if score #part fpubench matches '+parts+' run say FPU_TICKS_END',
    'execute unless score #part fpubench matches '+parts+' run say FPU_TICKS_SAMPLE',
    'execute unless score #part fpubench matches '+parts+' run schedule function fpu_bench:sample '+stride+'t replace'
  ]);
}
