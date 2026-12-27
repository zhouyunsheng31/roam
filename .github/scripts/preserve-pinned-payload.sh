#!/usr/bin/env bash
# Preserve the Linux payload for the Roam 0.2.4 (versionCode 8) CI rebuild.
#
# Source of truth: the published GitHub Release v0.2.4 APK, strictly pinned by
# SHA-256 b41c86ef...f2b61. Its assets/payload/roam-linux-arm64.tar.gz and
# assets/payload/manifest.json are extracted byte-for-byte into out-dir and
# must be byte-identical to the same payload shipped in the published v0.2.3
# APK (pinned e1e514c1...975382), which carries the 0.2.3-origin payload.
set -euo pipefail

PIN_APK_024_SHA256="b41c86ef91ba02f9c3fa057f9ce6bf5cdc62fe1b335a43f9a2f3ea81647f2b61"
PIN_APK_023_SHA256="e1e514c1ac8419fccadbf099e8e6a03f7adcbbb5a21db1105c2d82559f975382"
PIN_PAYLOAD_TAR_SHA256="f3dc015d663406b7432779ae4efd926cbc72ab75a38cf89c2dd0e6eb3339949e"
PIN_PAYLOAD_MANIFEST_SHA256="1f35a41d807506929aa81675cba30187bcdd25a5d18f7fed0a3b1b2c22978a6d"

APK024=""
APK023=""
OUT_DIR=""
EVIDENCE=""

die() { echo "ERROR: $*" >&2; exit 1; }
sha() { sha256sum "$1" | awk '{print $1}'; }

while [ "$#" -gt 0 ]; do
  case "$1" in
    --apk-024) APK024="${2:-}"; shift 2 ;;
    --apk-023) APK023="${2:-}"; shift 2 ;;
    --out-dir) OUT_DIR="${2:-}"; shift 2 ;;
    --evidence) EVIDENCE="${2:-}"; shift 2 ;;
    -h|--help)
      cat <<'USAGE'
Usage: preserve-pinned-payload.sh --apk-024 <released-0.2.4.apk> \
  --apk-023 <released-0.2.3.apk> --out-dir <payload-0.2.4-dir> [--evidence <file>]

Verifies the two published APKs against fixed SHA-256 pins, extracts the exact
Linux payload archive + payload manifest from the v0.2.4 APK, proves the same
bytes are present in the v0.2.3 APK, and writes:
  <out-dir>/roam-linux-arm64.tar.gz
  <out-dir>/payload-manifest.json
USAGE
      exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

[ -n "$APK024" ] && [ -f "$APK024" ] || die "missing pinned v0.2.4 release APK: $APK024"
[ -n "$APK023" ] && [ -f "$APK023" ] || die "missing pinned v0.2.3 release APK: $APK023"
[ -n "$OUT_DIR" ] || die "--out-dir is required"

APK024_SHA="$(sha "$APK024")"
[ "$APK024_SHA" = "$PIN_APK_024_SHA256" ] || die "v0.2.4 release APK SHA-256 mismatch: $APK024_SHA != $PIN_APK_024_SHA256"
APK023_SHA="$(sha "$APK023")"
[ "$APK023_SHA" = "$PIN_APK_023_SHA256" ] || die "v0.2.3 release APK SHA-256 mismatch: $APK023_SHA != $PIN_APK_023_SHA256"
echo "PASS  v0.2.4 release APK pinned SHA-256 ($APK024_SHA)"
echo "PASS  v0.2.3 release APK pinned SHA-256 ($APK023_SHA)"

TMP="$(mktemp -d "${TMPDIR:-/tmp}/roam-payload-pin.XXXXXX")"
trap 'rm -rf "$TMP"' EXIT

mkdir -p "$OUT_DIR" "$TMP/v023"
rm -f "$OUT_DIR/roam-linux-arm64.tar.gz" "$OUT_DIR/payload-manifest.json"

unzip -p "$APK024" assets/payload/roam-linux-arm64.tar.gz > "$OUT_DIR/roam-linux-arm64.tar.gz"
unzip -p "$APK024" assets/payload/manifest.json > "$OUT_DIR/payload-manifest.json"
unzip -p "$APK023" assets/payload/roam-linux-arm64.tar.gz > "$TMP/v023/roam-linux-arm64.tar.gz"
unzip -p "$APK023" assets/payload/manifest.json > "$TMP/v023/payload-manifest.json"

TAR_SHA="$(sha "$OUT_DIR/roam-linux-arm64.tar.gz")"
MANIFEST_SHA="$(sha "$OUT_DIR/payload-manifest.json")"
[ "$TAR_SHA" = "$PIN_PAYLOAD_TAR_SHA256" ] || die "payload archive SHA-256 mismatch: $TAR_SHA != $PIN_PAYLOAD_TAR_SHA256"
[ "$MANIFEST_SHA" = "$PIN_PAYLOAD_MANIFEST_SHA256" ] || die "payload manifest SHA-256 mismatch: $MANIFEST_SHA != $PIN_PAYLOAD_MANIFEST_SHA256"
echo "PASS  extracted payload archive matches pinned 0.2.3-origin SHA-256 ($TAR_SHA)"
echo "PASS  extracted payload manifest matches pinned 0.2.3-origin SHA-256 ($MANIFEST_SHA)"

cmp -s "$OUT_DIR/roam-linux-arm64.tar.gz" "$TMP/v023/roam-linux-arm64.tar.gz" \
  || die "v0.2.4 APK payload archive differs byte-for-byte from v0.2.3 APK payload archive"
cmp -s "$OUT_DIR/payload-manifest.json" "$TMP/v023/payload-manifest.json" \
  || die "v0.2.4 APK payload manifest differs byte-for-byte from v0.2.3 APK payload manifest"
echo "PASS  v0.2.4 payload bytes are identical to v0.2.3 published payload (cmp)"

PAYLOAD_VERSION="$(python3 - "$OUT_DIR/payload-manifest.json" "$PIN_PAYLOAD_TAR_SHA256" <<'PY'
import json, sys
m = json.load(open(sys.argv[1], encoding="utf-8"))
want = sys.argv[2]
if m.get("archiveSha256") != want:
    raise SystemExit("manifest archiveSha256 mismatch: %r != %r" % (m.get("archiveSha256"), want))
print(m.get("payloadVersion", ""))
PY
)"
[ -n "$PAYLOAD_VERSION" ] || die "payloadVersion missing from manifest"
TAR_BYTES="$(stat -c %s "$OUT_DIR/roam-linux-arm64.tar.gz")"
MANIFEST_BYTES="$(stat -c %s "$OUT_DIR/payload-manifest.json")"

EVIDENCE_TEXT="$(cat <<INFO
pinnedReleaseApk024Sha256=$APK024_SHA
pinnedReleaseApk024Bytes=$(stat -c %s "$APK024")
pinnedReleaseApk023Sha256=$APK023_SHA
pinnedReleaseApk023Bytes=$(stat -c %s "$APK023")
payloadArchiveSha256=$TAR_SHA
payloadArchiveBytes=$TAR_BYTES
payloadManifestSha256=$MANIFEST_SHA
payloadManifestBytes=$MANIFEST_BYTES
payloadVersion=$PAYLOAD_VERSION
payloadMatchesPublished023=byte-identical
payloadSource=v0.2.4-release-apk-pinned-and-v0.2.3-release-apk-cmp
INFO
)"
printf '%s\n' "$EVIDENCE_TEXT"
if [ -n "$EVIDENCE" ]; then
  mkdir -p "$(dirname "$EVIDENCE")"
  printf '%s\n' "$EVIDENCE_TEXT" > "$EVIDENCE"
fi
echo "PASS  preserved payload ready: $OUT_DIR (archive bytes=$TAR_BYTES, manifest bytes=$MANIFEST_BYTES)"
