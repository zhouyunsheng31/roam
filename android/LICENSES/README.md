# Roam Pocket 第三方组件与许可清单

本目录保存构建与分发 Roam Pocket 0.2.3 所需的第三方许可文本、PRoot 对应源码与构建/重链接材料。
公开源码树不包含测试签名密钥（`.signing/`）、构建缓存（`.cache/`）或历史交付 APK。

| 组件 | 版本 | 许可 | 位置 / 来源 | 分发义务 |
| --- | --- | --- | --- | --- |
| Pi Roam (`@earendil-works/pi-roam`) | 1.12.0（随后叠加 `native-home` overlay） | MIT（上游 GitHub 仓库 `earendil-works/pi` 为 MIT；npm 包 `package.json` 未写 `license` 字段） | `pi-roam-LICENSE.txt`；`../tools/build_payload.sh` 在构建时从上游固定 URL 下载并校验该文本（SHA-256 `4780a6e9…b283c7`）；payload 内 `/opt/pi-roam/LICENSE` | 保留版权与许可声明；`node_modules` 各包许可文件随 payload 保留；`native-home` 补丁为本项目代码 |
| Node.js | v26.15.1 linux-arm64 | MIT 及内置第三方许可（合并列于 Node 的 LICENSE） | `node-LICENSE.txt`；payload `/opt/node/LICENSE` | 保留 LICENSE |
| PRoot（Operit2 组合） | Termux PRoot v5.1.107.78 + Operit2 补丁，来自 Operit2 v2.0.0-rc.3 官方 Android arm64 APK | **GPL-2.0-or-later**；补丁内 talloc 2.4.3 为 **LGPL-3.0-or-later**；Operit2 仓库整体 **AGPL-3.0** | `proot-COPYING.txt`、`talloc-LICENSE.txt`、`Operit2-LICENSE.txt`、`Operit2-NOTICE.md`、`proot-SOURCES.txt`、`proot-SHA256SUMS.txt`；对应源码/补丁/构建说明 `proot-source/operit2-v2.0.0-rc.3-proot-source.zip`（SHA-256 `7a9338e71ce23444d2401cad17f6c76c3a7d8c3f4008a3effbb45db697626681`）；二进制 `../vendor/proot-operit2-v2.0.0-rc.3-arm64`、`../vendor/proot-loader-operit2-v2.0.0-rc.3-arm64` | 随 APK/源码分发时提供完整对应源码（Termux PRoot 归档、Operit2 补丁、talloc 2.4.3 归档、固定版本构建脚本、重链接说明）、GPL/LGPL/AGPL 文本与可重链接材料；如修改 PRoot/talloc 须同样开源 |
| Ubuntu Base rootfs | 24.04.3 (noble) arm64 | 各软件包各自许可（GPL/LGPL/BSD/MIT 等） | 各包 `/usr/share/doc/*/copyright` 保留在 payload rootfs 内；镜像来自 `cdimage.ubuntu.com/ubuntu-base` | 随 rootfs 保留版权文件；源码通过 Ubuntu 官方源/同一分发渠道提供 |
| libatomic1 | 14-20240412-0ubuntu1 arm64 | GPL-3.0-or-later with GCC Runtime Library Exception | Ubuntu noble `main` 包，copyright 保留在 rootfs 内 | 运行时库例外允许随 App 分发；保留 copyright |
| AndroidX WebKit | 1.12.1 (`androidx.webkit:webkit`) | Apache-2.0 | `androidx-webkit-LICENSE.txt`；dex 内含其 classes | 保留 LICENSE/NOTICE；Apache-2.0 §4 |
| AndroidX Annotation | 1.8.1 (`androidx.annotation:annotation-jvm`) | Apache-2.0 | 仅编译期 classpath，不进入 dex | 不分发二进制 |
| Roam Agent 插件 (`roam.environment`) | 0.2.0 | 本项目代码；`agent/package.json` 声明 `MIT` | `../../agent/`；payload `/opt/roam-extras/plugins/roam.environment/` | 随项目源码分发，保留 `agent/package.json` 的许可声明 |
| Roam Native Home / Launcher UI / 即时桌面 UI / 启动优化 / 独立 Web 插件 | 随 0.2.3 | 本项目代码；根目录暂无整体 LICENSE；`web-app-plugin/package.json` 声明 `UNLICENSED`，其余目录暂无单独许可声明 | `../../native-home/`、`../../launcher-ui/`、`../../instant-start/`、`../../boot-perf/`、`../../hot-apply/`、`../../boot-022/`、`../../boot-023/`、`../../web-app-plugin/` | 复用/再分发前以各组件实际声明与权利人说明为准 |

## 构建期工具（不随 APK 分发）

- Android build-tools r35、platform-34 android.jar、androidx WebKit AAR、annotation jar：由
  `../build.sh` 从 Google 官方地址下载到 `.cache/`。
- 宿主 x86_64 PRoot v5.5.0 静态二进制：由 `../../boot-022`/`../tools/build_payload.sh` 从
  `github.com/proot-me/proot` v5.5.0 release 下载并校验 SHA-256
  `db185300a9daabbce86aca7632d8c7fdc4249f6f153171954013b70c5f491ec0`，仅用于构建期预热缓存
  （GPL-2.0-or-later，源码即上游 tag v5.5.0），不进入 APK/payload。
- Playwright/Chromium、QEMU 等可选验证工具不在本公开树内。

## 分发注意

1. `.signing/` 中的本地测试证书仅用于开发构建，不得作为正式发布签名；正式发布须另建生产密钥。
2. PRoot/talloc 为 GPL/LGPL 软件：对外分发 APK 时必须同时提供本目录 `proot-source/` 中的对应源码、
   许可文本及可重链接材料（或同一分发渠道提供），并保留 Operit2 AGPL-3.0 通知。
3. Pi Roam 上游为 MIT，但 npm 包元数据缺 `license` 字段；分发前建议保留 `pi-roam-LICENSE.txt` 与
   来源说明，或向上游确认。
4. Ubuntu rootfs 内的软件包（bash、coreutils 等）各自保留 copyright；源码通过 Ubuntu 官方源提供。
5. 本源码树未新增或更改本项目自有代码的许可声明；根目录无整体 LICENSE，各组件许可以其自身文件与权利人说明为准。
