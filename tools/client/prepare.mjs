// Read only the game, installed libraries and public game metadata. This
// command does not launch a client, look up an account or open any saves.
import { strict as assert } from 'node:assert';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, realpathSync, statSync, writeFileSync } from 'node:fs';
import { delimiter, dirname, isAbsolute, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = fileURLToPath(import.meta.url);
const root = resolve(dirname(here), '../..');
const version = '1.21.1';
const clientHash = '30c73b1c5da787909b2f73340419fdf13b9def88';
const read = path => JSON.parse(readFileSync(path, 'utf8'));
const sha1 = path => createHash('sha1').update(readFileSync(path)).digest('hex');
const fabric = {
  'asm-9.10.1.jar': 'ada2141c0cc52ee8f5c48cd5fa4ce0e794f22236',
  'asm-analysis-9.10.1.jar': '8d49f14d51f632cb1d87c88d1ceaf50db0d8af1b',
  'asm-commons-9.10.1.jar': '4229e4c55fd8e01c23f9fe9884075cc628aacc50',
  'asm-tree-9.10.1.jar': 'e244332a17564c1d1572449399a842de35881be2',
  'asm-util-9.10.1.jar': '7bb9d450e8d4cbf9f9e04096c44bbfe7fba80b15',
  'sponge-mixin-0.17.5+mixin.0.8.7.jar': '0cef8519a91129d0c21fa03bb9378f0e8ca810e5',
  'intermediary-1.21.1.jar': '4b96f58657aa282efa6bb8ae9369c2d42cf96e8c',
  'fabric-loader-0.20.1.jar': '7c7f9831e9f27b303d5d08decb5f4258a9f03296'
};

function matches(path, artifact) {
  return existsSync(path) && (!artifact.size || statSync(path).size === artifact.size)
      && sha1(path) === artifact.sha1;
}

// Launcher installations can have different valid revisions of the same
// asset index. Always verify the exact digest named by matching metadata.
function assets(mc, prism, minecraft) {
  const installed = [
    [prism, join(prism, 'meta/net.minecraft', version + '.json')],
    [minecraft, join(minecraft, 'versions', version, version + '.json')]
  ];
  const id = mc.assetIndex.id;
  assert.equal(id, '17');
  const failures = [];
  for (const [base, metadata] of installed) {
    const assetsDir = join(base, 'assets');
    const path = join(assetsDir, 'indexes', id + '.json');
    if (!existsSync(path)) continue;
    let source = 'cached-game-metadata';
    let spec = mc.assetIndex;
    if (!matches(path, spec)) {
      if (!existsSync(metadata)) continue;
      const local = read(metadata);
      if ((local.version ?? local.id) !== version ||
          (local.mainJar?.downloads?.artifact ?? local.downloads?.client)?.sha1 !== clientHash ||
          local.assetIndex?.id !== id || !matches(path, local.assetIndex)) {
        failures.push('unverified asset index ' + path);
        continue;
      }
      spec = local.assetIndex;
      source = base === prism ? 'prism-version-metadata' : 'installed-version-metadata';
    }
    const entries = Object.values(read(path).objects);
    assert(entries.length > 0);
    const missing = entries.filter(({hash, size}) => {
      assert(/^[a-f0-9]{40}$/.test(hash));
      const file = join(assetsDir, 'objects', hash.slice(0,2), hash);
      return !existsSync(file) || statSync(file).size !== size;
    });
    if (!missing.length) return { assetsDir, assetIndex: id, assetIndexSha1: spec.sha1,
      cachedAssetIndexSha1: mc.assetIndex.sha1, assetMetadata: source, assetSizesChecked: entries.length };
    failures.push(missing.length + ' missing or incomplete assets in ' + assetsDir);
  }
  throw Error('No complete local asset index for ' + version + '. ' + failures.join(', '));
}

export function prepare({
  minecraft = process.env.FPU_MINECRAFT ?? 'D:/Minecraft/.minecraft',
  prism = process.env.FPU_PRISM ?? 'D:/Minecraft/PrismLauncher-Windows-MSVC-Portable-8.0'
} = {}) {
  assert(process.platform === 'win32' && process.arch === 'x64', 'Expected x64 Windows');
  const mc = read(join(root, '.cache/mc', version + '.json'));
  assert.equal(mc.id, version);
  assert.equal(mc.downloads.client.sha1, clientHash);
  const client = resolve(minecraft, 'versions', version, version + '.jar');
  assert(matches(client,mc.downloads.client), 'Missing or changed client JAR ' + client);
  const libraries = Object.entries(fabric).map(([name, hash]) => {
    const path = join(root, '.servers', 'fabric-' + version, 'libs', name);
    assert(matches(path, {sha1:hash}), 'Missing or changed Fabric library ' + name);
    return {path, sha1:hash};
  });
  const roots = [prism, minecraft].map(base => resolve(base, 'libraries'));
  for (const lib of mc.libraries) {
    // The 1.21.1 manifest lists all three Windows native classifiers under
    // the same OS rule. The VM here uses only the default x64 classifier.
    if (lib.rules && !lib.rules.some(r => r.action === 'allow' && r.os?.name === 'windows')) continue;
    if (/:natives-windows-(arm64|x86)$/.test(lib.name)) continue;
    const artifact = lib.downloads.artifact;
    assert(/^[a-zA-Z0-9_+./-]+\.jar$/.test(artifact.path) && !artifact.path.includes('..'));
    const path = roots.map(base => join(base, artifact.path)).find(p => matches(p, artifact));
    assert(path, 'Missing or changed library ' + artifact.path);
    libraries.push({path, sha1:artifact.sha1});
  }
  const classpath = [...libraries.map(l => l.path), client].join(delimiter);
  return {version, mainClass:'net.fabricmc.loader.impl.launch.knot.KnotClient',
    client, clientSha1:clientHash, classpath, libraries, ...assets(mc, resolve(prism), resolve(minecraft))};
}

if (process.argv[1] && realpathSync(process.argv[1]) === realpathSync(here)) {
  const output = resolve(process.argv[2] ?? join(root, 'build/client-1.21.1.json'));
  const rel = relative(root, output);
  assert(!isAbsolute(rel) && !rel.startsWith('..') && rel.endsWith('.json'), 'Write a project-local JSON file');
  const manifest = prepare();
  mkdirSync(dirname(output), {recursive:true});
  writeFileSync(output, JSON.stringify(manifest, null, 2) + '\n');
  console.log('Verified client ' + manifest.version + ', ' + manifest.libraries.length +
    ' library digests and ' + manifest.assetSizesChecked + ' asset sizes. Wrote ' + output);
}
