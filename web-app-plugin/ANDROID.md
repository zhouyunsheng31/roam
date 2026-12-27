# Android 宿主打开契约（插件 ↔ Roam 壳）

Android 壳（`android/src/app/roam/pocket/`）与插件（`web-app-plugin/`）配合，把已登记、可打开的本机
Web 应用作为独立内置 WebView 打开；不把应用放入 Pi 页面的信任域。

## 1. 插件侧保证

- **独立且永不复用的地址**：`state.json` 为每个应用分配 `127.0.0.2`–`127.0.0.254` 之一和
  `18700–18799` 端口池端口，重启复用原 host+port。移除应用标记 `retired` 且地址不再分配
  （Cookie 不区分端口，若复用同 IP 会把旧 Cookie 串给新应用）。同一 `id` 重新加入沿用原分配。
- **仅绑定应用自己的回环 IP**（不绑 `0.0.0.0`），转发到上游 `127.0.0.1:<upstreamPort>`；不挂 Pi
  路由、不设 `public: true`。重启时地址被占用则报 `port_in_use`、不给可点链接，不静默换地址。
- **上游校验/代理**：支持 `verify`（路径 + 状态码/必含文本）；端口无服务 → `upstream_down`，
  状态/标记不符 → `upstream_mismatch`，返回 503 不转发。保留 `/api/...` 等根路径、SSE/chunked
  流式、上传与 WebSocket upgrade；处理 `Location`/`Cookie` 的 host 归属；不做 `SameSite=None`
  改写。
- **原子写 `registry.json`**（版本 1，0600）：Android 侧读取
  `<filesDir>/home/.pi/roam/web-apps/registry.json`（PRoot 内 `/root/.pi/roam` 对应宿主
  `filesDir/home`）。

### registry.json（版本 1）

```json
{
  "version": 1,
  "updatedAt": "2026-12-27T00:00:00.000Z",
  "apps": [
    {
      "id": "tavern",
      "title": "SillyTavern",
      "origin": "http://127.0.0.2:18700",
      "host": "127.0.0.2",
      "port": 18700,
      "state": "ready",
      "openable": true,
      "error": null
    }
  ]
}
```

- `state`: `starting` | `ready` | `error` | `disabled`；`openable === true` 仅当 `state == "ready"`、
  网关绑定成功且上游探测通过。
- 文件缺失、不可读、非法 JSON 或未知版本时宿主视为没有任何可打开应用（fail-closed）。
- 插件仅为 `openable === true` 的应用渲染 `<a href="http://127.0.0.x:port/">` 链接。

## 2. Android 壳已实现的行为

主要源码：`LocalWebPolicy.java`、`LocalWebRegistry.java`、`LocalWebAppView.java`、
`LocalWebScripts.java`、`MainActivity.java`。

1. **Pi 身份边界不变**：`isPiOrigin(uri)` 仅接受 `http://127.0.0.1:<runtimePort>` 或
   `http://localhost:<runtimePort>`；bridge 注入、`handleBridgeMessage`、owner 恢复、sign-in、
   页面错误层、文件选择器与 `canWebGoBack` 仍只认 Pi origin。
2. **只认插件登记**：`LocalWebPolicy.registeredOriginOrNull()` 只接受规范
   `http://127.0.0.{2..254}:{1024..65535}`（无 userinfo、无前导零；拒绝 `127.0.0.1`、`localhost`、
   域名、IPv6 等变体）。`LocalWebRegistry` 严格读取版本 1 的 `registry.json`（≤1 MiB，UTF-8），
   只收 `state=="ready" && openable==true` 且 `origin` 精确匹配（若带 `host`/`port` 也须一致）。
   每次校验重新读文件，不做 mtime 缓存；错误/移除立即生效。
3. **主 WebView 顶层跳转**（`shouldOverrideUrlLoading`）：Pi origin 留在 Pi WebView；已登记且可打开的
   origin 且是当前 Pi 页面主框架跳转时，打开独立全屏 `LocalWebAppView`；其它 http(s) 交系统浏览器；
   其它 scheme 拦截。桥、文件选择、登录恢复等其它路径均不调用 `registeredOriginOrNull()`。
4. **独立应用 WebView**：
   - 无 Pi bridge、无 `addJavascriptInterface`/`addWebMessageListener`、无 `evaluateJavascript`
     注入，不加载 owner/sign-in URL；
   - 放行应用自身 origin 的主框架/子资源、同网关 `ws`/`wss`、`data:`/`blob:`/`about:`；
     其它 `http(s)`（尤其回环/私网地址）与 `file:`/`content:` 子资源拦截；
   - 主框架导航：同 origin 留在应用 WebView；回环/私网地址拦截；外部 http(s) 交系统浏览器；
     其它 scheme 拦截；绝不落回 Pi WebView 或 bridge；
   - 安全基线：JS 与 DOM storage 开、第三方 Cookie 关、file/content 访问关、mixed content 禁止、
     geolocation 关、多窗口/自动弹窗关、权限与文件选择请求拒绝；
   - 错误页/重试/渲染进程崩溃使用应用自己的页面处理；Back 先走应用内历史，栈空关闭 overlay 回到
     保活的 Pi 页面；页面销毁、崩溃、Activity 销毁都会 `destroy()` WebView 并 flush Cookie；
   - overlay 保留在 Pi WebView 之上，关闭后恢复原 Pi 页面状态，不重载桌面/会话。
5. **回环登记文件映射**：`LocalWebRegistry.forAndroidFilesDir(getFilesDir())` 只读
   `filesDir/home/.pi/roam/web-apps/registry.json`，不读 rootfs 内旧副本。

## 3. 安全边界

- 应用入口仅来自「已登记且 ready 的精确 `127.0.0.x:port` origin」；页面里任意应用 URL 不能进入 Pi
  信任域。独立 WebView 无 Pi token/bridge；应用内跳转到 `127.0.0.1:<piPort>` 被应用 WebView 源策略
  拦截。
- 网关是 origin 隔离与便利转发，不是安全沙箱：上游服务仍以运行它的用户权限执行。
- 未在真实 Android 设备上覆盖不同 OEM WebView 对 `127.0.0.x` 回环别名、Service Worker、
  CookieManager 持久化与系统栏安全区的行为；发布前应在真机复核。
