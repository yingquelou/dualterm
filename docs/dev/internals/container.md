# 实现说明 · 容器与运行时

容器模式只有一条运行时：PRoot（Docker 后端是实验分支，默认不走）。这一层的
难点不在「跑起来」，而在 Android 不肯给的三样东西——可执行位、硬链接、
命名空间，见下文逐条。

## 容器启动

`ProotRuntime` 拼出的命令行：

```
proot --kill-on-exit --link2symlink -0 -r <rootfs> \
      -b /dev -b /proc -b /sys -b /dev/urandom:/dev/random \
      -b /proc/self/fd:/dev/fd -b <files>/container/home:/root -b /sdcard \
      -w <工作目录> /usr/bin/env -i <环境变量…> <命令…>
```

`-w` 之后的部分由 [`LaunchCommand`](../../../app/src/main/java/dev/dualterm/container/LaunchCommand.java)
组装（纯函数，`tools/CfgTest.java` 覆盖）：

- **环境变量**按「镜像 Env（仅按镜像启动）→ 终端固定项（HOME/SHELL/PATH/TERM/
  COLORTERM/LANG/TZ/DUALTERM_CONTAINER）→ 用户配置」三层排，后者覆盖前者。
  固定项排在镜像之后是刻意的：镜像的 `PATH` 常常只写自己的前缀，盖掉会丢
  `/usr/local/bin`。
- **命令**三种：`<登录shell> -l`（默认）、镜像的 `ENTRYPOINT + CMD`（原样 argv，
  不拆词——shell form 的 CMD 就是一个 argv 项）、`<登录shell> -lc "<自定义命令>"`。
- **时区**：`Tz.forContainer()` 先看 rootfs 有没有 `usr/share/zoneinfo/<区名>`，
  有就给区名（夏令时正确），没有就给 POSIX 固定偏移（东八区 `<UTC+8>-8`，偏移号是
  POSIX 反号）。区名必须套尖括号：`TZ=UTC-8` 在 musl 下时间对但缩写打印成 `UTC`，
  真机实测才看得出来。精简镜像基本都没 tzdata，所以默认走固定偏移。
- 工作目录为空或相对路径一律回落 `/root`：`-w` 传相对路径会相对 proot 自己的
  当前目录解析，结果不可预期。

镜像的 `ENTRYPOINT` / `CMD` / `WorkingDir` / `Env` 落在 `images/<镜像>/config.txt`：
拉取时复用平台闸门已经取回的那份 config blob，导入时读 `manifest.json` 的
`Config`（docker save）或 `config.digest`（OCI）。存的是一份四行文本而不是 JSON，
读回来时不依赖 `org.json`（桌面回归里它是桩）。

同一份文件里还有三项**只展示不执行**的声明：`label`（LABEL，按 key 排序后存——
JSON 对象的顺序不保证，不排序会让同一镜像两次导入的标签顺序不一样）、`exposed`
（ExposedPorts）、`user`。它们在 proot 后端没有可执行的语义（恒 uid 0、无独立网络
栈、无端口映射），所以不进启动参数；但 LABEL 是识别镜像来源 / 版本 / 许可证的唯一
线索，ExposedPorts 在「为什么端口连不上」时第一个被想到，全都不显示只会把人赶去
翻宿主的 config.json。属性页把它们列在「只读」段，每条都写上「本应用不做/恒以…」，
把「声明」与「生效」分开写。

**行尾必须是 LF**。`parse()` 会吃掉每行末尾的 `\r`——CRLF 文件会让 `\r` 粘在
entrypoint 尾巴上，容器启动报 `env: can't execute '/docker-entrypoint.sh': No such
file or directory` 并退 127，报错里看不出任何「行尾符」的线索（真机上排查过一轮）。

`-0` 是假 root（容器内 `uid=0`）；`--link2symlink` 让 `apk` 的硬链接在 SELinux 下也能通过。

登录 shell 按标准语义取自 rootfs 的 `/etc/passwd`（root 条目第 7 字段）：
Debian 是 `/bin/bash`、Alpine 是 `/bin/sh`——发行版自己决定，app 不选。
passwd 缺失、解析不出或该 shell 不在 rootfs 里时回退 `/bin/sh`。

启动预检（`launchSpec`）会先把「rootfs 不完整 / 架构不符 / `/usr/bin/env`
没有可执行位」翻译成带修复指引的中文报错，而不是放给 proot 吐一句英文
`not executable` / SIGBUS。

### 镜像层解包：硬链接兜底与 uutils

app 进程的 `link()` 一律被 **SELinux** 拒绝——不是系统调用缺失（bionic 有
`link(2)`，`Files.createLink` 直通它），也不是存储权限（app 私有目录本就
不需要任何权限）：AOSP sepolicy 对 `untrusted_app`/`priv_app` 域一律
`neverallow file_type:file link`（Android 6 起如此，注释写明理由：installd
无法保证删净被链接的文件、硬链接易被用于安全攻击）。实测同一台设备上
shell 域（`/data/local/tmp`）也被拒——是域级策略而非目录/文件系统问题；
符号链接属 `lnk_file` 类、走另一条权限线，应用可以创建。proot 在 app
进程内跑，容器里 `link()` 同样被拒。此前文档写「部分设备拒绝」是错的，
实为全平台普遍策略（曾误记为 MIUI 特性）。docker 镜像层里的硬链接条目
（type '1'）按「createLink → uutils applet 脚本 → 指向真身的符号链接 →
实体拷贝」兜底：

- 拷贝必须从源恢复可执行位——硬链接条目的 tar 头不带 x 位，丢了它
  proot 报 `'/usr/bin/env' is not executable`；
- **uutils 的 applet 不能走符号链接**：Ubuntu 25.10 起默认 Rust 版 coreutils，
  applet 是 `usr/lib/cargo/bin/coreutils/<名>` 硬链接到 `/usr/bin/coreutils`；
  Ubuntu 打的 `require-utility-to-be-invoked-at-matching-path` 补丁要求
  `/proc/self/exe` 的**文件名**等于 `argv[0]`。符号链接解析后的最终 dentry 是
  `coreutils`，`env`/`ls` 一律被判 `Security violation`（实测 ubuntu:25.10 的
  容器连登录 shell 都起不来）。此时把该条目写成 60 字节脚本
  `#!/bin/sh` + `exec /usr/bin/coreutils "<applet>" "$@"`，用多调用二进制的
  `<名>` 参数分发：零拷贝且能过校验，代价是每次 applet 调用多一个 `/bin/sh`
  （实测 30 次 `ls`：脚本 0.59s vs 直调 0.48s，约 +4ms/次）。没有 `/bin/sh`
  的镜像退回拷贝；
- 其余硬链接（busybox 这类只看 `argv[0]` 的多调用二进制）走指向最终实体的
  符号链接：`busybox:latest` 解包 4.2MB，不再按份复制；
- 实体拷贝是最后手段（盘满等），uutils 全家按份拷贝要 1.2GB
  （`ubuntu:latest` 用脚本方案后落盘 ~116MB）。

### Android 专属前提

以下三条均为实机验证得出的必要条件，任一条不满足都会启动失败：

| 前提 | 不满足时的现象 | 做法 |
|---|---|---|
| proot 必须能被 `exec` | 会话秒退，终端刷出 `无法执行 … Permission denied` 或 `code=127` | 打进 `jniLibs`，重命名为 `libproot.so`，安装后落在 `nativeLibraryDir` |
| `extractNativeLibs` 必须为 true | `nativeLibraryDir` 是空目录（`total 0`），proot 不存在 | `packagingOptions { jniLibs { useLegacyPackaging true } }` |
| rootfs 内的程序需借 proot 的 loader 启动 | proot 已启动但立刻 `status=1` | `PROOT_LOADER=<nativeLibDir>/libproot_loader.so` |

原因是 `targetSdk ≥ 29` 时应用私有数据目录被强制 **noexec**（SELinux `untrusted_app` 对 `app_data_file` 无 execute 权限），`execve` 与 `dlopen` 都会被拒。Termux 可以直接在 `$PREFIX` 里运行，是因为其 `targetSdk` 仍为 28。

此外，AGP 只打包匹配 `lib*.so` 的文件，`libtalloc.so.2` 会被**静默丢弃**（构建成功、运行期缺库）。脚本因此把 proot 的 `DT_NEEDED` 字符串原位改写为 `libtalloc2.so`（更短，NUL 补齐），库文件随之改名。

## 长任务与进度条（2026-11-26）

- `showProgress / updateProgress / hideProgress` 只驱动顶栏下方 `progress_strip`
  一行（`@id/progress_text` + 小号 indeterminate ProgressBar），不再用全屏 scrim；
  拉取 / 导入 / 创建期间菜单、会话、其它 tab 全程可用。
- 全屏 `overlay` 只留给「启动容器」——它需要短暂独占（接上 PTY 再切屏）。
- 拉取与导入走独立执行器 `dualterm-io`（Host `ioLong()`），不占 `background`
  单线程队列：下载/解包期间启动容器、重建容器不再排在后面；两者共用一条线程
  也顺带串行化「同时改镜像注册表」的写操作。`onDestroy`（`isFinishing`）一并
  `shutdownNow`。
- 重入守卫在 `ContainerDialogs.pulling`（tag 集合）：同一镜像重复点拉取只提示不重跑。
  未注册的镜像本来就不出现在列表里，因此不会出现「基于半成品镜像建容器」。
- 拉取 / 导入完成后主动 `ContainerSheet.reloadIfShowing()` + `refreshImageSizesAsync()`：
  面板开着时列表要当场多一行、大小不能停在「…」。（初版漏了这个回调，实测发现
  要重开面板才看得到新镜像。）

## 绑定目录：两级合并

`Volumes` 有全局（`volumes`）与容器专属（`volumes_<名>`）两份，启动时
`Volumes.effective(ctx, name)` 合并：全局在前、专属在后，**同目标路径的全局项被
专属项顶掉并剔除**（proot 后写的 `-b` 覆盖先写的，提前剔除是为了不让日志里出现
两条看起来都在生效的挂载）。合并逻辑是纯函数 `Volumes.merge(global, own)`，
`tools/CfgTest.java` 覆盖。

两个运行时都取 `effective()`：PRoot 把它翻成 `-b`，Docker 后端翻成 `-v`。
控制台 `docker run -v` 写的是**该容器**的专属列表——docker 语义里 `-v` 是单次运行的
挂载，写进全局会让所有容器下次启动都多一条。

宿主路径不存在的那条在启动时被跳过（否则 proot 以 `can't bind` 直接退出），列表里
用 ⚠ 标原因（不存在 / 不是目录 / 应用无权读取）。

## 配置的生效时机

会改变容器进程行为的配置（绑定目录、启动配置、运行时、Root Shell）**保存时不重启
任何会话**，只写进 `util/PendingRestart`：一行一条 `作用域<TAB>标签<TAB>登记时刻`，
作用域是 `local` / `container:*` / `container:<名>`。本地 Shell 的启动配置走同一套
机制，记在 `local` 作用域、标签同样用 `pending_start_config`（显示为
「本地 Shell · 启动配置」）。

- 状态行（`MainActivity.updateStatus`）每次都追加「待应用 N」——这是用户唯一能随时
  看见「我刚改的到底生效没有」的地方；
- 菜单「会话」组顶部出现「应用变更并重启（N 项）」，点开逐条列出，一次重启吃下；
- 应用时只重启**当前模式**的会话：容器模式下应用活动容器的条目与「所有容器」条目，
  本地模式下应用本地条目；属于别的容器的条目留下来（它的会话不在眼前，重启等于暗杀
  用户可能在用的 tab），切过去再应用。

**销账判据：还有没有一个「比登记时刻更早启动」的活会话。** 每个 tab 在**读取配置之前**
记下自己的启动时刻（`Tab.startedAt`；容器 `prepare` 可能跑几秒，期间登记的改动不能
被这条会话误销），会话集合一变（新起 / 退出 / 摘 tab / 回到前台）就调
`MainActivity.resettlePending()`：

| 这个范围下的活会话 | 结论 |
|---|---|
| 有，且都比登记早 | 留着（它读的还是旧配置） |
| 有，且都比登记晚 | 销账（它们读的就是新配置） |
| 一条都没有 | 留着（落盘提醒，跨应用重启有效） |

早先的规则是「新会话一起来就销掉同范围的条目」，只对 `local` 与
`container:<名>` 成立，漏了两类：

- **`container:*` 永远没有「同范围的新会话」**。一个容器都没有时挂了全局绑定，
  再新建容器：挂载已经生效，状态行却一直挂着「待应用 N」；
- **同容器的多 tab**：改完配置再开第二个 tab，后起的那个把条目销掉了，可先起的
  那个仍在用旧配置。

「一条都没有时保留」是刻意的：真机上验收过「改完绑定目录、重启应用，待应用条数
还在（落盘）」——没有会话时它不代表谎报，而是用户还没看到生效的提醒。

**已知取舍**：登记是类别级的，改完又改回原值仍会留到下一次重启（时间判据只知道
「会话早于登记」，不知道两者配置已经一致）。要消掉这一种假提醒，得给每个会话存一份
配置指纹、每次比较逐项配置；代价与收益不成比例，暂不做。删除容器 / 换镜像这类
**配置本身被丢弃**的情况已分别由 `dropScope` / `dropLabel` 处理，不在取舍内。

**配置的存储生命周期跟着容器走**：删除容器时启动配置（`start_cfg_<名>`）、命名启动
配置（`start_cfg_profiles_<名>`）、专属绑定（`volumes_<名>`）、端口（`ports_<名>`）与
作用域为它的待应用条目一并清掉，同名重建不会继承上一轮的设置；换来源镜像会把启动
配置清回默认登录 shell，连带命名配置一起清掉，那条「启动配置待应用」也一并作废
（它描述的已不是现状）。

**命名启动配置**（`container/StartProfiles`）单独存：容器在 `start_cfg_profiles_<名>`、
本地 Shell 在 `local_start_cfg_profiles`，每行 `名称<TAB>配置`，两段按 `StartConfig`
的转义规则处理。当前生效配置仍只存原来的键（`start_cfg_<名>` / `local_start_cfg`），
运行时读的永远只有它——对话框里载入一套命名配置只是填回表单，按保存才写当前键并
登记待应用；同名保存 / 载入后改字段保存按 upsert 更新命名项并保持列表位置。本地
「恢复默认」只清当前键，不删本地命名配置（命名项由列表里的删除管理）。

标签**存的是资源名不是文案**（`pending_volumes` / `pending_start_config` /
`pending_root`）：`pending_start_config` 容器与本地共用，容器条目挂在
`container:<名>` 下、本地挂在 `local` 下，前缀不同。语言切换后状态行与菜单要跟着变，存渲染好的句子就会定格在旧语言。
渲染在 `MainActivity.pendingLabel`，用 `getIdentifier` 还原成资源 id，再按
`本地 Shell · X` / `所有容器 · X` / `<容器> · X` 三条格式拼出来（旧数据里的中文原样仍是
`label`，`getIdentifier` 返回 0 时直接显示原文，不做迁移）。同一个作用域 + 同一个
标签只留一条——连改三次绑定目录，待应用项仍是 1。旧版本的记录没有时刻，`list()`
读入时补成读入时刻（保守的一侧：不会把旧会话误判成新会话）。

删除 / 重建容器是例外：那两个操作本来就要停掉它。

## 属性页的数据来源

`ui/ContainerDetail` 只装配视图，数据全部现读：

| 属性 | 来源 |
|---|---|
| 登录 shell | rootfs 的 `/etc/passwd` → `Containers.loginShellFromPasswd`，并检查该 shell 是否真的在 rootfs 里 |
| 时区 | `Tz.forContainer(rootfs, …)`，就是启动时会注入的那个值 |
| 固定挂载 | `ProotRuntime` 里那几条 `-b` 的字面值（`/root`→容器 home、`/tmp`→全局 tmp、`/dev /proc /sys`、`/sdcard`） |
| 镜像声明的启动命令 / 工作目录 / 环境变量 | `images/<镜像>/config.txt` → `ImageConfig` |
| 镜像标签 / 声明端口 / 声明运行用户 | 同上，`ImageConfig.labels / exposed / user`；只展示不执行，每行都写出「本应用不用它」，标签最多铺 10 行 |
| 架构 | `ImageImporter.detectArch` + `Containers.archProblem`（不一致时把「会 SIGBUS」写出来） |
| 绑定条数 | `Volumes.list(ctx, name)` 与 `Volumes.list(ctx)` 现读，对话框关闭后回写这一行 |
| 来源镜像 | 注册表里的 `image` 字段；可写——点它进「换镜像」，见下节 |

只读 / 可写是按「这个值属不属于用户设定」分的，不是按「能不能改代码实现」：
镜像是只读模板，所以它的「可写」段只写一句事实而不是留空；容器改名要动目录、
注册表与 tab 绑定，属迁移而非字段编辑，暂不做（理由与将来的轻量路线见
[decisions 第 35 节](../decisions/2026-12.md)）；来源镜像可以换——它保留名字与其余
7 个键，只替换 rootfs。

**列表的「运行中 / 已停止」只在两处翻转**：会话起来的成功回调
（`MainActivity.startContainer`）与 `syncContainerRunning`（判该容器已无存活会话）。
两处都顺手 `ContainerDialogs.reloadContainerSheet()`——容器列表是压在属性页下面的另一个
窗口，上面关掉它并不会让它重读一次数据，不刷新就会出现「明明在跑却写着已停止」
（在属性页点「启动并切换」时必现）。

## rootfs 替换：重建与换镜像

「重建」与「换镜像」是同一个操作的两个入口，共用 `RootfsSwap`：

| 入口 | 换成什么 | 保留 | 清掉 |
|---|---|---|---|
| 重建容器（菜单） | 原镜像的干净副本 | `/root`、绑定、启动配置、端口 | rootfs 内的一切 |
| 换来源镜像（属性页「来源镜像」） | 另一个镜像 | `/root`、绑定、端口、名字 | rootfs 内的一切，**外加启动配置** |

顺序是**先建后换**：新内容落在 `rootfs.new` → 校验 `isRootfs` → `Fill`（写 DNS、
建 `/root /tmp /dev /proc /sys /var/run`）→ 旧的 rename 成 `rootfs.old` → 新的
rename 成 `rootfs` → 删旧的。两次 rename 之间 rootfs 会短暂不存在，
`ensureBootstrap` 每次启动调 `RootfsSwap.recover` 兜底（先扶正 new，再回滚 old）。

几条容易踩的：

- **不能先删后建**。重新物化是最费空间的操作，中途 ENOSPC 或被系统杀掉就只剩一个
  没有 rootfs 的壳；先建后换失败时旧内容原样无损。
- **不能删整个容器目录**。`home/`（挂到 `/root`）与 `rootfs` 是兄弟目录，删父目录就
  把工作目录一起删了，而它在 app 私有空间，用户拿不回来。
- **`copyTree` 对不存在的源是静默 return 的**（它要容忍 rootfs 内的绝对断链），所以
  必须用 `isRootfs` 兜一道完整性校验，否则「镜像目录没了」会静默换上一块空盘。
- **运行中拒绝**。目录被换掉后，运行中 proot 的 fd 仍指向旧 inode，新建文件写进一个
  已无路径的目录——看着在跑，数据写丢。判断放两处：属性页点「修改 ›」时先拦（别让
  用户读完一屏损失清单才被告知不行），`Containers.reimage` 里再拦一次（后台线程跑到
  那里时状态可能已经变了）。
- 换镜像要清启动配置：旧命令在新镜像里可能不存在；登录 shell 由新镜像的
  `/etc/passwd` 重新推。

这个类之所以独立成 `RootfsSwap`（而不是塞进 `Containers`）：它是纯文件操作、不碰
Context，桌面回归能直接测「成功替换 / 源缺失回滚 / 扶正 / 回滚 / 残留清理」五种形态。

## 容器内为什么不提供 docker 命令

曾试过在每个容器的 `/usr/local/bin/docker` 放转发脚本，靠绑定目录加文件信箱把
命令转发给 App。能运行，但代价不划算：

- 与镜像自带的真 `docker` 同名冲突，`apk add docker` 会顶掉入口，之后行为不可控；
- 需要维护一条跨 proot 的 IPC（请求/响应文件、轮询、超时）；
- 要支持「只让某一个终端能管理」，还得引入「管理终端」概念并与 UI 同步会话状态。

现行方案：管理动作在 App 进程内直接调用 `Containers` / `DockerCli`，没有 IPC、
没有同名冲突、没有会话状态的双向同步。控制台只做增删查（`run` 只创建容器，
不切换终端）；「启动 / 停止 / 进入容器」属于终端会话，由 UI 负责，数据流保持单向。
用户视角的行为说明见 [containers.md](../../containers.md#容器内没有-docker-命令)。

## Docker 后端抽象

后端抽象 `ContainerRuntime`，两个实现：

1. `ProotRuntime`（默认）：纯用户态，验证过的路线。
2. `DockerRuntime`（实验）：探测 `su` → 探测 `dockerd` → 启动 `dockerd` →
   `docker run -it --net=host`。探测失败会明确报错并提示切回 PRoot，不会假装可用。

固定 host 网络是刻意的选择：手机内核常常没有 iptables nat 表，bridge 模式下
容器能起来但两头都不通；host 模式复用宿主网络栈，端口语义与 PRoot 后端一致，
代价是端口冲突直接 `EADDRINUSE`。
用户视角的说明见 [containers.md](../../containers.md#docker-后端为什么不是默认)。

## 镜像任务：串行、可取消、跨界面

拉取与导入统一由 `container/ImageTasks` 管理（进程级单例，daemon 工作线程）：

- `Request`：`pull(tag)`、`importArchive(file, hint)`（控制台直接读用户文件，
  不动它）、`importCached(file, hint)`（UI 先复制到缓存，成功后删）。
- `State`：`id / request / title / message / phase`，phase 为
  `RUNNING / CANCELLING / DONE / FAILED / CANCELLED`。观察者只在主线程收到快照，
  加入时立即补发一次当前状态，所以 Activity 重建、控制台后打开都能接上。
- 串行：`start` 在已有任务时返回 false，调用方问「取消现有并开始新的 / 保留现有」；
  `replace` 把新请求挂成 `pending`，旧任务进入终态后自动接棒，不用轮询。
  同一 `Request` 重复发起由 `sameAs` 判重，不弹无意义的选择。
- 取消：`TaskCancel` 有协作标志 + 当前 `HttpURLConnection`。`cancel()` 置标志并
  `disconnect()`，把阻塞在 socket read 上的线程叫醒；`RegistryPuller` 的 blob/文本
  读取、Alpine CDN 下载、`TarGzExtractor` 的条目循环与文件拷贝都定期 `check()`。
- 重试：`last` 保留最后一个 `Request`；`retry()` 重新走 `begin()`，清掉上一次的
  取消标志。导入失败/取消时缓存 tar 保留；关闭失败任务时才删。
- 控制台：`docker pull / load / import` 走 `runBlocking`，与 UI 任务共用串行槽位；
  已有任务时打印 busy 文案而不是并行执行。

三个界面的任务行（主窗口 `image_task_strip`、容器面板 `sheet_task_row`、控制台
`console_task_row`）都只是观察者，不持有任务状态；这样进度、取消、重试不会各写一套。
任务线程独立于 Activity，但没有前台服务：进程被系统回收时任务照样会断。

## 相关

- 用户视角的容器操作：[containers.md](../../containers.md)
- 镜像拉取的设计与错误分类：[pull-registry.md](../pull-registry.md)
- 前端界面（面板、属性页）：[ui.md](ui.md)
