package dev.dualterm.container;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import dev.dualterm.R;
import dev.dualterm.util.ResException;

/**
 * 进程级镜像任务（拉取 / 导入）管理器。
 *
 * <p>以前拉取/导入的线程、进度条和「正在拉取」集合都挂在 Activity / ContainerDialogs
 * 实例上：切到控制台、Activity 被系统重建、或从另一个入口再发起一次，就会出现
 * 「任务还在跑但界面不知道」「两个任务同时改镜像注册表」「取消无从下手」。这里把
 * 任务状态收成进程内单例：
 *
 * <ul>
 *   <li><b>严格串行</b>：同一时刻只允许一个镜像任务。网络/磁盘/镜像注册表都只有
 *       一份，并行只会让进度、失败原因和注册表写入互相踩；新请求到来时由调用方
 *       询问用户「取消现有并开始」还是「保留现有」，不做隐式排队。</li>
 *   <li><b>可取消</b>：{@link TaskCancel} 既置协作标志，也断开当前 HTTP 连接，
 *       卡在网络读上的任务不用等读超时。</li>
 *   <li><b>可重试</b>：最后一个请求在终态后保留，失败或取消后可原样再来一次。</li>
 *   <li><b>跨界面广播</b>：主窗口、容器面板、控制台各自注册 {@link Observer}，
 *       看到同一份状态并直接操作取消/重试。</li>
 * </ul>
 *
 * <p>任务线程是进程级 daemon 线程，不随 Activity 销毁而中断：导入/拉取本身是
 * 用户明确发起的长期动作，界面重建不该把它掐掉。
 */
public final class ImageTasks {

    public enum Kind { PULL, IMPORT }

    public enum Phase {
        RUNNING, CANCELLING, DONE, FAILED, CANCELLED;

        public boolean running() {
            return this == RUNNING || this == CANCELLING;
        }
    }

    /** 一次镜像任务的输入：拉取是 tag，导入是缓存里的 tar 与可选镜像名。 */
    public static final class Request {
        public final Kind kind;
        public final String arg;
        public final String refHint;
        /** UI 导入会先把 tar 复制到缓存：成功后删缓存；控制台直接读用户文件，不能删。 */
        public final boolean deleteOnDone;

        private Request(Kind kind, String arg, String refHint, boolean deleteOnDone) {
            this.kind = kind;
            this.arg = arg == null ? "" : arg;
            this.refHint = refHint == null ? "" : refHint;
            this.deleteOnDone = deleteOnDone;
        }

        public static Request pull(String tag) {
            return new Request(Kind.PULL, tag, null, false);
        }

        /** 控制台直接使用用户给的 tar：成功/失败都不动它。 */
        public static Request importArchive(File archive, String refHint) {
            return new Request(Kind.IMPORT, archive.getAbsolutePath(), refHint, false);
        }

        /** 界面导入用的是复制到缓存里的临时 tar：成功后清掉。 */
        public static Request importCached(File archive, String refHint) {
            return new Request(Kind.IMPORT, archive.getAbsolutePath(), refHint, true);
        }

        /** 同一个任务重复发起：不弹「已有任务」让用户做无意义的选择。 */
        public boolean sameAs(Request other) {
            return other != null && kind == other.kind
                    && arg.equals(other.arg) && refHint.equals(other.refHint);
        }

        String title(Context ctx) {
            return kind == Kind.PULL
                    ? ctx.getString(R.string.task_title_pull, arg)
                    : ctx.getString(R.string.task_title_import, new File(arg).getName());
        }
    }

    /** 不可变状态快照；观察者只在主线程收到它。 */
    public static final class State {
        public final long id;
        public final Request request;
        public final String title;
        public final String message;
        public final Phase phase;

        State(long id, Request request, String title, String message, Phase phase) {
            this.id = id;
            this.request = request;
            this.title = title;
            this.message = message;
            this.phase = phase;
        }

        State with(Phase phase, String message) {
            return new State(id, request, title, message, phase);
        }

        public boolean running() {
            return phase.running();
        }

        public boolean canRetry() {
            return phase == Phase.FAILED || phase == Phase.CANCELLED;
        }
    }

    /** 控制台等同步入口的返回值。 */
    public static final class Outcome {
        public final boolean busy;
        public final Phase phase;
        public final String message;
        public final String ref;
        /** 仅导入任务有值，供控制台保留原有的格式/层数/提示回显。 */
        public final ImageImporter.Result result;

        Outcome(boolean busy, Phase phase, String message, String ref,
                ImageImporter.Result result) {
            this.busy = busy;
            this.phase = phase;
            this.message = message;
            this.ref = ref;
            this.result = result;
        }
    }

    public interface Observer {
        void onState(State state);
    }

    private static volatile ImageTasks instance;

    public static ImageTasks get(Context ctx) {
        ImageTasks local = instance;
        if (local == null) {
            synchronized (ImageTasks.class) {
                local = instance;
                if (local == null) {
                    local = new ImageTasks(ctx.getApplicationContext());
                    instance = local;
                }
            }
        }
        return local;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread t = new Thread(runnable, "dualterm-image-task");
        t.setDaemon(true);
        return t;
    });
    private final Object lock = new Object();
    private final List<Observer> observers = new ArrayList<>();

    private long nextId = 1;
    private State current;
    private Request last;
    /** 「取消现有的并开始这个」：旧任务收尾后自动接上，不用界面轮询。 */
    private Request pending;

    private ImageTasks(Context app) {
        this.app = app;
    }

    public State state() {
        synchronized (lock) {
            return current;
        }
    }

    public boolean busy() {
        State s = state();
        return s != null && s.running();
    }

    /** 观察者加入时立即补发一次当前状态，避免晚到的界面错过已在跑的任务。 */
    public void addObserver(final Observer observer) {
        synchronized (lock) {
            if (!observers.contains(observer)) {
                observers.add(observer);
            }
        }
        main.post(() -> {
            State s = state();
            if (s != null) {
                observer.onState(s);
            }
        });
    }

    public void removeObserver(Observer observer) {
        synchronized (lock) {
            observers.remove(observer);
        }
    }

    /** 异步开始；已有任务在跑时返回 false（调用方负责询问用户）。 */
    public boolean start(Request request) {
        final State started;
        synchronized (lock) {
            if (current != null && current.running()) {
                return false;
            }
            last = request;
            started = beginLocked(request);
        }
        notifyState(started);
        worker.execute(() -> execute(started.id, request, null));
        return true;
    }

    /**
     * 同步版本（控制台）。占用同一个串行槽位，返回终态；已有任务时返回 busy。
     *
     * <p>这样控制台的 {@code docker pull} / {@code docker load} 与主界面的拉取
     * 不会并行改镜像注册表，也能从控制台取消主界面发起的任务。
     */
    public Outcome runBlocking(Request request, ContainerRuntime.Progress progress) {
        final State started;
        synchronized (lock) {
            if (current != null && current.running()) {
                return new Outcome(true, Phase.RUNNING,
                        app.getString(R.string.task_busy, current.title), null, null);
            }
            last = request;
            started = beginLocked(request);
        }
        notifyState(started);
        return execute(started.id, request, progress);
    }

    public boolean retry() {
        final Request request;
        synchronized (lock) {
            if (current != null && current.running()) {
                return false;
            }
            request = last;
        }
        return request != null && start(request);
    }

    /**
     * 取消当前任务并在它退出后自动开始新任务。
     *
     * <p>不能「先 cancel 再立刻 start」：取消是协作式的，旧任务可能还要几百毫秒
     * 才退出；这里把新请求挂在 pending 上，由 {@link #finish} 在旧任务终态后接棒。
     *
     * @return 当前没有任务时等价于 {@link #start}
     */
    public boolean replace(Request request) {
        final State cancelling;
        synchronized (lock) {
            if (current == null || !current.running()) {
                // 同步块可重入，直接走正常启动
                last = request;
                State started = beginLocked(request);
                notifyState(started);
                worker.execute(() -> execute(started.id, request, null));
                return true;
            }
            pending = request;
            if (current.phase == Phase.CANCELLING) {
                return true;
            }
            TaskCancel.cancel();
            cancelling = current.with(Phase.CANCELLING,
                    app.getString(R.string.task_cancelling));
            current = cancelling;
        }
        notifyState(cancelling);
        return true;
    }

    public void cancel() {
        final State cancelling;
        synchronized (lock) {
            if (current == null || !current.running()) {
                return;
            }
            TaskCancel.cancel();
            cancelling = current.with(Phase.CANCELLING,
                    app.getString(R.string.task_cancelling));
            current = cancelling;
        }
        notifyState(cancelling);
    }

    /** 终态任务被用户关掉：清空当前状态（保留 last 供下次手动重试）。 */
    public void dismiss() {
        State closed = null;
        synchronized (lock) {
            if (current != null && !current.running()) {
                closed = current;
                current = null;
            }
        }
        if (closed != null && closed.phase != Phase.DONE
                && closed.request.kind == Kind.IMPORT && closed.request.deleteOnDone) {
            // 关掉失败/取消的导入任务：缓存 tar 不再有重试入口，随手清掉
            //noinspection ResultOfMethodCallIgnored
            new File(closed.request.arg).delete();
        }
        notifyState(null);
    }

    private State beginLocked(Request request) {
        TaskCancel.begin();
        State s = new State(nextId++, request, request.title(app),
                app.getString(R.string.task_starting), Phase.RUNNING);
        current = s;
        return s;
    }

    private Outcome execute(long id, Request request, ContainerRuntime.Progress blockingSink) {
        try {
            String ref;
            ImageImporter.Result imported = null;
            if (request.kind == Kind.PULL) {
                ref = Containers.pull(app, request.arg,
                        message -> progress(id, message, blockingSink));
            } else {
                imported = ImageImporter.importArchive(app,
                        new File(request.arg), request.refHint,
                        message -> progress(id, message, blockingSink));
                ref = imported.ref;
            }
            String message = app.getString(R.string.task_done, ref);
            if (request.kind == Kind.IMPORT && request.deleteOnDone) {
                // 成功导入后缓存里的临时 tar 不再需要；失败/取消则留着供「重试」
                //noinspection ResultOfMethodCallIgnored
                new File(request.arg).delete();
            }
            finish(id, Phase.DONE, message);
            return new Outcome(false, Phase.DONE, message, ref, imported);
        } catch (TaskCancelledException e) {
            String message = app.getString(R.string.task_cancelled);
            finish(id, Phase.CANCELLED, message);
            return new Outcome(false, Phase.CANCELLED, message, null, null);
        } catch (Throwable t) {
            boolean cancelled = TaskCancel.isCancelled();
            Phase phase = cancelled ? Phase.CANCELLED : Phase.FAILED;
            String message = cancelled ? app.getString(R.string.task_cancelled)
                    : ResException.describe(app, t);
            finish(id, phase, message);
            return new Outcome(false, phase, message, null, null);
        }
    }

    private void progress(long id, String message, ContainerRuntime.Progress sink) {
        if (sink != null) {
            try {
                sink.onProgress(message);
            } catch (Throwable ignored) {
                // 控制台关闭后进度回显失败不影响任务本身
            }
        }
        final State updated;
        synchronized (lock) {
            if (current == null || current.id != id || current.phase != Phase.RUNNING) {
                return;
            }
            updated = current.with(Phase.RUNNING, message);
            current = updated;
        }
        notifyState(updated);
    }

    private void finish(long id, Phase phase, String message) {
        final State updated;
        State started = null;
        Request next = null;
        synchronized (lock) {
            if (current == null || current.id != id) {
                return;
            }
            updated = current.with(phase, message);
            current = updated;
            if (pending != null) {
                next = pending;
                pending = null;
                last = next;
                started = beginLocked(next);
            }
        }
        notifyState(updated);
        if (next != null) {
            final long startedId = started.id;
            final Request request = next;
            final State nextState = started;
            notifyState(nextState);
            worker.execute(() -> execute(startedId, request, null));
        }
    }

    private void notifyState(final State state) {
        final List<Observer> copy;
        synchronized (lock) {
            copy = new ArrayList<>(observers);
        }
        if (copy.isEmpty()) {
            return;
        }
        main.post(() -> {
            for (Observer observer : copy) {
                try {
                    observer.onState(state);
                } catch (Throwable ignored) {
                    // 单个界面的绘制失败不能影响任务与其它观察者
                }
            }
        });
    }
}
