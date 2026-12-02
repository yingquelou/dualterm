import dev.dualterm.term.TerminalEmulator;

import java.nio.charset.StandardCharsets;

/**
 * 终端渲染/解析性能基线（桌面 JVM，不依赖 Android）。
 *
 * <p>只测纯 Java 的那一半：解析写入、滚动/逐出、宽度重排、以及 onDraw 每帧的
 * 逐格算术（行尾扫描、内容指纹、样式 run 拆分）。真正的 drawText 在 Skia 里，
 * 桌面跑不出来，那部分用真机 gfxinfo 的帧统计补。
 *
 * <p>用法：{@code java -cp build/perf Perf}，输出各场景的吞吐与单次耗时。
 */
public final class Perf {

    /** 场景之间互不干扰：每次新建仿真器，避免上一次的历史影响分配与逐出。 */
    static TerminalEmulator emu(int cols, int rows, int sb) {
        return new TerminalEmulator(cols, rows, sb, 0xFFE6E6E6, 0xFF101014);
    }

    static void feed(TerminalEmulator e, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        e.append(b, b.length);
    }

    static String repeat(String unit, int n) {
        StringBuilder sb = new StringBuilder(unit.length() * n);
        for (int i = 0; i < n; i++) {
            sb.append(unit);
        }
        return sb.toString();
    }

    static double mb(long bytes) {
        return bytes / (1024.0 * 1024.0);
    }

    /* -------------------- 解析吞吐 -------------------- */

    /**
     * 每行 64 字节左右、带换行的普通文本：最典型的 cat / ls / 编译输出。
     * 每行都会走 putChar → 换行 → scrollUp → pushScrollback，滚动与逐出也在里面。
     */
    static void parseText(int cols, int rows, int blocks) {
        TerminalEmulator e = emu(cols, rows, 3000);
        String line = "The quick brown fox jumps over the lazy dog 0123456789abc\r\n";
        String chunk = repeat(line, 64);          // ~4KB/块
        byte[] b = chunk.getBytes(StandardCharsets.UTF_8);
        long t0 = System.nanoTime();
        for (int i = 0; i < blocks; i++) {
            e.append(b, b.length);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        double total = mb((long) b.length * blocks);
        System.out.printf("  parse/text   %2dx%-2d %6.1f MB  %5d ms  %6.1f MB/s  sb=%d%n",
                cols, rows, total, ms, total * 1000.0 / Math.max(1, ms), e.getScrollbackCount());
    }

    /** 每个词都换色：SGR 解析路径（参数数组、调色板）走满。 */
    static void parseSgr(int cols, int rows, int blocks) {
        TerminalEmulator e = emu(cols, rows, 3000);
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            line.append("\u001b[").append(30 + (i % 8)).append('m')
                .append("\u001b[4").append(i % 2 == 0 ? "8;5;" + (16 + i) : "m").append('m')
                .append("word").append(i).append(' ');
        }
        line.append("\u001b[0m\r\n");
        byte[] b = repeat(line.toString(), 16).getBytes(StandardCharsets.UTF_8);
        long t0 = System.nanoTime();
        for (int i = 0; i < blocks; i++) {
            e.append(b, b.length);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        double total = mb((long) b.length * blocks);
        System.out.printf("  parse/sgr    %2dx%-2d %6.1f MB  %5d ms  %6.1f MB/s%n",
                cols, rows, total, ms, total * 1000.0 / Math.max(1, ms));
    }

    /** 中文（3 字节 / 宽 2 格）：走宽字符 + 占位尾格路径。 */
    static void parseCjk(int cols, int rows, int blocks) {
        TerminalEmulator e = emu(cols, rows, 3000);
        String line = "终端渲染性能评估：宽字符占两格，需要占位尾格。\r\n";
        byte[] b = repeat(line, 64).getBytes(StandardCharsets.UTF_8);
        long t0 = System.nanoTime();
        for (int i = 0; i < blocks; i++) {
            e.append(b, b.length);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        double total = mb((long) b.length * blocks);
        System.out.printf("  parse/cjk    %2dx%-2d %6.1f MB  %5d ms  %6.1f MB/s%n",
                cols, rows, total, ms, total * 1000.0 / Math.max(1, ms));
    }

    /** 无换行的超长流：pendingWrap + 宽列存储（不折行模式）。 */
    static void parseLongLine(int cols, int rows, int blocks) {
        TerminalEmulator e = emu(cols, rows, 3000);
        byte[] b = repeat("0123456789abcdef", 256).getBytes(StandardCharsets.UTF_8); // 4KB
        long t0 = System.nanoTime();
        for (int i = 0; i < blocks; i++) {
            e.append(b, b.length);
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        double total = mb((long) b.length * blocks);
        System.out.printf("  parse/long   %4dx%-2d %6.1f MB  %5d ms  %6.1f MB/s%n",
                cols, rows, total, ms, total * 1000.0 / Math.max(1, ms), e.getScrollbackCount());
    }

    /* -------------------- 重排（resize）成本 -------------------- */

    /**
     * 填满 scrollback 后反复改宽度：这是「转屏 / 切行宽」时用户能感觉到的停顿。
     * 每轮 42↔120 来回一次，报单次 resize 的毫秒数。
     */
    static void reflowCost(int cols, int rows, boolean shortLines, int rounds) {
        TerminalEmulator e = emu(cols, rows, 3000);
        if (shortLines) {
            // 宽存储 + 短内容：模拟「不折行」模式，scrollback 里是裁过尾部空白的短行
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 60000; i++) {
                sb.append("line ").append(i).append("\r\n");
            }
            feed(e, sb.toString());
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 60000; i++) {
                sb.append("line ").append(i)
                  .append(" ................................................\r\n");
            }
            feed(e, sb.toString());
        }
        int sbRows = e.getScrollbackCount();
        long t0 = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            e.resize(120, rows);
            e.resize(cols, rows);
        }
        long ns = (System.nanoTime() - t0) / Math.max(1, rounds * 2);
        System.out.printf("  reflow %4d->120 %-5s sb=%-4d %6.2f ms/次%n",
                cols, shortLines ? "短行" : "满宽", sbRows, ns / 1e6);
    }

    /* -------------------- 每帧绘制模型 -------------------- */

    /** drawLine 的样式 run 遍历：颜色/属性相同的连续格合成一次 drawText。返回 drawText 次数。 */
    static int runsOf(TerminalEmulator.Line line, int from, int to) {
        int col = from, runs = 0;
        while (col < to) {
            int fg = line.fg[col], bg = line.bg[col], attr = line.attr[col];
            int start = col;
            while (col < to && line.fg[col] == fg && line.bg[col] == bg && line.attr[col] == attr) {
                col++;
            }
            runs++;
            // 逐格推进（宽字符/组合字符单独画），这里只做与绘制同量的算术
            int i = start;
            while (i < col) {
                int cp = line.text[i];
                if (cp == 0) {
                    i++;
                    continue;
                }
                if (TerminalEmulator.charWidth(cp) == 2 || line.extraAt(i) != null) {
                    i++;
                    continue;
                }
                while (i < col) {
                    int c2 = line.text[i];
                    if (c2 == 0 || TerminalEmulator.charWidth(c2) == 2 || line.extraAt(i) != null) {
                        break;
                    }
                    i++;
                }
            }
        }
        return runs;
    }

    /**
     * 一帧的逐格开销：行尾空白扫描 + 内容指纹 + run 拆分。
     *
     * @param window 是否只扫可视窗口（xOffset..xOffset+gridCols）；false 复刻当前实现（0..contentCols）
     */
    static long frameCost(TerminalEmulator e, int gridCols, int xOffset, int frames, boolean window) {
        int rows = 38;
        long t0 = System.nanoTime();
        long acc = 0;
        for (int f = 0; f < frames; f++) {
            int contentRight = 0, hash = 0;
            int from = window ? xOffset : 0;
            int to = window ? Math.min(xOffset + gridCols, 4096) : 4096;
            for (int row = 0; row < rows; row++) {
                TerminalEmulator.Line line = e.getLine(row);
                if (line == null) {
                    continue;
                }
                int end = line.text.length;
                while (end > 0 && (line.text[end - 1] == 0 || line.text[end - 1] == ' ')) {
                    end--;
                }
                if (end > contentRight) {
                    contentRight = end;
                }
                int hi = Math.min(end, to);
                for (int c = from; c < hi; c++) {
                    hash = hash * 31 + line.text[c];
                }
                acc += runsOf(line, Math.min(from, hi), hi);
            }
            if (contentRight + hash == 42) {
                acc++;  // 防止 JIT 整段消掉
            }
        }
        long ns = (System.nanoTime() - t0) / frames;
        if (acc < 0) {
            System.out.print("");
        }
        return ns;
    }

    static void frameBench() {
        // 满屏文本 + 42 列：常规形态
        TerminalEmulator narrow = emu(42, 38, 3000);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            sb.append("\u001b[32muser@host\u001b[0m:/data $ ls -la /system/priv-app");
            for (int k = 0; k < 12; k++) {
                sb.append("  app-").append(k).append(".apk");
            }
            sb.append("\r\n");
        }
        feed(narrow, sb.toString());
        frameCost(narrow, 42, 0, 200, false);
        long a = frameCost(narrow, 42, 0, 1000, false);

        // 1024 列存储、内容很长：不折行模式，横向只看 42 列
        TerminalEmulator wide = emu(1024, 38, 3000);
        StringBuilder w = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            w.append("\u001b[36m0123456789abcdef");
            for (int k = 0; k < 60; k++) {
                w.append("0123456789abcdef");
            }
            w.append("\u001b[0m\r\n");
        }
        feed(wide, w.toString());
        frameCost(wide, 42, 0, 200, false);
        long full = frameCost(wide, 42, 0, 1000, false);
        long win = frameCost(wide, 42, 0, 1000, true);

        System.out.printf("  frame/42列   %6.3f ms/帧%n", a / 1e6);
        System.out.printf("  frame/1024列 全量 %6.3f ms/帧   仅可视窗口 %6.3f ms/帧%n",
                full / 1e6, win / 1e6);
    }

    /* -------------------- 内存 -------------------- */

    static void memory() {
        for (int cols : new int[]{42, 120, 1024}) {
            TerminalEmulator e = emu(cols, 38, 3000);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 100000; i++) {
                sb.append("line ").append(i).append(" done\r\n");
            }
            feed(e, sb.toString());
            long bytes = 0;
            for (int i = 0; i < e.getScrollbackCount(); i++) {
                TerminalEmulator.Line l = e.getScrollbackLine(i);
                bytes += 4L * l.text.length * 3 + l.attr.length;
            }
            System.out.printf("  mem/%4d列  scrollback=%d  %6.1f MB（仅行数组）%n",
                    cols, e.getScrollbackCount(), mb(bytes));
        }
    }

    public static void main(String[] args) {
        System.out.println("== 解析吞吐（120x38，scrollback 3000） ==");
        parseText(120, 38, 400);     // 约 4.4MB
        parseSgr(120, 38, 250);
        parseCjk(120, 38, 300);
        parseLongLine(1024, 38, 300);

        System.out.println("== 小屏解析（42x38） ==");
        parseText(42, 38, 400);

        System.out.println("== 宽度重排（scrollback 满 3000） ==");
        reflowCost(42, 38, false, 10);
        reflowCost(1024, 38, true, 10);

        System.out.println("== 每帧逐格开销 ==");
        frameBench();

        System.out.println("== 常驻内存 ==");
        memory();
    }
}
