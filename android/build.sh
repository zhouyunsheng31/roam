#!/usr/bin/env bash
# Roam Pocket (app.roam.pocket) — one-command APK build without Gradle.
#
# Requires: bash, curl, unzip, zip, java (17+), javac, jar, keytool, openssl, python3, tar, gzip
# First run downloads a minimal Android build-tools r35 + android-34 jar (~35 MB)
# into .cache/tools and pinned payload artifacts into .cache/dl.
#
# Output: dist/Roam-<version>.apk, dist/verification-<version>.txt,
#         dist/build-info-<version>.txt, dist/SHA256SUMS-<version>, dist/payload/*
# Optional env:
#   ROAM_VERSION_NAME / ROAM_VERSION_CODE
#   ROAM_SKIP_PAYLOAD=1        reuse existing payload (set ROAM_PAYLOAD_DIR to reuse an older verified payload)
#   ROAM_PAYLOAD_DIR=...       payload directory to build/reuse (default: dist/payload-${VERSION_NAME})
#   ROAM_EXTRA_PLUGINS=...     colon-separated plugin folders passed to build_payload.sh
#   ROAM_SIGNING_DIR=...       default: <project>/.signing (local test key only)
#   ROAM_TOOLS=...             build-tools/platform cache dir (default: <project>/.cache/tools)
#   ROAM_DL=...                download cache dir (default: <project>/.cache/dl), read-only when external
#   ROAM_PROOT_BIN=...         default: vendor/proot-operit2-v2.0.0-rc.3-arm64
#   ROAM_PROOT_LOADER=...      default: vendor/proot-loader-operit2-v2.0.0-rc.3-arm64
#   ROAM_KEEP_BUILD=1          keep .cache/apk-build for debugging
#   ROAM_INSTANT_UI_DIR=...    instant-start/ui dist dir (default ../instant-start/ui/dist)
#   ROAM_BUILD_CHANNEL=...     public (default) or internal; written to assets/build-meta.json
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VERSION_NAME="${ROAM_VERSION_NAME:-0.2.4}"
VERSION_CODE="${ROAM_VERSION_CODE:-7}"
BUILD_CHANNEL="${ROAM_BUILD_CHANNEL:-public}"
PACKAGE="app.roam.pocket"
KEY_ALIAS="roam-pocket-test"
SIGNING_DIR="${ROAM_SIGNING_DIR:-$ROOT/.signing}"
TOOLS="${ROAM_TOOLS:-$ROOT/.cache/tools}"
BUILD_TOOLS="$TOOLS/build-tools"
PLATFORM_JAR="$TOOLS/platform/android.jar"
BUILD_TOOLS_ZIP_URL="https://dl.google.com/android/repository/build-tools_r35_linux.zip"
PLATFORM_ZIP_URL="https://dl.google.com/android/repository/platform-34-ext7_r03.zip"
DL="${ROAM_DL:-$ROOT/.cache/dl}"
EXTERNAL_DL=0
if [ -n "${ROAM_DL:-}" ] && [ "$DL" != "$ROOT/.cache/dl" ]; then EXTERNAL_DL=1; fi
WEBKIT_AAR="$DL/androidx/webkit-1.12.1.aar"
WEBKIT_URL="https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.12.1/webkit-1.12.1.aar"
ANNOTATION_JAR="$DL/androidx/annotation-jvm-1.8.1.jar"
ANNOTATION_URL="https://dl.google.com/dl/android/maven2/androidx/annotation/annotation-jvm/1.8.1/annotation-jvm-1.8.1.jar"
DIST="${ROAM_DIST_DIR:-$ROOT/dist}"
mkdir -p "$DIST"
DIST="$(cd "$DIST" && pwd)"
PAYLOAD_DIR="${ROAM_PAYLOAD_DIR:-$DIST/payload-${VERSION_NAME}}"
mkdir -p "$PAYLOAD_DIR"
PAYLOAD_DIR="$(cd "$PAYLOAD_DIR" && pwd)"
PROOT_BIN="${ROAM_PROOT_BIN:-$ROOT/vendor/proot-operit2-v2.0.0-rc.3-arm64}"
PROOT_LOADER_BIN="${ROAM_PROOT_LOADER:-$ROOT/vendor/proot-loader-operit2-v2.0.0-rc.3-arm64}"
HAS_LOADER=0

log() { printf '[roam-pocket] %s\n' "$*"; }
die() { printf '[roam-pocket] ERROR: %s\n' "$*" >&2; exit 1; }

BUILD_ROOT=""
cleanup() {
  if [ -n "$BUILD_ROOT" ] && [ -d "$BUILD_ROOT" ] && [ "${ROAM_KEEP_BUILD:-0}" != "1" ]; then
    rm -rf "$BUILD_ROOT"
  fi
}
trap cleanup EXIT

for bin in curl unzip zip java javac jar keytool openssl python3 sha256sum; do
  command -v "$bin" >/dev/null 2>&1 || die "缺少命令: $bin"
done
[ -f "$ROOT/AndroidManifest.xml" ] || die "找不到 AndroidManifest.xml"

# ---- minimal Android build tools (cached under .cache/tools) ----
tools_ready() {
  [ -x "$BUILD_TOOLS/aapt2" ] && [ -x "$BUILD_TOOLS/zipalign" ] \
    && [ -x "$BUILD_TOOLS/d8" ] && [ -x "$BUILD_TOOLS/apksigner" ] \
    && [ -f "$BUILD_TOOLS/lib/d8.jar" ] && [ -f "$BUILD_TOOLS/lib/apksigner.jar" ] \
    && [ -f "$BUILD_TOOLS/lib64/libc++.so" ] && [ -f "$PLATFORM_JAR" ]
}

provision_tools() {
  log "下载最小 Android 构建工具 build-tools r35 + android-34 android.jar"
  mkdir -p "$BUILD_TOOLS/lib" "$BUILD_TOOLS/lib64" "$TOOLS/platform" "$ROOT/.cache/tmp"
  local tmp_zip="$ROOT/.cache/tmp/tools-dl"
  rm -rf "$tmp_zip"; mkdir -p "$tmp_zip"
  curl -fsSL --retry 3 --connect-timeout 15 --max-time 300 \
    -o "$tmp_zip/build-tools.zip" "$BUILD_TOOLS_ZIP_URL"
  unzip -q "$tmp_zip/build-tools.zip" \
    'android-15/aapt2' 'android-15/zipalign' 'android-15/d8' 'android-15/apksigner' \
    'android-15/lib/d8.jar' 'android-15/lib/apksigner.jar' \
    'android-15/lib64/libc++.so' 'android-15/lib64/libc++.so.1' \
    -d "$tmp_zip/bt"
  mv "$tmp_zip/bt/android-15/aapt2" "$tmp_zip/bt/android-15/zipalign" \
     "$tmp_zip/bt/android-15/d8" "$tmp_zip/bt/android-15/apksigner" "$BUILD_TOOLS/"
  mv "$tmp_zip/bt/android-15/lib/d8.jar" "$tmp_zip/bt/android-15/lib/apksigner.jar" "$BUILD_TOOLS/lib/"
  mv "$tmp_zip/bt/android-15/lib64/libc++.so" "$tmp_zip/bt/android-15/lib64/libc++.so.1" "$BUILD_TOOLS/lib64/"
  chmod +x "$BUILD_TOOLS/aapt2" "$BUILD_TOOLS/zipalign" "$BUILD_TOOLS/d8" "$BUILD_TOOLS/apksigner"
  rm -rf "$tmp_zip/bt" "$tmp_zip/build-tools.zip"

  curl -fsSL --retry 3 --connect-timeout 15 --max-time 300 \
    -o "$tmp_zip/platform.zip" "$PLATFORM_ZIP_URL"
  unzip -q "$tmp_zip/platform.zip" 'android-34/android.jar' -d "$tmp_zip/pf"
  mv "$tmp_zip/pf/android-34/android.jar" "$PLATFORM_JAR"
  rm -rf "$tmp_zip"
  log "构建工具就绪: $TOOLS"
}

if ! tools_ready; then
  [ -z "${ROAM_TOOLS:-}" ] || die "外部 ROAM_TOOLS 缓存不完整: $TOOLS（请准备完整缓存，或取消 ROAM_TOOLS 以下载到项目 .cache）"
  provision_tools
fi

if [ "$EXTERNAL_DL" = "1" ]; then
  [ -d "$DL" ] || die "外部 ROAM_DL 不存在: $DL"
else
  mkdir -p "$DL"
fi
fetch_file() {
  local url="$1" dest="$2"
  if [ ! -f "$dest" ]; then
    [ "$EXTERNAL_DL" = "0" ] || die "外部 ROAM_DL 缺少缓存文件: $dest（公共构建不写入外部缓存）"
    mkdir -p "$(dirname "$dest")"
    curl -fsSL --retry 3 --connect-timeout 15 --max-time 120 -o "$dest.part" "$url"
    mv "$dest.part" "$dest"
  fi
}
fetch_file "$WEBKIT_URL" "$WEBKIT_AAR"
fetch_file "$ANNOTATION_URL" "$ANNOTATION_JAR"
if [ ! -f "$DL/androidx/webkit-classes.jar" ]; then
  [ "$EXTERNAL_DL" = "0" ] || die "外部 ROAM_DL 缺少缓存文件: $DL/androidx/webkit-classes.jar"
  mkdir -p "$DL/androidx/webkit-unpacked"
  unzip -q -o "$WEBKIT_AAR" classes.jar -d "$DL/androidx/webkit-unpacked"
  mv "$DL/androidx/webkit-unpacked/classes.jar" "$DL/androidx/webkit-classes.jar"
fi

# ---- payload (Ubuntu rootfs + Node + Pi Roam + optional in-repo plugins) ----
log "构建/复用 Linux arm64 payload"
ROAM_SKIP_PAYLOAD="${ROAM_SKIP_PAYLOAD:-0}" ROAM_PAYLOAD_DIR="$PAYLOAD_DIR" ROAM_VERSION="$VERSION_NAME" \
  ROAM_DL="$DL" \
  "$ROOT/tools/build_payload.sh"
[ -f "$PAYLOAD_DIR/roam-linux-arm64.tar.gz" ] || die "payload archive missing: $PAYLOAD_DIR"
[ -f "$PAYLOAD_DIR/payload-manifest.json" ] || die "payload manifest missing: $PAYLOAD_DIR"

# ---- APK build ----
BUILD_ROOT="$ROOT/.cache/apk-build"
rm -rf "$BUILD_ROOT"
mkdir -p "$BUILD_ROOT/assets/payload" "$BUILD_ROOT/gen" "$BUILD_ROOT/classes" "$BUILD_ROOT/dex" "$BUILD_ROOT/extra/lib/arm64-v8a"
ln "$PAYLOAD_DIR/roam-linux-arm64.tar.gz" "$BUILD_ROOT/assets/payload/roam-linux-arm64.tar.gz" 2>/dev/null \
  || cp "$PAYLOAD_DIR/roam-linux-arm64.tar.gz" "$BUILD_ROOT/assets/payload/roam-linux-arm64.tar.gz"
cp "$PAYLOAD_DIR/payload-manifest.json" "$BUILD_ROOT/assets/payload/manifest.json"

# ---- bundled instant local desktop (same launcher-ui source, standalone single-file build) ----
INSTANT_DIR="${ROAM_INSTANT_UI_DIR:-$ROOT/../instant-start/ui/dist}"
[ -f "$INSTANT_DIR/index.html" ] || die "缺少即时桌面 index.html: $INSTANT_DIR（先构建 instant-start/ui）"
[ -f "$INSTANT_DIR/manifest.json" ] || die "缺少即时桌面 manifest.json: $INSTANT_DIR"
mkdir -p "$BUILD_ROOT/assets/instant"
cp "$INSTANT_DIR/index.html" "$BUILD_ROOT/assets/instant/index.html"
cp "$INSTANT_DIR/manifest.json" "$BUILD_ROOT/assets/instant/manifest.json"
python3 - "$INSTANT_DIR" "$BUILD_ROOT/assets/instant/index.html" <<'PYINST'
import hashlib, json, os, sys
src_dir, copied = sys.argv[1:3]
m = json.load(open(os.path.join(src_dir, "manifest.json"), encoding="utf-8"))
raw = open(copied, "rb").read()
sha = hashlib.sha256(raw).hexdigest()
if m.get("entry") != "index.html": sys.exit("instant manifest entry must be index.html")
if m.get("sha256") != sha: sys.exit("instant manifest sha256 does not match index.html")
if m.get("bytes") != len(raw): sys.exit("instant manifest bytes does not match index.html")
text = raw.decode("utf-8", "strict")
if "<!--ROAM_INSTANT_BOOT_SLOT-->" not in text: sys.exit("instant index missing boot slot placeholder")
if "__RoamInstantNative" not in text: sys.exit("instant index missing bridge name")
off = m.get("offline") or {}
if off.get("noExternalRequests") is not True: sys.exit("instant manifest offline.noExternalRequests must be true")
print("instant assets OK: bytes=%d sha256=%s launcherUiTreeSha=%s" % (len(raw), sha, m.get("launcherUiTreeSha", "")))
PYINST
case "$BUILD_CHANNEL" in
  public|internal) ;;
  *) die "ROAM_BUILD_CHANNEL 只能是 public 或 internal: $BUILD_CHANNEL" ;;
esac
printf '{"schema":1,"channel":"%s"}\n' "$BUILD_CHANNEL" > "$BUILD_ROOT/assets/build-meta.json"

[ -f "$PROOT_BIN" ] || die "找不到 PRoot 二进制: $PROOT_BIN"
[ -f "$PROOT_LOADER_BIN" ] || die "找不到 PRoot loader: $PROOT_LOADER_BIN"
cp "$PROOT_BIN" "$BUILD_ROOT/extra/lib/arm64-v8a/libproot.so"
chmod 0644 "$BUILD_ROOT/extra/lib/arm64-v8a/libproot.so"
cp "$PROOT_LOADER_BIN" "$BUILD_ROOT/extra/lib/arm64-v8a/libproot_loader.so"
chmod 0644 "$BUILD_ROOT/extra/lib/arm64-v8a/libproot_loader.so"
HAS_LOADER=1

log "aapt2 compile + link"
"$BUILD_TOOLS/aapt2" compile --dir "$ROOT/res" -o "$BUILD_ROOT/res.zip"
"$BUILD_TOOLS/aapt2" link \
  -o "$BUILD_ROOT/base.apk" \
  -I "$PLATFORM_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$BUILD_ROOT/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 28 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  -A "$BUILD_ROOT/assets" \
  -0 gz \
  --auto-add-overlay \
  "$BUILD_ROOT/res.zip"

log "加入原生 PRoot 库（stored，供 nativeLibraryDir 直接执行）"
( cd "$BUILD_ROOT/extra" && zip -q -X -0 "$BUILD_ROOT/base.apk" lib/arm64-v8a/libproot.so )
if [ "$HAS_LOADER" = "1" ]; then
  log "加入独立 PRoot loader（libproot_loader.so，stored）"
  ( cd "$BUILD_ROOT/extra" && zip -q -X -0 "$BUILD_ROOT/base.apk" lib/arm64-v8a/libproot_loader.so )
fi

log "javac"
find "$ROOT/src" "$BUILD_ROOT/gen" -name '*.java' | sort > "$BUILD_ROOT/sources.txt"
javac -encoding UTF-8 --release 8 -nowarn \
  -classpath "$PLATFORM_JAR:$DL/androidx/webkit-classes.jar:$ANNOTATION_JAR" \
  -d "$BUILD_ROOT/classes" \
  @"$BUILD_ROOT/sources.txt"

log "d8"
jar cf "$BUILD_ROOT/classes.jar" -C "$BUILD_ROOT/classes" .
"$BUILD_TOOLS/d8" -JXmx512M --release --min-api 26 --lib "$PLATFORM_JAR" \
  --output "$BUILD_ROOT/dex" "$BUILD_ROOT/classes.jar" "$DL/androidx/webkit-classes.jar"
( cd "$BUILD_ROOT/dex" && zip -q -X "$BUILD_ROOT/base.apk" classes.dex )

log "zipalign（非压缩 .so 按 16 KiB 页对齐，兼容 Android 15/16）"
LD_LIBRARY_PATH="$BUILD_TOOLS/lib64${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" \
  "$BUILD_TOOLS/zipalign" -f -P 16 4 "$BUILD_ROOT/base.apk" "$BUILD_ROOT/aligned.apk"

# ---- local test signing key (never shipped in source or dist) ----
if [ ! -d "$SIGNING_DIR" ]; then
  mkdir -p "$SIGNING_DIR"
  chmod 700 "$SIGNING_DIR"
fi
KEYSTORE="$SIGNING_DIR/$KEY_ALIAS.p12"
PASSFILE="$SIGNING_DIR/$KEY_ALIAS.pass"
if [ ! -f "$KEYSTORE" ]; then
  chmod 700 "$SIGNING_DIR"
  log "生成本项目专用本地测试签名密钥（$SIGNING_DIR，不随源码/APK 分发）"
  if [ ! -f "$PASSFILE" ]; then
    ( umask 077; printf '%s' "$(openssl rand -hex 24)" > "$PASSFILE" )
  fi
  PASS="$(cat "$PASSFILE")"
  keytool -genkeypair -noprompt \
    -keystore "$KEYSTORE" -storetype PKCS12 \
    -storepass "$PASS" -keypass "$PASS" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 3072 -validity 3650 \
    -dname "CN=Roam Pocket Local Test, OU=Local Test Only, O=Roam Pocket, L=Local, C=CN" >/dev/null
  chmod 600 "$KEYSTORE" "$PASSFILE"
  unset PASS
fi
[ -f "$KEYSTORE" ] && [ -f "$PASSFILE" ] || die "缺少签名文件: $KEYSTORE / $PASSFILE"

mkdir -p "$DIST"
OUT_APK="$DIST/Roam-${VERSION_NAME}.apk"
rm -f "$OUT_APK" "$OUT_APK.idsig"
log "apksigner 签名"
"$BUILD_TOOLS/apksigner" -JXmx512M sign \
  --ks "$KEYSTORE" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "file:$PASSFILE" \
  --min-sdk-version 26 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --v4-signing-enabled false \
  --out "$OUT_APK" \
  "$BUILD_ROOT/aligned.apk"
rm -f "$OUT_APK.idsig"

log "校验 APK"
VERIFY_FILE="$DIST/verification-${VERSION_NAME}.txt"
ROAM_TOOLS="$TOOLS" ROAM_VERSION_NAME="$VERSION_NAME" ROAM_VERSION_CODE="$VERSION_CODE" \
  ROAM_PROOT_BIN="$PROOT_BIN" ROAM_PROOT_LOADER="$PROOT_LOADER_BIN" \
  "$ROOT/verify.sh" "$OUT_APK" | tee "$VERIFY_FILE"

SHA="$(sha256sum "$OUT_APK" | awk '{print $1}')"
PAYLOAD_LINE=""
if [ -f "$PAYLOAD_DIR/roam-linux-arm64.tar.gz" ]; then
  PAYLOAD_LINE="$(sha256sum "$PAYLOAD_DIR/roam-linux-arm64.tar.gz" | awk '{print $1}')  $(basename "$PAYLOAD_DIR")/roam-linux-arm64.tar.gz"
fi
( cd "$DIST" && {
  sha256sum "Roam-${VERSION_NAME}.apk" > "SHA256SUMS-${VERSION_NAME}"
  if [ -n "$PAYLOAD_LINE" ]; then
    printf '%s\n' "$PAYLOAD_LINE" >> "SHA256SUMS-${VERSION_NAME}"
  fi
} )
PAYLOAD_SHA="$(sha256sum "$PAYLOAD_DIR/roam-linux-arm64.tar.gz" | awk '{print $1}')"
PROOT_SHA="$(sha256sum "$PROOT_BIN" | awk '{print $1}')"
LOADER_SHA="none"
if [ "$HAS_LOADER" = "1" ]; then
  LOADER_SHA="$(sha256sum "$PROOT_LOADER_BIN" | awk '{print $1}')"
fi
cat > "$DIST/build-info-${VERSION_NAME}.txt" <<INFO
file=Roam-${VERSION_NAME}.apk
package=$PACKAGE
versionName=$VERSION_NAME
versionCode=$VERSION_CODE
minSdk=26
targetSdk=28
sha256=$SHA
payloadSha256=$PAYLOAD_SHA
payloadBytes=$(stat -c %s "$PAYLOAD_DIR/roam-linux-arm64.tar.gz")
payloadDir=$PAYLOAD_DIR
prootSha256=$PROOT_SHA
prootLoaderSha256=$LOADER_SHA
signingKeyAlias=$KEY_ALIAS
signingKeyStore=local-test-only (not shipped; lives outside dist/)
builtAt=$(date -u +%Y-%m-%dT%H:%M:%SZ)
INFO
log "完成: $OUT_APK (sha256 $SHA)"
