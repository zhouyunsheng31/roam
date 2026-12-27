# 热应用修复：内置插件显式 Apply 与 CLI 失败退出码（`apply_hot_apply.py`）

Pi Roam 1.12.0 发布安装把随包根 `/opt/pi-roam/plugins` 标记为 `installed`。Chord 的
`PluginsComponent` 会缓存首次发现结果，`PluginWatcher` 对 installed 根不监听、不比较内容；
因此修改内置插件源码后执行 `pi-roam apply` 会返回成功、但页面继续使用旧 bundle。另一个相关
问题是 `pi-roam apply` 在编译失败时虽打印诊断，退出码仍为 0 并输出 `applied`。

本脚本在 payload staging 根的 `opt/pi-roam/dist/main.js` 上打两个幂等、锚点校验的补丁
（只作用于 staging，不写运行中的 `/opt/pi-roam` 或依赖）：

1. **`/* pi-roam-hot-apply-v1 */`**：仅在显式完整 Apply 时刷新 installed 根——
   - `PluginWatcher.refreshInstalled(context)`：对运行记录中 installed 根的 facet 输入按 SHA-256 重读，
     内容变化/缺失的内置插件重新 latch 为 dirty；
   - `PluginsComponent.#apply()`：完整 Apply（`which === EVERY_PLUGIN`，不含 targeted `applyOnly`）
     前清空已安装插件列表缓存再 discovery，使新增/删除/改名的内置 facet 也能被发现。
2. **`/* pi-roam-hot-apply-cli-v1 */`**：CLI 在 `stopped` 之外检查 host 失败/未上报构建/reload 失败；
   失败时保留诊断行并以非零退出，末行不再是 `applied`；成功输出保持不变。

## 用法

构建期由 `android/tools/build_payload.sh` 在 prewarm 之后自动调用：

```sh
python3 hot-apply/apply_hot_apply.py --staging-root /path/to/staging --node /path/to/node-v26.15.1
```

- 幂等：二次运行输出 `already-patched`；锚点数量不为 1（上游/overlay 变化）时直接报错退出。
- 与 `boot-perf/apply_prewarm.py` 兼容：不触碰 `pi-roam-facet-cache-v1` 锚点或预建 facet 缓存。
- 验证：可在 staging 上 `node --check opt/pi-roam/dist/main.js`，并在隔离的 Pi Roam 实例中改内置插件
  源文件后运行 `pi-roam apply` 观察新 bundle；本公开树不包含内部测试脚本与证据。
