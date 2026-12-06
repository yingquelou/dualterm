import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageConfig;
import dev.dualterm.container.LaunchCommand;
import dev.dualterm.container.RootfsSwap;
import dev.dualterm.container.StartConfig;
import dev.dualterm.container.Tz;
import dev.dualterm.container.Volumes;
import dev.dualterm.util.PasteSanitize;
import dev.dualterm.util.PendingRestart;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

/**
 * 容器启动配置与时区的回归测试（桌面 JVM，只测纯逻辑不碰 Context）。
 *
 * <p>这几段逻辑错了的表现都很间接：容器是能起来的，但环境变量顺序不对、工作目录
 * 落回 /root、命令没被执行、date 差 8 小时——在真机上排查一轮要几分钟。放在这里
 * 一个断言就钉住了。
 */
public class CfgTest {

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) throws Exception {
        testSerialize();
        testEnvValidation();
        testLaunchShell();
        testLaunchCustom();
        testLaunchImage();
        testEnvOrder();
        testTz();
        testImageConfigRoundTrip();
        testPasteEntry();
        testVolumeMerge();
        testRootfsSwap();
        testPendingRestart();

        System.out.println("----");
        System.out.println(pass + " PASS, " + fail + " FAIL");
        if (fail > 0) {
            System.exit(1);
        }
    }

    /* -------------------- StartConfig 存取 -------------------- */

    static void testSerialize() {
        StartConfig c = new StartConfig(StartConfig.MODE_CUSTOM, "/root/app",
                "cd /root/app && ./run.sh \"$HOME\"\nwith newline\tand tab",
                new String[]{"A=1", "B=two words"});
        StartConfig back = StartConfig.parse(c.serialize());
        eq("mode 往返", StartConfig.MODE_CUSTOM, back.mode);
        eq("workdir 往返", "/root/app", back.workdir);
        eq("cmd 往返（引号/换行/制表）", c.cmd, back.cmd);
        eq("env 条数", 2, back.env.length);
        eq("env 内容", "B=two words", back.env[1]);

        // 空串 / 损坏数据一律回落默认：启动配置坏了不该让容器起不来
        ok("空串 → 默认", StartConfig.parse("").isDefault());
        ok("垃圾 → 默认", StartConfig.parse("不是配置\n随便什么").isDefault());
        ok("未知 mode → 默认", StartConfig.parse("9\ta\tb").mode == StartConfig.MODE_SHELL);

        // 默认形态序列化后还能还原成默认
        ok("默认往返仍是默认", StartConfig.parse(StartConfig.DEFAULT.serialize()).isDefault());

        eq("模式名映射", dev.dualterm.R.string.startcfg_custom,
                StartConfig.modeNameRes(StartConfig.MODE_CUSTOM));
        eq("镜像模式名映射", dev.dualterm.R.string.startcfg_image_name,
                StartConfig.modeNameRes(StartConfig.MODE_IMAGE));
    }

    static void testEnvValidation() {
        eq("合法多行", null, StartConfig.validateEnv("A=1\n# 注释\n\nB=2"));
        ok("缺少等号被拒", StartConfig.validateEnv("NOVALUE") != null);
        ok("数字开头被拒", StartConfig.validateEnv("1A=1") != null);
        ok("含空格被拒", StartConfig.validateEnv("A B=1") != null);
        eq("注释与空行被跳过", 2, StartConfig.parseEnvBlock("A=1\n#x\n\nB=2").length);
        ok("等号在值里允许", StartConfig.validEnvLine("A=b=c"));
        ok("空值允许", StartConfig.validEnvLine("A="));
    }

    /* -------------------- 启动命令组装 -------------------- */

    private static final String[] BASE = {
            "HOME=/root", "SHELL=/bin/sh", "PATH=/usr/bin:/bin", "TERM=xterm-256color",
    };

    static void testLaunchShell() {
        LaunchCommand.Plan p = LaunchCommand.build(BASE, StartConfig.DEFAULT,
                ImageConfig.EMPTY, "/bin/sh");
        eq("shell 工作目录", "/root", p.workdir);
        eq("shell 命令", "/bin/sh -l", String.join(" ", p.command));
        eq("shell 环境变量条数", BASE.length, p.env.length);
    }

    static void testLaunchCustom() {
        StartConfig c = new StartConfig(StartConfig.MODE_CUSTOM, "/srv", "echo hi", null);
        LaunchCommand.Plan p = LaunchCommand.build(BASE, c, ImageConfig.EMPTY, "/bin/bash");
        eq("自定义工作目录", "/srv", p.workdir);
        eq("自定义命令走登录 shell -lc", "/bin/bash -lc echo hi",
                String.join(" ", p.command));
        // 相对路径当 /root 处理：-w 相对谁解析完全不可预期
        p = LaunchCommand.build(BASE, new StartConfig(StartConfig.MODE_CUSTOM, "srv", "x", null),
                ImageConfig.EMPTY, "/bin/sh");
        eq("相对工作目录回落 /root", "/root", p.workdir);
        // 自定义命令为空 → 退回登录 shell，而不是执行一个空命令
        p = LaunchCommand.build(BASE, new StartConfig(StartConfig.MODE_CUSTOM, "", "", null),
                ImageConfig.EMPTY, "/bin/sh");
        eq("空命令回落登录 shell", "/bin/sh -l", String.join(" ", p.command));
    }

    static void testLaunchImage() {
        ImageConfig nginx = new ImageConfig(new String[]{"/docker-entrypoint.sh"},
                new String[]{"nginx", "-g", "daemon off;"}, "/usr/share/nginx", null);
        LaunchCommand.Plan p = LaunchCommand.build(BASE,
                new StartConfig(StartConfig.MODE_IMAGE, "", "", null), nginx, "/bin/sh");
        eq("镜像 ENTRYPOINT+CMD", "/docker-entrypoint.sh nginx -g daemon off;",
                String.join(" ", p.command));
        eq("镜像 WorkingDir", "/usr/share/nginx", p.workdir);

        // 镜像没有 WorkingDir：回落 /root（那是唯一保证存在的绑定目录）
        ImageConfig noWd = new ImageConfig(null, new String[]{"/bin/sh"}, "", null);
        p = LaunchCommand.build(BASE, new StartConfig(StartConfig.MODE_IMAGE, "", "", null),
                noWd, "/bin/sh");
        eq("无 WorkingDir 回落", "/root", p.workdir);

        // 镜像什么都没声明：按登录 shell 起，别让容器打不开
        p = LaunchCommand.build(BASE, new StartConfig(StartConfig.MODE_IMAGE, "", "", null),
                ImageConfig.EMPTY, "/bin/sh");
        eq("无命令回落登录 shell", "/bin/sh -l", String.join(" ", p.command));

        // 用户指定的工作目录优先于镜像声明
        p = LaunchCommand.build(BASE,
                new StartConfig(StartConfig.MODE_IMAGE, "/data", "", null), nginx, "/bin/sh");
        eq("用户 workdir 优先", "/data", p.workdir);
    }

    static void testEnvOrder() {
        ImageConfig img = new ImageConfig(null, new String[]{"/bin/sh"}, "",
                new String[]{"PATH=/opt/bin", "IMAGE_ONLY=1"});
        StartConfig c = new StartConfig(StartConfig.MODE_IMAGE, "", "",
                new String[]{"USER_ONLY=1", "PATH=/custom"});
        LaunchCommand.Plan p = LaunchCommand.build(BASE, c, img, "/bin/sh");
        String all = String.join("\n", p.env);
        ok("镜像 env 在最前", all.startsWith("PATH=/opt/bin"));
        ok("固定 env 覆盖镜像 PATH",
                all.contains("PATH=/usr/bin:/bin"));
        ok("用户 env 在最后", all.endsWith("PATH=/custom"));
        ok("镜像独有变量保留", all.contains("IMAGE_ONLY=1"));

        // 登录 shell 模式不注入镜像 env：否则 PATH 会被镜像里的写法盖掉
        p = LaunchCommand.build(BASE, StartConfig.DEFAULT, img, "/bin/sh");
        ok("shell 模式不带镜像 env", !String.join("\n", p.env).contains("IMAGE_ONLY=1"));
    }

    /* -------------------- 时区 -------------------- */

    static void testTz() throws Exception {
        TimeZone shanghai = TimeZone.getTimeZone("Asia/Shanghai");
        eq("东八区 POSIX 反号且区名带尖括号", "<UTC+8>-8", Tz.posix(shanghai, System.currentTimeMillis()));

        TimeZone utc = TimeZone.getTimeZone("UTC");
        eq("UTC", "UTC", Tz.posix(utc, System.currentTimeMillis()));

        TimeZone kolkata = TimeZone.getTimeZone("Asia/Kolkata");
        eq("半小时时区", "<UTC+5:30>-5:30", Tz.posix(kolkata, System.currentTimeMillis()));

        TimeZone newYork = TimeZone.getTimeZone("America/New_York");
        String posix = Tz.posix(newYork, System.currentTimeMillis());
        ok("西半球是加号：" + posix, posix.startsWith("<UTC-") && posix.endsWith("+5"));

        // 有 tzdata 时用区名（能表达夏令时），没有就回落固定偏移
        File tmp = new File(System.getProperty("java.io.tmpdir"),
                "dt-tz-" + System.nanoTime());
        eq("无 tzdata → 固定偏移", "<UTC+8>-8", Tz.forContainer(tmp, shanghai,
                System.currentTimeMillis()));
        File zone = new File(tmp, "usr/share/zoneinfo/Asia/Shanghai");
        ok("建 zoneinfo 目录", zone.getParentFile().mkdirs());
        try {
            ok("建 zoneinfo 文件", zone.createNewFile());
            eq("有 tzdata → 区名", "Asia/Shanghai", Tz.forContainer(tmp, shanghai,
                    System.currentTimeMillis()));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            zone.delete();
            //noinspection ResultOfMethodCallIgnored
            zone.getParentFile().delete();
            //noinspection ResultOfMethodCallIgnored
            zone.getParentFile().getParentFile().delete();
            //noinspection ResultOfMethodCallIgnored
            zone.getParentFile().getParentFile().getParentFile().delete();
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /* -------------------- 镜像启动字段 -------------------- */

    static void testImageConfigRoundTrip() {
        ImageConfig c = new ImageConfig(new String[]{"/entry.sh"}, new String[]{"a b", "c"},
                "/work", new String[]{"K=V"});
        ImageConfig back = ImageConfig.parse(c.serialize());
        eq("entrypoint", "/entry.sh", back.entrypoint[0]);
        eq("cmd 含空格", "a b", back.cmd[0]);
        eq("workdir", "/work", back.workdir);
        eq("env", "K=V", back.env[0]);
        ok("空文件 → EMPTY", !ImageConfig.parse("").hasCommand());
        ok("未知行被忽略", ImageConfig.parse("future\tx").cmd.length == 0);

        ImageConfig shellForm = new ImageConfig(null, new String[]{"/bin/sh -c echo hi"}, "", null);
        eq("shell form 不拆词", "/bin/sh -c echo hi",
                String.join(" ", shellForm.command()));

        // 元信息三项（LABEL / 端口 / 用户）：只展示不执行，但必须能往返——
        // 丢了就是属性页上整段消失，用户无处查镜像来源
        ImageConfig meta = new ImageConfig(null, null, "", null,
                new String[]{"org.opencontainers.image.version=1.27.4", "a=b=c"},
                new String[]{"80/tcp", "443/tcp"}, "nginx");
        ImageConfig metaBack = ImageConfig.parse(meta.serialize());
        eq("label 条数", 2, metaBack.labels.length);
        eq("label 值里带等号", "a=b=c", metaBack.labels[1]);
        eq("端口", "443/tcp", metaBack.exposed[1]);
        eq("声明用户", "nginx", metaBack.user);
        ImageConfig noMeta = ImageConfig.parse(new ImageConfig(null, null, "", null)
                .serialize());
        eq("没声明时为空", 0, noMeta.labels.length + noMeta.exposed.length);
        ok("没声明用户为空", noMeta.user.isEmpty());

        // CRLF 的文件：\r 粘在 entrypoint 尾巴上会让容器起不来（报 No such file），
        // 而报错完全看不出是行尾符——解析时就得吃掉
        ImageConfig crlf = ImageConfig.parse(
                "entrypoint\t/docker-entrypoint.sh\r\ncmd\tnginx\r\nworkdir\t/\r\n");
        eq("CRLF 的 entrypoint 没有 \\r", "/docker-entrypoint.sh", crlf.entrypoint[0]);
        eq("CRLF 的 cmd", "nginx", crlf.cmd[0]);
        eq("CRLF 的 workdir", "/", crlf.workdir);
    }

    /* -------------------- 粘贴入口判定 -------------------- */

    /**
     * 「这是粘贴还是手敲的回车」——判错的代价不对称：把粘贴当回车 → 逐行执行，
     * 把回车当粘贴 → 每按一次回车弹一次确认框。所以只认「换行后面还有内容」。
     */
    static void testPasteEntry() {
        ok("两行算粘贴", PasteSanitize.isMultilineBlock("a\nb"));
        ok("CRLF 两行算粘贴", PasteSanitize.isMultilineBlock("a\r\nb"));
        ok("末尾带换行的多行算粘贴", PasteSanitize.isMultilineBlock("a\nb\n"));
        ok("单个回车不算", !PasteSanitize.isMultilineBlock("a\n"));
        ok("只有换行不算", !PasteSanitize.isMultilineBlock("\n"));
        ok("单行文本不算", !PasteSanitize.isMultilineBlock("echo hi"));
        ok("空串不算", !PasteSanitize.isMultilineBlock(""));
        ok("null 不算", !PasteSanitize.isMultilineBlock(null));
        ok("含控制字符的两行仍算", PasteSanitize.isMultilineBlock("a\u001b[31mb\nc"));
    }

    /* -------------------- 绑定目录两级合并 -------------------- */

    /**
     * 全局 + 专属合并：专属必须排在全局之后（proot 后者覆盖前者），
     * 被顶掉的全局项要剔掉——留着会让日志里出现两条看起来都在生效的挂载。
     */
    static void testVolumeMerge() {
        List<String[]> global = new ArrayList<>();
        global.add(new String[]{"/sdcard/Download", "/mnt/download"});
        global.add(new String[]{"/sdcard/Documents", ""});
        List<String[]> own = new ArrayList<>();
        own.add(new String[]{"/sdcard/proj", "/mnt/download"});

        List<String[]> merged = Volumes.merge(global, own);
        eq("合并后条数（同目标被覆盖）", 2, merged.size());
        eq("专属排在最后", "/mnt/download", Volumes.target(merged.get(merged.size() - 1)));
        eq("专属宿主路径保留", "/sdcard/proj", merged.get(merged.size() - 1)[0]);
        eq("未冲突的全局项保留", "/sdcard/Documents", Volumes.target(merged.get(0)));
        ok("目标路径按容器内路径算", "/mnt/download".equals(Volumes.target(own.get(0))));
        ok("空容器内路径按宿主同名算",
                "/sdcard".equals(Volumes.target(new String[]{"/sdcard", ""})));
        eq("无专属时全局原样", 2, Volumes.merge(global, new ArrayList<String[]>()).size());
    }

    /* -------------------- rootfs 替换 -------------------- */

    /**
     * 换镜像是「换一块盘」，重建是「同一块盘擦干净」——两者共用 RootfsSwap。
     * 这里钉四件在真机上很贵的事：
     * 1) 新内容生效、旧内容消失；
     * 2) **home 不被连坐**（此前 recreate 删整个容器目录，用户的 /root 一起没了）；
     * 3) 中途失败（源缺失 / ENOSPC）时旧 rootfs 完好；
     * 4) 两次 rename 之间被杀，下次启动能把 rootfs.new 扶正或把 rootfs.old 回滚。
     */
    static void testRootfsSwap() throws Exception {
        File base = java.nio.file.Files.createTempDirectory("dt-swap").toFile();
        File guard = new File(base, "containers");

        // ① 正常替换
        File c1 = new File(guard, "c1");
        mkdirs(new File(c1, "rootfs/etc"));
        write(new File(c1, "rootfs/etc/marker.txt"), "old");
        mkdirs(new File(c1, "home"));
        write(new File(c1, "home/project.txt"), "mine");
        File image = new File(base, "images/alpine-3.20/rootfs");
        mkdirs(new File(image, "etc"));
        write(new File(image, "etc/alpine-release"), "3.20");

        RootfsSwap.swap(c1, image, guard, new RootfsSwap.Fill() {
            @Override
            public void apply(File rootfs) {
                write(new File(rootfs, "etc/resolv.conf"), "dns");
            }
        });
        eq("新 rootfs 生效", "3.20", read(new File(c1, "rootfs/etc/alpine-release")));
        ok("旧内容消失", !new File(c1, "rootfs/etc/marker.txt").exists());
        eq("Fill 作用在新内容上", "dns", read(new File(c1, "rootfs/etc/resolv.conf")));
        ok("home 不被连坐", new File(c1, "home/project.txt").isFile());
        ok("中间产物已清理",
                !new File(c1, "rootfs.new").exists() && !new File(c1, "rootfs.old").exists());

        // ② 源缺失：必须原样回滚，且不留半份 new
        File c2 = new File(guard, "c2");
        mkdirs(new File(c2, "rootfs/etc"));
        write(new File(c2, "rootfs/etc/keep.txt"), "keep");
        mkdirs(new File(c2, "home"));
        write(new File(c2, "home/p.txt"), "p");
        boolean threw = false;
        try {
            RootfsSwap.swap(c2, new File(base, "images/missing/rootfs"), guard, null);
        } catch (java.io.IOException e) {
            threw = true;
        }
        ok("源缺失时抛错", threw);
        eq("旧 rootfs 原样保留", "keep", read(new File(c2, "rootfs/etc/keep.txt")));
        ok("失败时 home 也没动", new File(c2, "home/p.txt").isFile());
        ok("失败时不留 rootfs.new", !new File(c2, "rootfs.new").exists());

        // ③ 中断在两次 rename 之间：只剩 rootfs.new
        File c3 = new File(guard, "c3");
        mkdirs(new File(c3, "rootfs.new/bin"));
        ok("扶正 rootfs.new", RootfsSwap.recover(c3, guard));
        ok("rootfs 由 new 就位", new File(c3, "rootfs/bin").isDirectory());
        ok("扶正后没有残留 new", !new File(c3, "rootfs.new").exists());

        // ④ 中断更早一步：只剩 rootfs.old
        File c4 = new File(guard, "c4");
        mkdirs(new File(c4, "rootfs.old/etc"));
        ok("回滚 rootfs.old", RootfsSwap.recover(c4, guard));
        ok("rootfs 由 old 恢复", new File(c4, "rootfs/etc").isDirectory());

        // ⑤ rootfs 正常 + 有个没清干净的 new：不扶正，只清理
        File c5 = new File(guard, "c5");
        mkdirs(new File(c5, "rootfs/etc"));
        mkdirs(new File(c5, "rootfs.new/etc"));
        ok("rootfs 在时不误扶正", !RootfsSwap.recover(c5, guard));
        eq("现场 rootfs 保持不变", true, new File(c5, "rootfs/etc").isDirectory());
        ok("残留 new 被清掉", !new File(c5, "rootfs.new").exists());

        Containers.deleteRecursive(base, base);
    }

    private static void mkdirs(File d) {
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
    }

    private static String read(File f) {
        try {
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private static void write(File f, String text) {
        try {
            //noinspection ResultOfMethodCallIgnored
            f.getParentFile().mkdirs();
            java.nio.file.Files.write(f.toPath(), text.getBytes("UTF-8"));
        } catch (Exception ignored) {
            // 测试里写不进去，后面的断言自然会红
        }
    }

    /* -------------------- 待生效登记 -------------------- */

    /** 登记簿的编码/去重/分类都必须稳：它在状态行常驻显示，错了就是一直挂着假提醒。 */
    static void testPendingRestart() {
        List<PendingRestart.Entry> list = new ArrayList<>();
        list = PendingRestart.plus(list, PendingRestart.SCOPE_ALL, "绑定目录（全局）");
        list = PendingRestart.plus(list, PendingRestart.scopeOf("web"), "启动配置");
        list = PendingRestart.plus(list, PendingRestart.SCOPE_LOCAL, "Root Shell");
        eq("三条各不同", 3, list.size());

        List<PendingRestart.Entry> again =
                PendingRestart.plus(list, PendingRestart.scopeOf("web"), "启动配置");
        eq("同范围同标签去重", 3, again.size());

        String raw = PendingRestart.encode(list);
        List<PendingRestart.Entry> back = PendingRestart.decode(raw);
        eq("往返条数", 3, back.size());
        eq("往返范围", PendingRestart.scopeOf("web"), back.get(1).scope);
        eq("往返标签", "启动配置", back.get(1).label);
        eq("容器条目的对象名", "web", back.get(1).target());
        eq("全局条目的对象名为空", "", back.get(0).target());
        eq("本地条目的对象名为空", "", back.get(2).target());

        ok("有的能现在应用", PendingRestart.appliesNow(back.get(0), true, "web"));
        ok("只影响 web", back.get(1).touches("web"));
        ok("不影响 db", !back.get(1).touches("db"));
        ok("全局条目影响任意容器", back.get(0).touches("whatever"));
        ok("空串解析为空", PendingRestart.decode("").isEmpty());
        ok("null 解析为空", PendingRestart.decode(null).isEmpty());

        // 「应用并重启」只吃了当前模式看得见的那几条：容器模式只算活动容器与全局，
        // 本地模式只算本地 Shell。算错的表现是别的容器被无声重启（会话直接没了）。
        ok("容器模式吃自己的", PendingRestart.appliesNow(back.get(1), true, "web"));
        ok("容器模式吃全局", PendingRestart.appliesNow(back.get(0), true, "web"));
        ok("容器模式不吃本地", !PendingRestart.appliesNow(back.get(2), true, "web"));
        ok("容器模式不吃别人的容器", !PendingRestart.appliesNow(back.get(1), true, "db"));
        ok("容器模式无活动容器时只吃全局",
                !PendingRestart.appliesNow(back.get(1), true, null));
        ok("本地模式吃本地", PendingRestart.appliesNow(back.get(2), false, "web"));
        ok("本地模式不吃容器", !PendingRestart.appliesNow(back.get(1), false, "web"));
        ok("本地模式不吃全局", !PendingRestart.appliesNow(back.get(0), false, "web"));

        // 新会话读的是当前配置：属于它的条目当场销账，别人的留着
        List<PendingRestart.Entry> left =
                PendingRestart.dropScope(back, PendingRestart.scopeOf("web"));
        eq("销掉自己这一条", 2, left.size());
        ok("全局条目留着（别的容器还在用旧配置）",
                PendingRestart.SCOPE_ALL.equals(left.get(0).scope));
        ok("本地条目留着", PendingRestart.SCOPE_LOCAL.equals(left.get(1).scope));
        eq("本地会话销本地条目", 2,
                PendingRestart.dropScope(back, PendingRestart.SCOPE_LOCAL).size());
    }

    /* -------------------- 断言 -------------------- */

    private static void ok(String name, boolean cond) {
        if (cond) {
            pass++;
        } else {
            fail++;
            System.out.println("FAIL  " + name);
        }
    }

    private static void eq(String name, Object want, Object got) {
        boolean same = want == null ? got == null : want.equals(got);
        if (same) {
            pass++;
        } else {
            fail++;
            System.out.println("FAIL  " + name + "\n      want: " + want + "\n      got : " + got);
        }
    }
}
