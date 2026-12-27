# Roam Pocket 0.2.4（源码）

[GitHub Releases](https://github.com/zhouyunsheng31/roam/releases)

Roam 是运行在 Android 手机上的「第二手机」：本地 PRoot Linux 环境（Ubuntu 24.04.3 arm64 +
Node.js 26.15.1 + Pi Roam 1.12.0 原生 Home/Coding 补丁）与原生 Android 壳。本仓库提供
**Roam Pocket 0.2.4（versionCode 7）** 的完整可构建源码，包括：

| 目录 | 内容 |
| --- | --- |
| `android/` | Android 壳源码（`app.roam.pocket`）、资源、纯 Java 构建/验包工具、payload 打包与静态校验脚本、JVM 测试；PRoot/loader 二进制与第三方许可/源码材料；0.2.3 新增本地即时桌面宿主、状态持久层与升级种子读取、匿名启动耗时客户端；0.2.4 新增 `LaunchRecovery` 启动恢复状态机并修正精确桥名/超时回退 |
| `instant-start/` | 即时桌面公开契约与 `instant-start/ui/` 独立单文件静态包源码（复用 `launcher-ui/src`，`source-lock.json` 锁定哈希） |
| `native-home/` | Pi Roam 1.12.0 原生 Home / Coding 手机体验 overlay（37 个文件）及构建脚本；包含 `vendor/launcher-ui` 冻结快照、`instant-*` 同步面与主题色 |
| `launcher-ui/` | 原生 Home 桌面 UI 模块源码：壁纸/头像资源、布局纯函数、样式与构建/单测脚本 |
| `startup-metrics/` | 匿名启动耗时上报的公开数据说明（`CONTRACT.md`）；不包含统计服务端部署或凭据 |
| `agent/` | `roam.environment@0.2.0` Pi Roam 插件：只向系统提示词加入客观运行环境观测，不添加身份/规则/指令 |
| `boot-perf/` | 构建期启用 Chord `FacetCache` 并预构建 80 个内置插件 facet 缓存 |
| `hot-apply/` | 构建期修复内置插件显式 Apply 刷新与 CLI 失败退出码 |
| `boot-022/` | 构建期预构建 web base 缓存、优化 FacetCache、回环静态资源免 Brotli |
| `boot-023/` | 构建期 fast23：已验证元数据/哈希状态、base 输出单文件 pack、预构建 Worker facets；失败自动回退 boot-022/原逻辑 |
| `web-app-plugin/` | 独立安装的 Pi Roam 插件 `roam.webapps@0.1.0`：多本机 Web 服务独立回环 origin/Cookie 隔离 |

> **状态说明**：0.2.4 为下一版源码，预发布/正式包以 [Releases](https://github.com/zhouyunsheng31/roam/releases)
> 为准。0.2.4 是 Android 应用层修复，Linux payload 可直接复用 0.2.3 已验证的同一份原始归档
> （`android/dist/payload-0.2.3/`，`payloadVersion` 仍为 `roam-pocket-0.2.3-…`），无需重新构建 Linux
> 环境。公开源码树不包含签名密钥、预编译 APK、构建缓存/日志、内部记录/截图或用户数据。自行构建的
> APK 会生成独立的本地测试签名；与 Releases 包签名不同，Android 会拒绝覆盖安装（需卸载后重装，
> 会清空应用数据）。仓库不索要、不接收也不分发任何私有签名密钥。

## 快速构建

运行环境：Linux x86_64；bash、curl、unzip、zip、tar、gzip、Python 3、openssl、`java`/`javac`/
`keytool`（JDK 17+）、Node.js **26.15.1+**（未在 PATH 时设置 `NODE26`）、GNU tar（支持
`--verbatim-files-from`）；`verify.sh` 另用 `file`/`readelf`/`strings`。首次构建需要联网下载固定版本
依赖（Ubuntu base、Node arm64、Pi Roam tarball、Android build-tools 等，清单与 SHA/版本见
[DEPENDENCIES.md](DEPENDENCIES.md)）。

```sh
# 可选：指定 Node 26.15.1 可执行文件（构建脚本校验版本）
export NODE26=/path/to/node-v26.15.1/bin/node
export PATH="$(dirname "$NODE26"):$PATH"

# 1) 生成原生 Home runtime 与 overlay（首次会在 .cache 安装 Pi Roam 依赖）
cd native-home
./build.sh

# 2) 生成即时桌面单文件静态包（复用上一步的 Pi Roam 依赖）
cd ../instant-start/ui
node scripts/build.mjs

# 3) 构建 payload 与 APK（默认 versionName=0.2.4 / versionCode=7）
cd ../../android
./build.sh

# 4) 静态校验（签名、16 KiB 对齐、SDK/权限、dex、即时桌面包、ELF pin、payload ledger）
./verify.sh dist/Roam-0.2.4.apk

# 5) 可选：主机 JVM 单测（真实 payload 解压 + JSON 契约 + ledger 校验，不访问外网）
./tests/run-host-tests.sh
```

- 公开构建默认把 `assets/build-meta.json` 的 `channel` 写为 `public`（首次启动显示非模态匿名启动耗时
  同意卡片）；调试用途可设 `ROAM_BUILD_CHANNEL=internal`。即时 UI 输出目录可用
  `ROAM_INSTANT_UI_DIR` 指定。
- 0.2.4 可复用 0.2.3 已验证的 Linux payload（仅应用层变化）：在 `android/` 下执行
  `ROAM_SKIP_PAYLOAD=1 ROAM_PAYLOAD_DIR="$PWD/dist/payload-0.2.3" ./build.sh`；不新增依赖，
  打包出的 APK 内 `payloadVersion` 仍为 `roam-pocket-0.2.3-…`。
- 主要产物：
  - `native-home/runtime/pi-roam-1.12.0/`（完整 Pi Roam 1.12.0 + overlay + 依赖）
  - `native-home/dist/pi-roam-overlay/`（37 文件）、`native-home/dist/manifest.json`、
    `native-home/dist/apply.sh`
  - `instant-start/ui/dist/index.html` 与 `manifest.json`
  - `android/dist/payload-0.2.3/roam-linux-arm64.tar.gz` 与 `payload-manifest.json`（0.2.4 可直接复用；
    默认重新打包时为 `payload-0.2.4/`）
  - `android/dist/Roam-0.2.4.apk`、`SHA256SUMS-0.2.4`、`build-info-0.2.4.txt`、
    `verification-0.2.4.txt`
- 构建脚本默认把下载缓存放在 `.cache/`、测试签名密钥放在 `android/.signing/`，两者均被 `.gitignore`
  排除。签名密钥仅用于本地测试构建，不得用于正式发布。
- **复用已有构建缓存与外部签名（可选）**：如本机已有校验过的缓存，可在不复制进仓库的前提下设置
  `ROAM_TOOLS=<build-tools/platform 缓存>`、`ROAM_DL=<下载缓存>`（外部目录按只读使用，缺失即失败）、
  `ROAM_PROOT_X86_SHA=<已校验的宿主 x86_64 PRoot SHA-256>` 与
  `ROAM_SIGNING_DIR=<仓库外签名目录>`（含 `roam-pocket-test.p12`/`.pass`），并用
  `ROAM_EXPECT_CERT_SHA=<证书 SHA-256>` 校验产物签名。不要把 `.p12`/`.pass` 或缓存复制到源码树。

### 匿名启动耗时统计

公开版首次启动会非模态询问是否允许自动上传匿名启动耗时；**默认关闭**，同意前不发请求也不写事件
队列，可随时在 Pi 设置中关闭并清空待上传队列。仅上传版本、启动类型、指标结果和固定阶段耗时，
不包含聊天、文件、密钥、设备标识、IP 或自由文本。完整字段、端点和数据保留说明见
[startup-metrics/CONTRACT.md](startup-metrics/CONTRACT.md)。本仓库不包含统计服务端实现或部署材料。

### 独立 Web 应用插件

`web-app-plugin/` 是独立插件，不内置进 APK：

```sh
# 原生 Pi Roam / 主机
pi-roam plugin install /absolute/path/to/web-app-plugin --yes
# Android PRoot 内：将目录复制到 /root/.pi/roam/plugins/roam-webapps/ 或使用 pi-roam plugin install
```

插件提供「本地 Web 应用」桌面入口，为每个应用分配稳定的 `127.0.0.2`–`127.0.0.254` 回环 origin，
支持端口/上游校验、Cookie 隔离、SSE/上传/WebSocket 代理；Android 壳会为已登记且可打开的应用打开
独立的无 Pi bridge WebView。详细契约见 `web-app-plugin/README.md` 与 `web-app-plugin/ANDROID.md`。

### 其它组件的命令

```sh
# Launcher UI 布局单测（18 项，Node 26）
cd launcher-ui && node --test test/layout.test.mjs

# Agent 插件回归（本地回环捕获 provider，不连外网/真实模型）
cd agent && NODE26=/path/to/node-v26.15.1/bin/node node scripts/regression.mjs
```

## 功能与实现要点（0.2.3 / 0.2.4）

- **0.2.4 应用层修复**：统一即时桌面桥对象名为 `__RoamInstantNative`（DEX 与即时页面调用一致）；
  `instantReady` 3.5 秒超时只记录诊断，不销毁本地桌面或退回旧加载页，迟到就绪仍可正常接管；新增
  `LaunchRecovery` 处理 Pi Home 页面卡住、加载失败或渲染进程崩溃后的本地桌面回退与有界重试。
- **Android 壳与即时桌面**：纯 Java（无 Gradle）、`minSdk 26`/`targetSdk 28`/`arm64-v8a`。
  打开即显示 APK 内置的本地即时桌面（独立 origin `https://instant.roam.local`，与真实 Pi Home 复用
  同一份 `launcher-ui` 源码与素材），可在 Pi 启动期间真实翻页、拖动、换壁纸/头像并本地持久化；
  Pi 在后台并行启动，真实 Home 就绪且状态指纹一致后无闪切换接管。点击 Dock / 编程 / 应用图标立即
  显示浅色交接面板，Pi 就绪后执行对应真实入口；Pi 失败时即时桌面保持可用并显示重试/复制诊断。
- **Native Home**：单一手机桌面、海岸/纸面/午夜/本地壁纸（原色不压暗）、三款二次元头像、4×4 稀疏
  拖拽页、Dock 整窗上滑打开真实 Coding、设置逐级返回并保留会话草稿；无阴影/模糊/主题切换。
  0.2.3 新增六套主题色（仅用于编程界面顶栏/外壳浅深色表面，不改变桌面布局）、与即时桌面的
  `/root/.roam/instant-desktop.json` / `instant-pending.json` 同步面（按改动字段合并，不覆盖 AI
  的其它改动）、`data-roam-state-hash` 指纹与真实发送就绪信号。
- **设置中的匿名统计开关**：设置 App 新增「自动上报启动耗时」，默认关闭，经 Android 桥读写同意
  状态；说明与数据范围见 `startup-metrics/CONTRACT.md`。
- **错误修复与启动优化**：Operit2 v2.0.0-rc.3 PRoot/loader 替代旧静态 glibc PRoot；payload 预热
  facets、修复内置插件 Apply、预构建 web base、缓存校验去重与回环免压缩；0.2.3 新增 fast23：
  只有真实读取并核对内容哈希后才记录元数据状态，暖启动命中时只做 `lstat`；base 443 个输出合并为
  单个带校验的 `base.pack`；构建期预构建内置与 `roam.environment` 的 31 个 worker facets；任何
  校验不一致或模块异常都回退 boot-022/原始路径。升级只选择式更新 Pi 自有组件并保留用户 Linux
  环境与 `/root` 数据；启动分段计时新增 `instantMs`/`piHomeMs`/`handoffMs`/`codingInputMs`/
  `codingSendMs`，与旧字段分开口径。
- **本地 Web 应用与文件选择**：本地 Web 应用独立 WebView（无 Pi bridge）；文件选择器仅放行本地图片，
  自定义壁纸只保存在本地并脱敏后才进入公开状态/提示词。
- **Agent 环境感知**：`roam.environment` 每轮读取 `$ROAM_RUNTIME_FILE`，只输出客观运行环境观测与真实
  Pi session/conversation id，保留 Pi Roam 原系统提示词、工具与权限实现；自定义壁纸、owner URL、
  auth、API key、日志等不会进入提示词。

## 依赖与许可（必须阅读）

- 依赖版本与固定下载地址/SHA-256 见 [DEPENDENCIES.md](DEPENDENCIES.md)。
- 第三方许可、源码提供义务与再分发注意见 [android/LICENSES/README.md](android/LICENSES/README.md)；
  其中 `android/LICENSES/proot-source/operit2-v2.0.0-rc.3-proot-source.zip` 是 GPL/LGPL 合规所需的
  PRoot/talloc 对应源码与重链接材料，必须随 APK 分发一同保留（不得从发布资产中删除）。
- **本项目各组件的许可现状**（未替项目新增或更改许可）：根目录尚未提供整体 LICENSE 文件；
  `agent/package.json` 声明 `MIT`；`web-app-plugin/package.json` 声明 `UNLICENSED`；其余本项目目录
  尚无单独的许可文件。复用或再分发本项目自有代码前，请以各组件实际声明及权利人的说明为准。
- 第三方关键限制：PRoot 为 GPL-2.0-or-later（含静态链接 talloc 2.4.3，LGPL-3.0-or-later），
  Operit2 仓库为 AGPL-3.0；Pi Roam 上游 MIT（npm 包缺 `license` 字段）；Node.js MIT；AndroidX WebKit
  Apache-2.0；Ubuntu rootfs 各包保留各自版权文件；`targetSdk 28` 不适合 Google Play 新上架，仅适合
  侧载。

## 未包含 / 需另行提供

- 签名密钥或签名口令：公开仓库只包含生成一次性本地测试密钥的构建脚本，不包含 Releases 所用密钥，
  也不接收外部提供的私钥。
- 模型 provider API Key、用户 Pi 数据（模型配置、会话、store、用户插件/壁纸）。
- 匿名启动耗时统计服务端代码、部署配置、证书私钥或聚合数据；本仓库只提供公开数据说明与 Android
  客户端。
- 预编译 APK/payload、`.cache/` 构建缓存、内部验证报告/日志/截图、历史内部工作记录。
- 可选的真机/QEMU/Playwright 浏览器端到端验证夹具；`android/tests/run-host-tests.sh` 与
  `launcher-ui`、`agent` 的本地测试保留。
- 独立 Web 应用插件不会被打入 APK，需单独安装；其 `package.json` 当前声明为 `UNLICENSED`。
