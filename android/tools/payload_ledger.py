#!/usr/bin/env python3
"""Overlay-source, patch, cache and extra-plugin ledger for Roam Pocket payloads (0.2.1).

The payload build applies the native-home overlay from `native-home/runtime`,
runs `hot-apply/apply_hot_apply.py --staging-root` (built-in plugin Apply fix),
then runs `boot-perf/apply_prewarm.py --staging-root` which patches
`opt/pi-roam/dist/main.js` and adds `opt/pi-roam-cache/facets/*`.
This helper records the overlay source hashes, the final patched files,
prewarm cache entries, hot-apply patch metadata and extra plugin files in
payload-manifest.json, and can stream-verify them against a payload archive
or an APK's embedded payload — including the real bytes of dist/main.js
(both patch markers + patch fragments) and the environment plugin new source.
"""
import argparse
import gzip
import hashlib
import json
import os
import sys
import tarfile
import zipfile

MARKER = "pi-roam-facet-cache-v1"
PREWARM_MARK = "/* pi-roam-facet-cache-v1 */"
PREWARM_FRAGMENT = 'REAL_ROOT+"-cache/facets"'
HOT_MARK = "/* pi-roam-hot-apply-v1 */"
HOT_CLI_MARK = "/* pi-roam-hot-apply-cli-v1 */"
HOT_FUNCTION = "async refreshInstalled(context){"
HOT_APPLY_FRAGMENT = "which===EVERY_PLUGIN&&(this.#installed.clear(),await this.#watcher.refreshInstalled(live2));"
HOT_VERIFY_FRAGMENT = "await this.#watcher.refreshInstalled(live2)"
HOT_CLI_FRAGMENT = "pi-roam: the apply failed (see the lines above)"
CACHE_DIR = "opt/pi-roam-cache/facets"
BASE_CACHE_DIR = "opt/pi-roam-cache/base"
BASE_MANIFEST = BASE_CACHE_DIR + "/manifest.json"
BASE_LOADER = BASE_CACHE_DIR + "/loader.mjs"
FACET_OPT_MODULE = "opt/pi-roam-cache/facet-cache-opt.mjs"
APPLY_OPT_MARK_BASE = "/* pi-roam-base-cache-v1 */"
APPLY_OPT_MARK_FACET = "/* pi-roam-facet-cache-opt-v1 */"
APPLY_OPT_MARK_IDENTITY = "/* pi-roam-loopback-identity-v1 */"
MAX_PI_UPDATE_FILES = 20000
MAX_PI_UPDATE_BYTES = 96 * 1024 * 1024
MAX_MANIFEST_BYTES = 2 * 1024 * 1024
MAIN_JS = "opt/pi-roam/dist/main.js"
META_JSON = "opt/roam-payload.json"
EXTRA_PLUGIN_ROOT = "opt/roam-extras/plugins"
ENV_PLUGIN = "roam.environment"
ENV_NEW_PREFACE = "（手机本机 PRoot 环境与当前 Pi 会话）"
ENV_SOURCE_MARKERS = ("prompt.ts", "snapshot.ts", "worker.ts", "plugin.ts", "plugin.json")


def die(msg, code=1):
    print("payload-ledger ERROR: " + msg, file=sys.stderr)
    sys.exit(code)


def sha_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(1024 * 1024)
            if not b:
                break
            h.update(b)
    return h.hexdigest()


def tree_hash(entries, base):
    h = hashlib.sha256()
    for e in sorted(entries, key=lambda x: x["path"]):
        rel = e["path"][len(base) + 1:] if e["path"].startswith(base + "/") else e["path"]
        h.update((rel + "\0" + e["sha256"] + "\n").encode("utf-8"))
    return h.hexdigest()


def extra_tree_hash(files):
    """Hash extra plugin files with the same format build_payload.sh records:
    sorted lines `<sha256>  ./<relative path>\\n`."""
    h = hashlib.sha256()
    for f in sorted(files, key=lambda x: x["path"]):
        h.update(("%s  ./%s\n" % (f["sha256"], f["path"])).encode("utf-8"))
    return h.hexdigest()


def extra_files_from_dir(root):
    files = []
    for dp, dns, fns in os.walk(root):
        dns.sort()
        for fn in sorted(fns):
            p = os.path.join(dp, fn)
            if not os.path.isfile(p):
                continue
            rel = os.path.relpath(p, root).replace(os.sep, "/")
            files.append({"path": rel, "bytes": os.path.getsize(p), "sha256": sha_file(p)})
    files.sort(key=lambda x: x["path"])
    return files


def check_main_patches(main_bytes):
    """Checks performed on the real bytes of dist/main.js inside the archive."""
    pre_mark = main_bytes.count(PREWARM_MARK.encode("utf-8"))
    hot_mark = main_bytes.count(HOT_MARK.encode("utf-8"))
    cli_mark = main_bytes.count(HOT_CLI_MARK.encode("utf-8"))
    pre_frag = PREWARM_FRAGMENT.encode("utf-8") in main_bytes
    hot_func = main_bytes.count(HOT_FUNCTION.encode("utf-8"))
    hot_apply = HOT_APPLY_FRAGMENT.encode("utf-8") in main_bytes
    hot_verify = HOT_VERIFY_FRAGMENT.encode("utf-8") in main_bytes
    hot_cli = HOT_CLI_FRAGMENT.encode("utf-8") in main_bytes
    base_mark = main_bytes.count(APPLY_OPT_MARK_BASE.encode("utf-8"))
    facet_opt_mark = main_bytes.count(APPLY_OPT_MARK_FACET.encode("utf-8"))
    identity_mark = main_bytes.count(APPLY_OPT_MARK_IDENTITY.encode("utf-8"))
    base_frag = b'REAL_ROOT+"-cache/base/loader.mjs"' in main_bytes
    facet_opt_frag = b'REAL_ROOT+"-cache/facet-cache-opt.mjs"' in main_bytes
    identity_frag = b'request2.provenance?.kind==="local"?null:request2.headers.get("accept-encoding")' in main_bytes
    return {
        "prewarmMarkerCount": pre_mark,
        "prewarmHookFragment": pre_frag,
        "hotMarkerCount": hot_mark,
        "hotCliMarkerCount": cli_mark,
        "hotFunctionCount": hot_func,
        "hotApplyFragment": hot_apply,
        "hotVerifyFragment": hot_verify,
        "hotCliFragment": hot_cli,
        "applyBaseMarkerCount": base_mark,
        "applyFacetOptMarkerCount": facet_opt_mark,
        "applyIdentityMarkerCount": identity_mark,
        "applyBaseFragment": base_frag,
        "applyFacetOptFragment": facet_opt_frag,
        "applyIdentityFragment": identity_frag,
    }


def check_hot_patch(main_bytes):
    info = check_main_patches(main_bytes)
    return (info["hotMarkerCount"] == 1 and info["hotCliMarkerCount"] == 1
            and info["hotFunctionCount"] == 1 and info["hotApplyFragment"]
            and info["hotVerifyFragment"] and info["hotCliFragment"])


def check_prewarm_patch(main_bytes):
    info = check_main_patches(main_bytes)
    return info["prewarmMarkerCount"] == 1 and info["prewarmHookFragment"]


def check_apply_opt_patch(main_bytes):
    info = check_main_patches(main_bytes)
    return (info["applyBaseMarkerCount"] == 1
            and info["applyFacetOptMarkerCount"] == 1
            and info["applyIdentityMarkerCount"] == 1
            and info["applyBaseFragment"]
            and info["applyFacetOptFragment"]
            and info["applyIdentityFragment"])


def collect_extra_plugins(extra_json_path, staging):
    if not extra_json_path or not os.path.isfile(extra_json_path):
        return None
    entries = json.load(open(extra_json_path, encoding="utf-8"))
    if not isinstance(entries, list):
        die("extra-plugins json is not a list")
    out = []
    for e in entries:
        name = str(e.get("name", ""))
        if not name or any(c not in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._-" for c in name):
            die("bad extra plugin name: " + repr(name))
        root = os.path.join(staging, EXTRA_PLUGIN_ROOT, name)
        files = extra_files_from_dir(root) if os.path.isdir(root) else []
        if not files:
            die("extra plugin has no files in staging: " + name)
        tree = extra_tree_hash(files)
        declared = str(e.get("treeSha256", ""))
        if declared and declared != tree:
            die("extra plugin staged tree hash mismatch for %s: %s != %s" % (name, declared, tree))
        source_tree = str(e.get("sourceTreeSha256", ""))
        if source_tree and source_tree != tree:
            die("extra plugin staged content differs from source for %s: %s != %s" % (name, source_tree, tree))
        out.append({
            "name": name,
            "version": str(e.get("version", "")),
            "source": str(e.get("source", "")),
            "treeSha256": tree,
            "sourceTreeSha256": source_tree or tree,
            "files": files,
        })
    return out


def check_env_new_source_text(texts, where):
    """texts: dict relpath -> bytes for the runtime source files of roam.environment."""
    for rel in ENV_SOURCE_MARKERS:
        if rel not in texts:
            die("environment plugin missing source file %s in %s" % (rel, where))
    prompt = texts["prompt.ts"].decode("utf-8", "replace")
    if ENV_NEW_PREFACE not in prompt:
        die("environment prompt.ts is not the new environment-only source (%s)" % where)
    for rel in ("prompt.ts", "snapshot.ts", "worker.ts", "plugin.ts"):
        t = texts[rel].decode("utf-8", "replace")
        if "ROAM_IDENTITY" in t or "roam_identity" in t:
            die("environment %s still contains the removed identity section (%s)" % (rel, where))
    snap = texts["snapshot.ts"].decode("utf-8", "replace")
    if "readOnlyData" in snap:
        die("environment snapshot.ts still contains removed readOnlyData (%s)" % where)
    try:
        pj = json.loads(texts["plugin.json"].decode("utf-8"))
    except Exception as error:
        die("environment plugin.json unreadable in %s: %s" % (where, error))
    if pj.get("name") != ENV_PLUGIN or str(pj.get("version")) != "0.2.0":
        die("environment plugin.json name/version unexpected: %r %r (%s)" % (pj.get("name"), pj.get("version"), where))
    if "no identity" not in str(pj.get("description", "")):
        die("environment plugin.json description is not the new source (%s)" % where)


def cmd_record(args):
    native = None
    if args.native_manifest and os.path.isfile(args.native_manifest):
        native = json.load(open(args.native_manifest, encoding="utf-8"))
    staging = os.path.abspath(args.staging_root)
    pi_root = os.path.join(staging, "opt/pi-roam")

    overlay_source = {
        "sourceManifest": "native-home/dist/manifest.json" if native else "",
        "base": (native or {}).get("base", {}),
        "overlayTreeSha256": (native or {}).get("overlayTreeSha256", ""),
        "launcherUiSnapshotSha256": (native or {}).get("launcherUiSnapshotSha256", ""),
        "files": [],
    }
    final_files = []
    main_source_sha = ""
    for f in (native or {}).get("files", []):
        rel = str(f["path"]).lstrip("./")
        src = {"path": rel, "bytes": int(f.get("bytes", 0)), "sha256": str(f["sha256"])}
        overlay_source["files"].append(src)
        final_path = os.path.join(pi_root, rel)
        if not os.path.isfile(final_path):
            die("final overlay file missing in staging: " + rel)
        final_sha = sha_file(final_path)
        final_size = os.path.getsize(final_path)
        rec = {
            "path": "opt/pi-roam/" + rel,
            "overlayPath": rel,
            "sourceSha256": src["sha256"],
            "sha256": final_sha,
            "bytes": final_size,
            "changedByPrewarm": final_sha != src["sha256"],
        }
        if rel == "dist/main.js":
            main_source_sha = src["sha256"]
        final_files.append(rec)
    if not native:
        # Still record the final main.js / cache so a non-native build is explicit.
        if os.path.isfile(os.path.join(staging, MAIN_JS)):
            final_files.append({
                "path": MAIN_JS,
                "overlayPath": "dist/main.js",
                "sourceSha256": "",
                "sha256": sha_file(os.path.join(staging, MAIN_JS)),
                "bytes": os.path.getsize(os.path.join(staging, MAIN_JS)),
                "changedByPrewarm": bool(args.prewarm_applied),
            })

    applied = args.prewarm_applied == "1"
    cache_entries = []
    cache_root = os.path.join(staging, CACHE_DIR)
    if os.path.isdir(cache_root):
        for dp, dns, fns in os.walk(cache_root):
            dns.sort()
            for fn in sorted(fns):
                p = os.path.join(dp, fn)
                rel = os.path.relpath(p, cache_root).replace(os.sep, "/")
                cache_entries.append({
                    "path": CACHE_DIR + "/" + rel,
                    "bytes": os.path.getsize(p),
                    "sha256": sha_file(p),
                })
    cache_entries.sort(key=lambda e: e["path"])
    cache_bytes = sum(e["bytes"] for e in cache_entries)
    cache_tree = tree_hash(cache_entries, CACHE_DIR) if cache_entries else ""

    main_final_path = os.path.join(staging, MAIN_JS)
    main_final_bytes = open(main_final_path, "rb").read() if os.path.isfile(main_final_path) else b""
    main_final_sha = sha_bytes(main_final_bytes) if main_final_bytes else ""
    patch_info = check_main_patches(main_final_bytes) if main_final_bytes else {}
    prewarm_marker_seen = bool(patch_info.get("prewarmMarkerCount", 0)) and bool(patch_info.get("prewarmHookFragment"))

    result = {}
    if args.prewarm_result and os.path.isfile(args.prewarm_result):
        try:
            result = json.load(open(args.prewarm_result, encoding="utf-8"))
        except Exception as e:
            die("cannot read prewarm result: " + str(e))

    if applied:
        if not cache_entries:
            die("prewarm applied but cache entries are empty in " + cache_root)
        if not check_prewarm_patch(main_final_bytes):
            die("prewarm applied but final main.js lacks the exact prewarm marker/hook patch: %r" % (patch_info,))
        if not main_source_sha:
            die("prewarm applied but overlay source has no dist/main.js hash")
        if main_final_sha == main_source_sha:
            die("prewarm applied but dist/main.js hash did not change")
        changed = sorted(f["overlayPath"] for f in final_files if f["changedByPrewarm"])
        if changed != ["dist/main.js"]:
            die("prewarm changed overlay files beyond dist/main.js: " + repr(changed[:8]))

    # --- hot-apply: built-in plugin Apply fix + CLI failure exit patch metadata ---
    hot_applied = args.hot_apply_applied == "1"
    hot_result = {}
    if args.hot_apply_result and os.path.isfile(args.hot_apply_result):
        try:
            hot_result = json.load(open(args.hot_apply_result, encoding="utf-8"))
        except Exception as e:
            die("cannot read hot-apply result: " + str(e))
    hot_patch_ok = check_hot_patch(main_final_bytes)
    hot = {
        "applied": hot_applied,
        "script": "hot-apply/apply_hot_apply.py",
        "scriptSha256": sha_file(args.hot_apply_script) if args.hot_apply_script and os.path.isfile(args.hot_apply_script) else "",
        "patchMarker": HOT_MARK,
        "cliPatchMarker": HOT_CLI_MARK,
        "patchMarkerSeen": hot_patch_ok,
        "patchFragmentSeen": bool(patch_info.get("hotApplyFragment")),
        "verifyFragmentSeen": bool(patch_info.get("hotVerifyFragment")),
        "cliPatchMarkerSeen": patch_info.get("hotCliMarkerCount", 0) == 1 and bool(patch_info.get("hotCliFragment")),
        "action": str(hot_result.get("action", "")),
        "prewarmMarkerSeen": bool(hot_result.get("prewarm_marker")),
        "prewarmCacheFilesAtRun": int(hot_result.get("prewarm_cache_files", 0)),
        "prewarmCompatible": False,
        "mainJsSourceSha256": main_source_sha,
        "mainJsFinalSha256": main_final_sha,
    }
    if hot_applied:
        if not hot["scriptSha256"]:
            die("hot-apply applied but script hash missing: " + repr(args.hot_apply_script))
        if not hot_patch_ok:
            die("hot-apply applied but final main.js lacks exact hot-apply / CLI marker patches: %r" % (patch_info,))
        if hot["action"] not in ("patched", "already-patched"):
            die("hot-apply result action invalid: %r" % (hot["action"],))
        if applied:
            if (hot["prewarmMarkerSeen"] and hot["prewarmCacheFilesAtRun"] == len(cache_entries)):
                hot["prewarmCompatible"] = True
            else:
                die("hot-apply run after prewarm incompatible: prewarm_marker=%r cache_files=%r (actual cache=%d)" % (
                    hot["prewarmMarkerSeen"], hot["prewarmCacheFilesAtRun"], len(cache_entries)))
        else:
            hot["prewarmCompatible"] = bool(hot["action"] in ("patched", "already-patched"))

    # --- apply-opt (0.2.2 base cache + optimized facet cache + loopback identity) ---
    apply_applied = args.apply_opt_applied == "1"
    apply_opt = {
        "applied": False,
        "script": "boot-022/apply_opt.py",
        "scriptSha256": sha_file(args.apply_opt_script) if args.apply_opt_script and os.path.isfile(args.apply_opt_script) else "",
        "patchMarkers": {"baseCache": APPLY_OPT_MARK_BASE, "facetOpt": APPLY_OPT_MARK_FACET,
                         "loopbackIdentity": APPLY_OPT_MARK_IDENTITY},
        "markersSeen": False,
        "mainJsBeforeSha256": "",
        "mainJsFinalSha256": main_final_sha,
        "base": {},
        "facetOpt": {},
        "files": [],
    }
    if apply_applied:
        if not apply_opt["scriptSha256"]:
            die("apply-opt applied but script hash missing: " + repr(args.apply_opt_script))
        if not args.apply_opt_result or not os.path.isfile(args.apply_opt_result):
            die("apply-opt applied but result summary missing: " + repr(args.apply_opt_result))
        try:
            ar = json.load(open(args.apply_opt_result, encoding="utf-8"))
        except Exception as e:
            die("cannot read apply-opt result: " + str(e))
        if ar.get("applied") is not True:
            die("apply-opt result applied is not true")
        if not check_apply_opt_patch(main_final_bytes):
            die("apply-opt applied but final main.js lacks exact base-cache/facet-opt/loopback markers: %r" % (patch_info,))
        main_js = ar.get("mainJs") or {}
        if main_js.get("finalSha256") != main_final_sha:
            die("apply-opt mainJs.finalSha256 does not match staged dist/main.js")
        for mk in ("prewarm", "baseCache", "facetOpt", "loopbackIdentity"):
            if (main_js.get("markers") or {}).get(mk) is not True:
                die("apply-opt mainJs marker not true: " + mk)
        base = ar.get("base") or {}
        if base.get("validationHit") is not True:
            die("apply-opt base cache validationHit is not true")
        if base.get("validatedAgainst") != "staging-node_modules":
            die("apply-opt base cache not validated against staging ARM64 node_modules: %r" % base.get("validatedAgainst"))
        if base.get("cacheDir") != BASE_CACHE_DIR:
            die("apply-opt base cacheDir mismatch: %r" % base.get("cacheDir"))
        for k in ("outputs", "outputBytes", "inputs", "dirs", "packageJsons"):
            if not isinstance(base.get(k), int) or base.get(k) <= 0:
                die("apply-opt base.%s missing/zero" % k)
        manifest_sha = sha_file(os.path.join(staging, BASE_MANIFEST)) if os.path.isfile(os.path.join(staging, BASE_MANIFEST)) else ""
        if len(manifest_sha) != 64 or manifest_sha != base.get("manifestSha256"):
            die("apply-opt base manifest missing or hash mismatch")
        facet = ar.get("facetOpt") or {}
        facet_path = os.path.join(staging, FACET_OPT_MODULE)
        facet_sha = sha_file(facet_path) if os.path.isfile(facet_path) else ""
        if facet.get("module") != FACET_OPT_MODULE or len(facet_sha) != 64 or facet.get("sha256") != facet_sha:
            die("apply-opt facetOpt metadata/file mismatch")
        afiles = ar.get("files")
        if not isinstance(afiles, list) or not afiles:
            die("apply-opt files list missing/empty")
        if len(afiles) != ar.get("fileCount"):
            die("apply-opt fileCount mismatch")
        staged_cache_hashes = {e["path"]: e for e in cache_entries}
        apply_file_map = {}
        for f in afiles:
            if not isinstance(f, dict):
                die("bad apply-opt file entry")
            p = str(f.get("path", ""))
            b = f.get("bytes")
            h = str(f.get("sha256", ""))
            if (not p or p.startswith("/") or ".." in p.split("/")
                    or not isinstance(b, int) or b < 0 or len(h) != 64):
                die("bad apply-opt file entry: %r" % (p,))
            full = os.path.join(staging, p)
            if not os.path.isfile(full) or os.path.getsize(full) != b or sha_file(full) != h:
                die("apply-opt summary file mismatch in staging: " + p)
            if p == MAIN_JS:
                if h != main_final_sha:
                    die("apply-opt main.js hash mismatch")
                continue
            if p.startswith(CACHE_DIR + "/"):
                ce = staged_cache_hashes.get(p)
                if ce is None or ce["sha256"] != h or ce["bytes"] != b:
                    die("apply-opt summary facet cache entry does not match prewarm cache: " + p)
                continue
            if p == FACET_OPT_MODULE or p.startswith(BASE_CACHE_DIR + "/"):
                if p in apply_file_map:
                    die("duplicate apply-opt file entry: " + p)
                apply_file_map[p] = {"path": p, "bytes": b, "sha256": h}
                continue
            die("apply-opt file outside allowed base/facet-opt paths: " + p)
        for req in (BASE_MANIFEST, BASE_LOADER, FACET_OPT_MODULE):
            if req not in apply_file_map:
                die("apply-opt files missing required path: " + req)
        if len(apply_file_map) > 6000:
            die("apply-opt file cap exceeded")
        bm = json.load(open(os.path.join(staging, BASE_MANIFEST), encoding="utf-8"))
        if bm.get("schema") != 1 or not isinstance(bm.get("meta"), dict):
            die("base cache manifest schema/meta invalid")
        bmeta = bm["meta"]
        if (bmeta.get("schema") != 1 or bmeta.get("entry") != "/opt/pi-roam/dist/src/web/page.js"
                or bmeta.get("platform") != "browser" or bmeta.get("prefix") != "/_chord/web/"
                or bmeta.get("conditions") != [] or bmeta.get("cwd") != "/root"
                or bmeta.get("nodeOptions") != "" or bmeta.get("execArgv") != []
                or bmeta.get("tsconfig") is not None or not str(bmeta.get("node", "")).startswith("v")):
            die("base cache manifest runtime meta mismatch: %r" % (bmeta,))
        bbase = bm.get("base") or {}
        if (bbase.get("hash") != base.get("baseHash") or bbase.get("script") != base.get("script")
                or str(bbase.get("style") or "") != str(base.get("style") or "")):
            die("base cache manifest base metadata mismatch")
        outputs = bm.get("outputs")
        if not isinstance(outputs, list) or len(outputs) != base.get("outputs"):
            die("base cache manifest outputs count mismatch")
        out_total = 0
        output_paths = set()
        for o in outputs:
            if not isinstance(o, list) or len(o) != 5:
                die("bad base cache output entry")
            opath, mime, rel, size, oh = o
            if (not isinstance(opath, str) or not opath.startswith("/_chord/web/")
                    or not isinstance(rel, str) or not rel or rel.startswith("/")
                    or ".." in rel.split("/") or not isinstance(size, int) or size < 0
                    or len(str(oh)) != 64):
                die("bad base cache output metadata: %r" % (o,))
            fp = BASE_CACHE_DIR + "/files/" + rel
            if fp in output_paths:
                die("duplicate base cache output path: " + rel)
            output_paths.add(fp)
            entry = apply_file_map.get(fp)
            if entry is None or entry["bytes"] != size or entry["sha256"] != oh:
                die("base cache output not in apply-opt files or hash mismatch: " + rel)
            out_total += size
        if out_total != base.get("outputBytes"):
            die("base cache outputBytes mismatch")
        base_output_files = {p for p in apply_file_map if p.startswith(BASE_CACHE_DIR + "/files/")}
        if base_output_files != output_paths:
            die("base cache files/ contains entries not listed in manifest outputs")
        for key in ("inputs", "dirs", "packageJsons"):
            arr = bm.get(key)
            if not isinstance(arr, list) or len(arr) != base.get(key):
                die("base cache manifest %s count mismatch" % key)
        for item in bm.get("inputs", []):
            p = item[0] if isinstance(item, list) and item else ""
            if not isinstance(p, str) or not p.startswith("/opt/pi-roam/"):
                die("base cache input outside /opt/pi-roam: %r" % (p,))
        for item in bm.get("dirs", []):
            p = item[0] if isinstance(item, list) and item else ""
            if not (p == "/opt/pi-roam" or (isinstance(p, str) and p.startswith("/opt/pi-roam/"))):
                die("base cache dir outside /opt/pi-roam: %r" % (p,))
        apply_opt = {
            "applied": True,
            "script": "boot-022/apply_opt.py",
            "scriptSha256": apply_opt["scriptSha256"],
            "patchMarkers": apply_opt["patchMarkers"],
            "markersSeen": True,
            "mainJsBeforeSha256": str(main_js.get("sourceSha256", "")),
            "mainJsFinalSha256": main_final_sha,
            "base": {
                "cacheDir": BASE_CACHE_DIR,
                "baseHash": str(base.get("baseHash", "")),
                "script": str(base.get("script", "")),
                "style": str(base.get("style") or ""),
                "outputs": int(base.get("outputs", 0)),
                "outputBytes": int(base.get("outputBytes", 0)),
                "inputs": int(base.get("inputs", 0)),
                "dirs": int(base.get("dirs", 0)),
                "packageJsons": int(base.get("packageJsons", 0)),
                "manifestPath": BASE_MANIFEST,
                "manifestSha256": manifest_sha,
                "validationHit": True,
                "validatedAgainst": str(base.get("validatedAgainst", "")),
            },
            "facetOpt": {"module": FACET_OPT_MODULE, "sha256": facet_sha},
            "files": [apply_file_map[k] for k in sorted(apply_file_map)],
        }
    elif check_apply_opt_patch(main_final_bytes):
        die("final main.js contains apply-opt markers but applyOpt.applied is false")

    # --- extra plugins (roam.environment etc): files and source tree hash ---
    extra_plugins = collect_extra_plugins(args.extra_plugins_json, staging)
    if extra_plugins is None:
        extra_plugins = []
    for plugin in extra_plugins:
        if plugin["name"] == ENV_PLUGIN:
            texts = {}
            root = os.path.join(staging, EXTRA_PLUGIN_ROOT, plugin["name"])
            for rel in ENV_SOURCE_MARKERS:
                p = os.path.join(root, rel)
                if os.path.isfile(p):
                    texts[rel] = open(p, "rb").read()
            check_env_new_source_text(texts, "staging " + plugin["name"])

    # --- restored base files: prior-overlay paths now reverted to payload base original ---
    restored_base_files = []
    if args.restored_base_files:
        if not os.path.isfile(args.restored_base_files):
            die("restored-base-files list missing: " + args.restored_base_files)
        try:
            rarr = json.load(open(args.restored_base_files, encoding="utf-8"))
        except Exception as e:
            die("cannot read restored-base-files list: " + str(e))
        if not isinstance(rarr, list):
            die("restored-base-files is not a list")
        rseen = set()
        for e in rarr:
            if not isinstance(e, dict):
                die("bad restored-base-files entry")
            p = str(e.get("path", ""))
            b = e.get("bytes")
            h = str(e.get("sha256", ""))
            if (not p or p.startswith("/") or ".." in p.split("/") or not p.startswith("opt/pi-roam/")
                    or len(h) != 64 or not isinstance(b, int) or b < 0):
                die("bad restored-base-files entry: %r" % (p,))
            if p in rseen:
                die("duplicate restored-base-files path: " + p)
            rseen.add(p)
            full = os.path.join(staging, p)
            if not os.path.isfile(full) or os.path.getsize(full) != b or sha_file(full) != h:
                die("restored base file mismatch in staging: " + p)
            restored_base_files.append({"path": p, "bytes": b, "sha256": h})
        restored_base_files.sort(key=lambda x: x["path"])
        if len(restored_base_files) > 2000:
            die("restoredBaseFiles exceeds cap")
    prewarm = {
        "applied": applied,
        "script": "boot-perf/apply_prewarm.py",
        "scriptSha256": sha_file(args.prewarm_script) if os.path.isfile(args.prewarm_script) else "",
        "patchMarker": MARKER,
        "patchMarkerSeen": prewarm_marker_seen,
        "mainJsAction": str(result.get("main_js", "")) if result else ("patched" if applied else ""),
        "mainJsSourceSha256": main_source_sha,
        "mainJsFinalSha256": main_final_sha,
        "cacheDir": CACHE_DIR,
        "cacheFileCount": len(cache_entries),
        "cacheBytes": cache_bytes,
        "cacheTreeSha256": cache_tree,
        "cacheEntries": cache_entries,
    }
    out = {
        "overlaySource": overlay_source,
        "finalOverlayFiles": final_files,
        "prewarm": prewarm,
        "hotApply": hot,
        "applyOpt": apply_opt,
        "restoredBaseFiles": restored_base_files,
        "extraPlugins": extra_plugins,
    }
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    json.dump(out, open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    print("ledger: overlaySourceFiles=%d finalOverlayFiles=%d prewarm=%s hotApply=%s cacheFiles=%d cacheBytes=%d extras=%d" % (
        len(overlay_source["files"]), len(final_files), applied, hot_applied, len(cache_entries), cache_bytes,
        len(extra_plugins)))


def validate_extra_plugins(extras, require_full):
    if not isinstance(extras, list):
        die("manifest extraPlugins is not a list")
    spec = {}
    for e in extras:
        if not isinstance(e, dict):
            die("bad extraPlugins entry")
        name = str(e.get("name", ""))
        if not name or any(c not in "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._-" for c in name):
            die("bad extra plugin name: " + repr(name))
        if name in spec:
            die("duplicate extra plugin entry: " + name)
        files = e.get("files")
        if not isinstance(files, list) or not files:
            if require_full:
                die("extra plugin entry missing file list: " + name)
            continue
        fmap = {}
        for f in files:
            rel = str(f.get("path", ""))
            h = str(f.get("sha256", ""))
            b = f.get("bytes")
            if (not rel or rel.startswith("/") or ".." in rel.split("/") or len(h) != 64
                    or not isinstance(b, int) or b < 0):
                die("bad extra plugin file entry for %s: %r" % (name, rel))
            if rel in fmap:
                die("duplicate extra plugin file entry: %s/%s" % (name, rel))
            fmap[rel] = {"path": rel, "bytes": b, "sha256": h}
        tree = extra_tree_hash([fmap[k] for k in sorted(fmap)])
        if e.get("treeSha256") != tree:
            die("extra plugin treeSha256 mismatch for " + name)
        if e.get("sourceTreeSha256") and e.get("sourceTreeSha256") != tree:
            die("extra plugin sourceTreeSha256 mismatch for " + name)
        spec[name] = {
            "files": fmap,
            "treeSha256": tree,
            "sourceTreeSha256": str(e.get("sourceTreeSha256", "")),
            "version": str(e.get("version", "")),
        }
    return spec


def validate_apply_opt(m, final_map, require_prewarm):
    """Validate manifest.applyOpt; returns (applyOpt metadata, {path: file entry} for base cache + facet-opt)."""
    ao = m.get("applyOpt")
    pv = str(m.get("payloadVersion", ""))
    require_apply = bool(require_prewarm and pv.startswith("roam-pocket-0.2.2-"))
    if ao is None:
        if require_apply:
            die("manifest is missing the 0.2.2 applyOpt ledger (prebuilt base cache + facet-opt)")
        return None, {}
    if not isinstance(ao, dict):
        die("manifest applyOpt is not an object")
    if ao.get("applied") is not True:
        if require_apply:
            die("applyOpt.applied is false (0.2.2 requires base cache + facet-opt)")
        return ao, {}
    if len(str(ao.get("scriptSha256", ""))) != 64:
        die("applyOpt scriptSha256 missing")
    pm = ao.get("patchMarkers")
    if (not isinstance(pm, dict) or pm.get("baseCache") != APPLY_OPT_MARK_BASE
            or pm.get("facetOpt") != APPLY_OPT_MARK_FACET
            or pm.get("loopbackIdentity") != APPLY_OPT_MARK_IDENTITY):
        die("applyOpt patchMarkers mismatch")
    if ao.get("markersSeen") is not True:
        die("applyOpt markersSeen is not true")
    if ao.get("mainJsFinalSha256") != main_final_sha_of(final_map):
        die("applyOpt mainJsFinalSha256 mismatch")
    base = ao.get("base")
    if not isinstance(base, dict):
        die("applyOpt base is not an object")
    if base.get("cacheDir") != BASE_CACHE_DIR or base.get("manifestPath") != BASE_MANIFEST:
        die("applyOpt base cache path mismatch")
    if base.get("validationHit") is not True:
        die("applyOpt base validationHit is not true")
    if base.get("validatedAgainst") != "staging-node_modules":
        die("applyOpt base was not validated against actual ARM64 staging node_modules: %r" % base.get("validatedAgainst"))
    for k in ("outputs", "outputBytes", "inputs", "dirs", "packageJsons"):
        if not isinstance(base.get(k), int) or base.get(k) <= 0:
            die("applyOpt base.%s missing/zero" % k)
    if not str(base.get("baseHash", "")):
        die("applyOpt base.baseHash missing")
    if len(str(base.get("manifestSha256", ""))) != 64:
        die("applyOpt base.manifestSha256 missing")
    facet = ao.get("facetOpt")
    if not isinstance(facet, dict) or facet.get("module") != FACET_OPT_MODULE:
        die("applyOpt facetOpt module mismatch")
    if len(str(facet.get("sha256", ""))) != 64:
        die("applyOpt facetOpt sha256 missing")
    files = ao.get("files")
    if not isinstance(files, list) or not files or len(files) > 6000:
        die("applyOpt files missing/empty/over cap")
    afmap = {}
    for f in files:
        if not isinstance(f, dict):
            die("bad applyOpt file entry")
        p = str(f.get("path", ""))
        h = str(f.get("sha256", ""))
        b = f.get("bytes")
        if (not p or p.startswith("/") or ".." in p.split("/") or len(h) != 64
                or not isinstance(b, int) or b < 0):
            die("bad applyOpt file entry: %r" % (p,))
        if not (p == FACET_OPT_MODULE or p.startswith(BASE_CACHE_DIR + "/")):
            die("applyOpt file outside base cache/facet-opt: " + p)
        if p in afmap or p in final_map:
            die("duplicate/overlapping applyOpt file path: " + p)
        afmap[p] = {"path": p, "bytes": b, "sha256": h}
    for req in (BASE_MANIFEST, BASE_LOADER, FACET_OPT_MODULE):
        if req not in afmap:
            die("applyOpt files missing required path: " + req)
    if afmap[BASE_MANIFEST]["sha256"] != base.get("manifestSha256"):
        die("applyOpt base manifestSha256 does not match files entry")
    if afmap[FACET_OPT_MODULE]["sha256"] != facet.get("sha256"):
        die("applyOpt facetOpt sha does not match files entry")
    out_files = {p: f for p, f in afmap.items() if p.startswith(BASE_CACHE_DIR + "/files/")}
    if len(out_files) != base.get("outputs"):
        die("applyOpt base output file count mismatch")
    if sum(f["bytes"] for f in out_files.values()) != base.get("outputBytes"):
        die("applyOpt base output bytes mismatch")
    return ao, afmap


def validate_manifest_structure(m, require_prewarm):
    """Returns expected final-file, cache-entry, hot-apply and extra-plugin maps; raises on invalid manifest."""
    if not isinstance(m, dict):
        die("manifest is not an object")
    ledger_present = "overlaySource" in m or "finalOverlayFiles" in m or "prewarm" in m
    if not ledger_present:
        if require_prewarm:
            die("manifest is missing 0.2.1 overlaySource/finalOverlayFiles/prewarm ledger")
        return None, None, None, None, None, None, None, None, None
    for k in ("overlaySource", "finalOverlayFiles", "prewarm"):
        if k not in m:
            die("manifest ledger incomplete: missing " + k)
    ov = m["overlaySource"]
    ff = m["finalOverlayFiles"]
    pw = m["prewarm"]
    if not isinstance(ov, dict) or not isinstance(ff, list) or not isinstance(pw, dict):
        die("manifest ledger wrong types")
    files = ov.get("files", [])
    if not isinstance(files, list):
        die("overlaySource.files is not a list")
    seen_src = {}
    for f in files:
        p, h = str(f.get("path", "")), str(f.get("sha256", ""))
        if not p or len(h) != 64:
            die("bad overlaySource file entry")
        seen_src[p] = h
    final_map = {}
    for f in ff:
        p, h, sh = str(f.get("path", "")), str(f.get("sha256", "")), str(f.get("sourceSha256", ""))
        if not p.startswith("opt/pi-roam/") or len(h) != 64:
            die("bad finalOverlayFiles entry: " + p)
        if p in final_map:
            die("duplicate finalOverlayFiles path: " + p)
        if f.get("changedByPrewarm") != (sh != h):
            die("changedByPrewarm inconsistent for " + p)
        final_map[p] = f
    for rel, h in seen_src.items():
        p = "opt/pi-roam/" + rel.lstrip("./")
        if p not in final_map:
            die("overlay source file missing from finalOverlayFiles: " + rel)
        if final_map[p].get("sourceSha256") != h:
            die("overlay source hash mismatch for " + rel)
    if not pw.get("applied"):
        if require_prewarm:
            die("prewarm is not applied")
        return seen_src, final_map, pw, m.get("hotApply"), validate_extra_plugins(m.get("extraPlugins", []), False), m.get("piUpdate"), None, {}, {}
    if not pw.get("patchMarkerSeen"):
        die("prewarm marker not seen in final main.js")
    if len(str(pw.get("scriptSha256", ""))) != 64:
        die("prewarm scriptSha256 missing")
    if MAIN_JS not in final_map:
        die("finalOverlayFiles missing " + MAIN_JS)
    if pw.get("mainJsFinalSha256") != final_map[MAIN_JS]["sha256"]:
        die("prewarm mainJsFinalSha256 does not match finalOverlayFiles")
    entries = pw.get("cacheEntries", [])
    if not isinstance(entries, list) or not entries:
        die("prewarm cacheEntries missing/empty")
    cache_map = {}
    for e in entries:
        p = str(e.get("path", ""))
        h = str(e.get("sha256", ""))
        if not p.startswith(CACHE_DIR + "/") or len(h) != 64:
            die("bad prewarm cache entry: " + p)
        if p in cache_map:
            die("duplicate prewarm cache entry: " + p)
        cache_map[p] = e
    if pw.get("cacheFileCount") != len(entries):
        die("cacheFileCount mismatch")
    if pw.get("cacheBytes") != sum(int(e.get("bytes", -1)) for e in entries):
        die("cacheBytes mismatch")
    if pw.get("cacheTreeSha256") != tree_hash(entries, CACHE_DIR):
        die("cacheTreeSha256 mismatch")

    # --- hot-apply validation ---
    hot = m.get("hotApply")
    if hot is None:
        if require_prewarm:
            die("manifest is missing the 0.2.1 hotApply ledger (built-in plugin Apply fix)")
        hot = {}
    if not isinstance(hot, dict):
        die("manifest hotApply is not an object")
    if hot.get("applied"):
        if hot.get("patchMarker") != HOT_MARK or hot.get("cliPatchMarker") != HOT_CLI_MARK:
            die("hotApply patch marker(s) mismatch")
        if len(str(hot.get("scriptSha256", ""))) != 64:
            die("hotApply scriptSha256 missing")
        if not hot.get("patchMarkerSeen") or not hot.get("cliPatchMarkerSeen"):
            die("hotApply patch markers/fragments not all confirmed in final main.js")
        if main_final_sha_of(final_map) != hot.get("mainJsFinalSha256"):
            die("hotApply mainJsFinalSha256 mismatch")
        if require_prewarm:
            if hot.get("prewarmCompatible") is not True:
                die("hotApply prewarmCompatible is not true")
            if hot.get("prewarmMarkerSeen") is not True:
                die("hotApply did not run after prewarm / prewarm marker missing")
            if hot.get("prewarmCacheFilesAtRun") != len(cache_map):
                die("hotApply prewarmCacheFilesAtRun does not match cache entries")
    elif require_prewarm:
        die("hotApply.applied is false (0.2.1 requires the built-in plugin hot-apply patches)")

    extras_spec = None
    if "extraPlugins" in m:
        extras_spec = validate_extra_plugins(m.get("extraPlugins"), require_prewarm)
    elif require_prewarm:
        die("manifest is missing the extraPlugins ledger")

    pi_update = m.get("piUpdate")
    if pi_update is not None:
        if not isinstance(pi_update, dict):
            die("manifest piUpdate is not an object")
        pfiles = pi_update.get("files")
        if not isinstance(pfiles, list) or not pfiles:
            die("manifest piUpdate.files missing/empty")
        if len(pfiles) > MAX_PI_UPDATE_FILES:
            die("piUpdate.files exceeds cap: %d > %d" % (len(pfiles), MAX_PI_UPDATE_FILES))
        pseen = {}
        ptotal = 0
        for f in pfiles:
            if not isinstance(f, dict):
                die("bad piUpdate file entry")
            p = str(f.get("path", ""))
            h = str(f.get("sha256", ""))
            b = f.get("bytes")
            if (not p or p.startswith("/") or ".." in p.split("/") or len(p) > 1024
                    or len(h) != 64 or not isinstance(b, int) or b < 0):
                die("bad piUpdate file entry: %r" % (p,))
            if p in pseen:
                die("duplicate piUpdate file entry: " + p)
            pseen[p] = {"path": p, "bytes": b, "sha256": h}
            ptotal += b
        if ptotal > MAX_PI_UPDATE_BYTES:
            die("piUpdate raw bytes exceeds cap: %d > %d" % (ptotal, MAX_PI_UPDATE_BYTES))
        if pi_update.get("fileCount") != len(pfiles) or int(pi_update.get("uncompressedBytes", -1)) != ptotal:
            die("piUpdate fileCount/uncompressedBytes mismatch")
        removed = pi_update.get("removedPaths", [])
        if not isinstance(removed, list) or len(removed) > MAX_PI_UPDATE_FILES:
            die("piUpdate.removedPaths is not a list or exceeds cap")
        for rp in removed:
            if not isinstance(rp, str) or not rp or rp.startswith("/") or ".." in rp.split("/"):
                die("bad piUpdate removedPath: %r" % (rp,))
    elif require_prewarm:
        die("manifest is missing the piUpdate component-update plan")
    apply_spec, apply_files = validate_apply_opt(m, final_map, require_prewarm)
    # --- restored base files (prior overlay overrides reverted to base original) ---
    restored_map = {}
    rlist = m.get("restoredBaseFiles")
    pv = str(m.get("payloadVersion", ""))
    if rlist is None:
        if require_prewarm and pv.startswith("roam-pocket-0.2.2-"):
            die("manifest is missing the 0.2.2 restoredBaseFiles ledger")
    else:
        if not isinstance(rlist, list) or len(rlist) > 2000:
            die("restoredBaseFiles is not a list or exceeds cap")
        occupied = set(final_map)
        occupied.update(cache_map)
        occupied.update(apply_files or {})
        for name, spec in (extras_spec or {}).items():
            for rel in spec["files"]:
                occupied.add(EXTRA_PLUGIN_ROOT + "/" + name + "/" + rel)
        occupied.add(META_JSON)
        for e in rlist:
            if not isinstance(e, dict):
                die("bad restoredBaseFiles entry")
            p = str(e.get("path", ""))
            h = str(e.get("sha256", ""))
            b = e.get("bytes")
            if (not p or p.startswith("/") or ".." in p.split("/") or not p.startswith("opt/pi-roam/")
                    or len(h) != 64 or not isinstance(b, int) or b < 0):
                die("bad restoredBaseFiles entry: %r" % (p,))
            if p in restored_map:
                die("duplicate restoredBaseFiles path: " + p)
            if p in occupied:
                die("restoredBaseFiles overlaps another ledger set: " + p)
            restored_map[p] = {"path": p, "bytes": b, "sha256": h}
    return seen_src, final_map, pw, hot, extras_spec, pi_update, apply_spec, apply_files, restored_map


def main_final_sha_of(final_map):
    if not final_map or MAIN_JS not in final_map:
        return ""
    return final_map[MAIN_JS].get("sha256", "")


def verify_stream(gz_stream, manifest, require_prewarm, archive_sha="", label="payload"):
    if archive_sha and manifest.get("archiveSha256") != archive_sha:
        die("manifest archiveSha256 does not match archive")
    _, final_map, pw, hot, extras_spec, pi_update, apply_spec, apply_files, restored_map = validate_manifest_structure(manifest, require_prewarm)
    if final_map is None:
        print("payload-ledger: legacy manifest without overlay/prewarm ledger (skipped)")
        return
    need_final = dict(final_map)
    need_cache = {}
    if pw and pw.get("applied"):
        need_cache = {e["path"]: e for e in pw["cacheEntries"]}
        if pw.get("mainJsAction") not in ("patched", "already-patched"):
            # action text is informational; marker + hash are authoritative.
            pass
    need_extra = {}
    for name, spec in (extras_spec or {}).items():
        for rel, f in spec["files"].items():
            need_extra[EXTRA_PLUGIN_ROOT + "/" + name + "/" + rel] = (name, rel, f)
    pi_plan = {}
    if isinstance(pi_update, dict) and isinstance(pi_update.get("files"), list):
        pi_plan = {str(f.get("path", "")): f for f in pi_update.get("files", []) if isinstance(f, dict)}
    # Every ledger-owned file (plus opt/roam-payload.json) must be in the piUpdate plan,
    # and the plan must not invent files outside the owned sets.
    need_apply = dict(apply_files or {})
    apply_on = bool(apply_spec and apply_spec.get("applied"))
    need_restored = dict(restored_map or {})
    expected_plan = dict(final_map)
    expected_plan.update(need_cache)
    expected_plan.update(need_apply)
    expected_plan.update(need_restored)
    expected_plan.update({p: {"path": p, "bytes": f["bytes"], "sha256": f["sha256"]}
                          for p, (_n, _r, f) in need_extra.items()})
    if pi_plan:
        if META_JSON not in pi_plan:
            die("piUpdate plan missing " + META_JSON)
        for p, f in expected_plan.items():
            if p not in pi_plan:
                die("piUpdate plan missing ledger file: " + p)
            if pi_plan[p].get("sha256") != f.get("sha256") or pi_plan[p].get("bytes") != f.get("bytes"):
                die("piUpdate plan hash/bytes mismatch for " + p)
        for p in pi_plan:
            if p not in expected_plan and p != META_JSON:
                die("piUpdate plan has unexpected file outside ledger: " + p)
    need_pi = {p: f for p, f in pi_plan.items() if p != META_JSON}
    got_final = {}
    got_cache = {}
    got_extra = {name: {} for name in (extras_spec or {})}
    got_pi = {}
    got_apply = {}
    got_restored = {}
    extra_bytes = {}
    main_bytes = None
    meta_bytes = None
    base_manifest_bytes = None
    saw_non_pi = False
    with tarfile.open(fileobj=gz_stream, mode="r|") as tf:
        for member in tf:
            if not member.isfile():
                continue
            name = member.name
            while name.startswith("./"):
                name = name[2:]
            if pi_plan:
                if name in pi_plan:
                    if saw_non_pi:
                        die("piUpdate files are not a prefix at the start of tar in %s: %s" % (label, name))
                elif name != META_JSON:
                    saw_non_pi = True
            if (name in need_final or name in need_cache or name in need_apply
                    or name in need_restored or name in need_extra or name in need_pi
                    or name == META_JSON):
                fp = tf.extractfile(member)
                if fp is None:
                    die("cannot read tar member " + name)
                h = hashlib.sha256()
                size = 0
                keep = bytearray() if (name == MAIN_JS or name == BASE_MANIFEST
                                       or name in need_extra or name in need_pi
                                       or name == META_JSON) else None
                while True:
                    b = fp.read(1024 * 1024)
                    if not b:
                        break
                    h.update(b)
                    size += len(b)
                    if keep is not None:
                        keep.extend(b)
                digest = h.hexdigest()
                if name in need_final:
                    if digest != need_final[name]["sha256"]:
                        die("final file hash mismatch in %s: %s" % (label, name))
                    if size != need_final[name]["bytes"]:
                        die("final file size mismatch in %s: %s" % (label, name))
                    got_final[name] = digest
                    if name == MAIN_JS:
                        main_bytes = bytes(keep)
                if name in need_cache:
                    if digest != need_cache[name]["sha256"]:
                        die("cache file hash mismatch in %s: %s" % (label, name))
                    if size != need_cache[name]["bytes"]:
                        die("cache file size mismatch in %s: %s" % (label, name))
                    got_cache[name] = digest
                if name in need_apply:
                    if digest != need_apply[name]["sha256"]:
                        die("applyOpt file hash mismatch in %s: %s" % (label, name))
                    if size != need_apply[name]["bytes"]:
                        die("applyOpt file size mismatch in %s: %s" % (label, name))
                    got_apply[name] = digest
                    if name == BASE_MANIFEST:
                        base_manifest_bytes = bytes(keep)
                if name in need_restored:
                    if digest != need_restored[name]["sha256"]:
                        die("restoredBaseFiles hash mismatch in %s: %s" % (label, name))
                    if size != need_restored[name]["bytes"]:
                        die("restoredBaseFiles size mismatch in %s: %s" % (label, name))
                    got_restored[name] = digest
                if name in need_extra:
                    plugin_name, rel, f = need_extra[name]
                    if digest != f["sha256"]:
                        die("extra plugin hash mismatch in %s: %s" % (label, name))
                    if size != f["bytes"]:
                        die("extra plugin size mismatch in %s: %s" % (label, name))
                    got_extra[plugin_name][rel] = digest
                    extra_bytes[(plugin_name, rel)] = bytes(keep)
                if name in pi_plan:
                    pf = pi_plan[name]
                    if digest != pf.get("sha256"):
                        die("piUpdate plan hash mismatch for actual tar member in %s: %s" % (label, name))
                    if size != pf.get("bytes"):
                        die("piUpdate plan size mismatch for actual tar member in %s: %s" % (label, name))
                    got_pi[name] = digest
                if name == META_JSON:
                    meta_bytes = bytes(keep)
            else:
                if name.startswith("opt/pi-roam-cache/"):
                    die("unexpected file in Pi cache dir in %s: %s" % (label, name))
                if name.startswith(EXTRA_PLUGIN_ROOT + "/"):
                    die("unexpected extra plugin file in %s: %s" % (label, name))
    missing_final = sorted(set(need_final) - set(got_final))
    missing_cache = sorted(set(need_cache) - set(got_cache))
    missing_apply = sorted(set(need_apply) - set(got_apply))
    missing_restored = sorted(set(need_restored) - set(got_restored))
    missing_extra = sorted(set(need_extra) - set(got_final) - set(got_cache) - set(get_extra_names(need_extra, got_extra)))
    if missing_final:
        die("missing final files in %s: %s" % (label, ", ".join(missing_final[:6])))
    if missing_cache:
        die("missing cache files in %s: %s" % (label, ", ".join(missing_cache[:6])))
    if missing_apply:
        die("missing applyOpt cache files in %s: %s" % (label, ", ".join(missing_apply[:6])))
    if missing_restored:
        die("missing restoredBaseFiles in %s: %s" % (label, ", ".join(missing_restored[:6])))
    if missing_extra:
        die("missing extra plugin files in %s: %s" % (label, ", ".join(missing_extra[:6])))
    if pi_plan:
        missing_pi = sorted(set(pi_plan) - set(got_pi) - ({META_JSON} if meta_bytes is not None else set()))
        if missing_pi:
            die("missing piUpdate plan files in %s: %s" % (label, ", ".join(missing_pi[:6])))
        if meta_bytes is None:
            die("missing %s in %s" % (META_JSON, label))
        try:
            meta_obj = json.loads(meta_bytes.decode("utf-8"))
        except Exception as e:
            die("unreadable %s in %s: %s" % (META_JSON, label, e))
        if meta_obj.get("payloadVersion") != manifest.get("payloadVersion"):
            die("%s payloadVersion mismatch in %s" % (META_JSON, label))

    # --- actual main.js bytes: both patches (prewarm + hot-apply) ---
    prewarm_on = bool(pw and pw.get("applied"))
    hot_on = bool(hot and hot.get("applied"))
    patch_info = check_main_patches(main_bytes) if main_bytes is not None else {}
    if prewarm_on:
        if not check_prewarm_patch(main_bytes):
            die("prewarm marker/hook patch incomplete in final main.js inside %s: %r" % (label, patch_info))
    if hot_on:
        if not check_hot_patch(main_bytes):
            die("hot-apply marker/patches incomplete in final main.js inside %s: %r" % (label, patch_info))
    if apply_on:
        if not check_apply_opt_patch(main_bytes):
            die("applyOpt base-cache/facet-opt/loopback markers incomplete in final main.js inside %s: %r" % (label, patch_info))

    # --- applyOpt base cache manifest cross-validation ---
    base_meta_chk = {}
    if apply_on:
        if base_manifest_bytes is None:
            die("missing %s in %s" % (BASE_MANIFEST, label))
        aspec = apply_spec or {}
        abase = aspec.get("base") or {}
        facet = aspec.get("facetOpt") or {}
        if sha_bytes(base_manifest_bytes) != abase.get("manifestSha256"):
            die("base cache manifest hash mismatch in %s" % label)
        try:
            bm = json.loads(base_manifest_bytes.decode("utf-8"))
        except Exception as e:
            die("unreadable base cache manifest in %s: %s" % (label, e))
        if bm.get("schema") != 1 or not isinstance(bm.get("meta"), dict):
            die("base cache manifest schema/meta invalid in %s" % label)
        bmeta = bm["meta"]
        if (bmeta.get("schema") != 1 or bmeta.get("entry") != "/opt/pi-roam/dist/src/web/page.js"
                or bmeta.get("platform") != "browser" or bmeta.get("prefix") != "/_chord/web/"
                or bmeta.get("conditions") != [] or bmeta.get("cwd") != "/root"
                or bmeta.get("nodeOptions") != "" or bmeta.get("execArgv") != []
                or bmeta.get("tsconfig") is not None or bmeta.get("node") != manifest.get("node")):
            die("base cache manifest runtime meta mismatch in %s: %r" % (label, bmeta))
        bbase = bm.get("base") or {}
        if (bbase.get("hash") != abase.get("baseHash")
                or bbase.get("script") != abase.get("script")
                or str(bbase.get("style") or "") != str(abase.get("style") or "")):
            die("base cache manifest base metadata mismatch in %s" % label)
        outputs = bm.get("outputs")
        if not isinstance(outputs, list) or len(outputs) != abase.get("outputs"):
            die("base cache manifest outputs count mismatch in %s" % label)
        out_total = 0
        out_paths = set()
        for o in outputs:
            if not isinstance(o, list) or len(o) != 5:
                die("bad base cache output entry in %s" % label)
            opath, mime, rel, size, oh = o
            if (not isinstance(opath, str) or not opath.startswith("/_chord/web/")
                    or not isinstance(rel, str) or not rel or rel.startswith("/")
                    or ".." in rel.split("/") or not isinstance(size, int) or size < 0
                    or len(str(oh)) != 64):
                die("bad base cache output metadata in %s: %r" % (label, o))
            fp = BASE_CACHE_DIR + "/files/" + rel
            if fp in out_paths:
                die("duplicate base cache output path in %s: %s" % (label, rel))
            out_paths.add(fp)
            af = (apply_files or {}).get(fp)
            if af is None or af.get("bytes") != size or af.get("sha256") != oh:
                die("base cache output missing/hash mismatch in %s: %s" % (label, rel))
            if got_apply.get(fp) != oh:
                die("base cache output archive hash mismatch in %s: %s" % (label, rel))
            out_total += size
        if out_total != abase.get("outputBytes"):
            die("base cache outputBytes mismatch in %s" % label)
        apply_out_paths = {p for p in (apply_files or {}) if p.startswith(BASE_CACHE_DIR + "/files/")}
        if apply_out_paths != out_paths:
            die("base cache files/ has unlisted/extra entries in %s" % label)
        for key in ("inputs", "dirs", "packageJsons"):
            arr = bm.get(key)
            if not isinstance(arr, list) or len(arr) != abase.get(key):
                die("base cache manifest %s count mismatch in %s" % (key, label))
        for item in bm.get("inputs", []):
            p = item[0] if isinstance(item, list) and item else ""
            if not isinstance(p, str) or not p.startswith("/opt/pi-roam/"):
                die("base cache input outside /opt/pi-roam in %s: %r" % (label, p))
        for item in bm.get("dirs", []):
            p = item[0] if isinstance(item, list) and item else ""
            if not (p == "/opt/pi-roam" or (isinstance(p, str) and p.startswith("/opt/pi-roam/"))):
                die("base cache dir outside /opt/pi-roam in %s: %r" % (label, p))
        bf = (apply_files or {}).get(FACET_OPT_MODULE) or {}
        if bf.get("sha256") != facet.get("sha256"):
            die("facet-opt module hash mismatch in %s" % label)
        base_meta_chk = {"outputs": len(outputs), "bytes": out_total,
                         "baseHash": abase.get("baseHash"), "manifestSha256": abase.get("manifestSha256")}

    # --- extra plugin trees + environment new source ---
    for plugin_name, spec in (extras_spec or {}).items():
        entries = [{"path": rel, "sha256": h, "bytes": spec["files"][rel]["bytes"]}
                   for rel, h in got_extra[plugin_name].items()]
        tree = extra_tree_hash(entries)
        if tree != spec["treeSha256"]:
            die("extra plugin tree hash mismatch in %s: %s" % (label, plugin_name))
        if plugin_name == ENV_PLUGIN:
            texts = {}
            for rel in ENV_SOURCE_MARKERS:
                key = (plugin_name, rel)
                if key in extra_bytes:
                    texts[rel] = extra_bytes[key]
            check_env_new_source_text(texts, "%s %s" % (label, plugin_name))

    print("payload-ledger: PASS %s finalFiles=%d cacheFiles=%d applyFiles=%d restoredFiles=%d prewarm=%s hotApply=%s applyOpt=%s extras=%d" % (
        label, len(got_final), len(got_cache), len(got_apply), len(got_restored),
        bool(pw and pw.get("applied")), hot_on, apply_on, len(extras_spec or {})))
    print("payload-ledger: main.js verified in %s prewarmMarker=%d prewarmHook=%s hotApplyMarker=%d hotCliMarker=%d hotFunction=%d hotApplyFragment=%s hotVerifyFragment=%s hotCliFragment=%s applyBaseMarker=%d applyFacetOptMarker=%d applyIdentityMarker=%d" % (
        label, patch_info.get("prewarmMarkerCount", 0), bool(patch_info.get("prewarmHookFragment")),
        patch_info.get("hotMarkerCount", 0), patch_info.get("hotCliMarkerCount", 0),
        patch_info.get("hotFunctionCount", 0), bool(patch_info.get("hotApplyFragment")),
        bool(patch_info.get("hotVerifyFragment")), bool(patch_info.get("hotCliFragment")),
        patch_info.get("applyBaseMarkerCount", 0), patch_info.get("applyFacetOptMarkerCount", 0),
        patch_info.get("applyIdentityMarkerCount", 0)))
    if apply_on:
        print("payload-ledger: applyOpt base cache verified in %s outputs=%d bytes=%d baseHash=%s manifestSha=%s facetOptSha=%s validatedAgainst=%s" % (
            label, base_meta_chk.get("outputs", 0), base_meta_chk.get("bytes", 0),
            base_meta_chk.get("baseHash", ""), base_meta_chk.get("manifestSha256", ""),
            ((apply_spec or {}).get("facetOpt") or {}).get("sha256", ""),
            ((apply_spec or {}).get("base") or {}).get("validatedAgainst", "")))
    if pi_plan:
        print("payload-ledger: piUpdate prefix verified in %s files=%d bytes=%d meta=%s" % (
            label, len(pi_plan), sum(int(f.get("bytes", 0)) for f in pi_plan.values()),
            (pi_plan.get(META_JSON) or {}).get("sha256", "")))
    print("payload-ledger: cache complete in %s files=%d bytes=%d treeSha=%s" % (
        label, len(got_cache), sum(int(need_cache[p].get("bytes", 0)) for p in got_cache),
        pw.get("cacheTreeSha256", "")))
    for plugin_name, spec in (extras_spec or {}).items():
        print("payload-ledger: extra plugin %s@%s in %s files=%d treeSha=%s newSource=%s" % (
            plugin_name, spec.get("version", ""), label, len(got_extra[plugin_name]),
            spec["treeSha256"], "ok" if plugin_name == ENV_PLUGIN else "n/a"))


def get_extra_names(need_extra, got_extra):
    return {EXTRA_PLUGIN_ROOT + "/" + name + "/" + rel
            for name, files in got_extra.items() for rel in files}


def auto_require(manifest, flag):
    pv = str(manifest.get("payloadVersion", ""))
    return bool(flag or pv.startswith("roam-pocket-0.2.1-") or pv.startswith("roam-pocket-0.2.2-"))


def cmd_verify(args):
    if os.path.getsize(args.manifest) > MAX_MANIFEST_BYTES:
        die("manifest exceeds 2 MiB Android cap: %d" % os.path.getsize(args.manifest))
    manifest = json.load(open(args.manifest, encoding="utf-8"))
    with gzip.open(args.archive, "rb") as gz:
        verify_stream(gz, manifest, auto_require(manifest, args.require_prewarm),
                      args.archive_sha or "", args.archive)


def cmd_verify_apk(args):
    apk = args.apk
    with zipfile.ZipFile(apk) as zf:
        try:
            raw_manifest = zf.read("assets/payload/manifest.json")
        except KeyError:
            die("APK missing assets/payload/manifest.json")
        if len(raw_manifest) > MAX_MANIFEST_BYTES:
            die("APK manifest exceeds 2 MiB Android cap: %d" % len(raw_manifest))
        manifest = json.loads(raw_manifest.decode("utf-8"))
        try:
            raw = zf.open("assets/payload/roam-linux-arm64.tar.gz")
        except KeyError:
            die("APK missing assets/payload/roam-linux-arm64.tar.gz")
        with raw:
            with gzip.GzipFile(fileobj=raw) as gz:
                verify_stream(gz, manifest, auto_require(manifest, args.require_prewarm),
                              args.archive_sha or "", apk)


def cmd_verify_env_source(args):
    manifest = json.load(open(args.manifest, encoding="utf-8"))
    extras = manifest.get("extraPlugins")
    if not isinstance(extras, list):
        die("manifest has no extraPlugins list")
    entry = None
    for e in extras:
        if isinstance(e, dict) and e.get("name") == ENV_PLUGIN:
            entry = e
            break
    if entry is None:
        die("manifest extraPlugins has no " + ENV_PLUGIN)
    source = os.path.abspath(args.source)
    if not os.path.isfile(os.path.join(source, "plugin.json")):
        die("source directory has no plugin.json: " + source)
    EXCL = {"node_modules", "test", "tests", "evidence", ".git", ".dev"}
    files = []
    texts = {}
    for dp, dns, fns in os.walk(source):
        rel_dir = os.path.relpath(dp, source)
        top = [] if rel_dir == "." else rel_dir.split(os.sep)
        if not top:
            dns[:] = [d for d in sorted(dns) if d not in EXCL]
        else:
            dns.sort()
        for fn in sorted(fns):
            p = os.path.join(dp, fn)
            rel = os.path.relpath(p, source).replace(os.sep, "/")
            data = open(p, "rb").read()
            files.append({"path": rel, "bytes": len(data), "sha256": sha_bytes(data)})
            if rel in ENV_SOURCE_MARKERS:
                texts[rel] = data
    files.sort(key=lambda x: x["path"])
    check_env_new_source_text(texts, "source " + source)
    tree = extra_tree_hash(files)
    entry_files = entry.get("files")
    if not isinstance(entry_files, list):
        die("manifest environment entry has no files list")
    m_files = sorted(({"path": str(f.get("path", "")), "bytes": int(f.get("bytes", -1)),
                       "sha256": str(f.get("sha256", ""))} for f in entry_files),
                     key=lambda x: x["path"])
    if m_files != files:
        only_src = sorted(set(f["path"] for f in files) - set(f["path"] for f in m_files))
        only_pkg = sorted(set(f["path"] for f in m_files) - set(f["path"] for f in files))
        changed = sorted(f["path"] for f in files if f in m_files and
                         next(x for x in m_files if x["path"] == f["path"]) != f)
        die("environment source differs from packaged payload (source changed after build?): "
            "sourceOnly=%r packagedOnly=%r changed=%r" % (only_src[:6], only_pkg[:6], changed[:6]))
    if entry.get("treeSha256") != tree or entry.get("sourceTreeSha256") != tree:
        die("environment treeSha256 mismatch between source and manifest: %s != %s" % (tree, entry.get("treeSha256")))
    print("payload-ledger: PASS environment new source matches %s files=%d treeSha=%s" % (source, len(files), tree))


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("record")
    r.add_argument("--native-manifest", default="")
    r.add_argument("--runtime-src", default="")
    r.add_argument("--staging-root", required=True)
    r.add_argument("--prewarm-script", required=True)
    r.add_argument("--prewarm-result", default="")
    r.add_argument("--prewarm-applied", choices=["0", "1"], default="0")
    r.add_argument("--hot-apply-script", default="")
    r.add_argument("--hot-apply-result", default="")
    r.add_argument("--hot-apply-applied", choices=["0", "1"], default="0")
    r.add_argument("--apply-opt-script", default="")
    r.add_argument("--apply-opt-result", default="")
    r.add_argument("--apply-opt-applied", choices=["0", "1"], default="0")
    r.add_argument("--restored-base-files", default="")
    r.add_argument("--extra-plugins-json", default="")
    r.add_argument("--out", required=True)
    r.set_defaults(func=cmd_record)
    v = sub.add_parser("verify")
    v.add_argument("--archive", required=True)
    v.add_argument("--manifest", required=True)
    v.add_argument("--archive-sha", default="")
    v.add_argument("--require-prewarm", action="store_true")
    v.set_defaults(func=cmd_verify)
    a = sub.add_parser("verify-apk")
    a.add_argument("apk")
    a.add_argument("--archive-sha", default="")
    a.add_argument("--require-prewarm", action="store_true")
    a.set_defaults(func=cmd_verify_apk)
    e = sub.add_parser("verify-env-source")
    e.add_argument("--manifest", required=True)
    e.add_argument("--source", required=True)
    e.set_defaults(func=cmd_verify_env_source)
    args = ap.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
