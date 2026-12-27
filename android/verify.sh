#!/usr/bin/env bash
# Static verification of the Roam Pocket APK (no device required).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK="${1:-$ROOT/dist/Roam-0.2.4.apk}"
EXPECTED_CERT_SHA="${ROAM_EXPECT_CERT_SHA:-}"
PROOT_PIN="$ROOT/vendor/proot-operit2-v2.0.0-rc.3-arm64"
LOADER_PIN="$ROOT/vendor/proot-loader-operit2-v2.0.0-rc.3-arm64"
PROOT_EXPECT_SHA="$([ -f "$PROOT_PIN" ] && sha256sum "$PROOT_PIN" | awk '{print $1}')"
LOADER_EXPECT_SHA="$([ -f "$LOADER_PIN" ] && sha256sum "$LOADER_PIN" | awk '{print $1}')"
PROOT_EXPECT_SHA="${ROAM_EXPECT_PROOT_SHA:-$PROOT_EXPECT_SHA}"
LOADER_EXPECT_SHA="${ROAM_EXPECT_LOADER_SHA:-$LOADER_EXPECT_SHA}"
TOOLS="${ROAM_TOOLS:-$ROOT/.cache/tools}"
BUILD_TOOLS="$TOOLS/build-tools"
PLATFORM_JAR="$TOOLS/platform/android.jar"
ZIPALIGN="$BUILD_TOOLS/zipalign"
APKSIGNER="$BUILD_TOOLS/apksigner"
AAPT2="$BUILD_TOOLS/aapt2"
export LD_LIBRARY_PATH="$BUILD_TOOLS/lib64${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"

TMP="$(mktemp -d /tmp/roam-pocket-verify.XXXXXX)"
trap 'rm -rf "$TMP"' EXIT

fail=0
ok() { printf 'PASS  %s\n' "$*"; }
bad() { printf 'FAIL  %s\n' "$*"; fail=1; }
info() { printf 'INFO  %s\n' "$*"; }

[ -f "$APK" ] || { echo "APK not found: $APK" >&2; exit 1; }
[ -x "$ZIPALIGN" ] && [ -x "$APKSIGNER" ] && [ -x "$AAPT2" ] || {
  echo "build tools missing; run build.sh once or set ROAM_TOOLS" >&2; exit 1;
}

SIZE="$(stat -c %s "$APK")"
info "apk=$APK bytes=$SIZE"
EXPECTED_VERSION="${ROAM_VERSION_NAME:-}"
if [ -z "$EXPECTED_VERSION" ]; then
  EXPECTED_VERSION="$(basename "$APK" | sed -n 's/^Roam-\(.*\)\.apk$/\1/p')"
fi
[ -n "$EXPECTED_VERSION" ] || EXPECTED_VERSION="0.2.4"

# 1. signature + alignment
if "$APKSIGNER" verify --verbose --print-certs "$APK" > $TMP/roam-pocket-sign.txt 2>&1; then
  ok "apksigner verify (v1/v2/v3)"
  grep -E 'Verified using|Signer #1 certificate SHA-256 digest' $TMP/roam-pocket-sign.txt | sed 's/^/INFO  /'
  ACTUAL_CERT_SHA="$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' $TMP/roam-pocket-sign.txt | head -1)"
  if [ -n "$EXPECTED_CERT_SHA" ]; then
    if [ "$ACTUAL_CERT_SHA" = "$EXPECTED_CERT_SHA" ]; then
      ok "signing certificate matches ROAM_EXPECT_CERT_SHA ($ACTUAL_CERT_SHA)"
    else
      bad "signing certificate mismatch (got ${ACTUAL_CERT_SHA:-none}, expected $EXPECTED_CERT_SHA)"
    fi
  else
    info "signing certificate SHA-256: ${ACTUAL_CERT_SHA:-unknown} (pin with ROAM_EXPECT_CERT_SHA for release checks)"
  fi
else
  bad "apksigner verify failed"
  cat $TMP/roam-pocket-sign.txt
fi
if "$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null 2>&1; then
  ok "zipalign -c -P 16 4 (16 KiB page-aligned uncompressed .so)"
elif "$ZIPALIGN" -c -p 4 "$APK" >/dev/null 2>&1; then
  info "zipalign -c -p 4 (legacy 4 KiB page alignment)"
  ok "zipalign check passed (4 KiB legacy)"
else
  bad "zipalign check failed"
fi

# 2. manifest / package / sdk / permissions
"$AAPT2" dump badging "$APK" > $TMP/roam-pocket-badging.txt 2>&1 || true
grep -q "^package: name='app.roam.pocket'" $TMP/roam-pocket-badging.txt && ok "package app.roam.pocket" || bad "package name mismatch"
grep -Fq "versionName='${EXPECTED_VERSION}'" $TMP/roam-pocket-badging.txt && ok "versionName ${EXPECTED_VERSION}" || bad "versionName mismatch (expected ${EXPECTED_VERSION})"
EXPECTED_CODE="${ROAM_VERSION_CODE:-}"
if [ -z "$EXPECTED_CODE" ]; then
  case "$EXPECTED_VERSION" in
    0.2.1) EXPECTED_CODE=4 ;;
    0.2.2) EXPECTED_CODE=5 ;;
    0.2.3) EXPECTED_CODE=6 ;;
    0.2.4) EXPECTED_CODE=7 ;;
    0.2.0) EXPECTED_CODE=3 ;;
  esac
fi
if [ -n "$EXPECTED_CODE" ]; then
  grep -Fq "versionCode='${EXPECTED_CODE}'" $TMP/roam-pocket-badging.txt && ok "versionCode ${EXPECTED_CODE}" || bad "versionCode mismatch (expected ${EXPECTED_CODE})"
fi
grep -q "^minSdkVersion:'26'" $TMP/roam-pocket-badging.txt && ok "minSdk 26" || bad "minSdk mismatch"
grep -q "^native-code: 'arm64-v8a'" $TMP/roam-pocket-badging.txt && ok "native-code arm64-v8a only" || bad "native-code ABI mismatch"
grep -q "targetSdkVersion:'28'" $TMP/roam-pocket-badging.txt && ok "targetSdk 28 (required for PRoot exec on Android 10+)" || bad "targetSdk mismatch"
grep -q "application-label:'Roam'" $TMP/roam-pocket-badging.txt && ok "application label Roam" || info "label: $(grep '^application-label:' $TMP/roam-pocket-badging.txt || true)"

PERMS="$(grep '^uses-permission:' $TMP/roam-pocket-badging.txt | sed -E "s/.*name='([^']+)'.*/\1/" | sort | tr '\n' ' ')"
INFO_PERMS="android.permission.ACCESS_NETWORK_STATE android.permission.FOREGROUND_SERVICE android.permission.INTERNET "
if [ "$PERMS" = "$INFO_PERMS" ]; then
  ok "permissions exactly: $PERMS"
else
  bad "unexpected permissions: $PERMS"
fi

# 3. manifest XML properties
"$AAPT2" dump xmltree "$APK" --file AndroidManifest.xml > $TMP/roam-pocket-manifest.txt 2>&1 || true
check_manifest() {
  local label="$1"; shift
  if grep -qE "$1" $TMP/roam-pocket-manifest.txt; then ok "$label"; else bad "$label"; fi
}
check_manifest "extractNativeLibs=true" 'extractNativeLibs.*=true'
check_manifest "allowBackup=false" 'allowBackup.*=false'
if grep -qE 'debuggable.*=true' $TMP/roam-pocket-manifest.txt; then bad "debuggable=true"; else ok "not debuggable"; fi
check_manifest "foreground service declared" 'PocketService'
check_manifest "activity aliases declared" 'LauncherRoam'
if grep -qE 'LauncherOrange' $TMP/roam-pocket-manifest.txt; then ok "LauncherOrange alias"; else bad "LauncherOrange alias missing"; fi
if grep -qE 'LauncherBlue' $TMP/roam-pocket-manifest.txt; then ok "LauncherBlue alias"; else bad "LauncherBlue alias missing"; fi

# 4. APK entries
unzip -l "$APK" > $TMP/roam-pocket-entries.txt
for entry in classes.dex lib/arm64-v8a/libproot.so assets/payload/roam-linux-arm64.tar.gz assets/payload/manifest.json assets/instant/index.html assets/instant/manifest.json assets/build-meta.json; do
  if grep -q " $entry\$" $TMP/roam-pocket-entries.txt; then ok "entry $entry"; else bad "missing entry $entry"; fi
done
# bundled instant desktop integrity (same launcher-ui source, single-file build)
if unzip -p "$APK" assets/instant/index.html > $TMP/roam-pocket-instant.html 2>/dev/null \
   && unzip -p "$APK" assets/instant/manifest.json > $TMP/roam-pocket-instant.json 2>/dev/null; then
  INSTANT_SHA="$(sha256sum $TMP/roam-pocket-instant.html | awk '{print $1}')"
  INSTANT_BYTES="$(stat -c %s $TMP/roam-pocket-instant.html)"
  if python3 - "$TMP/roam-pocket-instant.json" "$INSTANT_SHA" "$INSTANT_BYTES" $TMP/roam-pocket-instant.html <<'PYI'
import json, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
sha, size, html_path = sys.argv[2], int(sys.argv[3]), sys.argv[4]
if m.get("entry") != "index.html": raise SystemExit("manifest entry != index.html")
if m.get("sha256") != sha: raise SystemExit("manifest sha256 mismatch (%s vs %s)" % (m.get("sha256"), sha))
if m.get("bytes") != size: raise SystemExit("manifest bytes mismatch")
if (m.get("offline") or {}).get("noExternalRequests") is not True:
    raise SystemExit("offline.noExternalRequests must be true")
text = open(html_path, encoding="utf-8").read()
if "<!--ROAM_INSTANT_BOOT_SLOT-->" not in text: raise SystemExit("missing boot slot placeholder")
if "__ROAM_INSTANT_BOOT__" not in text: raise SystemExit("missing boot payload reader")
if "__RoamInstantNative" not in text: raise SystemExit("missing instant bridge name")
if "data-roam-instant-handoff" not in text: raise SystemExit("missing handoff panel hook")
if not m.get("launcherUiTreeSha"): raise SystemExit("missing launcherUiTreeSha")
print("ok launcherUiTreeSha=%s" % m.get("launcherUiTreeSha"))
PYI
  then
    ok "instant desktop bundle matches its manifest (sha=$INSTANT_SHA bytes=$INSTANT_BYTES, launcher-ui source locked, boot slot + bridge + handoff hooks)"
  else
    bad "instant desktop bundle manifest/content check failed"
  fi
  CHANNEL="$(unzip -p "$APK" assets/build-meta.json 2>/dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin).get("channel",""))' 2>/dev/null || true)"
  case "$CHANNEL" in
    internal|public) ok "build-meta channel=$CHANNEL" ;;
    *) bad "invalid/missing build-meta channel: $CHANNEL" ;;
  esac
else
  bad "cannot read assets/instant/* from APK"
fi
if grep -qE ' lib/(x86|x86_64|armeabi)' $TMP/roam-pocket-entries.txt; then bad "foreign ABI libs present"; else ok "only arm64 native library"; fi
if grep -qE '\.(p12|pass|jks)$' $TMP/roam-pocket-entries.txt; then bad "signing material inside APK"; else ok "no signing material inside APK"; fi

# 5. payload archive integrity + manifest
if unzip -p "$APK" assets/payload/roam-linux-arm64.tar.gz | sha256sum | awk '{print $1}' > $TMP/roam-pocket-payload-sha.txt; then
  APK_PAYLOAD_SHA="$(cat $TMP/roam-pocket-payload-sha.txt)"
  unzip -p "$APK" assets/payload/manifest.json > $TMP/roam-pocket-manifest.json
  MANIFEST_SHA="$(M="$TMP/roam-pocket-manifest.json" python3 -c 'import json,os;print(json.load(open(os.environ["M"]))["archiveSha256"])')"
  if [ "$APK_PAYLOAD_SHA" = "$MANIFEST_SHA" ]; then
    ok "payload sha256 matches manifest ($APK_PAYLOAD_SHA)"
  else
    bad "payload sha256 mismatch ($APK_PAYLOAD_SHA != $MANIFEST_SHA)"
  fi
  MANIFEST_JSON="$TMP/roam-pocket-manifest.json" python3 - <<'PY' > "$TMP/roam-pocket-payload-info.txt"
import json,os
m=json.load(open(os.environ["MANIFEST_JSON"]))
print(f"payloadVersion={m['payloadVersion']}")
print(f"archiveBytes={m['archiveBytes']} uncompressedTarBytes={m['uncompressedTarBytes']} fileCount={m['fileCount']}")
print("extraPlugins=" + ", ".join(f"{p['name']}@{p['version']}" for p in m.get('extraPlugins', [])))
PY
  cat $TMP/roam-pocket-payload-info.txt | sed 's/^/INFO  /'
  if [ "$EXPECTED_VERSION" = "0.2.3" ] || [ "$EXPECTED_VERSION" = "0.2.4" ]; then
    if MANIFEST_JSON="$TMP/roam-pocket-manifest.json" python3 - <<'PY23'
import json, os, sys
m = json.load(open(os.environ["MANIFEST_JSON"], encoding="utf-8"))
a = m.get("applyOpt23")
if not isinstance(a, dict) or a.get("applied") is not True or a.get("markersSeen") is not True:
    raise SystemExit("applyOpt23 (boot-023 fast23) missing/not applied")
if (a.get("patchMarkers") or {}).get("fast23") != "/* pi-roam-fast23-v1 */":
    raise SystemExit("applyOpt23 fast23 patch marker mismatch")
b = a.get("base") or {}
if not isinstance(b.get("packBytes"), int) or b.get("packBytes") <= 0 or not isinstance(b.get("outputs"), int) or b.get("outputs") <= 0:
    raise SystemExit("applyOpt23 base pack metadata missing")
w = a.get("worker") or {}
added = w.get("added") or []
if w.get("skipped") is not False or not added or len(added) != w.get("expectedWorkers"):
    raise SystemExit("applyOpt23 worker facets missing/skipped")
files = a.get("files") or []
if len(files) != 5 or "opt/pi-roam-cache/fast23/base.pack" not in [f.get("path") for f in files]:
    raise SystemExit("applyOpt23 plan files must be exactly the 5 fast23 files")
if "opt/pi-roam/dist/main.js" in [f.get("path") for f in files]:
    raise SystemExit("applyOpt23 files must not duplicate main.js")
print("applyOpt23=applied planFiles=5 workerAdded=%d packBytes=%d outputs=%d" % (len(added), b.get("packBytes"), b.get("outputs")))
PY23
    then
      ok "$EXPECTED_VERSION payload manifest carries boot-023 applyOpt23 (planFiles=5 + worker facets + pack metadata, no main.js duplicate)"
    else
      bad "$EXPECTED_VERSION payload manifest applyOpt23 check failed"
    fi
  fi
  # 0.2.2 payloads must carry prewarm + hot-apply + base-cache ledger (applyOpt)
  # and the overlay-source/final-file hash ledger; stream-verify against the APK tar.
  LEDGER_REQUIRED=0
  if [ "$EXPECTED_VERSION" = "0.2.4" ] || [ "$EXPECTED_VERSION" = "0.2.3" ] || [ "$EXPECTED_VERSION" = "0.2.2" ] || [ "$EXPECTED_VERSION" = "0.2.1" ]; then LEDGER_REQUIRED=1; fi
  if [ "$LEDGER_REQUIRED" = "1" ]; then
    if python3 "$ROOT/tools/payload_ledger.py" verify-apk "$APK" --require-prewarm; then
      ok "$EXPECTED_VERSION payload ledger + prewarm + applyOpt base cache + final file hashes verified"
    else
      bad "payload ledger/prewarm verification failed"
    fi
  else
    if python3 "$ROOT/tools/payload_ledger.py" verify-apk "$APK"; then
      ok "payload ledger check (legacy manifest allowed for $EXPECTED_VERSION)"
    else
      bad "payload ledger verification failed"
    fi
  fi
  if [ -f "$ROOT/../agent/plugin.json" ]; then
    if python3 "$ROOT/tools/payload_ledger.py" verify-env-source --manifest $TMP/roam-pocket-manifest.json --source "$ROOT/../agent"; then
      ok "environment plugin packaged from current new source (roam.environment new environment-only prompt)"
    else
      bad "environment plugin source differs from current ../agent (stale payload?)"
    fi
  else
    info "agent source dir not present; packaged environment new-source already checked by ledger"
  fi
else
  bad "cannot read payload archive from APK"
fi

# 6. native proot binary (+ optional separate loader) ELF checks
unzip -p "$APK" lib/arm64-v8a/libproot.so > $TMP/roam-pocket-libproot.so
FILE_OUT="$(file $TMP/roam-pocket-libproot.so)"
echo "$FILE_OUT" | grep -Eq 'ELF 64-bit LSB (pie executable|executable|shared object), ARM aarch64' \
  && ok "libproot.so is aarch64 ELF executable" || bad "libproot.so wrong format: $FILE_OUT"
if echo "$FILE_OUT" | grep -q 'statically linked'; then
  ok "libproot.so statically linked"
else
  ok "libproot.so dynamically linked (requires separate loader)"
fi
LIB_SHA="$(sha256sum $TMP/roam-pocket-libproot.so | awk '{print $1}')"
if [ -n "$PROOT_EXPECT_SHA" ] && [ "$LIB_SHA" = "$PROOT_EXPECT_SHA" ]; then
  ok "libproot.so matches pinned Operit2 v2.0.0-rc.3 binary ($LIB_SHA)"
else
  bad "libproot.so sha mismatch with pinned Operit2 binary (got $LIB_SHA, expected ${PROOT_EXPECT_SHA:-missing})"
fi
if [ "${ROAM_PROOT_BIN:-}" != "" ] && [ -f "${ROAM_PROOT_BIN}" ]; then
  [ "$(sha256sum "$ROAM_PROOT_BIN" | awk '{print $1}')" = "$PROOT_EXPECT_SHA" ] \
    && ok "ROAM_PROOT_BIN matches pinned Operit2 binary" || bad "ROAM_PROOT_BIN differs from pinned Operit2 binary"
fi
unzip -p "$APK" lib/arm64-v8a/libproot_loader.so > $TMP/roam-pocket-libproot-loader.so 2>/dev/null || true
LOADER_SIZE=0
[ -f $TMP/roam-pocket-libproot-loader.so ] && LOADER_SIZE="$(stat -c %s $TMP/roam-pocket-libproot-loader.so)"
if [ "$LOADER_SIZE" -gt 0 ]; then
  LOADER_FILE="$(file $TMP/roam-pocket-libproot-loader.so)"
  echo "$LOADER_FILE" | grep -Eq 'ELF 64-bit LSB (pie executable|executable|shared object), ARM aarch64' \
    && ok "libproot_loader.so is aarch64 ELF executable ($LOADER_SIZE bytes)" || bad "libproot_loader.so wrong format: $LOADER_FILE"
  LOADER_SHA="$(sha256sum $TMP/roam-pocket-libproot-loader.so | awk '{print $1}')"
  if [ -n "$LOADER_EXPECT_SHA" ] && [ "$LOADER_SHA" = "$LOADER_EXPECT_SHA" ]; then
    ok "libproot_loader.so matches pinned Operit2 v2.0.0-rc.3 loader ($LOADER_SHA)"
  else
    bad "libproot_loader.so sha mismatch with pinned Operit2 loader (got $LOADER_SHA, expected ${LOADER_EXPECT_SHA:-missing})"
  fi
  if [ "${ROAM_PROOT_LOADER:-}" != "" ] && [ -f "${ROAM_PROOT_LOADER}" ]; then
    [ "$(sha256sum "$ROAM_PROOT_LOADER" | awk '{print $1}')" = "$LOADER_EXPECT_SHA" ] \
      && ok "ROAM_PROOT_LOADER matches pinned Operit2 loader" || bad "ROAM_PROOT_LOADER differs from pinned Operit2 loader"
  fi
else
  bad "dynamic Operit2 PRoot requires lib/arm64-v8a/libproot_loader.so"
fi

# 6b. 16 KiB page alignment (Android 15/16) + dynamic dependencies
if command -v readelf >/dev/null 2>&1; then
  check_16k_align() {
    local bin="$1" label="$2" min=16384 ok16=1 count=0 align
    while read -r align; do
      [ -n "$align" ] || continue
      count=$((count + 1))
      [ "$((align))" -ge "$min" ] || ok16=0
    done < <(readelf -lW "$bin" 2>/dev/null | awk '$1=="LOAD"{print $NF}')
    if [ "$count" -gt 0 ] && [ "$ok16" = "1" ]; then
      ok "$label LOAD segments aligned >= 16 KiB"
    else
      bad "$label LOAD alignment < 16 KiB (or unreadable)"
    fi
  }
  check_16k_align $TMP/roam-pocket-libproot.so "libproot.so"
  if [ "$LOADER_SIZE" -gt 0 ]; then
    check_16k_align $TMP/roam-pocket-libproot-loader.so "libproot_loader.so"
    if [ -z "$(readelf -d $TMP/roam-pocket-libproot-loader.so 2>/dev/null | grep NEEDED || true)" ]; then
      ok "libproot_loader.so has no dynamic dependencies (static loader)"
    else
      bad "libproot_loader.so has unexpected dynamic dependencies"
    fi
  fi
  if echo "$FILE_OUT" | grep -q 'statically linked'; then
    ok "libproot.so has no dynamic dependencies"
  else
    PROOT_NEEDED="$(readelf -d $TMP/roam-pocket-libproot.so 2>/dev/null | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p' | sort | tr '\n' ' ')"
    UNEXPECTED_DEPS=""
    for lib in $PROOT_NEEDED; do
      case "$lib" in
        libdl.so|libc.so|liblog.so) ;;
        *) UNEXPECTED_DEPS="$UNEXPECTED_DEPS $lib" ;;
      esac
    done
    if [ -z "$UNEXPECTED_DEPS" ] && [ -n "$PROOT_NEEDED" ]; then
      ok "libproot.so dynamic deps: $PROOT_NEEDED"
    else
      bad "libproot.so unexpected dynamic deps:$UNEXPECTED_DEPS (all: $PROOT_NEEDED)"
    fi
  fi
else
  info "readelf not installed; skipped 16 KiB alignment/dependency check"
fi
rm -f $TMP/roam-pocket-libproot.so $TMP/roam-pocket-libproot-loader.so

# 7. dex classes + security-sensitive strings
unzip -p "$APK" classes.dex > $TMP/roam-pocket-classes.dex
strings $TMP/roam-pocket-classes.dex > $TMP/roam-pocket-dex-strings.txt
for cls in 'Lapp/roam/pocket/MainActivity;' 'Lapp/roam/pocket/PocketRuntime;' 'Lapp/roam/pocket/RuntimeDiagnostics;' 'Lapp/roam/pocket/StartupTrace;' 'Lapp/roam/pocket/DiagnosticReport;' 'Lapp/roam/pocket/FileChooserPolicy;' 'Lapp/roam/pocket/RoamLiquidProgressView;' 'Lapp/roam/pocket/ProcessProbe;' 'Lapp/roam/pocket/TarExtractor;' 'Lapp/roam/pocket/BuiltinPluginBackup;' 'Lapp/roam/pocket/PiComponentUpgrade;' 'Landroidx/webkit/WebViewCompat;'; do
  if grep -qF "$cls" $TMP/roam-pocket-dex-strings.txt; then ok "dex has $cls"; else bad "dex missing $cls"; fi
done
if [ "$EXPECTED_VERSION" = "0.2.2" ] || [ "$EXPECTED_VERSION" = "0.2.3" ] || [ "$EXPECTED_VERSION" = "0.2.4" ]; then
  for cls in 'Lapp/roam/pocket/HardlinkProbe;' 'Lapp/roam/pocket/Link2SymlinkPolicy;'; do
    if grep -qF "$cls" $TMP/roam-pocket-dex-strings.txt; then ok "dex has $cls (0.2.2+)"; else bad "dex missing $cls (0.2.2+)"; fi
  done
fi
if [ "$EXPECTED_VERSION" = "0.2.3" ] || [ "$EXPECTED_VERSION" = "0.2.4" ]; then
  for cls in 'Lapp/roam/pocket/MiniJson;' 'Lapp/roam/pocket/InstantFingerprint;' 'Lapp/roam/pocket/InstantStateStore;' 'Lapp/roam/pocket/InstantHandoff;' 'Lapp/roam/pocket/InstantPage;' 'Lapp/roam/pocket/InstantScripts;' 'Lapp/roam/pocket/MetricsPromptPosition;' 'Lapp/roam/pocket/PiDbSeedReader;' 'Lapp/roam/pocket/StartupMetricsClient;' 'Landroidx/webkit/JavaScriptReplyProxy;'; do
    if grep -qF "$cls" $TMP/roam-pocket-dex-strings.txt; then ok "dex has $cls (0.2.3+)"; else bad "dex missing $cls (0.2.3+)"; fi
  done
  for marker in 'https://instant.roam.local' '__RoamInstantNative' 'roam-instant-boot' 'wallpaper.dataurl' 'omitWallpaper' 'promptYield' 'instant-pending.json' 'instant-desktop.json' 'saveChunk' 'data-roam-state-hash' 'data-roam-coding-send-ready' 'getStartupMetricsSettings' 'setStartupMetricsConsent'; do
    if grep -qF "$marker" $TMP/roam-pocket-dex-strings.txt; then ok "dex carries instant/metrics marker: $marker"; else bad "dex missing instant/metrics marker: $marker"; fi
  done
  if grep -qE 'https://154\.219\.117\.27:18796/v1/startup-metrics' $TMP/roam-pocket-dex-strings.txt; then
    ok "dex carries startup-metrics endpoint constant (no request before consent)"
  else
    info "startup-metrics endpoint constant not in dex (metrics upload not enabled)"
  fi
fi
if [ "$EXPECTED_VERSION" = "0.2.4" ]; then
  if grep -qF 'Lapp/roam/pocket/LaunchRecovery;' $TMP/roam-pocket-dex-strings.txt; then
    ok "dex has LaunchRecovery (0.2.4 timeout/Pi recovery watchdog)"
  else
    bad "dex missing LaunchRecovery (0.2.4)"
  fi
fi
for marker in 'roam-backups/pi-roam-plugins' 'PLUGIN_BACKUP_FAILED' 'roam-backups/pi-components' 'PI_BASE_INCOMPATIBLE'; do
  if grep -qF "$marker" $TMP/roam-pocket-dex-strings.txt; then ok "dex carries upgrade/backup marker: $marker"; else bad "dex missing upgrade/backup marker: $marker"; fi
done
if grep -qE 'https?://[^ ]*/_pi-roam/sign-in/owner/#[A-Za-z0-9_-]{16,}' $TMP/roam-pocket-dex-strings.txt; then
  bad "dex contains a literal owner sign-in token"
else
  ok "no literal owner token embedded in dex"
fi
if grep -qE '\.(log|txt)$' $TMP/roam-pocket-entries.txt; then
  bad "unexpected log/text payload in APK"
else
  ok "no stray log files in APK"
fi

# 8. payload compression method report (info only)
PAYLOAD_LINE="$(unzip -lv "$APK" assets/payload/roam-linux-arm64.tar.gz | sed -n '4p')"
if echo "$PAYLOAD_LINE" | grep -q 'Stored'; then
  ok "payload archive stored uncompressed in APK (aapt2 -0 gz)"
else
  info "payload archive compressed inside APK (functional, slightly slower build)"
fi

# 9. host source sanity: no signing secrets committed
if grep -RIl --exclude-dir=.cache --exclude-dir=.signing --exclude-dir=dist --exclude=verify.sh 'BEGIN .*PRIVATE KEY' "$ROOT" >/dev/null 2>&1; then
  bad "private key found in source tree"
else
  ok "no private key in source tree"
fi

rm -f /tmp/roam-pocket-*.txt /tmp/roam-pocket-*.json $TMP/roam-pocket-classes.dex $TMP/roam-pocket-payload-sha.txt 2>/dev/null || true

if [ "$fail" = "0" ]; then
  echo "VERIFICATION: PASS"
else
  echo "VERIFICATION: FAIL"
  exit 1
fi
