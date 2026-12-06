package dev.dualterm.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import dev.dualterm.R;
import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageConfig;
import dev.dualterm.container.StartConfig;

/**
 * 容器的启动配置：怎么起、起在哪、带什么环境变量。
 *
 * <p>为什么值得做成界面而不是只留 {@code docker run -e}：容器模式最常被问的两件事是
 * 「怎么让容器一进去就在项目目录」与「为什么 nginx 镜像进来是个 shell、服务呢」。
 * 前者是工作目录，后者是没照镜像的 CMD 起。这两件都属于「一次设定、以后一直生效」，
 * 而 CLI 里的 {@code docker run} 参数只影响创建那一刻，改不了已有容器。
 *
 * <p>三个输入框只在对应模式下有意义，其余置灰而不是藏起来——藏起来会让人以为
 * 「没有这个功能」，置灰则明确「换个模式才能填」。
 */
public final class StartConfigDialog {

    private StartConfigDialog() {
    }

    public static void show(final Activity activity, final Containers.Item item,
                            final Runnable onSaved) {
        final Context ctx = activity;
        final StartConfig cur = Containers.startConfig(ctx, item.name);
        final ImageConfig img = Containers.imageConfig(ctx, item.image);
        float density = ctx.getResources().getDisplayMetrics().density;
        int pad = (int) (18 * density);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView intro = new TextView(ctx);
        intro.setText(R.string.startcfg_intro);
        intro.setTextSize(12);
        intro.setTextColor(0xFF9AA0AE);
        box.addView(intro);

        /* ---------- 启动方式 ---------- */
        final RadioGroup group = new RadioGroup(ctx);
        group.setPadding(0, (int) (6 * density), 0, 0);

        final RadioButton shell = new RadioButton(ctx);
        shell.setText(R.string.startcfg_shell);
        shell.setId(View.generateViewId());

        final RadioButton image = new RadioButton(ctx);
        image.setText(ctx.getString(R.string.startcfg_image,
                img.hasCommand() ? img.describe(ctx.getResources())
                        : ctx.getString(R.string.startcfg_image_none)));
        image.setId(View.generateViewId());
        image.setEnabled(img.hasCommand());

        final RadioButton custom = new RadioButton(ctx);
        custom.setText(R.string.startcfg_custom);
        custom.setId(View.generateViewId());

        group.addView(shell);
        group.addView(image);
        group.addView(custom);
        group.check(cur.mode == StartConfig.MODE_IMAGE && img.hasCommand() ? image.getId()
                : cur.mode == StartConfig.MODE_CUSTOM ? custom.getId() : shell.getId());
        box.addView(group);

        /* ---------- 自定义命令 ---------- */
        final EditText cmd = field(box, ctx, ctx.getString(R.string.startcfg_custom),
                "cd /root/app && ./run.sh",
                cur.cmd, false);
        cmd.setEnabled(cur.mode == StartConfig.MODE_CUSTOM);
        cmd.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        /* ---------- 工作目录 ---------- */
        final EditText workdir = field(box, ctx, ctx.getString(R.string.startcfg_workdir),
                img.workdir.isEmpty() ? "/root" : img.workdir, cur.workdir, false);
        workdir.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        /* ---------- 环境变量 ---------- */
        final EditText env = field(box, ctx, ctx.getString(R.string.startcfg_env),
                "LANG=C.UTF-8\nHOME=/root", joinLines(cur.env), true);
        env.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        group.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup g, int id) {
                cmd.setEnabled(id == custom.getId());
            }
        });

        ScrollView scroll = new ScrollView(ctx);
        scroll.addView(box);

        final AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle(ctx.getString(R.string.startcfg_title, item.name))
                .setView(scroll)
                .setNegativeButton(R.string.button_cancel, null)
                .setNeutralButton(R.string.startcfg_reset, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Containers.setStartConfig(ctx, item.name, StartConfig.DEFAULT);
                        // 只落盘 + 通知调用方；登记「待生效」是调用方的事——
                        // 它还要顺手刷新属性页那一行和状态行，不该由对话框越界去做
                        toast(activity, ctx.getString(R.string.startcfg_reset_toast));
                        if (onSaved != null) {
                            onSaved.run();
                        }
                    }
                })
                .setPositiveButton(R.string.startcfg_save, null)   // 下面接管，校验不过不关窗
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                ok.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        int mode = group.getCheckedRadioButtonId() == image.getId()
                                ? StartConfig.MODE_IMAGE
                                : group.getCheckedRadioButtonId() == custom.getId()
                                ? StartConfig.MODE_CUSTOM
                                : StartConfig.MODE_SHELL;
                        String cmdText = cmd.getText().toString().trim();
                        if (mode == StartConfig.MODE_CUSTOM && cmdText.isEmpty()) {
                            toast(activity, ctx.getString(R.string.startcfg_need_cmd));
                            return;
                        }
                        String wd = workdir.getText().toString().trim();
                        if (!wd.isEmpty() && !wd.startsWith("/")) {
                            toast(activity, ctx.getString(R.string.startcfg_need_abs));
                            return;
                        }
                        String envText = env.getText().toString();
                        StartConfig.EnvError bad = StartConfig.validateEnv(envText);
                        if (bad != null) {
                            toast(activity, ctx.getString(bad.messageRes, bad.args));
                            return;
                        }
                        StartConfig cfg = new StartConfig(mode, wd, cmdText,
                                StartConfig.parseEnvBlock(envText));
                        Containers.setStartConfig(ctx, item.name, cfg);
                        toast(activity, ctx.getString(R.string.startcfg_saved, cfg.describe(ctx.getResources())));
                        if (onSaved != null) {
                            onSaved.run();
                        }
                        dialog.dismiss();
                    }
                });
            }
        });
        dialog.show();
    }

    /** 一个小标题 + 输入框，整块挂到 parent 上；返回输入框供调用方读写。 */
    private static EditText field(LinearLayout parent, Context ctx, String label, String hint,
                                  String value, boolean multiline) {
        float density = ctx.getResources().getDisplayMetrics().density;
        LinearLayout wrap = new LinearLayout(ctx);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(0, (int) (10 * density), 0, 0);

        TextView lab = new TextView(ctx);
        lab.setText(label);
        lab.setTextSize(12);
        lab.setTextColor(0xFF9AA0AE);
        wrap.addView(lab);

        EditText input = new EditText(ctx);
        input.setHint(hint);
        input.setText(value);
        input.setTextSize(13);
        input.setSingleLine(!multiline);
        if (multiline) {
            input.setMinLines(2);
            input.setMaxLines(4);
        }
        wrap.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        parent.addView(wrap);
        return input;
    }

    private static String joinLines(String[] lines) {
        if (lines == null || lines.length == 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    private static void toast(Activity activity, String message) {
        android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show();
    }
}
