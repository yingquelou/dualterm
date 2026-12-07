package dev.dualterm;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import java.util.HashMap;
import java.util.Map;

import dev.dualterm.container.ContainerRuntime;
import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageTasks;
import dev.dualterm.container.Volumes;
import dev.dualterm.term.LaunchSpec;
import dev.dualterm.term.SessionService;
import dev.dualterm.term.Shells;
import dev.dualterm.term.TermSession;
import dev.dualterm.term.TerminalView;
import dev.dualterm.util.PendingRestart;
import dev.dualterm.ui.ConsoleActivity;
import dev.dualterm.ui.ContainerDialogs;
import dev.dualterm.ui.KeyBar;
import dev.dualterm.ui.MenuSheet;
import dev.dualterm.ui.SessionPicker;
import dev.dualterm.ui.SoftKeyboard;

/**
 * 主界面：两个模式共用一个终端视图。
 *
 * 两种模式各自缓存一个 TermSession，来回切换不丢现场（不重启进程，屏幕内容还在）。
 */
public class MainActivity extends Activity
        implements TermSession.Listener,
        TerminalView.GridListener,
        TerminalView.ModifierWatcher,
        ContainerDialogs.Host {

    private static final String PREF = "dualterm";
    private static final String MODE_LOCAL = "local";
    private static final String MODE_CONTAINER = "container";

    private static final int COLOR_TEXT = 0xFFE6E6E6;
    private static final int COLOR_ACCENT = 0xFF7CE38B;

    /** 菜单「帮助」指向的在线文档；改文档路径时同步这里。 */
    private static final String HELP_URL =
            "https://github.com/yingquelou/dualterm/blob/master/docs/usage.md";

    private SharedPreferences prefs;

    /**
     * 后台任务的唯一执行器（单线程串行，与 UI 无关的磁盘/进程活都在这）。
     * 以前六处裸 new Thread：切模式/退出后任务照跑、回调时 Activity 可能已销毁。
     * onDestroy 里 shutdownNow 统一收口。
     */
    private final java.util.concurrent.ExecutorService background =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    new java.util.concurrent.ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "dualterm-bg");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    /**
     * 长 IO 任务（镜像拉取 / tar 导入）专用执行器：不占 background 队列，
     * 否则一边下载一边启动容器会排队到下载结束；两者共用一条线程也顺带
     * 串行化了「同时改镜像注册表」的写操作。
     */
    private final java.util.concurrent.ExecutorService ioLong =
            java.util.concurrent.Executors.newSingleThreadExecutor(
                    new java.util.concurrent.ThreadFactory() {
                        @Override
                        public Thread newThread(Runnable r) {
                            Thread t = new Thread(r, "dualterm-io");
                            t.setDaemon(true);
                            return t;
                        }
                    });

    /** 容器启动任务的代次号：每次 startContainer 递增，旧任务的 UI 回调直接丢弃。 */
    private final java.util.concurrent.atomic.AtomicInteger startGen =
            new java.util.concurrent.atomic.AtomicInteger();

    private TerminalView terminal;
    /** 状态行的四段：各自独立刷新（见 {@link #setSegment}）。 */
    private TextView statusGeom;
    private TextView statusFont;
    private TextView statusPid;
    private TextView statusPending;
    private TextView statusNote;
    private TextView btnMode;
    /** 菜单入口。占位只用到点击/尺寸，具体是 ImageButton（自绘三点）还是别的无所谓。 */
    private View btnMenu;
    private View keyBar;
    private LinearLayout keyRow;
    private View overlay;
    private TextView overlayText;
    /** 长任务进度条（不遮屏）：拉取/导入/创建期间只占顶栏下方一行。 */
    private View progressStrip;
    private TextView progressText;
    /** 镜像任务条（拉取 / 导入）：进程级任务，不随 Activity 重建消失。 */
    private View imageTaskStrip;
    private View imageTaskSpinner;
    private TextView imageTaskText;
    private TextView imageTaskCancel;
    private TextView imageTaskRetry;
    private TextView imageTaskClose;
    /** 已经弹过终态提示的任务 id，避免 Activity 重建后重复 toast。 */
    private long lastImageTaskNotified = -1;
    private final ImageTasks.Observer imageTaskObserver = new ImageTasks.Observer() {
        @Override
        public void onState(ImageTasks.State state) {
            renderImageTask(state);
        }
    };

    /** 顶部键条（dev.dualterm.ui.KeyBar）：键位与样式已从本类拆出。 */
    private KeyBar keyBarUi;

    /** 自绘软键盘（dev.dualterm.ui.SoftKeyboard）：从本类拆出的构建与键语义。 */
    private SoftKeyboard softKbd;

    /** 容器 / 镜像 / 绑定目录对话框（dev.dualterm.ui.ContainerDialogs）。 */
    private ContainerDialogs containerDialogs;

    /** 应用菜单面板（dev.dualterm.ui.MenuSheet）：层级切换与弹出方向已拆出。 */
    private MenuSheet menuSheet;

    /** 会话结束条：和键条互斥，占同一块屏幕位置。 */
    private View exitBar;
    private TextView exitText;
    private boolean sessionEnded;
    private int lastExitCode;

    /** 软键盘在屏幕上（返回键分层用：先收键盘，再退后台）。 */
    private boolean imeVisible;
    /**
     * 这轮 IME 是终端自己叫出来的（点终端 / ⌨ 键 / 会话启动）。
     * 系统键盘弹起时默认要让自绘键盘让位（对话框的输入框也会弹 IME），
     * 但这个标记为真时保留——「系统键盘 + 辅助键盘」是本应用的组合输入方案。
     */
    private boolean imeFromTerminal;
    /** 有没有物理键盘：决定键条是否出现——键盘上本来就有 ESC/Tab/方向键。 */
    private boolean hardKeyboard;
    private android.hardware.input.InputManager inputManager;
    private android.hardware.input.InputManager.InputDeviceListener inputDeviceListener;
    /** onCreate 走完之前不弹「已连接物理键盘」的提示，避免每次冷启动都刷一条。 */
    private boolean uiReady;

    /**
     * 一个标签页 = 一个终端会话 + 它的身份（模式 / 容器名）。
     * id 用会话根进程的 pid（字符串化）：内核保证存活期内唯一，logcat/adb 调试时
     * id 与 ps 直接对上；进程退出立即从表里摘除，pid 复用也就无从撞上。
     */
    private static final class Tab {
        final TermSession session;
        final String mode;       // MODE_LOCAL / MODE_CONTAINER
        final String container;  // 仅容器模式有意义
        /**
         * 这个会话的用户态启动时刻（epoch 毫秒）：在**读取任何配置之前**取。
         *
         * <p>「待应用」登记也有时刻：比登记早启动的会话读的是旧配置，晚的读的是新配置。
         * 用「读配置之前」而不是「进程起来之后」，是为了不让启动过程中（尤其容器
         * prepare 要跑几秒）登记的一条改动被误判成已生效——那种判定会直接销掉
         * 一条其实还要等下次重启的提醒。见 {@link PendingRestart#settle}。
         */
        final long startedAt;
        /**
         * 阅读位置（视口顶部对应的全局行号，-1 = 未记录）。
         * 会话是进程级资产，视口不能只活在 View 里：Activity 重建、切 tab 都要回到原段落。
         */
        int viewportAnchor = -1;

        Tab(TermSession session, String mode, String container, long startedAt) {
            this.session = session;
            this.mode = mode;
            this.container = container;
            this.startedAt = startedAt;
        }
    }

    /**
     * tabId(=根进程 pid) → Tab。LinkedHashMap 保持创建顺序，会话列表按此排序。
     *
     * 进程级（static）：Activity 可能被系统销毁而进程还活着（改系统字体/语言、
     * 开发者选项「不保留活动」、内存回收），会话此时仍在跑。表放在类上，下一个
     * Activity 实例才能把旧 PTY 接管回来，否则它们就成了看不见也停不掉的孤儿。
     * 只在主线程访问。
     */
    private static final java.util.LinkedHashMap<String, Tab> tabs = new java.util.LinkedHashMap<>();
    /** 当前贴在界面上的 tab id；null 表示没有激活的 tab（比如刚退出）。 */
    private static String activeTabId;
    /** 顶栏 chip 的「当前模式」：从激活 tab 派生；无激活 tab 时保持上次值。 */
    private String mode = MODE_LOCAL;
    /** 最近激活 tab 的身份。tab 退出后被「重启」按钮用来重建同类会话——
     *  退出回调会把 tab 从表里摘掉，届时只能靠这两个字段记下它是什么。 */
    private String lastRestartMode = MODE_LOCAL;
    private String lastRestartContainer;

    /** 调试入口：启动后自动敲入的一条命令（正常使用为 null）。 */
    private String pendingCommand;
    /** 本轮启动是否已经做过一次「坏容器 → 换一个」的兜底，防止连环跳。 */
    private boolean fallbackTried;
    /**
     * 界面是否可见（onStart ~ onStop）。后台时关掉重绘、给会话读线程加节流：
     * 持续刷屏的程序在屏幕关着时不该继续吃满 CPU 和电池。
     */
    private boolean activityVisible;

    private View topBar;
    private boolean fullscreen;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREF, MODE_PRIVATE);

        terminal = findViewById(R.id.terminal);
        statusGeom = findViewById(R.id.status_geom);
        statusFont = findViewById(R.id.status_font);
        statusPid = findViewById(R.id.status_pid);
        statusPending = findViewById(R.id.status_pending);
        statusNote = findViewById(R.id.status_note);
        topBar = findViewById(R.id.top_bar);
        btnMode = findViewById(R.id.btn_mode);
        // chip 文本随容器名（以及 root/docker 标记）变长，限宽 + 尾部省略，
        // 别让它把右边的状态行挤没
        btnMode.setSingleLine(true);
        btnMode.setEllipsize(android.text.TextUtils.TruncateAt.END);
        btnMode.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.46f));
        btnMenu = findViewById(R.id.btn_menu);
        keyBar = findViewById(R.id.key_bar);
        keyRow = findViewById(R.id.key_row);
        exitBar = findViewById(R.id.exit_bar);
        exitText = findViewById(R.id.exit_text);
        overlay = findViewById(R.id.overlay);
        overlayText = findViewById(R.id.overlay_text);
        progressStrip = findViewById(R.id.progress_strip);
        progressText = findViewById(R.id.progress_text);
        imageTaskStrip = findViewById(R.id.image_task_strip);
        imageTaskSpinner = findViewById(R.id.image_task_spinner);
        imageTaskText = findViewById(R.id.image_task_text);
        imageTaskCancel = findViewById(R.id.image_task_cancel);
        imageTaskRetry = findViewById(R.id.image_task_retry);
        imageTaskClose = findViewById(R.id.image_task_close);
        final ImageTasks imageTasks = ImageTasks.get(getApplicationContext());
        imageTaskCancel.setOnClickListener(v -> imageTasks.cancel());
        imageTaskRetry.setOnClickListener(v -> imageTasks.retry());
        imageTaskClose.setOnClickListener(v -> imageTasks.dismiss());

        terminal.setGridListener(this);
        terminal.setModifierWatcher(this);
        // 菜单不再挂「长按终端」。长按是 Android 给文本选区的标准手势
        // （TextView 长按 = 选词 + 手柄 +「复制/全选」浮动条），终端要做选区就得
        // 先把它空出来；而且实测它和现有手势打架：vim 鼠标模式下「按住再拖」选段
        // 会被 450ms 的长按抢走（我们还得补发 mouse-up），点终端切键盘时手指
        // 停顿一下也会误弹整个菜单。
        // 现在的入口都是可见控件：顶栏 ⋮（非全屏）/ 长按键行的 ⌨（全屏下也在）。
        // TerminalView 里保留 longPress 钩子，留给将来的选区实现。
        // 会话已退出还继续敲键盘：给一次提示，别让用户对着死 PTY 敲半天
        terminal.setDeadInputListener(new TerminalView.DeadInputListener() {
            @Override
            public void onInputWhileDead() {
                toast(getString(R.string.sess_dead_hint));
            }
        });
        // 捏合改字号后落盘，下次进来还是这个大小
        terminal.setFontSizeListener(new TerminalView.FontSizeListener() {
            @Override
            public void onFontSizeChanged(int sp) {
                prefs.edit().putInt("font_size", sp).apply();
                updateStatus(null);
            }
        });
        terminal.setFontRange(fontMinSp(), fontMaxSp());
        terminal.setTextSizeSp(prefs.getInt("font_size", 13));
        // 行宽：0 = 跟随屏幕（默认），-1 = 不折行，正数 = 固定列宽（不小于屏幕列数）
        terminal.setWrapColumns(prefs.getInt("wrap_cols", 0));
        // 选区手柄尺寸：指腹触屏时指甲会遮住手柄，长度/大小按人可调（菜单「外观」）
        terminal.setHandleMetrics(
                prefs.getInt("handle_stem_dp", 9),
                prefs.getInt("handle_radius_dp", 7),
                prefs.getInt("handle_touch_dp", 22));

        buildKeyBar();
        buildSoftKeyboard();
        containerDialogs = new ContainerDialogs(this);
        menuSheet = new MenuSheet(this, new MenuSheet.Host() {
            @Override
            public void onMenuAction(int id) {
                onMenuClick(id);
            }
        });
        installInputDeviceWatcher();
        installImeWatcher();
        installBackHandler();

        installInsetsHandler();
        // 始终 edge-to-edge：adjustResize + 系统栏混着来的时候，窗口高度和
        // 内容高度对不上（实测竖屏窗口 2340、可见区只到 2220），键盘最后一行
        // 正好落进导航条里点不到。统一由 insets handler 给 root 打 padding，
        // 顶部避状态栏/挖孔、底部避导航条/手势条/输入法，行为在横竖屏一致。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            findViewById(R.id.root).requestApplyInsets();
        }
        // 恢复上次的全屏状态（在会话启动前应用，避免先闪一下顶栏）
        applyFullscreen(prefs.getBoolean("fullscreen", false));

        // 模式 chip：点一下选「本地 / 容器 / 容器与镜像」。以前是两个常驻按钮，
        // 占了顶栏一半宽度，而切换模式其实一天也用不了几次——低频操作不该常驻。
        btnMode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showModePicker();
            }
        });
        // 会话结束条：进程没了，键条留着也没用，把这块位置换成「重启 / 复制输出」
        findViewById(R.id.btn_restart).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                restartLastKind();
            }
        });
        findViewById(R.id.btn_copy_out).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyAll();
            }
        });
        // 点终端 = 打字：系统键盘开着就收起，收着就唤起
        terminal.setTapListener(new TerminalView.TapListener() {
            @Override
            public void onTap() {
                // 用 imeVisible（全局布局监听的真源）判断，而不是 IMM.isActive——
                // 后者只表示有输入法连上，键盘收起后仍可能为 true
                if (imeVisible) {
                    terminal.hideKeyboard();
                    return;
                }
                // 这轮 IME 是用户自己要打字的，弹起时别把辅助键盘顺手关掉
                imeFromTerminal = true;
                terminal.showKeyboard();
            }
        });
        btnMenu.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showMenu(v);
            }
        });

        String saved = prefs.getString("mode", MODE_LOCAL);        // 调试入口：am start ... --es mode container --es cmd "cat /etc/os-release"
        Intent it = getIntent();
        String forced = it == null ? null : it.getStringExtra("mode");
        if (forced != null) {
            saved = forced;
            pendingCommand = it.getStringExtra("cmd");
            if (pendingCommand != null) {
                TermSession.logChunkLimit = 400;
            }
            if (it.hasExtra("fullscreen")) {
                applyFullscreen(it.getBooleanExtra("fullscreen", false));
            }
        }
        refreshInputMode();
        adoptSessions();
        if (forced != null) {
            switchMode(MODE_CONTAINER.equals(forced) ? MODE_CONTAINER : MODE_LOCAL, false);
        } else if (terminal.getSession() == null) {
            switchMode(MODE_CONTAINER.equals(saved) ? MODE_CONTAINER : MODE_LOCAL, false);
        }
        maybeOpenConsole(it);
        // 诊断用：--ei chunklog N 让会话把前 N 个输出块打进日志（默认 3），
        // 用来抓 vim 滚屏等场景下程序到底发了什么转义序列
        int chunkLog = it.getIntExtra("chunklog", -1);
        if (chunkLog >= 0) {
            dev.dualterm.term.TermSession.logChunkLimit = chunkLog;
        }
        maybeKeyTest(it);
        logWindowFlags();
        // 冷启动窗口不在触摸模式，焦点会落到第一个可聚焦控件（模式 chip）上：
        // 物理键盘按 Enter 就成了「打开模式菜单」。终端才是这台设备的主输入面。
        terminal.post(new Runnable() {
            @Override
            public void run() {
                terminal.requestFocus();
            }
        });
        uiReady = true;
    }

    /** 排查「该应用不允许屏幕截图」：把窗口标志打出来，看是不是我们自己的 FLAG_SECURE。 */
    private void logWindowFlags() {
        int flags = getWindow().getAttributes().flags;
        boolean secure = (flags & WindowManager.LayoutParams.FLAG_SECURE) != 0;
        android.util.Log.i("DualTerm",
                "window flags=0x" + Integer.toHexString(flags) + " FLAG_SECURE=" + secure);
    }

    /**
     * 调试/自动化：--es keytest "ctrl+c" 往终端注入一次带修饰键的按键事件。
     *
     * 蓝牙/USB 键盘不在手边时，用它回归硬件键映射（Ctrl 组合、Shift+Tab、Alt、方向键、F 键）。
     * 走的是 TerminalView.dispatchKeyEvent → onKeyDown，与真实按键同一条路径。
     */
    private void maybeKeyTest(Intent intent) {
        if (intent == null) {
            return;
        }
        final String spec = intent.getStringExtra("keytest");
        if (spec == null) {
            return;
        }
        terminal.postDelayed(new Runnable() {
            @Override
            public void run() {
                injectKey(spec);
            }
        }, 5000);
    }

    private void injectKey(String spec) {
        int meta = 0;
        String name = spec.trim().toLowerCase(java.util.Locale.US);
        while (true) {
            if (name.startsWith("ctrl+")) {
                meta |= android.view.KeyEvent.META_CTRL_ON | android.view.KeyEvent.META_CTRL_LEFT_ON;
                name = name.substring(5);
            } else if (name.startsWith("alt+")) {
                meta |= android.view.KeyEvent.META_ALT_ON | android.view.KeyEvent.META_ALT_LEFT_ON;
                name = name.substring(4);
            } else if (name.startsWith("shift+")) {
                meta |= android.view.KeyEvent.META_SHIFT_ON | android.view.KeyEvent.META_SHIFT_LEFT_ON;
                name = name.substring(6);
            } else {
                break;
            }
        }
        int code = keyCodeOf(name);
        if (code == 0) {
            android.util.Log.w("DualTerm", "keytest 无法识别: " + spec);
            return;
        }
        long now = android.os.SystemClock.uptimeMillis();
        terminal.requestFocus();
        terminal.dispatchKeyEvent(new android.view.KeyEvent(
                now, now, android.view.KeyEvent.ACTION_DOWN, code, 0, meta));
        terminal.dispatchKeyEvent(new android.view.KeyEvent(
                now, now, android.view.KeyEvent.ACTION_UP, code, 0, meta));
        android.util.Log.i("DualTerm", "keytest 注入 " + spec + " keyCode=" + code + " meta=" + meta);
    }

    private static int keyCodeOf(String name) {
        if (name.length() == 1) {
            char c = name.charAt(0);
            if (c >= 'a' && c <= 'z') {
                return android.view.KeyEvent.KEYCODE_A + (c - 'a');
            }
            if (c >= '0' && c <= '9') {
                return android.view.KeyEvent.KEYCODE_0 + (c - '0');
            }
        }
        switch (name) {
            case "tab": return android.view.KeyEvent.KEYCODE_TAB;
            case "enter": return android.view.KeyEvent.KEYCODE_ENTER;
            case "esc":
            case "escape": return android.view.KeyEvent.KEYCODE_ESCAPE;
            case "space": return android.view.KeyEvent.KEYCODE_SPACE;
            case "backspace": return android.view.KeyEvent.KEYCODE_DEL;
            case "delete": return android.view.KeyEvent.KEYCODE_FORWARD_DEL;
            case "insert": return android.view.KeyEvent.KEYCODE_INSERT;
            case "up": return android.view.KeyEvent.KEYCODE_DPAD_UP;
            case "down": return android.view.KeyEvent.KEYCODE_DPAD_DOWN;
            case "left": return android.view.KeyEvent.KEYCODE_DPAD_LEFT;
            case "right": return android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
            case "home": return android.view.KeyEvent.KEYCODE_MOVE_HOME;
            case "end": return android.view.KeyEvent.KEYCODE_MOVE_END;
            case "pgup": return android.view.KeyEvent.KEYCODE_PAGE_UP;
            case "pgdn": return android.view.KeyEvent.KEYCODE_PAGE_DOWN;
            case "f1": return android.view.KeyEvent.KEYCODE_F1;
            case "f2": return android.view.KeyEvent.KEYCODE_F2;
            case "f3": return android.view.KeyEvent.KEYCODE_F3;
            case "f4": return android.view.KeyEvent.KEYCODE_F4;
            case "f5": return android.view.KeyEvent.KEYCODE_F5;
            case "f6": return android.view.KeyEvent.KEYCODE_F6;
            case "f7": return android.view.KeyEvent.KEYCODE_F7;
            case "f8": return android.view.KeyEvent.KEYCODE_F8;
            case "f9": return android.view.KeyEvent.KEYCODE_F9;
            case "f10": return android.view.KeyEvent.KEYCODE_F10;
            case "f11": return android.view.KeyEvent.KEYCODE_F11;
            case "f12": return android.view.KeyEvent.KEYCODE_F12;
            default: return 0;
        }
    }

    /** 调试/自动化：--ez console true [--es cmd "ps -a"] 直接打开管理控制台。 */
    private void maybeOpenConsole(android.content.Intent intent) {
        if (intent == null || !intent.getBooleanExtra("console", false)) {
            return;
        }
        android.content.Intent it = new android.content.Intent(this, ConsoleActivity.class);
        String c = intent.getStringExtra("cmd");
        if (c != null) {
            it.putExtra("cmd", c);
        }
        startActivity(it);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String forced = intent == null ? null : intent.getStringExtra("mode");
        if (forced == null) {
            if (intent != null && intent.getBooleanExtra("console", false)) {
                maybeOpenConsole(intent);
            }
            // 调试钩子（keytest）在热交付时也要生效：singleTask 下 am start 落到
            // onNewIntent，不加这行只能冷启动触发
            maybeKeyTest(intent);
            return;
        }
        pendingCommand = intent.getStringExtra("cmd");
        if (pendingCommand != null) {
            TermSession.logChunkLimit = 400;
        }
        switchMode(MODE_CONTAINER.equals(forced) ? MODE_CONTAINER : MODE_LOCAL, true);
        maybeOpenConsole(intent);
    }

    /* -------------------- 模式切换 -------------------- */

    /** 按身份起一个新会话（不动任何现有 tab）。 */
    private void startKind(String sessionMode, String container) {
        if (MODE_LOCAL.equals(sessionMode)) {
            startLocal();
        } else {
            startContainer(container != null ? container : Containers.activeName(this));
        }
    }

    /** 只摘掉并停掉这一个 tab（重启单个会话用，不波及同类 tab）。 */
    private void dropTab(Tab tab) {
        String id = tabIdOf(tab.session);
        tabs.remove(id);
        if (id.equals(activeTabId)) {
            activeTabId = null;
        }
        if (MODE_CONTAINER.equals(tab.mode)) {
            syncContainerRunning(tab.container);
        }
        tab.session.stop();
        updateKeepAlive();
        // 会话从表里摘掉了：哪些登记还有活会话撑着、哪些已经没人用旧配置，当场重算
        resettlePending();
    }

    /**
     * 重启「当前这种」会话。多标签语义下只动一个 tab：
     * 激活 tab 还在 → 只重启它；已被进程退出摘掉 → 按记住的身份另起一个新的，
     * 两种情况都不暗杀其余同类 tab。
     */
    private void restartLastKind() {
        Tab tab = activeTabId != null ? tabs.get(activeTabId) : null;
        if (tab != null) {
            String m = tab.mode;
            String c = tab.container;
            dropTab(tab);
            startKind(m, c);
        } else {
            startKind(lastRestartMode, lastRestartContainer);
        }
    }

    /**
     * 镜像来源引导：一个镜像都没有（或用户明确选了「拉取或导入」）时走到这里。
     *
     * <p>标题不再说「还没有容器」——它现在也可能从「有容器、但用户不想用现有容器」
     * 的路径进来，说的是镜像这一级。
     */
    @Override
    public void showImageSourceGuide() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.image_source_title)
                .setMessage(R.string.image_source_body)
                .setNegativeButton(R.string.button_cancel, null)
                .setNeutralButton(R.string.image_source_import, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        containerDialogs.pickArchiveForImport();
                    }
                })
                .setPositiveButton(R.string.image_source_pull, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        containerDialogs.showPullDialog();
                    }
                })
                .show();
        // 界面别空着：没有贴着的会话（比如冷启动直奔容器模式）就先起本地 shell
        if (terminal.getSession() == null) {
            mode = MODE_LOCAL;
            prefs.edit().putString("mode", MODE_LOCAL).apply();
            updateModeButtons();
            startLocal();
        }
    }

    private void switchMode(String target, boolean restart) {
        switchMode(target, Containers.activeName(this), restart);
    }

    /**
     * 切到（或新建）一个标签页。
     * 多标签语义：同类 tab 已存活就只切换贴屏，绝不暗杀别的 tab；
     * restart=true 才把同类 tab 全部掐掉重建（「重启当前会话」/ 重建容器）。
     */
    private void switchMode(String target, String containerName, boolean restart) {
        // 容器模式一个容器都没有：先在册镜像里建一个（镜像也没有才去拉取/导入），
        // 别把人扔进报错堆栈
        if (MODE_CONTAINER.equals(target) && Containers.items(this).isEmpty()) {
            containerDialogs.newContainer();
            return;
        }
        if (!restart) {
            Tab existing = findTab(target, containerName);
            if (existing != null) {
                attachTab(existing);
                return;
            }
        } else {
            dropTabs(target, containerName);
        }
        mode = target;
        prefs.edit().putString("mode", target).apply();
        updateModeButtons();
        fallbackTried = false;
        if (MODE_LOCAL.equals(target)) {
            startLocal();
        } else {
            startContainer(containerName);
        }
    }

    private void startLocal() {
        // 先落时间再读 root 偏好与配置：登记发生在这之后，这条会话才算「新配置」
        final long startedAt = System.currentTimeMillis();
        try {
            boolean useRoot = prefs.getBoolean("root", false);
            LaunchSpec spec = Shells.localSpec(getApplicationContext(), useRoot);
            startSession(MODE_LOCAL, null, spec, startedAt);
        } catch (Throwable t) {
            showError(getString(R.string.start_local_failed), describe(t));
        }
    }

    @Override
    public void startContainer(String containerName) {
        // 时间先于运行时偏好与 launchSpec 里的所有配置读取：prepare 可能跑几秒，
        // 期间登记的改动不能被这条会话误销（见 Tab.startedAt）
        final long startedAt = System.currentTimeMillis();
        showOverlay(getString(R.string.start_preparing_container, containerName));
        final String preferred = prefs.getString("runtime", "proot");
        final Context appContext = getApplicationContext();
        // 代次号：连续切换容器时，前一个启动任务的回调作废，避免旧容器
        // 启动完成后把界面拉回已经被放弃的容器
        final int gen = startGen.incrementAndGet();

        background.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    ContainerRuntime runtime = ContainerRuntime.create(appContext, preferred);
                    runtime.prepare(new ContainerRuntime.Progress() {
                        @Override
                        public void onProgress(final String message) {
                            postUi(new Runnable() {
                                @Override
                                public void run() {
                                    overlayText.setText(message);
                                }
                            });
                        }
                    });
                    final LaunchSpec spec = runtime.launchSpec(containerName);
                    postUiGen(gen, new Runnable() {
                        @Override
                        public void run() {
                            hideOverlay();
                            fallbackTried = false;
                            Containers.setActive(MainActivity.this, containerName);
                            startSession(MODE_CONTAINER, containerName, spec, startedAt);
                            Containers.setRunning(containerName, true);
                            containerDialogs.reloadContainerSheet();
                            updateStatus(null);
                        }
                    });
                } catch (final Throwable t) {
                    postUiGen(gen, new Runnable() {
                        @Override
                        public void run() {
                            hideOverlay();
                            // 活动容器坏掉（架构不符、rootfs 残缺）时别把人锁死在里面：
                            // 先自动落到另一个能用的容器，全都不行才报错。
                            if (!fallbackTried) {
                                String alt = Containers.firstUsable(MainActivity.this, containerName);
                                if (alt != null) {
                                    fallbackTried = true;
                                    Containers.setActive(MainActivity.this, alt);
                                    toast(getString(R.string.start_container_fallback,
                                            containerName, alt));
                                    startContainer(alt);
                                    return;
                                }
                            }
                            showError(getString(R.string.start_container_failed), describe(t));
                        }
                    });
                }
            }
        });
    }

    /** 容器启动代次守卫的 UI 回调：代次过期或 Activity 已销毁就丢弃。 */
    private void postUiGen(int gen, Runnable r) {
        if (gen != startGen.get()) {
            return;
        }
        postUi(r);
    }

    /** UI 回调统一入口：Activity 已销毁/正在结束时不再回调，防止摸已拆的视图。 */
    private void postUi(Runnable r) {
        if (!isFinishing() && !isDestroyed()) {
            runOnUiThread(r);
        }
    }

    private void startSession(String sessionMode, String container, LaunchSpec spec,
                              long startedAt) {
        int rows = Math.max(3, terminal.getGridRows());
        // 会话按「内容列宽」建（emulator 的 cols）；PTY 宽度可能更窄（不折行模式），
        // setSession 里的第一次网格同步会把它纠正过来
        int cols = Math.max(20, terminal.getContentCols());
        TermSession session = new TermSession(spec, rows, cols, 3000, this);
        // 后台起的会话（通知点回来之前/重建后）一开始就按节流跑
        session.setThrottled(!activityVisible);
        try {
            session.start();
        } catch (Throwable t) {
            showError(getString(R.string.start_session_failed),
                    t instanceof TermSession.PtyException
                            ? getString(R.string.pty_failed, ((TermSession.PtyException) t).errno)
                            : describe(t));
            return;
        }
        // id = 根进程 pid：start() 成功后必然 > 0，存活期内内核保证唯一
        Tab tab = new Tab(session, sessionMode, container, startedAt);
        tabs.put(String.valueOf(session.getPid()), tab);
        attachTab(tab);
        updateKeepAlive();
        // 这个会话是照着当前配置启动的：落在它身上的「待应用」要按时刻重算——
        // 同容器还有更早启动的 tab 时不能销账（它仍在用旧配置），而全局条目在
        // 「一个比登记更早的容器会话都不剩」时才销。见 PendingRestart.settle。
        resettlePending();
        updateStatus(null);
        // 接了物理键盘（蓝牙/USB）就别强弹软键盘：横屏时软键盘能吃掉大半个屏幕，
        // 终端会被压到只剩两三行，而且软键盘窗口是 secure 的，连截图都会被系统拦掉。
        if (!hasHardKeyboard()) {
            terminal.showKeyboard();
        }
    }

    private boolean hasHardKeyboard() {
        return detectHardKeyboard();
    }

    private static String tabIdOf(TermSession session) {
        return String.valueOf(session.getPid());
    }

    /** 找一个同类且存活的 tab（模式相同；容器模式还要求容器同名）。 */
    private Tab findTab(String sessionMode, String containerName) {
        for (Tab t : tabs.values()) {
            if (!t.mode.equals(sessionMode)) {
                continue;
            }
            if (MODE_CONTAINER.equals(sessionMode) && containerName != null
                    && !containerName.equals(t.container)) {
                continue;
            }
            if (t.session.isRunning()) {
                return t;
            }
        }
        return null;
    }

    /**
     * 掐掉匹配的 tab 并同步摘表（stop() 只发信号，onExit 的摘表是异步的；
     * 先摘再停才能保证保活计数与本方法语义同步）。
     */
    private void dropTabs(String sessionMode, String containerName) {
        java.util.Iterator<Tab> it = tabs.values().iterator();
        java.util.List<String> stoppedContainers = new java.util.ArrayList<>();
        while (it.hasNext()) {
            Tab t = it.next();
            if (!t.mode.equals(sessionMode)) {
                continue;
            }
            if (MODE_CONTAINER.equals(sessionMode) && containerName != null
                    && !containerName.equals(t.container)) {
                continue;
            }
            it.remove();
            if (tabIdOf(t.session).equals(activeTabId)) {
                activeTabId = null;
            }
            if (MODE_CONTAINER.equals(t.mode)) {
                stoppedContainers.add(t.container);
            }
            t.session.stop();
        }
        for (String name : stoppedContainers) {
            syncContainerRunning(name);
        }
        updateKeepAlive();
        resettlePending();
    }

    /** 同容器还有存活的 tab 就保持 running 标记，全退干净才摘。 */
    private void syncContainerRunning(String containerName) {
        for (Tab t : tabs.values()) {
            if (MODE_CONTAINER.equals(t.mode) && containerName.equals(t.container)
                    && t.session.isRunning()) {
                return;
            }
        }
        Containers.setRunning(containerName, false);
        containerDialogs.reloadContainerSheet();
    }

    /**
     * 接管进程里还活着的会话（Activity 被销毁过、进程没死的情形）。
     * 没接管这一步，旧 PTY 会继续跑但界面上再也看不到、也停不掉。
     */
    private void adoptSessions() {
        if (tabs.isEmpty()) {
            return;
        }
        for (Tab t : tabs.values()) {
            t.session.setListener(this);
            t.session.setThrottled(!activityVisible);
        }
        Tab target = activeTabId == null ? null : tabs.get(activeTabId);
        if (target == null) {
            for (Tab t : tabs.values()) {
                if (t.session.isRunning()) {
                    target = t;
                    break;
                }
            }
        }
        if (target != null) {
            attachTab(target);
        } else {
            activeTabId = null;
        }
        updateKeepAlive();
    }

    /** 把当前视口的阅读位置存进所属 tab（切 tab / 进后台 / Activity 销毁前）。 */
    private void saveViewportAnchor() {
        TermSession current = terminal.getSession();
        if (current == null) {
            return;
        }
        Tab tab = tabs.get(tabIdOf(current));
        if (tab != null) {
            tab.viewportAnchor = terminal.getViewportAnchor();
        }
    }

    /** 贴一个 tab 到界面上，并把它记为「当前」。 */
    private void attachTab(Tab tab) {
        activeTabId = tabIdOf(tab.session);
        mode = tab.mode;
        prefs.edit().putString("mode", tab.mode).apply();
        lastRestartMode = tab.mode;
        lastRestartContainer = tab.container;
        attach(tab.session);
        updateModeButtons();
    }

    /**
     * 会话数变了就同步保活状态：还有活着的会话就顶前台服务 + 唤醒锁，一个不剩就收摊。
     * 只在 UI 线程调用（tabs 不是并发容器）。
     */
    private void updateKeepAlive() {
        int alive = 0;
        for (Tab t : tabs.values()) {
            if (t.session != null && t.session.isRunning()) {
                alive++;
            }
        }
        SessionService.sync(getApplicationContext(), alive);
    }

    private void attach(TermSession session) {
        saveViewportAnchor();
        terminal.setSession(session);
        Tab tab = tabs.get(tabIdOf(session));
        if (tab != null) {
            terminal.setViewportAnchor(tab.viewportAnchor);
        }
        terminal.requestFocus();
        session.resize(terminal.getGridRows(),
                terminal.getContentCols(), terminal.getPtyCols());
        // 切到一个已经退出的会话（比如刚才 crash 掉的那个）也要把结束条显示出来
        if (!session.isRunning()) {
            showExitBar(lastExitCode);
        } else {
            hideExitBar();
        }
        updateStatus(null);
        terminal.postInvalidateOnAnimation();
    }

    /* -------------------- 会话结束反馈 -------------------- */

    /**
     * 进程退出后的界面反馈。取舍：
     * <ul>
     *   <li><b>不弹对话框</b>——退出往往伴随报错，遮住终端等于遮住最需要读的那几行</li>
     *   <li><b>键条原地换成结束条</b>——PTY 已经死了，键条按了也没用；这块位置本来就是拇指区，
     *       换成「重启 / 复制输出」既不增加高度也不改变布局</li>
     *   <li><b>区分退出原因</b>：exit 0 是正常收工；128+n 是被信号杀（Ctrl-C 是 130、
     *       OOM 是 137）；其余是异常返回码。颜色上只对非 0 报警</li>
     *   <li><b>物理键盘下同样显示</b>：这不是键盘替身，而是恢复入口</li>
     * </ul>
     */
    private void showExitBar(int code) {
        sessionEnded = true;
        exitText.setText(getString(R.string.exit_note_onscreen, describeExit(code)));
        exitText.setTextColor(code == 0 ? 0xFF8A90A0 : 0xFFFF8A65);
        exitBar.setVisibility(View.VISIBLE);
        updateChrome();
    }

    private void hideExitBar() {
        if (sessionEnded) {
            sessionEnded = false;
            exitBar.setVisibility(View.GONE);
            // 重启之后键条要按「有没有物理键盘」重新出现
            refreshInputMode();
        }
    }

    /** 128+n 是 waitpid 的信号编码：130 = SIGINT、137 = SIGKILL、143 = SIGTERM。 */
    private String describeExit(int code) {
        if (code == 0) {
            return getString(R.string.exit_normal);
        }
        if (code > 128 && code <= 192) {
            int sig = code - 128;
            String name;
            switch (sig) {
                case 1:
                    name = "SIGHUP";
                    break;
                case 2:
                    name = "SIGINT";
                    break;
                case 9:
                    name = "SIGKILL";
                    break;
                case 15:
                    name = "SIGTERM";
                    break;
                default:
                    name = "signal " + sig;
                    break;
            }
            return getString(R.string.exit_killed_by, name, code);
        }
        if (code < 0) {
            return getString(R.string.exit_abnormal, code);
        }
        return getString(R.string.exit_abnormal_code, code);
    }

    /* -------------------- TermSession.Listener -------------------- */

    @Override
    public void onOutput(TermSession session) {
        // 界面不可见时不必重绘：窗口本来就不合成，调用只会白排一次遍历
        if (activityVisible && terminal.getSession() == session) {
            terminal.postInvalidateOnAnimation();
        }
        String cmd = pendingCommand;
        if (cmd != null && terminal.getSession() == session) {
            pendingCommand = null;
            final TermSession target = session;
            final String text = cmd;
            // 等提示符刷出来再敲命令
            terminal.postDelayed(new Runnable() {
                @Override
                public void run() {
                    target.write(text + "\n");
                }
            }, 600);
        }
    }

    /**
     * OSC 52：程序请求写系统剪贴板（vim `"+y`、tmux copy-mode 等）。
     * 安全边界全在这层（roadmap 定稿）：菜单开关默认关 + 仅应用前台时写入，
     * 焦点判定放 UI 线程，避免从读线程摸窗口状态。
     */
    @Override
    public void onClipboardWrite(final TermSession session, final String text) {
        if (text == null || text.isEmpty() || !prefs.getBoolean("osc52", false)) {
            return;
        }
        postUi(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed() || !hasWindowFocus()) {
                    return;
                }
                copyToClipboard(text, R.string.clip_written);
            }
        });
    }

    @Override
    public void onExit(final TermSession session, final int code) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                String id = tabIdOf(session);
                Tab tab = tabs.remove(id);
                if (tab != null && MODE_CONTAINER.equals(tab.mode)) {
                    // 用 tab 自带的容器名清 running 标记，避免与 setActive 的竞态误清新容器；
                    // 同容器若还有别的活 tab，标记要留着
                    syncContainerRunning(tab.container);
                }
                if (tab != null && id.equals(activeTabId)) {
                    activeTabId = null;
                    lastRestartMode = tab.mode;
                    lastRestartContainer = tab.container;
                }
                boolean pendingChanged = resettlePending();
                if (terminal.getSession() == session) {
                    lastExitCode = code;
                    showExitBar(code);
                    updateStatus(describeExit(code));
                } else if (pendingChanged) {
                    // 退掉的不是贴屏会话：行列数不用动，但「待应用 N」可能刚变过
                    updateStatus(null);
                }
                updateKeepAlive();
            }
        });
    }

    /* -------------------- TerminalView 回调 -------------------- */

    @Override
    public void onGridChanged(int rows, int contentCols, int ptyCols) {
        TermSession session = terminal.getSession();
        if (session != null) {
            // 内容列宽与 PTY 列宽可能不同（不折行模式：屏幕模型宽、程序按屏幕宽排版）
            session.resize(rows, contentCols, ptyCols);
        }
        updateStatus(null);
    }

    @Override
    public void onModifiersChanged() {
        updateModifierButtons();
    }

    /* -------------------- 状态与提示 -------------------- */

    /**
     * 模式 chip = 顶栏唯一的「我现在在哪儿」。
     *
     * 除了模式名，还捎上两个只在 chip 上能看见的身份：本地会话是否 su 提权（root）、
     * 容器会话是否走 docker 运行时。信息取自**会话的 LaunchSpec**而不是 prefs——
     * 菜单里切 Root Shell / 运行时是「下次启动生效」，拿配置值会显示成已经切了，
     * 实际还在旧身份里跑；会话没起来时才回退到配置值（这时显示的就是预期值）。
     */
    private void updateModeButtons() {
        Tab tab = activeTabId != null ? tabs.get(activeTabId) : null;
        boolean local = tab != null ? MODE_LOCAL.equals(tab.mode) : MODE_LOCAL.equals(mode);
        TermSession session = terminal.getSession();
        LaunchSpec spec = session == null ? null : session.getSpec();
        boolean root = spec != null ? spec.root : prefs.getBoolean("root", false);
        boolean docker = spec != null
                ? spec.docker
                : "docker".equals(prefs.getString("runtime", "proot"));

        StringBuilder label = new StringBuilder(
                local ? getString(R.string.mode_local)
                        : getString(R.string.chip_container, tab != null ? tab.container
                                : Containers.activeName(this)));
        if (local && root) {
            label.append(" · root");
        }
        if (!local && docker) {
            label.append(" · docker");
        }
        // 不再在文案里拼 ▾：三角是字体字形，与实际能否下拉无关（会话事件时
        // chip 一样可点），却每次都让 chip 的宽度跟着字数抖一下。
        // 每帧状态刷新都会走到这里，同文本就不重设，免得白触发一次 layout
        if (!label.toString().contentEquals(btnMode.getText())) {
            btnMode.setText(label);
        }
        btnMode.setTextColor(local ? COLOR_TEXT : COLOR_ACCENT);
    }

    private void updateModifierButtons() {
        if (keyBarUi != null) {
            keyBarUi.refreshModifiers(terminal);
        }
    }

    /**
     * 状态并进顶栏一行（以前是独立的一整行，只为了显示 pid 和行列数）。
     * 全屏时顶栏是收起的，这时额外消息改用 Toast，否则「进程已退出」没人看得见。
     *
     * <p>四段各写各的（{@link #setSegment}）：值没变的段不 setText。这一行被改的
     * 频次差得很远——resize 每帧都可能来、字号每次捏合来一次、pid 一个会话一次、
     * 「待应用」几天一次。拼整串的话，最频繁的那个会把其它段一起重排。
     *
     * <p>文案口径：只写终端自己的几何信息（内容列宽 × 行数、字号、pid）与
     * 「待应用 N」。模式/容器名不写——左边 chip 本身就是下拉选择器，点开就是
     * 完整列表，顶栏再写一遍是重复。
     */
    @Override
    public void updateStatus(String extra) {
        TermSession session = terminal.getSession();
        if (session != null) {
            // 列数报「内容列宽」（程序看到的宽度）；行宽大于屏幕时这也提示了可横向拖动
            setSegment(statusGeom, terminal.getContentCols() + "x" + terminal.getGridRows());
            // 字号跟着行列数一起变，捏合时看这里就知道停在几号（用户反馈：光看字猜不出 sp 值）
            setSegment(statusFont, terminal.getTextSizeSp() + "sp");
            setSegment(statusPid, session.getPid() > 0 ? String.valueOf(session.getPid()) : null);
        } else {
            setSegment(statusGeom, getString(R.string.status_waiting));
            setSegment(statusFont, null);
            setSegment(statusPid, null);
        }
        // 改了配置但还没在现行会话上生效时，这一行是唯一的常驻提示：
        // 用户在哪个页面都能看见「还有 N 项没应用」，不用去菜单里翻。
        int pending = PendingRestart.count(this);
        setSegment(statusPending, pending > 0
                ? getString(R.string.status_pending, pending) : null);

        // 末尾的补充消息：extra 通常是 describeExit() 的整句，已经说明白怎么退的，
        // 就不要再缀一个重复的「已退出」。
        String note = null;
        if (session != null && !session.isRunning()
                && (extra == null || extra.isEmpty())) {
            note = getString(R.string.status_exited);
        }
        if (extra != null && !extra.isEmpty()) {
            // 段与段之间只留空白，不再在文案里拼「· 」：分隔符跟着状态漂移的
            // 问题（贴在前一段末尾、前一段收起时跑到行首）从根上不存在
            note = extra;
            if (fullscreen) {
                toast(extra);
            }
        }
        setSegment(statusNote, note);
        // 会话刚起来时 LaunchSpec 才拿到手（root / docker 标记在里面），
        // 所以 chip 跟着状态一起刷：省得另外找"会话启动完成"的回调点
        updateModeButtons();
    }

    /**
     * 给状态行的某一段赋值：空值收起（GONE 不占位），值没变就一次 View 都不碰。
     *
     * <p>「值没变就跳过」是这一行唯一的性能要求：它每次 resize、每次捏合、每次
     * 配置登记都会被调用一次，全部转成 setText 的话，一次捏合字号会让四段（连
     * 同整行的横滑位置与选中态）都重排。
     */
    private static void setSegment(TextView tv, String text) {
        if (tv == null) {
            return;
        }
        boolean want = text != null && !text.isEmpty();
        if (!want) {
            if (tv.getVisibility() != View.GONE) {
                tv.setVisibility(View.GONE);
            }
            return;
        }
        if (tv.getVisibility() == View.VISIBLE && text.contentEquals(tv.getText())) {
            return;
        }
        tv.setText(text);
        if (tv.getVisibility() != View.VISIBLE) {
            tv.setVisibility(View.VISIBLE);
        }
    }

    private void showOverlay(String message) {
        overlayText.setText(message);
        overlay.setVisibility(View.VISIBLE);
    }

    private void hideOverlay() {
        overlay.setVisibility(View.GONE);
    }

    @Override
    public void showError(String title, String message) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message == null ? getString(R.string.err_unknown) : message)
                .setPositiveButton(R.string.btn_ok, null)
                .show();
    }

    private String describe(Throwable t) {
        // 只带资源 id 的异常在这里统一出人话（第 36 节：纯逻辑类不拼句子）
        if (t instanceof dev.dualterm.term.Shells.BadNameException) {
            return ((dev.dualterm.term.Shells.BadNameException) t).render(this);
        }
        return dev.dualterm.util.ResException.describe(this, t);
    }

    @Override
    public void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    /* -------------------- 功能键条 -------------------- */

    /**
     * 键条装配下沉到 ui/KeyBar：键位、样式、图标键行为都在那边；宿主只提供
     * 终端 / 辅助键盘 / IME / 全屏 / 菜单这些行为入口。编辑键与 F 键在自制键盘。
     */
    private void buildKeyBar() {
        keyBarUi = new KeyBar(keyBar, keyRow, new KeyBar.Host() {
            @Override
            public TerminalView terminal() {
                return terminal;
            }

            @Override
            public SoftKeyboard softKeyboard() {
                return softKbd;
            }

            @Override
            public boolean imeVisible() {
                return imeVisible;
            }

            @Override
            public void onKeyboardShown() {
                imeFromTerminal = true;
                terminal.showKeyboard();
            }

            @Override
            public void onToggleFullscreen() {
                applyFullscreen(!fullscreen);
            }

            @Override
            public void onMenu(View anchor) {
                showMenu(anchor);
            }

            @Override
            public String storedQuickBar() {
                return prefs.getString("key_bar", null);
            }

            @Override
            public void storeQuickBar(String value) {
                if (value == null) {
                    prefs.edit().remove("key_bar").apply();
                } else {
                    prefs.edit().putString("key_bar", value).apply();
                }
            }
        });
        keyBarUi.build();
    }

    /* -------------------- 自绘软键盘（构建在 dev.dualterm.ui.SoftKeyboard） -------------------- */

    private void buildSoftKeyboard() {
        softKbd = new SoftKeyboard(new SoftKeyboard.Host() {
            @Override
            public TerminalView terminal() {
                return terminal;
            }

            @Override
            public int dp(int value) {
                return MainActivity.this.dp(value);
            }

            @Override
            public boolean hardKeyboard() {
                return hardKeyboard;
            }

            @Override
            public boolean sessionEnded() {
                return sessionEnded;
            }

            @Override
            public String storedKeysJson() {
                return prefs.getString("soft_kbd_keys", null);
            }

            @Override
            public void storeKeysJson(String json) {
                if (json == null) {
                    prefs.edit().remove("soft_kbd_keys").apply();
                } else {
                    prefs.edit().putString("soft_kbd_keys", json).apply();
                }
            }

            @Override
            public int maxCustomRows() {
                return prefs.getInt("soft_kbd_max_rows", 4);
            }

            @Override
            public void onSoftKbdVisibilityChanged(boolean visible) {
                if (keyBarUi != null) {
                    keyBarUi.setKeyboardAccent(visible);
                }
                updateChrome();
                // kbd 高度变了，终端那一份 weight 必须重算：只让 key_bar 重新测量
                // 会留下「键盘多高、终端还是老高度」的错位（实测最后一行被挤到屏幕外）
                View flow = (View) keyBar.getParent();
                if (flow != null) {
                    flow.requestLayout();
                }
                updateStatus(null);
            }
        });
        softKbd.build((ViewGroup) findViewById(R.id.kbd),
                getResources().getConfiguration().orientation
                        == android.content.res.Configuration.ORIENTATION_LANDSCAPE);
    }

    /* -------------------- 模式选择 -------------------- */

    private void showModePicker() {
        new SessionPicker(this, btnMode, new SessionPicker.Host() {
            @Override
            public java.util.List<String> sessionLabels() {
                java.util.List<String> labels = new java.util.ArrayList<>();
                // 只有文案：哪一行是当前贴屏的由 SessionPicker 按 activeIndex()
                // 用强调色 + 加粗标，不再往标签里塞「● 」前缀——前缀会把每一行的
                // 文字起点推向右边，用户还得先认出「那个点在说我在哪」。
                for (Tab t : tabs.values()) {
                    labels.add((MODE_LOCAL.equals(t.mode)
                                    ? getString(R.string.mode_local)
                                    : getString(R.string.sess_row_container, t.container))
                            + " · pid " + t.session.getPid()
                            + (t.session.isRunning() ? "" : getString(R.string.sess_row_exited)));
                }
                return labels;
            }

            @Override
            public String activeContainer() {
                // 只给「新建容器会话」的提示文案用（图标按钮的长按说明）
                return Containers.activeName(MainActivity.this);
            }

            @Override
            public int containerCount() {
                return Containers.items(MainActivity.this).size();
            }

            @Override
            public void onSwitchSession(int index) {
                // 会话列表项：按创建顺序找到对应 tab
                int i = 0;
                for (Tab t : tabs.values()) {
                    if (i++ == index) {
                        attachTab(t);
                        return;
                    }
                }
            }

            @Override
            public void onNewLocal() {
                // 新建 = 直接起会话，已有本地 tab 不会被复用也不会被杀
                startLocal();
            }

            @Override
            public void onNewContainer() {
                newContainerSession();
            }

            @Override
            public void onContainers() {
                containerDialogs.showContainersDialog();
            }

            @Override
            public int maxVisibleRows() {
                // 与辅助键盘行数上限同一套做法：一条 prefs 整数，菜单里可改
                return sessionRowsMax();
            }

            @Override
            public int activeIndex() {
                int i = 0;
                for (java.util.Map.Entry<String, Tab> e : tabs.entrySet()) {
                    if (e.getKey().equals(activeTabId)) {
                        return i;
                    }
                    i++;
                }
                return -1;
            }
        }).show();
    }

    /**
     * 新建容器会话：没有容器先引导，只有一个直接进，多个先问「在哪个容器里」。
     *
     * <p>以前固定进活动容器——想在另一个容器里开会话，得先去容器管理把它设为
     * 活动再回来，绕一圈。选择只在「有得选」时才出现：只有一个容器还弹一层
     * 选择，纯粹是白点一下。
     */
    private void newContainerSession() {
        // 链条「在册容器 → 在册镜像 → 拉取/导入」的逐级显式选择收在对话框层：
        // 同一级只有一个选项时也不默认选中，用户必须自己点。
        containerDialogs.newContainerSession();
    }

    /** 在指定容器里开新会话：切到容器模式，活动容器随这次启动改到它。 */
    @Override
    public void openContainerSession(String name) {
        applyContainerMode();
        refreshModeChip();
        startContainer(name);
    }

    /* -------------------- 输入设备自适应 -------------------- */

    /**
     * 物理键盘有没有插上，决定「键条要不要存在」「软键盘按钮有没有意义」。
     *
     * 蓝牙键盘热插拔不会改 Configuration（除非系统重启/旋转），所以还得听
     * InputManager 的设备增删事件，否则拔了键盘键条不回来、插上也不消失。
     */
    private void installInputDeviceWatcher() {
        inputManager = (android.hardware.input.InputManager) getSystemService(INPUT_SERVICE);
        if (inputManager == null) {
            return;
        }
        inputDeviceListener = new android.hardware.input.InputManager.InputDeviceListener() {
            @Override
            public void onInputDeviceAdded(int deviceId) {
                refreshInputMode();
            }

            @Override
            public void onInputDeviceRemoved(int deviceId) {
                refreshInputMode();
            }

            @Override
            public void onInputDeviceChanged(int deviceId) {
                refreshInputMode();
            }
        };
        inputManager.registerInputDeviceListener(inputDeviceListener,
                new android.os.Handler(getMainLooper()));
    }

    /**
     * chrome 显隐的唯一入口。全屏、软键盘、物理键盘、会话结束这些状态都会改
     * 顶栏/键条的可见性，原来散在各自的回调里互相覆盖；现在汇到一处统一计算。
     *
     * 关键场景——横屏 + 软键盘：1080px 高的屏键盘吃掉 728px（实测 MIUI），
     * adjustResize 只给窗口留 276px，顶栏 38dp + 键条 46dp ≈ 230px，终端
     * 只剩 1 行还溢出（底部被键盘盖住）。此时收起顶栏、键条压到 28dp，
     * 把三四个终端行还回来；竖屏空间充裕，保持原布局不动。
     */
    private void updateChrome() {
        boolean landscape = getResources().getConfiguration().orientation
                == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        boolean tight = (kbdShowing() || imeVisible) && landscape;
        // 自绘键盘没那么高，横屏也留得住顶栏；只有系统 IME（对话框里的输入框）
        // 才会把窗口压到 100dp，那时顶栏让位
        topBar.setVisibility((fullscreen || (imeVisible && landscape))
                ? View.GONE : View.VISIBLE);
        keyBar.setVisibility((hardKeyboard || sessionEnded) ? View.GONE : View.VISIBLE);
        if (keyBarUi != null) {
            keyBarUi.setButtonsVisible(!hardKeyboard);
            keyBarUi.setCompact(tight);
        }
        if (kbdShowing() && (hardKeyboard || sessionEnded)) {
            softKbd.setVisible(false);
        }
        softKbd.applyMetrics(landscape);
    }

    /** 键盘还没构建时（onCreate 前段）updateChrome 也会跑，统一从这里取。 */
    private boolean kbdShowing() {
        return softKbd != null && softKbd.isVisible();
    }

    private void refreshInputMode() {
        boolean hw = detectHardKeyboard();
        if (hw != hardKeyboard) {
            hardKeyboard = hw;
            if (hw && uiReady) {
                toast(getString(R.string.hw_kbd_connected));
            }
        }
        if (terminal != null) {
            // 插拔外接键盘会改变「输入法要不要接管硬键盘字母」的判定
            terminal.setImeTakeoverMode(takeoverMode());
            terminal.setExternalKeyboard(hardKeyboard);
        }
        // 会话结束时键条本来就该让位给结束条，键盘插拔也不能把它顶回来
        updateChrome();
        updateStatus(null);
    }

    /** 菜单「外接键盘中文输入」的三态设置，默认自动。 */
    private int takeoverMode() {
        int mode = prefs.getInt("hw_ime", 0);
        return mode == 1 || mode == 2 ? mode : 0;
    }

    private String takeoverLabel() {
        switch (takeoverMode()) {
            case 1:
                return getString(R.string.ime_takeover_always);
            case 2:
                return getString(R.string.ime_takeover_never);
            default:
                return getString(terminal != null && terminal.isImeTakeover()
                        ? R.string.ime_takeover_auto_on : R.string.ime_takeover_auto_off);
        }
    }

    /**
     * 外接键盘的中文输入策略。
     *
     * 「自动」跟输入法窗口的可见性走：系统「使用屏幕键盘」关着时候选栏不可见，
     * 组词变成盲打，残留拼音会以错词或原始拼音漏进命令行（实测），所以那种情况下
     * 保持字母直发。「始终」给候选画在自己窗口里的输入法、以及 API 30 以下用；
     * 「从不」保留「硬键盘敲命令 + 软键盘点拼音」的混用通路。
     */
    private String wrapColsLabel() {
        int v = prefs.getInt("wrap_cols", 0);
        if (v == TerminalView.WRAP_NO_WRAP) {
            return getString(R.string.wrap_nowrap_label);
        }
        return v > 0 ? getString(R.string.wrap_fixed_value, v) : getString(R.string.wrap_follow_screen);
    }

    /**
     * 行宽。三档语义：
     *
     * <ul>
     *   <li><b>跟随屏幕</b>：折行宽度 = 屏幕列数，与旧行为一致（默认）。</li>
     *   <li><b>固定列宽</b>：逻辑行超过该宽度才折行；屏幕比它窄时横向拖动看右侧。
     *       程序也按这个宽度排版（`ls`、`ps` 的输出宽度跟着变）。</li>
     *   <li><b>不折行</b>：一行有内容就不折，屏幕模型按 1024 列存，横向拖动查看。
     *       程序仍按屏幕宽排版，超宽只来自程序自己不知道宽度的输出（cat 长行、
     *       日志、JSON），所以 vim 之类全屏应用不会被拉成 1024 列。</li>
     * </ul>
     */
    /**
     * 行宽。两段式：先选模式，固定列宽时才给具体列数。
     *
     * <p>早前是 {@code setSingleChoiceItems} 的 7 项平铺列表（跟随屏幕 / 80–200 /
     * 不折行），把「模式」和「参数」混成一串对等选项：看不出一档相对自己屏幕是宽
     * 还是窄（缺屏幕列数这个锚点），也只能选到拍出来的五档。现在拆开——模式三选一，
     * 「固定列宽」下面单独给列数（步进 10、可直接输入，下限取屏幕列数），
     * 一次确定后统一生效。
     */
    private void showWrapColsDialog() {
        final int screenCols = terminal.getGridCols();
        final int sp = Math.round(terminal.getTextSizeSp());
        final int minCols = Math.max(20, screenCols);
        final int stored = prefs.getInt("wrap_cols", 0);
        // 上次用过的固定列宽：切走再切回来不用重新调
        final int lastFixed = clampCols(prefs.getInt("wrap_cols_fixed", 120), minCols);

        final int MODE_SCREEN = 0;
        final int MODE_FIXED = 1;
        final int MODE_NO_WRAP = 2;
        int curMode = stored == TerminalView.WRAP_NO_WRAP ? MODE_NO_WRAP
                : (stored > 0 ? MODE_FIXED : MODE_SCREEN);

        int pad = dp(20);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, dp(12), pad, 0);

        // 锚点：不写这一行，用户没法判断「80 列」相对自己屏幕是宽还是窄
        TextView anchor = new TextView(this);
        anchor.setText(getString(R.string.wrap_anchor, screenCols, sp));
        anchor.setTextSize(12);
        anchor.setTextColor(0xFF9AA0AC);
        box.addView(anchor);

        final RadioGroup group = new RadioGroup(this);
        group.setOrientation(RadioGroup.VERTICAL);
        final RadioButton rbScreen = new RadioButton(this);
        rbScreen.setText(R.string.wrap_follow_screen);
        rbScreen.setId(View.generateViewId());
        final RadioButton rbFixed = new RadioButton(this);
        rbFixed.setText(R.string.wrap_fixed_cols);
        rbFixed.setId(View.generateViewId());
        final RadioButton rbNoWrap = new RadioButton(this);
        rbNoWrap.setText(R.string.wrap_no_wrap);
        rbNoWrap.setId(View.generateViewId());
        group.addView(rbScreen);
        group.addView(rbFixed);
        group.addView(rbNoWrap);
        box.addView(group);

        // 列数行：缩进到单选文字下方，只在「固定列宽」时可用
        final LinearLayout colsRow = new LinearLayout(this);
        colsRow.setOrientation(LinearLayout.HORIZONTAL);
        colsRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        colsRow.setPadding(dp(36), 0, 0, dp(4));

        final TextView minus = stepButton("−");
        final EditText colsInput = new EditText(this);
        colsInput.setSingleLine(true);
        colsInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        colsInput.setGravity(android.view.Gravity.CENTER);
        colsInput.setText(String.valueOf(lastFixed));
        colsInput.setSelectAllOnFocus(true);
        final TextView plus = stepButton("+");
        TextView unit = new TextView(this);
        unit.setText(R.string.wrap_unit_cols);
        unit.setTextSize(13);
        unit.setPadding(dp(6), 0, 0, 0);

        LinearLayout.LayoutParams stepLp =
                new LinearLayout.LayoutParams(dp(44), dp(40));
        colsRow.addView(minus, stepLp);
        LinearLayout.LayoutParams inputLp =
                new LinearLayout.LayoutParams(dp(84), ViewGroup.LayoutParams.WRAP_CONTENT);
        colsRow.addView(colsInput, inputLp);
        colsRow.addView(plus, new LinearLayout.LayoutParams(dp(44), dp(40)));
        colsRow.addView(unit);
        box.addView(colsRow);

        minus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                colsInput.setText(String.valueOf(
                        clampCols(readCols(colsInput, minCols) - 10, minCols)));
            }
        });
        plus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                colsInput.setText(String.valueOf(
                        clampCols(readCols(colsInput, minCols) + 10, minCols)));
            }
        });

        final TextView hint = new TextView(this);
        hint.setTextSize(12);
        hint.setTextColor(0xFF9AA0AC);
        hint.setPadding(0, dp(10), 0, 0);
        box.addView(hint);

        group.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup g, int checkedId) {
                boolean fixed = checkedId == rbFixed.getId();
                colsRow.setAlpha(fixed ? 1f : 0.4f);
                colsInput.setEnabled(fixed);
                minus.setEnabled(fixed);
                plus.setEnabled(fixed);
                if (checkedId == rbScreen.getId()) {
                    hint.setText(getString(R.string.wrap_hint_screen, screenCols));
                } else if (checkedId == rbNoWrap.getId()) {
                    hint.setText(R.string.wrap_hint_nowrap);
                } else {
                    hint.setText(getString(R.string.wrap_hint_fixed, screenCols));
                }
            }
        });
        group.check(curMode == MODE_NO_WRAP ? rbNoWrap.getId()
                : (curMode == MODE_FIXED ? rbFixed.getId() : rbScreen.getId()));
        if (curMode != MODE_FIXED) {
            // check() 在 listener 之后可能不再回调，这里补一次初始态
            colsRow.setAlpha(0.4f);
            colsInput.setEnabled(false);
            minus.setEnabled(false);
            plus.setEnabled(false);
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.wrap_title)
                .setView(box)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.button_ok, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        int value;
                        if (group.getCheckedRadioButtonId() == rbNoWrap.getId()) {
                            value = TerminalView.WRAP_NO_WRAP;
                        } else if (group.getCheckedRadioButtonId() == rbFixed.getId()) {
                            value = clampCols(readCols(colsInput, minCols), minCols);
                            prefs.edit().putInt("wrap_cols_fixed", value).apply();
                            // 等于屏幕列数与「跟随屏幕」行为等价，但转屏/改字号时两者
                            // 会分家（固定值不动，屏幕列数变了 → 突然能横拖）。存成 0
                            // 让菜单只显示一个真值，也避免留下「42 列」这种假固定档。
                            if (value <= screenCols) {
                                value = 0;
                            }
                        } else {
                            value = 0;
                        }
                        prefs.edit().putInt("wrap_cols", value).apply();
                        terminal.setWrapColumns(value);
                        toast(getString(R.string.wrap_toast, wrapColsLabel()));
                    }
                })
                .show();
        // 别一开窗就弹数字键盘：只在用户点输入框时才弹
        Window w = dialog.getWindow();
        if (w != null) {
            w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        }
    }

    /** 步进按钮：文字要大、可点区域按 44dp 给。 */
    private TextView stepButton(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(20);
        tv.setGravity(android.view.Gravity.CENTER);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setContentDescription(getString(label.equals("+")
                ? R.string.wrap_plus_desc : R.string.wrap_minus_desc));
        return tv;
    }

    private static int readCols(EditText input, int fallback) {
        try {
            return Integer.parseInt(input.getText().toString().trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 行宽下限是屏幕列数：再窄的值会被 resolveContentCols 顶回屏幕宽，等于没设。 */
    private static int clampCols(int cols, int min) {
        return Math.max(min, Math.min(TerminalView.NO_WRAP_COLS, cols));
    }

    private void showImeTakeoverDialog() {
        final String[] labels = new String[]{
                getString(R.string.ime_opt_auto),
                getString(R.string.ime_opt_always),
                getString(R.string.ime_opt_never),
        };
        int cur = takeoverMode();
        // 说明文字不放 setMessage：实测（M2010J19SC，MIUI）它与 setSingleChoiceItems
        // 共存时单选列表被压成 0 高（uiautomator 证实 message 与按钮间只剩 ~11px，
        // 缩短 message 也复现），列表整个看不见、无法选档。取舍语义就写在选项文字里；
        // 详细代价与判定条件在 usage.md / limitations.md。
        new AlertDialog.Builder(this)
                .setTitle(R.string.ime_dlg_title)
                .setSingleChoiceItems(labels, cur, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        prefs.edit().putInt("hw_ime", which).apply();
                        terminal.setImeTakeoverMode(which);
                        dialog.dismiss();
                        toast(getString(R.string.ime_toast_prefix, takeoverLabel()));
                    }
                })
                .setNegativeButton(R.string.button_cancel, null)
                .show();
    }

    private boolean detectHardKeyboard() {
        if (inputManager != null) {
            for (int id : inputManager.getInputDeviceIds()) {
                android.view.InputDevice device = inputManager.getInputDevice(id);
                if (device == null || device.isVirtual()) {
                    continue;
                }
                if (device.getKeyboardType()
                        == android.view.InputDevice.KEYBOARD_TYPE_ALPHABETIC) {
                    return true;
                }
            }
        }
        android.content.res.Configuration c = getResources().getConfiguration();
        return c.keyboard == android.content.res.Configuration.KEYBOARD_QWERTY
                && c.hardKeyboardHidden == android.content.res.Configuration.HARDKEYBOARDHIDDEN_NO;
    }

    /** 软键盘可见性（返回键分层、键盘弹出时收起更多键面板）。 */
    private void installImeWatcher() {
        final View root = findViewById(R.id.root);
        if (root == null) {
            return;
        }
        root.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    private final android.graphics.Rect visible = new android.graphics.Rect();

                    @Override
                    public void onGlobalLayout() {
                        root.getWindowVisibleDisplayFrame(visible);
                        int hidden = root.getRootView().getHeight() - visible.bottom
                                - getWindow().getDecorView().getPaddingBottom();
                        boolean shown = hidden > dp(120);
                        if (shown != imeVisible) {
                            imeVisible = shown;
                            // 横屏下键盘吃掉大半屏幕，chrome 显隐和键条高度要跟着变
                            updateChrome();
                            if (shown) {
                                // 终端自己唤起 IME（点终端 / ⌨ / 会话启动）→ 保留辅助键盘，
                                // 两者就是一套组合；对话框输入框把 IME 叫出来 → 辅助键盘让位
                                if (imeFromTerminal) {
                                    imeFromTerminal = false;
                                } else {
                                    softKbd.setVisible(false);
                                }
                            }
                        }
                    }
                });
    }

    /* -------------------- 菜单 -------------------- */

    /**
     * 菜单数据在每次打开时现算：容器数/镜像数、运行时、Root 开关这些标签
     * 都随状态变，缓存反而要到处失效。
     */
    private java.util.List<MenuSheet.Group> buildMenuGroups() {
        java.util.List<MenuSheet.Group> groups = new java.util.ArrayList<>();
        // 「应用变更」只在真有未生效改动时出现：平时不多一行噪音，
        // 改了绑定目录 / 启动配置 / 运行时它就排在最前面。
        java.util.List<String> sessionLabels = new java.util.ArrayList<>();
        java.util.List<Integer> sessionIds = new java.util.ArrayList<>();
        int pending = PendingRestart.count(this);
        if (pending > 0) {
            sessionLabels.add(getString(R.string.menu_apply_pending, pending));
            sessionIds.add(33);
        }
        sessionLabels.add(getString(R.string.menu_session_rows, sessionRowsLabel()));
        sessionIds.add(29);
        sessionLabels.add(getString(R.string.menu_restart_session));
        sessionIds.add(1);
        sessionLabels.add(getString(R.string.menu_quit_app));
        sessionIds.add(17);
        int[] sessionIdArray = new int[sessionIds.size()];
        for (int i = 0; i < sessionIdArray.length; i++) {
            sessionIdArray[i] = sessionIds.get(i);
        }
        groups.add(new MenuSheet.Group(getString(R.string.menu_group_session),
                sessionLabels.toArray(new String[0]), sessionIdArray));
        groups.add(new MenuSheet.Group(getString(R.string.menu_group_screen),
                new String[]{
                        getString(R.string.menu_copy_all),
                        getString(R.string.menu_copy_screen),
                        getString(R.string.menu_paste),
                        getString(R.string.menu_paste_confirm,
                                getString(prefs.getBoolean("paste_confirm", true)
                                        ? R.string.menu_on : R.string.menu_off)),
                        getString(R.string.menu_search_output),
                        getString(R.string.menu_clear_screen)},
                new int[]{2, 18, 3, 31, 32, 4}));
        groups.add(new MenuSheet.Group(getString(R.string.menu_group_keyboard),
                new String[]{
                        getString(R.string.menu_switch_ime),
                        getString(R.string.menu_ime_settings),
                        getString(R.string.ime_toast_prefix, takeoverLabel()),
                        getString(R.string.menu_quick_bar),
                        getString(R.string.menu_reset_keybar),
                        getString(R.string.menu_keybar_rows, maxRowsLabel())},
                new int[]{24, 25, 26, 28, 20, 21}));
        groups.add(new MenuSheet.Group(getString(R.string.menu_group_container),
                new String[]{
                        getString(R.string.menu_containers_count,
                                Containers.items(this).size(),
                                Containers.images(this).size()),
                        getString(R.string.menu_console),
                        getString(R.string.menu_import),
                        getString(R.string.menu_rebuild),
                        getString(R.string.menu_volumes, Volumes.list(this).size()),
                        getString(R.string.menu_runtime, runtimeLabel()),
                },
                new int[]{14, 16, 15, 9, 12, 8}));
        // 字号：原来是「字号 +」「字号 -」两项，现在并成外观组里的一行步进
        // （− / 字号 13sp / ＋，点 ± 原地生效、菜单不收起），见 fontStepRow()。
        groups.add(new MenuSheet.Group(getString(R.string.menu_group_appearance),
                new String[]{
                        getString(fullscreen ? R.string.menu_exit_fullscreen
                                : R.string.menu_fullscreen),
                        getString(R.string.menu_font_range, fontMinSp(), fontMaxSp()),
                        getString(R.string.menu_wrap_cols, wrapColsLabel()),
                        getString(R.string.menu_handle, handleMetricsLabel())},
                new int[]{11, 22, 30, 27}).withExtra(fontStepRow(), 0));
        groups.add(new MenuSheet.Group(getString(R.string.menu_group_settings),
                new String[]{
                        getString(prefs.getBoolean("root", false)
                                ? R.string.menu_root_on : R.string.menu_root_off),
                        getString(prefs.getBoolean("osc52", false)
                                ? R.string.menu_osc52_on : R.string.menu_osc52_off),
                        getString(R.string.menu_storage,
                                getString(hasAllFilesAccess()
                                        ? R.string.menu_granted : R.string.menu_not_granted)),
                },
                new int[]{7, 23, 13}));
        groups.add(new MenuSheet.Group(getString(R.string.menu_group_help),
                new String[]{getString(R.string.menu_usage), getString(R.string.menu_about)},
                new int[]{19, 10}));
        return groups;
    }

    /**
     * 菜单入口。横屏只有约 360dp 高，早年平铺的 19 项会超出屏幕，后半段
     * （存储权限、帮助、关于、退出应用）既看不见也点不到。按职责收成 7 组；
     * 键盘/输入法五项曾分散在「屏幕内容」（切换输入法）与「设置」（外接键盘、
     * 辅助键盘），同类跨两处不好找，收进独立的「键盘与输入法」组；
     * 「终端字号范围」与外观组的字号 ± 同类，挪过去相邻。
     *
     * 面板装配、层级切换与弹出方向在 ui/MenuSheet；本方法只提供菜单数据。
     */
    private void showMenu(View anchor) {
        menuSheet.show(anchor, buildMenuGroups());
    }

    /**
     * 字号步进行：一行三段（− / 当前字号 / ＋）。
     *
     * <p>为什么把「字号 +」「字号 -」两项并成一行：它们是同一个参数的两个方向，
     * 分开列等于让用户先选方向再看结果；而且每点一次菜单就收起，调三号要
     * 「⋮ → 外观 → 字号 +」走三遍。并成一行后点 ± 原地生效、菜单不收，中间的
     * 数字直接报当前字号，调到位按返回或点空白收起即可。
     *
     * <p>± 用字符而不是矢量图标：它们是排版记号（U+2212 与 ASCII {@code +}），
     * 跟着字体走、也不需要 24 网格里的描边对齐；在这里字符还有一个好处——与中间
     * 的字号文字同一基线，看起来是一个控件，而不是两个按钮夹一段说明。
     */
    private View fontStepRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        final TextView minus = stepZone("−");
        minus.setContentDescription(getString(R.string.font_decrease));
        final TextView value = new TextView(this);
        value.setTextSize(13);
        value.setGravity(android.view.Gravity.CENTER);
        value.setTextColor(0xFF9AA0AC);
        final TextView plus = stepZone("+");
        plus.setContentDescription(getString(R.string.font_increase));

        row.addView(minus,
                new LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(value,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        row.addView(plus,
                new LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.MATCH_PARENT));

        minus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                changeFontSize(-1);
                syncFontStepRow(minus, value, plus);
            }
        });
        plus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                changeFontSize(1);
                syncFontStepRow(minus, value, plus);
            }
        });
        syncFontStepRow(minus, value, plus);
        return row;
    }

    /** 步进行的 ± 点击区：字要大（15sp 的行里单独的记号容易点偏），带按下高亮。 */
    private TextView stepZone(String label) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(22);
        tv.setGravity(android.view.Gravity.CENTER);
        tv.setTextColor(0xFFE6E6E6);
        tv.setBackgroundResource(R.drawable.menu_item_bg);
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    /** 步进行的显示：当前字号 + 到边界时把对应一侧变灰锁住（免得点了没反应像卡住）。 */
    private void syncFontStepRow(TextView minus, TextView value, TextView plus) {
        int sp = Math.round(terminal.getTextSizeSp());
        value.setText(getString(R.string.font_size_label, sp));
        boolean atMin = sp <= fontMinSp();
        boolean atMax = sp >= fontMaxSp();
        minus.setEnabled(!atMin);
        minus.setAlpha(atMin ? 0.3f : 1f);
        plus.setEnabled(!atMax);
        plus.setAlpha(atMax ? 0.3f : 1f);
    }

    private String runtimeLabel() {
        return "docker".equals(prefs.getString("runtime", "proot"))
                ? getString(R.string.runtime_docker) : "PRoot";
    }

    private boolean onMenuClick(int id) {
        switch (id) {
            case 1:
                restartLastKind();
                return true;
            case 2:
                copyAll();
                return true;
            case 18:
                copyScreen();
                return true;
            case 3:
                paste();
                return true;
            case 4:
                if (terminal.getSession() != null) {
                    terminal.getSession().getEmulator().clearScreen();
                    terminal.invalidate();
                }
                return true;
            case 24:
                // 普通 app 无法静默切换输入法（setInputMethod 等是系统 API，
                // Android 14+ 明确阻断非系统应用）；唯一合法路径 = 系统选择器，
                // 由用户在弹窗里确认。终端场景实用：搜狗 ↔ 无联想输入法来回切。
                ((android.view.inputmethod.InputMethodManager) getSystemService(
                        Context.INPUT_METHOD_SERVICE)).showInputMethodPicker();
                return true;
            case 25:
                // 跳系统「管理输入法」启用页——只有启用了 ≥2 个 IME，
                // 选择器里才有东西可切。
                startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
                return true;
            case 7:
                toggleRoot();
                return true;
            case 23:
                toggleOsc52();
                return true;
            case 20:
                softKbd.restoreDefaults();
                toast(getString(R.string.keybar_restored));
                return true;
            case 21:
                showKeyboardRowsDialog();
                return true;
            case 28:
                keyBarUi.showQuickBarEditor();
                return true;
            case 33:
                applyPendingChanges();
                return true;
            case 29:
                showSessionRowsDialog();
                return true;
            case 22:
                showFontRangeDialog();
                return true;
            case 30:
                showWrapColsDialog();
                return true;
            case 31:
                togglePasteConfirm();
                return true;
            case 32:
                showSearchDialog();
                return true;
            case 27:
                showHandleMetricsDialog();
                return true;
            case 26:
                showImeTakeoverDialog();
                return true;
            case 8:
                toggleRuntime();
                return true;
            case 9:
                confirmWipe();
                return true;
            case 10:
                showAbout();
                return true;
            case 11:
                applyFullscreen(!fullscreen);
                if (fullscreen) {
                    toast(getString(R.string.fullscreen_entered));
                }
                return true;
            case 12:
                containerDialogs.showVolumesDialog();
                return true;
            case 13:
                requestStorageAccess();
                return true;
            case 14:
                containerDialogs.showContainersDialog();
                return true;
            case 15:
                containerDialogs.pickArchiveForImport();
                return true;
            case 16:
                startActivity(new android.content.Intent(this, ConsoleActivity.class));
                return true;
            case 17:
                confirmQuit();
                return true;
            case 19:
                openUrl(HELP_URL);
                return true;
            default:
                return false;
        }
    }

    /* -------------------- 会话下拉的尺寸 -------------------- */

    /**
     * 会话列表最多显示几行（0 = 不限，仍受可用高度约束）。
     *
     * <p>会话是长列表，窗口高度不该由会话数量决定。上限与辅助键盘的
     * {@code soft_kbd_max_rows} 同一套做法：一条 prefs 整数、菜单里改，
     * 超出部分在会话区内滚动，底部动作行不动。
     */
    private int sessionRowsMax() {
        return prefs.getInt("session_rows_max", 8);
    }

    private String sessionRowsLabel() {
        int n = sessionRowsMax();
        return n <= 0 ? getString(R.string.rows_unlimited_panel)
                : getString(R.string.rows_max_panel, n);
    }

    /**
     * 会话下拉的行数上限。与「辅助键盘最多几行」同构：留空或 0 = 不限，
     * 1–20 = 最多几行。上限只控制会话区，宽度另由内容 + 屏宽比例决定，
     * 两者都在 {@code ui/SessionPicker} 里落地。
     */
    private void showSessionRowsDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        int cur = sessionRowsMax();
        if (cur > 0) {
            input.setText(String.valueOf(cur));
        } else {
            input.setHint(R.string.hint_empty_unlimited);
        }
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.rows_dlg_title)
                .setMessage(R.string.rows_dlg_msg)
                .setView(input)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.button_ok, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int value = parseDialogInt(input.getText().toString(), 0);
                if (value < 0 || value > 20) {
                    toast(getString(R.string.rows_err_session));
                    return;
                }
                prefs.edit().putInt("session_rows_max", value).apply();
                dialog.dismiss();
                // SessionPicker 每次打开都重建面板，下次点 chip 即生效，不用刷新
                toast(value <= 0
                        ? getString(R.string.rows_toast_unlimited)
                        : getString(R.string.rows_toast_max, value));
            }
        });
    }

    /** 菜单里显示可自定义区的行数上限设置。 */
    private String maxRowsLabel() {
        int n = prefs.getInt("soft_kbd_max_rows", 4);
        return n <= 0 ? getString(R.string.kbd_rows_unlimited_panel)
                : getString(R.string.kbd_rows_max_panel, n);
    }

    /**
     * 可自定义区行数上限：键的数量本身不设上限，超出行数的部分在键盘内部
     * 竖向滚动，固定区（编辑键/F 键）和键条不动，终端不会被顶走。
     * 数字输入框而不是单选列表：留空或 0 = 不限，1–10 = 最多几行。
     */
    private void showKeyboardRowsDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        int cur = prefs.getInt("soft_kbd_max_rows", 4);
        if (cur > 0) {
            input.setText(String.valueOf(cur));
        } else {
            input.setHint(R.string.hint_empty_unlimited);
        }
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.kbd_rows_dlg_title)
                .setMessage(R.string.kbd_rows_dlg_msg)
                .setView(input)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.button_ok, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int value = parseDialogInt(input.getText().toString(), 0);
                if (value < 0 || value > 10) {
                    toast(getString(R.string.kbd_rows_err));
                    return;
                }
                prefs.edit().putInt("soft_kbd_max_rows", value).apply();
                if (softKbd != null) {
                    softKbd.refresh();
                }
                dialog.dismiss();
                toast(value <= 0
                        ? getString(R.string.kbd_rows_toast_unlimited)
                        : getString(R.string.kbd_rows_toast_max, value));
            }
        });
    }

    /** 对话框数字输入的统一解析：空白按 fallback，非数字（脏输入）也按 fallback。 */
    private static int parseDialogInt(String text, int fallback) {
        try {
            return text.trim().isEmpty() ? fallback : Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 终端字号范围：一个对话框两个数字输入框，直接改上下限。
     *
     * 背景：竖屏 80 列（vim 默认限行宽）放不放得下由「屏宽 × 字号」决定，
     * 同为 6sp 最小字号，Note 8 有富余、Note 9 溢出折行——窄屏机需要一个
     * 能再往下的下限，宽屏机则可以把下限调高避免误捏到看不清的字号。
     * 改完立即生效：终端把区间外字号夹回；font_size 落盘值不迁移，下次
     * 读取时由 setTextSizeSp 的钳制兜住。
     */
    private void showFontRangeDialog() {
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView minLabel = new TextView(this);
        minLabel.setText(R.string.font_min_label);
        minLabel.setTextSize(12);
        minLabel.setTextColor(0xFF9AA0AE);

        final EditText minInput = new EditText(this);
        minInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        minInput.setSingleLine(true);
        minInput.setText(String.valueOf(fontMinSp()));

        TextView maxLabel = new TextView(this);
        maxLabel.setText(R.string.font_max_label);
        maxLabel.setTextSize(12);
        maxLabel.setTextColor(0xFF9AA0AE);
        maxLabel.setPadding(0, (int) (10 * density), 0, 0);

        final EditText maxInput = new EditText(this);
        maxInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        maxInput.setSingleLine(true);
        maxInput.setText(String.valueOf(fontMaxSp()));

        box.addView(minLabel);
        box.addView(minInput);
        box.addView(maxLabel);
        box.addView(maxInput);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.font_dlg_title)
                .setView(box)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.button_ok, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int min = parseDialogInt(minInput.getText().toString(), -1);
                int max = parseDialogInt(maxInput.getText().toString(), -1);
                if (min < 2 || min > 36) {
                    toast(getString(R.string.font_err_min));
                    return;
                }
                if (max < 4 || max > 72) {
                    toast(getString(R.string.font_err_max));
                    return;
                }
                if (min >= max) {
                    toast(getString(R.string.font_err_order, max, min));
                    return;
                }
                prefs.edit().putInt("font_min", min).putInt("font_max", max).apply();
                terminal.setFontRange(min, max);
                updateStatus(null);
                dialog.dismiss();
                toast(getString(R.string.font_range_toast, min, max));
            }
        });
    }

    /** 外观组里的一行摘要：当前手柄三围。 */
    private String handleMetricsLabel() {
        return getString(R.string.handle_summary,
                prefs.getInt("handle_stem_dp", 9),
                prefs.getInt("handle_radius_dp", 7));
    }

    /**
     * 选区手柄尺寸。杆长把圆头推离文字行（指腹触屏时指甲会遮住手柄，越长越不容易
     * 挡住）；圆头半径决定外观与命中区；命中半径单独可调，手粗/手细都能点中。
     * 改完立即生效并落盘，下次启动沿用。
     */
    private void showHandleMetricsDialog() {
        float density = getResources().getDisplayMetrics().density;
        int pad = (int) (20 * density);
        int gap = (int) (10 * density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView stemLabel = new TextView(this);
        stemLabel.setText(R.string.handle_stem_label);
        stemLabel.setTextSize(12);
        stemLabel.setTextColor(0xFF9AA0AE);
        final EditText stemInput = new EditText(this);
        stemInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        stemInput.setSingleLine(true);
        stemInput.setText(String.valueOf(prefs.getInt("handle_stem_dp", 9)));

        TextView radiusLabel = new TextView(this);
        radiusLabel.setText(R.string.handle_radius_label);
        radiusLabel.setTextSize(12);
        radiusLabel.setTextColor(0xFF9AA0AE);
        radiusLabel.setPadding(0, gap, 0, 0);
        final EditText radiusInput = new EditText(this);
        radiusInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        radiusInput.setSingleLine(true);
        radiusInput.setText(String.valueOf(prefs.getInt("handle_radius_dp", 7)));

        TextView touchLabel = new TextView(this);
        touchLabel.setText(R.string.handle_touch_label);
        touchLabel.setTextSize(12);
        touchLabel.setTextColor(0xFF9AA0AE);
        touchLabel.setPadding(0, gap, 0, 0);
        final EditText touchInput = new EditText(this);
        touchInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        touchInput.setSingleLine(true);
        touchInput.setText(String.valueOf(prefs.getInt("handle_touch_dp", 22)));

        box.addView(stemLabel);
        box.addView(stemInput);
        box.addView(radiusLabel);
        box.addView(radiusInput);
        box.addView(touchLabel);
        box.addView(touchInput);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.handle_dlg_title)
                .setView(box)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.button_ok, null)
                .show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int stem = parseDialogInt(stemInput.getText().toString(), -1);
                int radius = parseDialogInt(radiusInput.getText().toString(), -1);
                int touch = parseDialogInt(touchInput.getText().toString(), -1);
                if (stem < 4 || stem > 40) {
                    toast(getString(R.string.handle_err_stem));
                    return;
                }
                if (radius < 3 || radius > 24) {
                    toast(getString(R.string.handle_err_radius));
                    return;
                }
                if (touch < 16 || touch > 48) {
                    toast(getString(R.string.handle_err_touch));
                    return;
                }
                prefs.edit()
                        .putInt("handle_stem_dp", stem)
                        .putInt("handle_radius_dp", radius)
                        .putInt("handle_touch_dp", touch)
                        .apply();
                terminal.setHandleMetrics(stem, radius, touch);
                dialog.dismiss();
                toast(getString(R.string.handle_toast, stem, radius, touch));
            }
        });
    }

    /** 真正结束会话（返回键只退后台，避免误触把正在跑的编译/tmux 杀掉）。 */
    private void confirmQuit() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.quit_title)
                .setMessage(R.string.quit_msg)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.quit_confirm, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        finish();
                    }
                })
                .show();
    }

    private void copyAll() {
        TermSession session = terminal.getSession();
        if (session == null) {
            toast(getString(R.string.no_session));
            return;
        }
        copyToClipboard(session.getEmulator().getText(), R.string.copy_all_toast);
    }

    /**
     * 复制当前屏。区别于「复制全部输出」：跑过编译/日志之后全量动辄几万行，
     * 用户多半只需要刚才这一屏（贴到聊天里、贴进 issue）。
     */
    private void copyScreen() {
        TermSession session = terminal.getSession();
        if (session == null) {
            toast(getString(R.string.no_session));
            return;
        }
        copyToClipboard(session.getEmulator().getScreenText(), R.string.copy_screen_toast);
    }

    /** 写剪贴板的统一入口。MIUI 上个别 ROM 会对写操作抛安全异常，兜住提示而不是崩。 */
    private void copyToClipboard(String text, int toastRes) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        try {
            cm.setPrimaryClip(ClipData.newPlainText("terminal", text));
            toast(getString(toastRes, text.length()));
        } catch (Exception e) {
            toast(getString(R.string.copy_failed, String.valueOf(e.getMessage())));
        }
    }

    private void paste() {
        // 只调一次 getPrimaryClip 并判空：MIUI「读取剪贴板」弹窗被拒后，
        // hasPrimaryClip 可能仍为 true 而 getPrimaryClip 返回 null，曾因此 NPE 崩溃
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            return;
        }
        CharSequence text = null;
        try {
            ClipData clip = cm.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) {
                ClipData.Item item = clip.getItemAt(0);
                text = item == null ? null : item.coerceToText(this);
            }
        } catch (Exception e) {
            toast(getString(R.string.paste_denied));
            return;
        }
        if (text != null && text.length() > 0) {
            terminal.pasteText(text.toString());
        }
    }

    /** 多行粘贴确认的开关（默认开；关掉的人通常是「我知道我在粘什么」）。 */
    private void togglePasteConfirm() {
        boolean on = !prefs.getBoolean("paste_confirm", true);
        prefs.edit().putBoolean("paste_confirm", on).apply();
        toast(getString(on ? R.string.paste_confirm_on : R.string.paste_confirm_off));
    }

    /**
     * 搜索输出：在 scrollback + 当前屏里找子串，高亮全部命中并跳转。
     *
     * <p>对话框里的「查找 / 上一个 / 下一个」三态是刻意的：第一次点「查找」才真正
     * 扫一遍（几万行不必边打字边扫），之后再点就变成「下一个」，同时露出「上一个」。
     * 关掉对话框清掉高亮——留着高亮却没法继续跳，反而像搜索没退出。
     */
    private void showSearchDialog() {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, pad / 2, pad, 0);

        final EditText input = new EditText(this);
        input.setHint(R.string.search_hint);
        input.setSingleLine(true);
        box.addView(input);

        final CheckBox caseBox = new CheckBox(this);
        caseBox.setText(R.string.search_case);
        caseBox.setTextSize(13);
        box.addView(caseBox);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.search_title)
                .setView(box)
                .setNegativeButton(R.string.search_close, null)
                .setNeutralButton(R.string.search_prev, null)
                .setPositiveButton(R.string.search_find, null)
                .create();

        dialog.setOnShowListener(d -> {
            final Button positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            final Button neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            neutral.setVisibility(View.GONE);
            // 「第一次点 = 查找，之后 = 下一个」是按钮文字的三态。用状态位而不是
            // 比较按钮上的字：文字要跟着语言变，比较字面量等于把翻译当逻辑用。
            final boolean[] searched = {false};

            final Runnable doSearch = () -> {
                String needle = input.getText().toString();
                if (needle.isEmpty()) {
                    toast(getString(R.string.search_need_text));
                    return;
                }
                int n = terminal.search(needle, caseBox.isChecked());
                if (n == 0) {
                    toast(getString(R.string.search_none, needle));
                    return;
                }
                positive.setText(R.string.search_next);
                neutral.setVisibility(View.VISIBLE);
                searched[0] = true;
                toast(n == 1 ? getString(R.string.search_one)
                        : getString(R.string.search_many, n));
            };

            positive.setOnClickListener(v -> {
                if (!searched[0]) {
                    doSearch.run();
                } else {
                    terminal.searchStep(1);
                }
            });
            neutral.setOnClickListener(v -> terminal.searchStep(-1));
            input.setOnEditorActionListener((v, actionId, event) -> {
                if (!searched[0]) {
                    doSearch.run();
                } else {
                    terminal.searchStep(1);
                }
                return true;
            });
            dialog.setOnDismissListener(d2 -> terminal.clearSearch());
            input.requestFocus();
        });
        dialog.show();
    }

    private void changeFontSize(int delta) {
        int size = terminal.getTextSizeSp() + delta;
        if (size < fontMinSp()) {
            size = fontMinSp();
        }
        if (size > fontMaxSp()) {
            size = fontMaxSp();
        }
        terminal.setTextSizeSp(size);
        prefs.edit().putInt("font_size", size).apply();
        updateStatus(null);
    }

    /** 终端字号区间（菜单「设置 → 终端字号范围」可改，落盘 font_min/font_max）。 */
    private int fontMinSp() {
        return prefs.getInt("font_min", 6);
    }

    private int fontMaxSp() {
        return prefs.getInt("font_max", 28);
    }

    /* -------------------- 全屏 -------------------- */

    /**
     * 全屏：隐藏系统栏（状态栏 + 导航栏）并收起顶栏/状态行，把整块屏幕留给终端。
     * 功能键行保留（至少留一个能敲 Ctrl-C 的入口）。
     *
     * 退出方式：返回键/手势（第一次退全屏、第二次退到后台），或点键行里的 ✕。
     * 之前把长按终端当唯一出口，问题在于「藏起来的操作」——首次进全屏的用户
     * 根本不知道要长按，只能靠 toast 提示记住；而 back 是系统级习惯，无需教学。
     */
    private void applyFullscreen(boolean on) {
        fullscreen = on;
        prefs.edit().putBoolean("fullscreen", on).apply();

        updateChrome();
        if (keyBarUi != null) {
            keyBarUi.setFullscreenState(on);
        }

        Window window = getWindow();
        View decor = window.getDecorView();

        if (on) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                window.setAttributes(lp);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false);
            }
            // onCreate 阶段窗口还没 attach，此时 hide() 会被系统丢弃，所以延后到布局完成后再隐藏一次
            decor.post(this::hideSystemBars);
            hideSystemBars();
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 保持 edge-to-edge，只把系统栏显示回来；padding 由 insets 回调更新
                WindowInsetsController c = window.getInsetsController();
                if (c != null) {
                    c.show(WindowInsets.Type.systemBars());
                }
            } else {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
            findViewById(R.id.root).requestApplyInsets();
        }
        updateStatus(null);
        // 全屏下顶栏（含右上角三点）收起，菜单只剩「长按 ⌨」。第一次进全屏提示一次，
        // 之后就别再打扰——全屏的意义就是没有 chrome。
        if (on && !prefs.getBoolean("menu_hint", false)) {
            prefs.edit().putBoolean("menu_hint", true).apply();
            toast(getString(R.string.fullscreen_menu_hint));
        }
    }

    /** 隐藏系统栏。窗口未 attach 时调用无效，所以 applyFullscreen / 焦点变化时都会重试。 */
    private void hideSystemBars() {
        if (!fullscreen) {
            return;
        }
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController c = window.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            window.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 从最近任务切回、或用户上滑把系统栏临时叫出来之后，重新进入沉浸式
        if (hasFocus && fullscreen) {
            hideSystemBars();
        }
        // 冷启动/切换回来时如果焦点还没定，把输入焦点还给终端：
        // 不然物理键盘的 Enter 会激活第一个可聚焦控件（模式 chip），而不是发回车
        if (hasFocus && getCurrentFocus() == null) {
            terminal.requestFocus();
        }
    }

    /**
     * 全屏时窗口会延伸到系统栏/挖孔下面，给根布局补上对应的 padding，
     * 否则第一行字符会落在刘海底下、底部功能键会被手势条压住。
     */
    private void applyInsetsPadding(int top, int bottom) {
        View root = findViewById(R.id.root);
        if (root == null) {
            return;
        }
        if (root.getPaddingTop() != top || root.getPaddingBottom() != bottom) {
            root.setPadding(root.getPaddingLeft(), top, root.getPaddingRight(), bottom);
        }
    }

    /** 全屏时的 insets 处理：状态栏/导航栏被隐藏后 systemBars 归零，只剩挖孔还要避让。 */
    private void installInsetsHandler() {
        final View root = findViewById(R.id.root);
        if (root == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return;
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            // 顶部：状态栏 / 挖孔（全屏时系统栏归零，只剩挖孔）
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            // 底部：导航栏 / 手势条 / 输入法，取最大的那个。decorFits=false 时
            // 窗口不随键盘缩放，只有把 IME 高度算进来，终端底部才不会被盖住
            android.graphics.Insets gest = insets.getInsets(WindowInsets.Type.systemGestures());
            int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
            // MIUI 手势导航不报导航条 insets（bars.bottom=0），但手势条实际
            // 压着底部 ~16dp：键盘回车键正好落进去点不到。自己补一块。
            int navPad = isGestureNavigation() ? dp(16) : 0;
            if (fullscreen && bars.top == 0 && bars.bottom == 0) {
                navPad = 0;   // 全屏沉浸：系统栏真隐藏了，空间全给终端
            }
            int bottom = Math.max(Math.max(bars.bottom, gest.bottom),
                    Math.max(ime, navPad));
            applyInsetsPadding(bars.top, bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    /* -------------------- 容器对话框宿主能力（ContainerDialogs.Host） -------------------- */

    @Override
    public Context context() {
        return this;
    }

    @Override
    public Context appContext() {
        return getApplicationContext();
    }

    @Override
    public java.util.concurrent.ExecutorService background() {
        return background;
    }

    @Override
    public java.util.concurrent.ExecutorService ioLong() {
        return ioLong;
    }

    @Override
    public void runOnUi(Runnable r) {
        runOnUiThread(r);
    }

    @Override
    public void showProgress(String message) {
        // 非模态：拉取/导入/创建都不再冻住界面，进度只占顶栏下一行
        progressText.setText(message);
        progressStrip.setVisibility(View.VISIBLE);
    }

    @Override
    public void updateProgress(String message) {
        progressText.setText(message);
    }

    @Override
    public void hideProgress() {
        progressStrip.setVisibility(View.GONE);
    }

    /**
     * 渲染进程级镜像任务条。
     *
     * <p>任务可能在主窗口不可见时开始/结束；观察者在 onStart 加入时会立即收到
     * 当前状态，所以这里按「拿到的状态」完整重画，不依赖增量事件顺序。
     */
    private void renderImageTask(ImageTasks.State state) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (state == null) {
            imageTaskStrip.setVisibility(View.GONE);
            imageTaskCancel.setVisibility(View.GONE);
            imageTaskRetry.setVisibility(View.GONE);
            imageTaskClose.setVisibility(View.GONE);
            return;
        }
        imageTaskStrip.setVisibility(View.VISIBLE);
        imageTaskSpinner.setVisibility(state.running() ? View.VISIBLE : View.GONE);
        String line = state.running()
                ? state.title + " · " + state.message
                : state.message;
        imageTaskText.setText(line);
        imageTaskCancel.setVisibility(state.phase == ImageTasks.Phase.RUNNING
                ? View.VISIBLE : View.GONE);
        imageTaskRetry.setVisibility(state.canRetry() ? View.VISIBLE : View.GONE);
        imageTaskClose.setVisibility(state.running() ? View.GONE : View.VISIBLE);

        if (!state.running() && state.id != lastImageTaskNotified) {
            lastImageTaskNotified = state.id;
            toast(state.message);
            if (state.phase == ImageTasks.Phase.DONE) {
                containerDialogs.reloadContainerSheet();
                // 成功提示留 3 秒自动收起；失败/取消留着让用户重试或关闭
                final long id = state.id;
                imageTaskStrip.postDelayed(() -> {
                    ImageTasks.State current = ImageTasks.get(getApplicationContext()).state();
                    if (current != null && current.id == id
                            && current.phase == ImageTasks.Phase.DONE) {
                        ImageTasks.get(getApplicationContext()).dismiss();
                    }
                }, 3000);
            }
        }
    }

    @Override
    public boolean allFilesAccess() {
        return hasAllFilesAccess();
    }

    @Override
    public void startForResult(Intent intent, int requestCode) {
        startActivityForResult(intent, requestCode);
    }

    @Override
    public boolean inContainerMode() {
        return MODE_CONTAINER.equals(mode);
    }

    @Override
    public void applyContainerMode() {
        mode = MODE_CONTAINER;
        prefs.edit().putString("mode", MODE_CONTAINER).apply();
    }

    @Override
    public void refreshModeChip() {
        updateModeButtons();
    }

    @Override
    public void resetFallback() {
        fallbackTried = false;
    }

    @Override
    public void stopContainerTabs(String name) {
        dropTabs(MODE_CONTAINER, name);
    }

    /**
     * 登记一条待应用改动。
     *
     * <p>存的是**资源名**而不是已经渲染好的文字：这条记录可能跨语言切换存活
     * （改完设置没重启就换了语言），存文字会让对话框里一半旧语言一半新语言。
     * 渲染统一走 {@link #pendingLabel}。
     */
    @Override
    public void markPending(String scope, int labelRes) {
        PendingRestart.mark(this, scope, getResources().getResourceEntryName(labelRes));
        updateStatus(null);
    }

    /**
     * 会话集合变了（新起 / 退出 / 摘 tab）就重算登记：只留「还有活会话在用旧配置」的。
     *
     * <p>把「哪些登记还成立」从「谁启动了」里拆出来，是因为同一条规则要覆盖三种范围：
     * 本地条目只看本地会话，容器专属条目只看这个容器的会话，全局条目看**所有**容器
     * 会话——只要还有一个比登记更早的，就说明旧配置还在跑。早先的实现是「新会话一起来
     * 就销掉同范围条目」，全局条目因此永远销不掉（一个容器都没有时挂的绑定，建完容器
     * 明明已生效，状态行仍挂着「待应用」），同容器开第二个 tab 时也会把还在用旧配置的
     * 第一个 tab 的提醒提前销掉。
     *
     * <p>没有相关活会话时条目保留（落盘提醒，跨应用重启有效），与真机验收过的行为一致。
     *
     * @return 登记是否真的变了；调用方据此决定要不要刷状态行
     */
    private boolean resettlePending() {
        java.util.List<PendingRestart.Live> live = new java.util.ArrayList<>();
        for (Tab t : tabs.values()) {
            if (!t.session.isRunning()) {
                continue;
            }
            boolean local = MODE_LOCAL.equals(t.mode);
            live.add(new PendingRestart.Live(local ? "" : t.container, t.startedAt));
        }
        java.util.List<PendingRestart.Entry> before = PendingRestart.list(this);
        java.util.List<PendingRestart.Entry> after = PendingRestart.settle(before, live);
        if (after.size() == before.size()) {
            return false;
        }
        PendingRestart.set(this, after);
        return true;
    }

    @Override
    public void openConsole() {
        startActivity(new Intent(this, ConsoleActivity.class));
    }

    /* -------------------- 从 tar 导入镜像 -------------------- */

    /** 文件选择器回来：导入镜像的请求交给 ui/ContainerDialogs 续接。 */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        containerDialogs.handleResult(requestCode, resultCode, data);
    }

    /* -------------------- 存储权限 -------------------- */

    /** Android 11+ 用「所有文件访问」；10 及以下用运行时读写权限。 */
    private boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return android.os.Environment.isExternalStorageManager();
        }
        return checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorageAccess() {
        if (hasAllFilesAccess()) {
            toast(getString(R.string.storage_granted));
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1001);
        }
        toast(getString(R.string.storage_note));
    }

    /* -------------------- 全屏结束 -------------------- */

    private void toggleRoot() {
        boolean next = !prefs.getBoolean("root", false);
        prefs.edit().putBoolean("root", next).apply();
        markPending(PendingRestart.SCOPE_LOCAL, R.string.pending_root);
        if (next && !Shells.isRootAvailable()) {
            toast(getString(R.string.root_no_su));
        } else {
            toast(getString(next ? R.string.root_on_pending : R.string.root_off_pending));
        }
        // 没有活动会话时 chip 回退显示配置值，切换后立刻反映出来
        updateModeButtons();
    }

    /**
     * OSC 52 总开关：程序（vim `"+y`、tmux copy-mode 等）请求写系统剪贴板。
     * 默认关——终端里跑的任何程序都能摸到剪贴板是真实的安全面，
     * 和 Termux 的 allow-clipboard 外部访问同一条界线。
     */
    private void toggleOsc52() {
        boolean next = !prefs.getBoolean("osc52", false);
        prefs.edit().putBoolean("osc52", next).apply();
        toast(getString(next ? R.string.osc52_on : R.string.osc52_off));
    }

    private void toggleRuntime() {
        boolean docker = "docker".equals(prefs.getString("runtime", "proot"));
        prefs.edit().putString("runtime", docker ? "proot" : "docker").apply();
        // 运行时是启动参数里最底层的一项，只能重建会话；但重建该由用户决定
        markPending(PendingRestart.SCOPE_ALL, R.string.pending_runtime);
        toast(getString(R.string.runtime_toast, runtimeLabel()));
        updateModeButtons();
    }

    /**
     * 把「已保存、待生效」的改动一次应用掉。
     *
     * <p>为什么不各自在保存时重启：绑定目录多条要改时，每条都重启一次等于反复
     * 掐断正在跑的会话；而「运行时」这种改动又没有明确的「什么时候算改完」。
     * 统一成先登记、再在这里集中确认，用户自己选时机，一次重启吃下全部改动。
     */
    /**
     * 一条待应用改动的整行文字。
     *
     * <p>前缀（本地 / 所有容器 / 容器名）在这里一次拼好，模板在资源里：不要让
     * {@code PendingRestart.Entry} 自己拼「本地 Shell · 」——那是纯数据类，
     * 一旦它开始拼语言片段，同一条记录就会出现两种取串路径。
     */
    private String pendingLabel(PendingRestart.Entry e) {
        String label = pendingLabelText(e.label);
        if (PendingRestart.SCOPE_LOCAL.equals(e.scope)) {
            return getString(R.string.pending_label_local, label);
        }
        if (PendingRestart.SCOPE_ALL.equals(e.scope)) {
            return getString(R.string.pending_label_all, label);
        }
        String target = e.target();
        if (!target.isEmpty()) {
            return target + " · " + label;
        }
        return label;
    }

    /**
     * 待应用标签从资源名还原成当前语言的文字。旧版本存过原文（升级前的记录），
     * 名字查不到就原样显示——宁可显示旧语言的半句，也不能让条目空掉。
     */
    private String pendingLabelText(String key) {
        int id = getResources().getIdentifier(key, "string", getPackageName());
        return id == 0 ? key : getString(id);
    }

    private void applyPendingChanges() {
        final java.util.List<PendingRestart.Entry> entries = PendingRestart.list(this);
        if (entries.isEmpty()) {
            toast(getString(R.string.pending_none));
            updateStatus(null);
            return;
        }
        StringBuilder sb = new StringBuilder(getString(R.string.pending_head));
        for (PendingRestart.Entry e : entries) {
            sb.append("· ").append(pendingLabel(e)).append('\n');
        }
        sb.append(getString(R.string.pending_tail));
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.pending_title, entries.size()))
                .setMessage(sb.toString())
                .setNegativeButton(R.string.pending_later, null)
                .setNeutralButton(R.string.pending_rebooted, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        PendingRestart.clear(MainActivity.this);
                        updateStatus(null);
                        toast(getString(R.string.pending_cleared));
                    }
                })
                .setPositiveButton(R.string.pending_apply, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        // 只应用「当前模式能应用」的那些：别的容器的会话不在眼前，
                        // 重启它等于暗杀用户可能在用的 tab。那些留作待应用，切过去再应用。
                        boolean inContainer = MODE_CONTAINER.equals(mode);
                        String active = inContainer ? Containers.activeName(MainActivity.this) : null;
                        int applicable = 0;
                        for (PendingRestart.Entry e : entries) {
                            if (PendingRestart.appliesNow(e, inContainer, active)) {
                                applicable++;
                            }
                        }
                        if (applicable > 0) {
                            if (inContainer) {
                                switchMode(MODE_CONTAINER, active, true);
                            } else {
                                restartLastKind();
                            }
                        }
                        // 「应用」删哪些条目不再由这里拍板：重启只是让当前会话变成新会话，
                        // 到底还有没有旧配置在跑，要和重启后的活会话集合一起算（全局条目
                        // 在别的容器还跑着旧配置时必须留着，删了就等于谎报已生效）。
                        resettlePending();
                        updateStatus(null);
                        if (applicable == 0) {
                            toast(getString(R.string.pending_other_scope));
                        }
                    }
                })
                .show();
    }

    private void confirmWipe() {
        final String name = Containers.activeName(this);
        if (Containers.find(this, name) == null) {
            // 没有容器可重建：同样先走「在册镜像 → 新建」，别直接跳去拉取
            containerDialogs.newContainer();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.rebuild_title, name))
                .setMessage(R.string.rebuild_msg)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.rebuild_confirm, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        // 只重建这一个容器的 tab；别的容器会话继续跑
                        dropTabs(MODE_CONTAINER, name);
                        showOverlay(getString(R.string.rebuild_progress, name));
                        background.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Containers.recreate(getApplicationContext(), name);
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            hideOverlay();
                                            startContainer(name);
                                        }
                                    });
                                } catch (final Exception e) {
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            hideOverlay();
                                            showError(getString(R.string.rebuild_failed), describe(e));
                                        }
                                    });
                                }
                            }
                        });
                    }
                })
                .show();
    }

    /**
     * 用浏览器打开文档。没有可用浏览器时（精简 ROM、无痕设备）退化为复制链接，
     * 至少让用户能把地址带走，而不是点了一点反应都没有。
     */
    private void openUrl(String url) {
        try {
            android.content.Intent intent = new android.content.Intent(
                    android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url));
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException e) {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("url", url));
            }
            toast(getString(R.string.browser_missing, url));
        } catch (Exception e) {
            toast(getString(R.string.open_failed, describe(e)));
        }
    }

    private void showAbout() {
        String message = getString(R.string.about_body, versionLabel());
        new AlertDialog.Builder(this)
                .setTitle(R.string.about_title)
                .setMessage(message)
                .setNeutralButton(R.string.about_usage, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        openUrl(HELP_URL);
                    }
                })
                .setPositiveButton(R.string.about_ok, null)
                .show();
    }

    /** 版本名取自身装包信息，避免关于对话框里的版本号与构建脱节。 */
    private String versionLabel() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /* -------------------- 生命周期 -------------------- */

    /**
     * 预测性返回（API 33+）：targetSdk 36 在 Android 16+ 不再回调 onBackPressed、
     * 也不再分派 KEYCODE_BACK，拦截返回必须改用平台回调。manifest 里
     * enableOnBackInvokedCallback="true" 让 API 33+ 统一走这条路径；API 26-32
     * 没有 dispatcher，仍由 onBackPressed() 兜底。两条入口共用 handleBack()，
     * 不会重复处理（opt-in 后系统不再调用 onBackPressed）。
     */
    private void installBackHandler() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
    }

    @Override
    public void onBackPressed() {
        // API 33+ 已 opt-in 预测性返回，系统不会调这里；只为 API 26-32 服务。
        handleBack();
    }

    private void handleBack() {
        // 自绘菜单是非焦点窗口，返回键落到这里：二级退回顶层，顶层才收起
        if (menuSheet.handleBack()) {
            return;
        }
        if (overlay.getVisibility() == View.VISIBLE) {
            return;
        }
        if (kbdShowing()) {
            softKbd.setVisible(false);
            return;
        }
        if (imeVisible) {
            terminal.hideKeyboard();
            return;
        }
        // 全屏是「一层」界面状态：返回键先把它退掉，这也是 Android 的标准语义
        // （back 逐层退，最后才离开应用）。会话不受影响。
        if (fullscreen) {
            applyFullscreen(false);
            toast(getString(R.string.fullscreen_exited));
            return;
        }
        // 返回键在终端里不该等于「杀掉正在跑的进程」：退到后台，回来还在原处。
        // 真正结束会话走菜单里的「退出应用」。
        moveTaskToBack(true);
        toast(getString(R.string.moved_to_background));
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 旋转 / 键盘支架开合都会走这里
        // 菜单锚在 ⋮ 按钮上，转屏后位置会挪，直接收起最干净
        menuSheet.dismiss();
        refreshInputMode();
        updateChrome();
        updateStatus(null);
    }

    @Override
    protected void onStart() {
        super.onStart();
        setSessionsVisible(true);
        ImageTasks.get(getApplicationContext()).addObserver(imageTaskObserver);
    }

    @Override
    protected void onStop() {
        saveViewportAnchor();
        setSessionsVisible(false);
        ImageTasks.get(getApplicationContext()).removeObserver(imageTaskObserver);
        super.onStop();
    }

    /**
     * 可见性变化：所有会话一起切读线程节流。
     * 后台没有绘制来天然限速，不节流的话持续输出会一直吃满一到两个核。
     */
    private void setSessionsVisible(boolean visible) {
        activityVisible = visible;
        for (Tab t : tabs.values()) {
            t.session.setThrottled(!visible);
        }
        if (visible) {
            // 后台期间屏幕模型照常更新，回来补一帧把这段时间的输出画出来
            terminal.postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 在控制台里删了容器、或从别的页面改了配置：回到前台先把登记对齐一次，
        // 状态行的「待应用 N」才是此刻的事实
        resettlePending();
        // 后台期间插拔的键盘收不到回调，回到前台补一次（顺带刷状态行）
        refreshInputMode();
    }

    /**
     * 内存吃紧时收缩历史。每个会话的 scrollback 是最大的一块 Java 堆占用
     * （3000 行 × 4 个数组 ≈ 2MB/会话），比任何视图都值得先放掉；
     * 逐出计入全局行号，选区坐标不会错位。
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            return;
        }
        int keep = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ? 300 : 600;
        for (Tab t : tabs.values()) {
            t.session.getEmulator().trimScrollback(keep);
        }
        if (activityVisible) {
            terminal.postInvalidateOnAnimation();
        }
    }

    @Override
    protected void onDestroy() {
        saveViewportAnchor();
        if (inputManager != null && inputDeviceListener != null) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener);
            inputDeviceListener = null;
        }
        if (isFinishing()) {
            background.shutdownNow(); // 排队/在跑的后台任务全部中断
            ioLong.shutdownNow();
            for (Tab t : tabs.values()) {
                t.session.stop();
            }
            tabs.clear();
            activeTabId = null;
            Containers.clearRunning();
            SessionService.sync(getApplicationContext(), 0);
        } else {
            // 系统销毁 Activity 但进程还在（字体/语言变更、不保留活动、内存回收）：
            // 会话继续跑，静态 tab 表留给下一个实例接管；监听者必须摘掉，
            // 否则已销毁的界面会被会话一直引用着（泄漏整个 View 树）。
            for (Tab t : tabs.values()) {
                t.session.setListener(null);
            }
        }
        super.onDestroy();
    }

    /** 手势导航（navigation_mode=2）。三键导航的系统会正常报导航条 insets。 */
    private boolean isGestureNavigation() {
        try {
            return android.provider.Settings.Secure.getInt(getContentResolver(),
                    "navigation_mode", 0) == 2;
        } catch (Throwable t) {
            return false;
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }
}
