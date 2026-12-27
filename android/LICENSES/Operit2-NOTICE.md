# 组件、许可与分发说明

本包是 Operit2 v2.0.0-rc.3 官方 Android arm64 PRoot 运行时的对应源码与构建材料，
用于随内测 APK 履行 GPL / LGPL 源码提供与可重链接义务，不包含预编译二进制或 APK。

## 1. PRoot（Termux fork v5.1.107.78 + Operit2 补丁）

- 上游仓库：https://github.com/termux/proot
- 版本标签：`v5.1.107.78`
- 上游归档：`source/archives/termux-proot-v5.1.107.78.tar.gz`
  - SHA-256：`f3377ba49dcd833370420c34c5081b4c243ecbb85b2a9881a4f4586012599afa`
  - 与 Operit2 `fetch_sources.ps1` 固定值一致
- 补丁：`source/patches/termux-proot-operit-android.patch`
  - SHA-256：`8362ea556bdec0d15442b7a5e0f8e2eb068cfa5e119101e1a07dadacb439b304`
  - 补丁内新增文件头声明：`Licensed under GPL-2.0-or-later, as PRoot.`
- 许可：GPL-2.0-or-later（PRoot 源文件头为 GPL v2 or later；许可全文见 `PRoot-COPYING.txt`）
- 分发义务：随二进制提供完整对应源码（本包）与 GPL 文本；如修改 PRoot，须公开修改后的源码。
  本包已包含上游源码归档、Operit2 补丁、固定版本构建脚本与编译配置。

## 2. talloc 2.4.3

- 上游归档：https://www.samba.org/ftp/talloc/talloc-2.4.3.tar.gz
- 归档文件：`source/archives/talloc-2.4.3.tar.gz`
  - SHA-256：`dc46c40b9f46bb34dd97fe41f548b0e8b247b77a918576733c528e83abd854dd`
  - 与 Operit2 `fetch_sources.ps1` 固定值一致
- 许可：LGPL-3.0-or-later（源文件 `talloc.c` 头部与 `talloc-LICENSE.txt`）
- 链接方式：Operit2 构建脚本将 talloc 编译为静态库 `libtalloc.a` 并链接进 PRoot 可执行文件。
- 分发义务：提供 talloc 完整源码、许可文本及可重链接材料。
  本包提供：talloc 2.4.3 完整源码归档、构建脚本、`build/talloc-config.h`、
  `build/README-BUILD.md` 中的精确编译/链接命令；使用相同 NDK 可重新生成 `talloc.o`/`libtalloc.a`
  并对修改后的 talloc 重新链接 PRoot。
- 注：Termux 的 `libtalloc` 软件包元数据标注 GPL-3.0（该包是 2.6.0），而 talloc 2.4.3
  上游源码 LICENSE 为 LGPL-3.0-or-later；本包按实际源码 LICENSE 与 LGPL 义务处理。

## 3. Operit2 项目

- 仓库：https://github.com/AAswordman/Operit2
- 版本标签：`v2.0.0-rc.3`，标签提交 `f2528334d084e63f43a426f33b63790f0f1dba12`
- 仓库 LICENSE：AGPL-3.0（全文见 `Operit2-LICENSE.txt`）
- 说明：本次复用的是该仓库发布的 PRoot+loader 组件。补丁修改的 PRoot 属于 GPL-2.0-or-later 衍生作品；
  补丁中的 `document.c` 明示 GPL-2.0-or-later；Operit2 仓库整体采用 AGPL-3.0，相关条款请一并保留并复核。

## 4. 未包含的组件

- 预编译 `liboperit_proot.so` / `liboperit_loader.so` 与 APK 不在本包内；
  其 SHA-256、大小与提取位置见 `provenance/release-info.json`。
- Android NDK r29-beta4 未随包分发；获取方式见 `build/fetch_ndk_wsl.sh`（官方 Google URL）。
- BusyBox、Bash、Alpine/Ubuntu rootfs 不参与 PRoot 二进制构建，不在本包内。
