// Runtime loader/validator for the prebuilt Pi Roam web base cache.
// Returns the cached base bundle object only when metadata, resolution closure
// (dirs + package.json + inputs), and output files all match; otherwise undefined
// so the caller falls back to the original buildBase().
import { createHash } from 'node:crypto';
import { readFile, readdir, lstat, readlink, realpath, stat } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const SCHEMA = 1;
const CACHE_DIR = dirname(fileURLToPath(import.meta.url));
const MANIFEST = join(CACHE_DIR, 'manifest.json');
const FILES = join(CACHE_DIR, 'files');
const H = (s) => createHash('sha256').update(s).digest('hex');
const CHUNK = 64;
const DIR_CHUNK = Number(process.env.PI_ROAM_BASE_CACHE_DIR_CONCURRENCY || 64);
const DEBUG = process.env.PI_ROAM_BASE_CACHE_DEBUG === '1';
const miss = (why) => { if (DEBUG) process.stderr.write('[base-cache] miss: ' + why + '\n'); return undefined; };

async function dirDigest(dir) {
  let ents;
  try { ents = await readdir(dir, { withFileTypes: true }); } catch (error) {
    return null;
  }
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
  return H(text);
}

function sameStringArray(a, b) {
  return Array.isArray(a) && Array.isArray(b) && a.length === b.length && a.every((v, i) => v === b[i]);
}

export async function loadBase(request) {
  const t0 = DEBUG ? performance.now() : 0;
  try {
    const { entry, platform, prefix, resolution } = request;
    if (resolution?.tsconfig !== undefined) return miss('tsconfig');
    const manifest = JSON.parse(await readFile(MANIFEST, 'utf8'));
    if (manifest?.schema !== SCHEMA || manifest.meta?.schema !== SCHEMA) return miss('schema');
    const { meta } = manifest;
    const conditions = resolution?.conditions ?? [];
    // configuration / toolchain key
    if (meta.entry !== entry || meta.platform !== platform || meta.prefix !== prefix) return miss('entry/platform/prefix');
    if (meta.entry !== '/opt/pi-roam/dist/src/web/page.js') return miss('entry');
    if (!sameStringArray(meta.conditions, conditions)) return miss('conditions ' + JSON.stringify(conditions));
    if (meta.node !== process.version || meta.cwd !== process.cwd()) return miss('node/cwd ' + process.version + ' ' + process.cwd());
    if (meta.nodeOptions !== (process.env.NODE_OPTIONS ?? '')) return miss('nodeOptions');
    if (!sameStringArray(meta.execArgv, process.execArgv)) return miss('execArgv ' + JSON.stringify(process.execArgv));
    // tool files (esbuild package + JS API); hashes differ only with real dependency changes
    for (const [file, hash] of manifest.tools) {
      let buf; try { buf = await readFile(file); } catch { return miss('tool missing ' + file); }
      if (H(buf) !== hash) return miss('tool hash ' + file);
    }
    // 1) directories: entries (names/types/symlink targets) + real paths, only under /opt/pi-roam
    const validateDirs = async () => {
      let dirBad = 0;
      const badDirs = [];
      for (let i = 0; i < manifest.dirs.length; i += DIR_CHUNK) {
        await Promise.all(manifest.dirs.slice(i, i + DIR_CHUNK).map(async ([dir, real, hash]) => {
          if (!(dir === '/opt/pi-roam' || dir.startsWith('/opt/pi-roam/'))) { dirBad++; badDirs.push([dir, 'outside']); return; }
          const got = await dirDigest(dir);
          if (got !== hash) { dirBad++; badDirs.push([dir, 'hash', got, hash]); return; }
          let r; try { r = await realpath(dir); } catch { dirBad++; badDirs.push([dir, 'real-error']); return; }
          if (r !== real) { dirBad++; badDirs.push([dir, 'real', r, real]); }
        }));
        if (dirBad) break;
      }
      return { dirBad, badDirs };
    };
    let dirCheck = await validateDirs();
    if (dirCheck.dirBad) {
      // One retry: transient I/O errors under PRoot/concurrency; a real change still fails again.
      await new Promise((resolve) => setTimeout(resolve, 20));
      dirCheck = await validateDirs();
    }
    if (dirCheck.dirBad) {
      if (DEBUG) process.stderr.write('[base-cache] bad dirs ' + JSON.stringify(dirCheck.badDirs.slice(0, 5)) + '\n');
      return miss('dirs ' + dirCheck.dirBad);
    }
    // 2) package.json contents in listed dirs
    let pjBad = 0;
    for (let i = 0; i < manifest.packageJsons.length; i += CHUNK) {
      await Promise.all(manifest.packageJsons.slice(i, i + CHUNK).map(async ([file, hash]) => {
        try { if (H(await readFile(file)) !== hash) pjBad++; } catch { pjBad++; }
      }));
      if (pjBad) return miss('packageJsons ' + pjBad);
    }
    // 3) every input file esbuild read: regular file (not a link) and exact bytes
    let inBad = 0;
    for (let i = 0; i < manifest.inputs.length; i += CHUNK) {
      await Promise.all(manifest.inputs.slice(i, i + CHUNK).map(async ([file, hash]) => {
        try {
          const st = await lstat(file);
          if (!st.isFile()) { inBad++; return; }
          if (H(await readFile(file)) !== hash) inBad++;
        } catch { inBad++; }
      }));
      if (inBad) return miss('inputs ' + inBad);
    }
    // 4) outputs (prebuilt files): exact size + content hash; build files in memory
    const files = new Map();
    let outBad = 0;
    const outList = manifest.outputs;
    const loaded = new Array(outList.length);
    for (let i = 0; i < outList.length; i += CHUNK) {
      await Promise.all(outList.slice(i, i + CHUNK).map(async ([path, mime, rel, size, hash], k) => {
        const idx = i + k;
        try {
          if (!rel || rel.includes('..') || rel.startsWith('/')) { outBad++; return; }
          const abs = join(FILES, rel);
          const buf = await readFile(abs);
          if (buf.byteLength !== size || H(buf) !== hash) { outBad++; return; }
          loaded[idx] = { path, mime, bytes: new Uint8Array(buf) };
        } catch { outBad++; }
      }));
      if (outBad) return miss('outputs ' + outBad);
    }
    for (const item of loaded) {
      if (item === undefined) return miss('output item');
      files.set(item.path, { mime: item.mime, bytes: item.bytes });
    }
    const inputs = new Map(manifest.inputs);
    const { hash, script, style, preload } = manifest.base;
    if (DEBUG) process.stderr.write('[base-cache] hit validate_ms=' + Math.round(performance.now() - t0) + ' outputs=' + files.size + '\n');
    return {
      hash,
      script,
      ...(style === undefined ? {} : { style }),
      preload: [...preload],
      files,
      inputs,
    };
  } catch (error) {
    if (DEBUG) process.stderr.write('[base-cache] miss: ' + String(error && error.message || error) + '\n');
    return undefined;
  }
}
