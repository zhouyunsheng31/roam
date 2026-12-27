# Roam 即时桌面 UI（`instant-start/ui/`）

面向 Roam 0.2.3 的独立本地即时桌面静态包。它直接复用 `launcher-ui/src` 的同一份 Launcher 组件、
样式与壁纸/头像素材（`source-lock.json` 逐文件锁定 SHA-256），在 Pi 尚未启动时即可真实翻页、拖动
图标、切换壁纸/头像并本地保存；点击 Dock、编程或应用图标后立即显示浅色交接面板，Pi 就绪且状态
指纹一致后无闪切换到真实 Pi Home。

接口与状态协议见 [../CONTRACT.md](../CONTRACT.md)；匿名耗时统计说明见
[../../startup-metrics/CONTRACT.md](../../startup-metrics/CONTRACT.md)。

## 文件

```text
instant-start/ui/
├── src/
│   ├── main.tsx          # 入口：同步 boot → flushSync 渲染真实 Launcher；桥/宿主适配/页码/空闲标记
│   ├── state.ts          # boot 快照解析、本地快照与待打开请求、优先级与迁移
│   ├── bridge.ts         # __RoamInstantNative 协议与 saveStart/saveChunk/saveCommit 分块
│   ├── handoff.ts        # 交接面板与页内非阻塞失败横幅
│   ├── apps.tsx          # 真实应用清单：listed 快照 + 两个真实内置应用兜底
│   ├── real-icons.tsx    # 与 Pi Home 相同的 CodeIcon / SettingsIcon / AppsIcon 路径
│   ├── theme-colors.ts   # 六套 themeColor 的 light/dark/accent 映射（与 Pi Home 一致）
│   ├── fingerprint.ts    # FNV-1a 64 位状态指纹（与 native-home / Android 一致）
│   └── page.html         # 单文件 HTML 壳（boot 注入位 + 面板/失败横幅样式）
├── scripts/build.mjs     # esbuild 打包、源锁校验、写 dist/index.html + dist/manifest.json
├── source-lock.json      # launcher-ui/src 逐文件 sha256 与 launcherUiTreeSha
├── package.json
└── dist/                 # 构建产物（不提交，已由 .gitignore 排除）
```

## 构建

先构建 `native-home` 以取得 Pi Roam 运行依赖（`react` / `react-dom` / `esbuild`），再构建即时 UI：

```sh
# 在仓库根目录
cd native-home && ./build.sh && cd ..
cd instant-start/ui
node scripts/build.mjs          # 可设置 NODE26 指向 Node.js >= 26.15.1
```

脚本从以下位置解析 Pi Roam 的 `node_modules`（只读借用，不修改）：

1. 环境变量 `PI_ROAM_NODE_MODULES` 指向的 `node_modules`；
2. `native-home/.cache/pi-roam-1.12.0-deps/node_modules`；
3. `native-home/runtime/pi-roam-1.12.0/node_modules`。

输出：

- `dist/index.html`：单文件自包含入口（内联样式、React、Launcher CSS、壁纸与头像 data URI），
  零外部请求；保留 `<!--ROAM_INSTANT_BOOT_SLOT-->` 供 Android 在本地响应中注入启动快照。
- `dist/manifest.json`：入口 SHA-256/字节数/压缩大小、离线检查、`launcherUiTreeSha`、
  `source-lock.json` 校验值、Launcher 输入列表与工具链版本。

`source-lock.json` 与 `launcher-ui/src` 不一致时构建会失败。若 `launcher-ui/src` 的改动已确认
并验证，可运行 `node scripts/build.mjs --update-lock` 更新锁文件后再构建。

Android 的 `build.sh` 会把 `dist/index.html` 与 `dist/manifest.json` 打入 APK 的 `assets/instant/`，
并在构建时核对两者哈希、boot 注入位、桥名称与离线声明；`tools/preflight_overlay.sh` 也会做同样的
只读检查。

## 行为要点

- **首帧无闪**：同步读取 Android 注入的 `window.__ROAM_INSTANT_BOOT__` 或本地快照，首帧即真实
  壁纸（自定义壁纸同步解码）与桌面布局，不使用加载动画或假桌面。
- **本地持久化**：每次桌面改动同时写 `localStorage`，经 `saveStart/saveChunk/saveCommit` 分块交给
  Android 私有持久层；大数据快照异步让出主线程，自定义壁纸不变时按可选轻量快照协议同步。
- **待打开请求**：点击 Dock / 编程 / 应用图标立即显示浅色交接面板（`[data-roam-instant-handoff]`，
  28px 上圆角，取自当前 `themeColor` 浅色表面），不含输入框、消息气泡或任何聊天界面；Pi 就绪后
  由 Android 执行对应真实入口并发送 `handoff` 清除 pending。
- **失败保留**：Pi 失败时即时桌面保持可操作，显示失败短句与重试/复制诊断入口；即时页自身加载失败
  才由 Android 回退到原有加载/故障页。
- **隔离**：仅 `https://instant.roam.local` 主 frame 可访问桥；页面无外部网络请求、无外部脚本/字体；
  可选的自定义壁纸同源本地读取仅访问受控的本地路径；公开状态与诊断中的自定义壁纸只暴露脱敏描述。
