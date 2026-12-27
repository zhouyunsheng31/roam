# 依赖版本、固定输入与校验值
本文件记录构建 Roam Pocket 0.2.4 所需的主要工具与固定下载输入，便于离线核对与供应链复核。
> 0.2.4 为 Android 应用层修复，可直接复用 0.2.3 已验证的 Linux payload
> （`android/dist/payload-0.2.3/`，`payloadVersion=roam-pocket-0.2.3-...`）；不新增下载输入或工具依赖。
## 构建主机工具
| 工具 | 版本要求 / 本树验证版本 | 用途 |
| --- | --- | --- |
| Node.js | `>= 26.15.1`（固定下载 guest 版本 `v26.15.1`） | 构建脚本、Pi Roam 运行、即时桌面 UI 打包、host 测试 |
| npm | 随 Node 26 提供（验证版本 11.21.3） | 首次在 `native-home/.cache/` 安装 Pi Roam 依赖 |
| JDK / javac / keytool / java | JDK 17+（`javac --release 8`） | Android Java 编译与本地测试签名 |
| Python 3 | 3.10+ | payload 打包、ledger 校验、优化脚本 |
| bash, curl, unzip, zip, tar (GNU), gzip, openssl, dpkg-deb, readlink, sha256sum | 系统提供 | 打包/验包 |
| file, readelf, strings (binutils) | 可选 | `verify.sh` 的 ELF/对齐/dex 扫描 |

## 固定下载输入（构建脚本内置URL与SHA-256）
| 输入 | 版本/来源 | 校验与去向 |
| --- | --- | --- |
| Pi Roam npm tarball (`@earendil-works/pi-roam`) | `1.12.0`, `https://registry.npmjs.org/@earendil-works/pi-roam/-/pi-roam-1.12.0.tgz` | SHA-256 `eda59f1b29dae416a39db9d6ce753ef80c1636cb8712a05e5c524ce376de2a41`；解压到 `native-home/runtime/` |
| Pi Roam 上游 LICENSE 文本 | `https://raw.githubusercontent.com/earendil-works/pi/main/LICENSE` | SHA-256 `4780a6e9d4b2213784027092b8f305d49059728495fab1ddb93f3c6fb8b283c7`；写入 payload `/opt/pi-roam/LICENSE` |
| Pi Roam 运行依赖（npm） | 由 npm 解析安装到 `native-home/.cache/pi-roam-1.12.0-deps`（`--omit=dev --omit=peer`）；也可用 `PI_ROAM_NODE_MODULES` 提供已有依赖 | 直接依赖见下表；`instant-start/ui` 构建只读借用其中的 `react` / `react-dom` / `esbuild`，不另下载 |
| Ubuntu Base rootfs | `24.04.3` (noble) arm64，`https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz` | SHA-256 `7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048` |
| Node.js guest runtime | `v26.15.1` linux-arm64，`https://nodejs.org/dist/v26.15.1/node-v26.15.1-linux-arm64.tar.xz` | SHA-256 `47740c479c839dec174bfffccda8207540211c4d33031759fa168472f2fa6420` |
| libatomic1 | `14-20240412-0ubuntu1` arm64，`http://ports.ubuntu.com/ubuntu-ports/pool/main/g/gcc-14/libatomic1_14-20240412-0ubuntu1_arm64.deb` | SHA-256 `017fa4bd88e8ff1cbaf75a26765b8c1255a5cd91d6ce838273bcb64190f15e37` |
| esbuild | `@esbuild/linux-arm64@0.28.2`，`https://registry.npmjs.org/@esbuild/linux-arm64/-/linux-arm64-0.28.2.tgz` | SHA-256 `a96dbfa41d3ef5dbd1ef22b1c10d5187be9267e86093a870f06402a7ec931596` |
| 宿主 x86_64 PRoot（仅构建期） | proot-me/proot `v5.5.0` release `proot`，`https://github.com/proot-me/proot/releases/download/v5.5.0/proot` | SHA-256 `db185300a9daabbce86aca7632d8c7fdc4249f6f153171954013b70c5f491ec0`；不进入 APK |
| Operit2 PRoot/loader | `v2.0.0-rc.3` 官方 APK；随仓库 `android/vendor/` 提供字节 | PRoot SHA-256 `289ced9c7ecad70e7355d400ad94847a7edbcabb8656b4ce640cb7b366ade6bd`；loader `b5a0e987562ebf83e5b04168991f4cadb09c0d1a3604b9d55549a9282497eedf` |
| Operit2 PRoot 源码包 | 随仓库 `android/LICENSES/proot-source/operit2-v2.0.0-rc.3-proot-source.zip` | SHA-256 `7a9338e71ce23444d2401cad17f6c76c3a7d8c3f4008a3effbb45db697626681` |
| Android build-tools | `build-tools_r35_linux.zip`（Google 官方 URL，由 `android/build.sh` 下载） | 提取 aapt2/zipalign/d8/apksigner 到 `.cache/tools/` |
| Android platform | `platform-34-ext7_r03.zip`（Google 官方 URL） | 提取 `android-34/android.jar` |
| AndroidX WebKit | `1.12.1` AAR（Google Maven URL） | 参与 dex 编译 |
| AndroidX Annotation | `annotation-jvm 1.8.1` jar（Google Maven URL） | 仅编译期 |

## Pi Roam 1.12.0 直接依赖（来自包 `package.json`）
| 包 | 版本 |
| --- | --- |
| `@base-ui/react` | `1.9.0` |
| `@codemirror/commands` | `6.11.2` |
| `@codemirror/lang-markdown` | `6.5.3` |
| `@codemirror/language` | `6.13.1` |
| `@codemirror/state` | `6.7.6` |
| `@codemirror/view` | `6.44.3` |
| `@earendil-works/chord` | `1.12.0` |
| `@earendil-works/design-tokens` | `0.2.3` |
| `@earendil-works/elanor-code-themes` | `0.1.1` |
| `@earendil-works/elanor-fonts` | `0.3.0` |
| `@earendil-works/elanor-icons-react` | `0.1.0` |
| `@earendil-works/elanor-markdown` | `0.3.1` |
| `@earendil-works/elanor-react` | `0.3.3` |
| `@earendil-works/pi-ai` | `1.12.0` |
| `@earendil-works/pi-codemode` | `1.12.0` |
| `@earendil-works/pi-durable` | `1.12.0` |
| `@earendil-works/pi-env` | `1.12.0` |
| `@earendil-works/pi-images` | `0.1.1` |
| `@earendil-works/pi-mcp` | `1.12.0` |
| `@earendil-works/pi-schema` | `1.12.0` |
| `@lezer/highlight` | `1.2.5` |
| `@types/react` | `19.2.14` |
| `@types/react-dom` | `19.2.3` |
| `articulated` | `1.4.0` |
| `esbuild` | `0.28.2` |
| `katex` | `0.19.1` |
| `marked` | `18.3.0` |
| `pele` | `1.13.0` |
| `quickjs-wasi` | `3.6.2` |
| `react` | `19.3.0` |
| `react-dom` | `19.3.0` |
| `semver` | `7.8.6` |
| `shiki` | `4.4.3` |
| `ws` | `8.23.2` |

传递依赖由 npm 按各依赖声明的范围解析；如需固定依赖树，请在发布时记录 `native-home/.cache/pi-roam-1.12.0-deps/package-lock.json` 或直接归档对应 `node_modules`（不入本仓库）。

## 即时桌面 UI（`instant-start/ui/`）

- 无额外 npm 下载：`scripts/build.mjs` 只读使用上面安装的 Pi Roam `node_modules` 中的 `react@19.3.0`、`react-dom@19.3.0`、`esbuild@0.28.2`。
- 构建前必须先构建 `native-home/`，或通过 `PI_ROAM_NODE_MODULES` 指向已有依赖目录。
- `instant-start/ui/source-lock.json` 锁定 `launcher-ui/src` 逐文件 SHA-256 与树哈希；当前树哈希为 `be5d8d3d77ca93a61891c7fa3b771c8007eca8bf75bc1a840a6cb7b3e1b2f5e2`。
- 输出 `dist/index.html` 与 `dist/manifest.json` 由 `android/build.sh` 校验后打包进 `assets/instant/`；不提交生成产物。

## 启动优化（boot-023 fast23）

- `boot-023/apply_opt23.py` 只依赖 Python 3 标准库与构建期已有的宿主 x86_64 PRoot、Node 26.15.1、Pi Roam 宿主 `node_modules`（与 boot-022 相同输入），无新增下载。
- 输出新增约 37 文件 / 21 MB 原始（约 4.7 MB gzip：`fast23/base.pack`、manifest、模块、31 个 worker facet 与最终 `main.js`）；运行时状态 `~/.pi/roam/cache/fast23-state.json` 属用户数据，不在 payload 内。
- 宿主 x86_64 PRoot 默认从上游固定 URL 下载并校验 SHA-256 `db185300…f491ec0`；如复用已校验的本机构建缓存，可设置 `ROAM_PROOT_X86` 与 `ROAM_PROOT_X86_SHA` 显式指定其 SHA-256。
- 本机已有 `ROAM_TOOLS`/`ROAM_DL` 缓存时，公开树按只读方式复用（不会向外部缓存写入）；外部 `ROAM_SIGNING_DIR` 同理，不得复制到仓库。

## 匿名启动耗时统计

- Android 客户端仅使用 Android SDK / Java 标准库（HTTPS 默认 `HttpsURLConnection`），无额外第三方库。
- 公开构建的统计端点与数据字段见 [startup-metrics/CONTRACT.md](startup-metrics/CONTRACT.md)；服务端不在本仓库分发。
