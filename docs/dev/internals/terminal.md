# 实现说明 · 终端内核与渲染

从「字节进 PTY」到「像素上屏」，再到选区、读屏、剪贴板。这一层是纯 Java 的
`TerminalEmulator` 加一个自绘 `TerminalView`，不含任何容器知识，可以单独复用。

## PTY

`openpty()` 拿一对 master/slave → `fork` → 子进程 `setsid` 加 `ioctl(TIOCSCTTY)` 抢到控制终端 → `dup2` 到 0/1/2 → `execvp`。父进程只保留 master fd，读线程阻塞在 `read()` 上。

`vi`、`top`、`less`、Tab 补全、`Ctrl-C` 能正常工作，原因就在这里；用 `Runtime.exec` 加管道做不到。

窗口尺寸由 `onSizeChanged` 算出行列后 `ioctl(TIOCSWINSZ)`，否则全屏 TUI 会按 80x24 绘制。

**提示符的坑**：`Shells.localEnv` 里设了 `PS1`，但 Android 的 mksh 启动时会读
`/system/etc/mkshrc`，那文件无条件重设 `PS1`（`${|…}$HOSTNAME:${PWD:-?} ${PS1} `），
我们设的值被覆盖成空 `HOSTNAME` 开头的 `:/data/…`。修法是 `ENV=/dev/null` 挡住 rc，
并把 `PS1` 换成 mksh 认的写法 `${PWD:-?} $ `——mksh 的 PS1 只展开 `!` 和 `$`，
bash 风格的 `\w` / `\$` 会原样打出来。

**本地启动配置**：`Shells.localSpec` 把 `StartConfig` 翻成 argv/env/cwd：交互式为
`/system/bin/sh -i`（root 为 `su`），自定义命令为 `sh -c <命令>`（root 为
`su -c <命令>`）；用户环境变量由 `Shells.mergeEnv` 接在固定环境之后，`pty.c` 顺序
`setenv` 使后者覆盖同名项；工作目录为空/相对/不存在/非目录时回落 `files/home`
（`pty.c` 子进程 `chdir` 失败会静默落回 `/`，不能让无效路径流下去）。

## 会话进程的回收

每条会话两个守护线程：`pty-read` 阻塞在 `read()` 上，`pty-wait` 阻塞在 `waitPid()`
上等根进程退出，拿到 `status` 后回调 `notifyExit`，宿主据此摘 tab。会话 id 就是根
进程 pid——子进程 `setsid` 之后 sid == pid，`ps` 里能直接对上。

`stop()` 是一条 HUP → 补杀 → KILL 的链，不是单一 `kill`：

1. `kill(-pid, SIGHUP)` 打整个进程组（根进程是 setsid 出来的会话首，pgid == pid）；
2. 后台线程扫 `/proc`，把 `sid == pid` 的成员全部找出来补发 HUP——交互式 shell
   开了作业控制之后，前台与后台任务各有独立 pgid，只打进程组杀不到
   （`sleep 300 &` 就是这么变成孤儿的）；
3. 停 150ms，仍未退出的成员逐个 `SIGKILL`，最后再补一次 `-pid`。

`/proc/<pid>/stat` 在同一 uid 下可读，其它应用的进程读到就跳过——所以这条链只
覆盖本应用自己的会话树，这也正是它要覆盖的全部。

**不在 `stop()` 里关 master fd**：成员死透后 slave 端自然关闭，`read()` 返回
EIO/0，读线程走 `finally` 自己收尾并关 fd。提前关会让「还有子进程活着」的那段
时间读不到残输出。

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
[performance.md](../performance.md)）。窗口起点落在宽字符的占位尾格（码点 0）上时退一格，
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
边界与取舍见 [decisions/](../decisions/README.md) 的「文本选中与复制」，这里只记实现上
不显然的几件事：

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
- `uiautomator dump` 与读屏共用这一份节点，测试口径见
  [manual-test.md](../manual-test.md) 的 E0 与[手测记录](../verification/2026-11-manual.md)的 E13；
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

## 搜索

`TerminalEmulator.search(needle, caseSensitive)` 在 scrollback + 当前屏里找子串，
返回 `Match{line, colStart, colEnd}`；`TerminalView` 负责高亮与跳转，菜单「屏幕内容 →
搜索输出…」是唯一入口。

四个实现上的决定：

- **坐标用全局行号**（`evictedRows + 下标`），与选区同一套。搜索完继续有输出、
  scrollback 继续逐出，已有命中不会错位；只有命中行本身被逐出时那一处才失效，
  `jumpToHit()` 会跳过并落到下一处。
- **列号按格算**。宽字符占两格、后一格是 0 占位，`cellOf[]` 把「第几个字符」映射回
  「第几格」；命中结尾是宽字符时再把 `colEnd` 推到它的第二格，否则高亮缺右半边。
- **逐行扫，不建索引**。行数上限是 scrollback（默认 1000）+ 屏幕，一次几百 KB 的
  字符串操作，用户显式触发才有成本。命中上限 2000，超出即返回——再多也看不过来。
- **字面匹配**：大小写敏感用 `startsWith`，不敏感用 `regionMatches(true, …)`。
  两者都不改变长度，列号映射才不会错位（`toLowerCase` 在个别语言里会变长）。

已知边界：软换行折开的一行在缓冲区里是两行，跨折行点的匹配找不到——与 xterm 一致。

## 粘贴：一个出口，四个入口

`TerminalView.pasteText` 是所有粘贴的唯一出口，输入来自四条路：

| 入口 | 怎么到这里 |
|---|---|
| 菜单「屏幕内容 → 粘贴」 | `MainActivity.paste()` 读系统剪贴板后调 `pasteText` |
| `Ctrl+Shift+V` / `Shift+Insert` / 物理 `KEYCODE_PASTE` | `handleKeyCode → pasteFromClipboard → pasteText` |
| 输入法浮动条的「粘贴」 | `performContextMenuAction(android.R.id.paste)` 自己读剪贴板，不再交基类 |
| 输入法提交的多行文本 | `commitText` 里先用 `PasteSanitize.isMultilineBlock` 判形态 |

判定只有一条：净化后存在**不在末尾**的换行。`"a\nb"` 是粘贴（走确认/括号包装），
`"a\n"` 是「打了一个字 + 回车」（直写 PTY）。这个区分不能更宽——宽一点每按一次
回车都会弹框；也不能更窄——窄一点就回到「同一段剪贴板换个入口行为不同」的旧问题
（真机复现：菜单粘贴不执行、输入法粘贴逐行执行）。

`doPaste` 负责最后一步：程序开着 DECSET 2004 就把内容包进 `ESC[200~ … ESC[201~`，
否则原样写入；写完弃选区（xterm key press discards selection），再报「已粘贴 N 个字符」。
提示放在这里而不是入口处，是为了不让「确认框弹出但用户取消」时留下谎报。

**已知边界**：分多次 `commitText` 提交的输入法（每次一行）与手敲在字节层面无法区分，
那种输入法下逐行提交的内容不会被识别成一次粘贴。主流输入法一次提交整段剪贴板，
这条边界只影响极少数。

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

## 相关

- 性能数字与复现方法：[performance.md](../performance.md)
- 行宽/横向视口的产品取舍：[decisions/](../decisions/README.md) 里「行宽可配 + 横向视口」
- 用户可见的手势与键位：[usage.md](../../usage.md)
