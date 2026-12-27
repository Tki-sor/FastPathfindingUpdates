// Generate a local name table to read JFR frames from an intermediary Fabric JVM.
// These generated tables stay in build/. Only the profile summaries are archived.
import { strict as assert } from 'node:assert';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
const [version] = process.argv.slice(2);
assert(['1.20.1','1.21.1'].includes(version));
const read = path => readFileSync('.cache/mc/'+path,'utf8').split(/\r?\n/);
const official = read(version+'.txt');
const classes = new Map(), named = new Map(), methods = new Map(), ids = new Map();
let owner;
for (const line of official) {
  const match = /^(\S+) -> (\S+):$/.exec(line);
  if (!match) continue;
  const name = match[1], id = match[2].replaceAll('.','/');
  classes.set(name,id); named.set(id,name);
}
const desc = s => s.endsWith('[]') ? '['+desc(s.slice(0,-2))
  : ({void:'V',boolean:'Z',char:'C',double:'D',float:'F',byte:'B',long:'J',int:'I',short:'S'}[s]
    ?? 'L'+(classes.get(s)??s.replaceAll('.','/'))+';');
for (const line of official) {
  if (!line || line.startsWith('#')) continue;
  if (!line.startsWith(' ')) {owner=classes.get(line.split(' -> ')[0]);continue}
  const match = line.trim().match(/^(?:\d+:\d+:)?(\S+) ([^(]+)\(([^)]*)\)(?::\d+:\d+)? -> (.+)$/);
  if (!match || !owner) continue;
  const [,result,name,args,id]=match;
  methods.set(owner+'.'+id+'('+args.split(',').filter(Boolean).map(desc).join('')+')'+desc(result),name);
}
const out=new Map(), tiny = read(version+'/mappings/mappings.tiny');
for (const line of tiny) {
  const [kind,key,id]=line.split('\t');
  if (kind==='c') {
    ids.set(key,id);
    if (named.has(key)) out.set(id.replaceAll('/','.'),named.get(key));
  }
}
const fallback = new Map();
for (const line of tiny) {
  if(line.startsWith('c\t')) owner = line.split('\t')[1];
  if(!line.startsWith('\tm\t')) continue;
  const [,,d,raw,id]=line.split('\t');
  const name = methods.get(owner+'.'+raw+d);
  if (!name || !ids.has(owner)) continue;
  const mapped=d.replace(/L([^;]+);/g,(_,n)=>'L'+(ids.get(n)??n)+';');
  out.set(ids.get(owner).replaceAll('/','.')+'.'+id+mapped,name);
  if (/^method_\d+$/.test(id)) {
    if (!fallback.has(id)) fallback.set(id,name);
    else if(fallback.get(id)!==name) fallback.set(id,null);
  }
}
for (const [key,value] of fallback) if (value) out.set(key,value);
assert.equal(out.get('method_3748'),'tickServer');
assert.equal(out.get('net.minecraft.class_3218'),'net.minecraft.server.level.ServerLevel');
mkdirSync('build/profile06',{recursive:true});
writeFileSync('build/profile06/'+version+'.properties',[...out].map(([k,v])=>k+'='+v).join('\n')+'\n');
console.log('Local symbols for',version,out.size);
