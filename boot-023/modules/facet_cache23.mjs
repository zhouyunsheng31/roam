// boot-023 production facet cache (same key/format/contract as Chord 1.12.0 FacetCache).
// Drop-in successor of boot-022 facet_cache_opt.mjs, with:
//  - per-batch unique verification of inputs through fast23 state: unchanged verified files cost
//    only an lstat; a metadata change re-reads and re-hashes that file; content mismatch rebuilds;
//  - parent-directory stability: a new/removed/renamed file in a directory holding a facet's
//    inputs forces that entry to rebuild (so a new file shadowing an import is not served stale);
//  - unchanged cache JSON format and write path; hot-apply / user plugins keep working.
import { createHash, randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { lstat, mkdir, readdir, readFile, realpath, rename, writeFile } from "node:fs/promises";
import { dirname, isAbsolute, join, relative, sep } from "node:path";
import { awaitWithContext } from "../pi-roam/node_modules/@earendil-works/chord/dist/context/index.js";
import {
  verifiedHash, checkFacetDir, scheduleFlush, isBaseDone, DEBUG,
} from "./fast23/state.mjs";

const KEPT = ".json";
const TRACE = process.env.PI_ROAM_FAST23_TRACE === "1";
// The bundled extra plugin(s) are seeded here; user plugins remain verified the same way
// (content hashes + directory entries + metadata signatures), so real-time edits still invalidate.
const USER_PLUGIN_ROOT = `${process.env.HOME || "/root"}/.pi/roam/plugins`;
const TRACKED_DIR_ROOTS = ["/opt/pi-roam/plugins", USER_PLUGIN_ROOT];
const esbuildVersion = JSON.parse(readFileSync(new URL("../pi-roam/node_modules/esbuild/package.json", import.meta.url), "utf8")).version;

function leaves(rest) {
  return rest === ".." || rest.startsWith(`..${sep}`) || isAbsolute(rest);
}
function within(dir, path) { return !leaves(relative(dir, path)); }
function inside(dir, path) { const rest = relative(dir, path); return rest !== "" && !leaves(rest); }
function linkedRepositories(own, options) {
  const linked = (options.plugins ?? []).filter(({ root, repo, layout }) => root === own.root && layout === "directory" && !inside(root, repo));
  return [...new Set(linked.map(({ repo }) => repo))];
}
function contentHash(bytes) { return createHash("sha256").update(bytes).digest("hex"); }
let __buildFacet;
async function loadBuildFacet() {
  __buildFacet ??= (await import("../pi-roam/node_modules/@earendil-works/chord/dist/node/plugins/build.js")).buildFacet;
  return __buildFacet;
}

// Per-batch dedupe: cleared when the last concurrent facet() in a batch settles.
// Directories observed changed in this process: keep every facet entry reading them missing for
// this process's reloads even after the persisted directory digest was updated.
const DIRTY_DIRS = new Set();
const BATCH = {
  active: 0,
  files: new Map(), // path -> Promise<verifiedHash result>
  dirs: new Map(),  // dir -> Promise<{ok,changed,hit}>
  calls: 0, reads: 0, hits: 0, dirReads: 0, dirHits: 0, builds: 0,
  start: 0,
};
function batchHash(path) {
  let p = BATCH.files.get(path);
  if (p === undefined) {
    p = verifiedHash(path, { requireRealpath: true }).then((r) => {
      if (r.ok) { if (r.hit) BATCH.hits++; else BATCH.reads++; }
      return r;
    });
    BATCH.files.set(path, p);
  }
  return p;
}
function batchDir(dir) {
  let p = BATCH.dirs.get(dir);
  if (p === undefined) {
    p = checkFacetDir(dir).then((r) => {
      if (r && r.ok) { if (r.hit) BATCH.dirHits++; else BATCH.dirReads++; }
      return r;
    });
    BATCH.dirs.set(dir, p);
  }
  return p;
}

export class FacetCache {
  #dir;
  #under;
  #kept = new Map();
  #building = new Map();
  constructor(options) {
    this.#dir = options.dir;
    this.#under = [...options.under, USER_PLUGIN_ROOT];
  }
  async facet(plugin, kind, options, context) {
    if (BATCH.active === 0) {
      BATCH.start = performance.now();
      BATCH.calls = BATCH.reads = BATCH.hits = BATCH.dirReads = BATCH.dirHits = BATCH.builds = 0;
    }
    BATCH.active++;
    BATCH.calls++;
    if (TRACE) process.stderr.write(`[f23t] ${Date.now()} facet ${kind} ${plugin.name}\n`);
    try {
      if (!this.#unchanging(plugin, options)) {
        const buildFacet = await loadBuildFacet();
        return await buildFacet(plugin, kind, options, context);
      }
      const key = keyOf(plugin, kind, options);
      for (;;) {
        const kept = await this.#take(key);
        if (kept !== undefined) return kept;
        const building = this.#building.get(key);
        if (building === undefined) return await this.#build(key, plugin, kind, options, context);
        await awaitWithContext(building, context);
      }
    } finally {
      if (--BATCH.active === 0) {
        const uniqueFiles = BATCH.files.size;
        const uniqueDirs = BATCH.dirs.size;
        BATCH.files = new Map();
        BATCH.dirs = new Map();
        if (isBaseDone()) scheduleFlush(100);
        if (DEBUG) {
          process.stderr.write(`[facet-cache-fast23] batch calls=${BATCH.calls} uniqueFiles=${uniqueFiles} ` +
            `uniqueDirs=${uniqueDirs} reads=${BATCH.reads} stateHits=${BATCH.hits} dirReads=${BATCH.dirReads} ` +
            `dirHits=${BATCH.dirHits} built=${BATCH.builds} ms=${Math.round(performance.now() - BATCH.start)}\n`);
        }
      }
    }
  }
  #unchanging(plugin, options) {
    const places = [plugin.root, plugin.dir, plugin.repo, ...linkedRepositories(plugin, options)];
    const files = options.api?.files;
    if (files !== undefined) places.push(files.dir);
    if (options.hostExports !== undefined) places.push(options.hostExports.resolution.dir);
    return places.every((place) => this.#under.some((dir) => within(dir, place)));
  }
  async #take(key) {
    let kept = this.#kept.get(key);
    if (kept === undefined) {
      kept = new Map();
      this.#kept.set(key, kept);
    }
    for (const name of await namesOf(join(this.#dir, key))) {
      if (!name.endsWith(KEPT)) continue;
      let each = kept.get(name);
      if (each === undefined) {
        each = await readKept(join(this.#dir, key, name));
        if (each === undefined) continue;
        kept.set(name, each);
      }
      if (await fits(each)) return builtOf(each);
    }
    return undefined;
  }
  async #build(key, plugin, kind, options, context) {
    const ended = Promise.withResolvers();
    this.#building.set(key, ended.promise);
    try {
      const buildFacet = await loadBuildFacet();
      BATCH.builds++;
      if (process.env.PI_ROAM_FAST23_TRACE === '1') process.stderr.write(`[f23build] ${Date.now()} ${kind} ${plugin.name}\n`);
      const built = await buildFacet(plugin, kind, options, context);
      if (built.kind === "script" && built.links.length === 0 && built.tops.length === 0)
        await this.#write(key, built);
      return built;
    } finally {
      this.#building.delete(key);
      ended.resolve();
    }
  }
  async #write(key, built) {
    const kept = { ...built, assets: built.assets.map(({ name, bytes }) => ({ name, bytes: base64(bytes) })) };
    const text = JSON.stringify(kept);
    const name = `${contentHash(Buffer.from(text))}${KEPT}`;
    const dir = join(this.#dir, key);
    try {
      await mkdir(dir).catch((error) => { if (error.code !== "EEXIST") throw error; });
      const aside = join(dir, `${name}.${process.pid}.${randomUUID()}.tmp`);
      await writeFile(aside, text);
      await rename(aside, join(dir, name));
    } catch {
      return;
    }
    this.#kept.get(key).set(name, kept);
  }
}
function keyOf(plugin, kind, options) {
  const { api } = options;
  const files = api?.files;
  const parts = [
    process.version,
    esbuildVersion,
    kind,
    options.platform,
    options.hostPackages,
    options.publicPath ?? "/",
    api === undefined ? null : [api.name, api.versions],
    files === undefined ? null : [files.dir, files.modules, files.conditions ?? []],
    options.hostExports?.resolution ?? null,
    linkedRepositories(plugin, options),
    plugin.name,
    plugin.layout,
    plugin.root,
    plugin.dir,
    plugin.repo,
    plugin.facets[kind] ?? null,
    plugin.package ?? null,
  ];
  return contentHash(Buffer.from(JSON.stringify(parts)));
}

const DIRS_OF = new WeakMap();
function dirsOf(kept) {
  let dirs = DIRS_OF.get(kept);
  if (dirs === undefined) {
    const set = new Set();
    for (const { file } of kept.inputs) {
      let d = dirname(file);
      // Immediate parent plus every ancestor inside the shipped plugin tree: adding/removing a
      // nested file or directory anywhere over an input changes one of these directory entries.
      while (TRACKED_DIR_ROOTS.some((root) => d === root || d.startsWith(root + '/'))) {
        if (set.has(d)) break;
        set.add(d);
        const up = dirname(d);
        if (up === d) break;
        d = up;
      }
    }
    dirs = [...set];
    DIRS_OF.set(kept, dirs);
  }
  return dirs;
}
async function fits(kept) {
  // Directory entry changes (add/remove/rename) in any directory holding an input force a rebuild.
  for (const dir of dirsOf(kept)) {
    if (DIRTY_DIRS.has(dir)) return false;
    const r = await batchDir(dir);
    if (r.changed || !r.ok) {
      if (process.env.PI_ROAM_FAST23_TRACE === '1') process.stderr.write(`[f23tdir] ${Date.now()} changed dir=${dir} changed=${r.changed} ok=${r.ok}\n`);
      DIRTY_DIRS.add(dir);
      return false;
    }
  }
  for (const { file, hash } of kept.inputs) {
    const r = await batchHash(file);
    if (!r.ok || r.hash !== hash) return false;
  }
  return true;
}
function builtOf(kept) {
  return {
    ...kept,
    assets: kept.assets.map(({ name, bytes }) => ({ name, bytes: new Uint8Array(Buffer.from(bytes, "base64")) })),
  };
}
function readKept(path) {
  try { return JSON.parse(readFileSync(path, "utf8")); } catch { return undefined; }
}
async function namesOf(dir) {
  try { return await readdir(dir); } catch { return []; }
}
function base64(bytes) {
  return Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength).toString("base64");
}
