# Roam 原生 Home 与 Coding 补丁（Native Home overlay，Pi Roam 1.12.0）

本目录包含在官方 `@earendil-works/pi-roam@1.12.0` 之上叠加的 Roam 手机体验补丁：
把 Pi Roam 内置 Home 插件做成单一手机桌面，并调整内置 Coding 页的视觉外壳与交互；不引入
未发布的上游私有代码。`overlay-src/` 存放本项目新增/修改的插件与 TS 源码；官方编译产物
（`dist/main.js`、`dist/src/things/store.js`、`dist/src/things/app-order.js`）不在仓库中分发，
由 `scripts/apply-upstream-patches.mjs` 在构建时对下载并校验过的官方 1.12.0 原版文件应用最小
字符串补丁生成（输入/输出均固定 SHA-256 校验）。

主要改动：

- **Home 存储兼容**：历史版本曾以同一表版本 1 发布无主题色和有主题色两种定义。
  服务器只读辨认旧表，插件用 `evolveTable` 将表、JSON 列和旧行迁至 v2；缺失颜色补 `coast`，
  不改桌面编辑修订号。将来更改存储结构必须追加新版本，不能修改既有历史。
  构建后用 `NODE26=/path/to/node python3 native-home/scripts/test-home-history.py` 测试临时库。
  已迁移的数据库不能直接交给只支持 v1 的旧版，请在升级前备份。

- **桌面**：默认海岸壁纸、三款二次元头像（`roam` / `orange` / `blue`）、4×4 稀疏应用网格、
  翻页与图标拖拽让位、Dock、长按设置抽屉（壁纸预设/本地图片、头像、重置布局）；无阴影、模糊滤镜和
  主题切换概念（内部 `theme` 仅兼容旧存档默认 `"A"`）。
- **Coding**：点击 Dock 或编程图标进入同一个真实 `pi.coding.app`；桌面整窗自下而上滑入/下拉退场；
  保留 Pi 原生会话、模型配置、上传、composer、抽屉与弹层；顶栏颜色随壁纸明暗与主题色推导；底部三项为
  桌面 / 会话与项目 / 设置；设置页返回来源页并保留草稿。
- **主题色（0.2.3）**：`contract.ts` 提供六套界面主题色（`coast` / `jade` / `sakura` / `iris` /
  `apricot` / `coral`，默认 `coast`），用于 Coding 顶栏与外壳的浅/深色表面；设置 App 有独立
  「主题色」子页；不恢复已移除的桌面 A/B/C 主题切换，不改变壁纸与图标布局。
- **即时桌面同步面（0.2.3）**：`instant-sync.ts` 把真实 `pi.home.state` 镜像到
  `/root/.roam/instant-desktop.json`，并轮询 `/root/.roam/instant-pending.json`，只应用 Android
  本地改动过的 `avatar` / `wallpaper` / `pages` 字段（不覆盖 AI/远端修改的其它字段，也不改
  `themeColor`）；冷启动 Pi 尚未保存布局（`pages=[]`/空页）时按 Launcher 同源规则持久化默认布局，
  Android 首次本地改动携带的完整布局也会被采纳，已有用户图标布局永不因未改动字段被覆盖；
  `fingerprint.ts` 提供与 UI/Android 一致的桌面指纹，Home 发布 `data-roam-state-hash`；
  `data-roam-coding-send-ready` 仅在真实发送条件满足时置位。公开协议见
  [../instant-start/CONTRACT.md](../instant-start/CONTRACT.md)。
- **匿名启动耗时设置（0.2.3）**：设置 App 新增「自动上报启动耗时」子页，默认关闭，通过
  `window.RoamAndroid.getStartupMetricsSettings` / `setStartupMetricsConsent` 开关；说明见
  [../startup-metrics/CONTRACT.md](../startup-metrics/CONTRACT.md)。
- **安全区与输入**：CSS 变量 `--roam-safe-top/bottom/left/right` 由 Android 壳按真实系统栏/刘海/键盘
  下发，页面背景全屏铺满；文件选择器仅接受本机 Pi 页面的本地图片请求，限制在 25 MB 内，本地压缩后
  存入 Pi 共享状态，不上传、不进入提示词。
- **升级**：兼容 Pi Roam 1.12.0 的 store 迁移与旧 `roam.desktop.app` 默认应用迁移。

## 构建

依赖：bash、curl、tar、Python 3、Node.js ≥ 26.15.1（构建验证与 manifest 生成）、npm（首次安装 Pi Roam
依赖时使用，或在已有 `node_modules` 时通过 `PI_ROAM_NODE_MODULES` 指定）。

```sh
cd native-home
./build.sh
```

`build.sh` 会：

1. 从 npm 下载并校验 `@earendil-works/pi-roam@1.12.0` tarball（SHA-256
   `eda59f1b29dae416a39db9d6ce753ef80c1636cb8712a05e5c524ce376de2a41`），解压到
   `runtime/pi-roam-1.12.0/`；
2. 覆盖 `overlay-src/`，用 `scripts/apply-upstream-patches.mjs` 对原版三个 dist 文件应用最小补丁
   （补丁后 SHA-256 与原 overlay 完全一致），并把 `vendor/launcher-ui/` 快照放入
   `plugins/home/launcher/`；
3. 首次运行时在 `.cache/pi-roam-1.12.0-deps/` 安装运行依赖（`npm install --omit=dev --omit=peer
   --ignore-scripts`），或使用 `PI_ROAM_NODE_MODULES` 指定的已有依赖目录；
4. 用 `node --check` 校验三个补丁 JS，生成 `dist/pi-roam-overlay/`（37 文件）、`dist/apply.sh` 与
   `dist/manifest.json`（含 overlay 树哈希与逐文件 SHA-256）。

产物：

- `runtime/pi-roam-1.12.0/`：完整本地运行树（供 `../android/tools/build_payload.sh` 打包，也用于本地测试）。
- `dist/pi-roam-overlay/` + `dist/apply.sh <pi-roam-root>`：仅覆盖到已有 Pi Roam 1.12.0 安装根的最小 overlay。
- `dist/manifest.json`：`overlayTreeSha256` 见构建输出（公开树源码构建结果记录在发布校验中）。

环境变量：`NODE26`（Node 26.15.1+ 路径）、`NPM`、`PI_ROAM_TARBALL`、`PI_ROAM_NODE_MODULES`。

> 说明：Android 的 payload 构建流程（`../android/tools/build_payload.sh`）会在此 overlay 之后，
> 依次在 staging 中应用 `../boot-perf/apply_prewarm.py`、`../hot-apply/apply_hot_apply.py` 与
> `../boot-022/apply_opt.py`。本目录自身不修改 `runtime` 之外的系统文件，也不包含内部测试/截图证据。
