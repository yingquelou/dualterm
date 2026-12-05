# 已知限制与后续计划

## 已知限制

1. **本地模式在无 root 时可用命令很少**：只有 `/system/bin` 里那些（`sh ls cat ps ping ip am pm dumpsys`…），`ls` 的输出格式也不是 GNU 的。需要完整 userland 请用容器模式。
2. **容器不是内核隔离**：共享内核与 `/proc`，没有 cgroup 限额，`nsenter` 之类不可用。真隔离需要更换内核。
3. **`/sdcard` 绑定默认不可完整访问**：Android 11+ 分区存储，完整访问需 `MANAGE_EXTERNAL_STORAGE`，应用内通过菜单「存储权限」申请。
4. **proot 依赖 Termux 的 bionic 构建**：脚本从 Termux 官方源获取，避免自行交叉编译。更换源时需注意 proot 版本与内核 `ptrace` 策略的兼容性（部分 ROM 需要 `PROOT_NO_SECCOMP=1`）。
5. **Docker 后端未经真机验证**：代码路径完整（探测 → 启 dockerd → `docker run -it --net=host`），但没有带 namespace 内核的设备可测，按实验性功能对待。固定 host 网络的取舍见 [containers.md](containers.md#docker-后端为什么不是默认)。
6. **运行时按 ABI 单独准备**：`scripts/fetch-runtime.*` 默认只处理一个 ABI。未准备的 ABI 上容器模式会提示缺运行时；本地模式不受影响。发布流水线会准备三个 ABI。
7. **本地模式的提示符是「当前目录 + `$`」**：`/system/etc/mkshrc` 会在启动时无条件重设 `PS1`，早期版本因此显示成 `:当前目录$`（`:` 来自为空的 `HOSTNAME`）。现在启动环境带 `ENV=/dev/null` 挡住该 rc，提示符为 `${PWD} $`。home 路径 41 字符 + `$ ` 在 42 列屏会折成两行——这是路径长度决定的，不是布局错位；想更短就 `cd` 到浅目录。
8. **软键盘弹出时终端会被压扁**：横屏下输入法本体可占 600dp 以上，`adjustResize` 之后终端只剩两三行；辅助键盘默认再叠 2 行固定区 + 4 行自定义区（菜单「辅助键盘行数」可降到 2 行）。接入物理键盘时不触发。
9. **部分终端协议有意不实现**：`IRM` / `LNM`、`modifyOtherKeys` 与 kitty 键盘协议、OSC 0/2 标题、OSC 8 超链接、Sixel 图片、同步输出 `?2026`、ZWJ emoji 合成序列。取舍理由见 [dev/internals/terminal.md](dev/internals/terminal.md#与-xterm-对表的取舍)，这些程序都会静默降级。OSC 52 的**写**方向已实现（默认关，见 [usage.md](usage.md#程序写剪贴板osc-52)），**读**方向（程序查询剪贴板内容）有意不支持。
10. **软键盘与截图**：终端 `inputType` 曾误用 `TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`，中文输入法因此切安全键盘（`FLAG_SECURE`，截图被拒、键位残缺）。现已改用终端模拟器的标准做法 `TYPE_NULL`（Termux 同款），输入法不会进入密码形态，截图正常。若截图仍被拒，先确认输入法没有切到安全/密码键盘。接外接硬件键盘且输入法界面可见时，文本框类型会临时改成 `TYPE_CLASS_TEXT` 让输入法接管键盘组词（用法与按键归属见 [usage.md](usage.md#中文等输入方案)，代价与判定条件见 [dev/internals/input.md](dev/internals/input.md#外接键盘的输入法接管)）；此时输入法自带的联想/自动纠错会跟着回来，不想要就在菜单「键盘与输入法 → 外接键盘中文输入」选「从不」。**自动档靠 IME inset 判断输入法界面是否可见**——候选栏画在输入法自己窗口（不占 IME inset）的输入法会被判成「不可见」而不接管，这不是缺陷而是盲打防护的必然取舍（见不到候选还组词，拼音会以错词漏进命令行）；请改选「始终」，盲打风险自担。
11. **容器内 `groups` / `id` 报 `cannot find name for group ID 3003` 之类**：proot 只用 `-0` 伪造 uid/gid（假 root），**不伪造补充组列表**——进程真实身份仍是安卓应用的 `u0_aXXX`，宿主补充组 GID 原样继承。实测（M2010J19SC，`/proc/<pid>/status` 的 `Groups` 与容器内 `id` 输出逐一对上）：`3003`(inet)、`9997`(everybody)、`20277`/`50277`（Android 按 appId 生成的 per-app cache/shared 组 = 20000+277 / 50000+277）。Android 自身不维护 `/etc/group`（宿主上是 0 字节空文件，组名编译在 bionic 里），容器发行版的 `/etc/group` 自然也没有这些 GID，glibc 查不到名字就逐条打印。**纯显示层报错，不影响权限判定与文件访问**，可忽略；想让输出干净就在容器 `/etc/group` 补对应 GID 条目（具体数字随设备/appId 变化）。
12. **读屏只覆盖当前视口**：无障碍节点按可见逻辑行生成（软换行已拼接），滚出视口的 scrollback 不在节点里，也没有按词/按字符的粒度与「朗读选区」动作。要读历史先用上滑把目标行滚进视口；复制仍走长按选区。

13. **拉取/导入镜像不保证切出应用后继续**：这两项在应用内是非阻塞的（顶栏下方一行进度，可继续切会话、开菜单），但没有前台服务——切到其它应用或锁屏后，进程可能被系统回收，下载随之中断。中断的镜像目录会在下一次拉取时自动清理，重试即可。何时值得上前台服务、最小实现规格与重评条件见 [dev/decisions/2026-11.md](dev/decisions/2026-11.md) 第十二节。

14. **只能运行与手机同架构的镜像**：手机是 arm64（少数 x86 平板/模拟器是 x86_64），只发布 `linux/amd64` 的镜像（典型如 `linuxdeepin/deepin`）在本机无法运行——不是解析或网络问题，换镜像源也不会改变。这类镜像会在开始下载前就报「该镜像发布的是 linux/amd64，本机是 arm64-v8a（需要 linux/arm64）」；PC 上能拉是因为 PC 本来就是 x86。替代路径：换多架构镜像（`debian` / `ubuntu` / `alpine` 等），或在电脑上 `docker save` 后导入 tar。不引入 qemu 用户态模拟的理由见 [dev/decisions/2026-11.md](dev/decisions/2026-11.md) 第十八节，后续取舍见 [dev/roadmap.md](dev/roadmap.md)。

15. **行宽设成比屏幕宽后，全屏程序也按行宽排版**：终端行宽（菜单「外观 → 终端行宽」）会作为 PTY 宽度报给程序，`vim`、`htop` 这类全屏应用按该宽度布局，屏幕只显示左侧一段，需要左右拖动看右侧。这是「程序排版宽度必须与屏幕模型一致」的必然代价（否则长命令回显会互相覆盖）。看常规全屏应用时切回「跟随屏幕」。另外「不折行」按 **1024 列**存储，超过 1024 列的极端行仍会折行。

## 后续计划

这一节是给用户看的速览。逐项的可行性评估、实现边界与不做/缓做的理由在
[dev/roadmap.md](dev/roadmap.md)（还没做的）与 [dev/decisions/](dev/decisions/)（已经定下的）。

- **已完成**：文本选中与复制（长按选词 + 拖选 + 浮动条）、OSC 52 程序写剪贴板（默认关，实机验证过）、外接硬件键盘中文输入（输入法接管组词 + 双击 Shift 切中英，实机验证过）、折行恢复（按新列数重分割 + 变高回填，实机验证过）、无障碍虚拟节点（按可见逻辑行暴露，读屏与 `uiautomator dump` 可用）、行宽可配与横向视口。
- **缓做**（触发条件出现才重开）：拉取镜像的后台服务、应用菜单 Material 化、root 下的 chroot 快路径、x86 镜像的 QEMU 转译。
- **不做**：终端间直达、Intent 外部调用、rootfs 换 Debian（用「导入镜像」通路替代）、MainActivity 一次性全量拆分；19 项已判不做的完整清单在
  [dev/decisions/2026-11.md](dev/decisions/2026-11.md) 第十一节。
