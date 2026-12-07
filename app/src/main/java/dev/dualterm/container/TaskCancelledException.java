package dev.dualterm.container;

import java.io.IOException;

/**
 * 用户主动取消镜像任务时抛出的异常。
 *
 * <p>用独立类型而不是普通 {@link IOException}，是为了在任务管理器里把「用户取消」
 * 和「网络/磁盘失败」分开：前者显示「已取消」并允许重试，后者要保留真正的错误原因。
 */
public final class TaskCancelledException extends IOException {

    public TaskCancelledException() {
        super("image task cancelled");
    }
}
