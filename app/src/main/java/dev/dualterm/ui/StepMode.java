package dev.dualterm.ui;

import dev.dualterm.R;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 自定义键步骤的模式：一个步骤 = 模式 + 原始值字符串，模式决定值怎么校验、
 * 怎么变成字节、怎么显示。
 *
 * 六个分派点（校验/规范化/字节变换/输入框提示/自动标签/是否有内容可填）
 * 全部收敛在枚举常量上——新增模式只改这里，编译器穷尽检查，不会再现
 * 「回车步骤落进文本校验报不可见的错」那类分派遗漏。
 *
 * 所有方法都是纯函数（不碰 Context/View/Handler）：桌面回归（tools/KbdTest）
 * 直接逐模式验证；发送时的延迟调度在 SoftKeyboard.runSteps，不属于本类。
 */
public enum StepMode {

    /** 文本：UTF-8 原样直发，任意 Unicode、可整段（命令片段）。 */
    TEXT(R.string.step_mode_text) {
        @Override
        public byte[] bytesOf(String value) {
            return value.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public int validateRes(String value) {
            return value.trim().isEmpty() ? R.string.step_mode_text_need : 0;
        }

        @Override
        public String normalize(String value) {
            return value;
        }

        @Override
        public int hintRes() {
            return R.string.step_mode_text_hint;
        }

        @Override
        public String autoLabel(String value) {
            return value;
        }
    },

    /**
     * ^X：控制字符。可填 ASCII 字母、\、标点 @ [ ] ^ _ ? 和空格——
     * 字节 = 字符 & 0x1f，与 xterm 的 Ctrl 组合一致（A→^A、]→^] 0x1d、
     * [→ESC、@→NUL、_→0x1f）；? 特例发 DEL(0x7f)（Ctrl+? 不落 & 0x1f）。
     * 数字不收：'3'&0x1f=0x13=^S 是错的，Ctrl+数字只有方言映射，不猜。
     */
    CTRL(R.string.step_mode_ctrl) {
        @Override
        public byte[] bytesOf(String value) {
            char c = stripCaret(value).toUpperCase(Locale.ROOT).charAt(0);
            if (c == '?') {
                return new byte[]{0x7f};
            }
            return new byte[]{(byte) (c & 0x1f)};
        }

        @Override
        public int validateRes(String value) {
            String v = stripCaret(value);
            if (v.length() != 1) {
                return R.string.ctrl_err;
            }
            char c = v.charAt(0);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || c == '\\' || c == '@' || c == '[' || c == ']'
                    || c == '^' || c == '_' || c == '?' || c == ' ';
            return ok ? 0 : R.string.ctrl_err;
        }

        @Override
        public String normalize(String value) {
            return stripCaret(value).toUpperCase(Locale.ROOT);
        }

        @Override
        public int hintRes() {
            return R.string.step_mode_ctrl_hint;
        }

        @Override
        public String autoLabel(String value) {
            return "^" + value.toUpperCase(Locale.ROOT);
        }

        /**
         * 接受 "^a" 这类带前缀的写法，剥掉前缀留字母。
         * 空格本身是合法值（Ctrl+空格=NUL），单空格不能被 trim 吞掉。
         */
        private static String stripCaret(String value) {
            if (value.length() == 1 && value.charAt(0) == ' ') {
                return " ";
            }
            String v = value.trim();
            return v.length() == 2 && v.charAt(0) == '^' ? v.substring(1) : v;
        }
    },

    /** ESC 序列：发 ESC + 值；值可留空 = 只发一个裸 ESC。 */
    ESC(R.string.step_mode_esc) {
        @Override
        public byte[] bytesOf(String value) {
            byte[] tail = value.getBytes(StandardCharsets.UTF_8);
            byte[] out = new byte[1 + tail.length];
            out[0] = 0x1b;
            System.arraycopy(tail, 0, out, 1, tail.length);
            return out;
        }

        @Override
        public int validateRes(String value) {
            return 0;   // 允许留空 = 只发一个 ESC
        }

        @Override
        public String normalize(String value) {
            return value;
        }

        @Override
        public int hintRes() {
            return R.string.step_mode_esc_hint;
        }

        @Override
        public String autoLabel(String value) {
            return value.isEmpty() ? "ESC" : value;
        }
    },

    /** 字节：1–2 位十六进制发单个原始字节（00=NUL、7f=DEL、1b=裸 ESC）。 */
    HEX(R.string.step_mode_hex) {
        @Override
        public byte[] bytesOf(String value) {
            return new byte[]{(byte) Integer.parseInt(value, 16)};
        }

        @Override
        public int validateRes(String value) {
            return value.trim().matches("[0-9a-fA-F]{1,2}")
                    ? 0 : R.string.step_mode_hex_need;
        }

        @Override
        public String normalize(String value) {
            String v = value.trim().toLowerCase(Locale.ROOT);
            return v.length() == 1 ? "0" + v : v;
        }

        @Override
        public int hintRes() {
            return R.string.step_mode_hex_hint;
        }

        @Override
        public String autoLabel(String value) {
            return "0x" + normalize(value);
        }
    },

    /** 回车：CR(0x0d)，与物理键盘 Enter 同字节；没有内容可填。 */
    RET(R.string.step_mode_ret) {
        @Override
        public byte[] bytesOf(String value) {
            return new byte[]{0x0d};
        }

        @Override
        public int validateRes(String value) {
            return 0;   // 没有内容可填，永远合法
        }

        @Override
        public String normalize(String value) {
            return "";
        }

        @Override
        public boolean hasInput() {
            return false;
        }

        @Override
        public int hintRes() {
            return 0;
        }

        @Override
        public String autoLabel(String value) {
            return "↵";
        }
    },

    /** 延迟：毫秒（1–10000），冲刷已攒字节、等 N 毫秒后继续——宏节拍。 */
    DELAY(R.string.step_mode_delay) {
        @Override
        public byte[] bytesOf(String value) {
            return new byte[0];   // 不产出字节；runSteps 在此之前走延迟分支
        }

        @Override
        public int validateRes(String value) {
            String v = value.trim();
            if (!v.matches("[0-9]+")) {
                return R.string.step_mode_delay_need;
            }
            long ms = Long.parseLong(v);
            if (ms < DELAY_MIN_MS || ms > DELAY_MAX_MS) {
                return R.string.step_mode_delay_range;
            }
            return 0;
        }

        @Override
        public String normalize(String value) {
            return value.trim();
        }

        @Override
        public int hintRes() {
            return R.string.step_mode_delay_hint;
        }

        @Override
        public String autoLabel(String value) {
            return "⏱" + value;
        }
    };

    public static final long DELAY_MIN_MS = 1;
    public static final long DELAY_MAX_MS = 10000;

    /** 对话框 Spinner 上的显示名（资源 id；本类不拼文字，见第 36 节）。 */
    public final int labelRes;

    StepMode(int labelRes) {
        this.labelRes = labelRes;
    }

    /** 值 → 原始字节（校验过的合法值；延迟步骤不产出字节）。 */
    public abstract byte[] bytesOf(String value);

    /**
     * 值校验：非法返回错误文案的资源 id（标在输入框上），合法返回 0。
     *
     * <p>返回 id 而不是字符串：这个枚举是纯逻辑（桌面回归直接跑），
     * 一旦它自己 getString 就要拖进 Context；由 UI 层负责把 id 变成当前语言的文字。
     */
    public abstract int validateRes(String value);

    /** 合法值的规范化（落盘前）：^a→A、十六进制补零小写等。 */
    public abstract String normalize(String value);

    /** 输入框提示的资源 id；0 表示没有提示（该模式本来就没有输入框）。 */
    public abstract int hintRes();

    /** 标签留空时的自动标签（单步键）。 */
    public abstract String autoLabel(String value);

    /** 该模式有没有内容可填（回车没有）。 */
    public boolean hasInput() {
        return true;
    }

    /** 落盘的 mode 字符串 → 枚举；未知（prefs 被改坏）返回 null，解析方跳过该步。 */
    public static StepMode from(String mode) {
        for (StepMode m : values()) {
            if (m.name().equalsIgnoreCase(mode)) {
                return m;
            }
        }
        return null;
    }
}
