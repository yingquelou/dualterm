package dev.dualterm.cli;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import dev.dualterm.container.ContainerRuntime;
import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageImporter;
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
            return help();
        }
        String cmd = argv[0];
        String[] rest = new String[argv.length - 1];
        System.arraycopy(argv, 1, rest, 0, rest.length);

        try {
            switch (cmd) {
                case "version":
                case "--version":
                case "-v":
                    return version();
                case "info":
                    return info(ctx);
                case "images":
                case "image":
                    return images(ctx, rest);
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
                    return help();
                default:
                    return "docker: '" + cmd + "' 不是本内置 CLI 支持的命令。\n" + help();
            }
        } catch (Exception e) {
            return "docker: " + e.getMessage() + "\n";
        }
    }

    /* -------------------- 信息类 -------------------- */

    private static String version() {
        return "DualTerm 内置 docker CLI（PRoot 后端子集）\n"
                + " Version:   1.8\n"
                + " Runtime:   proot (fake root, filesystem isolation)\n"
                + " API:       1.41 (compatible subset)\n"
                + " 说明:      这不是真 dockerd，不支持 build/push/compose。\n";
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
        sb.append("Storage: ").append(Containers.humanSize(total)).append(" (镜像总占用)\n");
        sb.append("Runtime: proot (no root required, filesystem isolation)\n");
        sb.append("Active:  ").append(Containers.activeName(ctx)).append('\n');
        sb.append("Bind:    ").append(Volumes.list(ctx).size()).append(" 个全局目录");
        // 每个容器还会带上自己的专属绑定；不提一句会让人以为「我 docker run -v 的怎么没算」
        String active = Containers.activeName(ctx);
        if (Containers.find(ctx, active) != null) {
            sb.append("（当前容器 ").append(active).append(" 另有 ")
                    .append(Volumes.list(ctx, active).size()).append(" 个专属）");
        }
        sb.append('\n');
        return sb.toString();
    }

    private static String images(Context ctx, String[] args) {
        List<Containers.Image> list = Containers.images(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append(pad("REPOSITORY", 16)).append(pad("TAG", 10))
                .append(pad("IMAGE ID", 14)).append(pad("SIZE", 10)).append("CREATED\n");
        if (list.isEmpty()) {
            sb.append("（还没有镜像）\n");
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
            sb.append(all ? "（还没有容器，用 docker run 创建）\n" : "（没有运行中的容器，加 -a 看全部）\n");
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
            return "docker: 用法 docker run [--name NAME] [-v 宿主:容器] [-p 端口] "
                    + "[-e K=V] [-w 目录] IMAGE [命令…]\n";
        }
        if (name == null || name.isEmpty()) {
            name = Containers.suggestName(ctx);
        }
        for (String e : envs) {
            if (!StartConfig.validEnvLine(e)) {
                return "docker: -e 需要 KEY=VALUE 形式，收到：" + e + "\n";
            }
        }

        // 端口先校验再建容器：重映射在这里就拒掉，比建完再让人对着连不上的端口猜要好
        List<Ports.Mapping> mappings = new ArrayList<>();
        for (String spec : portSpecs) {
            Ports.Mapping m;
            try {
                m = Ports.parse(spec);
            } catch (IllegalArgumentException e) {
                return "docker: " + e.getMessage() + "\n";
            }
            if (!m.passthrough()) {
                return "docker: 本后端不做端口重映射（-p " + spec + "）。\n"
                        + "容器和手机共用同一个网络栈，只能同端口直通：改成 -p "
                        + m.container + ":" + m.container
                        + "，再让服务在容器里监听 0.0.0.0:" + m.container + "。\n";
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
                sb.append("绑定目录已记为：").append(spec)
                        .append("（仅 ").append(item.name).append("）\n");
            } catch (IOException e) {
                sb.append("提示: 绑定 ").append(spec).append(" 被跳过：")
                        .append(e.getMessage()).append('\n');
            }
        }
        String target = Containers.findImage(ctx, image) != null
                ? Containers.findImage(ctx, image).name : Containers.normalizeImage(image);
        sb.append(idOf(item.name)).append('\n');
        sb.append("已创建容器 ").append(item.name).append("（镜像 ").append(target).append("）\n");
        if (!mappings.isEmpty()) {
            Ports.save(ctx, item.name, mappings);
            sb.append(Ports.hint(mappings));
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
            sb.append("启动方式已记为：").append(startConfig.describe())
                    .append("（容器详情 → 启动配置 可改）\n");
        }
        if (!ignoredFlags.isEmpty()) {
            sb.append("提示: 这些参数本后端不支持，已忽略：")
                    .append(String.join(" ", ignoredFlags)).append('\n');
        }
        sb.append("进入容器：容器管理 → 启动并切换（控制台只管增删，不接管终端）\n");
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
            throw new IOException("宿主路径不存在或不是目录：" + host);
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
            return "docker: 用法 docker " + verb + " NAME\n";
        }
        String name = args[0];
        Containers.Item item = Containers.find(ctx, name);
        if (item == null) {
            return "docker: 没有这个容器：" + name + "\n";
        }
        if ("stop".equals(verb)) {
            return "docker: 容器的启停由终端会话决定，控制台改不了。\n"
                    + "       请在 容器管理 → " + name + " → 停止。\n";
        }
        return name + "\n启动 = 开一个该容器的终端：容器管理 → " + name + " → 启动并切换。\n";
    }

    private static String rm(Context ctx, String[] args) {
        List<String> names = new ArrayList<>();
        for (String a : args) {
            if (!a.startsWith("-")) {
                names.add(a);
            }
        }
        if (names.isEmpty()) {
            return "docker: 用法 docker rm [-f] NAME...\n";
        }
        StringBuilder sb = new StringBuilder();
        for (String name : names) {
            Containers.Item item = Containers.find(ctx, name);
            if (item == null) {
                sb.append("docker: 没有这个容器：").append(name).append('\n');
                continue;
            }
            // 守卫与多 tab 对齐：只有「该容器还有活会话」才拦（控制台掐不了别人的
            // tab，硬删会留下被 proot 占着的目录）；「活动容器但已停」允许删，
            // 删除后的活动容器落位由 Containers.remove 统一处理。
            if (item.isRunning()) {
                sb.append("docker: 容器 ").append(name)
                        .append(" 还有运行中的会话，先在 容器管理 → ").append(name)
                        .append(" → 停止，再删除\n");
                continue;
            }
            if (!Containers.remove(ctx, name)) {
                sb.append("docker: 删除容器 ").append(name).append(" 失败（目录被占用？）\n");
                continue;
            }
            sb.append(name).append('\n');
        }
        return sb.toString();
    }

    private static String rmi(Context ctx, String[] args) throws IOException {
        if (args.length == 0) {
            return "docker: 用法 docker rmi IMAGE\n";
        }
        Containers.removeImage(ctx, args[0]);
        return "已删除镜像 " + Containers.normalizeImage(args[0]) + "\n";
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
            return "docker: 用法 docker load -i 文件.tar[.gz] [镜像名]\n"
                    + "（不支持从 stdin 读：容器里管道输入过不来，请先落到文件）\n";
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
            return "docker: 用法 docker import 文件.tar[.gz] [名:标签]\n";
        }
        return doImport(ctx, path, refHint, false);
    }

    private static String doImport(Context ctx, String path, String refHint, boolean loadMode) {
        File file = resolveCliPath(ctx, path);
        if (file == null || !file.isFile()) {
            return "docker: 找不到文件：" + path
                    + "\n（容器里看到的路径要能对应到真实文件：/sdcard/... 需要存储权限，"
                    + "/root/... 是容器自己的 home）\n";
        }
        if (file.length() == 0) {
            return "docker: 文件是空的：" + path + "\n";
        }
        try {
            ImageImporter.Result r = ImageImporter.importArchive(ctx, file, refHint,
                    new ContainerRuntime.Progress() {
                        @Override
                        public void onProgress(String message) {
                            note(message);
                        }
                    });
            StringBuilder sb = new StringBuilder();
            sb.append("格式: ").append(r.format).append('\n');
            if (r.layers > 1) {
                sb.append("层数: ").append(r.layers).append('\n');
            }
            if (r.note != null) {
                sb.append(r.note).append('\n');
            }
            if (loadMode) {
                sb.append("Loaded image: ").append(r.ref).append('\n');
            } else {
                sb.append("sha256:").append(idOf(r.ref)).append('\n');
                sb.append("已导入镜像 ").append(r.ref).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return "docker: 导入失败：" + e.getMessage() + "\n";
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
            return "docker: 用法 docker pull 名[:标签]（如 alpine:3.21 / debian:12 / ghcr.io/owner/app:tag）\n";
        }
        try {
            // 写法归一化与 alpine/Hub 的分发都收在 Containers.pull，
            // 控制台与 UI 拉取对话框共用同一条路；进度回显到控制台，
            // 否则几十秒到几分钟的拉取只有一个「执行中…」
            ProgressSink sink = progressSink;
            String pulled = Containers.pull(ctx, args[0], sink == null ? null : sink::line);
            return "Pulled " + pulled + "\n";
        } catch (Exception e) {
            return "docker: pull 失败：" + e.getMessage() + "\n";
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
            return "镜像源设置\n"
                    + "  hub    " + (hub.isEmpty() ? "官方直连（registry-1.docker.io）" : hub) + "\n"
                    + "  alpine " + (alpine.isEmpty() ? "官方直连（dl-cdn.alpinelinux.org）" : alpine) + "\n"
                    + "\n"
                    + "设置：docker mirror hub docker.1ms.run\n"
                    + "恢复官方：docker mirror hub clear\n";
        }
        String which = args[0];
        if (!"hub".equals(which) && !"alpine".equals(which)) {
            return "docker: 用法 docker mirror [hub|alpine] [地址|clear]\n";
        }
        String current = "hub".equals(which) ? Containers.hubMirror(ctx) : Containers.alpineMirror(ctx);
        if (args.length == 1) {
            return "docker: " + which + " 当前 " + (current.isEmpty() ? "官方直连" : current)
                    + "\n用法 docker mirror " + which + " <地址|clear>\n";
        }
        try {
            String v = "hub".equals(which)
                    ? Containers.setHubMirror(ctx, args[1])
                    : Containers.setAlpineMirror(ctx, args[1]);
            return "mirror " + which + " → " + (v.isEmpty() ? "官方直连" : v) + "\n";
        } catch (Exception e) {
            return "docker: " + e.getMessage() + "\n";
        }
    }

    private static String help() {
        return "用法: docker COMMAND\n"
                + "\n"
                + "容器\n"
                + "  ps [-a]                  列出容器（-a 含已停止）\n"
                + "  run [--name N] [-v h:g] [-p 端口] [-e K=V] [-w 目录] IMAGE [命令…]\n"
                + "                           用镜像创建容器（进入：容器管理 → 启动并切换）；\n"
                + "                           -e / -w / 命令 记为该容器的启动配置，下次进入生效；\n"
                + "                           -v 宿主:容器 记为该容器的专属绑定（不动全局绑定）\n"
                + "  rm NAME                  删除容器（不动镜像）\n"
                + "  start / stop NAME        只给提示：启停在 容器管理 里做\n"
                + "\n"
                + "镜像\n"
                + "  images                   列出镜像\n"
                + "  pull 名[:标签]          拉镜像：alpine 版本走官方源（约 3MB），\n"
                + "                           其余匿名拉取（gzip 层，几十 MB 起）；\n"
                + "                           ghcr.io/owner/app 等公共 registry 可直连\n"
                + "  load -i FILE [名]        导入 docker save 的 tar（含层叠/whiteout）\n"
                + "  import FILE [名:标签]    导入 docker export 的扁平 rootfs tar\n"
                + "  rmi IMAGE                删除镜像（有容器在用时拒绝）\n"
                + "\n"
                + "其他\n"
                + "  mirror [hub|alpine] [地址|clear]\n"
                + "                           查看或设置拉取镜像源（国内网络直连 Hub 失败时换源）\n"
                + "  info / version / help\n"
                + "\n"
                + "说明: 这是 PRoot 容器，镜像只是模板，容器各自持有一份可写 rootfs；\n"
                + "      这些命令只在 App 的「容器管理控制台」里可用，容器内没有 docker 命令，\n"
                + "      所以不会和镜像自带的同名程序冲突。\n"
                + "      不支持 build / push / compose / 网络管理。\n"
                + "      -p 只收同端口直通（8080 或 8080:8080）：容器和手机共用网络栈，\n"
                + "      没有 NAT 可做映射；容器内监听 0.0.0.0:8080，手机即可访问 127.0.0.1:8080。\n"
                + "      导入的镜像架构必须与设备一致（如 arm64-v8a）。\n";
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
            byte[] d = md.digest(name.getBytes("UTF-8"));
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
            String hex = Long.toHexString(h);
            while (hex.length() < 12) {
                hex = "0" + hex;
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
