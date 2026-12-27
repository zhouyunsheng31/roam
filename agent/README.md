# Roam Agent 环境插件（`roam.environment` 0.2.0）

运行在 Pi Roam 1.12.0 上的环境观测插件：每轮模型请求前读取 `$ROAM_RUNTIME_FILE` 指向的
Android / PRoot 真实运行环境快照，把**客观事实**渲染为系统提示词中的 `<roam_environment>` 节；
不添加身份设定、协作规则、行为约束或工作流指令，也不改动 Pi Roam 原有系统提示词、工具与权限实现。

## 行为

- **输入**：`ROAM_RUNTIME_FILE`（未设置时为 `$HOME/.local/state/roam/runtime.json`），UTF-8 JSON，
  上限 64 KiB；由 Android 壳 / 启动器原子写入并保活（建议 `ttlMs: 15000`，至少每 `ttlMs / 2` 刷新）。
- **每轮重读**：按当前真实 Pi `session.id` / `conversation` 注入 `<roam_environment>`，包含白名单字段：
  `session`、`runtime.status/observedAt/ttlMs/platform/phase/proot/cwd/capabilities/permissions/missing`。
- **状态语义**：快照缺失、格式非法、过期（>`ttlMs`）、时间超前 >5 秒、属于其他 session 时，
  只输出对应状态与 `reason`，不显示任何旧字段值；`fresh` 才携带观测字段。
- **字段白名单**：未知字段（`ownerUrl`、`auth`、`apiKey`、`logs`、`wallpaper` 等）一律丢弃；
  文本中的 `<`、`>`、`&` 转义，数据无法闭合标签；不输出会逐轮变化的墙上时钟字段。
- **桌面状态**由原生 `pi.home` 插件（见 `../native-home/`）单独提供 `<roam_desktop_state>` 节与
  `pi__home__state__get/update` 工具；公开 agent 视图与提示词中不含 `theme`，自定义壁纸只显示
  `custom local image`，不暴露 data URL / 文件名。

## 文件

```text
plugin.json   package.json   tsconfig.json   biome.json
plugin.ts     worker.ts      prompt.ts       snapshot.ts
test/         scripts/regression.mjs
```

- `worker.ts`：注册每轮重读的 prompt section。
- `prompt.ts`：固定中性前言、节 key、文本转义与渲染。
- `snapshot.ts`：运行文件读取、TTL / 会话 / 时间校验、白名单归一化。
- `test/*.test.ts`：快照契约、真实 Pi Roam 1.12.0 testServer 系统提示词、真实 fork worker +
  本地 HTTP 捕获 provider 请求、与原版 1.12.0 隔离实例的逐块差异对比。

## 安装

要求 Node.js ≥ 26.15.1 与 `@earendil-works/pi-roam` 1.12.0。

- 作为 Pi Roam 插件安装：`pi-roam plugin install <本目录> --yes`，或把本目录放入 Pi 的
  `plugins/` 目录（例如 `--dir /root/.pi/roam` 时为 `/root/.pi/roam/plugins/roam.environment/`）。
- 原生 Home 运行时（`../native-home/`）已随 Android payload 内置本插件；构建 payload 时会自动
  打包 `agent/`（排除 `node_modules`、`test`、`evidence` 等）。

## 回归测试（可选）

测试只访问 `127.0.0.1` 本地回环，不使用外网账号或真实模型：

```sh
# 先在 ../native-home 执行 ./build.sh 生成 runtime；或安装 devDependencies
cd agent
NODE26=/path/to/node-v26.15.1/bin/node node scripts/regression.mjs
```

`PI_ROAM_ROOT` 可指向包含 `dist/pi-roam.js` 与 `node_modules` 的完整 `@earendil-works/pi-roam`
1.12.0 根目录（默认查找 `agent/node_modules/@earendil-works/pi-roam` 与
`../native-home/runtime/pi-roam-1.12.0`）。测试证据写入 `agent/evidence/`（已被 `.gitignore` 忽略）。
