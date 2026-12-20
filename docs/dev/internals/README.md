# 实现说明

面向要改这个工程的人。按「改动会落在哪里」分开，每份只讲一个子系统，本文只留全局结构：

| 文档 | 管什么 | 什么时候翻开 |
|---|---|---|
| [terminal.md](terminal.md) | PTY、终端应答、渲染、视口与滚动、文本选区、无障碍、OSC 52、xterm 对表 | 改画法、改滚动/选框手感、加终端序列 |
| [input.md](input.md) | 输入法通路、物理键盘映射、外接键盘接管、辅助键盘语义 | 动手改 `TerminalView` 的 `InputConnection`、键位翻译 |
| [container.md](container.md) | proot 启动、镜像层解包、Android 专属前提、后台策略、后端抽象 | 改容器启动参数、解包、拉取编排 |
| [ui.md](ui.md) | 图标方案、字符与矢量的分工、应用图标三层 | 加图标、改键条/菜单/面板的视觉 |
| [debug.md](debug.md) | 免触屏调试入口与按键注入工装 | 无人值守验证、复现按键 |
| 本文 | 工程结构、依赖方向、工程约定 | 第一次读代码、挪包、加线程 |

用户视角的行为说明在 [usage.md](../../usage.md) 与 [containers.md](../../containers.md)；
「为什么这么做」的取舍在 [decisions/](../decisions/README.md)。本文只讲**现在是怎么做的**。

## 工程结构

```
app/src/main/
├── cpp/
│   ├── CMakeLists.txt
│   └── pty.c                     ← openpty + fork + setsid + TIOCSCTTY + execvp（JNI 符号在 dev.dualterm.term 包下）
├── jniLibs/<abi>/                ← 脚本生成：libproot.so / libproot_loader.so / 依赖库
├── assets/runtime/               ← 脚本生成（仅 WITH_ROOTFS=1 的离线调试）：rootfs-<abi>.pack，默认不进包
├── java/dev/dualterm/
│   ├── MainActivity.java         ← 应用入口：模式 chip、输入设备监听、菜单、会话/容器对话框
│   ├── term/                     ← 终端内核（不依赖容器，可单独复用）
│   │   ├── NativePty.java        ← JNI 声明：forkExec / read / write / setWindowSize / signal
│   │   ├── TermSession.java      ← PTY 会话：读线程 + 1 号线程 waitPid 回收
│   │   ├── TerminalEmulator.java ← VT100/xterm 屏模型（CSI/SGR/滚动区/备用屏/scrollback）
│   │   ├── TerminalView.java     ← 渲染 + 触摸滚动 + 自实现 InputConnection
│   │   ├── LaunchSpec.java       ← 一次会话的启动参数（argv/envp/cwd）
│   │   ├── Shells.java           ← 模式 A：本地 Shell 启动配置（当前 + 命名配置、交互式/自定义命令、工作目录、环境变量）+ /system/bin/sh（含 su 探测）
│   │   └── SessionService.java   ← 前台服务 + 部分唤醒锁，会话存活期间持有
│   ├── container/                ← 容器与镜像（只依赖 term + util）
│   │   ├── ContainerRuntime.java ← 后端抽象
│   │   ├── ProotRuntime.java     ← 模式 B：proot 参数组装（按容器 rootfs）
│   │   ├── DockerRuntime.java    ← 模式 B 备选：su + dockerd（实验）
│   │   ├── StartConfig.java      ← 每容器的启动配置（模式/工作目录/命令/环境变量）
│   │   ├── StartProfiles.java    ← 命名启动配置集合（容器 / 本地各一份，转义行格式 + upsert，CfgTest 覆盖）
│   │   ├── LaunchCommand.java    ← 把启动配置 + 镜像字段翻成 env/命令（纯函数，CfgTest 覆盖）
│   │   ├── ImageConfig.java      ← 镜像的 ENTRYPOINT/CMD/WorkingDir/Env（采集与存取）
│   │   ├── Tz.java               ← 容器时区取值（tzdata 区名 / POSIX 固定偏移）
│   │   ├── Containers.java       ← 镜像/容器注册表、物化复制、pull
│   │   ├── ContainerBootstrap.java← rootfs/proot 落盘、解包、resolv.conf
│   │   ├── TarGzExtractor.java   ← ustar + pax + GNU 长文件名 + 层叠加
│   │   ├── ImageImporter.java    ← docker save / export / OCI 识别与导入
│   │   ├── Ports.java            ← 端口声明解析与存储
│   │   └── Volumes.java          ← 宿主目录绑定（-b host:guest）
│   ├── cli/
│   │   └── DockerCli.java        ← 控制台背后的命令实现：ps/images/run/rm/rmi/pull…
│   ├── ui/
│   │   ├── ConsoleActivity.java  ← 容器管理控制台界面（docker 语法的子集）
│   │   ├── ContainerDialogs.java ← 容器/镜像/绑定目录对话框：装配与后台编排，行为经 Host 回到 Activity
│   │   ├── ContainerSheet.java   ← 容器管理面板：镜像为父、容器为子的可展开列表 + 底部操作栏
│   │   ├── ContainerDetail.java  ← 容器/镜像属性页：全量属性 + 该对象的操作按钮
│   │   ├── StartConfigDialog.java← 启动配置对话框：容器三模式 / 本地两模式 + 命名配置（载入/另存/删除）+ 工作目录 + 环境变量
│   │   ├── BottomPanel.java      ← 贴底弹层容器（替代在 Android 11 上贴顶的 BottomSheetDialog）
│   │   │   （布局：item_image_row 父行 / item_container_row 子行 / child_line 层级竖线）
│   │   ├── KeyBar.java           ← 快速访问栏（键条）：键目录 + 自定义编排 + ⌨/⛶，行为经 Host 回到 Activity
│   │   ├── MenuSheet.java        ← 应用菜单面板：分组层级、按锚点选弹出方向、返回键逐层退
│   │   ├── A11y.java             ← 自绘行的无障碍补丁：把可点 TextView 的节点角色标成 Button
│   │   ├── Icons.java            ← 统一图标方案：尺寸/取色/复合图标（规范见 [ui.md](ui.md)）
│   │   ├── SessionPicker.java    ← 模式 chip 下拉：会话列表 + 一行图标动作（新建本地/新建容器/容器与镜像）
│   │   ├── SoftKeyboard.java     ← 辅助键盘：固定区（编辑键/F 键）+ 可自定义区（步骤序列键）
│   │   ├── StepMode.java         ← 自定义键的单步模式枚举（校验/规范化/字节变换/自动标签集中在此）
│   │   └── KbdLayout.java        ← 键区行数算术（超出上限时自定义区滚动的可见行数）
│   └── util/
│       └── Fs.java               ← ensureDir 之类的小工具
└── res/…
```

依赖方向单向：`ui/cli → container → term → util`，没有反向依赖，也没有跨层回调。根包只保留应用入口 `MainActivity`，因此 `adb am start -n dev.dualterm/.MainActivity` 这个调试入口不会因分包改变。

## 工程约定

- **JNI 接口不手抄**。`NativePty` 的方法签名由 javac `-h` 生成
  `dev_dualterm_term_NativePty.h`（Gradle 的 `JavaCompile.options.headerOutputDirectory`，见
  [`gradle/lifecycle.gradle`](../../../gradle/lifecycle.gradle) 的「JNI 接口」一节），
  `cpp/pty.c` 只 include 这个头、用 `DT_JNI(name)` 拼出同名定义。漏改会被三层拦住：参数类型/
  顺序不符 → 编译错误；符号名写错 → `-Werror=missing-prototypes`；头里有声明而 C 里漏定义
  → `checkReleaseApk` 拿包内 `libptyterm.so` 的 `.dynsym` 对账。所以「改包名要同步改 pty.c」
  这条已经不需要靠人记（取舍与剩余的盲区见 [decisions 第 44 节](../decisions/2026-12.md)）。
- **自定义 View 在布局里写全限定名**（`<dev.dualterm.term.TerminalView>`），挪包同样要改 XML。
- **单元测试跑不了容器**：proot 依赖真机内核特性，验证走「容器内写文件 → 宿主 `run-as` 读」，不要用 logcat 判断输出完整性（高频输出会被 chatty 丢弃）。
- **单线程后台执行器**：所有磁盘与进程操作走 `background`（`dualterm-bg` 单线程），UI 回调经 `postUi` 并检查 `isFinishing`/`isDestroyed`；容器启动带代次号，旧任务的回调直接丢弃。
