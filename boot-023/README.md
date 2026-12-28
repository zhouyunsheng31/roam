# 启动优化 3：快速校验状态 + base pack + 预构建 Worker facets（`apply_opt23.py`）

在 `boot-perf/apply_prewarm.py`、`hot-apply/apply_hot_apply.py` 与 `boot-022/apply_opt.py`
之后、payload ledger/tar 生成之前运行。只写 staging 根（`<staging>/opt/pi-roam` 与
`<staging>/opt/pi-roam-cache`），不修改 `node_modules`、`/opt/pi-roam` 源文件、Android 或发布产物。

## 作用

1. **已验证元数据/哈希状态**（`fast23/state.mjs`）：只有真实读取内容并核对过 SHA-256 后才记录
   `dev:ino:size:mtimeNs:ctimeNs + 内容哈希`；后续启动仅 `lstat`，只有签名一致且记录的已验哈希
   等于缓存期望哈希才命中。任何不一致（同大小编辑、mtime 还原、增删/改名、替换/软链、升级保留
   用户改动）都会重新读取哈希或回退原始校验/重建。
2. **base 输出单文件 pack**：把 boot-022 `base/files/**` 的 443 个输出合成
   `opt/pi-roam-cache/fast23/base.pack`，附完整 manifest 与整包 SHA-256；每次启动一次读取并校验，
   不再逐文件 open+hash。缺失/损坏自动回退 boot-022 loader 或原 `buildBase`。
3. **预构建 Worker facets**：在构建期环境变量 `PI_ROAM_PREWARM_WORKER23=1` 下启动一次 Pi 服务，
   将内置 worker 插件及随包 `roam.environment` 的 facet 写入标准
   `opt/pi-roam-cache/facets/**`；已存在的 server/web facet 条目保持字节不变。用户插件根
   `${HOME}/.pi/roam/plugins` 进入 FacetCache `under`，同样按内容与目录校验失效。
4. **旧 `pi.home.state` 定义兼容**：加 themeColor 前写入的旧 store 在表版本 1 记录了旧 schema 指纹；启动打开 store 前，若 `chord_tables` 中 `pi.home.state-store:pi.home.state` 精确匹配已知旧指纹（列 `413424621c199e39`、表 `3b5274e540b92f3a`），则规范为当前定义指纹（列 `e9d779dc8421f547`、表 `a02d042cb7ca8d77`），保留旧行（缺 themeColor 由读取逻辑按默认值处理）。其他任何指纹不一致仍按 Chord 原规则拒绝。
5. **目录稳定与回退**：记录并校验输入目录摘要；目录新增/删除/改名会强制相关 facet/base 失效重建；
   每个 fast 模块均为动态加载的可选路径，导入失败或校验异常时回退 boot-022/原始逻辑，不阻断原版启动。

## 文件

```text
boot-023/
├── apply_opt23.py          staging 唯一入口（幂等；boot-022 之后运行）
├── modules/state.mjs       签名/哈希状态（guest 运行时状态 ~/.pi/roam/cache/fast23-state.json）
├── modules/base_loader23.mjs  fast base loader（pack + state；失败回退原 loader/buildBase）
└── modules/facet_cache23.mjs   与 Chord 1.12.0 同 key/格式的 FacetCache（state + 目录稳定性）
```

内部基准/正确性脚本与证据不在公开树内；公开构建只使用上述入口与运行模块。

## 调用顺序与参数

```sh
# 由 boot-perf -> hot-apply -> boot-022 成功执行后运行
python3 boot-023/apply_opt23.py \
  --staging-root /path/to/payload_staging_root \
  --summary-out /path/to/apply-opt23.json \
  --proot /path/to/proot-x86_64-static \
  --node /path/to/node-v26.15.1 \
  --host-node-modules /path/to/pi-roam/node_modules
```

`android/tools/build_payload.sh` 会在 boot-022 之后自动调用它（最终 0.2.3 打包流程；正式验包要求
summary 中 `applyOpt23.applied=true`、`worker.skipped=false`）。

参数：

- `--staging-root`（必填）：已完成 boot-022 的 payload staging 根；必须包含 Pi Roam 1.12.0 与
  `opt/pi-roam-cache/base/manifest.json`。
- `--summary-out`：写入 `schema:1` 的 JSON 摘要（`applied`、`mainJs`、`base`、`worker`、`files`、
  `fileCount`、`totalBytes`）。
- `--proot`：宿主 x86_64 PRoot（仅构建期使用，不进入 payload）；默认取 `ROAM_PROOT_X86`，否则
  `ROAM_DL`（默认 `android/.cache/dl`）下的 `proot-x86_64-static`。
- `--node`：Node.js 26.15.1+ 可执行文件；默认取环境变量 `NODE26` / `ROAM_NODE26`，再回退 `node`。
- `--host-node-modules`：宿主 Pi Roam 的 `node_modules` 目录；默认取 `ROAM_HOST_NODE_MODULES`，
  否则 `native-home/runtime/pi-roam-1.12.0/node_modules`。
- `--timeout`：worker prewarm 等待上限（秒，默认 240）；`--no-worker-prewarm` 仅用于调试；
  `--skip-worker-if-present` 默认开启（已存在足够 worker facet 时跳过）。

运行后检查：

- `main.js` 保留全部既有 marker 并新增 `/* pi-roam-fast23-v1 */`，包含
  `fast23/base_loader23.mjs`、`facet-cache-23.mjs`、`PI_ROAM_PREWARM_WORKER23` 注入；
- 生成 `fast23/state.mjs`、`fast23/base_loader23.mjs`、`fast23/manifest.json`、`fast23/base.pack`、
  `facet-cache-23.mjs` 与新增 worker facet JSON；已有 facets 不被改写；
- 构建期不把宿主路径、临时目录或 owner 登录 URL 写入新增缓存条目；
- 全部 JS 输出通过 `node --check`。

## 运行时状态与调试

- 运行时状态文件：guest `~/.pi/roam/cache/fast23-state.json`（用户数据，不在 payload/tar 内）。
- `PI_ROAM_BASE_CACHE_DEBUG=1`：输出 fast23 与原有 `[base-cache]` 调试日志；
  `PI_ROAM_FAST23_TRACE=1`：逐 facet/目录变更追踪；`PI_ROAM_FAST23_STATE=<path>` 可改状态文件位置。
- 首次启动（无状态文件）仍按完整内容验证并建立基线；之后的暖启动仅在元数据签名与期望哈希都一致时
  跳过读取。任何校验失败都回退原始路径，不盲信缓存。
