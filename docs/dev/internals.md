# 实现说明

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
│   │   ├── Shells.java           ← 模式 A：/system/bin/sh（含 su 探测）
│   │   └── SessionService.java   ← 前台服务 + 部分唤醒锁，会话存活期间持有
│   ├── container/                ← 容器与镜像（只依赖 term + util）
│   │   ├── ContainerRuntime.java ← 后端抽象
│   │   ├── ProotRuntime.java     ← 模式 B：proot 参数组装（按容器 rootfs）
│   │   ├── DockerRuntime.java    ← 模式 B 备选：su + dockerd（实验）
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
│   │   ├── BottomPanel.java      ← 贴底弹层容器（替代在 Android 11 上贴顶的 BottomSheetDialog）
│   │   │   （布局：item_image_row 父行 / item_container_row 子行 / child_line 层级竖线）
│   │   ├── KeyBar.java           ← 快速访问栏（键条）：键目录 + 自定义编排 + ⌨/⛶，行为经 Host 回到 Activity
│   │   ├── MenuSheet.java        ← 应用菜单面板：分组层级、按锚点选弹出方向、返回键逐层退
│   │   ├── A11y.java             ← 自绘行的无障碍补丁：把可点 TextView 的节点角色标成 Button
│   │   ├── Icons.java            ← 统一图标方案：尺寸/取色/复合图标（规范见下文「图标方案」）
│   │   ├── SessionPicker.java    ← 模式 chip 下拉：会话列表 + 一行图标动作（新建本地/新建容器/容器与镜像）
│   │   ├── SoftKeyboard.java     ← 辅助键盘：固定区（编辑键/F 键）+ 可自定义区（步骤序列键）
│   │   ├── StepMode.java         ← 自定义键的单步模式枚举（校验/规范化/字节变换/自动标签集中在此）
│   │   └── KbdLayout.java        ← 键区行数算术（超出上限时自定义区滚动的可见行数）
│   └── util/
│       └── Fs.java               ← ensureDir 之类的小工具
└── res/…
```

依赖方向单向：`ui/cli → container → term → util`，没有反向依赖，也没有跨层回调。根包只保留应用入口 `MainActivity`，因此 `adb am start -n dev.dualterm/.MainActivity` 这个调试入口不会因分包改变。

## PTY

`openpty()` 拿一对 master/slave → `fork` → 子进程 `setsid` 加 `ioctl(TIOCSCTTY)` 抢到控制终端 → `dup2` 到 0/1/2 → `execvp`。父进程只保留 master fd，读线程阻塞在 `read()` 上。

`vi`、`top`、`less`、Tab 补全、`Ctrl-C` 能正常工作，原因就在这里；用 `Runtime.exec` 加管道做不到。

窗口尺寸由 `onSizeChanged` 算出行列后 `ioctl(TIOCSWINSZ)`，否则全屏 TUI 会按 80x24 绘制。

**提示符的坑**：`Shells.localEnv` 里设了 `PS1`，但 Android 的 mksh 启动时会读
`/system/etc/mkshrc`，那文件无条件重设 `PS1`（`${|…}$HOSTNAME:${PWD:-?} ${PS1} `），
我们设的值被覆盖成空 `HOSTNAME` 开头的 `:/data/…`。修法是 `ENV=/dev/null` 挡住 rc，
并把 `PS1` 换成 mksh 认的写法 `${PWD:-?} $ `——mksh 的 PS1 只展开 `!` 和 `$`，
bash 风格的 `\w` / `\$` 会原样打出来。

## 终端应答

只画屏不够，`TerminalEmulator` 还要回应三类查询，否则对端会一直等待：

| 查询 | 应答 | 不回应的后果 |
|---|---|---|
| `CSI 6n`（DSR，问光标位置） | `CSI <行>;<列> R` | gh / fzf / survey 卡在第一个提示上 |
| `CSI c`（DA，问设备属性） | `CSI ?62;22c` | 少数程序降级成 7bit 模式或不渲染 |
| `OSC 10/11/12/4;?`（问颜色） | `OSC 11;rgb:…` 等 | 深浅色判断失败，配色错乱并可能等待超时 |

典型症状：`gh auth login` 走到确认提示时按键无反应——程序尚未开始读按键，它在等光标位置报告。部分程序（含 gh）会用 `ESC[999;999f` 加 `CSI 6n` 反测终端尺寸，因此 CPR 必须按当前屏幕行列**钳制**后再回复。

应答不写在解析路径里：`TermSession` 先把应答攒进缓冲区，等 `append()` 退出、离开仿真器锁之后再写回 PTY，否则子进程一时不读就会把读线程锁死。

## 渲染

把同色同属性的连续单元格合成一次 `drawText`，而不是每格一次。宽字符（CJK）占两格，第二格用码点 0 占位。

**只画可视窗口**：`drawLine` 遍历 `[xOffset, xOffset + gridCols + 1)` 而不是
`[0, contentCols)`。行宽可以远大于屏幕（不折行 1024 列），画整行等于每行让 Skia
排版一千个字再被 `clipRect` 裁掉，真机一帧 13.3ms；只画窗口后 1.65ms，再把每帧
重复的状态改动集中到绘制之前（见下段「一帧分三段」），降到 1.29ms（数据见
`docs/dev/performance.md`）。窗口起点落在宽字符的占位尾格（码点 0）上时退一格，
从字符头开始画，否则左边会缺半个字。

宽字符必须**单独绘制**：把一个宽字形与它后面的字符塞进同一次 `drawText`，字体会自行撑开两倍宽度，后续字符整体右移一格，中文内容在 vim 里会越往右越歪。

整帧绘制与光标绘制都在 `synchronized (emulator)` 内完成，避免读到被 `append` 改到一半的屏幕状态。内容指纹（读屏用）也在同一把锁里算，但**只在读屏开启时**算、
并且只算到内容右缘——关着的时候每帧对 1024 格做一次 `hash*31` 纯属白烧。

**一帧分三段**（`onDraw`）：`syncViewport()` → 内容层 → `drawOverlays()`。

- `syncViewport()` 把「会改状态」的事一次做完：`anchorToContent`（后台输出不推走视口）、
  `followCursorX`（光标横向跟随）、`updateVisibleContentRight`（横向上限）、
  `clampXOffset`。以前这些散在绘制循环里，画到一半才把 `xOffset` 夹小，只能整帧画完
  再 `postInvalidateOnAnimation()` 补一帧；现在绘制阶段纯读状态，不需要补帧。
- 内容层在锁内，`clipRect` 到网格区、`translate` 到 `xOffset` 对应列，逐行 `drawLine`，
  光标与选区高亮也在这一层。`canvas.restore()` 之后才进覆盖层。
- 覆盖层（选区手柄、浮动条、上滚胶囊）在锁外，坐标就是屏幕坐标，用**独立的
  `uiPaint`**；`textPaint` 只服务网格字符。共用一支画笔时装饰层要临时改字号/颜色，
  靠每处「画完手工恢复」，漏一处就串味（改字号后整屏文字集体变小就是这么来的）。

另外两个细节：`setTextStyle(color, bold, underline, strike)` 记住上次真正设下去的值，
变了才调 Paint setter（彩色输出时一行几十段同色文本，原来每段都刷一遍 Skia 的字形
缓存键）；列坐标走 `colX[]` 整数边界表（`computeGrid` 重建），相邻背景段共用同一个
整数边界，字宽带小数也不会漏 1px 竖缝，`clipRect`/`translate` 同口径取整后最右一列
不缺半像素。

## 视口与滚动

`scrollOffset` 是**距底部的行数**（0 = 跟随底部）。视口行 → 全局行的换算与选区共用
同一条公式：`global = evictedRows + scrollbackCount + row − scrollOffset`。

- **锚点是绝对行号**：`getViewportAnchor()` 记录 `evictedRows + scrollbackCount −
  scrollOffset`；`MainActivity.Tab.viewportAnchor` 在 `onStop` / `onDestroy` / 切换标签前
  记下，`attach()` 里 `setSession` 之后恢复。存相对偏移会在 Activity 重建期间的后台输出上
  漂移，绝对行号不会。
- **后台输出不推走视口**：`anchorToContent()` 在 `onDraw` 的 emulator 锁内按「总行数增量」
  补偿 offset，只在 `scrollOffset > 0` 时生效；停在底部（0）继续跟新输出。实测 8 秒后台
  输出原会推走 116 行，补偿后为 0。
- **惯性**：`VelocityTracker` + `Scroller`，速度上限 8000、低于 180 不算 fling，
  `FLING_SCALE = 0.25` 把像素速度换算成行速度；`ACTION_DOWN` 立即 `abortFling()`，
  每帧按当前 `scrollbackCount` 重新夹紧，避免 scrollback 裁剪后越界。会话重建
  （`setSession`）时 `scrollOffset = 0`、`lastTotalLines = -1`。
- **横向视口**：`xOffset`（列）与 `scrollOffset` 并列。绘制时在 `onDraw` 里对内容区
  做一次 `clipRect` + `translate(-xOffset*cellWidth)`，行、背景色块、选区、光标一起
  平移——逐处加偏移会漏，宽字符与 run 拆分的坐标都在 `drawLine` 内部算。上限按
  **当前屏幕里最宽的行**（`visibleContentRight`，在 `syncViewport` 里统计；内容宽等于
  可视宽时直接跳过，默认「跟随屏幕」等于不花钱）而不是存储宽：1024 列存储下，内容只有
  几十列时按存储宽算能一路拖进纯空白区，用户会以为内容丢了。拖动与 fling 都是二维的
  （X/Y 同时推进），手指左滑 = 看右侧。
- **光标横向跟随与手势让位**：`followCursorX` 只在「看最新输出（`scrollOffset == 0`）
  + 光标列变了 + 不在拖动/惯性中」时改 `xOffset`，把光标拉回可视区；不然长行输入是盲打。
  手势期间必须让位（拖动与 fling 都在写 `xOffset`，两边一起改会互相打架），所以拖动/惯性
  **结束的那一刻**用 `syncFollowBaseline()` 把跟随基准同步成当前光标列：既不在用户刚拖完时
  把视口拽回去，又保证下一次按键（列变了）立刻跟回来。`dragging` 必须在 `ACTION_UP` /
  `ACTION_CANCEL` 清掉——漏清会让跟随逻辑一直以为还在拖动，实测表现是「拖到行尾看一眼，
  接着打字，字符全落在屏幕外，直到再点一下屏幕才跳回来」。
- **行宽（内容列宽）**：`contentCols` 是 emulator 的 `cols`，可以大于可视列数 `gridCols`。PTY 报的宽度也是 `contentCols`——实测让 PTY 报屏幕宽而模型按 1024 存，
  shell 的 readline 会按屏幕宽换行重绘（CR 回行首），而模型不在那里折行，长命令就
  在同一行内互相覆盖。代价是全屏程序（vim）也按行宽排版，所以「跟随屏幕」仍是默认。
- **短行与内存**：宽存储下 scrollback 每行固定 1024 列就是 16KB（3000 行 48MB）。
  列宽超过 256 时，行进 scrollback 前裁成「到最后一个可见格」的短行（`Line.text.length`
  可以小于 `cols`），行池上限也从 `maxScrollback` 收到 `rows*4`；行被拉回屏幕
  （`resizeHeight` 的 pull、reflow 上屏）时用 `widen()` 补满宽，因为屏幕行是写入目标。
- **resize 去抖**：`onSizeChanged` 只更新可视网格，`postDelayed(80ms)` 后再下发一次
  `session.resize`，键盘/分屏的连续尺寸变化被合并。下发之后必须自己 `invalidate()`：
  那时视图尺寸已经稳定，不会再由布局触发重绘，否则变矮时画面停在旧行上（行数少了，
  看到的还是原来那几行，实测就是这么暴露的）。

## 文本选区

长按即按词选中（词内抖动保持整词）→ 拖动扩展 → 浮动条（复制/全选/取消），
边界与取舍见 roadmap.md 第一节，这里只记实现上不显然的几件事：

- **锚点是全局行号**（= `evictedRows` + scrollback 内行数 + 屏幕行），不是屏幕行。
  `pushScrollback` 与 `clearScreen` 都推进 `evictedRows`，全局行号空间只增不减，
  新输出把历史挤出 scrollback 时选区不漂移、被逐出部分自动裁掉。
  视口行 → 全局行的换算：`global = evictedRows + scrollbackCount + row − scrollOffset`，
  取文本（`getSelectionText`）与画高亮共用这个公式（同持 emulator 锁，无撕裂）。
- **`TerminalEmulator` 保持纯 Java**：`getSelectionText` 做软换行拼行、行尾填充
  剥除（复用 `isTrailingPadding`）、宽字符尾格收拢；`wordSelectionAt` 做长按选词的
  词边界扫描（空白 / 标点 / 宽字符逐字，跨软换行）。两者共 **EmuTest 36→52 用例**覆盖。
- **长按选词的词锁**：`startSelectionAt` 选中整词后置 `selWordLocked`；`extendSelectionTo`
  在触点仍落于词内时不动选区（真实手指按下必抖，若 MOVE 一律改活动端，整词会
  塌成一个字符），拖出词外才清锁、回到按字符扩展。
- **端点增减**（xterm extend-selection）：`startSelectionAt` 在已有选区（`selActive`）
  时把锚移到离触点更远的选区端点（全局行距为主、同行比列），拖动即挪最近的端点——
  扩大与缩小是同一手势。硬件键盘 Shift+按下同走此入口（鼠标上报模式的 shift override
  与普通模式共用分支）。粘贴落地（`doPaste`）补齐「写 PTY 弃选区」，原先只有
  `sendText` 有这条规则。
- **手势优先级链**（`onTouchEvent`，自上而下）：浮动条命中 → 回到底部胶囊 →
  捏合 → 鼠标上报（Shift 直通例外）→ 选区扩展/本地滚动。选区在鼠标上报之后，
  维持「程序优先」；单击在选区存在时清选区不弹键盘，选中态下任何写 PTY 的
  输入弃选区（xterm key press discards selection）。
- **端点手柄**：`updateHandlePositions()` 每帧算两个手柄的屏幕坐标（挂在选区首行上方、
  末行下方）；`hitsHandle()` 按命中半径（默认 22dp）判断，命中后
  `beginHandleDrag()` 进入手柄拖拽态，触点先抬高「杆长 + 圆头半径」再取格——不抬高
  就会选中手柄自己遮住的那一格。`clearSelection()`、`ACTION_CANCEL`、`ACTION_UP`
  都重置 `handleDrag`。三围由 `setHandleMetrics(stem, radius, touch)` 注入（范围夹紧
  4–40 / 3–24 / 16–48dp），宿主从 prefs `handle_stem_dp` 等读盘、菜单「外观 →
  选区手柄」写入——指腹触屏时指甲会遮住圆头，长度因人而异。
- **浮动条跟随**：`drawSelectionBar` 优先贴在选区上方（预留手柄空间），`top < dp(4)`
  时翻到 `selBottom + handleSpace`，水平按选区中点居中并夹在屏内。原实现固定顶部，
  长选区时会盖住选中的内容。

## 无障碍

`TerminalView.getAccessibilityNodeProvider()` 返回 `RowNodeProvider`，把**当前视口**按
可见逻辑行暴露成只读虚拟节点：

- 节点文本走 `TerminalEmulator.getLogicalLineText()`：软换行续行拼回一个逻辑行，
  续行行尾空格是真实内容、只在逻辑行末行剥除（与选区取文本同一口径）；
  `isWrappedContinuation()` 标记续行，节点只发逻辑行首行；
- 空白行不建节点；节点只支持无障碍焦点动作，没有点击/编辑/文本动作，触摸探索
  只朗读文本（双击不会进编辑）；
- 内容变化发 `TYPE_WINDOW_CONTENT_CHANGED`，节流 300ms（`A11Y_NOTIFY_MS`），
  通知在锁外发，不阻塞会话读线程；
- `uiautomator dump` 与读屏共用这一份节点，测试口径见 manual-test E0/E13；
  逻辑行拼接的纯函数在 EmuTest 67–69 锁定。

**边界**：只覆盖可见行（scrollback 不在节点里），没有按词粒度与「朗读选区」动作。
回归成本：`RowNodeProvider` 依赖 `TerminalView`，桌面套件不覆盖，改动后用
`uiautomator dump` 核对（E0）。

## OSC 52 写剪贴板

vim `"+y`、tmux copy-mode 靠它把文本写进系统剪贴板。实现分三层，
与 reply 出站路径同构：

- **`TerminalEmulator`（解析与解码，纯 Java）**：`handleOsc` 先拦 `52;` 前缀
  再走老的颜色查询分支（OSC 52 数据不带 `?`，老分支只认 `?` 结尾，互不干扰）。
  只收目标 `c`；`c2`/`sc` 等忽略；数据为 `?` 是读请求——只写不读，不应答；
  空数据忽略（xterm 的「清空剪贴板」语义在手机上没有意义）。
  base64 用 `java.util.Base64.getMimeDecoder()`（minSdk 26 恰好可用，
  零依赖且容忍发送方夹的换行），解不动整个丢弃。解码后超 64KB 截断。
  出口是 `ClipboardSink` 回调，不引入 Context，EmuTest 直接回归（47–57 共
  11 个用例，含 UTF-8 往返、64KB 截断、超长序列丢弃与丢弃后恢复）。
- **OSC 缓冲放宽**：64 字符 → 100KB（64KB 文本 ≈ 87KB base64）。
  超过 100KB 的序列置 `oscOverflow`，终止符到来时**整体丢弃**——半截
  base64 解出来是垃圾，宁可不写；`escape()` 开新 OSC 与 `reset()` 都清标志。
- **`TermSession` → `MainActivity`（策略层）**：监听器收到的已是解码明文。
  写不写由 Activity 决定：prefs `osc52`（菜单「程序写剪贴板」，默认关）+
  前台判定（`postUi` 内 `hasWindowFocus()`，焦点判定放 UI 线程），
  两道门都过了才走 `copyToClipboard`（复用 MIUI 安全异常兜底），
  成功 toast「程序已写入剪贴板（N 个字符）」。

实机验证（2026-11-19）：开关开 → 本地会话 `printf '\033]52;c;'$(printf hello52
| base64)'\007'` → toast 出现 → 菜单「粘贴」回读 `hello52` 一致；
开关关 → 换 `off52` 重跑 → 无 toast，输入法剪贴板栏内容仍是旧值（写入被拦）。

## 图标方案（2026-11-28）

屏幕空间不够时，文字动作可以退化成图标；但退化必须成套——大小、线宽、颜色各不
相同的图标，比密集的文字更难认。所以动作类图标只有一套（`res/drawable/ic_*.xml`
＋ `ui/Icons`）。

**规范**

- 画布 24×24，描边 1.9–2，圆头圆角，路径不填色（`fillColor="#00000000"`）；
- 颜色不写在 XML 里：XML 一律 `#FFFFFFFF`，运行时 `Icons.get()` 里 `setTint`。
  深色主题只有两档——常规 `text_primary`，强调 `accent`；
- 尺寸只有两档：`Icons.SIZE_ROW`（20dp，独立图标按钮）与 `Icons.SIZE_INLINE`
  （16dp，与文字并排）。`Icons` 会顺手把 bounds 设成目标尺寸，避免矢量图的
  24dp 固有尺寸把 16dp 的位置顶出一圈；
- 一个语义只对应一个图标，跨界面复用同一份资源；
- **字形符号继续用字符**：`▶ ▼ ★ ← ↑ ↓ → ⌨ ⛶ ‹` 是排版记号，跟着字体走、
  随字号缩放，不需要也不应该被矢量化。图标负责「动作」，字形负责「记号」。
  但这条有例外，判据见下节——**独占一个点击位的记号必须保证字形完整**。

| 图标 | 语义 | 用在哪 |
|---|---|---|
| `ic_new_local` | 新建本地 Shell（终端窗口＋加号） | 会话下拉的动作行 |
| `ic_new_container` | 新建容器会话（箱体＋加号） | 会话下拉的动作行 |
| `ic_layers` | 容器与镜像（层叠） | 会话下拉的动作行 |
| `ic_plus` | 新建（通用加号） | 容器面板操作栏 |
| `ic_pull` | 拉取镜像（箭头落进托盘） | 容器面板操作栏 |
| `ic_import` | 导入 tar（归档盒） | 容器面板操作栏 |
| `ic_swap` | 换源（一进一出双向箭头） | 容器面板操作栏 |
| `ic_more_vert` | 应用菜单（三点） | 顶栏右侧（唯一菜单入口） |

### 字符还是矢量（2026-12-02 修正）

上面那条「记号一律用字符」原先连顶栏的三点菜单也包含在内，过了头。真正的判据是
**这个字形缺一块还能不能用**：

| 情况 | 用什么 | 例子 |
|---|---|---|
| 只是记号，旁边还有文字兜底 | 字符 | 返回行首的 `‹`（组名还在）、`▲▼` 折叠、`↑↓←→` 方向键、`⌨ ⛶` 键帽 |
| **独占一个点击位，字形缺一块就认不出** | 矢量或自绘 | 顶栏三点菜单 |
| 形状不是某个字符能表达的 | 矢量 | 容器层、窗口＋加号、归档盒、托盘 |
| 与文字同一行、要同一基线 | 字符 | 字号步进行的 `−` `+`、键帽上的 `^C` |

顶栏三点是踩出来的反例：它原来是 `@string/menu` 的 text，18sp 直接画在 40dp 按钮
里。U+22EE 在多数机型的默认字体里没有，走 fallback 字体后字形纵向范围超出拉丁字母
的行框，最下面那颗点被裁掉一半甚至整颗不见（真机反馈「第三个点缺损、消失」），
而它是菜单的**唯一**入口。现在改成 `ic_more_vert.xml`（24 网格，圆心 y=6/12/18，
r=1.9，与其它图标同一视觉重量），与字体、字号、系统字体缩放全部解耦。

顺带把 `@string/menu` 从 `⋮` 改成「应用菜单」：它只用于 `contentDescription`，
念「垂直省略号」不如念动作名。空屏提示里的「菜单在顶栏 ⋮」也改成「顶栏右上角」，
全屏提示里那句过期的「长按键行的 ⋯」改成 `⌨`（`⋯` 键在面板并入自制键盘时就没了）。


**什么情况才退化**：一行里挤不下全部文字时（会话下拉的三个新建/管理入口、
容器面板的四个动作），图标 + 极短文字或纯图标；能写全词的地方不退化——菜单
项、属性页按钮、空态说明都保持文字。纯图标的入口要给 `contentDescription`，
能顺手补一条长按提示就补（会话下拉的三个图标长按弹出动作名）。

**角色**：自绘行（菜单、会话列表）是 `TextView`，读屏只会念文字、不说「按钮」。
`ui/A11y.asButton()` 用 `View.AccessibilityDelegate` 把节点的 `className` 改成
`android.widget.Button`，朗读即变成「<文字>，按钮」。不需要 `contentDescription`
去近似，也不必为此引 `androidx.core`。

### 应用图标（2026-11-28 起）

| 资源 | 作用 |
|---|---|
| `mipmap-anydpi-v26/ic_launcher.xml` | 自适应图标：底色 `@color/term_bg` + 前景 + `monochrome` |
| `drawable/ic_launcher_fg.xml` | 前景 `$`（24 单位网格，按 108dp 声明 → ×4.5） |
| `drawable/ic_launcher_mono.xml` | Android 13+ 主题图标层，几何与前景逐笔一致，只留白色 |
| `drawable/ic_notif.xml` | 通知小图标，同一个 `$` 的纯白剪影 |

- **安全圆**：自适应前景的可视范围是 108dp 图层的中间 66dp 圆（半径 33dp，即 24 网格
  中心半径 7.3）。画之前先换算，画完再核对——内容出圈会被启动器按遮罩形状切掉。
- **为什么不是 `$_`**：`$` 纵向已占满，再排光标要么被圆形遮罩切角，要么 48dp 下糊成
  一个点。单 `$` 在任何遮罩下都完整。
- **改图标时三层要同改**：前景、单色层、通知图标。主题图标只取单色层的形状自己上色，
  形状与前景不一致就会「主题图标缺笔」。

## 输入

`EditorInfo.inputType` 默认用 `TYPE_NULL`——安卓终端模拟器的标准做法（Termux 同款），
告诉输入法「这里不是普通文本框」，压掉联想与自动纠错。软键盘触摸输入的中文组词
不受影响（组词仍在输入法内部，选词上屏走 `commitText`）；代价是输入法不接管外接
硬件键盘的字母，硬键盘只能打拉丁文。**接外接全尺寸键盘且输入法界面可见时，
`inputType` 临时切成 `TYPE_CLASS_TEXT` 让输入法接管组词**，判定与仲裁见下方
「外接键盘的输入法接管」；其余情形仍是 `TYPE_NULL`。

`InputConnection` 用 `BaseInputConnection(this, true)`（**fullEditor = true**），
只覆写六处，其余交给基类：

| 方法 | 处理 |
|---|---|
| `commitText` | 先 `super`（把 composing 落成已提交文本），**只把这次 `text` 发往 PTY** 再清空 `Editable` |
| `finishComposingText` | 先 `super`，IME 强制收尾（切焦点、按实体键）时把残留内容照常提交，再清空 |
| `setComposingText` / `setComposingRegion` | 不改文本流，只把「输入法挂着组词」记到 `imeComposing`，供抢键判定用 |
| `deleteSurroundingText` | 按 `leftLength` 逐个发 DEL 键事件——三星等键盘开启自动纠错时会一次报多个字符的删除 |
| `sendKeyEvent` | `ACTION_DOWN` 时先走 `handleKeyCode`（方向键/功能键翻译），未认领才交回基类 |

`commitText` 只发本次提交的内容、不发 `Editable` 全文：全文发法在输入法把 composing
还挂在 `Editable` 上时会把拼音一起漏进命令行（实测「你好你好」）。

`setComposingText` 记状态而不拦文本落地，是因为早先按「预编辑串不进 PTY」的思路用
`fullEditor=false` 并吞掉 `setComposingText` / `finishComposingText`，结果是输入法的
composing 永远「落不了地」——表现为键入全程无响应、点选待选区也不消失。终端只需要
「最终内容送达 PTY」，中间态由输入法自己保管即可。

**逐字还是 composing，由输入法配置决定，与机型无关**：此前实测曾误判为
Android 11/12 的系统差异（同一版搜狗在两台设备上行为不同）——后经核对，
根因是两台设备的**输入法配置不同**。具体到搜狗：英文输入可在**字母模式**
（逐字符上屏，首键即 `commitText`）与**单词模式**（单词级 composing，
候选区组词、选中后整词送达）之间切换，配置相同则行为完全一致。应用侧
只需保证 composing 与 commitText 两条路都能正确落地，不必关心输入法
处于哪种模式；排查「两台手机输入行为不一致」时先对输入法设置（英文
字母/单词模式），不要先怀疑系统版本。

粘贴时先看程序是否开启括号粘贴（`DECSET 2004`）：开启则用 `ESC[200~ … ESC[201~` 包裹，否则多行内容会被当作连续回车逐条执行（粘贴 token、粘贴多行命令时尤其危险）。未开启括号粘贴且内容含换行时，先弹确认框。

`commitText` 收到的换行统一转成 `\r`（CR）再写入：`\n` 在 vim 中等同 `<C-J>`，与回车语义不同。

### 物理键盘映射

物理键默认先交给输入法，中文输入法会吞掉不认识的组合（如 `Ctrl+C`），因此 `TerminalView.onKeyPreIme` 在 IME 之前截获终端语义键，按 xterm 规则翻译：

| 按键 | 发出 | 备注 |
|---|---|---|
| `Ctrl+A`…`Ctrl+Z` | `0x01`…`0x1A` | `Ctrl+@`/`Ctrl+空格` → `0x00`，`Ctrl+?` → `0x7F` |
| `Ctrl+[ \ ] ^ _` | `0x1B`…`0x1F` | `Ctrl+[` 即 ESC |
| `Alt+<键>` | `ESC` + 键 | Meta 键，emacs/readline 的 `M-x`、vim 的 `Alt+` 映射 |
| `Shift+Tab` | `ESC[Z` | CBT 反向制表 |
| `Ctrl+方向键` | `ESC[1;5A` 等 | 修饰参数 = `1 + shift + 2*alt + 4*ctrl` |
| `Ctrl+Home/End` | `ESC[1;5H` / `ESC[1;5F` | 同上 |
| `F1`–`F4` | `ESC O P/Q/R/S` | 带修饰时 `ESC[1;<m>P` |
| `F5`–`F12` | `ESC[15~` `17~` `18~` `19~` `20~` `21~` `23~` `24~` | |
| `Insert` / `Delete` | `ESC[2~` / `ESC[3~` | |
| `Ctrl+Backspace` | `0x08` | 普通退格是 `0x7F` |

**AltGr 优先于 Meta**：含 Alt 取到的 KeyCharacterMap 字符与不含 Alt（保留 Shift）取到的
不同且是可见字符时，判定为布局字符，只发字符、不拼 `ESC`——法语 `AltGr+E`→`€`、默认
布局 `Ctrl+Alt+S`→`ß`，与系统文本框一致（用户不必另学一套键位）；两字符相同时仍按上表
发 `ESC` 前缀（US 的 `Alt+E`、`Alt+Shift+E` 不变）。

新补的键位与让路（2026-11）：

| 按键 | 发出/行为 | 备注 |
|---|---|---|
| `Shift+PgUp` / `Shift+PgDn` | 本地滚动一页 | xterm 默认 translation（Shift `<Prior>` = scroll-back(1,page)）。`scrollOffset` 增 = 看更早，与触摸下滑/滚轮上滚同向。带 Ctrl/Alt 仍发 `CSI 5;<m>~` |
| `Shift+Insert` | 粘贴 | xterm insert-selection；走 `pasteText`（bracketed + 多行确认） |
| `Ctrl+Shift+A` | 全选 | GNOME Terminal 键位，复用浮动条「全选」入口 |
| `Ctrl+Shift+C` | 复制 | 有选区复制选区，无选区退化复制当前屏 |

**输入方案切换的让路**（`shouldBypassIme`）：`Ctrl+空格` 与「只按修饰键」不在 PreIme
抢，先给输入法。输入法不消费时落到 `onKeyDown`：`Ctrl+空格` 照发 `0x00`
（readline set-mark），修饰键被 `isModifierKey` 静默吃掉，终端语义不变。

平台语义修正（2026-11 实测评估）：`Ctrl+空格` 在安卓上是「物理键盘**字符布局**切换」
的系统快捷键（framework 层拦截，仅当该键盘配了 ≥2 个布局），切的是字符映射而非
输入法的中英模式；搜狗等国产输入法实体键盘惯例是 Shift 单击。让路仍是对的
（把钥匙交给 IME），但对「打中文」真正可用的键位由 IME 决定。

**切换输入法的菜单入口**（键盘与输入法组）：安卓不允许普通应用静默切换 IME——
`setInputMethod`/`switchToNextInputMethod` 需要系统权限或 imeToken，Android 14+
明确阻断非系统应用，hidden-API 反射也被运行时拦截；唯一合法路径是
`showInputMethodPicker()`（系统弹窗，用户确认）。菜单「切换输入法…」调它，
「输入法设置…」跳 `ACTION_INPUT_METHOD_SETTINGS`（选择器只列已启用的 IME）。
注入 `KEYCODE_LANGUAGE_SWITCH` 也不可行（`injectInputEvent` 是系统 API）。

**非英文输入的取舍**：

- 中文组词走 IME 通路：软键盘触摸输入时字母键不经 PreIme，输入法组词后
  `commitText` → `sendCommitted`（`\n`→`\r`）→ PTY，与软键盘同一条路径，
  实机逐字节验证通过（`out#6: 你`）。
- **外接硬件键盘的中文输入（2026-11-20 用真实设备事件重测，先前两条结论都作废）**：
  硬键盘字母会不会进输入法组词，决定因素是本视图的 `EditorInfo.inputType`，
  不是「输入法不理会硬键盘」。同一台机、同一个搜狗、同一套按键：
  `TYPE_NULL`（出厂）下输入法拿得到先手却不接管，`haveComposingNative:false`，
  字母逐条直发 PTY——`nihao` 就是 5 个字母，回车后 `/bin/sh: nihao: not found`；
  把这一行改成 `TYPE_CLASS_TEXT` 后立刻组词，空格选词 → `commitText` → PTY
  逐字节回显 `out#12: 你好`。`show_ime_with_hard_keyboard=1`（强制显示软键盘视图）
  救不了 `TYPE_NULL`：`mInputViewStarted=true` 依旧直发字母，所以症结在
  「非文本框」而非「视图不可见」。对照实验：系统设置搜索框（本来就是
  `TYPE_CLASS_TEXT`）用同一工装敲 `nihao` 出「你好/你号/倪好」候选栏。
- **两处代价的落地解法（2026-11-20 实机复测）**：
  1. 回车不再由应用抢判。原以为「有 composing 才让路」可行，实测搜狗对硬键盘组词
     **全程不调 `setComposingText`**（内部 `Editable` 一直是空），应用侧无从得知组词
     状态，这条规则在搜狗上等于「永远不让路」——于是命令带着 CR 执行了、拼音还挂在
     输入法里，下一行凭空冒出词。改成接管态把回车/空格/方向键等终端语义键**全数交给
     输入法**：空闲时输入法用 `InputConnection.sendKeyEvent` 把键原样退回来（实测
     `\r`、`\t`、`\e[A`、`\e[H`、`\e[5~`、`\e[2~`、`\e[3~`、`\e` 一一照发），挂着拼音时
     由它自己处置——实测回车把 `nihao` 原样上屏且**不再伴随 `\r`**（命令不会被半截拼音
     带着执行），退格删的是拼音尾字母（`nihao`+退格+空格上屏「你哈」），只有 `Esc`
     既不消费也不取消组词（退回来送达 PTY，随后空格照常选词）。残留拼音不再串到下一行。
  2. 盲打风险由「输入法窗口可见」这个硬门槛挡住：窗口没弹出来就不接管，用户不会在
     看不见候选栏的情况下挂着组词。`imeComposing` 仍保留并参与判定，给老实上报
     composing 的输入法（Gboard 等）用；搜狗不报也不影响，因为仲裁不再依赖它。
- **验证方法论（踩过的坑，别再犯）**：`adb shell input keyevent` 的事件来自虚拟键盘
  （`deviceId=-1`），搜狗对它的处理与真实蓝牙键盘不同——用它敲系统设置搜索框也不
  组词，据此得出的「别的应用同样不组词」是假对照，前一条结论就是这么错出来的。
  要复现真实按键用 `tools/hardkey.c`：它经 `/dev/uinput` 造一个 `bustype=BLUETOOTH`
  的键盘设备，事件走 InputReader 的真实设备路径，与手敲同一条链路（编译与用法在
  该文件头注释；`ctrl c` 这类组合键会把修饰键挂到下一个键上）。取证用
  `am start --ei chunklog 400` 打开 PTY 输出块日志，配合
  `dumpsys input_method` 的 `haveComposingNative` / `mInputViewStarted`。
- 不做：NumLock 关闭的小键盘导航（Android 无此语义转换，模拟收益低）、
  Meta→ESC（系统消费严重、上报不可靠，Meta 语义由 Alt 承担）、F13–F24 /
  Scroll Lock / Pause / SysRq（无标准 keycode 或无消费者）、键盘 Shift+方向
  选区（roadmap 已定不做）。
- 调试钩子：`--es keytest "ctrl+shift+a"` 经 `dispatchKeyEvent` 走应用侧键位翻译的
  同一条路径，onNewIntent 热交付同样生效，无实体键盘也能回归键位映射；但它是虚拟
  键盘（`deviceId=-1`）事件，输入法不接管，验证组词/候选必须改用 `tools/hardkey.c`。

### 外接键盘的输入法接管

`TerminalView` 里四个字段决定这条链路：`externalKbd`（活动层探测到外接全尺寸键盘）、
`imeTakeoverMode`（策略，`hw_ime` 偏好项，自动/始终/从不）、`imeTakeover`（本次会话实际
是否接管，写进 `EditorInfo.inputType`）、`imeComposing`（输入法报过组词）。

`computeTakeover()` 的判定顺序：没外接键盘或策略「从不」→ 不接管；策略「始终」→ 接管；
自动档要求 `WindowInsets.isVisible(Type.ime())`，API 30 以下取不到 inset，退化成不接管
（保持历史行为）。状态一变必须 `InputMethodManager.restartInput(this)`——输入法按创建
会话时拿到的 `inputType` 决定硬键盘字母是自己组词还是回退给应用，不重取就永远停在旧语义。
映射成什么（拼音、注音、五笔）完全由输入法决定，应用不假设键位；输入法不支持某种方案的
外接键盘时，它会自行提示并退回按键（如搜狗注音）。

判定挂在四处：`onSizeChanged`（`adjustResize` 下输入法窗口的出现/消失就是本视图的高度
变化，这是最省事的可见性回调）、`setExternalKeyboard`、`setImeTakeoverMode`、
`onCreateInputConnection`。

叫出输入法窗口不能用 `SHOW_IMPLICIT`：有外接键盘时系统判定「用户没主动要键盘」，
实测搜狗只回 `RESULT_NOT_SHOWN`，窗口永远不出来，自动档因此永远不成立——`externalKbd`
时改用 `SHOW_FORCED`。

**语言切换（双击 Shift）**：观察点放在 `onKeyPreIme`，这是接管与否两种模式下修饰键都一定
到得了的一层。500ms 内两下 Shift、且中间没敲过别的键才算双击（连打大写 `A` `B` 不误切）。
判定成双击后**整对吞掉第二次 Shift 的按下与松开**：只吞按下、把松开漏给输入法，输入法会把
它当成一次没有配对的点击自己切一遍中英，实测回来时组词失效、拼音原样上屏。切换动作本身
就是开关输入法窗口，不另立状态，也不越过用户在菜单里定的策略——「始终」「从不」两档下
这个键不生效。

**前提**：双击 Shift 的切换语义只在输入法处于拼音 9 键 / 26 键布局时成立；英文、五笔、
手写等其它输入方案下它不动中英状态，验证时不要把这种情况判成接管失效。

组词期间输入法收起（`hideIme`）必须清掉 `imeComposing`，否则让路判定一直成立，
表现为回车/Esc/方向键全体失灵。

验证工装：`tools/hardkey.c`（uinput 真实设备路径，`--stdin` 让设备常驻，否则每次注入
重建键盘会把输入法会话一起重建）与 `tools/ime-check.sh`（拉起接管态后逐条注入序列）。
`#` token 发真组合键（`ctrl shift #`），`:毫秒` 停顿会把挂着的修饰键拆成独立单击。

**接管态的 `inputType` 取值**：接管 = `TYPE_CLASS_TEXT | TYPE_TEXT_FLAG_NO_SUGGESTIONS`，
不接管 = `TYPE_NULL`；`imeOptions` 恒带 `IME_FLAG_NO_EXTRACT_UI |
IME_FLAG_NO_FULLSCREEN | IME_FLAG_NO_PERSONALIZED_LEARNING`（minSdk 26 均可用）。
`NO_SUGGESTIONS` 关掉联想候选，避免候选词混进命令；`NO_PERSONALIZED_LEARNING`
让输入法不把终端内容收进用户词库。写入收敛到 `applyTakeover(boolean)` 一个入口
（返回是否变化），`refreshTakeover()` 只在变化时 `restartInput(this)`；
`onCreateInputConnection` 里同时把 `imeComposing` 清零——新会话不继承上个会话的组词状态。

## 全屏程序依赖的能力

vim 一类全屏程序需要下列终端能力，均已实现：

| 能力 | 序列 | 不实现的后果 |
|---|---|---|
| DEC 画线字符集 | `ESC ( 0` / `SO`·`SI` | 分屏边框、`listchars`、`fillchars` 显示成字母 |
| 延迟换行 | 写满末列先不换行 | 每行多滚一行，满屏重绘错位 |
| 自动换行开关 | `DECSET 7` | vim `?7l` 之后仍会多出空行 |
| 备用屏 | `CSI ?1049h/l` | 退出 vim 后主屏内容被冲掉 |
| 备用屏不写 scrollback | — | 翻 vim 时主屏历史被污染 |
| 鼠标上报 | `?1000/?1002/?1003` + `?1006` | `set mouse=a` 时点击、拖选无反应 |
| 焦点上报 | `?1004` | 切回前台 vim 不重绘 |
| 光标形状 | `DECSCUSR` `CSI n q` | 插入/普通模式光标无区别 |
| 括号粘贴 | `?2004` | 多行粘贴被逐条执行 |
| 原点模式 | `DECSET 6`（DECOM） | 使用滚动区的程序光标寻址整体偏移 |
| 软复位 | `CSI ! p`（DECSTR） | 程序崩溃后滚动区/反显/隐藏光标残留 |
| 屏幕对齐测试 | `ESC # 8`（DECALN） | 参数字节漏成屏幕上可见的 `8` |
| 制表位 | `HTS`/`TBC`/`CBT`/`CHT` | `tabs`/`tput tset` 设置的自定义制表位失效 |
| BCE（背景色擦除） | `\e[K` 用当前背景色填充 | 彩色区域里的 `\e[K` 挖出默认底色的洞 |
| 组合字符 | 零宽附加符 | `é`、泰文元音、emoji 肤色修饰各占一格，整行推歪 |
| 宽字符修复 | 覆写/删除/变窄时清孤儿 | 删掉半个汉字后残留残缺字形 |

鼠标对触摸做了转换：单指点击发 `<LeftMouse>`（vim 内定位光标），单指拖动发拖动上报（拖选），**双指上下滑发滚轮**（`<ScrollWheelUp/Down>`，button 64/65）——触摸屏没有滚轮，缺少这一项 vim 无法翻页。

## 与 xterm 对表的取舍

逐项对照 xterm 之后，按「对日常使用的影响」做取舍。

**已对齐**：

- **resize 语义（折行恢复的不变式）**：可视行只由「逻辑行内容 + 当前列数」决定，与初次渲染的
  尺寸、字号、是否折行无关。宽度变化走 `reflowMain`（scrollback + 主屏当一条流，按 `wrapped`
  拆逻辑行再按新列数重切；逻辑行仍超宽时会在新的列边界重新分割）。变矮从顶部裁剪（行进
  scrollback，保证光标可见）；变高时若光标下方已无内容，就把 scrollback 末尾的行拉回屏幕
  顶部（底部锚定），没有历史才补空行——所以「弹键盘 → 收键盘」「竖→横→竖」这类往返是
  幂等的，同一尺寸回来时渲染与当初一致，不取决于中间的尺寸序列。取选区文本时，行尾填充
  只在逻辑行末行剥除：软换行续行的行尾空格是真实内容（折行点可能正好落在一个空格上）。
- **未知序列不漏字**：`ESC % G`、`ESC SP F`、`ESC N/O` 这类「ESC + 参数字节」的序列会把参数字节吃掉，不再漏成可见字符（`tput init`、`reset`、tmux 都会发送）。
- **SGR 冒号子参数**：`38:2::R:G:B`（真彩）按组解析，不再把色彩空间位当成 R 通道；`4:3`（花式下划线）不再被拆成「下划线 + 斜体」。
- **`CSI > 4 ; 2 m` 是 modifyOtherKeys**，不是 SGR——误当 SGR 会把整屏变成下划线加暗色。
- **xterm 的边界语义**：CUU/CUD 在光标已处于滚动区外时不受区边界限制；DECOM 切换时光标回原点。

**有意不实现**（程序会静默降级，实现收益不抵风险）：

- `IRM`（插入模式）、`LNM`：几乎没有现代程序依赖 terminfo 的 `smir`。
- `modifyOtherKeys`、kitty 键盘协议：开启后需要程序按新格式解码按键；不回话则使用旧格式，无损。
- OSC 52 的**读**方向（程序查询剪贴板内容）：读比写更敏感且没有正当高频场景；
  写方向已实现（菜单开关默认关 + 仅前台，见「OSC 52 写剪贴板」一节），
  关闭状态下回到本条「远端进程不该摸剪贴板」的原语义。
- OSC 0/2（标题）、OSC 8（超链接）、同步输出 `?2026`：只影响不显示的内容，不影响正确性。
- ZWJ emoji 合成序列按多格绘制；真终端的字形簇合并依赖完整 harfbuzz 管线，不值得引入该复杂度。

## 容器启动

`ProotRuntime` 拼出的命令行：

```
proot --kill-on-exit --link2symlink -0 -r <rootfs> \
      -b /dev -b /proc -b /sys -b /dev/urandom:/dev/random \
      -b /proc/self/fd:/dev/fd -b <files>/container/home:/root -b /sdcard \
      -w /root /usr/bin/env -i HOME=/root SHELL=<登录shell> PATH=… TERM=xterm-256color <登录shell> -l
```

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

## 远程调试入口

无需触屏，便于无人值守验证：

```bash
# 启动并自动敲入一条命令，输出同时打到 logcat（tag: DualTerm）
adb shell 'am start -n dev.dualterm/.MainActivity --es mode container --es cmd "cat /etc/os-release; id"'
adb logcat -s DualTerm

# 直接打开容器管理控制台并执行一条命令（ConsoleActivity 不 exported，由 MainActivity 转发）
adb shell 'am start -n dev.dualterm/.MainActivity --ez console true --es cmd "ps -a"'

# 注入一次带修饰键的按键（手边没有蓝牙键盘时回归键映射）
# 走 TerminalView.dispatchKeyEvent → onKeyDown，应用侧键位翻译与真实按键同一条路径；
# 但事件来自虚拟键盘（deviceId=-1），输入法对它的接管判断不同，涉及组词/候选的验证不能用它
adb shell 'am start -n dev.dualterm/.MainActivity --es mode container --es keytest "ctrl+c"'

# 造一个真实的外接键盘设备（uinput，bustype=BLUETOOTH），事件走 InputReader 真实设备路径，
# 与手敲蓝牙键盘同链路——输入法组词、候选、选词上屏只能用它验证
$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android21-clang \
    -O2 -Wall -o .shot/hardkey tools/hardkey.c
adb push .shot/hardkey /data/local/tmp/ && adb shell chmod 755 /data/local/tmp/hardkey
adb shell /data/local/tmp/hardkey --settle 800 --gap 55 n i h a o space
```

`ConsoleActivity` 在 release 里 `exported=false`，只能经 `MainActivity` 转发；debug 变体
（`app/src/debug/AndroidManifest.xml`，只有清单没有源码）把它导出，可直接
`am start -n dev.dualterm/.ui.ConsoleActivity --es cmd "ps -a"`，供 adb 自动化驱动。
`--es cmd` 与 `--ei chunklog <n>` 本身在主源集，两种构建都可用。

`--es keytest` 的写法：`ctrl+` / `alt+` / `shift+` 任意前缀组合（可叠加），键名用 `a`–`z`、`0`–`9`、`tab` `enter` `esc` `space` `backspace` `delete` `insert` `up` `down` `left` `right` `home` `end` `pgup` `pgdn` `f1`–`f12`。按键在 5 秒后注入，留出时间让 shell 进入 raw 模式。

## 工程约定

- **改包名等于改 JNI 符号**。`NativePty` 的 native 方法靠 `Java_dev_dualterm_term_NativePty_*` 这类全限定名导出，挪包时必须同步修改 `cpp/pty.c`，否则编译通过、运行期只在 logcat 中出现 `No implementation found for ... NativePty.forkExec`，终端不启动。
- **自定义 View 在布局里写全限定名**（`<dev.dualterm.term.TerminalView>`），挪包同样要改 XML。
- **单元测试跑不了容器**：proot 依赖真机内核特性，验证走「容器内写文件 → 宿主 `run-as` 读」，不要用 logcat 判断输出完整性（高频输出会被 chatty 丢弃）。
- **单线程后台执行器**：所有磁盘与进程操作走 `background`（`dualterm-bg` 单线程），UI 回调经 `postUi` 并检查 `isFinishing`/`isDestroyed`；容器启动带代次号，旧任务的回调直接丢弃。

## 容器内为什么不提供 docker 命令

曾试过在每个容器的 `/usr/local/bin/docker` 放转发脚本，靠绑定目录加文件信箱把
命令转发给 App。能运行，但代价不划算：

- 与镜像自带的真 `docker` 同名冲突，`apk add docker` 会顶掉入口，之后行为不可控；
- 需要维护一条跨 proot 的 IPC（请求/响应文件、轮询、超时）；
- 要支持「只让某一个终端能管理」，还得引入「管理终端」概念并与 UI 同步会话状态。

现行方案：管理动作在 App 进程内直接调用 `Containers` / `DockerCli`，没有 IPC、
没有同名冲突、没有会话状态的双向同步。控制台只做增删查（`run` 只创建容器，
不切换终端）；「启动 / 停止 / 进入容器」属于终端会话，由 UI 负责，数据流保持单向。
用户视角的行为说明见 [../containers.md](../containers.md#容器内没有-docker-命令)。

## Docker 后端抽象

后端抽象 `ContainerRuntime`，两个实现：

1. `ProotRuntime`（默认）：纯用户态，验证过的路线。
2. `DockerRuntime`（实验）：探测 `su` → 探测 `dockerd` → 启动 `dockerd` →
   `docker run -it --net=host`。探测失败会明确报错并提示切回 PRoot，不会假装可用。

固定 host 网络是刻意的选择：手机内核常常没有 iptables nat 表，bridge 模式下
容器能起来但两头都不通；host 模式复用宿主网络栈，端口语义与 PRoot 后端一致，
代价是端口冲突直接 `EADDRINUSE`。
用户视角的说明见 [../containers.md](../containers.md#docker-后端为什么不是默认)。
