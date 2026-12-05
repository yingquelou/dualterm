package dev.dualterm.container;

import java.util.ArrayList;
import java.util.List;

/**
 * 镜像里跟「怎么起」有关的那几个字段，取自 OCI image config。
 *
 * <p>只留 Entrypoint / Cmd / WorkingDir / Env 四项——User、ExposedPorts、Healthcheck
 * 在 proot 后端没有可执行的语义（我们恒以 uid 0 运行、没有独立网络栈、也没有
 * 常驻的容器生命周期）。存下来只会让人以为它们生效了。
 *
 * <p>为什么值得存：容器模式下「跑服务」和「进 shell」是两件事。nginx 镜像的
 * CMD 是 {@code nginx -g 'daemon off;'}，不存这个字段，用户就只能自己背命令；
 * 存了之后容器详情页可以直接选「按镜像启动」。
 */
public final class ImageConfig {

    public static final ImageConfig EMPTY =
            new ImageConfig(new String[0], new String[0], "", new String[0]);

    public final String[] entrypoint;
    public final String[] cmd;
    /** 镜像声明的 WorkingDir；空串表示镜像没写。 */
    public final String workdir;
    /** 镜像声明的 Env（{@code KEY=VALUE}），启动时作为最底层，可被用户配置覆盖。 */
    public final String[] env;

    public ImageConfig(String[] entrypoint, String[] cmd, String workdir, String[] env) {
        this.entrypoint = entrypoint == null ? new String[0] : entrypoint;
        this.cmd = cmd == null ? new String[0] : cmd;
        this.workdir = workdir == null ? "" : workdir;
        this.env = env == null ? new String[0] : env;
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

    public String describe() {
        if (!hasCommand()) {
            return "镜像未声明启动命令";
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
        String workdir = "";
        for (String line : raw.split("\n", -1)) {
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
                default:
                    break;      // 未来加字段时老版本能容忍
            }
        }
        return new ImageConfig(entry.toArray(new String[0]), cmd.toArray(new String[0]),
                workdir, env.toArray(new String[0]));
    }

    /**
     * 从 registry 的 image config（{@code config} 段）取这四个字段。
     *
     * <p>要兼容两种历史写法：Entrypoint / Cmd 按规范是字符串数组，但很老的镜像
     * 会写成单个字符串（shell form）。字符串按「原样一个 argv 项」处理——
     * 拆成词反而是错的，那样会把 {@code sh -c "..."} 里的引号破坏掉。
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
                stringArray(cfg, "Env"));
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
