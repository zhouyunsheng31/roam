# Roam Pocket Android 壳（`app.roam.pocket` 0.2.4）

Roam「第二手机」的正式 Android 壳：本地运行真实 Linux 环境（PRoot + Ubuntu 24.04.3 arm64 +
Node.js v26.15.1 + 带 Native Home 补丁的 Pi Roam 1.12.0 + `roam.environment@0.2.0` 插件），
不是静态 WebView 演示。首页是 Pi Roam 内置原生 Home（`pi.home.app`），Dock/编程入口进入真实
Pi Roam Coding 界面。0.2.3 起内置 APK 本地即时桌面：打开即显示可操作桌面，Pi 在后台并行启动；
真实 Pi Home 就绪且状态一致后无闪切换接管。0.2.4 修复精确桥对象名 `__RoamInstantNative`、
3.5 秒 `instantReady` 超时不再销毁本地桌面，并新增 `LaunchRecovery` 处理 Pi 页面卡住/渲染进程崩溃后的有界恢复。

> **0.2.4**：`versionName=0.2.4`、`versionCode=7`，arm64-v8a，`minSdk=26`，`targetSdk=28`
> （PRoot 在当前 Android 上执行 rootfs ELF 需要 `extractNativeLibs=true`；Google Play 不受理
> targetSdk 28 新应用，仅适用于 GitHub Releases/官网侧载）。本次主要为应用层修复：统一即时桌面桥
> 对象名 `__RoamInstantNative`、3.5 秒 `instantReady` 超时只记诊断不销毁本地桌面、并补齐 Pi Home
> 卡住/渲染进程崩溃后的有界恢复（`LaunchRecovery`）。Linux payload 可直接复用 0.2.3 已验证的同一份
> 原始归档（`payloadVersion` 仍为 `roam-pocket-0.2.3-…`）。构建脚本会在 `.signing/` 生成一次性本地
> 测试签名；公开仓库不包含任何签名密钥。已安装旧版 0.2.x 的用户如需覆盖升级并保留数据，请从
> 本仓库 Releases 下载使用同一签名的预发布 APK；自行构建的 APK 签名不同，Android 会拒绝覆盖安装
> （需卸载重装并会丢失应用数据）。仓库不索要、不接收也不分发私有签名密钥。

## 架构

- **纯 Java 原生壳，无 Gradle**：`MainActivity`（品牌加载页/故障恢复页/WebView/文件选择器/返回与
  重开/本地 Web 应用 overlay/即时桌面 WebView 与交接状态机）、`PocketService`（前台服务/通知）、
  `PocketRuntime`（预检、解压、PRoot 启动/监控/心跳/清理/失败诊断）、`HomeSeeder`、
  `BuiltinPluginBackup`、`PiComponentUpgrade`、`PayloadPolicy`、`FileChooserPolicy`、`TarExtractor`、
  `LocalWebPolicy`、`LocalWebRegistry`、`LocalWebAppView`、`LocalWebScripts`、`StatusSnapshot`、
  `RuntimeDiagnostics`、`DiagnosticReport`、`ProcessProbe`、`HttpProbe`、`StartupTrace`、
  `HardlinkProbe`、`Link2SymlinkPolicy`、`RoamLiquidProgressView`、`JsonUtil`；0.2.3 新增
  `MiniJson`、`InstantFingerprint`、`InstantHandoff`、`InstantPage`、`InstantScripts`、
  `InstantStateStore`、`MetricsPromptPosition`、`PiDbSeedReader`、`StartupMetricsClient`；
  0.2.4 新增 `LaunchRecovery`（纯 Java 启动超时/Pi 页面恢复状态机）。
- **即时桌面**：APK `assets/instant/index.html` + `manifest.json` 来自 `../instant-start/ui` 的同一份
  `launcher-ui` 源码构建，仅在固定本地 origin `https://instant.roam.local` 的主 frame 提供服务与桥；
  无网络资源、无 `addJavascriptInterface`。桌面状态保存在应用私有目录 `instant/desktop-state.json`，
  通过 `/root/.roam/instant-pending.json` 与 Pi 的 `/root/.roam/instant-desktop.json` 同步；
  自定义壁纸 ≤4MB 通过分块桥传输并只在本机渲染。升级首启若尚无即时状态，用只读纯 Java 读取器
  `PiDbSeedReader` 从已有 Pi SQLite（含 WAL）读取 `pi.home.state` 作为种子，不修改原库。
- **匿名启动耗时统计**：`StartupMetricsClient` 默认 `unset`（零请求、不写队列）；`public` 构建首次
  显示非模态同意卡片，用户明确同意后才在后台上传版本、启动类型、指标结果与固定阶段耗时；设置中可
  随时关闭并清空队列。数据字段与端点为 [../startup-metrics/CONTRACT.md](../startup-metrics/CONTRACT.md)；
  服务端代码与部署不在本仓库。
- **PRoot**：Operit2 v2.0.0-rc.3 官方 Android arm64 APK 的 bionic PIE PRoot 与独立静态 loader，
  原字节安装为 APK 内 `lib/arm64-v8a/libproot.so`（286,072 B，SHA-256
  `289ced9c7ecad70e7355d400ad94847a7edbcabb8656b4ce640cb7b366ade6bd`）和
  `libproot_loader.so`（2,008 B，SHA-256
  `b5a0e987562ebf83e5b04168991f4cadb09c0d1a3604b9d55549a9282497eedf`），
  16 KiB 页对齐（`zipalign -P 16 4`）。运行时设置 `PROOT_LOADER`、`PROOT_TMP_DIR`、
  `LD_LIBRARY_PATH=""`，不设 `PROOT_NO_SECCOMP`。
- **payload 运行时**：`tools/build_payload.sh` 以 Ubuntu 24.04.3 base arm64 为底，加入 Node v26.15.1、
  已应用 `../native-home/` overlay 的 Pi Roam 1.12.0（完整 `node_modules`）、裁剪非 arm64 可选二进制
  并补 `@esbuild/linux-arm64@0.28.2`，打包 `../agent/`（`roam.environment@0.2.0`）。不打包旧的
  `roam.desktop` 插件，也不内置独立 Web 应用插件。`android/build.sh` 另把
  `../instant-start/ui/dist/` 的即时桌面包打入 APK `assets/instant/`，并写入
  `assets/build-meta.json`（`channel` 公开构建默认 `public`，可用 `ROAM_BUILD_CHANNEL=internal`
  调试；该标记只控制是否显示首次匿名统计同意卡片）。
- **构建期启动/热应用优化**（`tools/build_payload.sh` 在 staging 自动依次调用）：
  1. `../boot-perf/apply_prewarm.py`：启用 `FacetCache` 并预构建 80 个内置插件 facet；
  2. `../hot-apply/apply_hot_apply.py`：修复内置插件显式 Apply 与 CLI 失败退出码；
  3. `../boot-022/apply_opt.py`：预构建 web base（约 443 输出/13.3 MB）、优化 FacetCache、
     本地回环资源免 Brotli；要求真实 staging `node_modules/esbuild` 验证通过。
  4. `../boot-023/apply_opt23.py`：fast23 已验证元数据状态、`fast23/base.pack` 单文件输出与
     31 个预构建 worker facets（含 `roam.environment`）；已有 80 个 facet 字节不变，失败自动回退
     boot-022/原逻辑。
  5. 记录 payload ledger 与 `piUpdate` 增量更新计划（含 `tools/restore-base-paths.txt` 中需要恢复的
     base 原版文件，0.2.2+ 为 `plugins/coding/session-frame.tsx`）。
- **数据与升级**：`files/rootfs` 首次安装后持久保留；`files/home` 经 PRoot bind 到 `/root` 保存 Pi
  配置、模型、会话、用户文件与插件。升级只按 `manifest.piUpdate.files` 从同一个 payload tar 选择式
  解压 Pi 自有组件并逐文件原子替换，保留 `/opt/node`、`/usr /bin /lib /etc /var /srv /home`、
  其它 `/opt/*`、`/opt/roam-extras` 用户内容与 `/root` 数据；旧 `/opt/pi-roam` 等备份到
  `/root/roam-backups/pi-components/<oldId>/`，旧内置插件源码另备份到
  `/root/roam-backups/pi-roam-plugins/<oldSha>/`；失败/中断按 journal 回滚。
- **运行状态**：`$ROAM_RUNTIME_FILE`（guest `/root/.roam/runtime.json`，落在 `files/home/.roam/`）
  原子刷新，供 `roam.environment` 读取；WebView bridge 只对受信本机 Pi origin 的主 frame 开放，
  不暴露 owner URL/token/原始日志。
- **本地 Web 应用**：壳读取 `<filesDir>/home/.pi/roam/web-apps/registry.json`，对插件登记的
  `127.0.0.2`–`127.0.0.254` 回环 origin 打开独立、无 Pi bridge 的 `LocalWebAppView`；详见
  `../web-app-plugin/ANDROID.md`。
- **真 edge-to-edge**：系统栏透明、`setDecorFitsSystemWindows(false)` / 旧版全屏 flags（API 30+ 与
  <30 分支），读取系统栏/cutout/IME insets 换算为 CSS px 并写入 `--roam-safe-top/bottom/left/right`；
  按页面/壁纸亮度切换系统栏图标明暗，不在 Android 侧压暗壁纸。

## 构建

前置：Linux x86_64；bash、curl、unzip、zip、tar、gzip、Python 3、openssl、`keytool`/`java`/`javac`
（JDK 17+）、Node.js ≥ 26.15.1；GNU tar（`--verbatim-files-from`）；主机测试另需 `file`/`readelf`/
`strings`（binutils）。首次构建会联网下载并固定校验所需输入（见 `../DEPENDENCIES.md`）。

```sh
# 1) 生成 native-home runtime 与 overlay（供 payload 与即时 UI 构建使用）
cd ../native-home && ./build.sh
# 2) 生成即时桌面单文件包（复用 Pi Roam 的 react/react-dom/esbuild）
cd ../instant-start/ui && node scripts/build.mjs
# 3) 构建 payload 与 APK（默认 0.2.4 / versionCode 7）
cd ../../android
./build.sh
# 复用 0.2.3 已验证 Linux payload（只重打 Android 应用层，不重打包 Linux 环境）
# ROAM_SKIP_PAYLOAD=1 ROAM_PAYLOAD_DIR="$PWD/dist/payload-0.2.3" ./build.sh
# 4) 静态验包（签名、16 KiB 对齐、manifest、权限、dex、即时桌面包、ELF pin、payload ledger）
./verify.sh dist/Roam-0.2.4.apk
# 5) 可选：主机 JVM 单测 + 真实 payload 解压/JSON 契约 + ledger 校验
./tests/run-host-tests.sh
```

- 若 `node` 不在 PATH 为 26.15.1+，设置 `NODE26=/path/to/node`（构建脚本会传给 payload 优化步骤）。
- 产物：`dist/Roam-0.2.4.apk`、`dist/payload-0.2.4/roam-linux-arm64.tar.gz`、
  `dist/payload-0.2.4/payload-manifest.json`、`dist/SHA256SUMS-0.2.4`、`dist/build-info-0.2.4.txt`、
  `dist/verification-0.2.4.txt`；即时桌面中间产物为 `../instant-start/ui/dist/index.html` 与
  `manifest.json`。
- 复用已有 payload（只改 Java/资源/Manifest）：`ROAM_SKIP_PAYLOAD=1 ./build.sh`；0.2.4 可指向
  `ROAM_PAYLOAD_DIR="$PWD/dist/payload-0.2.3"` 直接复用 0.2.3 已验证 Linux payload
  （`payloadVersion` 仍为 `roam-pocket-0.2.3-…`，验证/升级脚本均接受）。
- 指定签名目录：`ROAM_SIGNING_DIR=/path ./build.sh`（用于自有签名构建；Releases 预发布包所用密钥
  不在仓库中）。未提供时脚本在 `.signing/` 生成一次性本地测试密钥（`roam-pocket-test.p12` +
  `.pass`，权限 0600，已被 `.gitignore` 忽略）。
- `ROAM_PROOT_BIN` / `ROAM_PROOT_LOADER` 可覆盖 `vendor/` 中固定的两个 Operit2 二进制；
  `verify.sh` 仍会校验其内容与固定值一致。
- 可选同签升级核对（需要新旧两个 APK）：
  `./tools/verify_upgrade.sh dist/Roam-0.2.3.apk dist/Roam-0.2.4.apk`；
  `./tools/preflight_overlay.sh` 在打包前检查 overlay/runtime/即时桌面包/脚本锚点（含 boot-023 入口与模块）。
- 复用已有本机构建缓存/外部签名（不复制进仓库）：
  `ROAM_TOOLS=<build-tools+platform 缓存>`、`ROAM_DL=<下载缓存>`（外部目录只读，缺失即报错）、
  `ROAM_PROOT_X86=<宿主 x86_64 proot>` 配合 `ROAM_PROOT_X86_SHA=<已校验 SHA-256>`、
  `ROAM_SIGNING_DIR=<仓库外签名目录>` 配合 `ROAM_EXPECT_CERT_SHA=<证书 SHA-256>`。默认不带这些变量时
  下载到项目 `.cache/` 并在 `.signing/` 生成本地测试密钥。
- 公开构建 `assets/build-meta.json` 的 `channel` 默认 `public`；调试时可设
  `ROAM_BUILD_CHANNEL=internal`。匿名统计默认关闭，设置与数据说明见
  `../startup-metrics/CONTRACT.md`。
- 仓库不包含 QEMU/Playwright/旧 APK 对照等内部验证夹具；`run-host-tests.sh` 仅使用 JVM 与
  payload 文件，不访问网络。

## 已知限制

- 无真实 Android 设备自动验证：PRoot/SELinux 厂商差异、WebView 回环 `127.0.0.x` 访问、系统栏
  透明/输入法行为、Service Worker 与 CookieManager 跨重启持久化需真机复核。
- 未内置模型 API 密钥：模型 provider 由用户在 Pi Roam 内配置；payload 不带任何密钥。
- 匿名启动耗时服务端不在本仓库，公开源码只含客户端与公开数据说明；未同意前客户端零请求。
- 第三方许可、源码提供与再分发义务见 `LICENSES/README.md`；项目整体许可证尚未由权利人选定。
