# Roam 即时桌面契约（instant-start，公开说明 · v1.2）

本文件说明 Roam 0.2.4 的本地即时桌面与 Pi 原生 Home 之间的公开接口。实现位于
`instant-start/ui/`、`native-home/overlay-src/` 与 `android/`。

目标：App 打开即可显示并操作与原生 Home 同源的本地桌面；Pi（PRoot + Node + Pi Roam）在后台并行
启动，真实 Home 就绪且桌面指纹一致后无闪切换。即时层不另造聊天、不丢用户数据。

## 1. 用户路径

1. 启动 App 后先显示本地即时桌面（真实 `launcher-ui` 组件：壁纸、时钟、图标、Dock、翻页、拖动、
   外观抽屉）；Pi 在后台照常启动，不阻塞即时桌面。
2. 即时桌面上的翻页、拖动、换壁纸、换头像真实生效并保存在本地；Pi 就绪后同步到 `pi.home.state`。
3. 点击 Dock、编程或应用图标立即在原位显示浅色交接面板并展示真实启动状态；Pi 就绪后自动进入
   真实 Pi Home，并执行用户刚才的打开动作。
4. Pi 失败时即时桌面保持可用，以非阻塞提示显示失败信息和重试/复制诊断入口。
5. App 被系统杀进程后重开，先恢复本地持久化的桌面，再由 Pi 接管。

### 1.7 失败与回退

即时桌面自身硬失败（加载错误、资源损坏、渲染进程崩溃）时，Android 回退到原有的加载/故障页流程；3.5 秒未收到 `instantReady` 只记录诊断超时，不销毁或隐藏本地桌面，迟到的 `instantReady` 仍可正常恢复。
Pi 启动失败或异常退出时，即时桌面继续可用；交接面板显示失败短句和重试/复制诊断按钮，不弹敏感日志。
即时桌面保留页内非阻塞失败横幅（`[data-roam-instant-failure]`）。

## 2. 指标口径

Android 分别记录 `instantMs`、`piHomeMs`、`handoffMs`、`codingInputMs`、`codingSendMs`，旧
`totalMs`/`interactiveMs` 仍表示真实 Pi 桌面，不混入即时桌面首帧。匿名启动耗时上报为显式同意制，
数据范围和默认关闭行为见 [startup-metrics/CONTRACT.md](../startup-metrics/CONTRACT.md)。

## 3. 即时桌面 UI（`instant-start/ui/`）

构建产物为 `dist/index.html`（单文件自包含：内联样式、React、Launcher CSS、壁纸/头像资源）和
`dist/manifest.json`。`dist/index.html` 保留 `<!--ROAM_INSTANT_BOOT_SLOT-->`，Android 在提供本地
页面时于该位置注入启动快照。页面无外部网络请求，仅复用 `launcher-ui/src` 的 Launcher 组件与资源，
`source-lock.json` 逐文件锁定 `launcher-ui/src` 的 SHA-256。

### 3.1 Boot 注入（Android → 页面）

Android 在 `<!--ROAM_INSTANT_BOOT_SLOT-->` 处注入惰性模板
`<template id="roam-instant-boot">…JSON…</template>`（页面同步读取后移除），同时兼容
`window.__ROAM_INSTANT_BOOT__` 脚本注入。快照结构：

```json
{
  "schema": 1,
  "desktop": {
    "state": { "schema": 1, "theme": "A", "avatar": "roam", "themeColor": "coast", "wallpaper": {"kind":"preset","id":"coast"}, "pages": [[...16 cells...]] },
    "apps": [ { "id": "pi.coding.app", "title": "编程", "listed": true } ],
    "version": 12,
    "savedAt": 1766812345678,
    "page": 0,
    "pending": false
  },
  "status": { "phase": "BOOTING", "piReady": false, "failed": false, "extractPercent": 0 }
}
```

- `desktop` 可为 `null`（全新安装默认桌面）；`pending:true` 表示本地有尚未同步到 Pi 的编辑。
- `themeColor` 为六种界面主题色枚举之一（`coast`、`jade`、`sakura`、`iris`、`apricot`、`coral`，
  默认 `coast`）；即时层只透传并用于交接面板浅色底，不修改。
- `page` 为 0 起始当前页；恢复时按可见页数 clamp。
- 可选协作字段（Android 本地 origin 使用）：`desktop.wallpaperUrl`（或 `state.wallpaper.sourceUrl`）
  指向同源本地端点（如 `/wallpaper.dataurl`），页面同步读取纯文本 `data:image/`（≤4MB）作为首帧
  壁纸，不注入多 MB HTML；`desktop.echoSnapshot:false` 可跳过未改动的启动快照回写；
  `desktop.lightSnapshots:true` 允许在自定义壁纸未变时使用省略壁纸、带 `omitWallpaper:true` 的轻量
  快照。未提供这些字段时行为与上述完整快照完全一致。
- 本地 `pending` 快照优先于 boot；boot（含 `desktop:null`）优先于本地非 pending 旧快照。

### 3.2 桥（仅即时页面 origin `https://instant.roam.local`）

仅即时 WebView 的主 frame 可访问 `window.__RoamInstantNative`（Android 桥对象同名 `__RoamInstantNative`）：

JS → native（`postMessage(JSON.stringify(msg))`）：

| method | params | 说明 |
| --- | --- | --- |
| `instantReady` | `{source, pending, appIds, wallpaperKind, hasCustomWallpaper}` | 首帧真实绘制完成（2×rAF） |
| `requestOpen` | `{seq, kind:"programming"\|"app", appId, source:"dock"\|"icon", at}` | 用户打开应用/编程 |
| `cancelOpen` | `{seq?}` | 取消交接 |
| `retryPi` / `copyDiagnostic` | `{}` | 重试 Pi / 复制不含敏感信息的诊断 |
| `setIcon` | `{name:"roam"\|"orange"\|"blue"}` | 仅用户明确点选头像且保存后 |
| `pageChanged` | `{page}` | 可选当前页通知 |
| `saveStart` / `saveChunk` / `saveCommit` | 见下 | 分块保存完整桌面快照 |

完整快照按 `saveStart{id,totalChars}` → 若干 `saveChunk{offset,data}`（每片 ≤ 24000 个 UTF-16
码元，偏移连续，不拆代理对）→ `saveCommit{id,totalChars}` 发送；JSON 上限 4.5M 字符，以容纳
≤4MB 的自定义壁纸 data URL。启用 `lightSnapshots` 且自定义壁纸未变时，桥可发送不含壁纸且
`omitWallpaper:true` 的轻量快照（本地 `localStorage` 仍保存完整形状）；Android 保留已有壁纸。

native → JS（`window.__roamInstantReceive(JSON)`）：

- `{event:"status", status:{phase, piReady, failed, extractPercent, message?}}`
- `{event:"retrying"}`
- `{event:"actionTaken", kind, appId}`
- `{event:"handoff", ok:true, version}`：真实 Pi 已接管，清除本地 pending。
- `{event:"failed", detail}`

桥缺失时页面静默降级（本地浏览器测试），不阻塞本地保存。桥消息不暴露路径、URL、日志或密钥。

### 3.3 本地状态

`localStorage["roam.instant.desktop.v1"]` 保存最新桌面快照（`schema:1`、`theme`、`avatar`、
`themeColor`、`wallpaper`、`pages`、`apps`、`version?`、`page`、`savedAt`、`pending`），
`localStorage["roam.instant.pending-open.v1"]` 保存未完成的打开请求。每次本地提交同步写
localStorage 并发送分块快照；`handoff` 后清除 pending。访问外部页面只能看到脱敏后的壁纸
（`custom local image`）。

### 3.4 交接面板

点击 Dock/编程/应用图标后，在同一事件循环内插入 `[data-roam-instant-handoff]`，`data-kind` 为
`coding` 或 `app`、`data-app-id` 为应用 ID。面板为 Dock 原位向上展开的浅色面板，颜色取自当前
`themeColor` 的浅色表面，顶部 28px 圆角；只包含真实图标、应用名、真实状态文案、进度条和按钮，
**不包含输入框、消息气泡或会话列表**，不是聊天界面。

- 取消按钮 `[data-roam-instant-handoff-cancel]` 始终显示；取消时隐藏面板并发送 `cancelOpen`。
- `status.failed` 时显示失败短句、重试 `[data-roam-instant-handoff-retry]` 与复制诊断
  `[data-roam-instant-handoff-copy]`。
- 启动时存在未完成打开请求会恢复面板并重发 `requestOpen`。
- 空闲标记：`html[data-roam-instant-idle="true"|"false"]` 与 `window.__roamInstantIsIdle()`；
  抽屉打开、拖拽/翻页手势、交接面板显示或指针按下时为 `false`。
- 返回键经 `window.RoamHome.handleBack()` 先取消面板/关闭抽屉。

## 4. Native Home 同步面（`native-home/overlay-src/`）

真实 Pi Home 仍是唯一权威数据源（`pi.home.state` thing）。Android 与 Pi 在 App 私有目录
`/root/.roam/` 下通过两个 JSON 文件交换数据；文件失败不影响 Home、会话或 Pi 状态。

### 4.1 Pi → Android 快照 `/root/.roam/instant-desktop.json`

`{schema:1, version, avatar, wallpaper, pages, apps, themeColor, page, appliedSeq, updatedAt,
stateFingerprint}`。Home 首次拿到真实状态及每次状态变化后原子写入（tmp + rename）。`wallpaper`、
`pages`、`avatar` 为未脱敏原值，只用于 App 私有目录内冷启动/比对，绝不进入 prompt、工具响应或
公开 DOM 属性。

### 4.2 Android → Pi 待应用编辑 `/root/.roam/instant-pending.json`

`{schema:1, seq, baseVersion, savedAt, page, changed, state}`。`changed` 是 `avatar`、`wallpaper`、
`pages` 中本次（含未确认累积）实际改动的字段；`state` 带完整规范化桌面值。Android 对比前后本地
状态生成 `changed`，未确认前连续改动取并集，重启不丢。

Native Home 在页面存活期间以约 500ms 的轻量 `stat` 检查文件变化，仅当 `seq > lastAppliedSeq` 时：
以当前 Pi version 为 `expectedVersion`，只更新 `changed` 列出的字段（未列字段保留 Pi 当前值，
例如不覆盖 AI/远端刚改的壁纸）；版本冲突时用最新 version 重试一次。`theme`、`themeColor` 永不由
pending 修改。成功后写新快照（`appliedSeq=seq`、合并后的 `stateFingerprint`），非法/超限/过期文件
安全忽略，不推进 `appliedSeq`。

### 4.3 状态指纹（TS / Java 一致）

只覆盖 `avatar / wallpaper / pages`，不包含 `themeColor`、version 或 apps。算法：UTF-8 字节上的
64 位 FNV-1a（偏移 `0xcbf29ce484222325`，质数 `0x100000001b3`），输出 16 位小写十六进制并保留
前导 0：

```text
wallpaperKey = preset -> "preset:" + id
               custom -> "custom:" + fnv1a64(utf8(dataUrl)) + ":" + (name ?? "")
               theme  -> "theme"
pagesKey = pages.map(p => p.map(c => c == null ? "" : c).join("\u001f")).join("\u001e")
input = "roam-desktop-fingerprint-v1\n" + avatar + "\n" + wallpaperKey + "\n" + pagesKey
```

Home 发布 `data-roam-state-hash` 属性；Android 将其与本地指纹比对作为无闪接管条件。Pi Home
ready 且状态一致后立即切换；接管完成后即时层隐藏。

### 4.4 本地持久层与升级种子

Android 私有目录 `instant/desktop-state.json` 保存 `localSeq`、`appliedSeq`、`lastPiVersion`、
`page`、`themeColor`、`dirty[]`、`state`、`apps`。启动合并顺序：本地状态 + Pi 快照 ack 合并
（`appliedSeq>=localSeq` 采纳 Pi 合并态并保留本地页码）→ 本地 pending → Pi 快照 → 升级种子
→ 默认桌面。升级种子以只读方式从已有 Pi `store.sqlite`（含 WAL）读取最新 `pi.home.state`，
不创建/修改/删除原数据库，种子永不写 pending。

## 5. 隔离与隐私

- 即时页面 origin 固定为 `https://instant.roam.local`，无外部网络请求、无外部脚本/字体/图片资源、
  无 `addJavascriptInterface`；桥仅注入该 origin 主 frame。可选的自定义壁纸本地同源读取只访问该
  origin 内的 `/wallpaper.dataurl` 等受控路径；页面内其他同源跳转/外部导航均被拦截。第三方/本地
  Web 应用页面不注入桥。
- 自定义壁纸的 `dataUrl`、用户名等只保存在应用私有存储与本地渲染中；prompt、公开状态、
  `window.RoamDesktop.getState()` 及诊断中只出现脱敏描述。
- 启动耗时匿名上报默认关闭，用户明确同意后才启用，详见
  [startup-metrics/CONTRACT.md](../startup-metrics/CONTRACT.md)。
