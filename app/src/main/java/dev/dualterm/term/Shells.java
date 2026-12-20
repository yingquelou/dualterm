package dev.dualterm.term;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import dev.dualterm.R;
import dev.dualterm.container.StartConfig;
import dev.dualterm.container.StartProfiles;
import dev.dualterm.util.Fs;

/**
 * 模式 A：直接跑在 Android 底层。
 *
 * 没有 root 时，shell 就是应用沙箱里的 /system/bin/sh（uid=u0_aXXX），
 * 能用的命令是 /system/bin 下真实存在的那些（sh、ls、cat、ps、ping、ip、pm 等）。
 * 有 root 且用户打开开关时，直接 exec su 拿一个 root shell。
 */
public final class Shells {

    /** 与 MainActivity 共用一份偏好：root 开关也在这份里。 */
    private static final String PREF = "dualterm";
    private static final String KEY_LOCAL_CFG = "local_start_cfg";
    private static final String KEY_LOCAL_PROFILES = "local_start_cfg_profiles";

    private Shells() {
    }

    /** 本地 Shell 的默认工作目录（应用私有 files/home，可写且不随外部存储权限变）。 */
    public static File localHome(Context ctx) {
        return new File(ctx.getFilesDir(), "home");
    }

    /** 本地 Shell 的启动配置；没配过返回默认（交互式 shell）。 */
    public static StartConfig localConfig(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        return StartConfig.parse(p.getString(KEY_LOCAL_CFG, "")).forLocal();
    }

    /** 写本地 Shell 启动配置；默认形态等价于清除。 */
    public static void setLocalConfig(Context ctx, StartConfig cfg) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (cfg == null || cfg.isDefault()) {
            p.edit().remove(KEY_LOCAL_CFG).apply();
        } else {
            p.edit().putString(KEY_LOCAL_CFG, cfg.forLocal().serialize()).apply();
        }
    }

    /** 本地 Shell 保存的命名启动配置（不含当前生效配置）；没有返回空集。 */
    public static StartProfiles localProfiles(Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        return StartProfiles.parse(p.getString(KEY_LOCAL_PROFILES, ""));
    }

    /** 写本地 Shell 的命名启动配置；空集等价于清除。 */
    public static void setLocalProfiles(Context ctx, StartProfiles profiles) {
        SharedPreferences p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (profiles == null || profiles.size() == 0) {
            p.edit().remove(KEY_LOCAL_PROFILES).apply();
        } else {
            p.edit().putString(KEY_LOCAL_PROFILES, profiles.serialize()).apply();
        }
    }

    public static LaunchSpec localSpec(Context ctx, boolean useRoot, StartConfig cfg) {
        File home = localHome(ctx);
        Fs.ensureDir(home);
        File prefix = new File(ctx.getFilesDir(), "usr");
        Fs.ensureDir(prefix);
        Fs.ensureDir(new File(prefix, "bin"));
        File tmp = new File(ctx.getCacheDir(), "tmp");
        Fs.ensureDir(tmp);

        StartConfig config = (cfg == null ? StartConfig.DEFAULT : cfg).forLocal();
        String[] env = mergeEnv(localEnv(home, tmp, prefix), config.env);
        String workdir = localWorkdir(config.workdir, home.getAbsolutePath());

        if (useRoot && isRootAvailable()) {
            return new LaunchSpec(ctx.getString(R.string.sess_local_root),
                    localCommand("/system/bin/sh", true, config), env, workdir, true, false);
        }

        String shell = new File("/system/bin/sh").exists() ? "/system/bin/sh" : "sh";
        return new LaunchSpec(ctx.getString(R.string.mode_local),
                localCommand(shell, false, config), env, workdir);
    }

    /**
     * 本地 Shell 的 argv：交互式 shell 保持原来的 {@code sh -i} / {@code su}，
     * 自定义命令非 root 走 {@code sh -c cmd}、root 走 {@code su -c cmd}（与 Docker
     * 后端同一种写法）；命令结束会话即结束。
     */
    public static String[] localCommand(String shell, boolean useRoot, StartConfig cfg) {
        boolean custom = cfg != null && cfg.mode == StartConfig.MODE_CUSTOM
                && !cfg.cmd.isEmpty();
        if (useRoot) {
            return custom
                    ? new String[]{"su", "-c", cfg.cmd}
                    : new String[]{"su"};
        }
        String sh = shell == null || shell.isEmpty() ? "sh" : shell;
        return custom
                ? new String[]{sh, "-c", cfg.cmd}
                : new String[]{sh, "-i"};
    }

    /**
     * 固定环境 + 用户启动配置环境：用户项排在最后，pty 子进程按顺序 setenv，
     * 后者覆盖前者（与容器 {@link StartConfig} 的优先级一致）。
     */
    public static String[] mergeEnv(String[] base, String[] extra) {
        List<String> env = new ArrayList<>();
        if (base != null) {
            for (String e : base) {
                if (e != null && !e.isEmpty()) {
                    env.add(e);
                }
            }
        }
        if (extra != null) {
            for (String e : extra) {
                if (e != null && StartConfig.validEnvLine(e)) {
                    env.add(e);
                }
            }
        }
        return env.toArray(new String[0]);
    }

    /**
     * 工作目录解析：空 / 相对路径 / 不存在或不是目录都回落默认 home。
     * 不能把不存在的路径交给 pty.c——它 chdir 失败会静默落回 "/"，用户只看到
     * 一个读不了的根目录，却不知道为什么配置没生效。
     */
    public static String localWorkdir(String configured, String home) {
        if (configured == null || !configured.startsWith("/")) {
            return home;
        }
        return new File(configured).isDirectory() ? configured : home;
    }

    private static String[] localEnv(File home, File tmp, File prefix) {
        List<String> env = new ArrayList<>();
        env.add("HOME=" + home.getAbsolutePath());
        env.add("PREFIX=" + prefix.getAbsolutePath());
        env.add("TMPDIR=" + tmp.getAbsolutePath());
        env.add("PATH=/sbin:/system/sbin:/system/bin:/system/xbin:" + prefix.getAbsolutePath() + "/bin");
        env.add("SHELL=/system/bin/sh");
        env.add("TERM=xterm-256color");
        env.add("COLORTERM=truecolor");
        env.add("LANG=en_US.UTF-8");
        env.add("LC_ALL=en_US.UTF-8");
        env.add("ANDROID_ROOT=/system");
        env.add("ANDROID_DATA=/data");
        // 挡住 /system/etc/mkshrc：它在启动时无条件重设 PS1（拼成
        // `${|…}$HOSTNAME:${PWD:-?} $ `），把我们下面设的提示符覆盖掉。实测结果
        // 是行首多出一个 `:`（HOSTNAME 为空），既难看又让人以为是渲染错位。
        // ENV 指到 /dev/null 后 mksh 不再读 rc，PS1 按下面的值生效。
        env.add("ENV=/dev/null");
        // mksh 的 PS1 只认 `!` 与 `$` 两个特殊字符，`\w`/`\$` 会原样输出；
        // 用参数展开拿当前目录才是 mksh 的写法（与 Android 自带 mkshrc 同源）。
        env.add("PS1=${PWD:-?} $ ");
        return env.toArray(new String[0]);
    }

    /** 简单的 su 存在性探测（不主动触发授权弹窗）。 */
    public static boolean isRootAvailable() {
        String[] candidates = {
                "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
                "/data/adb/magisk/magisk", "/data/local/bin/su"
        };
        for (String path : candidates) {
            if (new File(path).exists()) {
                return true;
            }
        }
        return false;
    }

    /** 执行一条命令并返回 stdout（最多 64KB），失败/超时（默认 20s）返回 null。 */
    public static String execCapture(String[] argv) {
        return execCapture(argv, 20_000);
    }

    /**
     * 执行一条命令并返回 stdout，带总超时。
     *
     * 为什么不能用「读流 + waitFor(timeout)」：进程若挂着不出输出（典型场景是
     * su 弹授权框等人点），read() 会永远阻塞，waitFor 根本轮不到。所以输出
     * 交给独立读线程，主调用线程只带超时等退出。
     *
     * 超时视为失败（返回 null），进程 destroyForcibly。
     */
    public static String execCapture(String[] argv, long timeoutMs) {
        Process process = null;
        try {
            process = new ProcessBuilder(argv).redirectErrorStream(true).start();
            final Process p = process;
            final StringBuilder sb = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (InputStream in = p.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                        if (sb.length() > 65536) {
                            break;
                        }
                    }
                } catch (Exception ignored) {
                    // 进程被杀或流关闭时读到 IOException，正常路径
                }
            }, "exec-capture-reader");
            reader.setDaemon(true);
            reader.start();

            if (!process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return null; // 超时按失败处理，调用方只关心内容
            }
            reader.join(2000);
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
    }

    /**
     * 把一个字符串变成 POSIX shell 里字面安全的单词：单引号包裹 + 内部 ' 转义。
     *
     * 凡是拼进 `su -c "…"` 这类 root shell 字符串的外来值（容器名、镜像 ref、
     * 绑定路径）都必须过这里——镜像 ref 来自外部 tar 的 manifest.json，是不可信输入。
     */
    public static String shQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /**
     * 白名单校验一个将拼进 shell 的标识符（容器名 / 镜像 ref）。
     *
     * <p>不合法抛 {@link BadNameException}：里面只放「哪个字段（资源 id）」与「原文」，
     * 不出人话——这是纯逻辑类，取串统一交给渲染层（第 36 节）。
     */
    public static void checkSafeName(int fieldRes, String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]*")) {
            throw new BadNameException(fieldRes, String.valueOf(value));
        }
    }

    /** 非法标识符。渲染走 {@link #render(Context)}，全仓只有这一处拼这句话。 */
    public static final class BadNameException extends IllegalArgumentException {
        /** 哪个字段不合法（{@code R.string.shell_field_*}）。 */
        public final int fieldRes;
        /** 被拒绝的原文。 */
        public final String value;

        BadNameException(int fieldRes, String value) {
            super(value);
            this.fieldRes = fieldRes;
            this.value = value;
        }

        public String render(Context ctx) {
            return ctx.getString(R.string.shell_unsafe_name, ctx.getString(fieldRes), value);
        }
    }
}
