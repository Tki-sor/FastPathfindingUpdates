import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';

export const formats = { '1.20.1': 15, '1.21.1': 48, '26.1.2': 101, '26.4.1': 129, '26.4': 129 };
export const scenes = {
  split:  { centers: [0, 384], villagers: 48, pistons: 12, interval: 10 },
  large:  { centers: [0, 192, 384], villagers: 96, pistons: 12, interval: 10 },
  array:  { centers: [0, 192, 384], villagers: 96, pistons: 32, rows: 8, interval: 4 },
  dense:  { centers: [0], villagers: 96, pistons: 32, interval: 4 },
  moving: { centers: [0], cows: 96, pistons: 0 },
  small:  { centers: [0], villagers: 6, pistons: 1, interval: 60 }
};

// All generated blocks stay inside forced chunks. Piston heads raise the floor
// one block and retract, allowing villagers to continue to traverse the arena.
function village(x, scene) {
  const blocks = [
    `fill ${x - 24} 100 -24 ${x + 24} 103 24 minecraft:stone hollow`,
    `fill ${x - 23} 103 -23 ${x + 23} 103 23 minecraft:air`
  ];
  if (scene.villagers) {
    blocks.push(`setblock ${x} 101 7 minecraft:bell[attachment=floor]`);
    for (let i = 0; i < scene.villagers; i++) {
      const bx = x - 18 + 2 * (i % 19);
      const bz = -22 + 3 * Math.floor(i / 19);
      blocks.push(
        `setblock ${bx} 101 ${bz} minecraft:red_bed[facing=south,part=foot]`,
        `setblock ${bx} 101 ${bz + 1} minecraft:red_bed[facing=south,part=head]`,
        `setblock ${bx} 101 ${-bz} minecraft:cartography_table`
      );
    }
  }
  for (let i = 0; i < (scene.villagers ?? scene.cows); i++) {
    const mx = x - 15.5 + 2 * (i % 16);
    const mz = -4.5 + 2 * Math.floor(i / 16);
    blocks.push(`summon minecraft:${scene.cows ? 'cow' : 'villager'} ${mx} 101 ${mz}`);
  }
  return blocks;
}

export function writePack(world, { version, scene, warmup, ticks }) {
  const p = scenes[scene];
  const pack = join(world, 'datapacks', 'fpu_bench');
  const write = (path, content) => {
    const full = join(pack, path);
    mkdirSync(dirname(full), { recursive: true });
    writeFileSync(full, content + '\n');
  };
  const format = formats[version];
  const folder = version === '1.20.1' ? 'functions' : 'function';
  const fn = (name, lines) => write(`data/fpu_bench/${folder}/${name}.mcfunction`, lines.join('\n'));
  const range = format < 82 ? { pack_format: format } : { min_format: format, max_format: format };
  write('pack.mcmeta', JSON.stringify({ pack: { ...range, description: 'FPU server benchmark' } }));
  write(`data/minecraft/tags/${folder}/load.json`, JSON.stringify({ values: ['fpu_bench:load'] }));

  const modern = version.startsWith('26.');
  const mob = p.cows ? 'cow' : 'villager';
  const count = p.centers.length * (p.cows ?? p.villagers);
  const chunks = p.centers.map(x => `forceload add ${x - 32} -32 ${x + 31} 31`);
  const check = [
    `execute store result score #n fpubench run execute if entity @e[type=minecraft:${mob},y=98,dy=15,x=-32,dx=450,z=-32,dz=64]`,
    `execute unless score #n fpubench matches ${count} run say FPU_INVALID_COUNT`
  ];
  // The first launch only builds a saved world. Subsequent launches use its
  // persisted scoreboard and forced chunks. No wall-clock driven controls.
  fn('load', ['execute if score #ready fpubench matches 1 run function fpu_bench:trial']);
  fn('prepare', [
    'scoreboard objectives add fpubench dummy',
    `gamerule ${modern ? 'minecraft:spawn_mobs' : 'doMobSpawning'} false`,
    `gamerule ${modern ? 'minecraft:advance_weather' : 'doWeatherCycle'} false`,
    'weather clear', 'time set 1000',
    ...chunks,
    'schedule function fpu_bench:wait 20t'
  ]);
  const loaded = p.centers.flatMap(x =>
    [-24, -8, 8, 24].flatMap(dx => [-24, -8, 8, 24].map(z => `if loaded ${x + dx} 100 ${z}`))
  );
  fn('wait', [
    'schedule function fpu_bench:wait 20t',
    `execute ${loaded.join(' ')} run function fpu_bench:build`
  ]);
  const left = -Math.floor(p.pistons / 2);
  const right = left + p.pistons - 1;
  const front = -Math.floor((p.rows ?? 1)/2);
  const back = front + (p.rows ?? 1) - 1;
  const rig = p.pistons ? [
    `fill ${left} 99 ${front} ${right} 99 ${back} minecraft:sticky_piston[facing=up]`
  ] : [];
  fn('build', [
    'schedule clear fpu_bench:wait',
    ...p.centers.flatMap(x => village(x, p)), ...rig, ...check,
    ...(p.villagers ? p.centers.flatMap(x => [
      `execute unless block ${x - 18} 101 -21 minecraft:red_bed[part=head] run say FPU_INVALID_BED`,
      `execute unless block ${x - 18} 101 22 minecraft:cartography_table run say FPU_INVALID_WORKSTATION`
    ]) : []),
    'scoreboard players set #ready fpubench 1',
    'say FPU_BUILT'
  ]);
  const pulse = [];
  if (p.pistons) {
    pulse.push('schedule function fpu_bench:on 20t');
    fn('on', [
      `fill ${left} 98 ${front} ${right} 98 ${back} minecraft:redstone_block`,
      `schedule function fpu_bench:off ${p.interval}t`
    ]);
    fn('off', [
      `execute unless block ${left} 99 0 minecraft:sticky_piston[extended=true] run say FPU_INVALID_PISTON`,
      `fill ${left} 98 ${front} ${right} 98 ${back} minecraft:air`,
      `schedule function fpu_bench:on ${p.interval}t`
    ]);
  }
  fn('trial', [
    // Reassert tickets when a snapshot is shared across loaders. Forge may
    // use different persistent ticket data even for the vanilla command.
    ...chunks,
    ...pulse,
    `schedule function fpu_bench:start ${warmup}t`,
    `schedule function fpu_bench:finish ${warmup + ticks}t`
  ]);
  fn('start', [...check, 'say FPU_START']);
  fn('finish', [...check, 'say FPU_FINISH']);
}

export function properties(world, seed) {
  const flat = {
    biome: 'minecraft:plains', structure_overrides: [],
    layers: [
      { height: 1, block: 'minecraft:bedrock' },
      { height: 2, block: 'minecraft:dirt' },
      { height: 1, block: 'minecraft:grass_block' }
    ]
  };
  return [
    'server-ip=127.0.0.1', 'server-port=0', 'online-mode=true', 'white-list=true',
    'enable-rcon=false', 'enable-query=false', 'management-server-enabled=false',
    'pause-when-empty-seconds=-1', 'difficulty=peaceful', 'generate-structures=false',
    'view-distance=6', 'simulation-distance=6', 'level-type=minecraft:flat',
    `generator-settings=${JSON.stringify(flat)}`,
    `level-name=${world}`, `level-seed=${seed}`, ''
  ].join('\n');
}
