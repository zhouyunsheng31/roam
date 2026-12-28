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
import re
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
FAST23_DIR = "opt/pi-roam-cache/fast23"
FAST23_MANIFEST = FAST23_DIR + "/manifest.json"
FAST23_PACK = FAST23_DIR + "/base.pack"
FAST23_STATE = FAST23_DIR + "/state.mjs"
FAST23_LOADER = FAST23_DIR + "/base_loader23.mjs"
FAST23_FACET_MODULE = "opt/pi-roam-cache/facet-cache-23.mjs"
FAST23_MARK = "/* pi-roam-fast23-v1 */"
FAST23_NEEDLE_BASE = b"fast23/base_loader23.mjs"
FAST23_NEEDLE_FACET = b"facet-cache-23.mjs"
FAST23_NEEDLE_WORKER = b"PI_ROAM_PREWARM_WORKER23"
FAST23_MAX_FILES = 6000
FAST23_MAX_BYTES = 64 * 1024 * 1024
WEBVIEW_DIR = "opt/pi-roam-cache/webview-11"
WEBVIEW_FILE_RE = re.compile(r"^[0-9a-f]{64}$")
WEBVIEW_MAX_FILES = 600
WEBVIEW_MAX_BYTES = 24 * 1024 * 1024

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
    fast23_mark = main_bytes.count(FAST23_MARK.encode("utf-8"))
    fast23_base = FAST23_NEEDLE_BASE in main_bytes
    fast23_facet = FAST23_NEEDLE_FACET in main_bytes
    fast23_worker = FAST23_NEEDLE_WORKER in main_bytes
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
        "fast23MarkerCount": fast23_mark,
        "fast23BaseFragment": fast23_base,
        "fast23FacetFragment": fast23_facet,
        "fast23WorkerFragment": fast23_worker,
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


def check_fast23_patch(main_bytes):
    info = check_main_patches(main_bytes)
    return (check_apply_opt_patch(main_bytes)
            and info["fast23MarkerCount"] == 1
            and info["fast23BaseFragment"]
            and info["fast23FacetFragment"]
            and info["fast23WorkerFragment"])


def validate_fast23_manifest_obj(fm, base, where):
    """Cross-checks the fast23 manifest (pack + outputs offsets) against its summary."""
    if not isinstance(fm, dict) or fm.get("schema") != 1:
        die("fast23 manifest schema invalid in %s" % where)
    if not isinstance(fm.get("meta"), dict) or not isinstance(fm.get("base"), dict):
        die("fast23 manifest meta/base invalid in %s" % where)
    meta = fm["meta"]
    if (meta.get("schema") != 1 or meta.get("entry") != "/opt/pi-roam/dist/src/web/page.js"
            or meta.get("platform") != "browser" or meta.get("prefix") != "/_chord/web/"
            or meta.get("conditions") != [] or meta.get("cwd") != "/root"
            or meta.get("nodeOptions") != "" or meta.get("execArgv") != []
            or not str(meta.get("node", "")).startswith("v") or meta.get("tsconfig") is not None):
        die("fast23 manifest runtime meta mismatch in %s: %r" % (where, meta))
    if fm["base"].get("hash") != base.get("baseHash"):
        die("fast23 manifest baseHash mismatch in %s" % where)
    pack = fm.get("pack")
    if not isinstance(pack, dict) or pack.get("path") != "/opt/pi-roam-cache/fast23/base.pack":
        die("fast23 manifest pack metadata invalid in %s" % where)
    if pack.get("bytes") != base.get("packBytes") or pack.get("sha256") != base.get("packSha256"):
        die("fast23 manifest pack bytes/sha mismatch in %s" % where)
    outputs = fm.get("outputs")
    if not isinstance(outputs, list) or len(outputs) != base.get("outputs"):
        die("fast23 manifest outputs count mismatch in %s" % where)
    offset = 0
    for o in outputs:
        if not isinstance(o, list) or len(o) != 5:
            die("bad fast23 output entry in %s" % where)
        opath, mime, off, size, digest = o
        if (not isinstance(opath, str) or not opath.startswith("/_chord/web/")
                or not isinstance(off, int) or off != offset or off < 0
                or not isinstance(size, int) or size < 0 or len(str(digest)) != 64):
            die("fast23 output entry invalid/offset mismatch in %s: %r" % (where, o))
        offset += size
    if offset != pack.get("bytes"):
        die("fast23 output offsets do not cover pack bytes in %s" % where)
    for key in ("inputs", "dirs", "packageJsons"):
        arr = fm.get(key)
        if not isinstance(arr, list) or len(arr) != base.get(key):
            die("fast23 manifest %s count mismatch in %s" % (key, where))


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

    # boot-023 summary is loaded early: it runs after hot/prewarm, so the cache scan
    # below includes its 31 worker facets while hot-apply saw only the prewarm count.
    f23_pre = None
    f23_added_pre = []
    if getattr(args, "apply_opt23_applied", "0") == "1" and getattr(args, "apply_opt23_result", "") and os.path.isfile(args.apply_opt23_result):
        try:
            f23_pre = json.load(open(args.apply_opt23_result, encoding="utf-8"))
            if isinstance(f23_pre, dict) and f23_pre.get("applied") is True:
                w0 = f23_pre.get("worker") or {}
                if w0.get("skipped") is False and isinstance(w0.get("added"), list):
                    f23_added_pre = list(w0["added"])
        except Exception as e:
            die("cannot read apply-opt23 result: " + str(e))
    fast23_worker_added_count = len(f23_added_pre)

    result = {}
    if args.prewarm_result and os.path.isfile(args.prewarm_result):
        try:
            result = json.load(open(args.prewarm_result, encoding="utf-8"))
        except Exception as e:
            die("cannot read prewarm result: " + str(e))
    if applied and result and isinstance(result.get("cache_files"), int):
        if result["cache_files"] != len(cache_entries) - fast23_worker_added_count:
            die("prewarm result cache_files (%r) != scanned cache (%d) - fast23 worker facets (%d)" % (
                result.get("cache_files"), len(cache_entries), fast23_worker_added_count))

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
            prewarm_count_at_hot = len(cache_entries) - fast23_worker_added_count
            if (hot["prewarmMarkerSeen"] and hot["prewarmCacheFilesAtRun"] == prewarm_count_at_hot):
                hot["prewarmCompatible"] = True
            else:
                die("hot-apply run after prewarm incompatible: prewarm_marker=%r cache_files=%r (prewarm cache=%d, scanned=%d, fast23_added=%d)" % (
                    hot["prewarmMarkerSeen"], hot["prewarmCacheFilesAtRun"], prewarm_count_at_hot,
                    len(cache_entries), fast23_worker_added_count))
        else:
            hot["prewarmCompatible"] = bool(hot["action"] in ("patched", "already-patched"))

    # --- apply-opt (0.2.2 base cache + optimized facet cache + loopback identity) ---
    # When boot-023 runs afterwards it changes main.js again; boot-022's finalSha is then the
    # intermediate hash equal to applyOpt23.mainJs.sourceSha256, not the shipped final hash.
    apply_final_expected_sha = main_final_sha
    if (getattr(args, "apply_opt23_applied", "0") == "1" and isinstance(f23_pre, dict)
            and f23_pre.get("applied") is True):
        src23 = str((f23_pre.get("mainJs") or {}).get("sourceSha256", ""))
        if len(src23) == 64:
            apply_final_expected_sha = src23
    apply_applied = args.apply_opt_applied == "1"
    apply_opt = {
        "applied": False,
        "script": "boot-022/apply_opt.py",
        "scriptSha256": sha_file(args.apply_opt_script) if args.apply_opt_script and os.path.isfile(args.apply_opt_script) else "",
        "patchMarkers": {"baseCache": APPLY_OPT_MARK_BASE, "facetOpt": APPLY_OPT_MARK_FACET,
                         "loopbackIdentity": APPLY_OPT_MARK_IDENTITY},
        "markersSeen": False,
        "mainJsBeforeSha256": "",
        "mainJsFinalSha256": "",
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
        if main_js.get("finalSha256") != apply_final_expected_sha:
            die("apply-opt mainJs.finalSha256 does not match staged dist/main.js%s" % (
                " (expected boot-022 output = applyOpt23 source)" if apply_final_expected_sha != main_final_sha else ""))
        apply_opt["mainJsFinalSha256"] = apply_final_expected_sha
        apply_opt["mainJsBeforeSha256"] = str(main_js.get("sourceSha256", ""))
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
                if h != apply_final_expected_sha:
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
            "mainJsFinalSha256": apply_final_expected_sha,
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

    cache_entries_map = {e["path"]: e for e in cache_entries}

    # --- boot-023 fast23 (verified metadata state + base pack + worker facets) ---
    apply23_applied = getattr(args, "apply_opt23_applied", "0") == "1"
    apply_opt23 = {
        "applied": False,
        "script": "boot-023/apply_opt23.py",
        "scriptSha256": sha_file(args.apply_opt23_script) if args.apply_opt23_script and os.path.isfile(args.apply_opt23_script) else "",
        "patchMarkers": {"fast23": FAST23_MARK},
        "markersSeen": False,
        "mainJsFinalSha256": main_final_sha,
        "base": {},
        "worker": {},
        "files": [],
    }
    if apply23_applied:
        if not apply_opt23["scriptSha256"]:
            die("apply-opt23 applied but script hash missing: " + repr(args.apply_opt23_script))
        if not args.apply_opt23_result or not os.path.isfile(args.apply_opt23_result):
            die("apply-opt23 applied but result summary missing: " + repr(args.apply_opt23_result))
        f23 = f23_pre
        if f23 is None:
            try:
                f23 = json.load(open(args.apply_opt23_result, encoding="utf-8"))
            except Exception as e:
                die("cannot read apply-opt23 result: " + str(e))
        if f23.get("schema") != 1 or f23.get("applied") is not True:
            die("apply-opt23 result schema/applied invalid")
        if not check_fast23_patch(main_final_bytes):
            die("apply-opt23 applied but final main.js lacks exact fast23 markers/hooks: %r" % (patch_info,))
        main_js23 = f23.get("mainJs") or {}
        if main_js23.get("finalSha256") != main_final_sha:
            die("apply-opt23 mainJs.finalSha256 does not match staged dist/main.js")
        if apply_applied and main_js23.get("sourceSha256") != apply_final_expected_sha:
            die("apply-opt23 mainJs.sourceSha256 does not match boot-022 applyOpt finalSha256")
        for mk in ("prewarm", "baseCache", "facetOpt", "fast23"):
            if (main_js23.get("markers") or {}).get(mk) is not True:
                die("apply-opt23 mainJs marker not true: " + mk)
        base23 = f23.get("base") or {}
        if base23.get("manifest") != FAST23_MANIFEST or base23.get("pack") != FAST23_PACK:
            die("apply-opt23 base paths invalid")
        if not isinstance(base23.get("outputs"), int) or base23.get("outputs") <= 0:
            die("apply-opt23 base.outputs missing/zero")
        if apply_applied and int(base23.get("outputs")) != int(((apply_opt.get("base") or {}).get("outputs", -1))):
            die("apply-opt23 base.outputs (%r) does not match boot-022 applyOpt base.outputs (%r)" % (
                base23.get("outputs"), (apply_opt.get("base") or {}).get("outputs")))
        for k in ("outputs", "inputs", "dirs", "tools", "packageJsons"):
            if not isinstance(base23.get(k), int) or base23.get(k) < 0:
                die("apply-opt23 base.%s missing/invalid" % k)
        for k in ("inputs", "dirs", "packageJsons"):
            if base23.get(k) <= 0:
                die("apply-opt23 base.%s missing/zero" % k)
        man_path = os.path.join(staging, FAST23_MANIFEST)
        pack_path = os.path.join(staging, FAST23_PACK)
        man_sha = sha_file(man_path) if os.path.isfile(man_path) else ""
        if len(man_sha) != 64 or man_sha != base23.get("manifestSha256"):
            die("apply-opt23 fast23 manifest missing/hash mismatch")
        if (not os.path.isfile(pack_path) or os.path.getsize(pack_path) != base23.get("packBytes")
                or sha_file(pack_path) != base23.get("packSha256")):
            die("apply-opt23 base.pack missing/size/hash mismatch")
        try:
            fm23 = json.load(open(man_path, encoding="utf-8"))
        except Exception as e:
            die("cannot read fast23 manifest: " + str(e))
        validate_fast23_manifest_obj(fm23, base23, "staging")
        worker23 = f23.get("worker") or {}
        if worker23.get("skipped") is not False:
            die("apply-opt23 worker facets prewarm was skipped (required for formal 0.2.3+ builds)")
        expected_workers = worker23.get("expectedWorkers")
        added = worker23.get("added")
        if not isinstance(expected_workers, int) or expected_workers <= 0:
            die("apply-opt23 worker.expectedWorkers missing")
        if not isinstance(added, list) or len(added) != expected_workers:
            die("apply-opt23 worker.added count != expectedWorkers")
        if (worker23.get("counts") or {}).get("worker") != expected_workers:
            die("apply-opt23 worker.counts.worker mismatch")
        if worker23.get("changed"):
            die("apply-opt23 changed pre-existing facet cache entries: %r" % (worker23.get("changed")[:3],))
        added_paths = set()
        for rel in added:
            rel = str(rel)
            if (not rel or rel.startswith("/") or ".." in rel.split("/")
                    or len(rel) != 134 or rel[64] != "/" or not rel.endswith(".json")
                    or any(c not in "0123456789abcdef" for c in rel[:64] + rel[65:129])):
                die("apply-opt23 worker.added bad relative facet path: %r" % (rel,))
            added_paths.add(CACHE_DIR + "/" + rel)
        if len(added_paths) != len(added):
            die("apply-opt23 worker.added has duplicates")
        f23_files = f23.get("files")
        if not isinstance(f23_files, list) or not f23_files:
            die("apply-opt23 files list missing/empty")
        if len(f23_files) != f23.get("fileCount"):
            die("apply-opt23 fileCount mismatch")
        if sum(int(x.get("bytes", -1)) for x in f23_files) != f23.get("totalBytes"):
            die("apply-opt23 totalBytes mismatch")
        if len(f23_files) > FAST23_MAX_FILES or f23.get("totalBytes", 0) > FAST23_MAX_BYTES:
            die("apply-opt23 exceeds caps: files=%d bytes=%d" % (len(f23_files), f23.get("totalBytes", 0)))
        allowed_mods = {FAST23_STATE, FAST23_LOADER, FAST23_MANIFEST, FAST23_PACK, FAST23_FACET_MODULE}
        f23_map = {}
        seen_main23 = False
        facets_in_summary = set()
        webview_files = []
        for f in f23_files:
            if not isinstance(f, dict):
                die("bad apply-opt23 file entry")
            p = str(f.get("path", ""))
            b = f.get("bytes")
            h = str(f.get("sha256", ""))
            if (not p or p.startswith("/") or ".." in p.split("/")
                    or not isinstance(b, int) or b < 0 or len(h) != 64):
                die("bad apply-opt23 file entry: %r" % (p,))
            full = os.path.join(staging, p)
            if not os.path.isfile(full) or os.path.getsize(full) != b or sha_file(full) != h:
                die("apply-opt23 summary file mismatch in staging: " + p)
            if p == MAIN_JS:
                if h != main_final_sha:
                    die("apply-opt23 main.js hash mismatch")
                seen_main23 = True
                continue
            if p in allowed_mods:
                if p in f23_map or p in cache_entries_map:
                    die("duplicate apply-opt23 plan file: " + p)
                f23_map[p] = {"path": p, "bytes": b, "sha256": h}
                continue
            if p in added_paths:
                ce = cache_entries_map.get(p)
                if ce is None or ce.get("sha256") != h or ce.get("bytes") != b:
                    die("apply-opt23 worker facet does not match staged facets cache: " + p)
                facets_in_summary.add(p)
                continue
            if p.startswith(WEBVIEW_DIR + "/") and WEBVIEW_FILE_RE.match(p.rsplit("/", 1)[-1]):
                if p in f23_map:
                    die("duplicate apply-opt23 webview file: " + p)
                f23_map[p] = {"path": p, "bytes": b, "sha256": h}
                webview_files.append(p)
                continue
            die("apply-opt23 file outside allowed fast23 paths: " + p)
        if len(webview_files) > WEBVIEW_MAX_FILES or sum(f23_map[p]["bytes"] for p in webview_files) > WEBVIEW_MAX_BYTES:
            die("apply-opt23 webview cache exceeds caps: files=%d" % len(webview_files))
        if not seen_main23:
            die("apply-opt23 files missing main.js")
        for req in allowed_mods:
            if req not in f23_map:
                die("apply-opt23 files missing required path: " + req)
        if facets_in_summary != added_paths:
            die("apply-opt23 worker facets missing from summary files")
        apply_opt23 = {
            "applied": True,
            "script": "boot-023/apply_opt23.py",
            "scriptSha256": apply_opt23["scriptSha256"],
            "patchMarkers": {"fast23": FAST23_MARK},
            "markersSeen": True,
            "mainJsSourceSha256": str(main_js23.get("sourceSha256", "")),
            "mainJsBeforeSha256": str(main_js23.get("sourceSha256", "")),
            "mainJsFinalSha256": main_final_sha,
            "base": {
                "manifest": FAST23_MANIFEST,
                "manifestSha256": man_sha,
                "pack": FAST23_PACK,
                "packSha256": str(base23.get("packSha256", "")),
                "packBytes": int(base23.get("packBytes", 0)),
                "outputs": int(base23.get("outputs", 0)),
                "inputs": int(base23.get("inputs", 0)),
                "dirs": int(base23.get("dirs", 0)),
                "tools": int(base23.get("tools", 0)),
                "packageJsons": int(base23.get("packageJsons", 0)),
                "baseHash": str(base23.get("baseHash", "")),
            },
            "worker": {
                "skipped": False,
                "expectedWorkers": expected_workers,
                "counts": {str(k): int(v) for k, v in (worker23.get("counts") or {}).items()},
                "added": sorted(added),
                "changed": [],
            },
            "summaryFileCount": len(f23_files),
            "summaryTotalBytes": int(f23.get("totalBytes", 0)),
            # Only the 5 fast23 plan files belong here: main.js is already in
            # finalOverlayFiles and the 31 worker facets are in prewarm.cacheEntries.
            "files": [f23_map[k] for k in sorted(f23_map)],
        }
    elif main_final_bytes and check_fast23_patch(main_final_bytes):
        die("final main.js contains fast23 patches but applyOpt23.applied is false")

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
        "applyOpt23": apply_opt23,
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
    require_apply = bool(require_prewarm and (pv.startswith("roam-pocket-0.2.2-") or pv.startswith("roam-pocket-0.2.3-") or pv.startswith("roam-pocket-0.2.4-")))
    if ao is None:
        if require_apply:
            die("manifest is missing the 0.2.2+ applyOpt ledger (prebuilt base cache + facet-opt)")
        return None, {}
    if not isinstance(ao, dict):
        die("manifest applyOpt is not an object")
    if ao.get("applied") is not True:
        if require_apply:
            die("applyOpt.applied is false (0.2.2+ requires base cache + facet-opt)")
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
    expected_ao_final = main_final_sha_of(final_map)
    a23m = m.get("applyOpt23")
    if isinstance(a23m, dict) and a23m.get("applied") is True:
        expected_ao_final = str(a23m.get("mainJsSourceSha256") or a23m.get("mainJsBeforeSha256") or "")
        if len(expected_ao_final) != 64:
            die("applyOpt23 mainJsSourceSha256 missing")
    if ao.get("mainJsFinalSha256") != expected_ao_final:
        die("applyOpt mainJsFinalSha256 mismatch (expected boot-022 output%s)" % (
            " = applyOpt23 source" if expected_ao_final != main_final_sha_of(final_map) else ""))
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


def validate_apply_opt23(m, final_map, require_prewarm, cache_map, apply_files):
    """Validate manifest.applyOpt23 (boot-023 fast23); returns (spec, {path: file entry}) excluding main.js."""
    a23 = m.get("applyOpt23")
    pv = str(m.get("payloadVersion", ""))
    require_23 = bool(require_prewarm and (pv.startswith("roam-pocket-0.2.3-") or pv.startswith("roam-pocket-0.2.4-")))
    if a23 is None:
        if require_23:
            die("manifest is missing the 0.2.3+ applyOpt23 ledger (boot-023 fast23)")
        return None, {}
    if not isinstance(a23, dict):
        die("manifest applyOpt23 is not an object")
    if a23.get("applied") is not True:
        if require_23:
            die("applyOpt23.applied is false (0.2.3+ requires boot-023 fast23)")
        return a23, {}
    if len(str(a23.get("scriptSha256", ""))) != 64:
        die("applyOpt23 scriptSha256 missing")
    if a23.get("patchMarkers") != {"fast23": FAST23_MARK} or a23.get("markersSeen") is not True:
        die("applyOpt23 patchMarkers/markersSeen mismatch")
    if a23.get("mainJsFinalSha256") != main_final_sha_of(final_map):
        die("applyOpt23 mainJsFinalSha256 mismatch")
    base = a23.get("base")
    if not isinstance(base, dict):
        die("applyOpt23 base is not an object")
    if base.get("manifest") != FAST23_MANIFEST or base.get("pack") != FAST23_PACK:
        die("applyOpt23 base manifest/pack path mismatch")
    if len(str(base.get("manifestSha256", ""))) != 64 or len(str(base.get("packSha256", ""))) != 64:
        die("applyOpt23 base manifest/pack sha missing")
    if not isinstance(base.get("outputs"), int) or base.get("outputs") <= 0:
        die("applyOpt23 base.outputs missing/zero: %r" % base.get("outputs"))
    for k in ("outputs", "inputs", "dirs", "tools", "packageJsons", "packBytes"):
        if not isinstance(base.get(k), int) or base.get(k) <= 0:
            die("applyOpt23 base.%s missing/zero" % k)
    if not str(base.get("baseHash", "")):
        die("applyOpt23 base.baseHash missing")
    worker = a23.get("worker")
    if not isinstance(worker, dict):
        die("applyOpt23 worker is not an object")
    if worker.get("skipped") is not False:
        die("applyOpt23 worker.skipped must be false for 0.2.3+")
    expected = worker.get("expectedWorkers")
    added = worker.get("added")
    if not isinstance(expected, int) or expected <= 0:
        die("applyOpt23 worker.expectedWorkers missing")
    if not isinstance(added, list) or len(added) != expected:
        die("applyOpt23 worker.added count != expectedWorkers")
    if (worker.get("counts") or {}).get("worker") != expected:
        die("applyOpt23 worker.counts.worker mismatch")
    if worker.get("changed"):
        die("applyOpt23 worker.changed must be empty")
    added_paths = set()
    for rel in added:
        rel = str(rel)
        if (not rel or rel.startswith("/") or ".." in rel.split("/")
                or len(rel) != 134 or rel[64] != "/" or not rel.endswith(".json")
                or any(c not in "0123456789abcdef" for c in rel[:64] + rel[65:129])):
            die("applyOpt23 worker.added bad facet path: %r" % (rel,))
        full_rel = CACHE_DIR + "/" + rel
        if full_rel not in (cache_map or {}):
            die("applyOpt23 worker facet missing from prewarm cache entries: " + full_rel)
        added_paths.add(full_rel)
    if len(added_paths) != len(added):
        die("applyOpt23 worker.added duplicates")
    files = a23.get("files")
    if not isinstance(files, list) or len(files) < 5:
        die("applyOpt23 files must include the 5 fast23 plan files (main.js in overlay, worker facets in prewarm cache): %r" % (
            len(files) if isinstance(files, list) else files,))
    if sum(int(f.get("bytes", -1)) for f in files) > FAST23_MAX_BYTES:
        die("applyOpt23 files exceed byte cap")
    allowed_mods = {FAST23_STATE, FAST23_LOADER, FAST23_MANIFEST, FAST23_PACK, FAST23_FACET_MODULE}
    afmap = {}
    for f in files:
        if not isinstance(f, dict):
            die("bad applyOpt23 file entry")
        p = str(f.get("path", ""))
        h = str(f.get("sha256", ""))
        b = f.get("bytes")
        if (not p or p.startswith("/") or ".." in p.split("/") or len(h) != 64
                or not isinstance(b, int) or b < 0):
            die("bad applyOpt23 file entry: %r" % (p,))
        if p not in allowed_mods and not (p.startswith(WEBVIEW_DIR + "/") and WEBVIEW_FILE_RE.match(p.rsplit("/", 1)[-1])):
            die("applyOpt23 file outside the 5 plan files and webview cache: " + p)
        if p in afmap or p in final_map or p in (cache_map or {}) or p in (apply_files or {}):
            die("duplicate/overlapping applyOpt23 file path: " + p)
        afmap[p] = {"path": p, "bytes": b, "sha256": h}
    for req in allowed_mods:
        if req not in afmap:
            die("applyOpt23 files missing required path: " + req)
    webview_files = [p for p in afmap if p.startswith(WEBVIEW_DIR + "/")]
    if len(webview_files) > WEBVIEW_MAX_FILES or sum(afmap[p]["bytes"] for p in webview_files) > WEBVIEW_MAX_BYTES:
        die("applyOpt23 webview cache exceeds caps: files=%d" % len(webview_files))
    if afmap[FAST23_MANIFEST]["sha256"] != base.get("manifestSha256"):
        die("applyOpt23 manifestSha256 does not match files entry")
    if (afmap[FAST23_PACK]["sha256"] != base.get("packSha256")
            or afmap[FAST23_PACK]["bytes"] != base.get("packBytes")):
        die("applyOpt23 pack sha/bytes does not match files entry")
    src23 = str(a23.get("mainJsSourceSha256") or a23.get("mainJsBeforeSha256") or "")
    if len(src23) != 64:
        die("applyOpt23 mainJsSourceSha256 missing")
    ao = m.get("applyOpt")
    if isinstance(ao, dict) and ao.get("applied") is True and ao.get("mainJsFinalSha256") != src23:
        die("applyOpt23 mainJsSourceSha256 != applyOpt mainJsFinalSha256")
    return a23, afmap


def validate_manifest_structure(m, require_prewarm):
    """Returns expected final-file, cache-entry, hot-apply and extra-plugin maps; raises on invalid manifest."""
    if not isinstance(m, dict):
        die("manifest is not an object")
    ledger_present = "overlaySource" in m or "finalOverlayFiles" in m or "prewarm" in m
    if not ledger_present:
        if require_prewarm:
            die("manifest is missing 0.2.1 overlaySource/finalOverlayFiles/prewarm ledger")
        return None, None, None, None, None, None, None, None, None, None, None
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
        return seen_src, final_map, pw, m.get("hotApply"), validate_extra_plugins(m.get("extraPlugins", []), False), m.get("piUpdate"), None, {}, None, {}, {}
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
    # boot-023 adds its worker facets to the staged facets dir after hot-apply ran;
    # prewarm.cacheEntries records the final set (80 prewarm + 31 fast23 worker).
    _a23 = m.get("applyOpt23")
    _fast_added = 0
    if isinstance(_a23, dict) and _a23.get("applied") is True:
        _fast_added = len((_a23.get("worker") or {}).get("added") or [])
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
            if hot.get("prewarmCacheFilesAtRun") != len(cache_map) - _fast_added:
                die("hotApply prewarmCacheFilesAtRun (%r) does not match prewarm cache entries (%d - %d fast23 worker)" % (
                    hot.get("prewarmCacheFilesAtRun"), len(cache_map), _fast_added))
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
    apply23_spec, apply23_files = validate_apply_opt23(m, final_map, require_prewarm, cache_map, apply_files)
    # --- restored base files (prior overlay overrides reverted to base original) ---
    restored_map = {}
    rlist = m.get("restoredBaseFiles")
    pv = str(m.get("payloadVersion", ""))
    if rlist is None:
        if require_prewarm and (pv.startswith("roam-pocket-0.2.2-") or pv.startswith("roam-pocket-0.2.3-") or pv.startswith("roam-pocket-0.2.4-")):
            die("manifest is missing the 0.2.2+ restoredBaseFiles ledger")
    else:
        if not isinstance(rlist, list) or len(rlist) > 2000:
            die("restoredBaseFiles is not a list or exceeds cap")
        occupied = set(final_map)
        occupied.update(cache_map)
        occupied.update(apply_files or {})
        occupied.update(apply23_files or {})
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
    return seen_src, final_map, pw, hot, extras_spec, pi_update, apply_spec, apply_files, apply23_spec, apply23_files, restored_map


def main_final_sha_of(final_map):
    if not final_map or MAIN_JS not in final_map:
        return ""
    return final_map[MAIN_JS].get("sha256", "")


def verify_stream(gz_stream, manifest, require_prewarm, archive_sha="", label="payload"):
    if archive_sha and manifest.get("archiveSha256") != archive_sha:
        die("manifest archiveSha256 does not match archive")
    _, final_map, pw, hot, extras_spec, pi_update, apply_spec, apply_files, apply23_spec, apply23_files, restored_map = validate_manifest_structure(manifest, require_prewarm)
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
    need_apply23 = dict(apply23_files or {})
    apply23_on = bool(apply23_spec and apply23_spec.get("applied"))
    need_restored = dict(restored_map or {})
    expected_plan = dict(final_map)
    expected_plan.update(need_cache)
    expected_plan.update(need_apply)
    expected_plan.update(need_apply23)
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
    got_apply23 = {}
    got_restored = {}
    extra_bytes = {}
    main_bytes = None
    meta_bytes = None
    base_manifest_bytes = None
    fast23_manifest_bytes = None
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
                    or name in need_apply23
                    or name in need_restored or name in need_extra or name in need_pi
                    or name == META_JSON):
                fp = tf.extractfile(member)
                if fp is None:
                    die("cannot read tar member " + name)
                h = hashlib.sha256()
                size = 0
                keep = bytearray() if (name == MAIN_JS or name == BASE_MANIFEST
                                       or name == FAST23_MANIFEST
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
                if name in need_apply23:
                    if digest != need_apply23[name]["sha256"]:
                        die("applyOpt23 file hash mismatch in %s: %s" % (label, name))
                    if size != need_apply23[name]["bytes"]:
                        die("applyOpt23 file size mismatch in %s: %s" % (label, name))
                    got_apply23[name] = digest
                    if name == FAST23_MANIFEST:
                        fast23_manifest_bytes = bytes(keep)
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
    missing_apply23 = sorted(set(need_apply23) - set(got_apply23))
    missing_restored = sorted(set(need_restored) - set(got_restored))
    missing_extra = sorted(set(need_extra) - set(got_final) - set(got_cache) - set(get_extra_names(need_extra, got_extra)))
    if missing_final:
        die("missing final files in %s: %s" % (label, ", ".join(missing_final[:6])))
    if missing_cache:
        die("missing cache files in %s: %s" % (label, ", ".join(missing_cache[:6])))
    if missing_apply:
        die("missing applyOpt cache files in %s: %s" % (label, ", ".join(missing_apply[:6])))
    if missing_apply23:
        die("missing applyOpt23 files in %s: %s" % (label, ", ".join(missing_apply23[:6])))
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
    if apply23_on:
        if not check_fast23_patch(main_bytes):
            die("applyOpt23 fast23 markers/hooks incomplete in final main.js inside %s: %r" % (label, patch_info))
    elif main_bytes is not None and patch_info.get("fast23MarkerCount", 0) > 0:
        die("final main.js contains fast23 marker but applyOpt23.applied is false in %s" % label)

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

    # --- applyOpt23 fast23 manifest cross-validation ---
    fast23_chk = {}
    if apply23_on:
        if fast23_manifest_bytes is None:
            die("missing %s in %s" % (FAST23_MANIFEST, label))
        as23 = apply23_spec or {}
        ab23 = as23.get("base") or {}
        if sha_bytes(fast23_manifest_bytes) != ab23.get("manifestSha256"):
            die("fast23 manifest hash mismatch in %s" % label)
        try:
            fm23 = json.loads(fast23_manifest_bytes.decode("utf-8"))
        except Exception as e:
            die("unreadable fast23 manifest in %s: %s" % (label, e))
        validate_fast23_manifest_obj(fm23, ab23, label)
        if apply_on and base_manifest_bytes is not None:
            try:
                bm0 = json.loads(base_manifest_bytes.decode("utf-8"))
                if fm23.get("meta") != bm0.get("meta") or fm23.get("base") != bm0.get("base"):
                    die("fast23 manifest meta/base diverges from boot-022 base manifest in %s" % label)
                if len(fm23.get("outputs") or []) != len(bm0.get("outputs") or []):
                    die("fast23 manifest outputs count diverges from boot-022 base manifest in %s" % label)
            except ValueError:
                die("bad base manifest JSON in %s" % label)
        fast23_chk = {"outputs": len(fm23.get("outputs") or []), "packBytes": ab23.get("packBytes", 0),
                      "worker": len(((as23.get("worker") or {}).get("added") or []))}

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

    print("payload-ledger: PASS %s finalFiles=%d cacheFiles=%d applyFiles=%d apply23Files=%d restoredFiles=%d prewarm=%s hotApply=%s applyOpt=%s applyOpt23=%s extras=%d" % (
        label, len(got_final), len(got_cache), len(got_apply), len(got_apply23), len(got_restored),
        bool(pw and pw.get("applied")), hot_on, apply_on, apply23_on, len(extras_spec or {})))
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
    if apply23_on:
        print("payload-ledger: applyOpt23 fast23 verified in %s outputs=%d packBytes=%d workerFacets=%d" % (
            label, fast23_chk.get("outputs", 0), fast23_chk.get("packBytes", 0), fast23_chk.get("worker", 0)))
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
    return bool(flag or pv.startswith("roam-pocket-0.2.1-") or pv.startswith("roam-pocket-0.2.2-") or pv.startswith("roam-pocket-0.2.3-") or pv.startswith("roam-pocket-0.2.4-"))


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
    r.add_argument("--apply-opt23-script", default="")
    r.add_argument("--apply-opt23-result", default="")
    r.add_argument("--apply-opt23-applied", choices=["0", "1"], default="0")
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
