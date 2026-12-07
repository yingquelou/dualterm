package dev.dualterm.container;

import java.net.HttpURLConnection;

/**
 * 当前镜像任务的取消标记。
 *
 * <p>拉取 / 导入是阻塞 IO，单纯 {@code Thread.interrupt()} 叫不醒停在 socket read
 * 上的线程。这里除了一个协作式标志（解包、拷贝、层与层之间定期检查）之外，还登记
 * 当前 {@link HttpURLConnection}：{@link #cancel()} 会主动 {@code disconnect()}
 * 把阻塞中的读立刻打断，而不是等 60 秒读超时。
 *
 * <p>进程内同一时刻只允许一个镜像任务（见 {@link ImageTasks}），所以用静态字段
 * 就够，不需要按任务实例传递。
 */
public final class TaskCancel {

    private static volatile boolean cancelled;
    private static volatile HttpURLConnection conn;

    private TaskCancel() {
    }

    /** 新任务开始：清掉上一次的取消标记与连接。 */
    public static synchronized void begin() {
        cancelled = false;
        conn = null;
    }

    /** 用户点「取消」：置标志并断开当前 HTTP 连接。 */
    public static void cancel() {
        HttpURLConnection c;
        synchronized (TaskCancel.class) {
            cancelled = true;
            c = conn;
        }
        if (c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
                // 断连本身失败不影响取消语义，下一次 check() 仍会退出
            }
        }
    }

    public static boolean isCancelled() {
        return cancelled;
    }

    /** 在耗时循环里调用：取消就抛异常，让上层走清理路径。 */
    public static void check() throws TaskCancelledException {
        if (cancelled) {
            throw new TaskCancelledException();
        }
    }

    /** HTTP 连接登记；如果取消已经先到，立即断开，避免它继续下载。 */
    static void attach(HttpURLConnection c) {
        boolean abort;
        synchronized (TaskCancel.class) {
            conn = c;
            abort = cancelled;
        }
        if (abort && c != null) {
            try {
                c.disconnect();
            } catch (Throwable ignored) {
                // 同上
            }
        }
    }

    static void detach(HttpURLConnection c) {
        synchronized (TaskCancel.class) {
            if (conn == c) {
                conn = null;
            }
        }
    }
}
