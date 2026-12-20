package dev.dualterm.container;

import android.content.res.Resources;

import java.util.ArrayList;
import java.util.List;

import dev.dualterm.R;

/**
 * 单个容器的启动配置：怎么起、起在哪、带什么环境变量。
 *
 * <p>三种启动方式，覆盖了「打开一个能用的 shell」之外的两种真实诉求：
 * <ul>
 *   <li>{@link #MODE_SHELL}：登录 shell（现状，也是默认）。适合当开发环境用。</li>
 *   <li>{@link #MODE_IMAGE}：照镜像自己的 ENTRYPOINT + CMD 起。适合把容器当服务跑
 *       （nginx、redis 这类镜像的 CMD 就是启动服务），也是「容器」这个词本来的语义。</li>
 *   <li>{@link #MODE_CUSTOM}：用户写一行命令，用登录 shell {@code -lc} 执行。
 *       适合「每次进来先 cd 到项目、先 source 一下环境」这种固定动作。</li>
 * </ul>
 *
 * <p>序列化成一个字符串存 SharedPreferences：首行三个字段用 {@code \t} 分隔
 * （mode / workdir / cmd），其后每行一个环境变量。字段里的 {@code \t}、{@code \n}、
 * {@code \\} 转义，所以命令里带引号、重定向、换行都不会把格式写坏。
 *
 * <p>纯 Java（不碰 Context）：解析与序列化要能在桌面 JVM 上直接测。
 */
public final class StartConfig {

    public static final int MODE_SHELL = 0;
    public static final int MODE_IMAGE = 1;
    public static final int MODE_CUSTOM = 2;

    /** 不配置时的形态：登录 shell、工作目录交给 proot（/root）、无额外环境变量。 */
    public static final StartConfig DEFAULT = new StartConfig(MODE_SHELL, "", "", new String[0]);

    public final int mode;
    /** 工作目录；空串表示按模式取默认（shell 模式 /root，镜像模式取镜像的 WorkingDir）。 */
    public final String workdir;
    /** 自定义命令（仅 {@link #MODE_CUSTOM} 有意义）。 */
    public final String cmd;
    /** 额外环境变量，每项 {@code KEY=VALUE}，按顺序覆盖（后者胜）。 */
    public final String[] env;

    public StartConfig(int mode, String workdir, String cmd, String[] env) {
        this.mode = mode;
        this.workdir = workdir == null ? "" : workdir.trim();
        this.cmd = cmd == null ? "" : cmd.trim();
        this.env = env == null ? new String[0] : env;
    }

    /** 启动方式的显示名：资源 id（本类纯逻辑，不取串，见第 36 节）。 */
    public static int modeNameRes(int mode) {
        switch (mode) {
            case MODE_IMAGE:
                return R.string.startcfg_image_name;
            case MODE_CUSTOM:
                return R.string.startcfg_custom;
            default:
                return R.string.startcfg_shell_name;
        }
    }

    /**
     * 本地 Shell 的启动方式显示名：没有镜像可跟，非自定义一律是交互式 shell。
     * 单独一套文案——「登录 shell」说的是容器的 /etc/passwd，本地没有这回事。
     */
    public static int localModeNameRes(int mode) {
        return mode == MODE_CUSTOM
                ? R.string.startcfg_custom
                : R.string.startcfg_local_shell_name;
    }

    /**
     * 本地 Shell 用：镜像模式在本地没有意义，任何非自定义模式都按交互式 shell 处理。
     * 不改原对象（StartConfig 不可变），只换掉 mode。
     */
    public StartConfig forLocal() {
        if (mode == MODE_SHELL || mode == MODE_CUSTOM) {
            return this;
        }
        return new StartConfig(MODE_SHELL, workdir, cmd, env);
    }

    /** 是否等于默认形态——用于详情页显示「默认」而不是把一屏空字段摆出来。 */
    public boolean isDefault() {
        return mode == MODE_SHELL && workdir.isEmpty() && cmd.isEmpty() && env.length == 0;
    }

    /**
     * 一行摘要，给详情页与 docker ps 附注用。
     * 例：{@code 登录 shell}、{@code 按镜像启动 · nginx -g "daemon off;"}、
     * {@code 自定义命令 · cd /root/app && ./run.sh}。
     */
    public String describe(Resources res) {
        return describe(res, modeNameRes(mode));
    }

    /** 本地 Shell 的一行摘要：模式名用「交互式 shell」而不是容器的「登录 shell」。 */
    public String describeLocal(Resources res) {
        return describe(res, localModeNameRes(mode));
    }

    private String describe(Resources res, int modeNameRes) {
        StringBuilder sb = new StringBuilder(res.getString(modeNameRes));
        if (mode == MODE_CUSTOM && !cmd.isEmpty()) {
            sb.append(" · ").append(cmd);
        }
        if (!workdir.isEmpty()) {
            sb.append(" @ ").append(workdir);
        }
        if (env.length > 0) {
            sb.append(" · ").append(res.getString(R.string.startcfg_env_count, env.length));
        }
        return sb.toString();
    }

    /** 环境变量块的校验错误：资源 id + 参数，由调用方渲染。 */
    public static final class EnvError {
        public final int messageRes;
        public final Object[] args;

        EnvError(int messageRes, Object... args) {
            this.messageRes = messageRes;
            this.args = args;
        }
    }

    /* -------------------- 序列化 -------------------- */

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        sb.append(mode).append('\t').append(escape(workdir)).append('\t').append(escape(cmd));
        for (String e : env) {
            sb.append('\n').append(e);
        }
        return sb.toString();
    }

    /** 解析失败一律回落默认：启动配置坏了不该让容器起不来。 */
    public static StartConfig parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            return DEFAULT;
        }
        String[] lines = raw.split("\n", -1);
        String[] head = lines[0].split("\t", -1);
        if (head.length < 3) {
            return DEFAULT;      // 老格式或损坏，按默认起
        }
        int mode;
        try {
            mode = Integer.parseInt(head[0]);
        } catch (NumberFormatException e) {
            mode = MODE_SHELL;
        }
        if (mode < MODE_SHELL || mode > MODE_CUSTOM) {
            mode = MODE_SHELL;
        }
        List<String> env = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String e = lines[i].trim();
            if (!e.isEmpty() && validEnvLine(e)) {
                env.add(e);
            }
        }
        return new StartConfig(mode, unescape(head[1]), unescape(head[2]),
                env.toArray(new String[0]));
    }

    /**
     * 校验用户输入的环境变量块，返回第一条错误（没有错误返回 null）。
     *
     * <p>只做「能不能安全交给 {@code env}」这一层：空行与 {@code #} 注释跳过，
     * 其余必须是 {@code NAME=VALUE}，NAME 还得是 shell 认的标识符——
     * 否则 {@code /usr/bin/env -i "a b=1"} 会在启动时整个失败，报错却指向容器。
     */
    public static EnvError validateEnv(String text) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        int lineNo = 0;
        for (String line : text.split("\n", -1)) {
            lineNo++;
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) {
                continue;
            }
            int eq = s.indexOf('=');
            if (eq <= 0) {
                return new EnvError(R.string.startcfg_env_need_eq, lineNo);
            }
            String key = s.substring(0, eq).trim();
            if (!validName(key)) {
                return new EnvError(R.string.startcfg_env_bad_name, lineNo, key);
            }
        }
        return null;
    }

    /** 把用户输入的块拆成 {@code KEY=VALUE} 数组（已跳过空行与注释）。 */
    public static String[] parseEnvBlock(String text) {
        if (text == null || text.trim().isEmpty()) {
            return new String[0];
        }
        List<String> out = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) {
                continue;
            }
            if (validEnvLine(s)) {
                out.add(s);
            }
        }
        return out.toArray(new String[0]);
    }

    /** 是否是合法的 {@code KEY=VALUE}（KEY 必须是 shell 标识符）。CLI 校验 -e 也用它。 */
    public static boolean validEnvLine(String line) {
        int eq = line.indexOf('=');
        return eq > 0 && validName(line.substring(0, eq).trim());
    }

    private static boolean validName(String key) {
        if (key.isEmpty() || Character.isDigit(key.charAt(0))) {
            return false;
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = c == '_' || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (i > 0 && c >= '0' && c <= '9');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    break;          // 粘贴进来的 CRLF：丢掉 CR，行尾用 \n 表示
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    static String unescape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char n = s.charAt(++i);
            switch (n) {
                case 't':
                    sb.append('\t');
                    break;
                case 'n':
                    sb.append('\n');
                    break;
                case '\\':
                    sb.append('\\');
                    break;
                default:
                    sb.append('\\').append(n);   // 不认识的转义原样保留
            }
        }
        return sb.toString();
    }
}
