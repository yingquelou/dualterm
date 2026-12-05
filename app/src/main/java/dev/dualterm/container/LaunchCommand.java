package dev.dualterm.container;

import java.util.ArrayList;
import java.util.List;

/**
 * 把 {@link StartConfig} 与 {@link ImageConfig} 翻译成 proot 的参数尾段：
 * 工作目录、环境变量、要执行的命令。
 *
 * <p>抽成纯函数是为了能测：这段逻辑决定了容器里那个进程到底拿到什么环境、
 * 从哪个目录起、跑谁的命令——错了就是「容器起来了但行为不对」，在真机上
 * 排查一次要几分钟，这里一个断言就够。
 *
 * <p>环境变量的优先级（后者覆盖前者）：
 * <ol>
 *   <li>镜像声明的 Env（仅「按镜像启动」时注入——否则登录 shell 用不上它）</li>
 *   <li>终端固定注入的 Env：HOME / SHELL / PATH / TERM / COLORTERM / LANG / TZ</li>
 *   <li>容器自己的启动配置 Env</li>
 * </ol>
 * 固定注入排在镜像之后，是因为镜像里的 {@code PATH} 往往只写它自己的目录前缀，
 * 覆盖掉会把 {@code /usr/local/bin} 之类弄丢；用户配置排最后，因为那是显式要求。
 */
public final class LaunchCommand {

    /** 最终要交给 {@code /usr/bin/env -i ...} 的东西。 */
    public static final class Plan {
        public final String workdir;
        public final String[] env;
        public final String[] command;

        Plan(String workdir, String[] env, String[] command) {
            this.workdir = workdir;
            this.env = env;
            this.command = command;
        }

        /** 拼给界面看的一行摘要（不含 env，太长）。 */
        public String describe() {
            return "cd " + workdir + " && " + String.join(" ", command);
        }
    }

    private LaunchCommand() {
    }

    /**
     * @param baseEnv 终端固定注入的 {@code KEY=VALUE}（由调用方带上 TZ、容器名这些
     *                运行时才知道的值），本方法只负责排序与去重
     */
    public static Plan build(String[] baseEnv, StartConfig cfg, ImageConfig img,
                             String loginShell) {
        if (cfg == null) {
            cfg = StartConfig.DEFAULT;
        }
        if (img == null) {
            img = ImageConfig.EMPTY;
        }
        if (loginShell == null || loginShell.isEmpty()) {
            loginShell = "/bin/sh";
        }

        List<String> env = new ArrayList<>();
        if (cfg.mode == StartConfig.MODE_IMAGE) {
            for (String e : img.env) {
                if (StartConfig.validEnvLine(e)) {
                    env.add(e);
                }
            }
        }
        if (baseEnv != null) {
            for (String e : baseEnv) {
                if (e != null && !e.isEmpty()) {
                    env.add(e);
                }
            }
        }
        for (String e : cfg.env) {
            if (StartConfig.validEnvLine(e)) {
                env.add(e);
            }
        }

        String workdir = cfg.workdir;
        if (workdir.isEmpty() && cfg.mode == StartConfig.MODE_IMAGE && !img.workdir.isEmpty()) {
            workdir = img.workdir;
        }
        if (workdir.isEmpty()) {
            workdir = "/root";
        } else if (!workdir.startsWith("/")) {
            // 相对路径 -w 会相对 proot 的当前目录解析，等于不可预期；按 /root 处理
            workdir = "/root";
        }

        String[] command;
        switch (cfg.mode) {
            case StartConfig.MODE_IMAGE:
                command = img.hasCommand()
                        ? img.command()
                        : new String[]{loginShell, "-l"};
                break;
            case StartConfig.MODE_CUSTOM:
                // 用登录 shell 的 -c：和「登录 shell」共享 /etc/profile 的 PATH 与
                // 别名，否则用户在自定义命令里写的 PATH 依赖会莫名其妙失效
                command = cfg.cmd.isEmpty()
                        ? new String[]{loginShell, "-l"}
                        : new String[]{loginShell, "-lc", cfg.cmd};
                break;
            default:
                command = new String[]{loginShell, "-l"};
                break;
        }

        return new Plan(workdir, env.toArray(new String[0]), command);
    }
}
