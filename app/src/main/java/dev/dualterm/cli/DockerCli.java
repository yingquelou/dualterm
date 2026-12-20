package dev.dualterm.cli;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import dev.dualterm.R;
import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageImporter;
import dev.dualterm.container.ImageTasks;
import dev.dualterm.container.Ports;
import dev.dualterm.container.StartConfig;
import dev.dualterm.container.Volumes;

/**
 * 内置 docker CLI 的一个子集，只做「容器 / 镜像管理」这件事。
 *
 * 唯一入口是 App 内的管理控制台（ConsoleActivity）：命令由 App 自己解析执行，
 * 容器里既没有 docker 脚本也没有任何桩，所以不会跟镜像自带的命令重名、也不会被
 * apk add / 手工改动顶掉。
 *
 * 不支持的东西（明确说清楚，避免误导）：
 *   build / commit / push / 网络管理 / compose —— 这些需要真 dockerd。
 *   这里管的是 PRoot 容器：每个容器是一份独立的 rootfs 副本，镜像只是模板。
 */
public final class DockerCli {

    private DockerCli() {
    }

    /* -------------------- 入口 -------------------- */

    public static String handle(Context ctx, String[] argv) {
        if (argv.length == 0) {
            return help(ctx);
        }
        String cmd = argv[0];
        String[] rest = new String[argv.length - 1];
        System.arraycopy(argv, 1, rest, 0, rest.length);

        try {
            switch (cmd) {
                case "version":
                case "--version":
                case "-v":
                    return version(ctx);
                case "info":
                    return info(ctx);
                case "images":
                case "image":
                    return images(ctx);
                case "ps":
                    return ps(ctx, rest);
                case "run":
                    return run(ctx, rest);
                case "start":
                    return lifecycle(ctx, "start", rest);
                case "stop":
                    return lifecycle(ctx, "stop", rest);
                case "rm":
                case "remove":
                    return rm(ctx, rest);
                case "rmi":
                    return rmi(ctx, rest);
                case "pull":
                    return pull(ctx, rest);
                case "load":
                    return load(ctx, rest);
                case "import":
                    return importCmd(ctx, rest);
                case "mirror":
                    return mirror(ctx, rest);
                case "help":
                case "--help":
                    return help(ctx);
                default:
                    return ctx.getString(R.string.cli_unknown_cmd, cmd, help(ctx));
            }
        } catch (Exception e) {
            return ctx.getString(R.string.cli_err_prefix,
                    dev.dualterm.util.ResException.describe(ctx, e));
        }
    }

    /* -------------------- 信息类 -------------------- */

    private static String version(Context ctx) {
        return ctx.getString(R.string.cli_version);
    }

    /** 镜像大小：先读缓存（导入时已算好），缺失才递归统计。本类在容器线程里跑，可以现算。 */
    private static long sizeOf(Context ctx, Containers.Image img) {
        long cached = Containers.cachedImageSize(ctx, img.name);
        return cached < 0 ? img.size() : cached;
    }

    private static String info(Context ctx) {
        List<Containers.Item> items = Containers.items(ctx);
        int running = Containers.runningItems(ctx).size();
        List<Containers.Image> images = Containers.images(ctx);
        long total = 0;
        for (Containers.Image img : images) {
            total += sizeOf(ctx, img);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("Containers: ").append(items.size()).append('\n');
        sb.append(" Running: ").append(running).append('\n');
        sb.append(" Paused: 0\n");
        sb.append(" Stopped: ").append(items.size() - running).append('\n');
        sb.append("Images: ").append(images.size()).append('\n');
        sb.append("Storage: ").append(
                ctx.getString(R.string.cli_info_storage, Containers.humanSize(total))).append('\n');
        sb.append("Runtime: proot (no root required, filesystem isolation)\n");
        sb.append("Active:  ").append(Containers.activeName(ctx)).append('\n');
        sb.append("Bind:    ").append(
                ctx.getString(R.string.cli_info_bind, Volumes.list(ctx).size()));
        // 每个容器还会带上自己的专属绑定；不提一句会让人以为「我 docker run -v 的怎么没算」
        String active = Containers.activeName(ctx);
        if (Containers.find(ctx, active) != null) {
            sb.append(ctx.getString(R.string.cli_info_active_extra, active,
                    Volumes.list(ctx, active).size()));
        }
        sb.append('\n');
        return sb.toString();
    }

    private static String images(Context ctx) {
        List<Containers.Image> list = Containers.images(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append(pad("REPOSITORY", 16)).append(pad("TAG", 10))
                .append(pad("IMAGE ID", 14)).append(pad("SIZE", 10)).append("CREATED\n");
        if (list.isEmpty()) {
            sb.append(ctx.getString(R.string.cli_images_empty));
            return sb.toString();
        }
        for (Containers.Image img : list) {
            String[] name = splitRef(img.name);
            sb.append(pad(name[0], 16)).append(pad(name[1], 10))
                    .append(pad(idOf(img.name), 14))
                    .append(pad(Containers.humanSize(sizeOf(ctx, img)), 10))
                    .append(ago(img.createdAt)).append('\n');
        }
        return sb.toString();
    }

    private static String ps(Context ctx, String[] args) {
        boolean all = false;
        for (String a : args) {
            if ("-a".equals(a) || "--all".equals(a)) {
                all = true;
                break;
            }
        }
        List<Containers.Item> items = Containers.items(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append(pad("CONTAINER ID", 14)).append(pad("IMAGE", 16))
                .append(pad("NAME", 14)).append(pad("STATUS", 16)).append("CREATED\n");
        boolean any = false;
        for (Containers.Item item : items) {
            boolean running = item.isRunning();
            if (!all && !running) {
                continue;
            }
            any = true;
            sb.append(pad(idOf(item.name), 14))
                    .append(pad(item.image, 16))
                    .append(pad(item.name, 14))
                    .append(pad(running ? "Up (this session)" : "Exited", 16))
                    .append(ago(item.createdAt)).append('\n');
        }
        if (!any) {
            sb.append(ctx.getString(all
                    ? R.string.cli_ps_empty_all : R.string.cli_ps_empty_running));
        }
        return sb.toString();
    }

    /* -------------------- 生命周期 -------------------- */

    private static String run(Context ctx, String[] args) throws IOException {
        String name = null;
        String image = null;
        String workdir = "";
        List<String> cmd = new ArrayList<>();
        List<String> envs = new ArrayList<>();
        List<String> portSpecs = new ArrayList<>();
        List<String> volumeSpecs = new ArrayList<>();
        List<String> ignoredFlags = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--name=")) {
                name = a.substring("--name=".length());
            } else if ("--name".equals(a) && i + 1 < args.length) {
                name = args[++i];
            } else if ("-v".equals(a) || "--volume".equals(a)) {
                if (i + 1 < args.length) {
                    volumeSpecs.add(args[++i]);
                }
            } else if (a.startsWith("--volume=")) {
                volumeSpecs.add(a.substring("--volume=".length()));
            } else if (a.startsWith("-v") && a.length() > 2) {
                volumeSpecs.add(a.substring(2));
            } else if ("-p".equals(a) || "--publish".equals(a)) {
                if (i + 1 < args.length) {
                    portSpecs.add(args[++i]);
                }
            } else if (a.startsWith("--publish=")) {
                portSpecs.add(a.substring("--publish=".length()));
            } else if (a.startsWith("-p") && a.length() > 2) {
                portSpecs.add(a.substring(2));
            } else if ("-e".equals(a) || "--env".equals(a)) {
                if (i + 1 < args.length) {
                    envs.add(args[++i]);
                }
            } else if (a.startsWith("--env=")) {
                envs.add(a.substring("--env=".length()));
            } else if (a.startsWith("-e") && a.length() > 2) {
                envs.add(a.substring(2));
            } else if ("-w".equals(a) || "--workdir".equals(a)) {
                if (i + 1 < args.length) {
                    workdir = args[++i];
                }
            } else if (a.startsWith("--workdir=")) {
                workdir = a.substring("--workdir=".length());
            } else if (a.startsWith("-")) {
                // -it / -d / --rm / -e / -w 等：本后端无对应概念，忽略但明确告知
                ignoredFlags.add(a);
            } else if (image == null) {
                image = a;
            } else {
                cmd.add(a);
            }
        }
        if (image == null) {
            return ctx.getString(R.string.cli_run_usage);
        }
        if (name == null || name.isEmpty()) {
            name = Containers.suggestName(ctx);
        }
        for (String e : envs) {
            if (!StartConfig.validEnvLine(e)) {
                return ctx.getString(R.string.cli_env_need_kv, e);
            }
        }

        // 端口先校验再建容器：重映射在这里就拒掉，比建完再让人对着连不上的端口猜要好
        List<Ports.Mapping> mappings = new ArrayList<>();
        for (String spec : portSpecs) {
            Ports.Mapping m;
            try {
                m = Ports.parse(spec);
            } catch (IllegalArgumentException e) {
                return ctx.getString(R.string.cli_err_prefix,
                        ctx.getString(((Ports.BadPortException) e).messageRes,
                                ((Ports.BadPortException) e).args));
            }
            if (!m.passthrough()) {
                return ctx.getString(R.string.cli_no_remap, spec, m.container);
            }
            mappings.add(m);
        }

        Containers.Item item = Containers.create(ctx, name, image);
        StringBuilder sb = new StringBuilder();

        // docker run -v 是「这个容器的挂载」，不是全局配置——写进该容器的专属绑定，
        // 别去污染所有容器都吃的全局列表（这是 per-container 绑定存在的原因之一）
        for (String spec : volumeSpecs) {
            try {
                addVolume(ctx, item.name, spec);
                sb.append(ctx.getString(R.string.cli_volume_recorded, spec, item.name));
            } catch (IOException e) {
                sb.append(ctx.getString(R.string.cli_volume_skipped, spec,
                        e.getMessage())).append('\n');
            }
        }
        Containers.Image found = Containers.findImage(ctx, image);
        String target = found != null ? found.name : Containers.normalizeImage(image);
        sb.append(idOf(item.name)).append('\n');
        sb.append(ctx.getString(R.string.cli_created, item.name, target));
        if (!mappings.isEmpty()) {
            Ports.save(ctx, item.name, mappings);
            sb.append(Ports.hint(ctx, mappings));
        }
        // 一次性命令在本后端无处执行（容器不是常驻进程，进入的是终端会话），
        // 但把它丢掉太浪费：存成该容器的「自定义命令」，以后每次进入就执行它，
        // 语义与 docker run IMAGE cmd 最接近的那一层就保住了
        StartConfig startConfig = new StartConfig(
                cmd.isEmpty() ? StartConfig.MODE_SHELL : StartConfig.MODE_CUSTOM,
                workdir,
                cmd.isEmpty() ? "" : shellJoin(cmd),
                StartConfig.parseEnvBlock(String.join("\n", envs)));
        Containers.setStartConfig(ctx, item.name, startConfig);
        if (!startConfig.isDefault()) {
            sb.append(ctx.getString(R.string.cli_start_mode_saved))
                    .append(startConfig.describe(ctx.getResources()))
                    .append(ctx.getString(R.string.cli_start_mode_hint));
        }
        if (!ignoredFlags.isEmpty()) {
            sb.append(ctx.getString(R.string.cli_ignored_flags,
                    String.join(" ", ignoredFlags)));
        }
        sb.append(ctx.getString(R.string.cli_enter_hint));
        return sb.toString();
    }

    /**
     * 把 {@code docker run IMAGE a b c} 的位置参数拼回一条 shell 命令行。
     *
     * <p>存成一条命令行（而不是 argv 数组）是因为启动时走的是 {@code sh -lc}，
     * 用户可以在详情页里继续编辑它。代价是要自己补引号：带空格或特殊字符的参数
     * 不加引号，重放时就会被 sh 拆成两段。
     */
    private static String shellJoin(List<String> args) {
        StringBuilder sb = new StringBuilder();
        for (String a : args) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            boolean safe = !a.isEmpty();
            for (int i = 0; i < a.length() && safe; i++) {
                char c = a.charAt(i);
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || "_@%+=:,./-".indexOf(c) >= 0;
                if (!ok) {
                    safe = false;
                }
            }
            if (safe) {
                sb.append(a);
            } else {
                sb.append('\'').append(a.replace("'", "'\\''")).append('\'');
            }
        }
        return sb.toString();
    }

    /** 给某个容器加一条专属绑定（同宿主路径同目标只留一条）。 */
    private static void addVolume(Context ctx, String container, String spec) throws IOException {
        int bar = spec.indexOf(':');
        String host = bar < 0 ? spec : spec.substring(0, bar);
        String guest = bar < 0 ? "" : spec.substring(bar + 1);
        if (!new File(host).isDirectory()) {
            throw new IOException(ctx.getString(R.string.cli_vol_host_missing, host));
        }
        for (String[] v : Volumes.list(ctx, container)) {
            if (v[0].equals(host) && (v[1] == null ? "" : v[1]).equals(guest)) {
                return;
            }
        }
        Volumes.add(ctx, container, host, guest);
    }

    /**
     * start / stop 在本后端里没有独立含义：「运行」就是一个该容器的终端会话，
     * 会话只能由 UI 开、由 UI 关。控制台不越界去动终端，否则就得反过来和 UI 同步状态。
     */
    private static String lifecycle(Context ctx, String verb, String[] args) {
        if (args.length == 0) {
            return ctx.getString(R.string.cli_usage_start_stop, verb);
        }
        String name = args[0];
        Containers.Item item = Containers.find(ctx, name);
        if (item == null) {
            return ctx.getString(R.string.cli_no_container, name);
        }
        if ("stop".equals(verb)) {
            return ctx.getString(R.string.cli_stop_ui_only, name);
        }
        return ctx.getString(R.string.cli_start_ui_hint, name);
    }

    private static String rm(Context ctx, String[] args) {
        List<String> names = new ArrayList<>();
        for (String a : args) {
            if (!a.startsWith("-")) {
                names.add(a);
            }
        }
        if (names.isEmpty()) {
            return ctx.getString(R.string.cli_usage_rm);
        }
        StringBuilder sb = new StringBuilder();
        for (String name : names) {
            Containers.Item item = Containers.find(ctx, name);
            if (item == null) {
                sb.append(ctx.getString(R.string.cli_no_container, name));
                continue;
            }
            // 守卫与多 tab 对齐：只有「该容器还有活会话」才拦（控制台掐不了别人的
            // tab，硬删会留下被 proot 占着的目录）；「活动容器但已停」允许删，
            // 删除后的活动容器落位由 Containers.remove 统一处理。
            if (item.isRunning()) {
                sb.append(ctx.getString(R.string.cli_rm_busy, name));
                continue;
            }
            if (!Containers.remove(ctx, name)) {
                sb.append(ctx.getString(R.string.cli_rm_failed, name));
                continue;
            }
            sb.append(name).append('\n');
        }
        return sb.toString();
    }

    private static String rmi(Context ctx, String[] args) throws IOException {
        if (args.length == 0) {
            return ctx.getString(R.string.cli_usage_rmi);
        }
        Containers.removeImage(ctx, args[0]);
        return ctx.getString(R.string.cli_image_deleted, Containers.normalizeImage(args[0]));
    }

    /* -------------------- 导入归档 -------------------- */

    /**
     * docker load -i x.tar：读 docker save 出来的层叠包（也认 containerd/podman 的 OCI 布局）。
     * 镜像名默认取 manifest 里的 RepoTags，可以用第二个参数覆盖。
     */
    private static String load(Context ctx, String[] args) {
        String path = null;
        String refHint = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if ("-i".equals(a) || "--input".equals(a)) {
                if (i + 1 < args.length) {
                    path = args[++i];
                }
            } else if (a.startsWith("--input=")) {
                path = a.substring("--input=".length());
            } else if (!a.startsWith("-")) {
                if (path == null) {
                    path = a;
                } else if (refHint == null) {
                    refHint = a;
                }
            }
        }
        if (path == null) {
            return ctx.getString(R.string.cli_usage_load);
        }
        return doImport(ctx, path, refHint, true);
    }

    /**
     * docker import x.tar [名:标签]：读 docker export 出来的扁平 rootfs tar。
     * 也顺手兼容 docker save 的包（自动识别，不去严格区分）。
     */
    private static String importCmd(Context ctx, String[] args) {
        String path = null;
        String refHint = null;
        for (String a : args) {
            if (a.startsWith("-")) {
                continue; // -c/-m 之类的元数据选项本后端不落地
            }
            if (path == null) {
                path = a;
            } else if (refHint == null) {
                refHint = a;
            }
        }
        if (path == null) {
            return ctx.getString(R.string.cli_usage_import);
        }
        return doImport(ctx, path, refHint, false);
    }

    private static String doImport(Context ctx, String path, String refHint, boolean loadMode) {
        File file = resolveCliPath(ctx, path);
        if (file == null || !file.isFile()) {
            return ctx.getString(R.string.cli_file_missing, path);
        }
        if (file.length() == 0) {
            return ctx.getString(R.string.cli_file_empty, path);
        }
        try {
            ImageTasks.Outcome out = ImageTasks.get(ctx).runBlocking(
                    ImageTasks.Request.importArchive(file, refHint),
                    DockerCli::note);
            if (out.busy) {
                return out.message;
            }
            if (out.phase == ImageTasks.Phase.CANCELLED) {
                return ctx.getString(R.string.task_cancelled);
            }
            if (out.phase != ImageTasks.Phase.DONE || out.result == null) {
                return ctx.getString(R.string.cli_import_failed, out.message);
            }
            ImageImporter.Result r = out.result;
            StringBuilder sb = new StringBuilder();
            sb.append(ctx.getString(R.string.cli_import_format, r.format));
            if (r.layers > 1) {
                sb.append(ctx.getString(R.string.cli_import_layers, r.layers));
            }
            if (r.note != null) {
                sb.append(r.note).append('\n');
            }
            if (loadMode) {
                sb.append("Loaded image: ").append(r.ref).append('\n');
            } else {
                sb.append("sha256:").append(idOf(r.ref)).append('\n');
                sb.append(ctx.getString(R.string.cli_import_done, r.ref));
            }
            return sb.toString();
        } catch (Exception e) {
            return ctx.getString(R.string.cli_import_failed,
                    dev.dualterm.util.ResException.describe(ctx, e));
        }
    }

    /**
     * 把容器里看到的路径翻成 App 进程能打开的路径：
     * 先按字面找（/sdcard 这类宿主绑定），再按容器的 home、rootfs 兜底。
     */
    private static File resolveCliPath(Context ctx, String path) {
        File direct = new File(path);
        if (direct.isFile()) {
            return direct;
        }
        Containers.Item item = Containers.find(ctx, Containers.activeName(ctx));
        if (item == null) {
            return null;
        }
        String p = path.startsWith("/") ? path : "/" + path;
        if (p.equals("/root") || p.startsWith("/root/")) {
            File home = item.home(ctx);
            File f = new File(home, p.length() <= 6 ? "" : p.substring(6));
            if (f.isFile()) {
                return f;
            }
        }
        File inRootfs = new File(item.rootfs(ctx), p.substring(1));
        if (inRootfs.isFile()) {
            return inRootfs;
        }
        return null;
    }

    /* -------------------- 进度回显 -------------------- */

    /** 长任务（导入镜像）的进度回调，控制台把它直接追加到输出里。 */
    public interface ProgressSink {
        void line(String message);
    }

    private static volatile ProgressSink progressSink;

    public static void setProgressSink(ProgressSink sink) {
        progressSink = sink;
    }

    private static void note(String message) {
        ProgressSink sink = progressSink;
        if (sink == null || message == null) {
            return;
        }
        try {
            sink.line(message);
        } catch (Throwable ignored) {
            // 进度丢一两条不影响结果
        }
    }

    private static String pull(Context ctx, String[] args) {
        if (args.length == 0) {
            return ctx.getString(R.string.cli_usage_pull);
        }
        try {
            // 写法归一化与 alpine/Hub 的分发都收在 Containers.pull，控制台与 UI
            // 拉取对话框共用同一条路；进度回显到控制台，否则几十秒到几分钟的
            // 拉取只有一个「执行中…」。
            ProgressSink sink = progressSink;
            ImageTasks.Outcome out = ImageTasks.get(ctx).runBlocking(
                    ImageTasks.Request.pull(args[0]),
                    sink == null ? null : sink::line);
            if (out.busy) {
                return out.message;
            }
            if (out.phase == ImageTasks.Phase.DONE) {
                return ctx.getString(R.string.cli_pulled, out.ref);
            }
            if (out.phase == ImageTasks.Phase.CANCELLED) {
                return ctx.getString(R.string.task_cancelled);
            }
            return ctx.getString(R.string.cli_pull_failed, out.message);
        } catch (Exception e) {
            return ctx.getString(R.string.cli_pull_failed,
                    dev.dualterm.util.ResException.describe(ctx, e));
        }
    }

    /**
     * 换源设置。docker mirror 看现状；
     * docker mirror hub|alpine <地址> 设源；地址传 clear 恢复官方直连。
     */
    private static String mirror(Context ctx, String[] args) {
        if (args.length == 0) {
            String hub = Containers.hubMirror(ctx);
            String alpine = Containers.alpineMirror(ctx);
            return ctx.getString(R.string.cli_mirror_show,
                    hub.isEmpty() ? ctx.getString(R.string.cli_mirror_official_hub) : hub,
                    alpine.isEmpty() ? ctx.getString(R.string.cli_mirror_official_alpine) : alpine);
        }
        String which = args[0];
        if (!"hub".equals(which) && !"alpine".equals(which)) {
            return ctx.getString(R.string.cli_usage_mirror);
        }
        String current = "hub".equals(which) ? Containers.hubMirror(ctx) : Containers.alpineMirror(ctx);
        String direct = ctx.getString(R.string.cli_mirror_direct);
        if (args.length == 1) {
            return ctx.getString(R.string.cli_mirror_current, which,
                    current.isEmpty() ? direct : current);
        }
        try {
            String v = "hub".equals(which)
                    ? Containers.setHubMirror(ctx, args[1])
                    : Containers.setAlpineMirror(ctx, args[1]);
            return ctx.getString(R.string.cli_mirror_set, which, v.isEmpty() ? direct : v);
        } catch (Exception e) {
            return ctx.getString(R.string.cli_err_prefix,
                    dev.dualterm.util.ResException.describe(ctx, e));
        }
    }

    private static String help(Context ctx) {
        return ctx.getString(R.string.cli_help);
    }

    /* -------------------- 小工具 -------------------- */

    private static String[] splitRef(String ref) {
        int i = ref.lastIndexOf(':');
        if (i < 0) {
            return new String[]{ref, "latest"};
        }
        return new String[]{ref.substring(0, i), ref.substring(i + 1)};
    }

    /** 稳定的短 ID：容器名 / 镜像名 hash 前 12 位。 */
    private static String idOf(String name) {
        // 不能用 Long.toHexString 截前 12 位：长度只有 16，取高位会把差异（往往落在低位）
        // 直接裁掉——alpine:3.20 和 alpine:3.24 因此算出同一个 ID。
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(name.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                sb.append(Character.forDigit((d[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(d[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            long h = 1125899906842597L;
            for (int i = 0; i < name.length(); i++) {
                h = 31 * h + name.charAt(i);
            }
            StringBuilder hex = new StringBuilder(Long.toHexString(h));
            while (hex.length() < 12) {
                hex.insert(0, '0');
            }
            return hex.substring(hex.length() - 12);
        }
    }

    private static String pad(String s, int width) {
        StringBuilder sb = new StringBuilder(s == null ? "" : s);
        while (sb.length() < width) {
            sb.append(' ');
        }
        return sb.toString();
    }

    private static String ago(long epochSeconds) {
        if (epochSeconds <= 0) {
            return "-";
        }
        long diff = System.currentTimeMillis() / 1000 - epochSeconds;
        if (diff < 60) {
            return "just now";
        }
        if (diff < 3600) {
            return (diff / 60) + " minutes ago";
        }
        if (diff < 86400) {
            return (diff / 3600) + " hours ago";
        }
        return String.format(Locale.US, "%d days ago", diff / 86400);
    }

}
