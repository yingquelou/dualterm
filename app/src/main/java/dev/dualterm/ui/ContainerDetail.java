package dev.dualterm.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;

import dev.dualterm.R;
import dev.dualterm.container.ContainerBootstrap;
import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageConfig;
import dev.dualterm.container.ImageImporter;
import dev.dualterm.container.StartConfig;
import dev.dualterm.container.Tz;
import dev.dualterm.container.Volumes;

/**
 * 容器 / 镜像的「属性页」：列表里只留必要信息，全量属性放这里。
 *
 * <p>列表保持两行、一眼扫完；占用体积、存储路径、创建时间、被哪些容器引用这些
 * 「偶尔要看、但每次列出来就是噪音」的内容，点进来再给。顺带把「删除镜像前才发现
 * 被占用」变成打开属性页就能看见的事实。
 *
 * <h2>只读与可写分区</h2>
 * 属性页上的内容不是一类：名称与创建时间是事实，改不了；启动方式、绑定目录、
 * 来源镜像这些是这个容器自己的设定，能改。混在一起列会让人逐个去点、逐个失败。
 * 所以分成「只读」与「可写」两段，可写的行带「修改 ›」，点一行就进对应的编辑器。
 *
 * <p>「来源镜像」放进可写段是有意的：换镜像换的是<b>一整块 rootfs</b>（只保留 `home/`
 * 与挂载），不是升级。把它继续摆在只读段里假装不可改，不如让用户点进去，由确认框
 * 把「装的包和改过的配置都会消失」写清。
 *
 * <p>改动一律走 {@code PendingRestart} 登记，不在这里擅自重启会话——属性页是
 * 「看和改」的地方，重启的时机由用户在菜单里决定。
 */
public final class ContainerDetail {

    public interface Actions {
        void switchTo(Containers.Item item);

        void stop(Containers.Item item);

        void remove(Containers.Item item);

        /**
         * 打开这个容器的专属绑定目录编辑器。
         *
         * @param onClosed 每次增删后回调（对话框可能还开着）：属性页那一行要立刻跟着变
         */
        void volumes(Containers.Item item, Runnable onClosed);

        /** 登记一项「已保存、待重启才生效」的改动（同时刷新状态行）。 */
        void markPending(String scope, String label);

        /**
         * 换来源镜像：选镜像、二次确认、替换 rootfs 全由宿主负责。
         *
         * @param onDone 换成功后在 UI 线程回调（属性页要整页重建——登录 shell、镜像
         *               声明的启动命令都从 rootfs 推出来的，换完就不是原来那份了）
         */
        void reimage(Containers.Item item, Runnable onDone);

        void newFrom(Containers.Image image);

        void removeImage(Containers.Image image);
    }

    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);

    /**
     * Containers 里的 createdAt 存的是「秒」（System.currentTimeMillis() / 1000），
     * 直接当毫秒用会显示成 1970 年。
     */
    private static Date time(long epochSeconds) {
        return new Date(epochSeconds * 1000L);
    }

    private final Activity activity;
    private final Context themed;
    private final Dialog dialog;
    private final TextView title;
    private final LinearLayout body;
    private final LinearLayout buttons;
    /** 「启动方式」那一行的值控件：保存配置后就地回写。 */
    private TextView startRow;
    /** 「绑定目录」那一行的值控件：对话框增删后就地回写。 */
    private TextView volumesRow;
    /** 换镜像成功后要整页重建：记住构造参数，不必再向宿主多要一个入口。 */
    private Executor bg;
    private Actions actions;

    private ContainerDetail(Activity activity) {
        this.activity = activity;
        this.themed = new ContextThemeWrapper(activity, R.style.Theme_DualTerm_Sheet);

        LinearLayout root = new LinearLayout(themed);
        root.setOrientation(LinearLayout.VERTICAL);

        title = new TextView(themed);
        title.setTextSize(17);
        title.setTextColor(activity.getColor(R.color.text_primary));
        title.setPadding(dp(20), dp(16), dp(20), dp(4));
        root.addView(title);

        body = new LinearLayout(themed);
        body.setOrientation(LinearLayout.VERTICAL);
        // 属性区封顶到半屏多一点，长内容自己滚。
        ScrollView scroll = new ScrollView(themed) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int cap = (int) (activity.getResources().getDisplayMetrics().heightPixels * 0.55f);
                super.onMeasure(widthSpec,
                        MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
            }
        };
        scroll.addView(body);
        root.addView(scroll);

        buttons = new LinearLayout(themed);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(android.view.Gravity.END);
        buttons.setPadding(dp(8), dp(4), dp(8), dp(8));
        root.addView(buttons);

        dialog = BottomPanel.show(activity, root);
    }

    public static void showContainer(Activity activity, Containers.Item item, Executor bg,
                                     Actions actions) {
        ContainerDetail page = new ContainerDetail(activity);
        page.buildContainer(item, bg, actions);
    }

    public static void showImage(Activity activity, Containers.Image image, Actions actions) {
        ContainerDetail page = new ContainerDetail(activity);
        page.buildImage(image, actions);
    }

    private void buildContainer(final Containers.Item item, Executor bg, final Actions actions) {
        this.bg = bg;
        this.actions = actions;
        final File rootfs = new File(new File(Containers.containersDir(activity), item.name),
                "rootfs");
        title.setText(item.name);

        section("只读");
        add("类型", "容器（从镜像物化，自带可写 rootfs）");
        add("状态", item.isRunning() ? "运行中" : "已停止");
        add("创建时间", TIME.format(time(item.createdAt)));
        final TextView sizeValue = add("rootfs 占用", "计算中…");
        add("存储路径", rootfs.getAbsolutePath());
        // 登录 shell 是从镜像的 /etc/passwd 推出来的，不是用户选的——放只读区，
        // 免得有人以为改这里能换 shell（能换的是启动方式里的自定义命令）。
        add("登录 shell", loginShell(rootfs) + "  （来自 /etc/passwd，随镜像而定）");
        add("时区", Tz.forContainer(rootfs, java.util.TimeZone.getDefault(),
                System.currentTimeMillis()) + "  （按手机时区，可被启动配置的 TZ 覆盖）");
        add("固定挂载", fixedMounts(item));
        ImageConfig img = Containers.imageConfig(activity, item.image);
        add("镜像声明的启动命令", img.hasCommand()
                ? String.join(" ", img.command()) : "镜像未声明（ENTRYPOINT / CMD 都为空）");
        add("镜像声明的工作目录", img.workdir.isEmpty() ? "未声明" : img.workdir);
        if (img.env.length > 0) {
            // 逐行列出来：这些值会真的进容器的环境，排查「容器里怎么是这个值」时要用
            add("镜像声明的环境变量", String.join("\n", img.env));
        }
        addImageDeclared(img);
        add("注意", "删除容器会连同 rootfs 一起删掉，容器里装的软件与写的文件都不保留；"
                + "镜像和宿主绑定目录不受影响。");

        // 递归数几万个文件，不能在 UI 线程做（与镜像大小缓存同一套理由）。
        bg.execute(() -> {
            final long bytes = Containers.dirSize(rootfs);
            activity.runOnUiThread(() -> sizeValue.setText(Containers.humanSize(bytes)));
        });

        /* ---------- 可写 ---------- */
        section("可写");

        addEditable("来源镜像", item.image, () ->
                actions.reimage(item, new Runnable() {
                    @Override
                    public void run() {
                        // rootfs 换了，登录 shell、镜像声明的启动命令都跟着变，
                        // 就地刷新这一行等于留下一半旧事实
                        Containers.Item fresh = Containers.find(activity, item.name);
                        dismiss();
                        if (fresh != null) {
                            showContainer(activity, fresh, ContainerDetail.this.bg,
                                    ContainerDetail.this.actions);
                        }
                    }
                }));

        final StartConfig cfg = Containers.startConfig(activity, item.name);
        // 值要能被「保存后回写」：用字段而不是局部变量，否则初始化式里的匿名类
        // 会引用到还没赋值的变量（Java 不允许）
        startRow = addEditable("启动方式", cfg.describe(), () ->
                StartConfigDialog.show(activity, item, new Runnable() {
                    @Override
                    public void run() {
                        // 保存后就地刷新这一行：用户刚设的值马上可见（重启仍由菜单决定）
                        startRow.setText(Containers.startConfig(activity, item.name).describe());
                        actions.markPending(dev.dualterm.util.PendingRestart.scopeOf(item.name),
                                "启动配置");
                        // 绑定目录那一行的尾巴也写着「有改动待应用」，它同样是刚变的
                        // 状态；不一起刷就会出现「上行说待应用、下行不说」的自相矛盾
                        if (volumesRow != null) {
                            volumesRow.setText(volumesText(item));
                        }
                    }
                }));

        volumesRow = addEditable("绑定目录", volumesText(item), () ->
                actions.volumes(item, new Runnable() {
                    @Override
                    public void run() {
                        volumesRow.setText(volumesText(item));
                    }
                }));

        /* ---------- 动作 ---------- */
        if (item.isRunning()) {
            button("切换", false, v -> {
                dismiss();
                actions.switchTo(item);
            });
            button("停止", false, v -> {
                dismiss();
                actions.stop(item);
            });
        } else {
            button("启动并切换", false, v -> {
                dismiss();
                actions.switchTo(item);
            });
        }
        button("删除", true, v -> {
            dismiss();
            actions.remove(item);
        });
    }

    private void buildImage(final Containers.Image image, final Actions actions) {
        title.setText(image.name);

        section("只读");
        add("类型", "镜像（只读模板，容器各自持有一份副本）");

        long size = Containers.cachedImageSize(activity, image.name);
        add("大小", size < 0 ? "未缓存（下次打开镜像列表会补齐）" : Containers.humanSize(size));
        if (image.createdAt > 0) {
            add("导入时间", TIME.format(time(image.createdAt)));
        }

        List<String> users = Containers.containersUsing(activity, image.name);
        add("被容器使用", users.isEmpty()
                ? "没有容器基于它，可以直接删除"
                : users.size() + " 个：" + String.join("、", users));
        add("存储路径", image.rootfs.getParentFile().getAbsolutePath());
        add("架构", archOf(image.rootfs));

        // 镜像的 ENTRYPOINT / CMD 是「这个镜像是干什么的」最直接的线索：
        // nginx 的 CMD 写着 nginx -g 'daemon off;'，不看这一行只会觉得它「进来是个 shell」。
        ImageConfig cfg = Containers.imageConfig(activity, image.name);
        add("ENTRYPOINT", cfg.entrypoint.length == 0
                ? "未声明" : String.join(" ", cfg.entrypoint));
        add("CMD", cfg.cmd.length == 0 ? "未声明" : String.join(" ", cfg.cmd));
        add("工作目录", cfg.workdir.isEmpty() ? "未声明" : cfg.workdir);
        add("环境变量", cfg.env.length == 0 ? "未声明" : String.join("\n", cfg.env));
        addImageDeclared(cfg);
        add("登录 shell", loginShell(image.rootfs));
        add("来自", "拉取或导入时的名字就是身份；重新拉取同名镜像会覆盖它的 rootfs。");

        section("可写");
        add("镜像内容", "只读模板，容器内的改动不会回流到这里。"
                + "要换内容请重新 pull 或导入 tar（同名覆盖），或基于它新建容器再改。");

        button("基于它新建容器", false, v -> {
            dismiss();
            actions.newFrom(image);
        });
        Button remove = button("删除镜像", true, v -> {
            dismiss();
            actions.removeImage(image);
        });
        if (!users.isEmpty()) {
            // 被占用时直接禁掉，比让用户点删除、读一遍确认、再吃一个报错友好得多
            remove.setEnabled(false);
            remove.setText("删除镜像（使用中）");
        }
    }

    /**
     * 镜像里「有事实、但本应用不执行」的那三项：LABEL / ExposedPorts / User。
     *
     * <p>为什么不干脆不显示：LABEL 里的 {@code org.opencontainers.image.*} 是识别
     * 来源、版本、许可证的唯一线索；ExposedPorts 在「为什么 80 连不上」时第一个被
     * 想到；User 决定了镜像原生在什么身份下跑。全都不显示，用户只能去宿主上翻
     * config.json。
     *
     * <p>为什么每条都写「本应用不使用」：proot 恒以 uid 0 启动、没有独立网络栈、
     * 也没有容器级端口映射。只写值不写这句，用户会拿它当生效配置来排障——
     * 那时候错的不是他的判断，是我们的文案。
     */
    private void addImageDeclared(ImageConfig cfg) {
        if (cfg.labels.length > 0) {
            add("标签（LABEL）", labelsText(cfg.labels));
        }
        if (cfg.exposed.length > 0) {
            add("声明端口", String.join("、", cfg.exposed)
                    + "  （镜像声明，本应用不做端口映射：容器与宿主共用网络）");
        }
        if (!cfg.user.isEmpty()) {
            add("声明运行用户", cfg.user
                    + "  （镜像声明，本应用恒以 uid 0 启动）");
        }
    }

    /** 标签最多铺 10 行，其余折成「还有 N 条」——属性页是给人扫的，不是 dump。 */
    private String labelsText(String[] labels) {
        if (labels.length <= 10) {
            return String.join("\n", labels);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(labels[i]);
        }
        return sb.append("\n… 还有 ").append(labels.length - 10).append(" 条").toString();
    }

    /**
     * 绑定目录这一行的文字：两级条数 + 有没有未应用的改动。
     *
     * <p>条数必须现读：这一行曾经在对话框增删后一直停在旧值，看着像没保存成功。
     */
    private String volumesText(Containers.Item item) {
        int own = Volumes.list(activity, item.name).size();
        int global = Volumes.list(activity).size();
        String text = "本容器 " + (own == 0 ? "无专属绑定" : own + " 条")
                + " · 全局 " + (global == 0 ? "无" : global + " 条（对所有容器生效）");
        for (dev.dualterm.util.PendingRestart.Entry e
                : dev.dualterm.util.PendingRestart.list(activity)) {
            if (e.touches(item.name)) {
                return text + " · 有改动待应用";
            }
        }
        return text;
    }

    /** 容器里那几条不由用户配置决定的挂载：写清楚它指向宿主哪里，避免「文件去哪了」。 */
    private String fixedMounts(Containers.Item item) {
        StringBuilder sb = new StringBuilder();
        sb.append("/root  ←  ").append(item.home(activity).getAbsolutePath());
        sb.append("\n/tmp  ←  ").append(ContainerBootstrap.tmpDir(activity).getAbsolutePath())
                .append("（所有容器共用）");
        sb.append("\n/dev /proc /sys  ←  宿主同名目录");
        sb.append("\n/sdcard  ←  /sdcard")
                .append(new File("/sdcard").exists() ? "" : "（本机没有 /sdcard，未挂载）");
        return sb.toString();
    }

    /** 登录 shell：从镜像的 /etc/passwd 推（Debian 是 bash，Alpine 是 sh）。 */
    private static String loginShell(File rootfs) {
        File passwd = new File(rootfs, "etc/passwd");
        if (!passwd.isFile()) {
            return "/bin/sh（rootfs 里没有 /etc/passwd，回退）";
        }
        try {
            String content = new String(java.nio.file.Files.readAllBytes(passwd.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            String shell = Containers.loginShellFromPasswd(content, "root");
            String rel = shell.startsWith("/") ? shell.substring(1) : shell;
            if (!Containers.existsInRootfs(rootfs, rel)) {
                return shell + "（rootfs 里不存在，实际回退 /bin/sh）";
            }
            return shell;
        } catch (Exception e) {
            return "/bin/sh（/etc/passwd 读取失败）";
        }
    }

    /** 架构 + 与本机是否一致；不一致时启动会 SIGBUS，这里提前说出来。 */
    private static String archOf(File rootfs) {
        String actual = ImageImporter.detectArch(rootfs);
        if (actual == null) {
            return "读不出来（rootfs 里没找到可识别的 ELF）";
        }
        String problem = Containers.archProblem(rootfs);
        return problem == null ? actual + " · 与本机一致" : actual + " · " + problem;
    }

    private void dismiss() {
        if (dialog.isShowing()) {
            dialog.dismiss();
        }
    }

    /** 分区标题：只读 / 可写。分隔线 + 小字，滚动到中间也知道自己在哪一段。 */
    private void section(String label) {
        LinearLayout wrap = new LinearLayout(themed);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(20), dp(12), dp(20), dp(2));

        View line = new View(themed);
        line.setBackgroundColor(0x1FFFFFFF);
        wrap.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));

        TextView tv = new TextView(themed);
        tv.setText(label);
        tv.setTextSize(11);
        tv.setTextColor(activity.getColor(R.color.text_dim));
        tv.setPadding(0, dp(6), 0, 0);
        wrap.addView(tv);

        body.addView(wrap);
    }

    /** 一行属性：小字标题 + 可选中复制的值。 */
    private TextView add(String label, String value) {
        return addRow(label, value, null);
    }

    /**
     * 可写的一行：值右侧一个「修改 ›」。整行可点，视觉上也与只读行区分开
     * （值用强调色），免得用户在只读行上白点。
     */
    private TextView addEditable(String label, String value, final Runnable onClick) {
        return addRow(label, value, onClick);
    }

    private TextView addRow(String label, String value, final Runnable onClick) {
        LinearLayout row = new LinearLayout(themed);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(20), dp(9), dp(20), dp(9));

        TextView key = new TextView(themed);
        key.setText(label);
        key.setTextSize(12);
        key.setTextColor(activity.getColor(R.color.text_dim));
        row.addView(key);

        LinearLayout valueRow = new LinearLayout(themed);
        valueRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView val = new TextView(themed);
        val.setText(value);
        val.setTextSize(14);
        val.setTextColor(onClick == null
                ? activity.getColor(R.color.text_primary)
                : 0xFF7CE38B);
        val.setTextIsSelectable(onClick == null);
        valueRow.addView(val, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (onClick != null) {
            TextView more = new TextView(themed);
            more.setText("修改 ›");
            more.setTextSize(12);
            more.setTextColor(0xFF7CE38B);
            more.setPadding(dp(8), 0, 0, 0);
            valueRow.addView(more);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onClick.run();
                }
            });
            A11y.asButton(row, label + "，可修改");
        }
        row.addView(valueRow);

        body.addView(row);
        return val;
    }

    private Button button(String text, boolean danger, View.OnClickListener click) {
        Button b = (Button) android.view.LayoutInflater.from(themed)
                .inflate(R.layout.action_button, buttons, false);
        b.setText(text);
        if (danger) {
            // 危险色只在可用时给；被禁用（镜像还有容器在用）时退回灰，
            // 否则一个红色的「删除镜像（使用中）」看着像能点。
            b.setTextColor(new ColorStateList(
                    new int[][]{{android.R.attr.state_enabled}, {}},
                    new int[]{activity.getColor(R.color.danger_text),
                            activity.getColor(R.color.text_dim)}));
        }
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) b.getLayoutParams();
        lp.setMarginStart(dp(4));
        buttons.addView(b);
        return b;
    }

    private int dp(int value) {
        return (int) (value * activity.getResources().getDisplayMetrics().density);
    }
}
