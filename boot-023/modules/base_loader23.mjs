// boot-023 base loader: same validation contract as boot-022 base_loader.mjs, but:
//  - per-file verification uses the fast23 state: a file is read+hashed on first use / when its
//    metadata signature changes; unchanged verified files only cost one lstat;
//  - directories use the same state: unchanged directory signatures skip readdir/realpath;
//    a changed directory is re-digested and compared with the manifest's digest;
//  - the 443 prebuilt outputs are read from one pack file (base.pack) with an index; the pack's
//    own SHA-256 is verified on first use and its metadata signature on later starts;
//  - on any real mismatch returns undefined (main.js falls back to the original buildBase),
//    and if the pack itself is missing/corrupt delegates to the original starter loader.
import { createHash } from 'node:crypto';
import { readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';
import {
  verifiedHash, verifiedBuffer, verifyDirExpected, markBaseDone, isBaseDone, DEBUG,
} from './state.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const MANIFEST = join(HERE, 'manifest.json');
const ORIGINAL_LOADER = join(HERE, '..', 'base', 'loader.mjs');
const SCHEMA = 1;
const CHUNK = 64;
const BASE_LOG = process.env.PI_ROAM_BASE_CACHE_DEBUG === '1';

const miss = (why) => {
  if (DEBUG) process.stderr.write('[fast23] base miss: ' + why + '\n');
  if (BASE_LOG) process.stderr.write('[base-cache] miss: ' + why + '\n');
  return undefined;
};
const sameStringArray = (a, b) =>
  Array.isArray(a) && Array.isArray(b) && a.length === b.length && a.every((v, i) => v === b[i]);

let originalLoader;
async function fallbackOriginal(request) {
  try {
    originalLoader ??= await import(new URL('../base/loader.mjs', import.meta.url).href);
    return await originalLoader.loadBase(request);
  } catch (error) {
    if (DEBUG) process.stderr.write('[fast23] original base loader failed: ' + String(error?.message || error) + '\n');
    return undefined;
  }
}

async function loadBaseInner(request) {
  const t0 = DEBUG ? performance.now() : 0;
  let localFileHits = 0, localFileReads = 0, localDirHits = 0, localDirReads = 0;
  try {
    const { entry, platform, prefix, resolution } = request;
    if (resolution?.tsconfig !== undefined) return miss('tsconfig');
    const manifest = JSON.parse(await readFile(MANIFEST, 'utf8'));
    if (manifest?.schema !== SCHEMA || manifest.meta?.schema !== SCHEMA) return miss('schema');
    const { meta } = manifest;
    if (meta.entry !== entry || meta.platform !== platform || meta.prefix !== prefix) return miss('entry/platform/prefix');
    if (meta.entry !== '/opt/pi-roam/dist/src/web/page.js') return miss('entry');
    const conditions = resolution?.conditions ?? [];
    if (!sameStringArray(meta.conditions, conditions)) return miss('conditions ' + JSON.stringify(conditions));
    if (meta.node !== process.version || meta.cwd !== process.cwd()) return miss('node/cwd ' + process.version + ' ' + process.cwd());
    if (meta.nodeOptions !== (process.env.NODE_OPTIONS ?? '')) return miss('nodeOptions');
    if (!sameStringArray(meta.execArgv, process.execArgv)) return miss('execArgv ' + JSON.stringify(process.execArgv));

    // Tool files (esbuild package + JS API) verified with the same per-file state.
    for (const [file, hash] of manifest.tools) {
      const r = await verifiedHash(file);
      if (r.ok) { if (r.hit) localFileHits++; else localFileReads++; }
      if (!r.ok || r.hash !== hash) return miss('tool ' + file);
    }

    // 1) directories: entries (names/types/symlink targets) + real paths, only under /opt/pi-roam.
    // Root realpath is checked once; all other dirs rely on lstat signatures / stored realpaths.
    const rootReal = await (await import('node:fs/promises')).realpath('/opt/pi-roam').catch(() => null);
    if (rootReal !== '/opt/pi-roam') return miss('root realpath');
    const checkDirs = async () => {
      let bad = 0;
      for (let i = 0; i < manifest.dirs.length; i += CHUNK) {
        await Promise.all(manifest.dirs.slice(i, i + CHUNK).map(async ([dir, real, hash]) => {
          if (!(dir === '/opt/pi-roam' || dir.startsWith('/opt/pi-roam/'))) { bad++; return; }
          const r = await verifyDirExpected(dir, hash, real);
          if (r.ok) { if (r.hit) localDirHits++; else localDirReads++; }
          if (!r.ok) bad++;
        }));
        if (bad) break;
      }
      return bad;
    };
    let badDirs = await checkDirs();
    if (badDirs) {
      await new Promise((resolve) => setTimeout(resolve, 20));
      badDirs = await checkDirs();
    }
    if (badDirs) return miss('dirs ' + badDirs);

    // 2) package.json contents + 3) every input file esbuild read: one unique check per path.
    const expected = new Map();
    for (const [file, hash] of manifest.packageJsons) {
      const prev = expected.get(file);
      if (prev !== undefined && prev !== hash) return miss('conflicting packageJson hash ' + file);
      expected.set(file, hash);
    }
    for (const [file, hash] of manifest.inputs) {
      const prev = expected.get(file);
      if (prev !== undefined && prev !== hash) return miss('conflicting input hash ' + file);
      expected.set(file, hash);
    }
    const paths = [...expected.keys()];
    let inBad = 0;
    for (let i = 0; i < paths.length; i += CHUNK) {
      await Promise.all(paths.slice(i, i + CHUNK).map(async (file) => {
        const r = await verifiedHash(file);
        if (r.ok) { if (r.hit) localFileHits++; else localFileReads++; }
        if (!r.ok || r.hash !== expected.get(file)) inBad++;
      }));
      if (inBad) break;
    }
    if (inBad) return miss('inputs ' + inBad);

    // 4) outputs from the single pack (integrity verified via pack SHA-256, then by metadata).
    const packInfo = manifest.pack;
    if (!packInfo || typeof packInfo.path !== 'string' || typeof packInfo.sha256 !== 'string') {
      return fallbackOriginal(request);
    }
    const pack = await verifiedBuffer(packInfo.path, packInfo.sha256);
    if (!pack.ok) {
      if (DEBUG) process.stderr.write('[fast23] base pack unavailable (' + pack.reason + '); delegating original loader\n');
      return fallbackOriginal(request);
    }
    if (pack.buf.byteLength !== packInfo.bytes) return fallbackOriginal(request);
    const files = new Map();
    const len = pack.buf.byteLength;
    for (const [path, mime, offset, size, hash] of manifest.outputs) {
      if (!Number.isInteger(offset) || !Number.isInteger(size) || offset < 0 || size < 0 || offset + size > len) {
        return fallbackOriginal(request);
      }
      files.set(path, {
        mime,
        bytes: new Uint8Array(pack.buf.buffer, pack.buf.byteOffset + offset, size),
      });
    }
    const inputs = new Map(manifest.inputs);
    const { hash, script, style, preload } = manifest.base;
    markBaseDone();
    const ms = Math.round(performance.now() - t0);
    if (DEBUG) {
      process.stderr.write(`[fast23] base hit ms=${ms} outputs=${files.size} uniqueChecks=${paths.length} ` +
        `stateFileHits=${localFileHits} stateFileReads=${localFileReads} stateDirHits=${localDirHits} stateDirReads=${localDirReads} pack=${pack.hit ? 'hit' : 'read'}\n`);
    }
    // Keep the established boot-022 log line recognised by existing smoke checks.
    if (DEBUG || BASE_LOG) process.stderr.write(`[base-cache] hit validate_ms=${ms} outputs=${files.size}\n`);
    return {
      hash,
      script,
      ...(style === undefined ? {} : { style }),
      preload: [...preload],
      files,
      inputs,
    };
  } catch (error) {
    if (DEBUG) process.stderr.write('[fast23] base error: ' + String(error && error.message || error) + '\n');
    // Unexpected bug or malformed fast manifest: original loader/build remains the safe path.
    return undefined;
  }
}

/** Public entry: always marks the base validation phase finished (even on a miss) so facet state flushes. */
export async function loadBase(request) {
  try {
    return await loadBaseInner(request);
  } finally {
    markBaseDone();
  }
}
