# 实现说明 · 远程调试

无需触屏的入口，给无人值守验证与自动化取证用。正式包与 debug 包都能用；
只有 `ConsoleActivity` 在 debug 清单里导出。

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

## 相关

- 自动化验证的分工与工装：[testing.md](../testing.md)
- 实机验证记录：[verification/](../verification/README.md)
