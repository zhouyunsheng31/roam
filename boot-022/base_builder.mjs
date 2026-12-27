// Build-time prebuilder for the Pi Roam web base bundle cache.
// Runs inside x86_64 PRoot with guest /opt/pi-roam (+ host node_modules bind) and /opt/pi-roam-cache.
// Writes <cache>/base/{manifest.json, files/...}; validates only under /opt/pi-roam.
import { createHash } from 'node:crypto';
import { readFile, readdir, realpath, writeFile, mkdir, rm, stat, lstat, readlink } from 'node:fs/promises';
import { dirname, join, resolve, sep, relative } from 'node:path';

const H = (s) => createHash('sha256').update(s).digest('hex');
const ENTRY = '/opt/pi-roam/dist/src/web/page.js';
const PLATFORM = 'browser';
const PREFIX = '/_chord/web/';
const ROOT = '/opt/pi-roam';
const CACHE = '/opt/pi-roam-cache/base';
const schema = 1;

async function dirDigest(dir) {
  let ents;
  try { ents = await readdir(dir, { withFileTypes: true }); } catch { ents = null; }
  if (ents === null) return { missing: true, hash: H('MISSING') };
  ents.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
  let text = '';
  for (const e of ents) {
    const type = e.isDirectory() ? 'd' : e.isSymbolicLink() ? 'l' : e.isFile() ? 'f' : 'o';
    text += e.name + '\t' + type;
    if (type === 'l') {
      try { text += '\t' + await readlink(join(dir, e.name)); } catch { text += '\t?'; }
    }
    text += '\n';
  }
  return { missing: false, hash: H(text) };
}

async function main() {
  const t0 = performance.now();
  const mod = await import('/opt/pi-roam/node_modules/@earendil-works/chord/dist/node/surfaces/bundle.js');
  const resolution = { conditions: [] };
  const res = await mod.buildHere({ entry: ENTRY, platform: PLATFORM, prefix: PREFIX, resolution });
  const buildMs = performance.now() - t0;
  const outputs = [...res.files.entries()].sort((a, b) => (a[0] < b[0] ? -1 : 1)).map(([path, f]) => {
    if (!path.startsWith(PREFIX) || path.includes('..')) throw new Error('unexpected output path ' + path);
    const rel = path.slice(1); // strip leading /
    return [path, f.mime, rel, f.bytes.byteLength, H(f.bytes), f.bytes];
  });
  if (!res.script || !res.hash) throw new Error('buildBase result missing script/hash');
  if (res.resolution !== undefined) throw new Error('unexpected');
  const meta = {
    schema, entry: ENTRY, platform: PLATFORM, prefix: PREFIX,
    conditions: resolution.conditions, tsconfig: null,
    node: process.version, cwd: process.cwd(),
    nodeOptions: process.env.NODE_OPTIONS ?? '', execArgv: process.execArgv,
  };
  const base = { hash: res.hash, script: res.script, ...(res.style === undefined ? {} : { style: res.style }), preload: res.preload };
  // gather manifest closure: only paths under /opt/pi-roam (payload-owned); parent dirs outside are not part of the payload
  const underRoot = (p) => p === ROOT || p.startsWith(ROOT + '/');
  const inputPairs = [...res.inputs.entries()].map(([file, hash]) => [file, hash]).sort((a,b)=>a[0]<b[0]?-1:1);
  for (const [file] of inputPairs) if (!underRoot(file)) throw new Error('input outside root: ' + file);
  const dirSet = new Set();
  const addAnc = (p) => { let d = dirname(p); while (underRoot(d)) { dirSet.add(d); if (d === ROOT) break; d = dirname(d); } };
  for (const [file] of inputPairs) addAnc(file);
  addAnc(ENTRY);
  const dirs = [];
  for (const dir of [...dirSet].sort()) {
    const { missing, hash } = await dirDigest(dir);
    if (missing) throw new Error('missing input ancestor dir ' + dir);
    let real = dir; try { real = await realpath(dir); } catch { throw new Error('realpath failed ' + dir); }
    if (real !== dir) throw new Error('symlinked ancestor dir ' + dir + ' -> ' + real);
    dirs.push([dir, real, hash]);
  }
  const toolFiles = [
    '/opt/pi-roam/node_modules/esbuild/package.json',
    '/opt/pi-roam/node_modules/esbuild/lib/main.js',
  ];
  const tools = [];
  for (const f of toolFiles) {
    try { tools.push([f, H(await readFile(f))]); } catch (e) { throw new Error('tool file missing ' + f + ': ' + e); }
  }
  const packageJsons = [];
  for (const [dir] of dirs) {
    try { packageJsons.push([join(dir, 'package.json'), H(await readFile(join(dir, 'package.json')))]); }
    catch (e) { if (e.code !== 'ENOENT' && e.code !== 'ENOTDIR') throw e; }
  }
  const manifest = {
    schema, meta, base, tools, dirs, packageJsons, inputs: inputPairs,
    outputs: outputs.map(([path, mime, rel, size, hash]) => [path, mime, rel, size, hash]),
  };
  await rm(CACHE, { recursive: true, force: true });
  await mkdir(join(CACHE, 'files'), { recursive: true });
  for (const [path, mime, rel, size, hash, bytes] of outputs) {
    const abs = join(CACHE, 'files', rel);
    await mkdir(dirname(abs), { recursive: true });
    await writeFile(abs, bytes);
  }
  await writeFile(join(CACHE, 'manifest.json'), JSON.stringify(manifest));
  // summary
  const outBytes = outputs.reduce((a, o) => a + o[3], 0);
  console.log(JSON.stringify({
    baseHash: res.hash, script: res.script, style: res.style, preload: res.preload,
    outputs: outputs.length, outputBytes: outBytes, inputs: inputPairs.length,
    dirs: dirs.length, packageJsons: packageJsons.length, buildMs: Math.round(buildMs),
    manifestBytes: (await stat(join(CACHE, 'manifest.json'))).size,
  }));
}
await main();
