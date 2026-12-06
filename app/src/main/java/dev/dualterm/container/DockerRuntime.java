package dev.dualterm.container;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import dev.dualterm.R;
import dev.dualterm.term.LaunchSpec;
import dev.dualterm.term.Shells;

/**
 * 实验性 Docker 后端。
 *
 * 前提（缺一不可，探测失败会直接报错而不是假装能用）：
 *   1. 设备已 root，且 su 已授权本应用
 *   2. 设备上装了 dockerd + docker CLI（例如在 Termux 里 root 安装，或厂商 ROM 自带）
 *   3. 内核开了 namespace / cgroup；overlayfs 或 vfs 存储驱动可用
 *
 * 很多手机内核没有 CONFIG_NAMESPACES，dockerd 起不来 —— 这就是为什么默认走 PRoot。
 */
public final class DockerRuntime extends ContainerRuntime {

    private final Context ctx;

    public DockerRuntime(Context ctx) {
        this.ctx = ctx;
    }

    @Override
    public String displayName() {
        return ctx.getString(R.string.runtime_docker_full);
    }

    @Override
    public void prepare(Progress progress) throws Exception {
        progress.onProgress(ctx.getString(R.string.rt_check_root));
        if (!Shells.isRootAvailable()) {
            throw new IllegalStateException(ctx.getString(R.string.rt_docker_no_su));
        }
        String id = Shells.execCapture(new String[]{"su", "-c", "id"});
        if (id == null || !id.contains("uid=0")) {
            throw new IllegalStateException(ctx.getString(R.string.rt_docker_su_denied, id));
        }

        progress.onProgress(ctx.getString(R.string.rt_check_dockerd));
        String probe = Shells.execCapture(new String[]{"su", "-c", "command -v dockerd; command -v docker"});
        if (probe == null || probe.trim().isEmpty()) {
            throw new IllegalStateException(ctx.getString(R.string.rt_docker_missing));
        }

        progress.onProgress(ctx.getString(R.string.rt_starting_dockerd));
        // bootScript 里 dockerd 起不来的等待循环最长 15s，超时给宽一档
        Shells.execCapture(new String[]{"su", "-c", bootScript() + "; docker info | head -n 5"}, 30_000);
        progress.onProgress(ctx.getString(R.string.rt_docker_ready));
    }

    @Override
    public LaunchSpec launchSpec(String containerName) {
        String name = (containerName == null || containerName.isEmpty())
                ? Containers.DEFAULT_CONTAINER : containerName;
        Containers.Item item = Containers.find(ctx, name);
        String image = item == null ? "alpine:latest" : item.image;

        // 下面这些值要拼进 su -c 的 root shell 字符串：容器名理论上在
        // Containers.create 已过白名单，镜像 ref 却来自外部 tar（不可信输入），
        // 绑定路径来自用户配置。全部先校验/引号包裹，注入链在源头和拼装两处都堵死。
        Shells.checkSafeName(R.string.shell_field_container, name);
        Shells.checkSafeName(R.string.shell_field_image, image);

        StringBuilder script = new StringBuilder();
        script.append(bootScript())
                // 固定 host 网络：Android 上 dockerd 的 bridge 要 veth + iptables NAT，
                // 手机内核常常没有 nat 表，容器会起得来但出不去、外面也进不来。
                // host 模式直接复用宿主网络栈，容器内监听 8080 就等于手机监听 8080，
                // 和 PRoot 后端的语义一致（代价是端口冲突会直接 EADDRINUSE）。
                .append("; exec docker run -it --net=host --name ").append(Shells.shQuote(name))
                .append(" -v /sdcard:/mnt/sdcard");
        // 用户自定义绑定目录，与 PRoot 后端共用同一份配置（全局 + 该容器专属）
        for (String[] vol : Volumes.effective(ctx, name)) {
            if (!new java.io.File(vol[0]).exists()) {
                continue;
            }
            script.append(" -v ").append(Shells.shQuote(Volumes.dockerVolumeArg(vol)));
        }
        script.append(" ").append(Shells.shQuote(image)).append(" /bin/sh");
        return new LaunchSpec(ctx.getString(R.string.chip_container_docker, name), new String[]{"su", "-c", script.toString()}, env(), "/",
                false, true);
    }

    /** 幂等启动 dockerd，并把 DOCKER_HOST 指到 TCP/Unix socket。 */
    private String bootScript() {
        String sock = "unix:///data/local/tmp/docker.sock";
        return "export DOCKER_HOST=" + sock + "; "
                + "if ! docker info >/dev/null 2>&1; then "
                + "mkdir -p /data/local/tmp/docker; "
                + "(dockerd --data-root /data/local/tmp/docker --host " + sock
                + " >/data/local/tmp/dockerd.log 2>&1 &); "
                + "i=0; while [ $i -lt 15 ]; do docker info >/dev/null 2>&1 && break; sleep 1; i=$((i+1)); done; "
                + "fi";
    }

    private String[] env() {
        List<String> env = new ArrayList<>();
        env.add("HOME=/data/local/tmp");
        env.add("TMPDIR=/data/local/tmp");
        env.add("PATH=/sbin:/system/sbin:/system/bin:/system/xbin:/data/data/com.termux/files/usr/bin");
        env.add("TERM=xterm-256color");
        env.add("DOCKER_HOST=unix:///data/local/tmp/docker.sock");
        return env.toArray(new String[0]);
    }
}
