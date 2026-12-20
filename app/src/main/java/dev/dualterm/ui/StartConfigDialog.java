package dev.dualterm.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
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

import java.util.List;

import dev.dualterm.R;
import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageConfig;
import dev.dualterm.container.StartConfig;
import dev.dualterm.container.StartProfiles;
import dev.dualterm.term.Shells;

/**
 * 启动配置对话框：容器的（三模式）与本地 Shell 的（两模式）共用同一套装配。
 *
 * <p>为什么值得做成界面而不是只留 {@code docker run -e}：容器模式最常被问的两件事是
 * 「怎么让容器一进去就在项目目录」与「为什么 nginx 镜像进来是个 shell、服务呢」。
 * 前者是工作目录，后者是没照镜像的 CMD 起。这两件都属于「一次设定、以后一直生效」，
 * 而 CLI 里的 {@code docker run} 参数只影响创建那一刻，改不了已有容器。
 *
 * <p>本地 Shell 没有镜像可跟：只有「交互式 shell / 自定义命令」两档，加上工作目录与
 * 环境变量；Root Shell 仍是菜单里单独的开关，不在这里混着管。
 *
 * <p>命名配置：用户可以把当前表单存成多个具名配置（每个容器 / 本地 Shell 各自一份），
 * 下次从「已保存配置」里选一个载入，按保存才切换当前生效配置。当前生效配置仍是
 * 原来的单独存储键，启动路径不感知有多个预设。
 *
 * <p>三个输入框只在对应模式下有意义（本地只有命令框这一条），其余置灰而不是藏起来——
 * 藏起来会让人以为「没有这个功能」，置灰则明确「换个模式才能填」。
 */
public final class StartConfigDialog {

    private StartConfigDialog() {
    }

    public static void show(final Activity activity, final Containers.Item item,
                            final Runnable onSaved) {
        showInternal(activity, false, item.name, Containers.startConfig(activity, item.name),
                Containers.imageConfig(activity, item.image), onSaved);
    }

    /** 本地 Shell 的启动配置：没有镜像模式；保存 / 恢复默认后回调，由宿主登记待应用。 */
    public static void showLocal(final Activity activity, final Runnable onSaved) {
        showInternal(activity, true, null, Shells.localConfig(activity), null, onSaved);
    }

    private static void showInternal(final Activity activity, final boolean local,
                                     final String containerName, final StartConfig rawCur,
                                     final ImageConfig rawImg, final Runnable onSaved) {
        final StartConfig cur = local ? rawCur.forLocal() : rawCur;
        final ImageConfig img = local ? ImageConfig.EMPTY : rawImg;
        final StartProfiles[] profiles = {
                local ? Shells.localProfiles(activity)
                        : Containers.startProfiles(activity, containerName)};
        float density = activity.getResources().getDisplayMetrics().density;
        int pad = (int) (18 * density);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView intro = new TextView(activity);
        intro.setText(local ? R.string.startcfg_local_intro : R.string.startcfg_intro);
        intro.setTextSize(12);
        intro.setTextColor(0xFF9AA0AE);
        box.addView(intro);

        /* ---------- 已保存配置 ---------- */
        TextView profilesLabel = new TextView(activity);
        profilesLabel.setText(R.string.startcfg_profiles);
        profilesLabel.setTextSize(12);
        profilesLabel.setTextColor(0xFF9AA0AE);
        profilesLabel.setPadding(0, (int) (10 * density), 0, 0);
        box.addView(profilesLabel);

        final TextView profilesBtn = new TextView(activity);
        profilesBtn.setTextSize(12);
        profilesBtn.setPadding(0, (int) (4 * density), 0, 0);
        refreshProfilesButton(profilesBtn, profiles[0]);
        box.addView(profilesBtn);

        final String initialName = profiles[0].matchName(cur);
        final EditText profileName = field(box, activity,
                activity.getString(R.string.startcfg_profile_name),
                activity.getString(R.string.startcfg_profile_name_hint), initialName, false);
        profileName.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        /* ---------- 启动方式 ---------- */
        final RadioGroup group = new RadioGroup(activity);
        group.setPadding(0, (int) (6 * density), 0, 0);

        final RadioButton shell = new RadioButton(activity);
        shell.setText(local ? R.string.startcfg_local_shell : R.string.startcfg_shell);
        shell.setId(View.generateViewId());

        final RadioButton image = new RadioButton(activity);
        image.setText(activity.getString(R.string.startcfg_image,
                img.hasCommand() ? img.describe(activity.getResources())
                        : activity.getString(R.string.startcfg_image_none)));
        image.setId(View.generateViewId());
        image.setEnabled(img.hasCommand());

        final RadioButton custom = new RadioButton(activity);
        custom.setText(R.string.startcfg_custom);
        custom.setId(View.generateViewId());

        group.addView(shell);
        if (!local) {
            group.addView(image);
        }
        group.addView(custom);
        if (local) {
            group.check(cur.mode == StartConfig.MODE_CUSTOM ? custom.getId() : shell.getId());
        } else {
            group.check(cur.mode == StartConfig.MODE_IMAGE && img.hasCommand() ? image.getId()
                    : cur.mode == StartConfig.MODE_CUSTOM ? custom.getId() : shell.getId());
        }
        box.addView(group);

        /* ---------- 自定义命令 ---------- */
        final EditText cmd = field(box, activity, activity.getString(R.string.startcfg_custom),
                local ? "ls -l /sdcard/Download" : "cd /root/app && ./run.sh",
                cur.cmd, false);
        cmd.setEnabled(cur.mode == StartConfig.MODE_CUSTOM);
        cmd.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        /* ---------- 工作目录 ---------- */
        final String workdirHint = local
                ? Shells.localHome(activity).getAbsolutePath()
                : (img.workdir.isEmpty() ? "/root" : img.workdir);
        final EditText workdir = field(box, activity, activity.getString(R.string.startcfg_workdir),
                workdirHint, cur.workdir, false);
        workdir.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        /* ---------- 环境变量 ---------- */
        final EditText env = field(box, activity, activity.getString(R.string.startcfg_env),
                local ? "LANG=C.UTF-8\nTERM=xterm-256color" : "LANG=C.UTF-8\nHOME=/root",
                joinLines(cur.env), true);
        env.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);

        group.setOnCheckedChangeListener((g, id) -> cmd.setEnabled(id == custom.getId()));

        profilesBtn.setOnClickListener(v -> showProfilePicker(activity, local, containerName,
                profiles, profilesBtn, profileName, group, shell, image, custom, cmd, workdir, env));

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(box);

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(local ? activity.getString(R.string.startcfg_local_title)
                        : activity.getString(R.string.startcfg_title, containerName))
                .setView(scroll)
                .setNegativeButton(R.string.button_cancel, null)
                .setNeutralButton(R.string.startcfg_reset, (d, which) -> {
                    if (local) {
                        Shells.setLocalConfig(activity, StartConfig.DEFAULT);
                        toast(activity, activity.getString(R.string.startcfg_local_reset_toast));
                    } else {
                        Containers.setStartConfig(activity, containerName, StartConfig.DEFAULT);
                        // 只落盘 + 通知调用方；登记「待生效」是调用方的事——
                        // 它还要顺手刷新属性页那一行和状态行，不该由对话框越界去做
                        toast(activity, activity.getString(R.string.startcfg_reset_toast));
                    }
                    if (onSaved != null) {
                        onSaved.run();
                    }
                })
                .setPositiveButton(R.string.startcfg_save, null)   // 下面接管，校验不过不关窗
                .create();
        dialog.setOnShowListener(d -> {
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            ok.setOnClickListener(v -> {
                int mode;
                if (local) {
                    mode = group.getCheckedRadioButtonId() == custom.getId()
                            ? StartConfig.MODE_CUSTOM : StartConfig.MODE_SHELL;
                } else {
                    mode = group.getCheckedRadioButtonId() == image.getId()
                            ? StartConfig.MODE_IMAGE
                            : group.getCheckedRadioButtonId() == custom.getId()
                            ? StartConfig.MODE_CUSTOM
                            : StartConfig.MODE_SHELL;
                }
                String cmdText = cmd.getText().toString().trim();
                if (mode == StartConfig.MODE_CUSTOM && cmdText.isEmpty()) {
                    toast(activity, activity.getString(R.string.startcfg_need_cmd));
                    return;
                }
                String wd = workdir.getText().toString().trim();
                if (!wd.isEmpty() && !wd.startsWith("/")) {
                    toast(activity, activity.getString(R.string.startcfg_need_abs));
                    return;
                }
                String envText = env.getText().toString();
                StartConfig.EnvError bad = StartConfig.validateEnv(envText);
                if (bad != null) {
                    toast(activity, activity.getString(bad.messageRes, bad.args));
                    return;
                }
                StartConfig cfg = new StartConfig(mode, wd, cmdText,
                        StartConfig.parseEnvBlock(envText));
                if (local) {
                    cfg = cfg.forLocal();
                }
                String savedName = profileName.getText().toString().trim();
                if (!savedName.isEmpty()) {
                    profiles[0] = profiles[0].put(savedName, cfg);
                    saveProfiles(activity, local, containerName, profiles[0]);
                }
                if (local) {
                    Shells.setLocalConfig(activity, cfg);
                } else {
                    Containers.setStartConfig(activity, containerName, cfg);
                }
                String desc = local ? cfg.describeLocal(activity.getResources())
                        : cfg.describe(activity.getResources());
                toast(activity, savedName.isEmpty()
                        ? activity.getString(R.string.startcfg_saved, desc)
                        : activity.getString(R.string.startcfg_saved_as, savedName, desc));
                if (onSaved != null) {
                    onSaved.run();
                }
                dialog.dismiss();
            });
        });
        dialog.show();
    }

    /** 打开已保存配置列表：选中载入表单，或删除某个命名配置。 */
    private static void showProfilePicker(final Activity activity, final boolean local,
                                          final String containerName,
                                          final StartProfiles[] profiles,
                                          final TextView profilesBtn, final EditText profileName,
                                          final RadioGroup group, final RadioButton shell,
                                          final RadioButton image, final RadioButton custom,
                                          final EditText cmd, final EditText workdir,
                                          final EditText env) {
        final List<StartProfiles.Entry> list = profiles[0].entries();
        if (list.isEmpty()) {
            toast(activity, activity.getString(R.string.startcfg_profiles_none));
            return;
        }
        final String[] names = new String[list.size()];
        for (int i = 0; i < list.size(); i++) {
            names[i] = list.get(i).name;
        }
        final int[] selected = {0};
        String current = profileName.getText().toString().trim();
        for (int i = 0; i < names.length; i++) {
            if (names[i].equals(current)) {
                selected[0] = i;
                break;
            }
        }
        final AlertDialog picker = new AlertDialog.Builder(activity)
                .setTitle(R.string.startcfg_profiles_title)
                .setSingleChoiceItems(names, selected[0], (d, which) -> selected[0] = which)
                .setPositiveButton(R.string.startcfg_profiles_load, (d, which) -> {
                    StartProfiles.Entry e = list.get(selected[0]);
                    applyForm(e.cfg, local, group, shell, image, custom, cmd, workdir, env);
                    profileName.setText(e.name);
                    toast(activity, activity.getString(R.string.startcfg_profiles_loaded, e.name));
                })
                .setNeutralButton(R.string.startcfg_profiles_delete, null)
                .setNegativeButton(R.string.button_cancel, null)
                .create();
        picker.setOnShowListener(d -> picker.getButton(AlertDialog.BUTTON_NEUTRAL)
                .setOnClickListener(v -> {
                    final StartProfiles.Entry e = list.get(selected[0]);
                    new AlertDialog.Builder(activity)
                            .setTitle(activity.getString(R.string.startcfg_profiles_delete_confirm,
                                    e.name))
                            .setNegativeButton(R.string.button_cancel, null)
                            .setPositiveButton(R.string.startcfg_profiles_delete, (dd, ww) -> {
                                profiles[0] = profiles[0].remove(e.name);
                                saveProfiles(activity, local, containerName, profiles[0]);
                                if (profileName.getText().toString().trim().equals(e.name)) {
                                    profileName.setText("");
                                }
                                refreshProfilesButton(profilesBtn, profiles[0]);
                                toast(activity, activity.getString(
                                        R.string.startcfg_profiles_deleted, e.name));
                                picker.dismiss();
                            })
                            .show();
                }));
        picker.show();
    }

    /** 把一份配置填回对话框表单（不落盘，按保存才生效）。 */
    private static void applyForm(StartConfig cfg, boolean local, RadioGroup group,
                                  RadioButton shell, RadioButton image, RadioButton custom,
                                  EditText cmd, EditText workdir, EditText env) {
        group.check(local
                ? (cfg.mode == StartConfig.MODE_CUSTOM ? custom.getId() : shell.getId())
                : (cfg.mode == StartConfig.MODE_IMAGE && image.isEnabled() ? image.getId()
                : cfg.mode == StartConfig.MODE_CUSTOM ? custom.getId() : shell.getId()));
        cmd.setText(cfg.cmd);
        workdir.setText(cfg.workdir);
        env.setText(joinLines(cfg.env));
        cmd.setEnabled(group.getCheckedRadioButtonId() == custom.getId());
    }

    private static void refreshProfilesButton(TextView btn, StartProfiles profiles) {
        if (profiles.size() == 0) {
            btn.setText(R.string.startcfg_profiles_none);
            btn.setTextColor(0xFF9AA0AE);
            btn.setEnabled(false);
            btn.setClickable(false);
        } else {
            btn.setText(btn.getResources().getString(R.string.startcfg_profiles_pick,
                    profiles.size()));
            btn.setTextColor(0xFF7CE38B);
            btn.setEnabled(true);
            btn.setClickable(true);
        }
    }

    private static void saveProfiles(Activity activity, boolean local, String containerName,
                                     StartProfiles profiles) {
        if (local) {
            Shells.setLocalProfiles(activity, profiles);
        } else {
            Containers.setStartProfiles(activity, containerName, profiles);
        }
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
