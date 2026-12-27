#!/usr/bin/env bash
# Fast read-only preflight before building Roam Pocket 0.2.4 (versionCode 7).
# Verifies the native-home overlay manifest matches the unpacked runtime tree,
# the pinned Operit2 PRoot/loader are intact, the instant-start/ui dist and
# boot-023 files are present, and optional build scripts exist.
# Makes no network requests and writes nothing.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MANIFEST="${ROAM_NATIVE_HOME_MANIFEST:-$ROOT/../native-home/dist/manifest.json}"
RUNTIME="${ROAM_PI_ROAM_DIR:-$ROOT/../native-home/runtime/pi-roam-1.12.0}"
PROOT="$ROOT/vendor/proot-operit2-v2.0.0-rc.3-arm64"
LOADER="$ROOT/vendor/proot-loader-operit2-v2.0.0-rc.3-arm64"
SIGNING_DIR="${ROAM_SIGNING_DIR:-$ROOT/.signing}"
KEYSTORE="$SIGNING_DIR/roam-pocket-test.p12"
PASSFILE="$SIGNING_DIR/roam-pocket-test.pass"
PIN_CERT="${ROAM_EXPECT_CERT_SHA:-}"
PIN_PROOT="289ced9c7ecad70e7355d400ad94847a7edbcabb8656b4ce640cb7b366ade6bd"
PIN_LOADER="b5a0e987562ebf83e5b04168991f4cadb09c0d1a3604b9d55549a9282497eedf"
TOOLS="${ROAM_TOOLS:-$ROOT/.cache/tools}"
DL="${ROAM_DL:-$ROOT/.cache/dl}"

fail() { echo "PREFLIGHT FAIL: $*" >&2; exit 1; }
ok() { echo "PASS  $*"; }

[ -f "$MANIFEST" ] || fail "missing native-home manifest: $MANIFEST"
[ -f "$RUNTIME/package.json" ] || fail "missing native-home runtime: $RUNTIME"
[ -f "$PROOT" ] || fail "missing pinned PRoot: $PROOT"
[ -f "$LOADER" ] || fail "missing pinned loader: $LOADER"
[ "$(sha256sum "$PROOT" | awk '{print $1}')" = "$PIN_PROOT" ] || fail "PRoot sha mismatch"
[ "$(sha256sum "$LOADER" | awk '{print $1}')" = "$PIN_LOADER" ] || fail "loader sha mismatch"
ok "Operit2 v2.0.0-rc.3 PRoot/loader pinned bytes unchanged"

python3 - "$RUNTIME" "$MANIFEST" "$ROOT/../boot-perf/apply_prewarm.py" "$DL/proot-x86_64-static" "$ROOT/../boot-022/apply_opt.py" "$ROOT/../hot-apply/apply_hot_apply.py" "$ROOT/../boot-023/apply_opt23.py" <<'PY'
import hashlib, json, os, sys
runtime, manifest_path, prewarm_script, proot_x86, apply_opt_script, hot_apply_script, apply_opt23_script = sys.argv[1:8]
m = json.load(open(manifest_path))
base = m.get('base') or {}
if str(base.get('version')) != '1.12.0':
    print('PREFLIGHT FAIL: manifest base version is', base.get('version')); sys.exit(1)
pkg = json.load(open(os.path.join(runtime, 'package.json')))
if str(pkg.get('version')) != '1.12.0':
    print('PREFLIGHT FAIL: runtime package version is', pkg.get('version')); sys.exit(1)
bad = []
for f in m.get('files', []):
    p = os.path.join(runtime, f['path'])
    if not os.path.isfile(p):
        bad.append('missing ' + f['path']); continue
    h = hashlib.sha256(open(p, 'rb').read()).hexdigest()
    if h != f['sha256']:
        bad.append('sha mismatch ' + f['path'])
if bad:
    print('PREFLIGHT FAIL: runtime does not match overlay manifest (' + '; '.join(bad[:6]) + ')')
    sys.exit(1)
if not os.path.isfile(os.path.join(runtime, 'dist/pi-roam.js')):
    print('PREFLIGHT FAIL: runtime missing dist/pi-roam.js'); sys.exit(1)
if not os.path.isdir(os.path.join(runtime, 'node_modules')):
    print('PREFLIGHT FAIL: runtime node_modules missing'); sys.exit(1)
main_js = os.path.join(runtime, 'dist/main.js')
src = open(main_js, encoding='utf-8').read()
if not os.path.isfile(prewarm_script):
    print('PREFLIGHT FAIL: missing boot-perf script: ' + prewarm_script); sys.exit(1)
if not os.path.isfile(proot_x86):
    print('INFO  x86_64 PRoot will be downloaded by tools/build_payload.sh: ' + proot_x86)
else:
    print('PASS  x86_64 PRoot present: ' + proot_x86)
if not os.path.isfile(apply_opt_script):
    print('PREFLIGHT FAIL: missing boot-022 apply_opt.py: ' + apply_opt_script); sys.exit(1)
if not os.path.isfile(hot_apply_script):
    print('PREFLIGHT FAIL: missing hot-apply script: ' + hot_apply_script); sys.exit(1)
if not os.path.isfile(apply_opt23_script):
    print('PREFLIGHT FAIL: missing boot-023 apply_opt23.py: ' + apply_opt23_script); sys.exit(1)
for mod in ('state.mjs', 'base_loader23.mjs', 'facet_cache23.mjs'):
    mp = os.path.join(os.path.dirname(apply_opt23_script), 'modules', mod)
    if not os.path.isfile(mp):
        print('PREFLIGHT FAIL: missing boot-023 module: ' + mp); sys.exit(1)
anchors = {
    'prewarm': ('...options.facetCache===void 0?{}:{cache:options.facetCache},', 1),
    'apply-base': ('fresh2=()=>buildBase(entry2,this.#platform,this.#prefix,resolved2,context)', 1),
    'apply-loopback': ('serve2=async request2=>building.file(request2.path,request2.headers.get("accept-encoding"))', 1),
}
# apply_opt's facet anchor is inserted by apply_prewarm.py; verify it exists in the
# prewarm hook source so preflight still proves the post-prewarm apply_opt anchor.
prewarm_src = open(prewarm_script, encoding='utf-8').read()
if prewarm_src.count('const {FacetCache}=await import("@earendil-works/chord/plugins");') < 1:
    print('PREFLIGHT FAIL: apply_prewarm.py no longer inserts the apply_opt facet anchor'); sys.exit(1)
for name,(anchor,want) in anchors.items():
    got=src.count(anchor)
    if got != want:
        print('PREFLIGHT FAIL: %s anchor count=%d in runtime main.js (expected %d)' % (name,got,want)); sys.exit(1)
for marker in ('pi-roam-facet-cache-v1','pi-roam-hot-apply-v1','pi-roam-base-cache-v1'):
    if marker in src:
        print('PREFLIGHT FAIL: native-home runtime main.js is already patched (%s); patches must be staging-only' % marker); sys.exit(1)
print('PASS  boot-perf apply_prewarm.py present (sha256=%s)' % hashlib.sha256(open(prewarm_script, 'rb').read()).hexdigest())
print('PASS  boot-022 apply_opt.py present (sha256=%s), hot-apply present (sha256=%s), boot-023 apply_opt23.py present (sha256=%s)' % (
    hashlib.sha256(open(apply_opt_script,'rb').read()).hexdigest(),
    hashlib.sha256(open(hot_apply_script,'rb').read()).hexdigest(),
    hashlib.sha256(open(apply_opt23_script,'rb').read()).hexdigest()))
print('PASS  runtime dist/main.js is unpatched with exactly 1 anchor for prewarm/applyOpt/hot-apply')
print('PASS  native-home overlay matches runtime: files=%d overlayTreeSha256=%s' % (len(m.get('files', [])), m.get('overlayTreeSha256', '')))
print('PASS  launcherUiSnapshotSha256=%s' % m.get('launcherUiSnapshotSha256', ''))
print('INFO  manifest builtAt=%s' % m.get('builtAt', ''))
PY

INSTANT_UI="${ROAM_INSTANT_UI_DIR:-$ROOT/../instant-start/ui}"
if [ -f "$INSTANT_UI/dist/index.html" ] && [ -f "$INSTANT_UI/dist/manifest.json" ]; then
  python3 - "$INSTANT_UI/dist" <<'PYI'
import hashlib, json, os, sys
d = sys.argv[1]
m = json.load(open(os.path.join(d, "manifest.json"), encoding="utf-8"))
raw = open(os.path.join(d, "index.html"), "rb").read()
if m.get("sha256") != hashlib.sha256(raw).hexdigest() or m.get("bytes") != len(raw):
    print("PREFLIGHT FAIL: instant ui manifest does not match index.html"); sys.exit(1)
if "<!--ROAM_INSTANT_BOOT_SLOT-->" not in raw.decode("utf-8"):
    print("PREFLIGHT FAIL: instant ui index missing boot slot"); sys.exit(1)
if (m.get("offline") or {}).get("noExternalRequests") is not True:
    print("PREFLIGHT FAIL: instant ui offline check not passed"); sys.exit(1)
print("PASS  instant ui dist consistent: bytes=%d sha256=%s launcherUiTreeSha=%s" % (
    len(raw), m.get("sha256",""), m.get("launcherUiTreeSha","")))
PYI
else
  fail "missing instant ui dist: $INSTANT_UI/dist/index.html (build instant-start/ui first)"
fi

PIN_APK=""
for cand in "$ROOT/dist/Roam-0.2.3.apk" "$ROOT/dist/Roam-0.2.2.apk"; do
  if [ -f "$cand" ]; then PIN_APK="$cand"; break; fi
done
if [ -n "$PIN_CERT" ] && [ -n "$PIN_APK" ] && [ -x "$TOOLS/build-tools/apksigner" ]; then
  CERT="$("$TOOLS/build-tools/apksigner" verify --print-certs "$PIN_APK" 2>/dev/null | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1)"
  [ "$CERT" = "$PIN_CERT" ] || fail "$(basename "$PIN_APK") certificate pin changed: $CERT"
  ok "$(basename "$PIN_APK") still carries expected signing certificate ($CERT)"
else
  echo "INFO  signing certificate pin skipped (set ROAM_EXPECT_CERT_SHA to check a release pin)"
fi
echo "INFO  next: ./build.sh, then ./verify.sh dist/Roam-0.2.4.apk"
echo "PREFLIGHT: PASS (ready for ./build.sh 0.2.4 / 7)"
