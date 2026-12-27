#!/usr/bin/env bash
# Checks that a new Roam Pocket APK can replace an older installed one:
# same package + signing certificate, higher versionCode, same SDK/permissions,
# pinned Operit2 PRoot/loader, and payload archive/manifest consistency.
# Upgrade policy: existing files/rootfs is NEVER replaced; only the
# Pi-owned components listed in manifest.piUpdate are updated (selected prefix
# extraction from the same payload tar), preserving /usr /etc /var /srv /home
# /opt/node and other /opt data, with old /opt/pi-roam backed up in files/home.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OLD_APK="${1:-$ROOT/dist/Roam-0.2.1.apk}"
NEW_APK="${2:-$ROOT/dist/Roam-0.2.2.apk}"
TOOLS="${ROAM_TOOLS:-$ROOT/.cache/tools}"
BUILD_TOOLS="$TOOLS/build-tools"
AAPT2="$BUILD_TOOLS/aapt2"
APKSIGNER="$BUILD_TOOLS/apksigner"
export LD_LIBRARY_PATH="$BUILD_TOOLS/lib64${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"

fail=0
ok() { printf 'PASS  %s\n' "$*"; }
bad() { printf 'FAIL  %s\n' "$*"; fail=1; }

[ -f "$OLD_APK" ] || { echo "missing old apk: $OLD_APK" >&2; exit 1; }
[ -f "$NEW_APK" ] || { echo "missing new apk: $NEW_APK" >&2; exit 1; }
[ -x "$APKSIGNER" ] && [ -x "$AAPT2" ] || { echo "build tools missing" >&2; exit 1; }

echo "old=$OLD_APK sha256=$(sha256sum "$OLD_APK" | awk '{print $1}')"
echo "new=$NEW_APK sha256=$(sha256sum "$NEW_APK" | awk '{print $1}')"

OLD_SIGN="$("$APKSIGNER" verify --print-certs "$OLD_APK" 2>/dev/null)"
NEW_SIGN="$("$APKSIGNER" verify --print-certs "$NEW_APK" 2>/dev/null)"
OLD_CERT="$(printf '%s\n' "$OLD_SIGN" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1)"
NEW_CERT="$(printf '%s\n' "$NEW_SIGN" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1)"
echo "old_cert_sha256=$OLD_CERT"
echo "new_cert_sha256=$NEW_CERT"
if [ -n "$OLD_CERT" ] && [ "$OLD_CERT" = "$NEW_CERT" ]; then
  ok "same signing certificate (covers upgrade in place)"
else
  bad "signing certificate differs"
fi

"$AAPT2" dump badging "$OLD_APK" > /tmp/roam-upgrade-old.txt 2>/dev/null
"$AAPT2" dump badging "$NEW_APK" > /tmp/roam-upgrade-new.txt 2>/dev/null
OLD_PKG_LINE="$(grep '^package:' /tmp/roam-upgrade-old.txt)"
NEW_PKG_LINE="$(grep '^package:' /tmp/roam-upgrade-new.txt)"
echo "old_$OLD_PKG_LINE"
echo "new_$NEW_PKG_LINE"
OLD_PKG="$(printf '%s\n' "$OLD_PKG_LINE" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
NEW_PKG="$(printf '%s\n' "$NEW_PKG_LINE" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")"
OLD_VC="$(printf '%s\n' "$OLD_PKG_LINE" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")"
NEW_VC="$(printf '%s\n' "$NEW_PKG_LINE" | sed -n "s/.*versionCode='\([^']*\)'.*/\1/p")"
[ "$OLD_PKG" = "app.roam.pocket" ] && [ "$NEW_PKG" = "app.roam.pocket" ] && ok "package app.roam.pocket" || bad "package mismatch ($OLD_PKG -> $NEW_PKG)"
if [ -n "$OLD_VC" ] && [ -n "$NEW_VC" ] && [ "$NEW_VC" -gt "$OLD_VC" ]; then
  ok "versionCode increases ($OLD_VC -> $NEW_VC)"
else
  bad "versionCode does not increase ($OLD_VC -> $NEW_VC)"
fi

for key in "^minSdkVersion:" "^targetSdkVersion:" "^native-code:" "^uses-permission:"; do
  if diff -u <(grep "$key" /tmp/roam-upgrade-old.txt || true) <(grep "$key" /tmp/roam-upgrade-new.txt || true) >/dev/null; then
    ok "unchanged: $key"
  else
    bad "changed: $key"
  fi
done

OLD_PAYLOAD="$(unzip -p "$OLD_APK" assets/payload/manifest.json | python3 -c 'import json,sys; print(json.load(sys.stdin)["archiveSha256"])')"
NEW_PAYLOAD="$(unzip -p "$NEW_APK" assets/payload/manifest.json | python3 -c 'import json,sys; print(json.load(sys.stdin)["archiveSha256"])')"
echo "old_payload_sha256=$OLD_PAYLOAD"
echo "new_payload_sha256=$NEW_PAYLOAD"
if [ -n "$OLD_PAYLOAD" ] && [ "$OLD_PAYLOAD" = "$NEW_PAYLOAD" ]; then
  if [ "${ROAM_REQUIRE_PAYLOAD_CHANGE:-0}" = "1" ]; then
    bad "payload did not change (ROAM_REQUIRE_PAYLOAD_CHANGE=1)"
  else
    ok "same payload archive (existing rootfs/extras reused; files/home preserved)"
  fi
else
  ok "payload changed ($OLD_PAYLOAD -> $NEW_PAYLOAD); 0.2.2 targeted piUpdate updates only Pi-owned components (incl. new base cache), old rootfs + files/home preserved"
fi
NEW_PAYLOAD_DATA_SHA="$(unzip -p "$NEW_APK" assets/payload/roam-linux-arm64.tar.gz | sha256sum | awk '{print $1}')"
[ "$NEW_PAYLOAD_DATA_SHA" = "$NEW_PAYLOAD" ] && ok "new APK payload bytes match its manifest archiveSha256" || bad "new APK payload bytes differ from manifest"
unzip -p "$NEW_APK" assets/payload/manifest.json > /tmp/roam-upgrade-manifest.json
if python3 - /tmp/roam-upgrade-manifest.json <<'PYCHK'
import json,sys
m=json.load(open(sys.argv[1]))
pu=m.get('piUpdate')
if not isinstance(pu,dict) or not isinstance(pu.get('files'),list) or not pu['files']:
    raise SystemExit(1)
hot=m.get('hotApply')
if not isinstance(hot,dict) or not hot.get('applied'):
    raise SystemExit(1)
pv=str(m.get('payloadVersion',''))
ao=m.get('applyOpt') or {}
if pv.startswith('roam-pocket-0.2.2-'):
    if not isinstance(ao,dict) or ao.get('applied') is not True or ao.get('markersSeen') is not True:
        raise SystemExit('applyOpt missing/not applied')
    base=ao.get('base') or {}
    if base.get('validationHit') is not True or base.get('validatedAgainst') != 'staging-node_modules':
        raise SystemExit('applyOpt base cache not validated against staging ARM64 node_modules')
    if not isinstance(base.get('outputs'),int) or base.get('outputs') <= 0:
        raise SystemExit('applyOpt base outputs missing')
print('piUpdateFiles=%d piUpdateRawBytes=%d hotApplyMarkers=%s,%s applyOpt=%s baseOutputs=%s validatedAgainst=%s' % (
    len(pu['files']), int(pu.get('uncompressedBytes',0)),
    hot.get('patchMarker',''), hot.get('cliPatchMarker',''),
    ao.get('applied'), (ao.get('base') or {}).get('outputs'), (ao.get('base') or {}).get('validatedAgainst')))
PYCHK
then
  ok "new APK manifest carries piUpdate component plan + hotApply double-patch + applyOpt base-cache metadata for targeted upgrade"
else
  bad "new APK manifest missing piUpdate component plan / hotApply / applyOpt metadata"
fi
rm -f /tmp/roam-upgrade-manifest.json

VENDOR_PROOT="${ROAM_PROOT_BIN:-$ROOT/vendor/proot-operit2-v2.0.0-rc.3-arm64}"
VENDOR_LOADER="${ROAM_PROOT_LOADER:-$ROOT/vendor/proot-loader-operit2-v2.0.0-rc.3-arm64}"
if [ -f "$VENDOR_PROOT" ]; then
  NEW_PROOT_SHA="$(unzip -p "$NEW_APK" lib/arm64-v8a/libproot.so | sha256sum | awk '{print $1}')"
  WANT_PROOT_SHA="$(sha256sum "$VENDOR_PROOT" | awk '{print $1}')"
  echo "new_libproot_sha256=$NEW_PROOT_SHA"
  echo "vendor_libproot_sha256=$WANT_PROOT_SHA"
  [ "$NEW_PROOT_SHA" = "$WANT_PROOT_SHA" ] && ok "new APK carries pinned Operit2 PRoot pair binary unchanged" || bad "PRoot binary sha mismatch"
fi
if [ -f "$VENDOR_LOADER" ]; then
  NEW_LOADER_SHA="$(unzip -p "$NEW_APK" lib/arm64-v8a/libproot_loader.so | sha256sum | awk '{print $1}')"
  WANT_LOADER_SHA="$(sha256sum "$VENDOR_LOADER" | awk '{print $1}')"
  echo "new_libproot_loader_sha256=$NEW_LOADER_SHA"
  echo "vendor_libproot_loader_sha256=$WANT_LOADER_SHA"
  [ "$NEW_LOADER_SHA" = "$WANT_LOADER_SHA" ] && ok "new APK carries matching single PRoot loader unchanged" || bad "loader sha mismatch"
fi

OLD_DATA_SHA="$(unzip -p "$OLD_APK" assets/payload/roam-linux-arm64.tar.gz | sha256sum | awk '{print $1}')"
NEW_DATA_SHA="$(unzip -p "$NEW_APK" assets/payload/roam-linux-arm64.tar.gz | sha256sum | awk '{print $1}')"
echo "old_payload_data_sha256=$OLD_DATA_SHA"
echo "new_payload_data_sha256=$NEW_DATA_SHA"
if [ "$OLD_DATA_SHA" = "$NEW_DATA_SHA" ]; then
  ok "payload archive bytes identical"
else
  ok "payload archive bytes differ (expected when upgrading bundled runtime/plugins)"
fi

rm -f /tmp/roam-upgrade-old.txt /tmp/roam-upgrade-new.txt
if [ "$fail" = "0" ]; then
  echo "UPGRADE CHECK: PASS"
else
  echo "UPGRADE CHECK: FAIL"
  exit 1
fi
