import dev.dualterm.term.TerminalEmulator;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** 桌面 JVM 上的仿真器回归：DEC 字符集 / 延迟换行 / DECAWM / CJK 占格 / 鼠标与光标形状。 */
public class EmuTest {

    static int fails = 0;

    static void check(String name, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + name + (ok ? "" : "   -> " + detail));
        if (!ok) {
            fails++;
        }
    }

    static TerminalEmulator mk() {
        return new TerminalEmulator(10, 4, 100, 0xFFE6E6E6, 0xFF101014);
    }

    static void feed(TerminalEmulator e, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        e.append(b, b.length);
    }

    static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    static String lineText(TerminalEmulator e, int row) {
        return textOf(e.getLine(row));
    }

    static String textOf(TerminalEmulator.Line line) {
        StringBuilder sb = new StringBuilder();
        for (int cp : line.text) {
            sb.appendCodePoint(cp == 0 ? ' ' : cp);
        }
        return sb.toString();
    }

    public static void main(String[] args) {
        // 1) DEC 特殊图形字符集（vim 分屏边框 / listchars）
        TerminalEmulator e = mk();
        feed(e, "\u001b(0lqqqk\u001b(B");
        String line = lineText(e, 0);
        check("DEC charset maps line drawing",
                line.startsWith("┌───┐"),
                "got: " + line);

        // 2) 延迟换行：写满最后一列不立刻换行，下一个字符才换
        e = mk();
        feed(e, "0123456789");
        check("pending wrap: cursor stays in last col",
                e.getCursorRow() == 0 && e.getCursorCol() == 9,
                "row=" + e.getCursorRow() + " col=" + e.getCursorCol());
        feed(e, "A");
        check("pending wrap: next char wraps",
                e.getCursorRow() == 1 && lineText(e, 0).startsWith("0123456789")
                        && lineText(e, 1).startsWith("A"),
                "row0=" + lineText(e, 0) + " row1=" + lineText(e, 1));

        // 3) DECAWM off：写满后原地覆盖
        e = mk();
        feed(e, "\u001b[?7l0123456789AB");
        check("autowrap off overwrites last col",
                lineText(e, 0).startsWith("012345678B") && lineText(e, 1).charAt(0) == ' ',
                "row0=" + lineText(e, 0));
        feed(e, "\u001b[?7hXY");
        // 光标停在最后一格时先覆盖写入，再进入 pending wrap；下一个字符才换行
        check("autowrap back on",
                lineText(e, 0).startsWith("012345678X") && e.getCursorRow() == 1
                        && lineText(e, 1).startsWith("Y"),
                "row0=" + lineText(e, 0) + " row1=" + lineText(e, 1) + " row=" + e.getCursorRow());

        // 4) CJK 占两格，占位格为 0
        e = mk();
        feed(e, "中文a");
        TerminalEmulator.Line l = e.getLine(0);
        check("CJK width",
                l.text[0] == '中' && l.text[1] == 0 && l.text[2] == '文'
                        && l.text[3] == 0 && l.text[4] == 'a' && e.getCursorCol() == 5,
                "col=" + e.getCursorCol());

        // 5) CJK + 行尾：宽字符只剩一格时先换行再画
        e = mk();
        feed(e, "\u001b[1;10H中");
        check("wide char at last col wraps first",
                e.getCursorRow() == 1 && lineText(e, 1).startsWith("中") && e.getCursorCol() == 2,
                "row=" + e.getCursorRow() + " row1=" + lineText(e, 1) + " col=" + e.getCursorCol());

        // 6) DECSCUSR
        e = mk();
        feed(e, "\u001b[6 q");
        check("DECSCUSR", e.getCursorShape() == 6, "shape=" + e.getCursorShape());

        // 7) 鼠标模式与 SGR 上报
        e = mk();
        feed(e, "\u001b[?1002h\u001b[?1006h");
        check("mouse tracking on", e.isMouseTracking() && e.isMouseSgr(), "");
        check("mouse press", "\u001b[<0;5;3M".equals(e.mouseReport(0, 5, 3, false, false)),
                "got: " + e.mouseReport(0, 5, 3, false, false));
        check("mouse motion", "\u001b[<32;5;3M".equals(e.mouseReport(0, 5, 3, false, true)),
                "got: " + e.mouseReport(0, 5, 3, false, true));
        check("mouse release", "\u001b[<0;5;3m".equals(e.mouseReport(0, 5, 3, true, false)),
                "got: " + e.mouseReport(0, 5, 3, true, false));
        feed(e, "\u001b[?1002l\u001b[?1006l");
        check("mouse off -> null", e.mouseReport(0, 5, 3, false, false) == null, "");

        // 8) 焦点上报开关
        e = mk();
        feed(e, "\u001b[?1004h");
        check("focus report on", e.isFocusReport(), "");
        feed(e, "\u001b[?1004l");
        check("focus report off", !e.isFocusReport(), "");

        // 9) 备用屏滚动不进 scrollback
        e = mk();
        for (int i = 0; i < 20; i++) {
            feed(e, "line" + i + "\r\n");
        }
        int before = e.getScrollbackCount();
        check("scrollback grows on main screen", before > 0, "count=" + before);
        feed(e, "\u001b[?1049h");
        for (int i = 0; i < 10; i++) {
            feed(e, "alt" + i + "\r\n");
        }
        check("alt screen keeps scrollback clean",
                e.getScrollbackCount() == before,
                "count=" + e.getScrollbackCount() + " before=" + before);
        feed(e, "\u001b[?1049l");
        check("main screen restored",
                lineText(e, 0).startsWith("line"),
                "row0=" + lineText(e, 0));

        // 10) SO/SI 切换 G1
        e = mk();
        feed(e, "\u001b)0\u000el\u000f");
        check("SO/SI selects G1 charset",
                lineText(e, 0).startsWith("┌"),
                "row0=" + lineText(e, 0));

        // 11) CPR 依旧正确（含 pendingWrap 状态下）
        e = mk();
        feed(e, "\u001b[3;5H\u001b[6n");
        check("CPR after cursor move", cprOf(e).equals("3;5"), "reply=" + cprOf(e));

        // 12) 变矮：光标（提示符）必须留在屏幕上，被裁掉的行进 scrollback
        e = mk();
        for (int i = 0; i < 8; i++) {
            feed(e, "L" + i + "\r\n");
        }
        int sbBefore = e.getScrollbackCount();
        e.resize(10, 2);
        check("shrink keeps cursor visible",
                e.getCursorRow() < 2 && e.getCursorRow() >= 0,
                "row=" + e.getCursorRow());
        check("shrink preserves scrollback",
                e.getScrollbackCount() >= sbBefore,
                "count=" + e.getScrollbackCount() + " before=" + sbBefore);

        // 13) 变高：内容不跟着跳，空白补在下面（xterm 行为）
        e = mk();
        feed(e, "top\r\n");
        e.resize(10, 6);
        check("grow keeps content anchored at top",
                lineText(e, 0).startsWith("top") && lineText(e, 5).trim().isEmpty(),
                "row0=" + lineText(e, 0));

        // 14) ESC # 8（DECALN）整屏填 E，且参数字节不能漏成可见字符
        e = mk();
        feed(e, "\u001b#8");
        check("DECALN fills screen with E",
                lineText(e, 0).equals("EEEEEEEEEE") && lineText(e, 3).equals("EEEEEEEEEE"),
                "row0=" + lineText(e, 0));

        // 15) ESC % G（选 UTF-8）不能把 G 打到屏幕上
        e = mk();
        feed(e, "\u001b%Gab");
        check("ESC % G consumes its argument",
                lineText(e, 0).startsWith("ab"),
                "row0=" + lineText(e, 0));

        // 16) DECSTR 软复位：SGR、滚动区、自动换行都回到默认
        e = mk();
        feed(e, "\u001b[41;1mX");                 // X 带红底 + 粗体
        feed(e, "\u001b[2;3r\u001b[?7l");          // 设滚动区、关自动换行
        feed(e, "\u001b[1;1H\u001b[!pY");          // 软复位后写 Y
        TerminalEmulator.Line l0 = e.getLine(0);
        check("DECSTR resets SGR", l0.bg[1] == 0xFF101014 && l0.attr[1] == 0,
                "bg=" + Integer.toHexString(l0.bg[1]) + " attr=" + l0.attr[1]);
        check("DECSTR re-enables autowrap", e.isAutowrap(), "");

        e = mk();
        feed(e, "A\r\nB\r\nC\r\nD");
        feed(e, "\u001b[2;3r");
        feed(e, "\u001b[!p");
        feed(e, "\u001b[4;1H\n");                   // 在最后一行换行：滚动区若已复位，整屏滚
        check("DECSTR resets scroll region",
                lineText(e, 0).startsWith("B"),
                "row0=" + lineText(e, 0));

        // 17) 原点模式：CUP 的行号相对滚动区顶部
        e = mk();
        feed(e, "\u001b[2;4r\u001b[?6h\u001b[1;1HX");
        check("origin mode: CUP row relative to margin",
                lineText(e, 1).startsWith("X"),
                "row1=" + lineText(e, 1) + " row0=" + lineText(e, 0));
        feed(e, "\u001b[?6l\u001b[1;1HY");
        check("origin mode off: CUP back to absolute",
                lineText(e, 0).startsWith("Y"),
                "row0=" + lineText(e, 0));

        // 18) SGR 冒号式真彩：38:2::R:G:B（第二个子参数是色彩空间，常为空）
        e = mk();
        feed(e, "\u001b[38:2::255:0:0mX");
        check("SGR colon truecolor",
                e.getLine(0).fg[0] == 0xFFFF0000,
                "fg=" + Integer.toHexString(e.getLine(0).fg[0]));

        // 19) CSI > 4 ; 2 m 是 modifyOtherKeys，不能当成 SGR
        e = mk();
        feed(e, "\u001b[>4;2mX");
        check("modifyOtherKeys is not SGR",
                e.getLine(0).attr[0] == 0,
                "attr=" + e.getLine(0).attr[0]);

        // 20) 制表位：HTS 设点、TBC 清全部、CHT 右跳
        e = mk();
        feed(e, "\u001b[4G\u001bH\u001b[1;1H\tX");
        check("HTS sets a custom tab stop",
                lineText(e, 0).charAt(3) == 'X',
                "row0=[" + lineText(e, 0) + "]");
        e = mk();
        feed(e, "\u001b[3g\tX");
        check("TBC 3 clears all tab stops",
                lineText(e, 0).charAt(9) == 'X',
                "row0=[" + lineText(e, 0) + "]");

        // 21) 组合字符：声调不占格，挂在前一格
        e = mk();
        feed(e, "e\u0301x");
        check("combining mark merges into previous cell",
                e.getCursorCol() == 2
                        && "\u0301".equals(e.getLine(0).extraAt(0))
                        && lineText(e, 0).startsWith("ex"),
                "col=" + e.getCursorCol() + " extra=" + e.getLine(0).extraAt(0));

        // 22) 删掉宽字符的一半时，另一半也不能留在屏幕上
        e = mk();
        feed(e, "\u4e2d\u6587\u001b[1;4H\u001b[1P");
        TerminalEmulator.Line lw = e.getLine(0);
        check("DCH does not leave half a wide char",
                lw.text[2] == ' ' && lw.text[3] == ' ',
                "text2=" + lw.text[2] + " text3=" + lw.text[3]);

        // 23) BCE：\e[K 用当前背景色擦（xterm-256color 的 bce）
        e = mk();
        feed(e, "\u001b[44m\u001b[K");
        check("BCE erases with current background",
                e.getLine(0).bg[0] == 0xFF2472C8,
                "bg=" + Integer.toHexString(e.getLine(0).bg[0]));

        // 24) 变窄时宽字符正好卡在边界上：整个字符挪到续行，不留半个字形
        TerminalEmulator w = new TerminalEmulator(20, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(w, "012345678中文abc");            // 中 的头在第 9 列
        w.resize(10, 4);
        TerminalEmulator.Line lw0 = w.getLine(0);
        TerminalEmulator.Line lw1 = w.getLine(1);
        check("shrink width repairs split wide char",
                lw0.text[8] == '8'
                        && lw1.text[0] == '中' && lw1.text[1] == 0
                        && lw1.text[2] == '文' && lw1.text[3] == 0,
                "r0_8=" + lw0.text[8] + " r1=" + lw1.text[0] + "," + lw1.text[1]
                        + "," + lw1.text[2] + "," + lw1.text[3]);

        // 25) DL（删除行）在子滚动区里必须真正"上移+底部补空"，
        //     且不能因为 arraycopy 搬引用 + 原地 blank 让行对象别名共享
        //     （曾实测：vim 滚轮每个 tick 发 DL 3，屏幕内容以 3 行为周期重复平铺）
        TerminalEmulator d = new TerminalEmulator(8, 10, 100, 0xFFE6E6E6, 0xFF101014);
        for (int r = 1; r <= 10; r++) {
            feed(d, "\u001b[" + r + ";1HR" + r);
        }
        feed(d, "\u001b[1;9r\u001b[1;1H\u001b[3M\u001b[1;10r");
        String[] afterDl = new String[10];
        for (int r = 0; r < 10; r++) {
            afterDl[r] = lineText(d, r).trim();
        }
        check("DL3 in region 1..9 shifts tail up, keeps row 10",
                afterDl[0].equals("R4") && afterDl[3].equals("R7")
                        && afterDl[6].isEmpty() && afterDl[9].equals("R10"),
                java.util.Arrays.toString(afterDl));
        feed(d, "\u001b[7;1HNEW7\u001b[8;1HNEW8\u001b[9;1HNEW9");
        check("DL vacated rows do not alias shifted rows",
                lineText(d, 3).trim().equals("R7")
                        && lineText(d, 6).trim().equals("NEW7")
                        && !lineText(d, 3).contains("NEW"),
                "r4=" + lineText(d, 3).trim() + " r7=" + lineText(d, 6).trim());

        // 26) IL（插入行）同样：下方内容下移、末尾行被挤掉，不能出现别名
        TerminalEmulator il = new TerminalEmulator(8, 10, 100, 0xFFE6E6E6, 0xFF101014);
        for (int r = 1; r <= 10; r++) {
            feed(il, "\u001b[" + r + ";1HR" + r);
        }
        feed(il, "\u001b[1;9r\u001b[1;1H\u001b[2L\u001b[1;10r");
        // 区域 1..9 里插 2 行：头两行空，R1..R7 下移，R8/R9 被挤出区域，row10 不动
        check("IL2 in region 1..9 shifts down, drops region bottom",
                lineText(il, 0).trim().isEmpty()
                        && lineText(il, 1).trim().isEmpty()
                        && lineText(il, 2).trim().equals("R1")
                        && lineText(il, 8).trim().equals("R7")
                        && lineText(il, 9).trim().equals("R10"),
                "r1=" + lineText(il, 0).trim() + " r3=" + lineText(il, 2).trim()
                        + " r9=" + lineText(il, 8).trim());
        feed(il, "\u001b[1;1HT0P");
        check("IL vacated rows do not alias shifted rows",
                lineText(il, 2).trim().equals("R1") && lineText(il, 0).trim().equals("T0P"),
                "r1=" + lineText(il, 0).trim() + " r3=" + lineText(il, 2).trim());

        // 27) reflow：变窄时右端内容折成续行（不截断），变宽时拼回
        TerminalEmulator rf = new TerminalEmulator(20, 6, 100, 0xFFE6E6E6, 0xFF101014);
        feed(rf, "0123456789ABCDEFGH1234567890abcd");          // 32 列 → 折成 20+12
        check("27a wrap at 20 cols",
                lineText(rf, 0).startsWith("0123456789ABCDEFGH12")
                        && lineText(rf, 1).startsWith("34567890abcd"),
                "r0=" + lineText(rf, 0) + " r1=" + lineText(rf, 1));
        rf.resize(10, 6);
        // 内容不足一屏：底部对齐推出顶部对齐，32 字符折成 10+10+10+2 四块
        String r0 = lineText(rf, 0).trim();
        String r1 = lineText(rf, 1).trim();
        String r2 = lineText(rf, 2).trim();
        String r3 = lineText(rf, 3).trim();
        check("27b narrow folds into wrapped rows",
                r0.equals("0123456789") && r1.equals("ABCDEFGH12")
                        && r2.equals("34567890ab") && r3.equals("cd"),
                "r0=" + r0 + " r1=" + r1 + " r2=" + r2 + " r3=" + r3);
        rf.resize(20, 6);
        check("27c widen rejoins wrapped lines",
                lineText(rf, 0).startsWith("0123456789ABCDEFGH12")
                        && lineText(rf, 1).startsWith("34567890abcd"),
                "r0=" + lineText(rf, 0) + " r1=" + lineText(rf, 1));

        // 28) 显式 \r\n 结束的行不能被 reflow 误拼
        TerminalEmulator ex = new TerminalEmulator(20, 6, 100, 0xFFE6E6E6, 0xFF101014);
        feed(ex, "ab\r\ncd");
        ex.resize(10, 6);
        ex.resize(20, 6);
        check("explicit newline rows stay separate",
                lineText(ex, 0).startsWith("ab") && lineText(ex, 1).startsWith("cd")
                        && lineText(ex, 1).charAt(2) == ' ',
                "r0=" + lineText(ex, 0) + " r1=" + lineText(ex, 1));

        // 29) 转屏往返（宽→窄→宽）内容零丢失：长行 + 显式换行混合
        TerminalEmulator rot = new TerminalEmulator(40, 10, 100, 0xFFE6E6E6, 0xFF101014);
        StringBuilder longLine = new StringBuilder();
        for (int i = 0; i < 90; i++) {
            longLine.append((char) ('A' + i % 26));
        }
        feed(rot, longLine + "\r\nprompt$ ");
        String tail = longLine.substring(78);                 // 前 78 列进 scrollback（10 行屏）
        rot.resize(20, 10);
        rot.resize(40, 10);
        // 全量文本：屏幕 + scrollback 拼起来必须包含整条长行
        StringBuilder all = new StringBuilder();
        for (int i = 0; i < rot.getScrollbackCount(); i++) {
            all.append(textOf(rot.getScrollbackLine(i)));
        }
        for (int r = 0; r < 10; r++) {
            all.append(textOf(rot.getLine(r)));
        }
        check("rotation roundtrip loses nothing",
                all.toString().contains(longLine.toString())
                        && all.toString().contains("prompt$ "),
                "sb=" + rot.getScrollbackCount() + " all=" + all);
        check("rotation roundtrip tail intact",
                all.toString().contains(tail + "prompt$ ")
                        || all.toString().replace(" ", "").contains((tail + "prompt$ ").replace(" ", "")),
                "tail=" + tail);

        // 30) 转屏往返不能在行之间插入空白行：屏幕行是满宽的（尾部大量填充空格），
        //     reflow 若把填充空格当内容，窄屏下每个短行后面都会折出整行空白的续行
        TerminalEmulator gap = new TerminalEmulator(131, 23, 200, 0xFFE6E6E6, 0xFF101014);
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            body.append("help line ").append(i).append("\r\n");
        }
        body.append("$ ");
        feed(gap, body.toString());
        gap.resize(62, 60);
        StringBuilder portrait = new StringBuilder();
        int nonEmpty = 0;
        for (int r = 0; r < gap.getRows(); r++) {
            String s = lineText(gap, r).trim();
            if (!s.isEmpty()) {
                portrait.append(s).append('|');
                nonEmpty++;
            }
        }
        check("portrait reflow inserts no blank rows",
                portrait.toString().equals("help line 0|help line 1|help line 2|help line 3|"
                        + "help line 4|help line 5|$|") && nonEmpty == 7,
                "rows=" + nonEmpty + " [" + portrait + "]");
        gap.resize(131, 23);
        StringBuilder back = new StringBuilder();
        for (int r = 0; r < 7; r++) {
            back.append(lineText(gap, r).trim()).append('|');
        }
        check("landscape reflow keeps rows adjacent",
                back.toString().equals("help line 0|help line 1|help line 2|help line 3|"
                        + "help line 4|help line 5|$|"),
                "[" + back + "]");

        // 31) 用户敲的空回车（真正的空行）在重排后必须还在
        TerminalEmulator eb = new TerminalEmulator(40, 8, 100, 0xFFE6E6E6, 0xFF101014);
        feed(eb, "a\r\n\r\nb");
        eb.resize(10, 8);
        eb.resize(40, 8);
        check("empty line survives reflow",
                lineText(eb, 0).trim().equals("a")
                        && lineText(eb, 1).trim().isEmpty()
                        && lineText(eb, 2).trim().equals("b"),
                "r0=[" + lineText(eb, 0).trim() + "] r1=[" + lineText(eb, 1).trim()
                        + "] r2=[" + lineText(eb, 2).trim() + "]");

        // 32) 光标停在行尾空格里时，那段空格不能被当成填充剥掉（否则光标位置会错）
        TerminalEmulator ec = new TerminalEmulator(20, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(ec, "abc   ");
        ec.resize(20, 4);                                   // 同宽不同高，走 resizeHeight
        ec.resize(40, 4);                                   // 变宽：abc + 3 空格保留，光标在第 6 列
        check("cursor in trailing spaces keeps position",
                lineText(ec, 0).trim().equals("abc") && ec.getCursorCol() == 6,
                "r0=[" + lineText(ec, 0).trim() + "] col=" + ec.getCursorCol());

        // 33) 粘贴净化：CRLF 归一、控制字符剔除、TAB 保留、上限截断
        check("sanitize normalizes CRLF to CR",
                dev.dualterm.util.PasteSanitize.sanitize("a\r\nb").equals("a\rb")
                        && dev.dualterm.util.PasteSanitize.sanitize("a\nb\nc").equals("a\rb\rc"),
                "[" + dev.dualterm.util.PasteSanitize.sanitize("a\r\nb") + "]");
        // ESC 剔除后剩下的可见字符保留（xterm paste-controls=off 同款）
        check("sanitize strips escape sequences",
                dev.dualterm.util.PasteSanitize.sanitize("\u001b[201~abc\u001b]0;x").equals("[201~abc]0;x"),
                "[" + dev.dualterm.util.PasteSanitize.sanitize("\u001b[201~abc\u001b]0;x") + "]");
        check("sanitize keeps tab drops DEL",
                dev.dualterm.util.PasteSanitize.sanitize("a\tb\u007fc").equals("a\tbc"),
                "[" + dev.dualterm.util.PasteSanitize.sanitize("a\tb\u007fc") + "]");
        check("sanitize counts CRLF lines once",
                dev.dualterm.util.PasteSanitize.countLines(dev.dualterm.util.PasteSanitize.sanitize("a\r\nb\r\nc")) == 3,
                "lines=" + dev.dualterm.util.PasteSanitize.countLines(dev.dualterm.util.PasteSanitize.sanitize("a\r\nb\r\nc")));
        check("sanitize truncates oversize paste",
                dev.dualterm.util.PasteSanitize.sanitize(repeat('a', 600 * 1024)).length()
                        == dev.dualterm.util.PasteSanitize.MAX_LENGTH,
                "len=" + dev.dualterm.util.PasteSanitize.sanitize(repeat('a', 600 * 1024)).length());

        // 34) 复制裁尾部空行：整屏只用前几行时，后面是屏幕填充不是内容
        TerminalEmulator ct = new TerminalEmulator(20, 10, 100, 0xFFE6E6E6, 0xFF101014);
        feed(ct, "line1\r\nline2");
        check("copy screen trims trailing blank rows",
                ct.getScreenText().equals("line1\nline2\n"),
                "[" + ct.getScreenText() + "]");

        // 35) 中间空行（用户敲的空回车）必须保留
        feed(ct, "\r\n\r\nafter-blank");
        check("copy keeps interior blank lines",
                ct.getScreenText().equals("line1\nline2\n\nafter-blank\n"),
                "[" + ct.getScreenText() + "]");

        // 36) getText 同样裁尾部空行、保留中间空行
        TerminalEmulator cg = new TerminalEmulator(20, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(cg, "top\r\n\r\nbottom");
        check("copy all keeps interior blanks trims tail",
                cg.getText().equals("top\n\nbottom\n"),
                "[" + cg.getText() + "]");

        // 37) 选区：单行局部列范围（20 列避免 "hello world" 触发折行）
        TerminalEmulator sl = new TerminalEmulator(20, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(sl, "hello world\r\nsecond line");
        check("selection partial line",
                sl.getSelectionText(0, 0, 0, 4).equals("hello\n"),
                "[" + sl.getSelectionText(0, 0, 0, 4) + "]");

        // 38) 选区：起止顺序自动归一
        check("selection normalizes reversed order",
                sl.getSelectionText(0, 4, 0, 0).equals("hello\n"),
                "[" + sl.getSelectionText(0, 4, 0, 0) + "]");

        // 39) 选区：跨行（行尾填充剥除，取到第二行第 2 列止）
        check("selection spans rows trims padding",
                sl.getSelectionText(0, 6, 1, 2).equals("world\nsec\n"),
                "[" + sl.getSelectionText(0, 6, 1, 2) + "]");

        // 40) 选区：软换行拼接——满行折行的内容复制回一个逻辑行
        // （终点行照全工程复制口径补结尾 \n）
        TerminalEmulator sw = new TerminalEmulator(10, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(sw, "abcdefghijk");     // 11 列内容 → abcdefghij + k（wrapped）
        check("selection joins soft-wrapped lines",
                sw.getSelectionText(0, 0, 1, 9).equals("abcdefghijk\n"),
                "[" + sw.getSelectionText(0, 0, 1, 9) + "]");

        // 41) 选区：终点落在软换行块中间 → 换行标记截断
        check("selection end mid-wrap adds newline",
                sw.getSelectionText(0, 0, 0, 3).equals("abcd\n"),
                "[" + sw.getSelectionText(0, 0, 0, 3) + "]");

        // 42) 选区：宽字符——起点落在占位尾格上要收拢到头格
        TerminalEmulator wc = new TerminalEmulator(10, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(wc, "中文");
        check("selection wide char tail-cell clamp",
                wc.getSelectionText(0, 1, 0, 3).equals("中文\n"),
                "[" + wc.getSelectionText(0, 1, 0, 3) + "]");

        // 43) 选区：组合字符随主格取出（分解形式：e + U+0301，不做 NFC 合成）
        TerminalEmulator cc = new TerminalEmulator(10, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(cc, "e\u0301x");
        check("selection keeps combining chars",
                cc.getSelectionText(0, 0, 0, 0).equals("e\u0301\n"),
                "[" + cc.getSelectionText(0, 0, 0, 0) + "]");

        // 44) 选区：可见空格不剥（反显空格是内容）
        TerminalEmulator rv = new TerminalEmulator(10, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(rv, "ab\u001b[7m  \u001b[0mcd");
        check("selection keeps reverse-video spaces",
                rv.getSelectionText(0, 0, 0, 9).equals("ab  cd\n"),
                "[" + rv.getSelectionText(0, 0, 0, 9) + "]");

        // 45) 选区：全局行号在 scrollback 逐出后保持稳定，逐出部分自动消失
        // （终点列给行尾 9，整行都在选区内）
        TerminalEmulator ev = new TerminalEmulator(10, 3, 2, 0xFFE6E6E6, 0xFF101014);
        feed(ev, "L0\r\nL1\r\nL2\r\nL3\r\nL4\r\nL5");   // L0 挤出 scrollback
        check("global row stable after eviction",
                ev.getEvictedRows() == 1
                        && ev.getSelectionText(1, 0, 3, 9).equals("L1\nL2\nL3\n"),
                "evicted=" + ev.getEvictedRows()
                        + " [" + ev.getSelectionText(1, 0, 3, 9) + "]");
        check("selection skips evicted head",
                ev.getSelectionText(0, 0, 3, 9).equals("L1\nL2\nL3\n"),
                "[" + ev.getSelectionText(0, 0, 3, 9) + "]");

        // 46) 逐出继续推进：被逐出的全局行号只会消失，不会错配到新内容
        feed(ev, "\r\nL6");   // L1 再被挤出
        check("global rows monotonic across more eviction",
                ev.getEvictedRows() == 2
                        && ev.getSelectionText(2, 0, 4, 9).equals("L2\nL3\nL4\n"),
                "evicted=" + ev.getEvictedRows()
                        + " [" + ev.getSelectionText(2, 0, 4, 9) + "]");

        // ---- 长按选词 ----
        // "ls -la /data/local/tmp"：local 在 13..17
        TerminalEmulator wd = new TerminalEmulator(40, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(wd, "ls -la /data/local/tmp");

        // 47) 长按落在词中间 → 取整词（标点 / 空白是边界）
        int[] wseg = wd.wordSelectionAt(0, 14);
        check("word selection on path segment",
                Arrays.equals(wseg, new int[]{0, 13, 0, 17})
                        && wd.getSelectionText(wseg[0], wseg[1], wseg[2], wseg[3])
                                .equals("local\n"),
                Arrays.toString(wseg) + " ["
                        + wd.getSelectionText(wseg[0], wseg[1], wseg[2], wseg[3]) + "]");

        // 48) 标点自成一词
        int[] wp = wd.wordSelectionAt(0, 3);
        check("word selection punctuation run",
                Arrays.equals(wp, new int[]{0, 3, 0, 3})
                        && wd.getSelectionText(wp[0], wp[1], wp[2], wp[3]).equals("-\n"),
                Arrays.toString(wp) + " [" + wd.getSelectionText(wp[0], wp[1], wp[2], wp[3]) + "]");

        // 49) 落在空白上 → 单格（上层退化为空选区，不弹浮动条）
        int[] ws = wd.wordSelectionAt(0, 6);
        check("word selection whitespace is single cell",
                Arrays.equals(ws, new int[]{0, 6, 0, 6}), Arrays.toString(ws));

        // 50) CJK 逐字成词；尾格触点收拢到头格
        TerminalEmulator cj = new TerminalEmulator(20, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(cj, "中文abc");
        int[] wc1 = cj.wordSelectionAt(0, 0);
        int[] wc2 = cj.wordSelectionAt(0, 3);   // 文 的尾格
        int[] wc3 = cj.wordSelectionAt(0, 5);
        check("word selection CJK per char",
                Arrays.equals(wc1, new int[]{0, 0, 0, 1})
                        && cj.getSelectionText(wc1[0], wc1[1], wc1[2], wc1[3]).equals("中\n"),
                Arrays.toString(wc1));
        check("word selection CJK tail cell snaps to head",
                Arrays.equals(wc2, new int[]{0, 2, 0, 3})
                        && cj.getSelectionText(wc2[0], wc2[1], wc2[2], wc2[3]).equals("文\n"),
                Arrays.toString(wc2));
        check("word selection ascii after CJK",
                Arrays.equals(wc3, new int[]{0, 4, 0, 6})
                        && cj.getSelectionText(wc3[0], wc3[1], wc3[2], wc3[3]).equals("abc\n"),
                Arrays.toString(wc3));

        // 51) 软换行：折到下一行的词拼回同一逻辑行（词跨行）
        TerminalEmulator wr = new TerminalEmulator(10, 4, 100, 0xFFE6E6E6, 0xFF101014);
        feed(wr, "abcdefghijk");     // abcdefghij + k（wrapped）
        int[] ww = wr.wordSelectionAt(1, 0);
        check("word selection spans soft wrap",
                Arrays.equals(ww, new int[]{0, 0, 1, 0})
                        && wr.getSelectionText(ww[0], ww[1], ww[2], ww[3])
                                .equals("abcdefghijk\n"),
                Arrays.toString(ww) + " ["
                        + wr.getSelectionText(ww[0], ww[1], ww[2], ww[3]) + "]");

        // 52) scrollback 行：用全局行号定位（ev 在 46) 后已逐出 2 行）
        int[] wg = ev.wordSelectionAt(2, 0);
        check("word selection on scrollback global row",
                Arrays.equals(wg, new int[]{2, 0, 2, 1})
                        && ev.getSelectionText(wg[0], wg[1], wg[2], wg[3]).equals("L2\n"),
                Arrays.toString(wg) + " ["
                        + ev.getSelectionText(wg[0], wg[1], wg[2], wg[3]) + "]");

        // ---- resize 往返的折行恢复 ----

        // 53) 变矮再变高：被挤进 scrollback 的行回到屏幕（弹键盘/转屏往返幂等）
        TerminalEmulator rz = new TerminalEmulator(35, 19, 100, 0xFFE6E6E6, 0xFF101014);
        feed(rz, ":prompt-long-path-here $ seq -s. 1 20\r\n"
                + "01.02.03.04.05.06.07.08.09.10.11.12.13.14.15.16.17.18.19.20\r\n");
        String beforeRz = rz.getScreenText();
        int cyBefore = rz.getCursorRow();
        rz.resize(35, 4);
        rz.resize(35, 19);
        check("shrink-grow roundtrip is idempotent",
                beforeRz.equals(rz.getScreenText()) && cyBefore == rz.getCursorRow()
                        && rz.getScrollbackCount() == 0,
                "sb=" + rz.getScrollbackCount() + " cursor=" + rz.getCursorRow());

        // 54) 仍折行时按新宽度重新分割（逻辑行不变、分段边界改变）
        String rlLine = "abcdefghijklmnopqrstuvwxyz0123456789"
                + "abcdefghijklmnopqrstuvwxyz0123456789"
                + "abcdefghijklmnopqrstuvwxyz0123456789";   // 108 字符
        TerminalEmulator rw = new TerminalEmulator(35, 8, 100, 0xFFE6E6E6, 0xFF101014);
        feed(rw, rlLine + "\r\n");
        int seg35 = lineText(rw, 0).length();
        String text35 = rw.getSelectionText(0, 0, 7, 34).replace("\n", "");
        rw.resize(76, 8);
        int seg76 = lineText(rw, 0).length();
        String text76 = rw.getSelectionText(0, 0, 7, 75).replace("\n", "");
        rw.resize(20, 8);
        int seg20 = lineText(rw, 0).length();
        String text20 = rw.getSelectionText(0, 0, 7, 19).replace("\n", "");
        check("re-wrapped line re-splits at each width",
                seg35 == 35 && seg76 == 76 && seg20 == 20
                        && text35.equals(rlLine) && text76.equals(rlLine)
                        && text20.equals(rlLine),
                "seg=" + seg35 + "/" + seg76 + "/" + seg20
                        + " len=" + text35.length() + "/" + text76.length()
                        + "/" + text20.length());

        // 55) 重新分割不劈开宽字符（CJK 行在 35/76/20 列下取文本一致）
        String cjk = "中文宽字符测 试.0123456789.中文宽字符测 试.0123456789.中文宽字符测 试";
        TerminalEmulator rc = new TerminalEmulator(35, 8, 100, 0xFFE6E6E6, 0xFF101014);
        feed(rc, cjk + "\r\n");
        String cjk35 = rc.getSelectionText(0, 0, 7, 34).replace("\n", "");
        rc.resize(76, 8);
        String cjk76 = rc.getSelectionText(0, 0, 7, 75).replace("\n", "");
        rc.resize(20, 8);
        String cjk20 = rc.getSelectionText(0, 0, 7, 19).replace("\n", "");
        check("re-wrap never splits wide chars",
                cjk35.equals(cjk) && cjk76.equals(cjk) && cjk20.equals(cjk),
                "35=" + cjk35 + " | 76=" + cjk76 + " | 20=" + cjk20);

        // ---- OSC 52 写剪贴板 ----

        // 56) 基本写入：BEL 终止，"hello" 编码后落 sink
        check("osc52 basic write",
                osc52Of("\u001b]52;c;aGVsbG8=\u0007").equals("hello"),
                "[" + osc52Of("\u001b]52;c;aGVsbG8=\u0007") + "]");

        // 57) ST（ESC \）终止同样生效
        check("osc52 st terminator",
                osc52Of("\u001b]52;c;Zm9v\u001b\\").equals("foo"),
                "[" + osc52Of("\u001b]52;c;Zm9v\u001b\\") + "]");

        // 58) 其它目标忽略（c2 是「主选区」，我们不回读、也不当系统剪贴板写）
        check("osc52 target c2 ignored",
                osc52Of("\u001b]52;c2;aGVsbG8=\u0007").isEmpty(),
                "[" + osc52Of("\u001b]52;c2;aGVsbG8=\u0007") + "]");

        // 59) 查询（数据为 ?）不支持：不回读剪贴板也不应答
        check("osc52 query ignored",
                osc52Of("\u001b]52;c;?\u0007").isEmpty()
                        && queryReplyOf(mk(), "\u001b]52;c;?\u0007").isEmpty(),
                "[" + osc52Of("\u001b]52;c;?\u0007") + "]");

        // 60) 空 base64 / 解不动的数据整体忽略
        check("osc52 empty data ignored",
                osc52Of("\u001b]52;c;\u0007").isEmpty(),
                "[" + osc52Of("\u001b]52;c;\u0007") + "]");
        check("osc52 bad base64 ignored",
                osc52Of("\u001b]52;c;!!!not-base64!!!\u0007").isEmpty(),
                "[" + osc52Of("\u001b]52;c;!!!not-base64!!!\u0007") + "]");

        // 61) MIME 宽容解码：发送方夹的换行不影响结果
        check("osc52 mime lenient",
                osc52Of("\u001b]52;c;aGVs\nbG8=\u0007").equals("hello"),
                "[" + osc52Of("\u001b]52;c;aGVs\nbG8=\u0007") + "]");

        // 62) 多字节 UTF-8：中文原文 → base64 → 解回原文
        check("osc52 utf8 roundtrip",
                osc52Of("\u001b]52;c;" + b64("你好") + "\u0007").equals("你好"),
                "[" + osc52Of("\u001b]52;c;" + b64("你好") + "\u0007") + "]");

        // 63) 解码后 > 64KB 截断
        String big = b64(repeat('x', 70000));
        String clipped = osc52Of("\u001b]52;c;" + big + "\u0007");
        check("osc52 64KB clamp",
                clipped.length() == 65536 && clipped.charAt(65535) == 'x',
                "len=" + clipped.length());

        // 64) OSC 序列本身超 100KB：整体丢弃，半截 base64 不落 sink
        String huge = b64(repeat('y', 200000));   // base64 ≈ 267KB > 100KB 缓冲
        check("osc52 oversized sequence dropped",
                osc52Of("\u001b]52;c;" + huge + "\u0007").isEmpty(),
                "len=" + osc52Of("\u001b]52;c;" + huge + "\u0007").length());

        // 65) 超长序列丢弃后，后续正常 OSC 52 不受牵连
        check("osc52 recovers after overflow",
                osc52Of("\u001b]52;c;" + huge + "\u0007" + "\u001b]52;c;aGVsbG8=\u0007")
                        .equals("hello"),
                "[" + osc52Of("\u001b]52;c;" + huge + "\u0007" + "\u001b]52;c;aGVsbG8=\u0007") + "]");

        // 66) 其它 OSC 行为不回归：改标题依旧忽略、颜色查询依旧应答
        TerminalEmulator q = mk();
        check("osc52 leaves other osc untouched",
                queryReplyOf(q, "\u001b]10;?\u0007").startsWith("10;rgb:")
                        && osc52Of("\u001b]0;title\u0007").isEmpty(),
                "[" + queryReplyOf(q, "\u001b]10;?\u0007") + "]");

        // ---- 无障碍：逻辑行文本 ----

        // 67) 折行链拼回一条逻辑行（节点文本不该被视口宽度切断）
        TerminalEmulator a11y = new TerminalEmulator(20, 6, 50, 0xFFE6E6E6, 0xFF101014);
        String a11yLine = "0123456789012345678901234567890123456789";   // 40 字符，20 列折两行
        feed(a11y, a11yLine + "\r\n");
        int a11yBase = a11y.getEvictedRows();
        check("a11y logical line joins wrapped rows",
                a11y.getLogicalLineText(a11yBase).equals(a11yLine),
                "[" + a11y.getLogicalLineText(a11yBase) + "]");

        // 68) 续行标记：第二行是续行，第一行不是
        check("a11y wrapped continuation flags",
                !a11y.isWrappedContinuation(a11yBase)
                        && a11y.isWrappedContinuation(a11yBase + 1),
                "first=" + a11y.isWrappedContinuation(a11yBase)
                        + " second=" + a11y.isWrappedContinuation(a11yBase + 1));

        // 69) 空白行返回空串（上层据此不建节点）
        check("a11y blank line yields empty text",
                a11y.getLogicalLineText(a11yBase + 2).isEmpty(),
                "[" + a11y.getLogicalLineText(a11yBase + 2) + "]");

        // 70) CSI 3 J 清 scrollback 必须推进 evictedRows（与 clearScreen 同口径）。
        // 全局行号只增不减，否则清屏后既有选区的全局行号会撞上新内容。
        TerminalEmulator clr = mk();
        for (int i = 0; i < 30; i++) {
            feed(clr, "line" + i + "\r\n");
        }
        int evictedBefore = clr.getEvictedRows();
        int scrollLine = clr.getScrollbackCount();
        check("CSI 3 J precondition: scrollback present",
                scrollLine > 0 && evictedBefore >= 0,
                "sb=" + scrollLine + " evicted=" + evictedBefore);
        feed(clr, "\u001b[3J");
        check("CSI 3 J advances evictedRows by cleared scrollback",
                clr.getScrollbackCount() == 0
                        && clr.getEvictedRows() == evictedBefore + scrollLine,
                "evicted " + evictedBefore + "->" + clr.getEvictedRows() + " sb=" + scrollLine);

        // 29) 宽存储（「不折行」模式）：1024 列下行不折，内容完整留在一行
        final int FG = 0xFFE6E6E6;
        final int BG = 0xFF101014;
        TerminalEmulator wide = new TerminalEmulator(1024, 4, 100, FG, BG);
        String s200 = repeat('x', 200);
        feed(wide, s200);
        check("wide cols keep 200 chars on one row",
                lineText(wide, 0).startsWith(s200) && wide.getCursorRow() == 0,
                "row=" + wide.getCursorRow());

        // 30) 短行（入 scrollback 时裁了尾部空白）拉回屏幕后必须补宽，才能原地写入
        TerminalEmulator shortSb = new TerminalEmulator(1024, 3, 100, FG, BG);
        for (int i = 0; i < 5; i++) {
            feed(shortSb, "line" + i + "\r\n");
        }
        int sbWide = shortSb.getScrollbackCount();
        check("wide cols push lines into scrollback", sbWide > 0, "sb=" + sbWide);
        boolean pulled = true;
        try {
            shortSb.resize(1024, 8);
            feed(shortSb, "Z");
        } catch (Throwable t) {
            pulled = false;
        }
        check("pulled-back short line widened before write", pulled, "");
        check("pulled-back content intact", lineText(shortSb, 0).startsWith("line0"),
                lineText(shortSb, 0).trim());

        // 31) 宽 → 窄 reflow：长逻辑行按新宽度折成续行，内容不丢
        TerminalEmulator narrow = new TerminalEmulator(1024, 4, 100, FG, BG);
        feed(narrow, s200);
        narrow.resize(80, 4);
        check("narrow reflow splits the wide line", lineText(narrow, 0).equals(repeat('x', 80))
                        && lineText(narrow, 1).equals(repeat('x', 80)),
                "r0=" + lineText(narrow, 0).length() + " r1=" + lineText(narrow, 1).length());

        // 32) 窄 → 宽 reflow：续行按软换行标记拼回一行
        narrow.resize(1024, 4);
        check("wide reflow joins wrapped rows back", lineText(narrow, 0).startsWith(s200),
                "len=" + lineText(narrow, 0).trim().length());

        // 28) 鲁棒性：极端尺寸往返不能丢内容（分屏拖到最小再回来）
        e = new TerminalEmulator(80, 24, 200, 0xFFE6E6E6, 0xFF101014);
        feed(e, "\u001b[2J\u001b[H");
        for (int i = 0; i < 20; i++) {
            feed(e, "row" + i + "\r\n");
        }
        feed(e, "$ tail-marker");
        e.resize(10, 2);
        check("tiny resize keeps cursor on screen",
                e.getCursorRow() >= 0 && e.getCursorRow() < 2,
                "row=" + e.getCursorRow());
        e.resize(80, 24);
        String joined = "";
        for (int r = 0; r < 24; r++) {
            joined += lineText(e, r).trim();
        }
        check("tiny resize roundtrip keeps text", joined.contains("tail-marker"),
                "missing tail-marker, joined=" + joined);

        // 29) 鲁棒性：UTF-8 被切在两个 append 之间时不能出替换字符
        e = mk();
        byte[] zh = "中".getBytes(StandardCharsets.UTF_8);
        e.append(new byte[]{zh[0], zh[1]}, 2);
        check("split utf8 holds the partial codepoint",
                lineText(e, 0).trim().isEmpty(), "row0=[" + lineText(e, 0) + "]");
        e.append(new byte[]{zh[2]}, 1);
        check("split utf8 completes after second chunk",
                lineText(e, 0).startsWith("中"), "row0=[" + lineText(e, 0) + "]");

        // 30) 鲁棒性：非法字节收敛成一个替换字符，不把后续文本吃掉
        e = mk();
        e.append(new byte[]{(byte) 0x80, 'O', 'K'}, 3);
        check("lone continuation byte becomes one replacement",
                lineText(e, 0).startsWith("\uFFFDOK"), "row0=[" + lineText(e, 0) + "]");

        // 31) 鲁棒性：trimScrollback 只砍最老的，全局行号继续单调
        e = mk();
        for (int i = 0; i < 60; i++) {
            feed(e, "L" + i + "\r\n");
        }
        int sbBefore2 = e.getScrollbackCount();
        long evictedBefore2 = e.getEvictedRows();
        e.trimScrollback(5);
        check("trimScrollback keeps the newest rows",
                e.getScrollbackCount() == 5
                        // 60 行 + 末尾换行：屏幕上还留着最后 4 行（L57–L59 + 空行），
                        // 所以历史末尾是 L56
                        && textOf(e.getScrollbackLine(4)).trim().endsWith("L56"),
                "sb=" + e.getScrollbackCount() + " last=[" 
                        + textOf(e.getScrollbackLine(e.getScrollbackCount() - 1)) + "]");
        check("trimScrollback advances evictedRows",
                e.getEvictedRows() > evictedBefore2,
                "before=" + evictedBefore2 + " after=" + e.getEvictedRows()
                        + " sbBefore=" + sbBefore2);

        // 32) 鲁棒性：不折行的 1024 列仍按列折行，长行不会撑爆行数组
        e = new TerminalEmulator(1024, 4, 50, 0xFFE6E6E6, 0xFF101014);
        StringBuilder bigLine = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            bigLine.append((char) ('a' + i % 26));
        }
        feed(e, bigLine.toString());
        boolean allFit = true;
        for (int r = 0; r < 4; r++) {
            allFit &= e.getLine(r).text.length == 1024;
        }
        check("1024-col screen wraps a 3000-char line into full rows",
                allFit && lineText(e, 0).startsWith("abcdefghij")
                        && lineText(e, 2).length() == 1024,
                "rows=" + e.getRows() + " lens=" + e.getLine(0).text.length);

        // 33) 搜索：全局行号、宽字符列映射、大小写、跨行
        e = mk();
        feed(e, "ERROR one\r\nok two\r\n误差 error\r\n");
        java.util.List<TerminalEmulator.Match> hits = e.search("error", false);
        check("search finds 2 case-insensitive hits",
                hits.size() == 2 && hits.get(0).line == 0 && hits.get(0).colStart == 0,
                "hits=" + hits.size());
        check("search second hit on the CJK line",
                hits.size() == 2 && hits.get(1).line == 2 && hits.get(1).colStart == 5,
                hits.size() == 2 ? ("line=" + hits.get(1).line + " col=" + hits.get(1).colStart) : "");
        hits = e.search("error", true);
        check("case-sensitive search finds 1", hits.size() == 1,
                "hits=" + hits.size());
        hits = e.search("误差", false);
        // 「误」与「差」都是宽字符：起点格 0，终点格 3（第 2 个字的第二格）
        check("wide-char match spans 4 cells", hits.size() == 1
                        && hits.get(0).colStart == 0 && hits.get(0).colEnd == 3,
                hits.isEmpty() ? "none" : ("cols=" + hits.get(0).colStart + "-" + hits.get(0).colEnd));
        hits = e.search("不存在的", false);
        check("search miss returns empty", hits.isEmpty(), "hits=" + hits.size());

        // 滚动历史里的行也要搜得到：绝对行号随逐出递增
        TerminalEmulator small = new TerminalEmulator(10, 4, 100, 0xFFE6E6E6, 0xFF101014);
        for (int i = 0; i < 8; i++) {
            feed(small, "line" + i + "\r\n");
        }
        hits = small.search("line1", false);
        check("search reaches scrollback",
                !hits.isEmpty() && hits.get(0).line < small.getEvictedRows() + small.getRows(),
                "hits=" + hits.size() + " evicted=" + small.getEvictedRows());

        System.out.println(fails == 0 ? "ALL PASS" : fails + " FAILURES");
        System.exit(fails == 0 ? 0 : 1);
    }

    /** OSC 52 回归辅助：喂序列，收集 sink 收到的剪贴板文本。 */
    static String osc52Of(String seq) {
        TerminalEmulator e = mk();
        final StringBuilder out = new StringBuilder();
        e.setClipboardSink(new TerminalEmulator.ClipboardSink() {
            @Override
            public void onClipboardWrite(String text) {
                out.append(text);
            }
        });
        feed(e, seq);
        return out.toString();
    }

    /** 喂 OSC 查询，收集 reply 出口的应答（检验 52 拦截不影响老查询路径）。 */
    static String queryReplyOf(TerminalEmulator e, String seq) {
        final StringBuilder out = new StringBuilder();
        e.setReplySink(new TerminalEmulator.ReplySink() {
            @Override
            public void onReply(String reply) {
                out.append(reply);
            }
        });
        feed(e, seq);
        return out.toString().replace("\u001b]", "").replace("\u0007", "");
    }

    /** UTF-8 字节的 base64（RFC 4648 无换行；仿真器侧用 MIME 解码器宽容接收）。 */
    static String b64(String s) {
        return java.util.Base64.getEncoder().encodeToString(
                s.getBytes(StandardCharsets.UTF_8));
    }

    static String cprOf(TerminalEmulator e) {
        final String[] out = {""};
        e.setReplySink(new TerminalEmulator.ReplySink() {
            @Override
            public void onReply(String reply) {
                out[0] = reply.replace("\u001b[", "").replace("R", "");
            }
        });
        feed(e, "\u001b[6n");
        return out[0];
    }
}
