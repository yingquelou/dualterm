# 第三方组件声明

本工程（除下列组件外）以 MIT 发布，见 [LICENSE](LICENSE)。

APK 里包含下面几个预编译二进制，放在 `jniLibs/<abi>/`，安装后落在应用的
`nativeLibraryDir`（Android 10+ 只有这里允许 `exec`，见
[docs/dev/internals/README.md](docs/dev/internals/README.md)）。它们不是本工程编译的，按各自的
许可证分发。

| 组件 | 文件 | 用途 | 许可证 | 上游 |
|---|---|---|---|---|
| PRoot | `libproot.so` | 容器模式的路径重定向与假 root | GPL-2.0 | https://github.com/termux/proot |
| PRoot loader | `libproot_loader.so` | PRoot 的静态 ELF 加载器 | GPL-2.0（同 PRoot） | 同上 |
| talloc | `libtalloc2.so` | PRoot 的依赖 | LGPL-3.0 | https://github.com/samba-team/samba（`lib/talloc`） |
| libandroid-shmem | `libandroid-shmem.so` | PRoot 的依赖（Android 无 POSIX 共享内存） | MIT | https://github.com/termux/libandroid-shmem |

许可证版本以上游仓库的 `COPYING` / `COPYING.LESSER` 为准；GPL-2.0 与 LGPL-3.0 的
全文随对应源码提供。

## 来源

`scripts/fetch-runtime.sh`（及 Windows 版 `.ps1`）从 Termux 官方源
`packages.termux.dev` 读取包索引、下载对应的 `.deb` 并解包，只取上面四个文件。
版本随该源滚动，脚本按索引里的 sha256 校验后再解包。

## 对二进制做的改动

只有一处，且是等价改写：AGP 只打包匹配 `lib*.so` 的文件，`libtalloc.so.2` 会被静默
丢弃，所以脚本把 PRoot 的 `DT_NEEDED` 字符串原位改写成 `libtalloc2.so`（更短，NUL
补齐），并把库文件改名。改动与原因记录在
[docs/dev/internals/README.md](docs/dev/internals/README.md)。

改写由 `scripts/fetch-runtime.sh` 完成，脚本本身以 MIT 公开，可复现。

## 源码获取

- 上述上游仓库的对应版本源码；
- 需要与本包二进制完全一致的构建配方（Termux 的 `.deb` 构建脚本）时，请开
  [issue](https://github.com/yingquelou/dualterm/issues)，我们在同一渠道提供。

本工程自带的 `app/src/main/cpp/pty.c`（PTY 桥）是原创代码，随本工程以 MIT 发布，
不属于上表。
