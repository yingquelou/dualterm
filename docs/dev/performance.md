# 性能与鲁棒性基线（2026-12-02）

这份文档回答两个问题：**一帧要多久**、**什么输入会把终端搞坏**。数字都是实测，
不是估算；跑法见文末，改渲染路径后请重跑并更新。

设备与场景：Redmi Note 8 Pro / Android 11 / 1080×2340 / density 440 /
font_scale 1.17，字号 13sp，42×38 网格（竖屏带键条），`dev.dualterm.debug`。

## 一、预算

一帧 16.7ms（60Hz）。`onDraw` 里能花的钱要留一半给合成与系统，所以目标是
**绘制段 ≤ 8ms**。超过这个数，滑动就会掉帧，用户感知是「内容跟手但发涩」。

## 二、解析与滚动（桌面 JVM，`tools/Perf.java`）

`TerminalEmulator` 是纯 Java，可以脱开 Android 直接压。120×38、scrollback 3000：

| 场景 | 吞吐 | 说明 |
|---|---|---|
| 普通文本（带 `\r\n`） | 11–16 MB/s | `cat`、`ls`、编译输出的典型形态 |
| 每个词都换色（SGR） | 5.3 MB/s | SGR 解析 + 调色板，最重的解析路径 |
| 中文（3 字节 / 宽 2 格） | 20 MB/s | 每字节的格子少，反而更快 |
| 无换行长流（1024 列） | 16.7 MB/s | pendingWrap 路径 |

换算成屏幕：42×38 屏约 1.5KB/屏，**11 MB/s ≈ 每秒 7000 行**。PTY 读线程按
4–16KB 块持锁，单块处理 ≤ 1.5ms，不会卡住 UI 线程。

小屏（42 列）与大屏（120 列）吞吐几乎一样（14.1 vs 11.2 MB/s 的差异主要是
SCROLLBACK 裁剪与行池命中率），说明瓶颈在逐格写入与滚屏，不在宽度。

## 三、重排（resize）

scrollback 满 3000 行时改一次宽度：

| 场景 | 单次耗时 |
|---|---|
| 42 → 120 列（满宽行） | 6.4ms |
| 1024 → 120 列（短行） | 3.2ms |

短行版本更快，是因为「不折行」模式下 scrollback 每行都裁到了实际内容
（`trimToContent`），重排要搬的字节少一个数量级。真机上弹收键盘（38↔23 行）
的最大帧是 **8.0ms**，含绘制，仍在预算内——这正是 80ms 去抖换来的：一次
重排而不是几十次。

## 四、每帧绘制

`gfxinfo framestats` 取 `issueDrawCommandsStart − drawStart`（含 `onDraw`）：

| 场景 | p50 | p90 | max |
|---|---|---|---|
| 42 列滚动（跟随屏幕） | 1.09ms | 1.22ms | 2.05ms |
| 1024 列横滑（窗口化前） | **13.34ms** | 14.65ms | 16.19ms |
| 1024 列横滑（窗口化后） | 1.29ms | 1.92ms | 3.42ms |
| 弹收键盘重排（3000 行历史） | 2.85ms | 4.10ms | 4.10ms |

后两行是 2026-12-02 渲染架构整理后的复测。键盘一项只有 3 帧——80ms 去抖把
键盘动画期间的重绘合并成了「尺寸落定」的一帧，样本少，看 max 即可。

桌面侧同样量了「逐格算术」这一半（行尾扫描 + 内容指纹 + 样式 run 拆分）：

| 每帧逐格成本 | 全量扫 | 只扫可视窗口 |
|---|---|---|
| 1024 列 × 38 行 | 0.62ms | 0.05ms |

差别来自一处：**`drawLine` 原来从第 0 列画到第 `contentCols` 列，再由
`clipRect` 裁掉屏幕外的部分**。不折行按 1024 列存，于是每行让 Skia 排版
1024 个字、丢掉其中 98%。真机上是 13.3ms，正好把一帧预算烧光。

修法：`drawLine` 只遍历 `[xOffset, xOffset + gridCols + 1)` 这个窗口，窗口起点
落在宽字符的占位尾格上时退一格从字符头画（否则左边缺半个字）。裁剪仍然只在
`onDraw` 里做一次，横向平移不变。真机 13.3 → 1.65ms，再经下一节的状态整理降到 1.29ms。

顺带修掉第二处：内容指纹（给读屏判断「文本变了吗」）原来每帧对整行 1024 格做
`hash*31 + cp`，即使读屏根本没开、即使后面 900 格全是空格。改成**只在读屏开启时
算、只算到内容右缘**。

## 四·五、一帧的骨架

上面两处是「少画」，这一节是「别在同一帧里做多余的事」。整理后的 `onDraw` 分三段：

1. **同步**（`syncViewport`，持锁）：阅读位置补偿、光标横向跟随、内容右缘统计、
   偏移夹紧。**只改状态，不画东西**。
2. **内容层**（持锁）：`clip` + `translate` 之后逐行 `drawLine`，光标与选区高亮也在
   这一层。
3. **覆盖层**（`drawOverlays`，锁外）：选区手柄、浮动条、上滚胶囊。

为什么要拆：整理前这些逻辑混在一起，`xOffset` 可能画到一半才被夹小，只能整帧
画完再 `postInvalidateOnAnimation()` 补一帧——最坏情况一帧画两遍，且「画面」与
「状态」短暂不一致，难以推理。同步前置之后绘制是纯读的，不需要补帧。

配套的四个小改动，都在同一个方向上（少 repeated work、少状态串扰）：

| 改动 | 原来 | 现在 |
|---|---|---|
| 装饰层画笔 | 与正文共用 `textPaint`，每处画完手工恢复字号/颜色 | 独立 `uiPaint`，`textPaint` 只服务网格字符 |
| 样式切换 | 每段文本都 `setColor` + 3 个属性 setter | `setTextStyle()` 记住上次的值，变了才设 |
| 列坐标 | 每帧 `padX + col * cellWidth` 浮点乘法 | `colX[]` 整数边界表，`computeGrid` 时重建 |
| 内容右缘统计 | 每帧必扫（含默认「跟随屏幕」） | 只在内容宽 > 可视宽时扫；默认配置零成本 |

样式闸门的收益集中在彩色输出（编译日志、`ls --color`）：原来一行几十段同色文本
也把 Skia 的字形缓存键刷几十遍。列坐标取整则是质量修复——字宽带小数时相邻背景
段共用同一个整数边界，不会再漏 1px 竖缝；`translate` 与 `clipRect` 也同口径取整，
最右一列不会缺半像素。

## 五、常驻内存（scrollback 3000 行，仅行数组）

| 行宽 | 占用 | 说明 |
|---|---|---|
| 42 列 | 1.6 MB | |
| 120 列 | 4.5 MB | |
| 1024 列（不折行） | 0.6 MB | 短行裁剪后反而更省 |

1024 列看起来应该最贵（3000 × 1024 × 13B ≈ 39MB），实际只要 0.6MB：行入库前
裁到最后一个可见格，行池上限也从 `maxScrollback` 收到 `rows*4`。**不做这两件事
时实测 19.2MB**，是现在的 32 倍。

## 六、已知边界（没修，但知道在哪）

- **整帧持 emulator 锁绘制**：读线程最多等一帧（42 列典型 1.1ms，1024 列 max 3.4ms）。
  要彻底解耦得双缓冲屏幕快照，代价是一帧一次 42×38×13B 的拷贝，收益不值。
- **提示符按完整路径渲染**：home 路径 41 字符 + `$ ` 在 42 列屏折成两行，最下面
  那行只放一个 `$`。这是路径长度决定的，不是布局错；要短提示符可 `cd` 到浅目录
  （容器里是 `/`，所以只有本地 shell 明显）。
- **重排是 O(历史行数)**：3000 行 6.4ms（桌面）。转屏/切行宽各一次，可接受；
  但「固定行宽 + 满历史」下连续改宽度会连续重排，别做成动画。
- **42 列屏 + 43 字符提示符**：`followCursorX` 会把视口右移 1 列，于是所有行都
  少看第一个字符。这是「光标必须可见」的必然结果，不是错位。
- **横向上限按当前屏最宽行算**：滚到别的屏幕时上限会变，`xOffset` 可能被夹小，
  回滚后不会自动还原。用户再拖一下即可。

## 七、鲁棒性

`tools/EmuTest` 扩到 **113 例**，本轮新增 8 例专打边界：

| 用例 | 防的是什么 |
|---|---|
| tiny resize keeps cursor on screen | 分屏拖到 10×2 时光标越界 |
| tiny resize roundtrip keeps text | 缩到最小再放回来，尾部内容丢失 |
| split utf8 holds the partial codepoint | 多字节字符被切在两个 read 之间 |
| split utf8 completes after second chunk | 补齐后不应出现替换字符 |
| lone continuation byte becomes one replacement | 二进制流（`cat /dev/urandom`）不吞后续文本 |
| trimScrollback keeps the newest rows | 内存吃紧收缩历史时砍错方向 |
| trimScrollback advances evictedRows | 选区按全局行号记账，逐出数必须同步 |
| 1024-col screen wraps a 3000-char line into full rows | 不折行模式下超长行不撑爆行数组 |

其它已验证过的鲁棒面（不在本轮，但仍是回归的一部分）：未知/超长 CSI 与 OSC 被
丢弃而不是漏成可见字符、OSC 52 超长序列丢弃后状态可恢复、宽字符被覆写一半时
整格清掉、备用屏滚动不污染主屏历史、逐出后选区自动收缩。

## 八、怎么复现

```bash
# 桌面：解析 / 重排 / 每帧算术 / 内存
JAVA_HOME=.toolchain/jdk/jdk-17.0.2
rm -rf build/perf && mkdir -p build/perf
"$JAVA_HOME/bin/javac" -encoding UTF-8 -sourcepath app/src/main/java \
    -d "$(cygpath -w $PWD/build/perf)" \
    app/src/main/java/dev/dualterm/term/TerminalEmulator.java tools/Perf.java
"$JAVA_HOME/bin/java" -Xmx1g -cp "$(cygpath -w $PWD/build/perf)" Perf

# 真机：单帧绘制耗时
adb shell dumpsys gfxinfo dev.dualterm.debug reset
# …做要测的手势…
adb shell dumpsys gfxinfo dev.dualterm.debug framestats > fs.txt
# draw 段 = 第 11 列 − 第 9 列（0 基），单位 ns
```

`framestats` 的 CSV 里 `drawStart` 与 `issueDrawCommandsStart` 之间就是 `onDraw`
加排版的时间；`p50` 比平均值有用，`max` 用来找掉帧。
