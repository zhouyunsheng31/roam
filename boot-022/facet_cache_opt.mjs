// Optimized production facet cache (same key/format/contract as Chord 1.12.0 FacetCache).
// Lives under /opt/pi-roam-cache so it ships with the payload cache (no node_modules edit).
// Differences from Chord's FacetCache:
//  - validates a batch's distinct input files once (content hash + lstat/realpath signature) instead of
//    re-reading/re-hashing shared plugin/API files for every facet; signatures are rechecked for every
//    new batch (edit/apply/restart still invalidates; the content hash is kept keyed by the lstat signature);
//  - loads Chord's buildFacet lazily, only when a real build is needed.
// Same cache format: <dir>/<key>/<contentHash(kept json)>.json, assets base64, inputs [{file,hash}].
import { createHash, randomUUID } from "node:crypto";
import { readFileSync } from "node:fs";
import { lstat, mkdir, readdir, readFile, realpath, rename, writeFile } from "node:fs/promises";
import { isAbsolute, join, relative, sep } from "node:path";
import { awaitWithContext } from "../pi-roam/node_modules/@earendil-works/chord/dist/context/index.js";

const KEPT = ".json";
const esbuildVersion = JSON.parse(readFileSync(new URL("../pi-roam/node_modules/esbuild/package.json", import.meta.url), "utf8")).version;

function leaves(rest) {
    return rest === ".." || rest.startsWith(`..${sep}`) || isAbsolute(rest);
}
/** Chord discover.js within(): dir is path itself or inside it. */
function within(dir, path) {
    return !leaves(relative(dir, path));
}
/** Chord discover.js inside(): path is strictly inside dir. */
function inside(dir, path) {
    const rest = relative(dir, path);
    return rest !== "" && !leaves(rest);
}
function linkedRepositories(own, options) {
    const linked = (options.plugins ?? []).filter(({ root, repo, layout }) => root === own.root && layout === "directory" && !inside(root, repo));
    return [...new Set(linked.map(({ repo }) => repo))];
}
function contentHash(bytes) {
    return createHash("sha256").update(bytes).digest("hex");
}
let __buildFacet;
async function loadBuildFacet() {
    __buildFacet ??= (await import("../pi-roam/node_modules/@earendil-works/chord/dist/node/plugins/build.js")).buildFacet;
    return __buildFacet;
}

/** Paths validated in the current batch (shared across concurrent facet lookups); cleared when the batch settles. */
const CHECKING = new Map();
/** Content hashes by path, valid while the lstat signature (dev, ino, size, mtimeNs, ctimeNs) matches. */
const HASHES = new Map();
let active = 0;
let batchStart = 0, batchCalls = 0, batchReads = 0, batchShared = 0, batchReused = 0;
const DEBUG = process.env.PI_ROAM_BASE_CACHE_DEBUG === '1';

async function signatureOf(path) {
    let pending = CHECKING.get(path);
    if (pending === undefined) {
        pending = (async () => {
            try {
                if ((await realpath(path)) !== path)
                    return undefined;
                const st = await lstat(path, { bigint: true });
                if (!st.isFile())
                    return undefined;
                return `${st.dev}:${st.ino}:${st.size}:${st.mtimeNs}:${st.ctimeNs}`;
            }
            catch {
                return undefined;
            }
        })();
        CHECKING.set(path, pending);
    }
    return await pending;
}
async function hashOf(path) {
    try {
        const signature = await signatureOf(path);
        if (signature === undefined)
            return undefined;
        const kept = HASHES.get(path);
        if (kept !== undefined && kept.signature === signature) {
            batchShared++;
            return await kept.promise;
        }
        batchReads++;
        const promise = readFile(path).then(contentHash);
        HASHES.set(path, { signature, promise });
        try {
            return await promise;
        }
        catch {
            HASHES.delete(path);
            return undefined;
        }
    }
    catch {
        return undefined;
    }
}

export class FacetCache {
    #dir;
    #under;
    #kept = new Map();
    #building = new Map();
    constructor(options) {
        this.#dir = options.dir;
        this.#under = options.under;
    }
    async facet(plugin, kind, options, context) {
        if (active === 0) { batchStart = performance.now(); batchCalls = batchReads = batchShared = batchReused = 0; }
        active++; batchCalls++;
        try {
            if (!this.#unchanging(plugin, options)) {
                const buildFacet = await loadBuildFacet();
                return await buildFacet(plugin, kind, options, context);
            }
            const key = keyOf(plugin, kind, options);
            for (;;) {
                const kept = await this.#take(key);
                if (kept !== undefined)
                    return kept;
                const building = this.#building.get(key);
                if (building === undefined)
                    return await this.#build(key, plugin, kind, options, context);
                await awaitWithContext(building, context);
            }
        }
        finally {
            if (--active === 0) {
                CHECKING.clear();
                if (DEBUG) process.stderr.write('[facet-cache-opt] batch calls=' + batchCalls + ' reads=' + batchReads + ' shared_hash=' + batchShared + ' ms=' + Math.round(performance.now() - batchStart) + '\n');
            }
        }
    }
    #unchanging(plugin, options) {
        const places = [plugin.root, plugin.dir, plugin.repo, ...linkedRepositories(plugin, options)];
        const files = options.api?.files;
        if (files !== undefined)
            places.push(files.dir);
        if (options.hostExports !== undefined)
            places.push(options.hostExports.resolution.dir);
        return places.every((place) => this.#under.some((dir) => within(dir, place)));
    }
    async #take(key) {
        let kept = this.#kept.get(key);
        if (kept === undefined) {
            kept = new Map();
            this.#kept.set(key, kept);
        }
        for (const name of await namesOf(join(this.#dir, key))) {
            if (!name.endsWith(KEPT))
                continue;
            let each = kept.get(name);
            if (each === undefined) {
                each = await readKept(join(this.#dir, key, name));
                if (each === undefined)
                    continue;
                kept.set(name, each);
            }
            if (await fits(each))
                return builtOf(each);
        }
        return undefined;
    }
    async #build(key, plugin, kind, options, context) {
        const ended = Promise.withResolvers();
        this.#building.set(key, ended.promise);
        try {
            const buildFacet = await loadBuildFacet();
            const built = await buildFacet(plugin, kind, options, context);
            if (built.kind === "script" && built.links.length === 0 && built.tops.length === 0)
                await this.#write(key, built);
            return built;
        }
        finally {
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
            await mkdir(dir).catch((error) => {
                if (error.code !== "EEXIST")
                    throw error;
            });
            const aside = join(dir, `${name}.${process.pid}.${randomUUID()}.tmp`);
            await writeFile(aside, text);
            await rename(aside, join(dir, name));
        }
        catch {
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
async function fits(kept) {
    for (const { file, hash } of kept.inputs)
        if ((await hashOf(file)) !== hash)
            return false;
    return true;
}
function builtOf(kept) {
    return {
        ...kept,
        assets: kept.assets.map(({ name, bytes }) => ({ name, bytes: new Uint8Array(Buffer.from(bytes, "base64")) })),
    };
}
function readKept(path) {
    try {
        return JSON.parse(readFileSync(path, "utf8"));
    }
    catch {
        return undefined;
    }
}
async function namesOf(dir) {
    try {
        return await readdir(dir);
    }
    catch {
        return [];
    }
}
function base64(bytes) {
    return Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength).toString("base64");
}
