package dev.dualterm.container;

import dev.dualterm.R;

import java.util.ArrayList;
import java.util.List;

/**
 * 镜像里跟「怎么起」有关的那几个字段，取自 OCI image config。
 *
 * <p>启动用得到的只留 Entrypoint / Cmd / WorkingDir / Env 四项——User、ExposedPorts、
 * Healthcheck 在 proot 后端没有可执行的语义（我们恒以 uid 0 运行、没有独立网络栈、
 * 也没有常驻的容器生命周期）。
 *
 * <p>但「不用」不等于「不该让人看见」：LABEL 里的 {@code org.opencontainers.image.*}
 * 是识别镜像来源、版本与许可证的唯一线索，ExposedPorts 也常在「为什么连不上」时被
 * 问到。所以后三项照样存下来，只在属性页的「镜像声明（本应用不使用）」一段里展示，
 * 每条都标明「本应用不使用」——把「声明」与「生效」分开写，比假装这些字段不存在
 * 更容易解释清楚，也比混进启动配置里安全。
 *
 * <p>为什么值得存：容器模式下「跑服务」和「进 shell」是两件事。nginx 镜像的
 * CMD 是 {@code nginx -g 'daemon off;'}，不存这个字段，用户就只能自己背命令；
 * 存了之后容器详情页可以直接选「按镜像启动」。
 */
public final class ImageConfig {

    public static final ImageConfig EMPTY = new ImageConfig(new String[0], new String[0],
            "", new String[0], new String[0], new String[0], "");

    public final String[] entrypoint;
    public final String[] cmd;
    /** 镜像声明的 WorkingDir；空串表示镜像没写。 */
    public final String workdir;
    /** 镜像声明的 Env（{@code KEY=VALUE}），启动时作为最底层，可被用户配置覆盖。 */
    public final String[] env;
    /** 镜像的 LABEL，{@code key=value}，按 key 排序（JSON 对象的顺序不稳定）。 */
    public final String[] labels;
    /** 镜像声明的 ExposedPorts，如 {@code 80/tcp}。本应用不做端口映射。 */
    public final String[] exposed;
    /** 镜像声明的运行用户；空串表示未声明（等同 root，与本应用行为一致）。 */
    public final String user;

    public ImageConfig(String[] entrypoint, String[] cmd, String workdir, String[] env) {
        this(entrypoint, cmd, workdir, env, new String[0], new String[0], "");
    }

    public ImageConfig(String[] entrypoint, String[] cmd, String workdir, String[] env,
                       String[] labels, String[] exposed, String user) {
        this.entrypoint = entrypoint == null ? new String[0] : entrypoint;
        this.cmd = cmd == null ? new String[0] : cmd;
        this.workdir = workdir == null ? "" : workdir;
        this.env = env == null ? new String[0] : env;
        this.labels = labels == null ? new String[0] : labels;
        this.exposed = exposed == null ? new String[0] : exposed;
        this.user = user == null ? "" : user;
    }

    /** 镜像是否给出了可执行的启动命令（Entrypoint 或 Cmd 至少一个）。 */
    public boolean hasCommand() {
        return entrypoint.length > 0 || cmd.length > 0;
    }

    /** Docker 语义：ENTRYPOINT 在前、CMD 作为默认参数在后。 */
    public String[] command() {
        List<String> out = new ArrayList<>();
        for (String s : entrypoint) {
            out.add(s);
        }
        for (String s : cmd) {
            out.add(s);
        }
        return out.toArray(new String[0]);
    }

    public String describe(android.content.res.Resources res) {
        if (!hasCommand()) {
            return res.getString(R.string.image_no_command);
        }
        return String.join(" ", command());
    }

    /* -------------------- 存储 -------------------- */

    /**
     * 存成文本而不是 JSON：读回来的时候不想依赖 org.json（桌面回归里它是桩），
     * 而且这份数据就四行，没有嵌套。
     *
     * <pre>
     * entrypoint  /docker-entrypoint.sh
     * cmd         nginx  -g  daemon off;
     * workdir     /usr/share/nginx
     * env         PATH=/usr/local/sbin:...
     * label       org.opencontainers.image.version=1.27.4
     * exposed     80/tcp
     * user        nginx
     * </pre>
     */
    public String serialize() {
        StringBuilder sb = new StringBuilder();
        sb.append("entrypoint");
        for (String s : entrypoint) {
            sb.append('\t').append(StartConfig.escape(s));
        }
        sb.append('\n').append("cmd");
        for (String s : cmd) {
            sb.append('\t').append(StartConfig.escape(s));
        }
        sb.append('\n').append("workdir\t").append(StartConfig.escape(workdir));
        for (String e : env) {
            sb.append('\n').append("env\t").append(StartConfig.escape(e));
        }
        for (String l : labels) {
            sb.append('\n').append("label\t").append(StartConfig.escape(l));
        }
        for (String p : exposed) {
            sb.append('\n').append("exposed\t").append(StartConfig.escape(p));
        }
        if (!user.isEmpty()) {
            sb.append('\n').append("user\t").append(StartConfig.escape(user));
        }
        return sb.toString();
    }

    /** 解析失败返回 {@link #EMPTY}：配置读不出来就当镜像没写，不该阻断启动。 */
    public static ImageConfig parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY;
        }
        List<String> entry = new ArrayList<>();
        List<String> cmd = new ArrayList<>();
        List<String> env = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        List<String> exposed = new ArrayList<>();
        String workdir = "";
        String user = "";
        for (String line : raw.split("\n", -1)) {
            if (line.endsWith("\r")) {
                // CRLF 容错：多出来的 \r 会粘在最后一个字段上（entrypoint 变成
                // "/docker-entrypoint.sh\r"），启动时报 "can't execute ... No such
                // file or directory"，从报错完全看不出是行尾符的问题。
                line = line.substring(0, line.length() - 1);
            }
            if (line.isEmpty()) {
                continue;
            }
            int tab = line.indexOf('\t');
            String key = tab < 0 ? line : line.substring(0, tab);
            String rest = tab < 0 ? "" : line.substring(tab + 1);
            String[] parts = rest.isEmpty() ? new String[0] : rest.split("\t", -1);
            switch (key) {
                case "entrypoint":
                    for (String p : parts) {
                        entry.add(StartConfig.unescape(p));
                    }
                    break;
                case "cmd":
                    for (String p : parts) {
                        cmd.add(StartConfig.unescape(p));
                    }
                    break;
                case "workdir":
                    workdir = StartConfig.unescape(rest).trim();
                    break;
                case "env":
                    env.add(StartConfig.unescape(rest));
                    break;
                case "label":
                    labels.add(StartConfig.unescape(rest));
                    break;
                case "exposed":
                    exposed.add(StartConfig.unescape(rest));
                    break;
                case "user":
                    user = StartConfig.unescape(rest).trim();
                    break;
                default:
                    break;      // 未来加字段时老版本能容忍
            }
        }
        return new ImageConfig(entry.toArray(new String[0]), cmd.toArray(new String[0]),
                workdir, env.toArray(new String[0]),
                labels.toArray(new String[0]), exposed.toArray(new String[0]), user);
    }

    /**
     * 从 registry 的 image config（{@code config} 段）取这些字段。
     *
     * <p>要兼容两种历史写法：Entrypoint / Cmd 按规范是字符串数组，但很老的镜像
     * 会写成单个字符串（shell form）。字符串按「原样一个 argv 项」处理——
     * 拆成词反而是错的，那样会把 {@code sh -c "..."} 里的引号破坏掉。
     *
     * <p>Labels / ExposedPorts 在 OCI 里是 JSON 对象（键即内容）。JSON 对象的迭代
     * 顺序不保证稳定，所以按 key 排序后再存——否则同一镜像两次导入，属性页里的
     * 标签顺序会不一样，看着像数据被改动过。
     */
    public static ImageConfig fromDockerJson(org.json.JSONObject root) {
        if (root == null) {
            return EMPTY;
        }
        org.json.JSONObject cfg = root.optJSONObject("config");
        if (cfg == null) {
            cfg = root;      // 有些归档直接把 config 当根
        }
        return new ImageConfig(
                stringArray(cfg, "Entrypoint"),
                stringArray(cfg, "Cmd"),
                cfg.optString("WorkingDir", ""),
                stringArray(cfg, "Env"),
                pairs(cfg.optJSONObject("Labels"), "=", true),
                pairs(cfg.optJSONObject("ExposedPorts"), "", false),
                cfg.optString("User", ""));
    }

    /**
     * JSON 对象 → 排序后的 {@code key<sep>value} 列表。
     *
     * @param withValue true = 值也带上（LABEL），false = 只留键（ExposedPorts 的值是空对象）
     */
    private static String[] pairs(org.json.JSONObject obj, String sep, boolean withValue) {
        if (obj == null) {
            return new String[0];
        }
        List<String> keys = new ArrayList<>();
        java.util.Iterator<String> it = obj.keys();
        while (it.hasNext()) {
            keys.add(it.next());
        }
        java.util.Collections.sort(keys);
        List<String> out = new ArrayList<>();
        for (String k : keys) {
            if (withValue) {
                out.add(k + sep + obj.optString(k, ""));
            } else {
                out.add(k);
            }
        }
        return out.toArray(new String[0]);
    }

    private static String[] stringArray(org.json.JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || v == org.json.JSONObject.NULL) {
            return new String[0];
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            return s.isEmpty() ? new String[0] : new String[]{s};
        }
        org.json.JSONArray arr = o.optJSONArray(key);
        if (arr == null) {
            return new String[0];
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out.toArray(new String[0]);
    }
}
