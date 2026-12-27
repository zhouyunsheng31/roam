# 本地 Web 应用插件（`roam.webapps` 0.1.0，独立安装）

Pi Roam 1.12.0 的独立通用插件：把本机运行的多个 Web 服务（例如 SillyTavern）注册为 Roam 桌面上的
应用入口，为每个应用分配并记住**稳定、独立的本机 origin**（独立回环 IP + 端口），解决端口冲突、
根路径抢占和同名 Cookie 互串。插件只用 Pi 自带 API 与 Node 内建模块，无第三方运行时依赖、无需
`npm install`。

> 该插件不随 Android APK 内置，单独安装即可；Android 壳（`../android/`）已集成对已登记应用
> origin 的识别与独立无 bridge WebView 打开能力。契约见 [ANDROID.md](ANDROID.md)。

## 安装

前置：Pi Roam **1.12.0**（原生/宿主运行时或 Android PRoot 内 `/opt/pi-roam` + `--dir /root/.pi/roam`）。

- 目录安装：`pi-roam plugin install /path/to/web-app-plugin --yes`
- 或把本目录（`plugin.json`、`package.json` 与全部 `.ts/.tsx/.css` 文件）复制到 Pi 插件目录，例如
  `<pi-dir>/plugins/roam-webapps/`（Android 为 `/root/.pi/roam/plugins/roam-webapps/`），再在 Pi
  Plugins 页点 Apply 或运行 `pi-roam apply`。
- 可选打包：`cd web-app-plugin && npm pack`（无需依赖）。

安装后 Roam 桌面出现「本地 Web 应用」（app id `roam.webapps.app`），也可直接访问
`/?app=roam.webapps.app`。

## 使用

1. 打开桌面「本地 Web 应用」，填写：
   - **标识**（小写字母/数字/`-`，如 `tavern`）：稳定地址名；
   - **显示名称**（如 `SillyTavern`）；
   - **上游端口**：上游服务在本机 `127.0.0.1` 监听的端口（如 `8000`）；
   - **身份校验路径 / 标记**（强烈建议）：例如路径 `/`、标记 `SillyTavern`。插件会 GET 该路径，
     要求状态码 2xx/3xx 且响应体包含标记；用于识别「端口被别的服务占用」。
2. 点「注册应用」。插件分配一对**永不复用**的 `127.0.0.x` 回环 IP + 端口（默认端口池
   `18700–18799`），绑定成功后状态变为「可打开」，页面出现普通同页链接。
3. 点击「打开」：
   - 桌面浏览器：新页面顶层导航到应用 origin（first-party，上游路径如 `/api/...` 原样保留）。
   - Android 新 APK：`MainActivity` 校验目标为 `registry.json` 中已登记且 `openable` 的 origin，
     打开独立、无 Pi bridge 的内置 WebView；应用拿不到 Pi 的 token、bridge 或 Cookie 罐。
4. 列表会定时刷新状态；可点「重新检测」、「停用/启用」或「移除」。「移除」把分配记录标为
   `retired` 永久保留，不会把 IP 或端口复用给其它应用。

## 状态文件（`<Pi dataDir>/web-apps/`，Android 为 `/root/.pi/roam/web-apps/`）

| 文件 | 作用 |
| --- | --- |
| `config.json` | 应用注册表与端口池配置，可在 UI 或直接编辑（外部修改约 1 秒自动重载；写入不完整/错误时保留运行中的应用并显示错误）。示例见 `config.example.json`。 |
| `state.json` | 地址账本：每个应用（含已移除 `retired`）的 `host`/`port` 与单调递增的 `nextHostOctet`。重启复用同一地址；损坏时 fail-closed 停止启动应用，绝不重置账本导致 IP 复用。 |
| `registry.json` | 给 Android 宿主读取的原子写快照（版本 1）：`id,title,origin,host,port,state,openable,error`。仅包含已分配地址的应用，`openable` 仅当网关已绑定且上游探测通过。 |
| `../logs/server.log` | Pi/Pi 插件日志，前缀 `[roam.webapps]`。 |

`config.json` 形状：

```json
{
  "version": 1,
  "portMin": 18700,
  "portMax": 18799,
  "probeIntervalMs": 5000,
  "apps": [
    {
      "id": "tavern",
      "title": "SillyTavern",
      "upstream": "http://127.0.0.1:8000",
      "verify": { "path": "/", "contains": "SillyTavern" },
      "enabled": true
    }
  ]
}
```

- `upstream` 只允许本机回环 `http://` 地址（`127.0.0.1`/`localhost`/其它 `127.x`），只接受源地址
  （不带路径/查询/凭据）；不支持 https 上游。
- `verify` 可选：`{ path, contains?, status? }`；不给 `status` 时要求 2xx/3xx。
- 上限 100 个应用；每个应用一个独立 `127.0.0.2`–`127.0.0.254`（最多 253 个，耗尽报错）。

## 隔离与行为细节

- **地址**：每个应用绑定自己的回环 IP（`127.0.0.2`、`127.0.0.3`…）和端口。Cookie 按 host 隔离
  （端口不隔离 Cookie），localStorage / IndexedDB / Service Worker 按 origin 隔离；Pi 自己在
  `127.0.0.1:<piPort>`，应用拿不到 Pi 的 Cookie 或 token。
- **首次分配/重启**：首次在端口池中找空闲且未登记/未被上游占用的端口绑定（遇到 `EADDRINUSE`
  换下一个候选）；成功即写账本。重启严格复用账本中的 host+port；地址被占用时明确报 `port_in_use`，
  不改地址、不转发、`openable=false`，每 5 秒自动重试，占用释放后在该 origin 恢复。移除应用把分配
  标 `retired`，永不复用。
- **上游身份校验**：配置 `verify` 时，启动、每 `probeIntervalMs` 及**每个发往应用的请求之前**
  （HTML、API、上传、WebSocket 升级、Service Worker 更新检查；并发请求合并探测）先 GET
  `verify.path`（最多读 128 KiB，超时 2.5 秒），状态码/标记不符或连不上则返回 503，绝不把请求或
  Cookie 转发给替身。未配置 `verify` 时只检查端口有 HTTP 响应并标 `verified=false`，UI 显示警告。
- **不误连网关端口**：网关只绑定给它的 `127.0.0.x:port` 并要求 `Host` 精确相等（否则 421）。
- **代理兼容**：保留原始路径/查询/方法/请求体；SSE/chunked 流式逐块透传；支持大上传流式转发与
  WebSocket upgrade。改写 `Host`、同源 `Origin`/`Referer` 为上游 origin；去掉 `Set-Cookie` 的
  `Domain=` 让 Cookie 成为当前应用 host 的 host-only Cookie；把指向上游 origin 的绝对 `Location` /
  `Access-Control-Allow-Origin` 改写为应用 origin。不改写响应体文本中的硬编码绝对 URL，不改
  `SameSite` 语义（顶层 first-party）。
- **Cookie 持久性**：带 `Max-Age`/`Expires` 的持久 Cookie 及同 profile 的 localStorage、
  IndexedDB、Service Worker 跨重启保留；仅会话 Cookie（无过期时间）可能随浏览器/WebView 进程重启
  丢失，是否需要重新登录取决于上游应用。
- **Pi 公共路由**：插件不占用 Pi 的 `/api`、`/` 等路由，不提供 `public` 路由；网关只监听
  `127.0.0.x`。插件自身仅增加需 Pi 登录（`person`）的
  `/x/roam.webapps/status|refresh|apps/add|apps/remove|apps/toggle` 供插件页面使用。
- **生命周期**：插件 off / Pi stop 时关闭全部网关与连接并清空 `registry.json`（fail-closed）；
  重新启用后从 `state.json` 恢复同一 host+port 并原子重写 `registry.json`。

## 接入 SillyTavern 示例

1. 保持 SillyTavern 原样监听 `127.0.0.1:8000`，不要改其代码或数据；确认本机可打开
   `http://127.0.0.1:8000/`（页面通常含 `SillyTavern` 标记）。
2. 如曾安装旧的根路径直连/公开代理插件，先停用并移除，避免 `/api/...` 等仍由 Pi 源提供或对公网暴露。
3. 在「本地 Web 应用」填 `id=tavern`、名称 `SillyTavern`、端口 `8000`、校验路径 `/`、标记
   `SillyTavern`，注册并等待「可打开」。
4. 用新地址 `http://127.0.0.x:<port>/` 登录一次；之后 Cookie、localStorage、Service Worker 都在
   自己的回环 IP 罐中，与其它 Web 应用互不串号。

## 验证说明

核心代理/隔离/生命周期测试与证据未包含在本公开源码树中；已发布行为以上述契约与 `ANDROID.md` 为准。
