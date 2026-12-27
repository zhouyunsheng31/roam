# Roam 匿名启动耗时上报（公开数据说明与客户端契约）

Roam 的启动性能统计是**显式同意制、默认关闭**的匿名上报。本仓库只包含客户端与这份公开说明；
统计服务端不在本仓库中分发。Android 客户端实现位于
[`android/src/app/roam/pocket/StartupMetricsClient.java`](../android/src/app/roam/pocket/StartupMetricsClient.java)，
设置界面位于 `native-home/overlay-src/plugins/home/settings-app.tsx`。

## 1. 默认状态与用户控制

- 默认状态为 `unset`：**不发请求、不写事件队列**。仅当前进程内暂存每个指标最新 1 条事件
  （不落盘、进程结束即丢）。
- 公开构建（APK 内 `assets/build-meta.json` 的 `channel` 为 `public`）首次启动会显示一个非模态
  同意卡片；用户明确选择「同意」前不会联网上报。
- 用户同意后：当前进程暂存的本次启动事件会立即入队并后台上传（**不追溯**更早的进程）；此后每次
  启动完成、失败、超时或退出都会自动入队并后台上传，无需手动操作。
- 用户可随时在 Pi 设置 →「自动上报启动耗时」关闭：本地同意状态改为 `denied`，同步清空待上传
  队列并停止后续发送。已经到达服务端并进入匿名聚合的数据无法撤回。
- 队列保存在 App 私有目录 `files/startup-metrics/`：最多 12 条，最多保留 7 天，超限时丢弃最旧
  条目；文件损坏按失败关闭删除。上报在独立 daemon 线程执行，不阻塞启动或界面。

## 2. 上传端点与请求

- 端点：`POST https://154.219.117.27:18796/v1/startup-metrics`
- 仅 HTTPS；连接/读取超时各 4 秒；不跟随重定向；使用系统信任的 TLS 证书。
- 固定请求头：`Content-Type: application/json; charset=utf-8`、`Accept: application/json`、
  `Cache-Control: no-store`、`User-Agent: RoamPocket/<appVersion>`（仅版本号）。无 Cookie、无
  Authorization、无账号/设备/安装标识。
- 请求体不超过 2048 字节；仅包含下节字段。客户端忽略响应正文；`200` 视为成功并删除该条记录，
  `400/404/405/413/415` 等 4xx 丢弃不重试，`408/429/5xx`、网络错误或超时保留队列并在下次重试
  （重试复用同一请求体与随机 nonce）。

## 3. 发送的数据（wire schema v1）

顶层**恰好 8 个键**：

| 字段 | 取值 | 说明 |
| --- | --- | --- |
| `schema` | 整数 `1` | 协议版本 |
| `metric` | `instant` / `pi_home` / `coding_input` / `coding_send` / `startup` | 指标类型 |
| `appVersion` | 如 `0.2.3` | Android `versionName` |
| `versionCode` | 整数 `1..999999` | Android `versionCode` |
| `kind` | `first_install` / `update` / `cold_reuse` / `hot_resume` / `unknown` | 启动类型 |
| `result` | `ok` / `failed` / `timeout` / `stopped` / `incomplete` / `unknown`；`startup` 兼容旧值 `interactive` / `ready` | 结果枚举 |
| `stages` | 固定毫秒整数对象，见下表 | 耗时；未测量为 `-1`，已测量为 `0..3600000` |
| `nonce` | 16 位小写十六进制 | 每次事件随机数，仅用于重试去重 |

各指标 `stages` 固定键（每项必须恰好带齐）：

| `metric` | 含义 | `stages` 键 |
| --- | --- | --- |
| `instant` | 进程启动 → 本地即时桌面首帧可交互 | `instantMs`, `waitedMs` |
| `pi_home` | 进程启动 → 真实 Pi Home 就绪且状态一致 | `piHomeMs`, `handoffMs`, `waitedMs`, `preflightMs`, `extractMs`, `cleanupMs`, `envSyncMs`, `spawnMs`, `httpMs`, `webMs`, `piExtractMs`, `piBackupMs`, `piApplyMs` |
| `coding_input` | 点击编程 → 真实 Coding 输入框可见、可聚焦、可输入 | `codingInputMs`, `waitedMs` |
| `coding_send` | 点击编程 → 真实 Coding 首条可发送条件就绪 | `codingSendMs`, `waitedMs` |
| `startup`（旧兼容） | 进程启动 → 真实 Pi 桌面可交互 | `totalMs`, `preflightMs`, `extractMs`, `cleanupMs`, `envSyncMs`, `spawnMs`, `httpMs`, `webMs`, `interactiveMs`, `piExtractMs`, `piBackupMs`, `piApplyMs` |

`waitedMs` 是从起算点到记录/失败/超时/退出时的等待时间；未达成目标的慢样本也会以
`result=failed/timeout/stopped/incomplete` 记录（目标耗时字段为 `-1`），不会因未就绪而丢失。

## 4. 不收集的数据

**不发送、不保存**：聊天内容、消息、文件、路径、模型配置、API Key/密钥、设备型号、Android 版本、
IP、时间戳、UA、Cookie、账号、安装/设备/用户标识、错误文本或任何自由文本。请求体严格白名单，
多余字段会被服务端以 `400` 拒绝。客户端不发送非白名单字段；服务端不写访问日志、不读取/保存 IP
或请求头。

## 5. 服务端聚合与保留

- 服务端不在本仓库分发；按上述公开约束处理客户端请求：严格白名单校验，仅保留 **14 天按 UTC 日
  聚合**的计数/汇总/固定直方图桶（按 `metric`、`appVersion`、`versionCode`、`kind`、`result`
  分组），不落原始事件、nonce、IP、请求头或单条时间戳序列。
- 重试去重仅使用内存中的 `sha256(nonce)` 短前缀，默认 30 分钟过期，不落盘；重启后极晚的重试
  最多多计 1 次。
- 不提供任何公开查询接口或公开读取汇总的接口；汇总只在服务端本机运行。

## 6. 客户端 API 摘要

```java
public String getConsentState()             // unset | granted | denied
public boolean isConsentGranted()
public boolean needsConsentPrompt()
public boolean setConsent(boolean enabled)  // 同意时转存当前进程暂存事件并触发上传；关闭同步清队列
public int pendingCount()
public void clearPending()
public Future<UploadResult> recordEventAsync(metric, kind, result, stages)
public void recordEventNow(metric, kind, result, stages) // 仅同步写本地队列，不联网
public Future<UploadResult> recordStartupAsync(StartupTrace trace, result)
public Future<UploadResult> flushAsync()
public void close()
```

Android 设置桥（仅受信本机 Pi origin 的主页面可调用）：

- `window.RoamAndroid.getStartupMetricsSettings()` → `{ok, enabled, consent, pending}`
- `window.RoamAndroid.setStartupMetricsConsent(enabled)` → `{ok, enabled, consent, pending}`

页面/状态快照中不会暴露上报端点、响应正文或错误细节。
