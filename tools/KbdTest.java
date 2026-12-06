import dev.dualterm.term.TerminalView;
import dev.dualterm.ui.KbdLayout;
import dev.dualterm.R;
import dev.dualterm.ui.StepMode;

/**
 * StepMode 桌面回归（纯逻辑，可离线跑）：自定义键步骤的六个模式，
 * 每个模式验五件套——validate / normalize / bytesOf / autoLabel / hasInput。
 *
 * 这是分派收敛后的防回归网：历史 bug「回车步骤落进文本校验、错误标在
 * 隐藏输入框上导致对话框卡死」就在 validate 分派上，此处逐模式锁定。
 *
 * SoftKeyboard 本体依赖 Context/View/Handler，留真机验证（与 RegistryTest
 * 同一限制）；本类只测枚举常量上的纯函数。PreIme 抢键判定同样抽成纯函数
 * （TerminalView.letsImeGoFirst / isTerminalSemanticKey）后在此覆盖。
 */
public class KbdTest {

    static int pass = 0;
    static int fail = 0;

    public static void main(String[] args) {
        enumShape();
        textCases();
        ctrlCases();
        escCases();
        hexCases();
        retCases();
        delayCases();
        rowsCases();
        bypassCases();

        System.out.println();
        System.out.println("PASS " + pass + "  FAIL " + fail);
        if (fail > 0) {
            System.exit(1);
        }
    }

    // ---- 断言工具 ----

    static void eq(Object actual, Object expected, String what) {
        if (!actual.equals(expected)) {
            fail++;
            System.out.println("FAIL " + what + ": expected=" + expected
                    + " actual=" + actual);
        } else {
            pass++;
        }
    }

    static void ok(boolean cond, String what) {
        if (!cond) {
            fail++;
            System.out.println("FAIL " + what);
        } else {
            pass++;
        }
    }

    /** 校验结果：非法时应当是期望的那条文案资源 id（0 = 合法，不算报错）。 */
    static void errRes(int actualRes, int expectedRes, String what) {
        ok(actualRes == expectedRes,
                what + "（应报 res " + expectedRes + "，实际 res " + actualRes + "）");
    }

    static void bytes(byte[] actual, int[] expected, String what) {
        if (actual.length != expected.length) {
            fail++;
            System.out.println("FAIL " + what + ": length " + actual.length
                    + " != " + expected.length);
            return;
        }
        for (int i = 0; i < expected.length; i++) {
            if ((actual[i] & 0xff) != expected[i]) {
                fail++;
                System.out.println("FAIL " + what + ": byte[" + i + "]="
                        + (actual[i] & 0xff) + " expected " + expected[i]);
                return;
            }
        }
        pass++;
    }

    // ---- 枚举形状 ----

    static void enumShape() {
        eq(StepMode.values().length, 6, "模式数量");
        // Spinner 下标 = ordinal，label 资源必须存在（否则下拉显示空行）
        for (StepMode m : StepMode.values()) {
            ok(m.labelRes != 0, m.name() + ".labelRes 非 0");
        }
        eq(StepMode.from("text"), StepMode.TEXT, "from 小写兼容旧格式");
        eq(StepMode.from("HEX"), StepMode.HEX, "from 忽略大小写");
        ok(StepMode.from("bogus") == null, "未知模式返回 null");
    }

    // ---- TEXT ----

    static void textCases() {
        StepMode m = StepMode.TEXT;
        eq(m.validateRes("ls -la"), 0, "text 非空合法");
        errRes(m.validateRes("  "), R.string.step_mode_text_need, "text 空白");
        errRes(m.validateRes(""), R.string.step_mode_text_need, "text 空");
        eq(m.normalize("ls -la"), "ls -la", "text normalize 原样");
        bytes(m.bytesOf("ok"), new int[]{'o', 'k'}, "text ascii");
        bytes(m.bytesOf("€"), new int[]{0xe2, 0x82, 0xac}, "text UTF-8 多字节");
        bytes(m.bytesOf("你"), new int[]{0xe4, 0xbd, 0xa0}, "text 中文");
        eq(m.autoLabel("ls -la"), "ls -la", "text autoLabel");
        ok(m.hasInput(), "text 有输入框");
    }

    // ---- CTRL ----

    static void ctrlCases() {
        StepMode m = StepMode.CTRL;
        eq(m.validateRes("A"), 0, "ctrl 字母合法");
        eq(m.validateRes("\\"), 0, "ctrl 反斜杠合法");
        eq(m.validateRes("^a"), 0, "ctrl 带前缀合法");
        eq(m.validateRes("]"), 0, "ctrl ] 合法（vim tag 跳转 ^]）");
        eq(m.validateRes("^]"), 0, "ctrl 前缀 ] 合法");
        eq(m.validateRes("["), 0, "ctrl [ 合法（ESC）");
        eq(m.validateRes("@"), 0, "ctrl @ 合法（NUL）");
        eq(m.validateRes("^"), 0, "ctrl ^ 合法（^^=RS）");
        eq(m.validateRes("_"), 0, "ctrl _ 合法（US）");
        eq(m.validateRes("?"), 0, "ctrl ? 合法（DEL 特例）");
        eq(m.validateRes(" "), 0, "ctrl 空格合法（NUL）");
        errRes(m.validateRes("AB"), R.string.ctrl_err, "ctrl 两字符");
        errRes(m.validateRes("1"), R.string.ctrl_err, "ctrl 数字（'3'&0x1f=^S 是错的）");
        errRes(m.validateRes(""), R.string.ctrl_err, "ctrl 空");
        errRes(m.validateRes("ä"), R.string.ctrl_err, "ctrl 非 ASCII 字母");
        eq(m.normalize("^a"), "A", "ctrl 剥前缀+大写");
        eq(m.normalize("z"), "Z", "ctrl 大写");
        eq(m.normalize("\\"), "\\", "ctrl 反斜杠原样");
        eq(m.normalize("^]"), "]", "ctrl 剥前缀 ]");
        bytes(m.bytesOf("A"), new int[]{0x01}, "ctrl A=^A");
        bytes(m.bytesOf("Z"), new int[]{0x1a}, "ctrl Z=^Z");
        bytes(m.bytesOf("\\"), new int[]{0x1c}, "ctrl \\=^\\(FS)");
        bytes(m.bytesOf("]"), new int[]{0x1d}, "ctrl ]=^](GS)——vim tag 跳转");
        bytes(m.bytesOf("^]"), new int[]{0x1d}, "ctrl 前缀 ] 同 ^]");
        bytes(m.bytesOf("["), new int[]{0x1b}, "ctrl [=ESC");
        bytes(m.bytesOf("@"), new int[]{0x00}, "ctrl @=NUL");
        bytes(m.bytesOf("^"), new int[]{0x1e}, "ctrl ^=^^");
        bytes(m.bytesOf("_"), new int[]{0x1f}, "ctrl _=US");
        bytes(m.bytesOf("?"), new int[]{0x7f}, "ctrl ?=DEL 特例（不落 &0x1f）");
        bytes(m.bytesOf(" "), new int[]{0x00}, "ctrl 空格=NUL");
        eq(m.autoLabel("u"), "^U", "ctrl autoLabel");
        eq(m.autoLabel("]"), "^]", "ctrl autoLabel 标点");
        ok(m.hasInput(), "ctrl 有输入框");
    }

    // ---- ESC ----

    static void escCases() {
        StepMode m = StepMode.ESC;
        eq(m.validateRes(""), 0, "esc 留空合法（只发 ESC）");
        eq(m.validateRes("[H"), 0, "esc 序列合法");
        eq(m.normalize("[15~"), "[15~", "esc normalize 原样");
        bytes(m.bytesOf(""), new int[]{0x1b}, "esc 留空=裸 ESC");
        bytes(m.bytesOf("[H"), new int[]{0x1b, '[', 'H'}, "esc [H");
        eq(m.autoLabel(""), "ESC", "esc 留空标签");
        eq(m.autoLabel("[H"), "[H", "esc 序列标签");
        ok(m.hasInput(), "esc 有输入框");
    }

    // ---- HEX ----

    static void hexCases() {
        StepMode m = StepMode.HEX;
        eq(m.validateRes("00"), 0, "hex 00 合法");
        eq(m.validateRes("7f"), 0, "hex 7f 合法");
        eq(m.validateRes("F"), 0, "hex 单位合法");
        errRes(m.validateRes("1g"), R.string.step_mode_hex_need, "hex 非法字符");
        errRes(m.validateRes("123"), R.string.step_mode_hex_need, "hex 三位");
        errRes(m.validateRes(""), R.string.step_mode_hex_need, "hex 空");
        eq(m.normalize("F"), "0f", "hex 单位补零");
        eq(m.normalize("FF"), "ff", "hex 大写转小写");
        bytes(m.bytesOf("00"), new int[]{0x00}, "hex 00=NUL");
        bytes(m.bytesOf("7f"), new int[]{0x7f}, "hex 7f=DEL");
        bytes(m.bytesOf("1b"), new int[]{0x1b}, "hex 1b=ESC");
        bytes(m.bytesOf("ff"), new int[]{0xff}, "hex ff 边界");
        eq(m.autoLabel("f"), "0x0f", "hex autoLabel 用规范化值");
        ok(m.hasInput(), "hex 有输入框");
    }

    // ---- RET（历史 bug 锁定：校验不得落进 text 分支） ----

    static void retCases() {
        StepMode m = StepMode.RET;
        eq(m.validateRes(""), 0, "ret 空值合法（输入框隐藏，值为空串）");
        eq(m.normalize(""), "", "ret normalize 空串");
        bytes(m.bytesOf(""), new int[]{0x0d}, "ret=CR");
        eq(m.autoLabel(""), "↵", "ret autoLabel");
        ok(!m.hasInput(), "ret 无输入框（修复对话框卡死的关键）");
    }

    // ---- DELAY ----

    static void delayCases() {
        StepMode m = StepMode.DELAY;
        eq(m.validateRes("300"), 0, "delay 300 合法");
        eq(m.validateRes(" 1 "), 0, "delay 带空白合法");
        eq(m.validateRes("10000"), 0, "delay 上界合法");
        eq(m.validateRes("1"), 0, "delay 下界合法");
        errRes(m.validateRes("0"), R.string.step_mode_delay_range, "delay 低于下界");
        errRes(m.validateRes("10001"), R.string.step_mode_delay_range, "delay 超上界");
        errRes(m.validateRes("abc"), R.string.step_mode_delay_need, "delay 非数字");
        errRes(m.validateRes(""), R.string.step_mode_delay_need, "delay 空");
        eq(m.normalize(" 300 "), "300", "delay normalize 去空白");
        eq(m.autoLabel("300"), "⏱300", "delay autoLabel");
        bytes(m.bytesOf("300"), new int[]{}, "delay 不产出字节");
        ok(m.hasInput(), "delay 有输入框");
    }

    // ---- 可自定义区行数上限（C13：键不限量，超过上限竖向滚动） ----

    static void rowsCases() {
        eq(KbdLayout.visibleCustomRows(3, 0), 3, "上限不限：全展开");
        eq(KbdLayout.visibleCustomRows(3, -1), 3, "负上限按不限处理");
        eq(KbdLayout.visibleCustomRows(6, 4), 4, "6 行超上限 4 → 取 4");
        eq(KbdLayout.visibleCustomRows(4, 4), 4, "恰好等于上限：不滚");
        eq(KbdLayout.visibleCustomRows(2, 4), 2, "未到上限：取实际行数");
        eq(KbdLayout.visibleCustomRows(0, 4), 0, "无键：0 行");
    }

    // ---- PreIme 抢键判定纯函数（TerminalView，外接键盘输入法接管链路） ----

    static void bypassCases() {
        // 输入方案切换键让路：修饰键与 Ctrl+空格交输入法先手
        ok(TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                false, false, false), "让路：Shift 单按（修饰键）");
        ok(TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_CTRL_LEFT,
                true, false, false), "让路：Ctrl 单按");
        ok(TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_ALT_LEFT,
                false, true, false), "让路：Alt 单按");
        ok(TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_CAPS_LOCK,
                false, false, false), "让路：CapsLock（修饰键）");
        ok(TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_SPACE,
                true, false, false), "让路：Ctrl+空格（输入方案切换桌面标准）");
        ok(!TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_SPACE,
                true, true, false), "不让路：Ctrl+Alt+空格（走 Ctrl/Alt 抢键）");
        ok(!TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_SPACE,
                true, false, true), "不让路：Ctrl+Shift+空格");
        ok(!TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_A,
                false, false, false), "不让路：普通字母");
        ok(!TerminalView.letsImeGoFirst(android.view.KeyEvent.KEYCODE_ENTER,
                false, false, false), "不让路：回车（按接管态/语义键分支处理）");

        // 终端语义键表：非接管态由 PreIme 抢下来直接进 PTY
        int[] semantic = {
                android.view.KeyEvent.KEYCODE_ENTER,
                android.view.KeyEvent.KEYCODE_NUMPAD_ENTER,
                android.view.KeyEvent.KEYCODE_ESCAPE,
                android.view.KeyEvent.KEYCODE_TAB,
                android.view.KeyEvent.KEYCODE_DPAD_UP,
                android.view.KeyEvent.KEYCODE_DPAD_DOWN,
                android.view.KeyEvent.KEYCODE_DPAD_LEFT,
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
                android.view.KeyEvent.KEYCODE_MOVE_HOME,
                android.view.KeyEvent.KEYCODE_MOVE_END,
                android.view.KeyEvent.KEYCODE_PAGE_UP,
                android.view.KeyEvent.KEYCODE_PAGE_DOWN,
                android.view.KeyEvent.KEYCODE_INSERT,
                android.view.KeyEvent.KEYCODE_FORWARD_DEL,
                android.view.KeyEvent.KEYCODE_F1,
                android.view.KeyEvent.KEYCODE_F2,
                android.view.KeyEvent.KEYCODE_F3,
                android.view.KeyEvent.KEYCODE_F4,
                android.view.KeyEvent.KEYCODE_F5,
                android.view.KeyEvent.KEYCODE_F6,
                android.view.KeyEvent.KEYCODE_F7,
                android.view.KeyEvent.KEYCODE_F8,
                android.view.KeyEvent.KEYCODE_F9,
                android.view.KeyEvent.KEYCODE_F10,
                android.view.KeyEvent.KEYCODE_F11,
                android.view.KeyEvent.KEYCODE_F12,
        };
        for (int kc : semantic) {
            ok(TerminalView.isTerminalSemanticKey(kc), "语义键命中：keycode=" + kc);
        }
        // 字母/空格走输入方案，退格靠 IME 退回后的 onKeyDown，修饰键在 handleKeyCode 吃掉
        int[] nonSemantic = {
                android.view.KeyEvent.KEYCODE_A,
                android.view.KeyEvent.KEYCODE_SPACE,
                android.view.KeyEvent.KEYCODE_DEL,
                android.view.KeyEvent.KEYCODE_SHIFT_LEFT,
                android.view.KeyEvent.KEYCODE_BACK,
        };
        for (int kc : nonSemantic) {
            ok(!TerminalView.isTerminalSemanticKey(kc), "非语义键：keycode=" + kc);
        }
    }
}
