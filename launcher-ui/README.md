# Roam Launcher UI 模块（`roam-launcher-ui`）

Pi Roam 1.12.0 原生 Home 的纯 UI/交互模块：单个手机桌面、海岸/纸面/午夜壁纸与本地图片、
三款头像、4×4 稀疏应用网格、翻页与拖拽让位、底部 Dock（打开真实 Coding）、外观设置抽屉。
视觉为现代极简、无阴影/模糊/压暗，无主题切换（旧 B/C 存档自动迁移为单一 A 桌面）。

本模块只做 UI：不导入 Pi Roam、不做导航、不含示例数据；真实应用列表、打开应用、打开 Coding、
状态持久化与 AI 状态全部由宿主（`../native-home/` 的原生 `pi.home` 插件）通过 `LauncherHost` 提供。

## 入口与接口

- `src/index.tsx` 导出 `Launcher`、`AVATAR_SRC`、`LAUNCHER_CSS`、`LauncherHost`、`LauncherState` 等。
- 运行时依赖仅 `react`（`react/jsx-runtime`），不访问网络/外部资源；样式与头像、壁纸 data URI 在
  `src/generated.ts` 内联，由 `useLayoutEffect` 在首帧前注入，避免壁纸闪出默认图。
- `LauncherHost`：`{ apps, store, openApp(appId), openProgramming(), onAvatarChange(avatar),
  onStateChange(state), now(), aiStatus }`。
- `LauncherState`（schema 1）：`{ schema: 1, theme: "A", avatar: "roam"|"orange"|"blue",
  wallpaper: { kind: "preset", id: "coast"|"paper"|"midnight" } | { kind: "custom", dataUrl, name? },
  pages: string[][] }`；每页 16 格，最多 12 页，应用 id 保持原位置。

## 文件

```text
src/                 # 组件、布局纯函数、存储适配、壁纸压缩、样式源与生成资源
assets-src/          # 海岸壁纸与三款头像 webp 源
scripts/build-assets.mjs   # styles.css + assets-src -> src/generated.ts
scripts/check-module.mjs   # 用 esbuild 校验模块可独立打包（仅 React external）
test/layout.test.mjs       # 18 项布局/迁移纯函数单测
```

## 命令

Node.js（建议 26.15.1+）：

```sh
node --test test/layout.test.mjs       # 纯布局单测（18 项）
node scripts/build-assets.mjs          # 重新生成 src/generated.ts（无外部依赖）
PI_ROAM_NODE_MODULES=/path/to/pi-roam/node_modules node scripts/check-module.mjs  # 可选：打包体积校验
```

`../native-home/vendor/launcher-ui/` 是本模块 `src/` 的冻结快照；修改 `src/` 后需同步到该目录
再运行 `native-home/build.sh` 重新生成 overlay。壁纸与头像为项目设计素材；如替换素材，请同步更新
`assets-src/` 并运行 `build-assets.mjs`。
