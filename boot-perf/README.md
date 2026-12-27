# 启动优化 1：预构建 Pi Roam 内置插件 Facet 缓存（`apply_prewarm.py`）

Pi Roam 1.12.0 每次冷启动都会用 esbuild 重新编译全部内置插件 facets（约 40 server + 40 web）。
在 Android 的 PRoot 环境下，逐文件 TS/esbuild 调用会被系统调用拦截放大为明显启动耗时。
本脚本在**打包阶段**（payload staging 根）启用 Chord 自带的 `FacetCache` 并预先构建内置插件的
facet 缓存，随 payload 一起分发，冷启动时按输入内容哈希校验命中，未改动的内置插件无需重编。

## 流程

由 `../android/tools/build_payload.sh` 在最终 `opt/pi-roam` overlay 就位后自动调用：

```sh
python3 boot-perf/apply_prewarm.py \
  --staging-root /path/to/payload_staging_root \
  --proot /path/to/proot-x86_64-static \
  --node /path/to/node-v26.15.1 \
  --host-node-modules /path/to/pi-roam/node_modules
```

脚本只修改 staging：

1. 校验 `opt/pi-roam/package.json` 版本为 `1.12.0`；
2. 对 `opt/pi-roam/dist/main.js` 做幂等单锚点替换，启用
   `new FacetCache({dir: REAL_ROOT+"-cache/facets", under:[REAL_ROOT]})`（`PI_ROAM_FACET_CACHE=1`
   为默认，`0` 可关闭做对照）；
3. 在 x86_64 PRoot 中把 staging 映射到 guest `/opt/pi-roam` 与 `/opt/pi-roam-cache`，用宿主机
   x64 Node + x64 依赖跑一次隔离的 Pi Roam server（临时 `--dir` 数据目录，结束后删除），
   生成 `opt/pi-roam-cache/facets/`；
4. 校验所有缓存条目的输入路径都在 `/opt/pi-roam/` 内，且缓存文件不含宿主临时路径/凭证串。

## 注意

- 预构建使用宿主机 x86_64 Node 26.15.1 与 x64 依赖，只生成跨架构通用的 JS facet 产物；缓存键包含
  guest 路径 `/opt/pi-roam`，与 Android 运行路径一致。
- 未命中、文件改动、缓存损坏或缺失时，运行时 FacetCache 会按内容哈希重编或回退原逻辑，不会使用
  错误缓存；首次会话才构建的 worker facets 不在预热范围内。
- 需要宿主 x86_64 PRoot 二进制（构建脚本自动下载官方 v5.5.0 静态 release 并校验 SHA-256，
  仅用于构建，不进入 APK/payload）。
- 本目录不包含内部基准日志与轨迹（已从公开树移除）。
