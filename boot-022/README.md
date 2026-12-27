# 启动优化 2：预构建 Web base + 优化 FacetCache + 回环免压缩（`apply_opt.py`）

在 `boot-perf/apply_prewarm.py` 之后、payload 打包之前运行，仅修改 staging 根：

1. **预构建 Web base bundle**：Pi Roam 首个页面请求会重建 Chord web base（esbuild）。
   构建期在 x86_64 PRoot 中以与 Android 相同的 guest 路径（`/opt/pi-roam`、
   `/opt/pi-roam-cache`、cwd `/root`）生成 `opt/pi-roam-cache/base/`（`manifest.json`、`loader.mjs`、
   `files/**`，约 443 个输出 / 13.3 MB）。运行时 `dist/main.js` 通过
   `/* pi-roam-base-cache-v1 */` 先 `import(REAL_ROOT+"-cache/base/loader.mjs")`
   校验输入闭包（文件内容、目录项与类型、symlink realpath、package.json、esbuild、Node 版本/cwd/
   NODE_OPTIONS/execArgv/conditions/platform/prefix/entry 与所有输出字节）；任何不符或异常回退原
   `buildBase()`。
2. **优化 FacetCache**：`opt/pi-roam-cache/facet-cache-opt.mjs` 与 Chord 1.12.0 使用相同 key/格式，
   按校验批次去重文件 lstat/内容读取并内置失效回退；`/* pi-roam-facet-cache-opt-v1 */` 动态加载，
   失败时回退 `@earendil-works/chord/plugins` 的原 `FacetCache`。
3. **回环身份编码**：`/* pi-roam-loopback-identity-v1 */` 让 `provenance.kind === "local"` 的请求以
   `accept-encoding=null` 提供静态资源（WebView 本地回环无需 Brotli 压缩开销）；远程/relayed
   请求保留原压缩逻辑。

## 用法

由 `../android/tools/build_payload.sh` 在 prewarm + hot-apply 后自动调用：

```sh
python3 boot-022/apply_opt.py \
  --staging-root /path/to/payload_staging_root \
  --summary-out /path/to/apply-opt.json \
  --proot /path/to/proot-x86_64-static \
  --node /path/to/node-v26.15.1 \
  --host-node-modules /path/to/pi-roam/node_modules
```

- 脚本要求 staging 含真实 ARM64 `opt/pi-roam/node_modules`（含 `esbuild`），校验阶段不绑定宿主
  node_modules，并用 `base/loader.mjs` 在 guest 布局下实测校验命中后写入 summary。
- 仅追加 `opt/pi-roam-cache/facet-cache-opt.mjs` 与 `opt/pi-roam-cache/base/**` 到 `piUpdate` 计划；
  不修改 `node_modules`，不改 native-home runtime 源。
- 本目录不包含内部基准/探测脚本（`bench.py`、`harness.py` 等已从公开树移除）；
  `base_builder.mjs`、`base_loader.mjs`、`facet_cache_opt.mjs` 为运行/构建必需源码。
