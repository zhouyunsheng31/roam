#!/usr/bin/env bash
# Builds the bundled Linux arm64 payload for Roam Pocket:
#   Ubuntu 24.04.3 base rootfs + Node.js v26.15.1 + patched Pi Roam 1.12.0
#   + optional in-repo Pi Roam plugins (agent/ and desktop/plugin/)
# Output: dist/payload/roam-linux-arm64.tar.gz + payload-manifest.json
#
# All downloads are pinned by URL + SHA-256 and kept under .cache/dl.
# Environment:
#   ROAM_EXTRA_PLUGINS   colon-separated extra plugin folders; default:
#                        ../agent and ../desktop/plugin when they contain plugin.json
#   ROAM_PI_ROAM_DIR     complete unpacked @earendil-works/pi-roam 1.12.0 package root
#                        (with a real node_modules directory); default:
#                        ../native-home/runtime if present, else the local install
#   ROAM_DL              download/cache directory (default: android/.cache/dl); external value is read-only
#   ROAM_PAYLOAD_DIR     output directory (default: dist/payload-${ROAM_VERSION:-0.2.4})
#   ROAM_SKIP_PAYLOAD=1  reuse existing outputs in ROAM_PAYLOAD_DIR if present
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DL="${ROAM_DL:-$ROOT/.cache/dl}"
EXTERNAL_DL=0
if [ -n "${ROAM_DL:-}" ] && [ "$DL" != "$ROOT/.cache/dl" ]; then EXTERNAL_DL=1; fi
STAGE="$ROOT/.cache/payload-stage"
VERSION_NAME="${ROAM_VERSION:-0.2.4}"
OUT="${ROAM_PAYLOAD_DIR:-$ROOT/dist/payload-${VERSION_NAME}}"
TMP_OUT="$ROOT/.cache/payload-out"

UBUNTU_URL="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"
UBUNTU_SHA="7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048"
NODE_URL="https://nodejs.org/dist/v26.15.1/node-v26.15.1-linux-arm64.tar.xz"
NODE_SHA="47740c479c839dec174bfffccda8207540211c4d33031759fa168472f2fa6420"
LIBATOMIC_URL="http://ports.ubuntu.com/ubuntu-ports/pool/main/g/gcc-14/libatomic1_14-20240412-0ubuntu1_arm64.deb"
LIBATOMIC_SHA="017fa4bd88e8ff1cbaf75a26765b8c1255a5cd91d6ce838273bcb64190f15e37"
ESBUILD_VERSION="0.28.2"
ESBUILD_URL="https://registry.npmjs.org/@esbuild/linux-arm64/-/linux-arm64-${ESBUILD_VERSION}.tgz"
ESBUILD_SHA="a96dbfa41d3ef5dbd1ef22b1c10d5187be9267e86093a870f06402a7ec931596"
PIROAM_LICENSE_URL="https://raw.githubusercontent.com/earendil-works/pi/main/LICENSE"
PIROAM_LICENSE_SHA="4780a6e9d4b2213784027092b8f305d49059728495fab1ddb93f3c6fb8b283c7"
PIROAM_VERSION="${ROAM_PI_ROAM_VERSION:-1.12.0}"
PAYLOAD_VERSION="${ROAM_PAYLOAD_VERSION:-roam-pocket-${VERSION_NAME}-ubuntu24.04.3-node26.15.1-piroam${PIROAM_VERSION}}"
NATIVE_HOME_RUNTIME="$ROOT/../native-home/runtime/pi-roam-1.12.0"
PI_SRC="${ROAM_PI_ROAM_DIR:-}"
if [ -z "$PI_SRC" ]; then
  PI_SRC="$NATIVE_HOME_RUNTIME"
fi
# Allow ROAM_PI_ROAM_DIR to name the runtime wrapper dir (contains pi-roam-1.12.0/).
if [ -d "$PI_SRC" ] && [ ! -f "$PI_SRC/package.json" ] && [ -f "$PI_SRC/pi-roam-1.12.0/package.json" ]; then
  PI_SRC="$PI_SRC/pi-roam-1.12.0"
fi

log() { printf '[payload] %s\n' "$*"; }
die() { printf '[payload] ERROR: %s\n' "$*" >&2; exit 1; }

if [ "${ROAM_SKIP_PAYLOAD:-0}" = "1" ] && [ -f "$OUT/roam-linux-arm64.tar.gz" ] && [ -f "$OUT/payload-manifest.json" ]; then
  log "reusing existing payload in $OUT"
  exit 0
fi

for bin in curl tar gzip unzip python3 sha256sum cp dpkg-deb; do
  command -v "$bin" >/dev/null 2>&1 || die "缺少命令: $bin"
done
NODE_BIN="${NODE26:-node}"
if command -v "$NODE_BIN" >/dev/null 2>&1; then NODE_BIN="$(command -v "$NODE_BIN")"; fi
[ -x "$NODE_BIN" ] || die "缺少 Node.js >= 26.15.1（设置 NODE26）"
NODE_BIN="$(readlink -f "$NODE_BIN")"
"$NODE_BIN" -e '
const [a,b,c] = process.versions.node.split(".").map(Number);
if (a < 26 || (a === 26 && (b < 15 || (b === 15 && c < 1)))) {
  console.error("Node.js >= 26.15.1 required, got " + process.versions.node); process.exit(1);
}' || die "Node.js 版本需 >= 26.15.1: $NODE_BIN"
PROOT_X86="${ROAM_PROOT_X86:-$DL/proot-x86_64-static}"
PROOT_X86_URL="https://github.com/proot-me/proot/releases/download/v5.5.0/proot"
PROOT_X86_SHA="${ROAM_PROOT_X86_SHA:-db185300a9daabbce86aca7632d8c7fdc4249f6f153171954013b70c5f491ec0}"

if [ "$EXTERNAL_DL" = "1" ]; then
  [ -d "$DL" ] || die "外部 ROAM_DL 不存在: $DL"
else
  mkdir -p "$DL"
fi
mkdir -p "$OUT" "$ROOT/.cache"

fetch() {
  local url="$1" dest="$2" want="$3"
  if [ ! -f "$dest" ]; then
    [ "$EXTERNAL_DL" = "0" ] || die "外部 ROAM_DL 缺少缓存文件: $dest（公共构建不写入外部缓存）"
    log "下载 $(basename "$dest")"
    curl -fsSL --retry 3 --connect-timeout 15 --max-time 300 -o "$dest.part" "$url"
    mv "$dest.part" "$dest"
  fi
  local got
  got="$(sha256sum "$dest" | awk '{print $1}')"
  [ "$got" = "$want" ] || die "SHA-256 不匹配: $dest ($got != $want)"
}

fetch "$UBUNTU_URL" "$DL/ubuntu-base-24.04.3-base-arm64.tar.gz" "$UBUNTU_SHA"
fetch "$NODE_URL" "$DL/node-v26.15.1-linux-arm64.tar.xz" "$NODE_SHA"
fetch "$LIBATOMIC_URL" "$DL/libatomic1_arm64.deb" "$LIBATOMIC_SHA"
fetch "$ESBUILD_URL" "$DL/esbuild-linux-arm64-0.28.2.tgz" "$ESBUILD_SHA"
fetch "$PIROAM_LICENSE_URL" "$DL/pi-roam-LICENSE.txt" "$PIROAM_LICENSE_SHA"
# Host x86_64 PRoot used only during payload prewarm/base-cache build steps (never shipped in the payload).
if [ ! -x "$PROOT_X86" ]; then
  fetch "$PROOT_X86_URL" "$PROOT_X86" "$PROOT_X86_SHA"
  chmod +x "$PROOT_X86"
else
  got_proot="$(sha256sum "$PROOT_X86" | awk '{print $1}')"
  if [ "$got_proot" != "$PROOT_X86_SHA" ]; then
    die "现有 x86_64 PRoot SHA-256 不匹配: $PROOT_X86 ($got_proot != $PROOT_X86_SHA；若复用已校验的本机构建缓存，请显式设置 ROAM_PROOT_X86_SHA)"
  fi
fi

if [ ! -f "$PI_SRC/package.json" ]; then
  die "找不到 Pi Roam $PIROAM_VERSION 包根: $PI_SRC（先运行 ../native-home/build.sh，或设置 ROAM_PI_ROAM_DIR 指向带 node_modules 的完整已补丁运行时）"
fi
PI_SRC="$(cd "$PI_SRC" && pwd)"
have_ver="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1])).get("version",""))' "$PI_SRC/package.json")"
[ "$have_ver" = "$PIROAM_VERSION" ] || die "Pi Roam 版本不符: $have_ver != $PIROAM_VERSION (ROAM_PI_ROAM_DIR=$PI_SRC)"
[ -f "$PI_SRC/dist/pi-roam.js" ] || die "Pi Roam 包缺少 dist/pi-roam.js: $PI_SRC"
if [ ! -d "$PI_SRC/node_modules" ] && [ ! -L "$PI_SRC/node_modules" ]; then
  die "Pi Roam 包根缺少 node_modules（需自包含完整运行时）: $PI_SRC"
fi
if [ -L "$PI_SRC/node_modules" ]; then
  NM_TARGET="$(readlink -f "$PI_SRC/node_modules" 2>/dev/null || true)"
  [ -n "$NM_TARGET" ] && [ -d "$NM_TARGET" ] || die "Pi Roam 包根的 node_modules 符号链接目标不存在: $PI_SRC/node_modules"
  log "注意: $PI_SRC/node_modules 是符号链接；构建时将其真实内容 $NM_TARGET 硬链接复制进 payload（PRoot 内自包含）"
else
  NM_TARGET="$PI_SRC/node_modules"
fi
esbuild_dep="$(python3 - "$PI_SRC/package.json" <<'PYCHK'
import json,sys
d=json.load(open(sys.argv[1]))
print((d.get("dependencies") or {}).get("esbuild",""))
PYCHK
)"
case "$esbuild_dep" in
  "$ESBUILD_VERSION"|"^$ESBUILD_VERSION"|"~$ESBUILD_VERSION") ;;
  *) die "Pi Roam 期望 esbuild=$esbuild_dep，本构建链固定 @esbuild/linux-arm64=$ESBUILD_VERSION；请更新工具链" ;;
esac
log "Pi Roam runtime: $PI_SRC (version $have_ver, self-contained node_modules)"

NATIVE_HOME_MANIFEST="${ROAM_NATIVE_HOME_MANIFEST:-$ROOT/../native-home/dist/manifest.json}"
OVERLAY_TREE_SHA=""
LAUNCHER_SHA=""
PIROAM_TARBALL_SHA=""
if [ -f "$NATIVE_HOME_MANIFEST" ]; then
  python3 - "$PI_SRC" "$NATIVE_HOME_MANIFEST" "$PIROAM_VERSION" > "$ROOT/.cache/native-home-verify.txt" <<'PYCHK' || { cat "$ROOT/.cache/native-home-verify.txt" >&2; die "native-home overlay verification failed against $PI_SRC"; }
import hashlib, json, os, sys
pi_src, manifest_path, want_ver = sys.argv[1:4]
m = json.load(open(manifest_path))
base = m.get('base') or {}
if str(base.get('version')) != want_ver:
    print('manifest base version mismatch:', base.get('version'), '!=', want_ver); sys.exit(1)
bad = []
for f in m.get('files', []):
    p = os.path.join(pi_src, f['path'])
    if not os.path.isfile(p):
        bad.append('missing ' + f['path']); continue
    h = hashlib.sha256(open(p, 'rb').read()).hexdigest()
    if h != f['sha256']:
        bad.append('sha mismatch ' + f['path'])
if bad:
    print('native-home overlay files do not match runtime:', '; '.join(bad[:5])); sys.exit(1)
print('overlayTreeSha256=' + str(m.get('overlayTreeSha256', '')))
print('launcherUiSnapshotSha256=' + str(m.get('launcherUiSnapshotSha256', '')))
print('piRoamTarballSha256=' + str(base.get('tarballSha256', '')))
print('files=' + str(len(m.get('files', []))))
PYCHK
  cat "$ROOT/.cache/native-home-verify.txt" | sed 's/^/[payload] overlay /'
  OVERLAY_TREE_SHA="$(sed -n 's/^overlayTreeSha256=//p' "$ROOT/.cache/native-home-verify.txt")"
  LAUNCHER_SHA="$(sed -n 's/^launcherUiSnapshotSha256=//p' "$ROOT/.cache/native-home-verify.txt")"
  PIROAM_TARBALL_SHA="$(sed -n 's/^piRoamTarballSha256=//p' "$ROOT/.cache/native-home-verify.txt")"
else
  log "未找到 native-home manifest（$NATIVE_HOME_MANIFEST）；按纯 ROAM_PI_ROAM_DIR 构建，不校验/记录 overlay 哈希"
fi

rm -rf "$STAGE" "$TMP_OUT"
mkdir -p "$STAGE/rootfs" "$STAGE/work" "$TMP_OUT"
# Always clean the large staging directory on failure (unless explicitly debugging),
# so a failed build does not leave ~700 MB behind on a tight disk.
if [ "${ROAM_KEEP_PAYLOAD_STAGE:-0}" != "1" ]; then
  trap 'rm -rf "$STAGE" "$TMP_OUT"' EXIT
fi

log "解压 Ubuntu 24.04.3 arm64 rootfs"
tar -xzf "$DL/ubuntu-base-24.04.3-base-arm64.tar.gz" -C "$STAGE/rootfs"
log "安装 libatomic1（Node arm64 运行所需）"
dpkg-deb -x "$DL/libatomic1_arm64.deb" "$STAGE/rootfs"

log "安装 Node.js v26.15.1 linux-arm64"
tar -xJf "$DL/node-v26.15.1-linux-arm64.tar.xz" -C "$STAGE/work" --strip-components=1 \
  node-v26.15.1-linux-arm64/bin/node node-v26.15.1-linux-arm64/LICENSE
mkdir -p "$STAGE/rootfs/opt/node/bin"
cp "$STAGE/work/bin/node" "$STAGE/rootfs/opt/node/bin/node"
chmod 0755 "$STAGE/rootfs/opt/node/bin/node"
cp "$STAGE/work/LICENSE" "$STAGE/rootfs/opt/node/LICENSE"

log "安装 Pi Roam $PIROAM_VERSION 运行时（完整补丁包根含 node_modules）"
mkdir -p "$STAGE/rootfs/opt/pi-roam"
if cp -al "$PI_SRC/." "$STAGE/rootfs/opt/pi-roam/" 2>/dev/null; then
  log "已硬链接复制 Pi Roam（不额外占用磁盘）"
else
  cp -a "$PI_SRC/." "$STAGE/rootfs/opt/pi-roam/"
fi
if [ -L "$STAGE/rootfs/opt/pi-roam/node_modules" ]; then
  rm -f "$STAGE/rootfs/opt/pi-roam/node_modules"
  mkdir -p "$STAGE/rootfs/opt/pi-roam/node_modules"
  if cp -al "$NM_TARGET/." "$STAGE/rootfs/opt/pi-roam/node_modules/" 2>/dev/null; then
    log "已按目标真实内容安装 node_modules（payload 内无外部符号链接）"
  else
    cp -a "$NM_TARGET/." "$STAGE/rootfs/opt/pi-roam/node_modules/"
  fi
fi
if [ -f "$PI_SRC/LICENSE" ]; then
  cp "$PI_SRC/LICENSE" "$STAGE/rootfs/opt/pi-roam/LICENSE"
else
  cp "$DL/pi-roam-LICENSE.txt" "$STAGE/rootfs/opt/pi-roam/LICENSE"
fi

# Prune optional binaries for other platforms; arm64 device only needs linux-arm64.
log "裁剪非 arm64 可选二进制并补齐 @esbuild/linux-arm64@$ESBUILD_VERSION"
rm -rf "$STAGE/rootfs/opt/pi-roam/node_modules/@esbuild"
mkdir -p "$STAGE/rootfs/opt/pi-roam/node_modules/@esbuild"
rm -rf "$STAGE/work/package"
tar -xzf "$DL/esbuild-linux-arm64-${ESBUILD_VERSION}.tgz" -C "$STAGE/work"
mkdir -p "$STAGE/rootfs/opt/pi-roam/node_modules/@esbuild/linux-arm64"
cp -a "$STAGE/work/package/." "$STAGE/rootfs/opt/pi-roam/node_modules/@esbuild/linux-arm64/"
PIENV_BIN="$STAGE/rootfs/opt/pi-roam/node_modules/@earendil-works/pi-env/bin"
if [ -d "$PIENV_BIN" ]; then
  for d in "$PIENV_BIN"/*; do
    [ -d "$d" ] || continue
    base="$(basename "$d")"
    if [ "$base" != "pi-env-linux-arm64" ]; then rm -rf "$d"; fi
  done
fi
# Test/evidence/CI files are not part of the runtime payload.
rm -rf "$STAGE/rootfs/opt/pi-roam/test" "$STAGE/rootfs/opt/pi-roam/bench" \
       "$STAGE/rootfs/opt/pi-roam/.github" "$STAGE/rootfs/opt/pi-roam/scripts" 2>/dev/null || true

# Extra Pi Roam plugins: the Roam Agent environment plugin (roam.environment) is bundled.
# Native Home is built into the patched Pi Roam 1.12.0 runtime (native-home/runtime),
# not an extra plugin. ROAM_EXTRA_PLUGINS can add explicit plugin folders for other builds.
EXTRA_LIST="${ROAM_EXTRA_PLUGINS:-}"
if [ -z "$EXTRA_LIST" ]; then
  [ -f "$ROOT/../agent/plugin.json" ] && EXTRA_LIST="$ROOT/../agent"
fi
mkdir -p "$STAGE/rootfs/opt/roam-extras/plugins"
EXTRA_JSON="$STAGE/work/extra-plugins.json"
python3 - "$EXTRA_JSON" <<'PY'
import json,sys
json.dump([], open(sys.argv[1],'w'))
PY
if [ -n "$EXTRA_LIST" ]; then
  IFS=':' read -r -a PLUGIN_PATHS <<< "$EXTRA_LIST"
  for src in "${PLUGIN_PATHS[@]}"; do
    [ -n "$src" ] || continue
    [ -f "$src/plugin.json" ] || { log "跳过无 plugin.json 的目录: $src"; continue; }
    info="$(python3 - "$src/plugin.json" <<'PY'
import json,sys
d=json.load(open(sys.argv[1]))
print(d.get("name",""), d.get("version",""))
PY
)"
    name="$(echo "$info" | awk '{print $1}')"
    ver="$(echo "$info" | awk '{print $2}')"
    [ -n "$name" ] || die "插件缺少 name: $src"
    case "$name" in *[!A-Za-z0-9._-]*) die "非法插件名: $name";; esac
    dst="$STAGE/rootfs/opt/roam-extras/plugins/$name"
    mkdir -p "$dst"
    source_sha="$(cd "$src" && find . -type f \
        -not -path './node_modules/*' -not -path './test/*' -not -path './tests/*' \
        -not -path './evidence/*' -not -path './.git/*' -not -path './.dev/*' \
        -print0 | sort -z | xargs -0 -r sha256sum | sha256sum | awk '{print $1}')"
    ( cd "$src" && tar -cf - \
        --exclude='./node_modules' --exclude='./test' --exclude='./tests' \
        --exclude='./evidence' --exclude='./.git' --exclude='./.dev' . ) \
      | tar -xf - -C "$dst"
    src_sha="$(cd "$dst" && find . -type f -print0 | sort -z | xargs -0 -r sha256sum | sha256sum | awk '{print $1}')"
    [ "$source_sha" = "$src_sha" ] || die "插件源与 staging 拷贝树哈希不一致: $name ($source_sha != $src_sha)"
    log "打包 Pi Roam 插件: $name $ver <- $src (treeSha256=$src_sha sourceTreeSha256=$source_sha)"
    python3 - "$EXTRA_JSON" "$name" "$ver" "$src_sha" "$source_sha" "$src" <<'PY'
import json,sys,os
p=sys.argv[1]; arr=json.load(open(p))
arr.append({"name":sys.argv[2],"version":sys.argv[3],"treeSha256":sys.argv[4],"sourceTreeSha256":sys.argv[5],"source":os.path.basename(os.path.normpath(sys.argv[6]))})
json.dump(arr, open(p,'w'), ensure_ascii=False, indent=2)
PY
  done
fi

# boot-perf: apply facet-cache hook to the FINAL overlay in staging and
# prebuild facets with host x64 Node under x86_64 PRoot. Must run after the
# native-home overlay is in opt/pi-roam and before the payload tar is made.
PREWARM_SCRIPT="${ROAM_PREWARM_SCRIPT:-$ROOT/../boot-perf/apply_prewarm.py}"
PREWARM_APPLIED=0
PREWARM_RESULT="$STAGE/work/prewarm-result.json"
if [ "${ROAM_SKIP_PREWARM:-0}" = "1" ]; then
  log "ROAM_SKIP_PREWARM=1: 跳过 boot-perf 预热（仅调试；0.2.1 正式验包要求 prewarm.applied=true）"
else
  [ -f "$PREWARM_SCRIPT" ] || die "找不到 boot-perf 预热脚本: $PREWARM_SCRIPT（设置 ROAM_PREWARM_SCRIPT）"
  [ -f "$STAGE/rootfs/opt/pi-roam/dist/main.js" ] || die "staging 缺少 opt/pi-roam/dist/main.js"
  RUNTIME_MAIN_SHA_BEFORE="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  log "运行 boot-perf apply_prewarm.py --staging-root $STAGE/rootfs（修改 staging main.js + 生成 opt/pi-roam-cache/facets）"
  PREWARM_LOG="$STAGE/work/prewarm.log"
  if ! python3 "$PREWARM_SCRIPT" --staging-root "$STAGE/rootfs" --proot "$PROOT_X86" --node "$NODE_BIN" --host-node-modules "$NM_TARGET" > "$PREWARM_LOG" 2>&1; then
    cat "$PREWARM_LOG" >&2 || true
    die "apply_prewarm.py 失败（staging: $STAGE/rootfs）"
  fi
  sed 's/^/[prewarm] /' "$PREWARM_LOG"
  tail -n 1 "$PREWARM_LOG" > "$PREWARM_RESULT"
  python3 - "$PREWARM_RESULT" <<'PYCHK' || die "apply_prewarm.py 输出摘要无效"
import json,sys
try:
    d=json.load(open(sys.argv[1]))
except Exception as e:
    print('invalid prewarm summary JSON:', e); sys.exit(1)
if d.get('cache_files',0) <= 0 or d.get('cache_bytes',0) <= 0:
    print('prewarm produced no cache:', d); sys.exit(1)
if d.get('suspicious_cache_files') or d.get('bad_inputs'):
    print('prewarm reported suspicious/bad cache inputs:', d); sys.exit(1)
if d.get('main_js') not in ('patched', 'already-patched'):
    print('unexpected main_js action:', d.get('main_js')); sys.exit(1)
print('prewarm summary ok: cache_files=%s cache_bytes=%s main_js=%s' % (d.get('cache_files'), d.get('cache_bytes'), d.get('main_js')))
PYCHK
  RUNTIME_MAIN_SHA_AFTER="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  [ "$RUNTIME_MAIN_SHA_BEFORE" = "$RUNTIME_MAIN_SHA_AFTER" ] || die "apply_prewarm.py 修改了 native-home runtime 源文件（应为 staging-only）"
  PREWARM_APPLIED=1
fi

# hot-apply: after prewarm, patch the
# staging main.js with the built-in plugin Apply fix (both markers:
# pi-roam-hot-apply-v1 and pi-roam-hot-apply-cli-v1). It never touches
# native-home/runtime and does not change the prebuilt facet cache.
HOT_APPLY_SCRIPT="${ROAM_HOT_APPLY_SCRIPT:-$ROOT/../hot-apply/apply_hot_apply.py}"
HOT_APPLY_APPLIED=0
HOT_APPLY_RESULT="$STAGE/work/hot-apply-result.json"
if [ "${ROAM_SKIP_HOT_APPLY:-0}" = "1" ]; then
  log "ROAM_SKIP_HOT_APPLY=1: 跳过内置插件热应用补丁（仅调试；0.2.1 正式验包要求 hotApply.applied=true）"
else
  [ -f "$HOT_APPLY_SCRIPT" ] || die "找不到 hot-apply 脚本: $HOT_APPLY_SCRIPT（设置 ROAM_HOT_APPLY_SCRIPT）"
  RUNTIME_MAIN_SHA_BEFORE="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  log "运行 hot-apply apply_hot_apply.py --staging-root $STAGE/rootfs --json（预热后；双补丁）"
  HOT_APPLY_ERR="$STAGE/work/hot-apply.err"
  if ! python3 "$HOT_APPLY_SCRIPT" --staging-root "$STAGE/rootfs" --node "$NODE_BIN" --json > "$HOT_APPLY_RESULT" 2> "$HOT_APPLY_ERR"; then
    cat "$HOT_APPLY_ERR" >&2 || true
    die "apply_hot_apply.py 失败（staging: $STAGE/rootfs）"
  fi
  if [ -s "$HOT_APPLY_ERR" ]; then cat "$HOT_APPLY_ERR" >&2; fi
  sed 's/^/[hot-apply] /' "$HOT_APPLY_RESULT"
  python3 - "$HOT_APPLY_RESULT" "$PREWARM_RESULT" "$PREWARM_APPLIED" <<'PYCHK' || die "hot-apply 输出摘要无效"
import json,sys
try:
    d=json.load(open(sys.argv[1])); p=json.load(open(sys.argv[2]))
except Exception as e:
    print('invalid hot-apply/prewarm summary JSON:', e); sys.exit(1)
if d.get('action') not in ('patched', 'already-patched'):
    print('unexpected hot-apply action:', d.get('action')); sys.exit(1)
if d.get('patch_marker') != '/* pi-roam-hot-apply-v1 */':
    print('unexpected hot-apply marker:', d.get('patch_marker')); sys.exit(1)
if d.get('cli_patch_marker') != '/* pi-roam-hot-apply-cli-v1 */':
    print('unexpected hot-apply CLI marker:', d.get('cli_patch_marker')); sys.exit(1)
if sys.argv[3] == '1':
    if d.get('prewarm_marker') is not True:
        print('hot-apply ran after prewarm but prewarm marker missing:', d); sys.exit(1)
    if int(d.get('prewarm_cache_files', -1)) != int(p.get('cache_files', -2)):
        print('hot-apply cache files mismatch:', d.get('prewarm_cache_files'), p.get('cache_files')); sys.exit(1)
print('hot-apply summary ok: action=%s prewarm_marker=%s cache_files=%s' % (
    d.get('action'), d.get('prewarm_marker'), d.get('prewarm_cache_files')))
PYCHK
  RUNTIME_MAIN_SHA_AFTER="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  [ "$RUNTIME_MAIN_SHA_BEFORE" = "$RUNTIME_MAIN_SHA_AFTER" ] || die "apply_hot_apply.py 修改了 native-home runtime 源文件（应为 staging-only）"
  HOT_APPLY_APPLIED=1
fi

# boot-022: prebuilt web base cache + optimized facet cache +
# loopback identity patch, applied to the staging main.js/cache AFTER prewarm
# and hot-apply, BEFORE the payload tar/manifest/ledger. Works on staging only.
APPLY_OPT_SCRIPT="${ROAM_APPLY_OPT_SCRIPT:-$ROOT/../boot-022/apply_opt.py}"
APPLY_OPT_APPLIED=0
APPLY_OPT_RESULT="$STAGE/work/apply-opt-result.json"
if [ "${ROAM_SKIP_APPLY_OPT:-0}" = "1" ]; then
  log "ROAM_SKIP_APPLY_OPT=1: 跳过 base cache/facet-opt 优化（仅调试；0.2.2+ 正式验包要求 applyOpt.applied=true）"
else
  [ -f "$APPLY_OPT_SCRIPT" ] || die "找不到 apply_opt 脚本: $APPLY_OPT_SCRIPT（设置 ROAM_APPLY_OPT_SCRIPT）"
  [ -d "$STAGE/rootfs/opt/pi-roam/node_modules/esbuild" ] || die "staging 缺少真实 node_modules/esbuild，apply_opt 无法在最终 ARM64 环境验证 base cache"
  RUNTIME_MAIN_SHA_BEFORE="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  log "运行 boot-022 apply_opt.py --staging-root $STAGE/rootfs --summary-out $APPLY_OPT_RESULT"
  APPLY_OPT_LOG="$STAGE/work/apply-opt.log"
  if ! python3 "$APPLY_OPT_SCRIPT" --staging-root "$STAGE/rootfs" --proot "$PROOT_X86" --node "$NODE_BIN" --host-node-modules "$NM_TARGET" --summary-out "$APPLY_OPT_RESULT" > "$APPLY_OPT_LOG" 2>&1; then
    cat "$APPLY_OPT_LOG" >&2 || true
    die "apply_opt.py 失败（staging: $STAGE/rootfs）"
  fi
  sed 's/^/[apply-opt] /' "$APPLY_OPT_LOG"
  python3 - "$APPLY_OPT_RESULT" "$STAGE/rootfs" <<'PYCHK' || die "apply_opt.py 输出摘要无效"
import hashlib,json,os,sys
res_path, staging = sys.argv[1:3]
try:
    d=json.load(open(res_path, encoding='utf-8'))
except Exception as e:
    print('invalid apply-opt summary JSON:', e); sys.exit(1)
def sha(p):
    h=hashlib.sha256()
    with open(p,'rb') as f:
        for b in iter(lambda: f.read(1<<20), b''): h.update(b)
    return h.hexdigest()
if d.get('applied') is not True: print('applyOpt.applied is not true'); sys.exit(1)
main=d.get('mainJs') or {}
mk=main.get('markers') or {}
for k in ('prewarm','baseCache','facetOpt','loopbackIdentity'):
    if mk.get(k) is not True: print('main.js marker missing:', k); sys.exit(1)
mp=os.path.join(staging,'opt/pi-roam/dist/main.js')
if not os.path.isfile(mp) or len(main.get('finalSha256',''))!=64 or sha(mp)!=main['finalSha256']:
    print('applyOpt main.js final sha mismatch'); sys.exit(1)
base=d.get('base') or {}
if base.get('validationHit') is not True: print('base cache validation probe did not hit:', base); sys.exit(1)
if base.get('validatedAgainst') != 'staging-node_modules':
    print('base cache was not validated against the actual ARM64 staging node_modules:', base.get('validatedAgainst')); sys.exit(1)
for k in ('outputs','outputBytes','inputs','dirs','packageJsons'):
    if not isinstance(base.get(k),int) or base.get(k)<=0:
        print('base cache metadata missing/zero:', k, base.get(k)); sys.exit(1)
if base.get('cacheDir') != 'opt/pi-roam-cache/base' or len(base.get('manifestSha256',''))!=64:
    print('base cache dir/manifestSha invalid'); sys.exit(1)
facet=d.get('facetOpt') or {}
fp=os.path.join(staging,'opt/pi-roam-cache/facet-cache-opt.mjs')
if facet.get('module')!='opt/pi-roam-cache/facet-cache-opt.mjs' or len(facet.get('sha256',''))!=64:
    print('facet-cache-opt metadata invalid'); sys.exit(1)
if not os.path.isfile(fp) or sha(fp)!=facet['sha256']:
    print('facet-cache-opt staged file/hash mismatch'); sys.exit(1)
files=d.get('files') or []
if not isinstance(files,list) or len(files)!=d.get('fileCount') or not files:
    print('applyOpt files list/count invalid'); sys.exit(1)
if sum(int(f.get('bytes',-1)) for f in files)!=d.get('totalBytes'):
    print('applyOpt totalBytes mismatch'); sys.exit(1)
if len(files)>6000 or d.get('totalBytes',0)>64*1024*1024:
    print('applyOpt cache exceeds safe caps: files=%d bytes=%d' % (len(files), d.get('totalBytes',0))); sys.exit(1)
paths={f['path'] for f in files}
for req in ('opt/pi-roam-cache/base/manifest.json','opt/pi-roam-cache/base/loader.mjs','opt/pi-roam-cache/facet-cache-opt.mjs'):
    if req not in paths: print('applyOpt files missing required path:', req); sys.exit(1)
print('apply-opt summary ok: baseHash=%s outputs=%s baseBytes=%s files=%s totalBytes=%s validatedAgainst=%s' % (
    base.get('baseHash'), base.get('outputs'), base.get('outputBytes'), len(files), d.get('totalBytes'), base.get('validatedAgainst')))
PYCHK
  RUNTIME_MAIN_SHA_AFTER="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  [ "$RUNTIME_MAIN_SHA_BEFORE" = "$RUNTIME_MAIN_SHA_AFTER" ] || die "apply_opt.py 修改了 native-home runtime 源文件（应为 staging-only）"
  APPLY_OPT_APPLIED=1
fi

# boot-023 (0.2.3): verified-metadata state + base output pack + 31 prebuilt worker
# facets, applied to the staging after boot-022, BEFORE ledger/manifest/tar.
APPLY_OPT23_SCRIPT="${ROAM_APPLY_OPT23_SCRIPT:-$ROOT/../boot-023/apply_opt23.py}"
APPLY_OPT23_APPLIED=0
APPLY_OPT23_RESULT="$STAGE/work/apply-opt23-result.json"
if [ "${ROAM_SKIP_APPLY_OPT23:-0}" = "1" ]; then
  log "ROAM_SKIP_APPLY_OPT23=1: 跳过 boot-023 fast23 优化（仅调试；0.2.3 正式验包要求 applyOpt23.applied=true）"
else
  [ -f "$APPLY_OPT23_SCRIPT" ] || die "找不到 apply_opt23 脚本: $APPLY_OPT23_SCRIPT（设置 ROAM_APPLY_OPT23_SCRIPT）"
  [ -d "$STAGE/rootfs/opt/pi-roam-cache/base" ] || die "staging 缺少 boot-022 base cache，apply_opt23 需要先运行 apply_opt"
  [ -f "$STAGE/rootfs/opt/pi-roam-cache/base/manifest.json" ] || die "staging 缺少 boot-022 base manifest"
  RUNTIME_MAIN_SHA_BEFORE="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  log "运行 boot-023 apply_opt23.py --staging-root $STAGE/rootfs --summary-out $APPLY_OPT23_RESULT"
  APPLY_OPT23_LOG="$STAGE/work/apply-opt23.log"
  if ! python3 "$APPLY_OPT23_SCRIPT" --staging-root "$STAGE/rootfs" --proot "$PROOT_X86" --node "$NODE_BIN" --host-node-modules "$NM_TARGET" --summary-out "$APPLY_OPT23_RESULT" > "$APPLY_OPT23_LOG" 2>&1; then
    cat "$APPLY_OPT23_LOG" >&2 || true
    die "apply_opt23.py 失败（staging: $STAGE/rootfs）"
  fi
  sed 's/^/[apply-opt23] /' "$APPLY_OPT23_LOG"
  python3 - "$APPLY_OPT23_RESULT" "$STAGE/rootfs" <<'PYCHK' || die "apply_opt23.py 输出摘要无效"
import hashlib,json,os,sys
res_path, staging = sys.argv[1:3]
try:
    d=json.load(open(res_path, encoding='utf-8'))
except Exception as e:
    print('invalid apply-opt23 summary JSON:', e); sys.exit(1)
def sha(p):
    h=hashlib.sha256()
    with open(p,'rb') as f:
        for b in iter(lambda: f.read(1<<20), b''): h.update(b)
    return h.hexdigest()
if d.get('schema') != 1 or d.get('applied') is not True:
    print('applyOpt23 schema/applied invalid'); sys.exit(1)
main=d.get('mainJs') or {}
mk=main.get('markers') or {}
for k in ('prewarm','baseCache','facetOpt','fast23'):
    if mk.get(k) is not True: print('main.js marker missing:', k); sys.exit(1)
mp=os.path.join(staging,'opt/pi-roam/dist/main.js')
if not os.path.isfile(mp) or len(main.get('finalSha256',''))!=64 or sha(mp)!=main['finalSha256']:
    print('applyOpt23 main.js final sha mismatch'); sys.exit(1)
s=open(mp, encoding='utf-8').read()
if s.count('/* pi-roam-fast23-v1 */') != 1:
    print('fast23 marker count invalid'); sys.exit(1)
for needle in ('fast23/base_loader23.mjs','facet-cache-23.mjs','PI_ROAM_PREWARM_WORKER23'):
    if needle not in s: print('fast23 main.js hook missing:', needle); sys.exit(1)
base=d.get('base') or {}
if base.get('manifest') != 'opt/pi-roam-cache/fast23/manifest.json' or base.get('pack') != 'opt/pi-roam-cache/fast23/base.pack':
    print('applyOpt23 base paths invalid'); sys.exit(1)
for k in ('outputs','inputs','dirs','packageJsons'):
    if not isinstance(base.get(k),int) or base.get(k)<=0: print('applyOpt23 base.%s missing/zero'%k); sys.exit(1)
if int(base.get('outputs')) <= 0: print('applyOpt23 base outputs missing/zero:', base.get('outputs')); sys.exit(1)
mpath=os.path.join(staging, base['manifest']); ppath=os.path.join(staging, base['pack'])
if not os.path.isfile(mpath) or sha(mpath)!=base.get('manifestSha256'):
    print('fast23 manifest missing/hash mismatch'); sys.exit(1)
if not os.path.isfile(ppath) or os.path.getsize(ppath)!=base.get('packBytes') or sha(ppath)!=base.get('packSha256'):
    print('fast23 base.pack missing/hash/bytes mismatch'); sys.exit(1)
try:
    fm=json.load(open(mpath, encoding='utf-8'))
except Exception as e:
    print('unreadable fast23 manifest:', e); sys.exit(1)
if fm.get('schema')!=1 or not isinstance(fm.get('outputs'),list) or len(fm['outputs'])!=base.get('outputs'):
    print('fast23 manifest schema/outputs mismatch'); sys.exit(1)
pk=fm.get('pack') or {}
if pk.get('path')!='/opt/pi-roam-cache/fast23/base.pack' or pk.get('bytes')!=base.get('packBytes') or pk.get('sha256')!=base.get('packSha256'):
    print('fast23 manifest pack metadata mismatch'); sys.exit(1)
if len(fm.get('inputs',[]))!=base.get('inputs') or len(fm.get('dirs',[]))!=base.get('dirs') or len(fm.get('packageJsons',[]))!=base.get('packageJsons'):
    print('fast23 manifest inputs/dirs/packageJsons count mismatch'); sys.exit(1)
worker=d.get('worker') or {}
if worker.get('skipped') is not False: print('fast23 worker prewarm skipped (must run for formal build)'); sys.exit(1)
ew=worker.get('expectedWorkers'); added=worker.get('added') or []
if not isinstance(ew,int) or ew<=0 or len(added)!=ew: print('fast23 worker added/expected mismatch'); sys.exit(1)
counts=worker.get('counts') or {}
if counts.get('worker')!=ew or worker.get('changed'):
    print('fast23 worker counts/changed invalid'); sys.exit(1)
files=d.get('files') or []
if not isinstance(files,list) or len(files)!=d.get('fileCount') or not files:
    print('applyOpt23 files list/count invalid'); sys.exit(1)
if sum(int(f.get('bytes',-1)) for f in files)!=d.get('totalBytes'):
    print('applyOpt23 totalBytes mismatch'); sys.exit(1)
if len(files)>6000 or d.get('totalBytes',0)>64*1024*1024:
    print('applyOpt23 exceeds caps: files=%d bytes=%d'%(len(files),d.get('totalBytes',0))); sys.exit(1)
paths=set()
facet_set={'opt/pi-roam-cache/facets/'+str(r) for r in added}
plan_mods={'opt/pi-roam-cache/fast23/state.mjs','opt/pi-roam-cache/fast23/base_loader23.mjs','opt/pi-roam-cache/fast23/manifest.json','opt/pi-roam-cache/fast23/base.pack','opt/pi-roam-cache/facet-cache-23.mjs'}
pf=d.get('planFiles')
if pf is not None:
    if not isinstance(pf,list) or len(pf)!=5 or {x.get('path') for x in pf} != plan_mods:
        print('applyOpt23 planFiles must be the 5 fast23 module/pack files'); sys.exit(1)
for f in files:
    p=str(f.get('path','')); h=str(f.get('sha256','')); b=f.get('bytes')
    if not p or p.startswith('/') or '..' in p.split('/') or len(h)!=64 or not isinstance(b,int) or b<0:
        print('bad applyOpt23 file entry:', p); sys.exit(1)
    if p in paths: print('duplicate applyOpt23 path:', p); sys.exit(1)
    paths.add(p)
    if not (p=='opt/pi-roam/dist/main.js' or p in ('opt/pi-roam-cache/fast23/state.mjs','opt/pi-roam-cache/fast23/base_loader23.mjs','opt/pi-roam-cache/fast23/manifest.json','opt/pi-roam-cache/fast23/base.pack','opt/pi-roam-cache/facet-cache-23.mjs') or p in facet_set or (p.startswith('opt/pi-roam-cache/webview-11/') and len(p.rsplit('/',1)[-1])==64 and all(c in '0123456789abcdef' for c in p.rsplit('/',1)[-1]))):
        print('applyOpt23 file outside allowed paths:', p); sys.exit(1)
    full=os.path.join(staging,p)
    if not os.path.isfile(full) or os.path.getsize(full)!=b or sha(full)!=h:
        print('applyOpt23 summary file mismatch in staging:', p); sys.exit(1)
for req in ('opt/pi-roam/dist/main.js','opt/pi-roam-cache/fast23/state.mjs','opt/pi-roam-cache/fast23/base_loader23.mjs','opt/pi-roam-cache/fast23/manifest.json','opt/pi-roam-cache/fast23/base.pack','opt/pi-roam-cache/facet-cache-23.mjs'):
    if req not in paths: print('applyOpt23 missing required path:', req); sys.exit(1)
for r in added:
    if 'opt/pi-roam-cache/facets/'+str(r) not in paths: print('applyOpt23 missing worker facet file:', r); sys.exit(1)
print('apply-opt23 summary ok: baseOutputs=%s packBytes=%s workerAdded=%s files=%s totalBytes=%s' % (
    base.get('outputs'), base.get('packBytes'), len(added), len(files), d.get('totalBytes')))
PYCHK
  RUNTIME_MAIN_SHA_AFTER="$(sha256sum "$PI_SRC/dist/main.js" | awk '{print $1}')"
  [ "$RUNTIME_MAIN_SHA_BEFORE" = "$RUNTIME_MAIN_SHA_AFTER" ] || die "apply_opt23.py 修改了 native-home runtime 源文件（应为 staging-only）"
  APPLY_OPT23_APPLIED=1
fi

# Restored base files: previous overlay override paths that the current overlay
# no longer overrides must be put back to the new payload's BASE original for both
# fresh installs (already base) and upgrades (old overlay copy must be replaced).
RESTORE_PATHS_FILE="${ROAM_RESTORE_PATHS_FILE:-$ROOT/tools/restore-base-paths.txt}"
RESTORED_BASE_JSON="$STAGE/work/restored-base-files.json"
PREV_MANIFEST="${ROAM_PREV_PAYLOAD_MANIFEST:-}"
python3 - "$STAGE/rootfs" "$NATIVE_HOME_MANIFEST" "$RESTORE_PATHS_FILE" "$RESTORED_BASE_JSON" "$ROOT" "$PAYLOAD_VERSION" "$PREV_MANIFEST" <<'PYRESTORE'
import glob, hashlib, json, os, sys
staging, native_manifest, restore_list, out, root, payload_version, prev_given = sys.argv[1:8]
def sha(p):
    h=hashlib.sha256()
    with open(p,'rb') as f:
        for b in iter(lambda: f.read(1<<20), b''): h.update(b)
    return h.hexdigest()
def valid_rel(p):
    return bool(p) and not p.startswith('/') and '..' not in p.split('/') and p.startswith('opt/pi-roam/')
native=json.load(open(native_manifest, encoding='utf-8'))
current_overlay={'opt/pi-roam/'+str(f['path']).lstrip('./') for f in native.get('files',[])}
candidates={}
# 1) explicit restore list (must exist as a regular file in current payload base)
if restore_list and os.path.isfile(restore_list):
    for line in open(restore_list, encoding='utf-8'):
        s=line.strip()
        if not s or s.startswith('#'): continue
        if not valid_rel(s):
            raise SystemExit('restore-base-paths invalid path: '+s)
        if s in current_overlay:
            raise SystemExit('restore-base-paths path is still in current overlay: '+s)
        fp=os.path.join(staging, s)
        if not os.path.isfile(fp) or os.path.islink(fp):
            raise SystemExit('restored base file missing from current payload staging: '+s)
        candidates[s]='explicit'
# 2) optional auto diff against previous payload manifest (reports all differences)
prev_candidates=[]
if prev_given:
    if not os.path.isfile(prev_given): raise SystemExit('ROAM_PREV_PAYLOAD_MANIFEST missing: '+prev_given)
    prevs=[prev_given]
else:
    found=[]
    for mp in glob.glob(os.path.join(root,'dist','payload-*','payload-manifest.json')):
        try:
            pm=json.load(open(mp, encoding='utf-8'))
            if str(pm.get('payloadVersion','')) and pm.get('payloadVersion') != payload_version:
                found.append((os.path.getmtime(mp), mp))
        except Exception:
            pass
    prevs=[x[1] for x in sorted(found, reverse=True)]
for mp in prevs[:1]:
    pm=json.load(open(mp, encoding='utf-8'))
    prev_overlay={'opt/pi-roam/'+str(f.get('path','')).lstrip('./') for f in (pm.get('overlaySource') or {}).get('files',[])}
    for p in sorted(prev_overlay - current_overlay):
        if not valid_rel(p): continue
        prev_candidates.append(p)
        fp=os.path.join(staging, p)
        if os.path.isfile(fp) and not os.path.islink(fp):
            candidates.setdefault(p,'prev-overlay:'+os.path.basename(os.path.dirname(os.path.dirname(mp))))
        else:
            print('[restore] previous overlay file absent from new payload base (will stale-delete): '+p)
for p in sorted(candidates):
    fp=os.path.join(staging, p)
    print('[restore] restore base original: %s bytes=%d source=%s' % (p, os.path.getsize(fp), candidates[p]))
files=[]
for p in sorted(candidates):
    fp=os.path.join(staging, p)
    files.append({'path':p,'bytes':os.path.getsize(fp),'sha256':sha(fp)})
json.dump(files, open(out,'w',encoding='utf-8'), ensure_ascii=False, indent=1)
print('[restore] restoredBaseFiles=%d prevOverlayDiff=%d' % (len(files), len(prev_candidates)))
PYRESTORE

LEDGER="$STAGE/work/payload-ledger.json"
python3 "$ROOT/tools/payload_ledger.py" record \
  --native-manifest "$NATIVE_HOME_MANIFEST" \
  --runtime-src "$PI_SRC" \
  --staging-root "$STAGE/rootfs" \
  --prewarm-script "$PREWARM_SCRIPT" \
  --prewarm-result "$PREWARM_RESULT" \
  --prewarm-applied "$PREWARM_APPLIED" \
  --hot-apply-script "$HOT_APPLY_SCRIPT" \
  --hot-apply-result "$HOT_APPLY_RESULT" \
  --hot-apply-applied "$HOT_APPLY_APPLIED" \
  --apply-opt-script "$APPLY_OPT_SCRIPT" \
  --apply-opt-result "$APPLY_OPT_RESULT" \
  --apply-opt-applied "$APPLY_OPT_APPLIED" \
  --apply-opt23-script "$APPLY_OPT23_SCRIPT" \
  --apply-opt23-result "$APPLY_OPT23_RESULT" \
  --apply-opt23-applied "$APPLY_OPT23_APPLIED" \
  --restored-base-files "$RESTORED_BASE_JSON" \
  --extra-plugins-json "$EXTRA_JSON" \
  --out "$LEDGER" | sed 's/^/[payload] /'

python3 - "$STAGE/rootfs/opt/roam-payload.json" "$EXTRA_JSON" "$PAYLOAD_VERSION" "$PIROAM_VERSION" "$OVERLAY_TREE_SHA" "$LAUNCHER_SHA" "$PIROAM_TARBALL_SHA" "$LEDGER" <<'PY'
import json,sys,datetime
ledger=json.load(open(sys.argv[8]))
extra=ledger.get('extraPlugins') or json.load(open(sys.argv[2]))
pw=ledger.get('prewarm',{})
hot=ledger.get('hotApply',{})
ao=ledger.get('applyOpt',{})
meta={
  "schema":1,
  "payloadVersion":sys.argv[3],
  "distro":"ubuntu-24.04.3",
  "node":"v26.15.1",
  "piRoam":sys.argv[4],
  "proot":"operit2-v2.0.0-rc.3/termux-proot-5.1.107.78-bionic",
  "nativeHomeOverlayTreeSha256":sys.argv[5],
  "nativeHomeLauncherSnapshotSha256":sys.argv[6],
  "piRoamTarballSha256":sys.argv[7],
  "extraPlugins":extra,
  "prewarm": {
    "applied": bool(pw.get("applied")),
    "scriptSha256": pw.get("scriptSha256",""),
    "patchMarker": pw.get("patchMarker",""),
    "mainJsSourceSha256": pw.get("mainJsSourceSha256",""),
    "mainJsFinalSha256": pw.get("mainJsFinalSha256",""),
    "cacheDir": pw.get("cacheDir",""),
    "cacheFileCount": pw.get("cacheFileCount",0),
    "cacheBytes": pw.get("cacheBytes",0),
    "cacheTreeSha256": pw.get("cacheTreeSha256",""),
  },
  "hotApply": {
    "applied": bool(hot.get("applied")),
    "scriptSha256": hot.get("scriptSha256",""),
    "patchMarker": hot.get("patchMarker",""),
    "cliPatchMarker": hot.get("cliPatchMarker",""),
    "action": hot.get("action",""),
    "prewarmCompatible": bool(hot.get("prewarmCompatible")),
  },
  "applyOpt": {
    "applied": bool(ao.get("applied")),
    "scriptSha256": ao.get("scriptSha256",""),
    "mainJsFinalSha256": ao.get("mainJsFinalSha256",""),
    "baseHash": (ao.get("base") or {}).get("baseHash",""),
    "baseManifestSha256": (ao.get("base") or {}).get("manifestSha256",""),
    "facetOptSha256": (ao.get("facetOpt") or {}).get("sha256",""),
    "validatedAgainst": (ao.get("base") or {}).get("validatedAgainst",""),
  },
  "applyOpt23": {
    "applied": bool((ledger.get("applyOpt23") or {}).get("applied")),
    "scriptSha256": (ledger.get("applyOpt23") or {}).get("scriptSha256",""),
    "mainJsFinalSha256": (ledger.get("applyOpt23") or {}).get("mainJsFinalSha256",""),
    "packSha256": ((ledger.get("applyOpt23") or {}).get("base") or {}).get("packSha256",""),
    "workerAdded": len(((ledger.get("applyOpt23") or {}).get("worker") or {}).get("added") or []),
  },
  "builtAt":datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
}
json.dump(meta, open(sys.argv[1],'w'), ensure_ascii=False, indent=2)
PY

# Build the Pi component update plan (single tar prefix; dynamically derived, never hardcoded).
PI_UPDATE_PLAN="$STAGE/work/pi-update-plan.json"
python3 - "$LEDGER" "$STAGE/rootfs/opt/roam-payload.json" "$PI_UPDATE_PLAN" <<'PY'
import json,sys,hashlib
ledger=json.load(open(sys.argv[1])); meta=sys.argv[2]; out=sys.argv[3]
files=[]
for f in ledger['finalOverlayFiles']:
    files.append({"path":f["path"],"bytes":int(f["bytes"]),"sha256":f["sha256"]})
for f in ledger.get('prewarm',{}).get('cacheEntries',[]):
    files.append({"path":f["path"],"bytes":int(f["bytes"]),"sha256":f["sha256"]})
for f in ledger.get('applyOpt',{}).get('files',[]):
    files.append({"path":f["path"],"bytes":int(f["bytes"]),"sha256":f["sha256"]})
for f in ledger.get('applyOpt23',{}).get('files',[]):
    if f["path"] == "opt/pi-roam/dist/main.js":
        continue  # already in finalOverlayFiles with the same final hash (verified by ledger)
    files.append({"path":f["path"],"bytes":int(f["bytes"]),"sha256":f["sha256"]})
for f in ledger.get('restoredBaseFiles',[]):
    files.append({"path":f["path"],"bytes":int(f["bytes"]),"sha256":f["sha256"]})
for p in ledger.get('extraPlugins',[]):
    for f in p.get('files',[]):
        files.append({"path":"opt/roam-extras/plugins/"+p["name"]+"/"+f["path"],
                      "bytes":int(f["bytes"]),"sha256":f["sha256"]})
b=open(meta,'rb').read()
files.append({"path":"opt/roam-payload.json","bytes":len(b),"sha256":hashlib.sha256(b).hexdigest()})
by={}
for f in files:
    p=f["path"]
    if p in by:
        if by[p]["bytes"]!=f["bytes"] or by[p]["sha256"]!=f["sha256"]:
            raise SystemExit("duplicate piUpdate path with different content: "+p)
        continue
    by[p]=f
files=sorted(by.values(), key=lambda x:x["path"])
plan={"schema":1,"uncompressedBytes":sum(f["bytes"] for f in files),
      "fileCount":len(files),"files":files,"removedPaths":[]}
MAX_PI_UPDATE_FILES=20000
MAX_PI_UPDATE_BYTES=96*1024*1024
if plan["fileCount"]>MAX_PI_UPDATE_FILES:
    raise SystemExit("piUpdate plan exceeds file cap: %d > %d" % (plan["fileCount"], MAX_PI_UPDATE_FILES))
if plan["uncompressedBytes"]>MAX_PI_UPDATE_BYTES:
    raise SystemExit("piUpdate plan exceeds raw byte cap: %d > %d" % (plan["uncompressedBytes"], MAX_PI_UPDATE_BYTES))
json.dump(plan, open(out,'w'), ensure_ascii=False, indent=2)
print("piUpdate plan: files=%d rawBytes=%d caps=(%d files, %d bytes)" % (
    plan["fileCount"], plan["uncompressedBytes"], MAX_PI_UPDATE_FILES, MAX_PI_UPDATE_BYTES))
PY

# Make sure target runtime dirs exist and are writable by the app user inside PRoot.
mkdir -p "$STAGE/rootfs/tmp" "$STAGE/rootfs/root" "$STAGE/rootfs/opt/node/bin"
chmod 1777 "$STAGE/rootfs/tmp" 2>/dev/null || true
cat > "$STAGE/rootfs/etc/resolv.conf" <<'EOF'
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF

log "生成 tar.gz（约 600 MB 解压体积；Pi 更新文件排最前供选择式升级提前停止）"
ARCHIVE="$TMP_OUT/roam-linux-arm64.tar.gz"
TAR_LIST="$STAGE/work/tar-order.nul"
python3 - "$STAGE/rootfs" "$PI_UPDATE_PLAN" "$TAR_LIST" <<'PY'
import os,sys,json
root, plan_path, out = sys.argv[1:4]
plan=json.load(open(plan_path))
selected=set(f["path"] for f in plan["files"])
entries=[]
for dp, dns, fns in os.walk(root, topdown=True, followlinks=False):
    rel_dir=os.path.relpath(dp, root)
    rel_dir="" if rel_dir=="." else rel_dir.replace(os.sep,"/")
    if rel_dir: entries.append(rel_dir)
    keep=[]
    for d in dns:
        p=os.path.join(dp,d)
        rel=d if not rel_dir else rel_dir+"/"+d
        if os.path.islink(p): entries.append(rel)
        else: keep.append(d)
    dns[:]=keep
    for fn in fns:
        entries.append(fn if not rel_dir else rel_dir+"/"+fn)
entry_set=set(entries)
missing=sorted(p for p in selected if p not in entry_set)
if missing: raise SystemExit("piUpdate paths missing in rootfs for tar prefix: "+repr(missing[:8]))
ordered_selected=sorted(selected)
rest=sorted(e for e in entries if e not in selected)
with open(out,"wb") as f:
    for p in ordered_selected+rest:
        f.write(("./"+p+"\0").encode("utf-8"))
print("tar order: piPrefix=%d rest=%d total=%d" % (len(ordered_selected), len(rest), len(ordered_selected)+len(rest)))
PY
# Deterministic stream: fixed mtime/owner, no gzip timestamp/name; --no-recursion keeps
# the explicit order (selected Pi files first, then every other entry sorted).
tar -C "$STAGE/rootfs" --null --verbatim-files-from --no-recursion --files-from="$TAR_LIST" \
    --mtime='@1767225600' --owner=0 --group=0 --numeric-owner -cf - | gzip -n -9 > "$ARCHIVE"

log "计算清单"
ARCHIVE_SHA="$(sha256sum "$ARCHIVE" | awk '{print $1}')"
ARCHIVE_BYTES="$(stat -c %s "$ARCHIVE")"
UNCOMPRESSED="$(python3 - "$ARCHIVE" <<'PY'
import sys,struct
with open(sys.argv[1],'rb') as f:
    f.seek(-4,2)
    print(struct.unpack('<I', f.read(4))[0])
PY
)"
FILE_COUNT="$(tar -tzf "$ARCHIVE" | wc -l | tr -d ' ')"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
python3 - "$TMP_OUT/payload-manifest.json" "$ARCHIVE_SHA" "$ARCHIVE_BYTES" "$UNCOMPRESSED" "$FILE_COUNT" "$EXTRA_JSON" "$BUILT_AT" "$PAYLOAD_VERSION" "$PIROAM_VERSION" "$OVERLAY_TREE_SHA" "$LAUNCHER_SHA" "$PIROAM_TARBALL_SHA" "$LEDGER" "$PI_UPDATE_PLAN" <<'PY'
import json,os,sys
ledger=json.load(open(sys.argv[13]))
extra=ledger.get("extraPlugins") or json.load(open(sys.argv[6]))
pi_update=json.load(open(sys.argv[14]))
m={
  "schema":1,
  "payloadVersion":sys.argv[8],
  "archive":"roam-linux-arm64.tar.gz",
  "archiveSha256":sys.argv[2],
  "archiveBytes":int(sys.argv[3]),
  "uncompressedTarBytes":int(sys.argv[4]),
  "fileCount":int(sys.argv[5]),
  "proot":"operit2-v2.0.0-rc.3/termux-proot-5.1.107.78-bionic",
  "distro":"ubuntu-24.04.3",
  "node":"v26.15.1",
  "piRoam":sys.argv[9],
  "nativeHomeOverlayTreeSha256":sys.argv[10],
  "nativeHomeLauncherSnapshotSha256":sys.argv[11],
  "piRoamTarballSha256":sys.argv[12],
  "overlaySource":ledger["overlaySource"],
  "finalOverlayFiles":ledger["finalOverlayFiles"],
  "prewarm":ledger["prewarm"],
  "hotApply":ledger["hotApply"],
  "applyOpt":ledger.get("applyOpt",{}),
  "applyOpt23":ledger.get("applyOpt23",{}),
  "restoredBaseFiles":ledger.get("restoredBaseFiles",[]),
  "extraPlugins":extra,
  "piUpdate":pi_update,
  "builtAt":sys.argv[7],
}
json.dump(m, open(sys.argv[1],'w'), ensure_ascii=False, indent=2)
manifest_bytes=os.path.getsize(sys.argv[1])
if manifest_bytes>2*1024*1024:
    raise SystemExit("payload manifest exceeds 2 MiB Android read cap: %d" % manifest_bytes)
print("payload manifest bytes=%d (cap 2097152)" % manifest_bytes)
summary={k:m[k] for k in ("schema","payloadVersion","archive","archiveSha256","archiveBytes","uncompressedTarBytes","fileCount","proot","distro","node","piRoam","nativeHomeOverlayTreeSha256","nativeHomeLauncherSnapshotSha256","piRoamTarballSha256","builtAt")}
summary["extraPlugins"]=[{k:v for k,v in p.items() if k!="files"} | {"files":len(p.get("files",[]))} for p in m["extraPlugins"]]
summary["hotApply"]=m["hotApply"]
summary["applyOpt"]={k:v for k,v in m.get("applyOpt",{}).items() if k not in ("files","patchMarkers")}
summary["applyOpt23"]={k:v for k,v in m.get("applyOpt23",{}).items() if k not in ("files","patchMarkers")}
summary["restoredBaseFiles"]={"files":len(m.get("restoredBaseFiles",[])),"bytes":sum(int(f.get("bytes",0)) for f in m.get("restoredBaseFiles",[]))}
summary["piUpdate"]={"schema":pi_update["schema"],"uncompressedBytes":pi_update["uncompressedBytes"],"fileCount":pi_update["fileCount"],"removedPaths":len(pi_update.get("removedPaths",[]))}
summary["overlaySourceFiles"]=len(m["overlaySource"]["files"])
summary["finalOverlayFiles"]=len(m["finalOverlayFiles"])
summary["prewarm"]={k:v for k,v in m["prewarm"].items() if k!="cacheEntries"}
summary["prewarm"]["cacheEntries"]=len(m["prewarm"]["cacheEntries"])
print(json.dumps(summary, ensure_ascii=False, indent=2))
PY
# Verify the manifest against the final tar before publishing the output.
python3 "$ROOT/tools/payload_ledger.py" verify --archive "$ARCHIVE" --manifest "$TMP_OUT/payload-manifest.json" --archive-sha "$ARCHIVE_SHA" | sed 's/^/[payload] /'

mv "$ARCHIVE" "$OUT/roam-linux-arm64.tar.gz"
mv "$TMP_OUT/payload-manifest.json" "$OUT/payload-manifest.json"
rm -rf "$STAGE" "$TMP_OUT"
log "完成: $OUT/roam-linux-arm64.tar.gz ($((ARCHIVE_BYTES/1024/1024)) MiB compressed, $((UNCOMPRESSED/1024/1024)) MiB tar, $FILE_COUNT entries)"
