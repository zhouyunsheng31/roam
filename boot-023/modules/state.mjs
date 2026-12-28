// fast23 shared verification state (boot-023).
// Records, per file, the metadata signature (dev/ino/size/mtimeNs/ctimeNs) that was observed
// together with the SHA-256 of the content actually read from that same signature. A later start
// may skip reading a file only when its current lstat signature matches the recorded one AND the
// recorded content hash equals the cache's expected hash. Anything else re-reads and re-hashes.
// A baseline is never recorded without a real content read; a cache expectation mismatch is
// remembered with the real content hash so it keeps missing (never silently hits).
import { createHash } from 'node:crypto';
import { mkdir, readFile, writeFile, rename, lstat, readdir, readlink, realpath } from 'node:fs/promises';
import { dirname, join } from 'node:path';

export const DEBUG = process.env.PI_ROAM_FAST23_DEBUG === '1';
export const STATE_PATH = process.env.PI_ROAM_FAST23_STATE ||
  join(process.env.HOME || '/root', '.pi/roam/cache/fast23-state.json');
const SCHEMA = 1;

let state; // {schema, files:{path:[sig,hash]}, dirs:{path:[sig,digest,real]}}
let dirty = false;
let writeChain = Promise.resolve();
const stats = { fileHits: 0, fileReads: 0, fileMiss: 0, dirHits: 0, dirReads: 0, dirMiss: 0, indexHits: 0 };

function empty() { return { schema: SCHEMA, files: {}, dirs: {} }; }
function ensure() {
  if (state !== undefined) return state;
  try {
    const raw = requireRead(STATE_PATH);
    const p = JSON.parse(raw);
    if (p && p.schema === SCHEMA && p.files && typeof p.files === 'object' && p.dirs && typeof p.dirs === 'object') {
      state = { schema: SCHEMA, files: p.files, dirs: p.dirs };
    } else state = empty();
  } catch {
    state = empty();
  }
  return state;
}
// Keep the sync read isolated so a missing file is not an error path elsewhere.
import { readFileSync } from 'node:fs';
function requireRead(p) { return readFileSync(p, 'utf8'); }
// Android scans the packaged tree with native lstat in parallel with Node boot and
// leaves only current signatures for entries this state already verified before.
// It never supplies hashes or expected values. A missing, stale, malformed or
// incomplete index just falls back to the guest's own lstat path below.
let launchIndex;
function indexEntry(path, kind) {
  if (launchIndex === undefined) {
    launchIndex = new Map();
    const name = process.env.ROAM_LAUNCH_INDEX || '';
    if (/^roam-start-[0-9a-f-]{36}$/.test(name)) {
      try {
        const e = requireEntry();
        const raw = requireRead(join(process.env.HOME || '/root', '.pi/roam/cache', name));
        for (const line of raw.split('\n')) {
          const tab = line.indexOf('\t');
          if (tab <= 0) continue;
          const p = line.slice(0, tab), sig = line.slice(tab + 1);
          const file = e.files[p], folder = e.dirs[p];
          if (Array.isArray(file) && file[0] === sig) launchIndex.set('f:' + p, sig);
          else if (Array.isArray(folder) && folder[0] === sig) launchIndex.set('d:' + p, sig);
        }
        if (DEBUG) process.stderr.write('[fast23] launch index entries=' + launchIndex.size + '\n');
      } catch { /* normal path */ }
    }
  }
  const key = (kind === 'files' ? 'f:' : 'd:') + path;
  const sig = launchIndex.get(key);
  if (sig !== undefined) launchIndex.delete(key);
  return sig;
}


export function sigOf(st) {
  return `${st.dev}:${st.ino}:${st.size}:${st.mtimeNs}:${st.ctimeNs}`;
}
export function sha256Buf(buf) {
  return createHash('sha256').update(buf).digest('hex');
}
const transient = (error) => { const c = error && error.code; return !(c === 'ENOENT' || c === 'ENOTDIR'); };
async function retryFs(fn, tries = 3, delayMs = 15) {
  let last;
  for (let i = 0; i < tries; i++) {
    try { return await fn(); } catch (error) {
      last = error;
      if (!transient(error) || i + 1 === tries) throw error;
      await new Promise((r) => setTimeout(r, delayMs * (i + 1)));
    }
  }
  throw last;
}
export function markDirty() { dirty = true; }
export function getStats() { return { ...stats }; }
export function snapshotStats() { return { ...stats }; }
export function deltaStats(before) {
  const d = {};
  for (const k of Object.keys(stats)) d[k] = stats[k] - before[k];
  return d;
}

async function readHashAttempt(path, requireRealpath) {
  const pre = indexEntry(path, 'files');
  if (pre !== undefined) {
    const e = requireEntry().files[path];
    if (Array.isArray(e) && e[0] === pre && typeof e[1] === 'string' && (!requireRealpath || e[2] === 1)) {
      stats.fileHits++; stats.indexHits++;
      return { kind: 'hit', sig: pre, hash: e[1] };
    }
  }
  let st1;
  try { st1 = await retryFs(() => lstat(path, { bigint: true })); } catch { return { kind: 'error' }; }
  if (!st1.isFile()) return { kind: 'not-file' };
  const sig1 = sigOf(st1);
  let entry = requireEntry().files[path];
  if (Array.isArray(entry) && entry[0] === sig1 && typeof entry[1] === 'string' &&
      (!requireRealpath || entry[2] === 1)) {
    stats.fileHits++;
    return { kind: 'hit', sig: sig1, hash: entry[1] };
  }
  let buf;
  try { buf = await retryFs(() => readFile(path)); } catch { return { kind: 'error' }; }
  if (requireRealpath) {
    let real;
    try { real = await retryFs(() => realpath(path)); } catch { return { kind: 'error' }; }
    if (real !== path) return { kind: 'not-real', real };
  }
  const hash = sha256Buf(buf);
  stats.fileReads++;
  const s = requireEntry();
  s.files[path] = requireRealpath ? [sig1, hash, 1] : [sig1, hash];
  dirty = true;
  return { kind: 'read', sig: sig1, hash, buf };
}
function requireEntry() {
  // Avoid name clash with the async readFile import: this returns the in-memory state.
  if (state === undefined) ensure();
  return state;
}

/** Content hash of a regular file, using a verified metadata signature when available. */
export async function verifiedHash(path, options = {}) {
  const requireRealpath = options.requireRealpath === true;
  for (let attempt = 0; attempt < 2; attempt++) {
    const r = await readHashAttempt(path, requireRealpath);
    if (r.kind === 'hit') return { ok: true, hash: r.hash, sig: r.sig, hit: true };
    if (r.kind === 'read') return { ok: true, hash: r.hash, sig: r.sig, hit: false };
    if (r.kind === 'changed') continue; // raced a write; check the new signature once more
    return { ok: false, reason: r.kind };
  }
  return { ok: false, reason: 'changed' };
}

/** Whole-file buffer verified against expectedHash; returns the buffer for the caller to serve. */
export async function verifiedBuffer(path, expectedHash) {
  for (let attempt = 0; attempt < 2; attempt++) {
    let st1;
    try { st1 = await retryFs(() => lstat(path, { bigint: true })); } catch { return { ok: false, reason: 'lstat' }; }
    if (!st1.isFile()) return { ok: false, reason: 'not-file' };
    const sig1 = sigOf(st1);
    const entry = requireEntry().files[path];
    let buf;
    try { buf = await retryFs(() => readFile(path)); } catch { return { ok: false, reason: 'read' }; }
    let st2;
    try { st2 = await retryFs(() => lstat(path, { bigint: true })); } catch { return { ok: false, reason: 'lstat2' }; }
    if (!st2.isFile() || sigOf(st2) !== sig1) continue;
    if (Array.isArray(entry) && entry[0] === sig1) {
      if (entry[1] !== expectedHash) return { ok: false, reason: 'hash-mismatch', hash: entry[1] };
      stats.fileHits++;
      return { ok: true, buf, hash: entry[1], hit: true };
    }
    const hash = sha256Buf(buf);
    stats.fileReads++;
    const s = requireEntry();
    s.files[path] = [sig1, hash];
    dirty = true;
    if (hash !== expectedHash) return { ok: false, reason: 'hash-mismatch', hash };
    return { ok: true, buf, hash, hit: false };
  }
  return { ok: false, reason: 'changed' };
}

/** Chord's directory digest text/hash (same bytes as Chord 1.12 FacetCache / boot-022 loader). */
export async function dirDigest(dir) {
  let ents;
  try { ents = await retryFs(() => readdir(dir, { withFileTypes: true })); } catch { return null; }
  ents.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
  let text = '';
  for (const e of ents) {
    const type = e.isDirectory() ? 'd' : e.isSymbolicLink() ? 'l' : e.isFile() ? 'f' : 'o';
    text += e.name + '\t' + type;
    if (type === 'l') {
      try { text += '\t' + await retryFs(() => readlink(join(dir, e.name))); } catch { text += '\t?'; }
    }
    text += '\n';
  }
  return createHash('sha256').update(text).digest('hex');
}

/**
 * Validate a base manifest directory: expected digest + realpath.
 * Fast path only when its recorded signature matches and recorded digest/real match.
 */
export async function verifyDirExpected(dir, expectedDigest, expectedReal) {
  const pre = indexEntry(dir, 'dirs');
  if (pre !== undefined) {
    const e = requireEntry().dirs[dir];
    if (Array.isArray(e) && e[0] === pre && e[1] === expectedDigest && e[2] === expectedReal) {
      stats.dirHits++; stats.indexHits++;
      return { ok: true, hit: true };
    }
  }
  let st;
  try { st = await retryFs(() => lstat(dir, { bigint: true })); } catch { return { ok: false, reason: 'lstat' }; }
  if (!st.isDirectory()) return { ok: false, reason: 'not-dir' };
  const sig = sigOf(st);
  const entry = requireEntry().dirs[dir];
  if (Array.isArray(entry) && entry[0] === sig && entry[1] === expectedDigest && entry[2] === expectedReal) {
    stats.dirHits++;
    return { ok: true, hit: true };
  }
  const digest = await dirDigest(dir);
  if (digest === null) return { ok: false, reason: 'readdir' };
  let real;
  try { real = await retryFs(() => realpath(dir)); } catch { return { ok: false, reason: 'realpath' }; }
  stats.dirReads++;
  if (digest !== expectedDigest || real !== expectedReal) return { ok: false, reason: 'mismatch' };
  requireEntry().dirs[dir] = [sig, digest, real];
  dirty = true;
  return { ok: true, hit: false };
}

/**
 * Facet source directory stability check. First observation records the directory digest after
 * inputs were verified (changed:false). Later signature changes are re-digested; a digest/real
 * change reports changed:true so every cache entry reading files in it is forced to rebuild.
 */
export async function checkFacetDir(dir) {
  const pre = indexEntry(dir, 'dirs');
  if (pre !== undefined) {
    const e = requireEntry().dirs[dir];
    if (Array.isArray(e) && e[0] === pre) {
      stats.dirHits++; stats.indexHits++;
      return { ok: true, changed: false, hit: true };
    }
  }
  let st;
  try { st = await retryFs(() => lstat(dir, { bigint: true })); } catch { return { ok: false, changed: true, hit: false, reason: 'lstat' }; }
  if (!st.isDirectory()) return { ok: false, changed: true, hit: false, reason: 'not-dir' };
  const sig = sigOf(st);
  const entry = requireEntry().dirs[dir];
  if (Array.isArray(entry) && entry[0] === sig) {
    stats.dirHits++;
    return { ok: true, changed: false, hit: true };
  }
  const digest = await dirDigest(dir);
  if (digest === null) return { ok: false, changed: true, reason: 'readdir' };
  let real;
  try { real = await retryFs(() => realpath(dir)); } catch { return { ok: false, changed: true, reason: 'realpath' }; }
  stats.dirReads++;
  const s = requireEntry();
  if (!Array.isArray(entry)) {
    s.dirs[dir] = [sig, digest, real];
    dirty = true;
    return { ok: true, changed: false, hit: false }; // first baseline: inputs were verified separately
  }
  if (entry[1] !== digest || entry[2] !== real) {
    s.dirs[dir] = [sig, digest, real];
    dirty = true;
    return { ok: true, changed: true, hit: false };
  }
  entry[0] = sig; // mtime/ctime changed but entries are identical
  dirty = true;
  return { ok: true, changed: false, hit: false };
}

/** Persist state atomically (only when it changed); serialized so concurrent batches do not interleave writes. */
export function flushState() {
  const s = requireEntry();
  if (!dirty) return writeChain;
  dirty = false;
  let snap;
  try { snap = JSON.stringify(s); } catch { dirty = true; return writeChain; }
  const tmp = `${STATE_PATH}.${process.pid}.tmp`;
  writeChain = writeChain.then(async () => {
    try {
      await mkdir(dirname(STATE_PATH), { recursive: true });
      await writeFile(tmp, snap, 'utf8');
      await rename(tmp, STATE_PATH);
    } catch {
      dirty = true;
    }
  });
  return writeChain;
}

export function stateSummary() {
  const s = requireEntry();
  return { schema: s.schema, files: Object.keys(s.files).length, dirs: Object.keys(s.dirs).length, path: STATE_PATH, stats: getStats() };
}

let flushTimer;
let baseDone = false;
/** Debounced, non-blocking flush: state is persisted after the page route's validation, without holding up first paint. */
export function scheduleFlush(delayMs = 100) {
  if (flushTimer !== undefined) return;
  flushTimer = setTimeout(() => {
    flushTimer = undefined;
    void flushState();
  }, delayMs);
  if (typeof flushTimer.unref === 'function') flushTimer.unref();
}
/** Called by the base loader when its validation finished (the first page's startup is essentially done). */
export function markBaseDone() {
  baseDone = true;
  scheduleFlush(100);
}
export function isBaseDone() { return baseDone; }
