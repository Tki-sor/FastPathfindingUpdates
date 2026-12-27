// Recreate the vanilla audit inputs and Fabric test templates. No server is started.
import * as fs from 'node:fs'
import {execFileSync} from 'node:child_process'
import {dirname,join,resolve} from 'node:path'
import {createHash} from 'node:crypto'

const versions = {
  '1.20.1':['84194a2f286ef7c14ed7ce0090dba59902951553','0b4dba049482496c507b2387a73a913230ebbd76',
    '26b60a7dac40e19609cdf095f7124a79ea426d8a84344bc8883c7210f0294799','caa3fd87dd353fc826a109a2d16f886d6519b47422e3a77cfa0ba8be5829a21e'],
  '1.21.1':['59353fb40c36d304f2035d51e7d6e6baa98dc05c','03f8985492bda0afc0898465341eb0acef35f570',
    'e8bd6a4c39e235ee2dc73063558610775c72a2572fa0c6b32915b149074012a6','6059157dfb4a536ec151697004f74f6004b7d346b289c2f89849e0e585aa36fa'],
  '26.1.2':['97ccd4c0ed3f81bbb7bfacddd1090b0c56f9bc51'],
  '26.4.1':['20079a472e74225dc17f924ae69eb7710b372f58'],
  '26.4':['61082a6d523bb729ae1e775a0c3c74bdee576c27']
}
const deps={
  'org.ow2.asm:asm:9.10.1':'ed825d10ab1399c8c0cb669e688cf0c8c82629b4c8399b58352b68e92ca10fcb',
  'org.ow2.asm:asm-analysis:9.10.1':'dede75a21306b65974ecd8f87114ff6970f09fb794157a4ca09ab25c888c2bfc',
  'org.ow2.asm:asm-commons:9.10.1':'6d0abefb7cbf972ea16edb37ec14835372505063a45f976ab7ea889ed9497895',
  'org.ow2.asm:asm-tree:9.10.1':'3dfb0d5b6a106cd40b5b250e39935fbf2f927f4477546a5369a3ac609cf0506b',
  'org.ow2.asm:asm-util:9.10.1':'1bb99d091fba2597dc6d51193e9bbcf0d8447e7ed96bd8f0198b18152f09655c',
  'net.fabricmc:sponge-mixin:0.17.5+mixin.0.8.7':'03f0065023bfc3045d71bfb99872451d9ad5a0800a5a0dac34ab8c7d5c134f5d',
  'net.fabricmc:fabric-loader:0.20.1':'d0c5a082e07410aaff9de7ab196aa6b4236002870f9ba3ad5c1260fcce5110ad'
}
const jdk=process.env.JAVA25_HOME||process.env.JAVA_HOME
const jar=jdk?join(jdk,'bin','jar'):'jar'
const maven='https://maven.fabricmc.net/'
const base='https://piston-data.mojang.com/v1/objects/'
const cache='.cache/mc'
function fetchFile(path,url,hash,copy) {
  const valid=p=>fs.existsSync(p)&&createHash(hash.length===40?'sha1':'sha256').update(fs.readFileSync(p)).digest('hex')===hash
  if(valid(path))return
  fs.mkdirSync(dirname(path),{recursive:true})
  if(copy&&valid(copy))fs.copyFileSync(copy,path+'.part')
  else execFileSync('curl',['-fsSL','--retry','3','-o',path+'.part',url],{stdio:'inherit'})
  if(!valid(path+'.part'))throw Error('Checksum mismatch '+path)
  fs.renameSync(path+'.part',path)
}
function stage(src,dest) {
  if(fs.existsSync(dest)){
    if(!fs.readFileSync(src).equals(fs.readFileSync(dest)))throw Error('Unexpected template contents '+dest)
    return
  }
  fs.mkdirSync(dirname(dest),{recursive:true})
  fs.copyFileSync(src,dest)
}
function unpack(archive,entry,dir){
  fs.mkdirSync(dir,{recursive:true})
  execFileSync(jar,['xf',resolve(archive),entry],{cwd:dir,stdio:'inherit'})
}
fetchFile(cache+'/mcp.zip','https://maven.minecraftforge.net/de/oceanlabs/mcp/mcp_config/1.20.1/mcp_config-1.20.1.zip',
  'f46d1050d8bed9046886b90a0d2fb80b4c6b5120fc35d32e5d37498dbe0a6d2a')
unpack(cache+'/mcp.zip','config/joined.tsrg',cache)
for(const [v,[server,map,tiny,inter]] of Object.entries(versions)){
  const dir='.servers/fabric-'+v
  console.log('Verifying '+v)
  const file=cache+'/'+v
  fetchFile(file+'.jar',base+server+'/server.jar',server,dir+'/server.jar')
  stage(file+'.jar',dir+'/server.jar')
  const inner='versions/'+v+'/server-'+v+'.jar'
  unpack(file+'.jar','META-INF/'+inner,cache)
  if(!map)stage(cache+'/META-INF/'+inner,dir+'/'+inner)
  const libs={...deps}
  if(map){
    fetchFile(file+'.txt',base+map+'/server.txt',map)
    fetchFile(file+'-intermediary.jar',maven+'net/fabricmc/intermediary/'+v+'/intermediary-'+v+'-v2.jar',tiny)
    unpack(file+'-intermediary.jar','mappings/mappings.tiny',file)
    libs['net.fabricmc:intermediary:'+v]=inter
  }
  for(const [coord,hash] of Object.entries(libs)){
    const [group,name,ver]=coord.split(':')
    const artifact=name+'-'+ver+'.jar'
    const path='.cache/deps/'+artifact
    fetchFile(path,maven+[group.replaceAll('.','/'),name,ver,artifact].join('/'),hash)
    stage(path,dir+'/libs/'+artifact)
  }
}
console.log('Verified Fabric templates in .servers. Use an approved EULA before starting a server.')
