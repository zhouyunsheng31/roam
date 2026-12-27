#!/usr/bin/env bash
# Rebuild the native-home runtime and the distributable overlay from the pinned @earendil-works/pi-roam 1.12.0 tarball.
# Usage: ./build.sh
# Environment:
#   NODE26                 path to Node.js >= 26.15.1 (default: node on PATH)
#   NPM                    npm executable (default: npm next to NODE26, then PATH)
#   PI_ROAM_TARBALL        override path to pi-roam-1.12.0.tgz (default: .cache/pi-roam-1.12.0.tgz)
#   PI_ROAM_NODE_MODULES   existing node_modules directory for @earendil-works/pi-roam 1.12.0;
#                          when omitted, dependencies are installed once under
#                          .cache/pi-roam-1.12.0-deps/node_modules (requires npm + registry access)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BASE_VERSION="1.12.0"
TARBALL_SHA="eda59f1b29dae416a39db9d6ce753ef80c1636cb8712a05e5c524ce376de2a41"
CACHE="$ROOT/.cache"
TARBALL="${PI_ROAM_TARBALL:-$CACHE/pi-roam-$BASE_VERSION.tgz}"
NODE="${NODE26:-$(command -v node || true)}"
if [ -z "$NODE" ] || [ ! -x "$NODE" ]; then
  echo "[build] Node.js >= 26.15.1 is required (install Node 26.15.1+ or set NODE26)" >&2
  exit 1
fi
"$NODE" -e '
const [a,b,c] = process.versions.node.split(".").map(Number);
if (a < 26 || (a === 26 && (b < 15 || (b === 15 && c < 1)))) {
  console.error("[build] Node.js >= 26.15.1 is required; current " + process.versions.node);
  process.exit(1);
}'
NODE_DIR="$(cd "$(dirname "$NODE")" && pwd)"
NPM="${NPM:-}"
if [ -z "$NPM" ]; then
  if [ -x "$NODE_DIR/npm" ]; then NPM="$NODE_DIR/npm"; else NPM="$(command -v npm || true)"; fi
fi
TARBALL_URL="https://registry.npmjs.org/@earendil-works/pi-roam/-/pi-roam-$BASE_VERSION.tgz"

if [ ! -f "$TARBALL" ]; then
  mkdir -p "$CACHE"
  echo "[build] downloading $TARBALL_URL"
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 300 -o "$TARBALL.part" "$TARBALL_URL"
  mv "$TARBALL.part" "$TARBALL"
fi
got="$(sha256sum "$TARBALL" | awk '{print $1}')"
[ "$got" = "$TARBALL_SHA" ] || { echo "[build] tarball sha256 mismatch: $got != $TARBALL_SHA" >&2; exit 1; }

RUNTIME="$ROOT/runtime/pi-roam-$BASE_VERSION"
rm -rf "$RUNTIME"
mkdir -p "$RUNTIME" "$ROOT/runtime"
tar -xzf "$TARBALL" -C "$RUNTIME" --strip-components=1
ver="$("$NODE" -e 'console.log(require(process.argv[1]).version)' "$RUNTIME/package.json")"
[ "$ver" = "$BASE_VERSION" ] || { echo "[build] base version is $ver, expected $BASE_VERSION" >&2; exit 1; }

# Apply our source overlay (modified/new plugin and TS source files), then apply the
# small patch set to the pinned upstream dist JS files. Upstream dist bundles (including
# their embedded provider constants) are not redistributed in this repository.
cp -a "$ROOT/overlay-src/." "$RUNTIME/"
"$NODE" "$ROOT/scripts/apply-upstream-patches.mjs" "$RUNTIME"
# Vendor the launcher UI module snapshot into the home plugin.
rm -rf "$RUNTIME/plugins/home/launcher"
mkdir -p "$RUNTIME/plugins/home/launcher"
cp -a "$ROOT/vendor/launcher-ui/." "$RUNTIME/plugins/home/launcher/"

# Resolve the runtime's node_modules (for local/dev runtime and for payload packaging).
DEPS="$CACHE/pi-roam-$BASE_VERSION-deps"
if [ -n "${PI_ROAM_NODE_MODULES:-}" ]; then
  [ -d "$PI_ROAM_NODE_MODULES" ] || { echo "[build] PI_ROAM_NODE_MODULES not found: $PI_ROAM_NODE_MODULES" >&2; exit 1; }
  ln -s "$(cd "$PI_ROAM_NODE_MODULES" && pwd)" "$RUNTIME/node_modules"
elif [ -d "$DEPS/node_modules" ]; then
  ln -s "$DEPS/node_modules" "$RUNTIME/node_modules"
else
  [ -n "$NPM" ] && [ -x "$NPM" ] || { echo "[build] npm not found (needed to install Pi Roam dependencies once; or set PI_ROAM_NODE_MODULES)" >&2; exit 1; }
  mkdir -p "$DEPS"
  cp "$RUNTIME/package.json" "$DEPS/package.json"
  echo "[build] installing @earendil-works/pi-roam@$BASE_VERSION dependencies into $DEPS (one-time)"
  ( cd "$DEPS" && PATH="$NODE_DIR:$PATH" "$NPM" install --omit=dev --omit=peer --ignore-scripts --no-audit --no-fund )
  rm -f "$DEPS/node_modules/.package-lock.json"
  rm -rf "$RUNTIME/node_modules"
  ln -s "$DEPS/node_modules" "$RUNTIME/node_modules"
fi

# Syntax check the patched dist JS files.
for js in dist/main.js dist/src/things/store.js dist/src/things/app-order.js; do
  "$NODE" --check "$RUNTIME/$js"
done

# Distributable overlay: only changed/new files relative to the base install root (/opt/pi-roam).
OUT="$ROOT/dist"
rm -rf "$OUT"
mkdir -p "$OUT/pi-roam-overlay"
cp -a "$ROOT/overlay-src/." "$OUT/pi-roam-overlay/"
# Add the three upstream dist files with our small patches applied (generated above).
for rel in dist/main.js dist/src/things/store.js dist/src/things/app-order.js; do
  mkdir -p "$OUT/pi-roam-overlay/$(dirname "$rel")"
  cp -a "$RUNTIME/$rel" "$OUT/pi-roam-overlay/$rel"
done
mkdir -p "$OUT/pi-roam-overlay/plugins/home/launcher"
cp -a "$ROOT/vendor/launcher-ui/." "$OUT/pi-roam-overlay/plugins/home/launcher/"

cat > "$OUT/apply.sh" <<'APPLY'
#!/usr/bin/env bash
# Apply the Roam native-home overlay onto an unpacked @earendil-works/pi-roam 1.12.0 install root.
# Usage: ./apply.sh <pi-roam-root>   (e.g. /opt/pi-roam inside the Android PRoot rootfs)
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TARGET="${1:-}"
[ -n "$TARGET" ] || { echo "usage: $0 <pi-roam-root>" >&2; exit 2; }
[ -f "$TARGET/package.json" ] || { echo "not a pi-roam root: $TARGET" >&2; exit 2; }
ver="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("version",""))' "$TARGET/package.json")"
[ "$ver" = "1.12.0" ] || { echo "base pi-roam must be 1.12.0, got: $ver" >&2; exit 2; }
cp -a "$HERE/pi-roam-overlay/." "$TARGET/"
echo "applied Roam native-home overlay onto pi-roam $ver at $TARGET"
APPLY
chmod +x "$OUT/apply.sh"

# Manifest: base version + every overlay file with sha256 + aggregate tree hash.
"$NODE" - "$OUT" "$ROOT" "$BASE_VERSION" <<'NODE'
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const out = process.argv[2], root = process.argv[3], base = process.argv[4];
const over = path.join(out, 'pi-roam-overlay');
const files = [];
(function walk(dir, rel) {
  for (const name of fs.readdirSync(dir).sort()) {
    const abs = path.join(dir, name);
    const r = rel ? rel + '/' + name : name;
    const st = fs.statSync(abs);
    if (st.isDirectory()) walk(abs, r);
    else {
      const bytes = fs.readFileSync(abs);
      files.push({ path: r, bytes: bytes.length, sha256: crypto.createHash('sha256').update(bytes).digest('hex') });
    }
  }
})(over, '');
const tree = crypto.createHash('sha256').update(files.map(f => f.path + '\0' + f.sha256 + '\n').join('')).digest('hex');
const launcherFiles = [];
(function walk(dir, rel) {
  for (const name of fs.readdirSync(dir).sort()) {
    const abs = path.join(dir, name);
    const r = rel ? rel + '/' + name : name;
    const st = fs.statSync(abs);
    if (st.isDirectory()) walk(abs, r);
    else launcherFiles.push({ path: r, sha256: crypto.createHash('sha256').update(fs.readFileSync(abs)).digest('hex') });
  }
})(path.join(root, 'vendor', 'launcher-ui'), '');
const launcherHash = crypto.createHash('sha256').update(launcherFiles.map(f => f.path + '\0' + f.sha256 + '\n').join('')).digest('hex');
fs.writeFileSync(path.join(out, 'manifest.json'), JSON.stringify({
  base: { package: '@earendil-works/pi-roam', version: base, tarballSha256: 'eda59f1b29dae416a39db9d6ce753ef80c1636cb8712a05e5c524ce376de2a41' },
  overlayTreeSha256: tree,
  launcherUiSnapshotSha256: launcherHash,
  files,
  builtAt: new Date().toISOString(),
}, null, 2) + '\n');
console.log(`[build] overlay tree ${tree} (${files.length} files), launcher ${launcherHash}`);
NODE

echo "[build] runtime: $RUNTIME"
echo "[build] overlay: $OUT/pi-roam-overlay (apply with $OUT/apply.sh)"
