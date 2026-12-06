package dev.dualterm.container;

import java.io.File;
import java.io.IOException;

import dev.dualterm.util.Fs;

/**
 * 容器 rootfs 的原地替换（「先建后换」）。
 *
 * <p>单独成一个类而不是塞进 {@link Containers}，因为它是一段纯文件操作、不碰
 * Context，桌面回归能直接跑。而它恰好最需要在桌面上钉住：失败的样子是「容器还在，
 * 但 rootfs 没了」或者「home 被连坐删掉」，这两种错在真机上排查一轮都要几分钟。
 *
 * <p>为什么不直接把旧的一删了事：重新物化最费空间，恰恰最容易撞 ENOSPC；进程
 * 被杀同样常见（后台任务没有前台优先级）。先删后建一旦中断就只剩一个空壳，而
 * 旧内容其实是完好的。
 */
public final class RootfsSwap {

    /** 复制完成后、换位之前的补充步骤（写 DNS、建 proot 需要的目录等）。 */
    public interface Fill {
        void apply(File rootfs) throws IOException;
    }

    private RootfsSwap() {
    }

    /**
     * 把 {@code imageRootfs} 的内容换成 {@code dir/rootfs}，{@code dir} 下的其他东西
     * （典型是 `home/`）一个都不动。
     *
     * <p>顺序：新内容落在 `rootfs.new` →（可选 Fill）→ 旧的改名成 `rootfs.old` →
     * 新的改名成 `rootfs` → 删旧的。两个 rename 之间 rootfs 会短暂不存在，
     * 由 {@link #recover} 在下次启动时兜底。
     */
    public static void swap(File dir, File imageRootfs, File guardRoot, Fill fill)
            throws IOException {
        File rootfs = new File(dir, "rootfs");
        File next = new File(dir, "rootfs.new");
        File old = new File(dir, "rootfs.old");
        Containers.deleteRecursive(next, guardRoot);
        Containers.deleteRecursive(old, guardRoot);
        Fs.ensureDir(next);
        try {
            Containers.copyTree(imageRootfs, next);
            // copyTree 对不存在的源是静默 return 的（它要容忍 rootfs 里的绝对断链），
            // 于是「镜像目录没了」会变成「换上一块空的盘」而不报错。这里补一道完整性校验，
            // 顺序在 fill 之前——fill 会写 etc/resolv.conf，先 fill 就等于给空盘盖章。
            if (!Containers.isRootfs(next)) {
                throw new IOException("incomplete rootfs image: " + imageRootfs);
            }
            if (fill != null) {
                fill.apply(next);
            }
        } catch (IOException e) {
            // 复制没完成：把半份 new 删掉，旧 rootfs 从头到尾没被碰过
            Containers.deleteRecursive(next, guardRoot);
            throw e;
        }
        if (rootfs.exists() && !rootfs.renameTo(old)) {
            // rename 失败（跨设备挂载、目录被占）：退化成原地删。new 已经完整，
            // 删完紧接着就是改名，窗口比「先删后建」小一个数量级
            Containers.deleteRecursive(rootfs, guardRoot);
        }
        if (!next.renameTo(rootfs)) {
            if (old.exists()) {
                //noinspection ResultOfMethodCallIgnored
                old.renameTo(rootfs);
            }
            Containers.deleteRecursive(next, guardRoot);
            throw new IOException("rootfs swap failed: " + rootfs + " (rolled back)");
        }
        Containers.deleteRecursive(old, guardRoot);
    }

    /**
     * 扶正上次中断的替换：优先用已物化完的 `rootfs.new`，其次回滚 `rootfs.old`；
     * 两个都不完整就原样留着（比什么都没有强），交给上层按镜像重建。
     *
     * @return 是否真的把某个中间产物扶正成了 rootfs（调用方据此打日志）
     */
    public static boolean recover(File dir, File guardRoot) {
        File rootfs = new File(dir, "rootfs");
        File next = new File(dir, "rootfs.new");
        File old = new File(dir, "rootfs.old");
        boolean promoted = false;
        if (!rootfs.exists()) {
            if (Containers.isRootfs(next)) {
                promoted = next.renameTo(rootfs);
            } else if (Containers.isRootfs(old)) {
                promoted = old.renameTo(rootfs);
            }
        }
        if (rootfs.exists()) {
            // 替换已经成功，这两个只是没来得及清理的中间产物
            Containers.deleteRecursive(next, guardRoot);
            Containers.deleteRecursive(old, guardRoot);
        }
        return promoted;
    }
}
