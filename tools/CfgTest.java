import dev.dualterm.container.ImageConfig;
import dev.dualterm.container.LaunchCommand;
import dev.dualterm.container.StartConfig;
import dev.dualterm.container.Tz;

import java.io.File;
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

        eq("摘要含命令", "自定义命令 · ls -l @ /tmp",
                new StartConfig(StartConfig.MODE_CUSTOM, "/tmp", "ls -l", null).describe());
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
