// Run from the project root after building the mod and the GLFW test agent.
// node tools/client/quickplay.mjs client06a
import { strict as assert } from 'node:assert';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import {
  appendFileSync, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync,
  readFileSync, readdirSync, realpathSync, writeFileSync
} from 'node:fs';
import { basename, dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import { prepare } from './prepare.mjs';
import { scenes } from '../bench/scenes.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const run = process.argv[2];
const uniformPriority=process.argv[3]==='--uniform-priority';
assert(process.argv.length === (uniformPriority?4:3) && /^client06[a-z0-9_-]*$/.test(run),
  'Usage: node tools/client/quickplay.mjs <new client06... directory name> [--uniform-priority]');
const tests = join(root, '.servers');
assert.equal(realpathSync(tests),tests);
const dir = join(tests,run);
assert(!existsSync(dir),'Choose a new isolated test directory');
const release = readFileSync(join(root,'build.gradle'),'utf8').match(/^version\s*=\s*['"]([^'"]+)['"]/m)?.[1];
assert(release && /^[\d.]+$/.test(release));
const manifest = prepare();
const java = realpathSync(join(process.env.JAVA21_HOME ?? 'C:/Program Files/Java/jdk-21.0.12.1','bin/java.exe'));
const agent = realpathSync(join(root,'build/client-window.jar'));
const jar = realpathSync(join(root,'build/libs/fastpathfindingupdates-fabric-1.21.1-' + release + '.jar'));
const template = join(tests,'smoke-b/fabric-1.21.1-vanilla/test-world');
assert.equal(realpathSync(template),template);
const hash = p => createHash('sha256').update(readFileSync(p)).digest('hex');
const json = (file,data) => writeFileSync(join(dir,file),JSON.stringify(data,null,2)+'\n');
const world = join(dir,'saves/test-world');
const natives = join(dir,'natives');
const tmp = join(dir,'tmp');
const mods = join(dir,'mods');
mkdirSync(dir);
for (const folder of [natives,tmp,mods,dirname(world),join(dir,'quickPlay')]) mkdirSync(folder);
copyFileSync(jar,join(mods,basename(jar)));
cpSync(template,world,{recursive:true,filter: file => {
  assert(!lstatSync(file).isSymbolicLink(),'Unexpected link in the test world');
  return !['session.lock','playerdata','advancements','stats'].includes(basename(file));
}});
assert.equal(hash(join(template,'level.dat')),hash(join(world,'level.dat')));

// The original pulse, count checks and geometry remain unchanged. Do not
// start the trial during spawn preparation, before the local player joins.
const functions = join(world,'datapacks/fpu_bench/data/fpu_bench/function');
const fn = name => join(functions,name + '.mcfunction');
const original = readFileSync(fn('trial'),'utf8');
assert(original.includes('schedule function fpu_bench:finish 110t'));
writeFileSync(fn('trial'),'say FPU_CLIENT_JOINED\n' +
  original.replace('schedule function fpu_bench:finish 110t','schedule function fpu_bench:finish 200t replace'));
const {centers, villagers} = scenes.split;
const loaded = centers.flatMap(x => [-24,-8,8,24].flatMap(dx =>
  [-24,-8,8,24].map(z=>'if loaded '+(x+dx)+' 100 '+z))).join(' ');
const census = centers.map((x,i) => 'execute store result score #v'+i+' fpubench run execute if entity @e[type=minecraft:villager,x='+(x-32)+',y=98,z=-32,dx=63,dy=15,dz=63]');
const counts = centers.map((x,i) => 'if score #v'+i+' fpubench matches '+villagers).join(' ');
writeFileSync(fn('load'), [
  ...['wait','on','off','start','finish'].map(n=>'schedule clear fpu_bench:'+n),
  ...centers.map(x=>'forceload add '+(x-32)+' -32 '+(x+31)+' 31'),
  'scoreboard players set #stable fpubench 0',
  'schedule function fpu_bench:client_ready 5t replace',''
].join('\n'));
// Loading the distant village can lag behind player login. Wait for both
// villages to be populated, then retain the trial's start and end checks.
writeFileSync(fn('client_ready'), [
  ...census,
  'scoreboard players set #pass fpubench 0',
  'execute if entity @a[name=FpuTest] if score #ready fpubench matches 1 '+loaded+' '+counts+' run scoreboard players set #pass fpubench 1',
  'execute if score #pass fpubench matches 1 run scoreboard players add #stable fpubench 1',
  'execute unless score #pass fpubench matches 1 run scoreboard players set #stable fpubench 0',
  'execute if score #stable fpubench matches 3 run function fpu_bench:trial',
  'execute unless score #stable fpubench matches 3 run schedule function fpu_bench:client_ready 5t replace',''
].join('\n'));
appendFileSync(fn('finish'),'execute if entity @a[name=FpuTest] run say FPU_CLIENT_DONE_200\n');

writeFileSync(join(dir,'options.txt'), [
  'version:3955','lang:en_us','onboardAccessibility:false','pauseOnLostFocus:false',
  'tutorialStep:none','soundCategory_master:0.0','soundCategory_music:0.0',
  'fullscreen:false','graphicsMode:0','renderDistance:4','simulationDistance:5',
  'enableVsync:false','maxFps:30','telemetryOptInExtra:false',''
].join('\n'));

// No launcher session, multiplayer server, user profile, account files or
// player data are supplied. OpenAL is silent even before options are loaded.
const args = [
  '-Xms512M','-Xmx2G','-XX:ActiveProcessorCount=4','-XX:TieredStopAtLevel=1',
  ...(uniformPriority?['-XX:-UseThreadPriorities']:[]),'-javaagent:' + agent,
  '-Djava.io.tmpdir=' + tmp,'-Djava.library.path=' + natives,'-Djna.tmpdir=' + natives,
  '-Dorg.lwjgl.system.SharedLibraryExtractPath=' + natives,'-Dio.netty.native.workdir=' + natives,
  '-Dhttp.proxyHost=127.0.0.1','-Dhttp.proxyPort=9','-Dhttps.proxyHost=127.0.0.1','-Dhttps.proxyPort=9',
  '-Dfabric.gameJarPath.client=' + manifest.client,
  '-cp',manifest.classpath,manifest.mainClass,'--version',manifest.version,'--gameDir',dir,
  '--assetsDir',manifest.assetsDir,'--assetIndex',manifest.assetIndex,
  '--username','FpuTest','--uuid','00000000-0000-4000-8000-000000000005','--accessToken','0',
  '--clientId','0','--xuid','0','--userType','legacy','--versionType','release','--disableMultiplayer',
  '--width','854','--height','480','--quickPlayPath','quickPlay/log.json','--quickPlaySingleplayer','test-world'
];
const env = {...process.env,ALSOFT_DRIVERS:'null',TEMP:tmp,TMP:tmp};
for (const key of ['JAVA_TOOL_OPTIONS','_JAVA_OPTIONS','JDK_JAVA_OPTIONS','CLASSPATH']) delete env[key];
const evidence = {
  jvmOptions:args.slice(0,args.findIndex(a=>a.startsWith('-javaagent:'))),
  version:manifest.version, loader:'0.20.1', mod:basename(jar), modSha256:hash(join(mods,basename(jar))),
  testAgentSha256:hash(agent), clientSha1:manifest.clientSha1, assetIndex:manifest.assetIndex,
  assetIndexSha1:manifest.assetIndexSha1, assetMetadata:manifest.assetMetadata,
  assetSizesChecked:manifest.assetSizesChecked, libraryDigests:manifest.libraries.map(l=>l.sha1),
  source:'smoke-b/fabric-1.21.1-vanilla/test-world', initialLevelSha256:hash(join(world,'level.dat')),
  scheduledTicks:200, villages:centers, villagersPerVillage:villagers, stableChecks:3, messages:[]
};
json('command.json',{java,args});
const log = join(dir,'console.log');
const request = join(dir,'close.request');
console.log('Starting isolated Fabric QuickPlay in ' + dir);
const start = performance.now();
const outcome = await new Promise(resolve => {
  const child = spawn(java,args,{cwd:dir,env,windowsHide:true,stdio:['ignore','pipe','pipe']});
  let timeout, hardStop, reason;
  function close(error) {
    reason ??= error;
    if (hardStop) return;
    clearTimeout(timeout);
    writeFileSync(request,'close\n');
    hardStop = setTimeout(() => {
      reason ??= 'Window did not close normally';
      child.kill();
    },60_000);
  }
  const interrupt = () => close('Interrupted');
  process.once('SIGINT',interrupt);
  process.once('SIGTERM',interrupt);
  timeout = setTimeout(() => close('Timed out waiting for the 200-tick world marker'),uniformPriority?1_800_000:540_000);
  function onLine(line) {
    appendFileSync(log,line+'\n');
    if (/\[FPU\]|\[FPU-TEST\]|FPU_(CLIENT_|START|FINISH|INVALID)|Starting integrated minecraft server|FpuTest.*(?:logged in|joined the game)|Stopping server|Saving worlds/i.test(line)) {
      console.log(line);
      evidence.messages.push({ms:Math.round(performance.now()-start),line});
    }
    if (/FPU_INVALID|shadow mismatch|Exception in server tick loop|Mixin apply for mod fastpathfindingupdates failed/.test(line))
      close('Game or validation failure: '+line);
    if (line.includes('FPU_CLIENT_DONE_200')) close();
  }
  for (const stream of [child.stdout,child.stderr]) createInterface({input:stream,crlfDelay:Infinity}).on('line',onLine);
  child.on('error',e=>{reason ??= e.message});
  child.on('close',(code,signal)=>{
    clearTimeout(timeout);
    clearTimeout(hardStop);
    process.off('SIGINT',interrupt);
    process.off('SIGTERM',interrupt);
    resolve({code,signal,reason});
  });
});
const text = existsSync(log) ? readFileSync(log,'utf8') : '';
try {
  assert(!outcome.reason,outcome.reason);
  assert.equal(outcome.code,0,'Game process did not stop cleanly');
  assert(existsSync(request),'Client exited before the close request');
  assert.match(text,/Loading Minecraft 1\.21\.1 with Fabric Loader 0\.20\.1/);
  assert.match(text,/Starting integrated minecraft server version 1\.21\.1/i);
  assert.match(text,/FpuTest.*(?:logged in with entity id|joined the game)/i);
  assert.match(text,/Stopping server|Saving worlds/);
  for (const marker of [
    '[FPU-TEST] hidden window and normal close request enabled',
    '[FPU] fabric-1.21.1 mode=ACTIVE stats=false reuse=true brain=true collisions=true',
    'source=1 check=1 recompute=1 fast=true','[FPU] behavior order installed',
    '[FPU] legacy job site lookup installed','[FPU] gate anchors=4','[FPU] pending anchors=3','[FPU] requirements anchors=1','[FPU] shape grid access installed','[FPU] shape anchors=1',
    '[FPU] competitor anchors=6','[FPU] collision anchors=7'
  ]) assert(text.includes(marker),'Missing runtime marker: ' + marker);
  let pos = -1;
  for (const marker of ['FPU_CLIENT_JOINED','FPU_START','FPU_FINISH','FPU_CLIENT_DONE_200']) {
    pos = text.indexOf(marker,pos+1);
    assert(pos>=0,'Missing or out-of-order world marker: '+marker);
  }
  assert(!readdirSync(join(dir,'logs')).some(file=>file.startsWith('fpu-')),'Unexpected diagnostic output');
  assert(!/FPU_INVALID|shadow mismatch|Exception in server tick loop/.test(text));
  evidence.ok = true;
  console.log('Integrated server completed the 200-tick QuickPlay test and stopped normally.');
} catch (error) {
  evidence.ok = false;
  evidence.error = error.message;
  throw error;
} finally {
  json('result.json',{...evidence,...outcome});
}
