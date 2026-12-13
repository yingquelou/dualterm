# 测试与验证

三层，按成本从低到高。**能落到下一层的，就不要留在上一层**：

| 层 | 手段 | 覆盖什么 | 什么时候跑 | 结果记在哪 |
|---|---|---|---|---|
| 桌面回归 | 桌面 JVM 跑九套 `tools/*Test.java` | 仿真器语义、解包、ref 解析、注入转义、端口解析、键步骤逻辑 | 每次改动相关模块；CI 打包前全跑 | 终端打印 `ALL PASS` / `n PASS`，失败即阻断发布 |
| 真机冒烟 | adb 注入 + `logcat`（tag `DualTerm`，`out#` 逐块） | 启动、会话、PTY 字节流、a11y 节点可读性 | 桌面回归绿了之后，改动碰 PTY/UI 时 | [verification/](verification/README.md) |
| 人工手测 | 照 [manual-test.md](manual-test.md) 逐项过 | 手感、输入法组合、只有人眼能判的观感 | 发版前；改了输入/键条/菜单时 | 同上 |

## 零、每次 push 的门禁

`.github/workflows/ci.yml` 在 push / PR 时跑三项，失败即红；`release.yml` 打 tag
时再跑同样的回归，并多加两条产物门禁。**命令只写一份**，本地照抄即可：

| 检查 | 命令 | 防的是什么 |
|---|---|---|
| 零第三方依赖 | `bash tools/check-zero-deps.sh` | 「只取一两个类」让 APK 从 526KB 回到 1.9MB |
| 文档链接与锚点 | `python3 tools/check_docs.py --verbose` | 拆分、改名后留下死链（2026-12 一次查出 8 处） |
| 桌面回归九套 | `./gradlew desktopTest`（内部就是 `tools/run-desktop-tests.sh`） | 逻辑回归；此前只在打 tag 时跑。`R` 由脚本按 `strings.xml` 生成桩（存储层的错误消息也要进资源，否则 i18n 门禁会红） |
| 多语言基线 | `python3 tools/check_i18n.py` | 新写死一条中文界面文案；语言目录缺键（中文设备会显示英文且不报错）。规则见 [decisions 第 34 节](decisions/2026-12.md) |
| APK 体积在账本内 | `python3 tools/check_apk_budget.py app/build/outputs/apk/release/app-release.apk` | 某一桶悄悄涨了没人说得清；账本在 `tools/apk-budget.tsv`，规则见 [scope.md](scope.md) 第三节第 3 条 |

`check_docs.py` 按 GitHub 的 slug 规则算锚点（小写、删标点、空格转连字符、
同名标题加 `-1`），不做模糊匹配——猜错就是死链。`run-desktop-tests.sh` 会自己
找 `ANDROID_SDK_ROOT`（回退 `.toolchain/sdk`），Windows 下把 classpath 与 `-d`
转成 Windows 路径（复合 classpath 里的 `/e/...` 不会被 MSYS 自动转换，
`ImportTest` 会因此报 `NoClassDefFoundError: org/json/JSONException`）。

## 一、桌面回归（九套）

九套测试都不需要设备，用桌面 JVM 直接跑。除 EmuTest / CfgTest 外，其余用 `android.jar`
作编译桩（只为类加载，不调用桩方法）。CI 的发布流水线会在打包前跑全九套。

> `android.jar` 要同时出现在**编译**与**运行**两个 `-cp` 里：运行期 `ImportTest` /
> `RegistryTest` 会加载 `org.json.*`、`KbdTest` 会加载 `TerminalView` 里的静态方法，
> 缺了就是 `NoClassDefFoundError`。桩方法只要不被调用就不会抛 `Stub!`。

**终端仿真器**（纯 Java，无依赖）：

```bash
javac -encoding UTF-8 -sourcepath app/src/main/java -d /tmp/etest \
      app/src/main/java/dev/dualterm/term/TerminalEmulator.java tools/EmuTest.java
java -cp /tmp/etest EmuTest      # 全部通过时打印 ALL PASS
```

覆盖 DEC 画线字符集、延迟换行、DECAWM、CJK 占位、DECSCUSR、鼠标序列、焦点上报、备用屏
scrollback 隔离、SO/SI、CPR、resize（顶裁/底回填/scrollback 保留/宽字符跨界/缩高再复原
幂等/仍折行时按新宽度重分割）、DECALN、`ESC % G` 参数字节吞除、DECSTR、DECOM 原点模式、
SGR 冒号真彩、modifyOtherKeys 不当 SGR、制表位（HTS/TBC）、组合字符、DCH 宽字符修复、BCE、
选区取文本（软换行拼行 / 填充剥除 / 宽字符收拢 / 全局行号）、搜索（大小写、宽字符列跨度、命中历史行）、长按选词的词边界（空白 /
标点 / 宽字符逐字 / 跨软换行）与无障碍逻辑行文本（wrapped 拼接 / 续行标记 / 空白行）。
修改仿真器后先跑这一套，再上真机看 vim。

**tar/OCI 解包**（`tools/TarTest.java`）：

```bash
javac -encoding UTF-8 -cp $ANDROID_HOME/platforms/android-36/android.jar \
      -sourcepath app/src/main/java -d /tmp/tt tools/TarTest.java
java -cp "/tmp/tt:$ANDROID_HOME/platforms/android-36/android.jar" TarTest
```

覆盖 `..` 穿越拒绝、`.wh.`/opq 白化、pax 与 GNU 长文件名、ustar prefix 拼接、硬链接与
绝对符号链接实体化退路、目录与文件互相顶替、gzip 自动识别。

> **平台差异（v3.10.0 的教训）**：Windows 无法创建符号链接，TarTest 里两条符号链接用例
> 会 SKIP、走实体化退路，本地全绿不代表 Linux / 真机正确——CI 首次失败正是这样被掩盖的。
> 改动解包、符号链接、权限相关逻辑后，必须在真 Linux（CI 或容器）再跑一次 TarTest。

**镜像导入**（`tools/ImportTest.java`，同款跑法）：`detectArch` 的 ELF 架构识别，`pickRef`
的镜像名闸门（恶意 RepoTags 白名单拒绝）。整包 `importArchive` 依赖 Context 与真
`org.json` 实现，仍需真机验证。

**Hub 拉取**（`tools/RegistryTest.java`，同款跑法）：`RegistryPuller` 的纯逻辑部分——
`parseRef`（library 前缀补全/剥离、tag 归一化、digest 拒绝、`validImageRef` 闸门）、
`platformMatches`（ABI × architecture/variant 匹配表）、`platformProblem`（单 manifest
的 config 自查：缺字段放行、架构不符时给出可读结论）、`layerKind`/`rejectReason`
（gzip 收、zstd / nondistributable 拒）、`normalizeMirror`（换源归一化：补协议/剥尾斜杠
与 /v2、非法拒绝）、`realmParam`（WWW-Authenticate 参数摘取，Hub/1ms/daocloud 实样）。
JSON 解析与流下载依赖 Context，留真机验证（已过，见 [pull-registry.md](pull-registry.md)）。

**注入链**（`tools/SecTest.java`，同款跑法）：`shQuote` 转义还原、`checkSafeName`、
恶意 RepoTags 拒绝、`dockerVolumeArg`、`su -c` 拼装层拦截。

**端口声明**（`tools/PortsTest.java`，同款跑法）：`-p` 写法解析（同端口直通、重映射识别、
udp / 范围 / IPv6 / 越界拒绝）与提示文案。

**容器启动配置、粘贴判定与绑定合并**（`tools/CfgTest.java`，同款跑法）：`StartConfig` 的序列化往返
（含引号、换行、制表符）、环境变量的合法性检查与注释跳过、`LaunchCommand` 的三层
环境变量顺序与三种命令形态、`Tz` 的 POSIX 反号与「有 tzdata 用区名」分支、
`ImageConfig` 的存取（含 LABEL / 声明端口 / 声明用户三项元信息的往返、CRLF 文件里 `\r` 的容忍，以及 shell-form 不拆词）。启动参数错了在真机上表现为「容器能起但
行为不对」，排查一轮要几分钟，这里 138 条断言钉住。除启动配置与时区外，还覆盖
`PasteSanitize.isMultilineBlock`（多行块 vs 单个回车）、`Volumes.merge`（专属覆盖同目标
全局项、顺序）、`PendingRestart` 的编码/去重/作用域分类，以及 `appliesNow`（「应用并重启」
在当前模式下吃哪几条、留哪几条）与 `settle`（按「会话启动时刻 vs 登记时刻」销账：
本地 / 某容器 / 所有容器三种范围各验早启动的留着、晚启动的销账、没有相关会话时保留、
多 tab 一老一新仍保留）、`TaskCancel` 的取消/重置与检查点抛异常，以及
`ImageTasks.Request` 的重复任务判等（同 tag 算一份、不同 tag/拉取与导入不算）。

**辅助键盘**（`tools/KbdTest.java`，同款跑法）：自定义键步骤序列的纯逻辑——`StepMode`
六种模式（文本 / ^X / ESC / 字节 / 回车 / 延迟）的值校验、规范化、字节变换与自动标签，
含「回车模式校验误落文本分支致对话框卡死」的历史 bug 锁定；`KbdLayout.visibleCustomRows`
的行数上限算术（0 / 上限 / 不限 / 边界）。改步骤语义或行数算术必须补用例。

**目录选择器路径还原**（`tools/PathTest.java`，同款跑法）：`StoragePath.fromDocumentId`
把 SAF 树 URI 的 document id 拼回宿主路径——内置存储（`primary:`）、可移动卷（UUID
前缀）、`raw:` 绝对路径、`home:` 文档根，以及映射不出来时必须返回 `null`（网盘 /
第三方 provider 的不透明 id、未知卷、含 `..` 的越界段）。25 条断言；这条路错了的表现
是「选完目录挂载到别处」，真机上极难一眼看出来，所以纯逻辑必须先钉住。

**渲染性能基线**（`tools/Perf.java`，不是回归、不进 CI）：

```bash
JAVA_HOME=.toolchain/jdk/jdk-17.0.2
rm -rf build/perf && mkdir -p build/perf
"$JAVA_HOME/bin/javac" -encoding UTF-8 -sourcepath app/src/main/java \
    -d "$(cygpath -w $PWD/build/perf)" \
    app/src/main/java/dev/dualterm/term/TerminalEmulator.java tools/Perf.java
"$JAVA_HOME/bin/java" -Xmx1g -cp "$(cygpath -w $PWD/build/perf)" Perf
```

输出解析吞吐、宽度重排耗时、每帧逐格算术、scrollback 常驻内存。改了 `append` /
`resize` / `reflow` / 行存储结构后跑一次并更新 [performance.md](performance.md)。
真机帧耗时用 `adb shell dumpsys gfxinfo dev.dualterm.debug framestats`，取
`issueDrawCommandsStart − drawStart`（即 `onDraw` 加排版）。

## 二、真机冒烟

```bash
# 一条命令跑完、输出进 logcat（tag: DualTerm，out# 逐块打印，--ei chunklog 放宽条数）
adb shell 'am start -n dev.dualterm/.MainActivity --es mode container --es cmd "cat /etc/os-release; id"'
adb logcat -s DualTerm

# 没有节点可取时，用 uiautomator dump 判内容（节点口径见 manual-test E0）
adb shell uiautomator dump /sdcard/ui.xml && adb pull /sdcard/ui.xml

# 单帧耗时
adb shell dumpsys gfxinfo dev.dualterm.debug reset
```

其余调试入口（`--ez console`、`--es keytest`、`hardkey` 工装）见
[internals/debug.md](internals/debug.md)。

## 三、人工手测

清单在 [manual-test.md](manual-test.md)：辅助键盘、自定义键步骤序列、布局与字号、
vim 交互边界。每项含步骤与预期，测完按「A1 ✓ / A2 ✗ 步骤3…」的极简格式反馈即可。

## 四、按键与界面工装

| 工装 | 造什么 | 何时必须用 |
|---|---|---|
| `tools/hardkey.c` | uinput `bustype=BLUETOOTH` 的真实键盘设备，事件走 InputReader 真设备路径 | 验证输入法组词、候选、选词上屏——`input keyevent` 是虚拟键盘，输入法不接管 |
| `tools/ime-check.sh` | 拉起接管态后逐条注入序列 | 输入法接管的分支验证 |
| `tools/verify_spinner.py` | adb 逐模式展开下拉、dump 文本、统计截图像素 | 自绘控件在系统大字体下是否真的可见 |

工装用法与坑（`--stdin` 常驻、`#` token 真组合键、`:毫秒` 停顿）见
[internals/input.md](internals/input.md) 与 [internals/debug.md](internals/debug.md)。

## 五、结果记在哪

- 桌面回归：终端输出，CI 日志留一次运行的完整记录（失败即阻断发布）。
- 真机与手测：**[verification/](verification/README.md)**，一条记录一个 `###` 标题，数字带命令。
  写法见 [verification/README.md](verification/README.md)。
- 不通过、也不修的：写进 [limitations.md](../limitations.md)，让用户知道边界在哪。
