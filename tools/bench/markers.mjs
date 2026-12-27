// Keep historical comparisons replayable when an optimization adds a hook.
import { strict as assert } from 'node:assert';

export function hotMarkers(release, legacy=false, features={}) {
  const parsed = /^(\d+)\.(\d+)\.\d+(?:[-+][\w.+-]+)?$/.exec(release);
  assert(parsed,'Invalid FPU version '+release);
  const refined = +parsed[1]>0 || +parsed[2]>=6;
  const markers=[];
  if (features.brain!==false) {
    markers.push('behavior order installed','competitor anchors=6','gate anchors='+(refined?4:3));
    if (refined && features.requirements!==false) markers.push('requirements anchors=1');
    if (legacy) markers.push('legacy job site lookup installed');
  }
  if (features.collisions!==false) {
    markers.push('collision anchors=7');
    if (refined && features.shapes!==false) markers.push('shape grid access installed','shape anchors=1');
  }
  if (refined && features.pending!==false) markers.push('pending anchors=3');
  return markers;
}

// The 26.4.1 movement control contains only cows. The JVM need not define
// villager POI competition, GateBehavior, or Behavior in that world.
// If it does load any of them, a wrong or repeated anchor is still fatal.
export function verifySceneHooks(release,scene,lines,active=true) {
  for (const marker of hotMarkers(release)) {
    const prefix='[FPU] '+marker.split('=')[0];
    const hits=lines.filter(l=>l.includes(prefix));
    const optional=scene==='moving' && /^(competitor|gate|requirements) anchors=/.test(marker);
    if (active && optional && !hits.length) continue;
    assert.equal(hits.length,active?1:0,scene+(active?' expected one ':' unexpected ')+marker);
    if(active)assert(hits[0].trimEnd().endsWith('[FPU] '+marker),scene+' expected one '+marker);
  }
}
