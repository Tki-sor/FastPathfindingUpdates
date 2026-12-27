// Generate only the symbols we link, from Mojang server mappings and the two loader namespaces.
// Run after extracting config/joined.tsrg and <v>/mappings/mappings.tiny (see docs/build.md).
import {readFileSync as read, writeFileSync as write, mkdirSync} from 'node:fs'
const types = {
  EntityAccess:'world.level.entity', Level:'world.level', LevelAccessor:'world.level', ServerLevel:'server.level', MinecraftServer:'server', BlockableEventLoop:'util.thread',
  'ServerLevel$EntityCallbacks':'server.level', Vec3:'world.phys',
  'BlockPos$MutableBlockPos':'core', BlockPos:'core', Vec3i:'core', BlockState:'world.level.block.state',
  Mob:'world.entity', Entity:'world.entity',
  PathNavigation:'world.entity.ai.navigation', GroundPathNavigation:'world.entity.ai.navigation',
  FlyingPathNavigation:'world.entity.ai.navigation', WaterBoundPathNavigation:'world.entity.ai.navigation',
  AmphibiousPathNavigation:'world.entity.ai.navigation',
  Path:'world.level.pathfinder', Node:'world.level.pathfinder',
  Brain:'world.entity.ai', Activity:'world.entity.schedule', LivingEntity:'world.entity',
  Behavior:'world.entity.ai.behavior', 'Behavior$Status':'world.entity.ai.behavior',
  BehaviorControl:'world.entity.ai.behavior', MemoryModuleType:'world.entity.ai.memory', MemoryStatus:'world.entity.ai.memory',
  GateBehavior:'world.entity.ai.behavior', 'GateBehavior$RunningPolicy':'world.entity.ai.behavior', ShufflingList:'world.entity.ai.behavior',
  PoiCompetitorScan:'world.entity.ai.behavior', Cursor3D:'core', BlockCollisions:'world.level',
  CollisionGetter:'world.level', AABB:'world.phys', CollisionContext:'world.phys.shapes',
  Shapes:'world.phys.shapes', VoxelShape:'world.phys.shapes',
  CubeVoxelShape:'world.phys.shapes', BitSetDiscreteVoxelShape:'world.phys.shapes',
  DiscreteVoxelShape:'world.phys.shapes', BooleanOp:'world.phys.shapes',
}
const methods={
  ServerLevel:['sendBlockUpdated','getServer','navigatingMobs'],
  MinecraftServer:['tickServer','getTickCount'], BlockableEventLoop:['isSameThread'],
  Mob:['getNavigation'], Entity:['getX','getY','getZ','isPassenger','getVehicle','getId','position','vehicle'],
  Vec3i:['getX','getY','getZ'], PathNavigation:['shouldRecomputePath','recomputePath','getPath','mob','path','hasDelayedRecomputation'],
  Path:['nodes','nextNodeIndex','getNodeCount','getNextNodeIndex','getEndNode','isDone'], Node:['x','y','z'],
  Level:['getGameTime'], Brain:['availableBehaviorsByPriority','activeActivities','getRunningBehaviors',
    'startEachNonRunningBehavior','addActivityAndRemoveMemoriesWhenStopped','removeAllBehaviors',
    'getMemory','setMemoryInternal','getMemories','clearMemories','memories','checkMemory'],
  LivingEntity:['getBrain'], Behavior:['entryCondition','hasRequiredMemories'],
  MemoryModuleType:['JOB_SITE'], BehaviorControl:['getStatus','tryStart'],
  'Behavior$Status':['RUNNING','STOPPED'], GateBehavior:['behaviors','runningPolicy'],
  'GateBehavior$RunningPolicy':['RUN_ONE','TRY_ALL','apply'], ShufflingList:['stream'],
  BlockCollisions:['cursor','entityShape','box'], Cursor3D:['advance','nextX','nextY','nextZ','getNextType'],
  Shapes:['create','joinIsNotEmpty'], VoxelShape:['shape'],
  DiscreteVoxelShape:['getXSize','getYSize','getZSize','isFull'], BooleanOp:['NOT_SAME']
}
const qualified=Object.fromEntries(Object.entries(types).map(([key,pkg])=>[key,'net/minecraft/'+pkg.replaceAll('.','/')+'/'+key]))
mkdirSync('versions',{recursive:true})
for(const v of ['1.20.1','1.21.1']){
  const obf={}, links={}
  let owner
  for(const line of read('.cache/mc/'+v+'.txt','utf8').split(/\r?\n/)){
    if(line.startsWith('#')) continue
    if(!line.startsWith(' ')){
      const [name,id]=line.split(' -> ')
      owner=Object.keys(types).find(k=>qualified[k]===name.replaceAll('.','/'))
      if(owner) obf[owner]=id.slice(0,-1).replaceAll('.','/')
    }else if(owner){
      const found = line.trim().match(/^(?:\d+:\d+:)?([^ ]+) (\w+)(\([^)]*\))? -> (.+)$/)
      if(!found) continue
      const [,result,name,args,id]=found
      if(!methods[owner]?.includes(name) || (args && args!=='()' && !['sendBlockUpdated','tickServer','shouldRecomputePath',
        'startEachNonRunningBehavior','addActivityAndRemoveMemoriesWhenStopped','getMemory','setMemoryInternal','create','tryStart','apply','isFull','joinIsNotEmpty',
        'checkMemory','hasRequiredMemories'].includes(name))) continue
      if(owner==='Brain' && name==='checkMemory' && args!=='(net.minecraft.world.entity.ai.memory.MemoryModuleType,net.minecraft.world.entity.ai.memory.MemoryStatus)')continue
      if(owner==='Behavior' && name==='hasRequiredMemories' && args!=='(net.minecraft.world.entity.LivingEntity)')continue
      if(owner==='Shapes' && name==='create' && args!=='(net.minecraft.world.phys.AABB)')continue
      if(owner==='Shapes' && name==='joinIsNotEmpty' && args!=='(net.minecraft.world.phys.shapes.VoxelShape,net.minecraft.world.phys.shapes.VoxelShape,net.minecraft.world.phys.shapes.BooleanOp)')continue
      if(owner==='DiscreteVoxelShape' && name==='isFull' && args!=='(int,int,int)')continue
      if(owner==='GateBehavior$RunningPolicy' && name==='apply' && args!=='(java.util.stream.Stream,net.minecraft.server.level.ServerLevel,net.minecraft.world.entity.LivingEntity,long)')continue
      if(owner==='Brain' && name==='memories' && args)continue
      if(owner==='Entity' && ['position','vehicle'].includes(name) && args) continue
      if(owner==='ServerLevel' && name==='getServer' && result!=='net.minecraft.server.MinecraftServer') continue
      links[owner+'.'+name]={id,result,args}
    }
  }
  const desc=t=>({void:'V',int:'I',long:'J',boolean:'Z',double:'D'}[t]||'L'+(obf[t.split('.').at(-1)]||t.replaceAll('.','/'))+';')
  for(const mode of (v==='1.20.1'?['srg','intermediary']:['intermediary'])){
    const srg=mode==='srg'
    const src=srg?'.cache/mc/config/joined.tsrg':'.cache/mc/'+v+'/mappings/mappings.tiny'
    const dst={},members={}
    for(const line of read(src,'utf8').split(/\r?\n/)){
      if(!line || line.startsWith('\t\t'))continue
      const a=line.trim().split(/\s+/)
      if(!line.startsWith('\t')){
        if(!srg)a.shift()
        owner=Object.keys(types).find(k=>obf[k]===a[0])
        if(owner)dst[owner]=srg?qualified[owner]:a[1]
      }else if(owner){
        const [kind,d,id,name]=srg?(a[1].startsWith('(')?['m',a[1],a[0],a[2]]:['f','',a[0],a[1]]):a
        members[owner+'.'+id+(kind==='m'?d:'')]=name
      }
    }
    for(const [t,names] of Object.entries(methods))for(const name of names){
      const k=t+'.'+name
      const {id,result,args}=links[k] || {}
      const d=args?'('+args.slice(1,-1).split(',').filter(Boolean).map(desc).join('')+')'+desc(result):''
      const key=t+'.'+id+d
      if (!srg && t==='ServerLevel') members[key] ??= members[key.replace(t,'Level')] ?? members[key.replace(t,'LevelAccessor')]
      if (!srg && t==='Entity') members[key] ??= members[key.replace(t,'EntityAccess')]
      if (!srg && t==='Level') members[key] ??= members[key.replace(t,'LevelAccessor')]
      if(!members[key])throw new Error(v+' '+mode+' missing '+k+' '+key)
      dst[k]=members[key]
    }
    if(Object.keys(types).some(k=>!dst[k]))throw new Error('class mapping missing')
    write('versions/'+v+'-'+mode+'.properties',Object.entries(dst).sort().map(a=>a.join('=')).join('\n')+'\n')
  }
}
write('versions/official.properties',Object.entries(qualified).map(a=>a.join('=')).join('\n')+'\n')
