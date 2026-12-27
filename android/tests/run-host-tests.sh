#!/usr/bin/env bash
# Host JVM tests for pure-Java parts + optional real payload extraction.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CLASSES="$ROOT/.cache/host-tests-classes"
WORK="$ROOT/.cache/host-tests-work"
rm -rf "$CLASSES" "$WORK"
mkdir -p "$CLASSES" "$WORK"
cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT
javac -encoding UTF-8 -d "$CLASSES" \
  "$ROOT/src/app/roam/pocket/JsonUtil.java" \
  "$ROOT/src/app/roam/pocket/StatusSnapshot.java" \
  "$ROOT/src/app/roam/pocket/StartupTrace.java" \
  "$ROOT/src/app/roam/pocket/RuntimeDiagnostics.java" \
  "$ROOT/src/app/roam/pocket/DiagnosticReport.java" \
  "$ROOT/src/app/roam/pocket/FileChooserPolicy.java" \
  "$ROOT/src/app/roam/pocket/HomeSeeder.java" \
  "$ROOT/src/app/roam/pocket/BuiltinPluginBackup.java" \
  "$ROOT/src/app/roam/pocket/PiComponentUpgrade.java" \
  "$ROOT/src/app/roam/pocket/ProcessProbe.java" \
  "$ROOT/src/app/roam/pocket/PayloadPolicy.java" \
  "$ROOT/src/app/roam/pocket/HttpProbe.java" \
  "$ROOT/src/app/roam/pocket/TarExtractor.java" \
  "$ROOT/src/app/roam/pocket/HardlinkProbe.java" \
  "$ROOT/src/app/roam/pocket/Link2SymlinkPolicy.java" \
  "$ROOT/src/app/roam/pocket/MiniJson.java" \
  "$ROOT/src/app/roam/pocket/InstantFingerprint.java" \
  "$ROOT/src/app/roam/pocket/InstantStateStore.java" \
  "$ROOT/src/app/roam/pocket/InstantHandoff.java" \
  "$ROOT/src/app/roam/pocket/LaunchRecovery.java" \
  "$ROOT/src/app/roam/pocket/InstantPage.java" \
  "$ROOT/src/app/roam/pocket/InstantScripts.java" \
  "$ROOT/src/app/roam/pocket/LocalWebScripts.java" \
  "$ROOT/src/app/roam/pocket/MetricsPromptPosition.java" \
  "$ROOT/src/app/roam/pocket/PiDbSeedReader.java" \
  "$ROOT/src/app/roam/pocket/StartupMetricsClient.java" \
  "$ROOT/tests/RunHostTests.java"
ROAM_VERSION="${ROAM_VERSION:-0.2.4}"
python3 "$ROOT/tests/check-024-meta.py" "$ROOT"
PAYLOAD_GZ="${ROAM_PAYLOAD_GZ:-$ROOT/dist/payload-${ROAM_VERSION}/roam-linux-arm64.tar.gz}"
PAYLOAD_MANIFEST="$(dirname "$PAYLOAD_GZ")/payload-manifest.json"
export ROAM_EXPECT_SESSION_FRAME_SHA=""
if [ -f "$PAYLOAD_MANIFEST" ]; then
  ROAM_EXPECT_SESSION_FRAME_SHA="$(python3 - "$PAYLOAD_MANIFEST" <<'PY'
import json,sys
try:
    m=json.load(open(sys.argv[1],encoding='utf-8'))
    for f in m.get('restoredBaseFiles') or []:
        if f.get('path')=='opt/pi-roam/plugins/coding/session-frame.tsx':
            print(f.get('sha256','')); break
except Exception:
    pass
PY
)"
  export ROAM_EXPECT_SESSION_FRAME_SHA
fi
if [ "${ROAM_TEST_REAL_PAYLOAD:-1}" = "1" ] && [ -f "$PAYLOAD_GZ" ]; then
  java -Xmx512M -cp "$CLASSES" RunHostTests "$WORK" "$PAYLOAD_GZ"
else
  java -Xmx256M -cp "$CLASSES" RunHostTests "$WORK" ""
fi
python3 "$ROOT/tests/validate_json.py" "$WORK"
if [ -f "$PAYLOAD_GZ" ] && [ -f "$PAYLOAD_MANIFEST" ]; then
  python3 "$ROOT/tools/payload_ledger.py" verify --archive "$PAYLOAD_GZ" --manifest "$PAYLOAD_MANIFEST"
fi
# Keep the contract sample as evidence, remove bulky extracted files.
EVIDENCE_DIR="${ROAM_EVIDENCE_DIR:-$ROOT/dist/evidence-${ROAM_VERSION}}"
mkdir -p "$EVIDENCE_DIR"
cp "$WORK/runtime.json" "$EVIDENCE_DIR/runtime-sample.json"
cp "$WORK/runtime-degraded.json" "$EVIDENCE_DIR/runtime-degraded-sample.json"
cp "$WORK/bridge.json" "$EVIDENCE_DIR/bridge-status-sample.json"
if [ -f "$WORK/backup-manifest-sample.json" ]; then
  cp "$WORK/backup-manifest-sample.json" "$EVIDENCE_DIR/backup-manifest-sample.json"
  cp "$WORK/backup-README-sample.md" "$EVIDENCE_DIR/backup-README-sample.md"
fi
rm -rf "$WORK"
