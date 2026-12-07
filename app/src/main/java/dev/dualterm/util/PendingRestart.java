package dev.dualterm.util;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * 「配置已保存，但要等会话重启才生效」的登记簿。
 *
 * <p>菜单里的配置项原来各有各的生效方式：字号即时生效，绑定目录一点就把运行中的
 * 容器掐掉，运行时切换只弹一句「请重启容器会话」，Root 开关又是「重启会话生效」
 * 却不动手。同类改动三种行为，用户没法判断「刚才那次修改到底生效了没有」，更没法
 * 知道「还有哪些改动没生效」。
 *
 * <p>这里统一成一条规则：**保存只记录，重启由用户在一个地方一次决定**。
 * 改完标记一项，状态行常驻「待应用 N」，菜单顶部出现「应用变更并重启（N 项）」。
 * 唯一的例外是删除 / 重建容器——那些操作本来就是要停掉它，不在此列。
 *
 * <p>纯数据：{@link #encode}/{@link #decode} 不带 Android 依赖，桌面回归可以直接测；
 * Context 只出现在读写入口里。<b>这个类不拼任何给人看的文字</b>——label 存的是资源名，
 * 渲染在 UI 层按当前语言做（见第 36 节：取串只有一条路）。
 */
public final class PendingRestart {

    private static final String PREF = "dualterm";
    private static final String KEY = "pending_restart";
    /** 两条字段之间的分隔符；标签里不会出现制表符（标签都由代码给出）。 */
    private static final char SEP = '\t';

    /** 本地 Shell（与容器无关的那类改动，例如 Root 开关）。 */
    public static final String SCOPE_LOCAL = "local";
    /** 所有容器（运行时切换这类对全部容器生效的改动）。 */
    public static final String SCOPE_ALL = "container:*";

    private PendingRestart() {
    }

    /**
     * 一条待生效的改动：作用范围 + 人话标签 + 登记时刻。
     *
     * <p>{@code at} 是判断「这条改动还有没有必要挂着」的唯一依据：会话启动时记下
     * 自己的启动时刻，比 {@code at} 早的会话读的是旧配置，晚的读的就是新配置。
     * 旧版本写下的记录没有这个字段，读入时补成读入时刻——它的真实登记时间一定
     * 早于读入，补成读入时刻是保守的一侧（不会把旧会话判成新会话）。
     */
    public static final class Entry {
        public final String scope;
        public final String label;
        /** 登记时刻（epoch 毫秒）；0 = 旧格式，{@link #list} 读入时会补上。 */
        public final long at;

        public Entry(String scope, String label) {
            this(scope, label, 0L);
        }

        public Entry(String scope, String label, long at) {
            this.scope = scope == null ? "" : scope;
            this.label = label == null ? "" : label;
            this.at = at;
        }

        /** 范围里指向的对象名；本地与全局没有名字，返回空串。 */
        public String target() {
            // 全局范围写成 "container:*"，前缀相同但它是通配，没有对象名
            if (SCOPE_ALL.equals(scope)) {
                return "";
            }
            if (scope.startsWith("container:")) {
                return scope.substring("container:".length());
            }
            return "";
        }

        /** 这条改动是否会影响该容器（含「所有容器」）。 */
        public boolean touches(String container) {
            return SCOPE_ALL.equals(scope)
                    || (container != null && scope.equals(scopeOf(container)));
        }

        /**
         * 只比范围与标签：同一条改动再次登记时要替换旧记录而不是并列两条，
         * 时刻不同不代表它们是两件事。
         */
        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Entry)) {
                return false;
            }
            Entry e = (Entry) o;
            return scope.equals(e.scope) && label.equals(e.label);
        }

        @Override
        public int hashCode() {
            return scope.hashCode() * 31 + label.hashCode();
        }
    }

    /**
     * 一条活会话：属于哪个容器 + 什么时候起的。
     *
     * <p>{@code container} 为空串表示本地 Shell。只有活会话参与判定——已经退出
     * 的会话谈不上「还在用旧配置」。
     */
    public static final class Live {
        public final String container;
        public final long startedAt;

        public Live(String container, long startedAt) {
            this.container = container == null ? "" : container;
            this.startedAt = startedAt;
        }
    }

    /** 某个容器的范围键。 */
    public static String scopeOf(String container) {
        return "container:" + container;
    }

    /* -------------------- 纯逻辑（桌面可测） -------------------- */

    public static String encode(List<Entry> entries) {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) {
            if (e.label.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(e.scope).append(SEP).append(e.label).append(SEP).append(e.at);
        }
        return sb.toString();
    }

    public static List<Entry> decode(String raw) {
        List<Entry> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String line : raw.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] f = line.split(String.valueOf(SEP), -1);
            String scope = f.length > 0 ? f[0] : "";
            String label = f.length > 1 ? f[1] : "";
            long at = 0L;
            if (f.length > 2) {
                try {
                    at = Long.parseLong(f[2]);
                } catch (NumberFormatException ignored) {
                    // 时刻坏了不影响这条改动本身，按旧格式处理
                    at = 0L;
                }
            }
            out.add(new Entry(scope, label, at));
        }
        return out;
    }

    /** 加一条（同范围同标签只留一条，时刻更新为现在）。返回新的列表，不改入参。 */
    public static List<Entry> plus(List<Entry> entries, String scope, String label) {
        return plus(entries, scope, label, System.currentTimeMillis());
    }

    /** 带显式时刻的版本：桌面回归要能构造「登记早于 / 晚于会话启动」两种形态。 */
    public static List<Entry> plus(List<Entry> entries, String scope, String label, long at) {
        List<Entry> out = new ArrayList<>(entries);
        Entry add = new Entry(scope, label, at);
        out.remove(add);
        out.add(add);
        return out;
    }

    /** 去掉某个范围的条目（不动别的）。返回新的列表，不改入参。 */
    public static List<Entry> dropScope(List<Entry> entries, String scope) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (!e.scope.equals(scope)) {
                out.add(e);
            }
        }
        return out;
    }

    /** 去掉某个范围里的一条标签（换镜像把启动配置清回默认时用）。 */
    public static List<Entry> dropLabel(List<Entry> entries, String scope, String label) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (!(e.scope.equals(scope) && e.label.equals(label))) {
                out.add(e);
            }
        }
        return out;
    }

    /**
     * 会话集合变了（新起 / 退出 / 摘 tab）就重算哪些登记还成立。
     *
     * <p>判据只有一条：**这个范围下还有没有一个「比登记时刻更早启动」的活会话**。
     *
     * <ul>
     *   <li>有 → 它读的还是旧配置，留着；</li>
     *   <li>有活会话且都比登记时刻晚 → 它们读的就是新配置，销账；</li>
     *   <li>这个范围下一条活会话都没有 → 留着。此时没有「用着旧配置的会话」，
     *       但登记本身是用户刚改完还没看到生效的提醒，且落盘跨重启有效——
     *       不能在没有任何会话时把它悄悄吃掉（真机上「改完绑定目录、重启应用，
     *       待应用条数还在」是被验收过的行为）。</li>
     * </ul>
     *
     * <p>为什么不能像早期那样「新会话一起来就销掉同范围的条目」：
     * <ol>
     *   <li>全局条目（{@code container:*}）根本没有「同范围的新会话」——它落在
     *       每个容器上。早先它永远不销账，于是「一个容器都没有时挂了全局绑定，
     *       再新建容器」会一直显示「待应用 N」，而挂载其实已经生效；</li>
     *   <li>同一个容器开两个 tab（一个改配置前、一个改配置后）时，后起的那个
     *       会把条目销掉，可先起的那个仍在用旧配置。</li>
     * </ol>
     *
     * <p>纯函数：输入输出都只是列表，桌面回归直接覆盖三种范围 × 新旧会话。
     */
    public static List<Entry> settle(List<Entry> entries, List<Live> live) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (stillPending(e, live)) {
                out.add(e);
            }
        }
        return out;
    }

    private static boolean stillPending(Entry e, List<Live> live) {
        boolean any = false;
        for (Live s : live) {
            if (!(SCOPE_ALL.equals(e.scope)
                    ? !s.container.isEmpty()
                    : e.scope.equals(s.container.isEmpty() ? SCOPE_LOCAL : scopeOf(s.container)))) {
                continue;
            }
            any = true;
            // at <= 0：旧格式（读入时已补时刻），按「登记早于一切会话」处理
            if (e.at <= 0 || s.startedAt < e.at) {
                return true;
            }
        }
        return !any;
    }

    /* -------------------- 读写 -------------------- */

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 整体覆盖：应用掉一部分改动后，把剩下的写回去。 */
    public static void set(Context ctx, List<Entry> entries) {
        String raw = encode(entries);
        if (raw.isEmpty()) {
            prefs(ctx).edit().remove(KEY).apply();
        } else {
            prefs(ctx).edit().putString(KEY, raw).apply();
        }
    }

    public static void mark(Context ctx, String scope, String label) {
        List<Entry> list = plus(list(ctx), scope, label);
        prefs(ctx).edit().putString(KEY, encode(list)).apply();
    }

    public static List<Entry> list(Context ctx) {
        List<Entry> list = decode(prefs(ctx).getString(KEY, ""));
        boolean legacy = false;
        long now = System.currentTimeMillis();
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).at <= 0) {
                Entry e = list.get(i);
                list.set(i, new Entry(e.scope, e.label, now));
                legacy = true;
            }
        }
        if (legacy) {
            // 旧记录补时刻并落盘：不补的话它永远算「很久以前」，一张新会话也销不掉
            set(ctx, list);
        }
        return list;
    }

    public static int count(Context ctx) {
        return list(ctx).size();
    }

    public static void clear(Context ctx) {
        prefs(ctx).edit().remove(KEY).apply();
    }

    /** 某个范围整体作废：容器被删后，它名下的改动没有「应用」的机会了。 */
    public static void dropScope(Context ctx, String scope) {
        List<Entry> before = list(ctx);
        List<Entry> after = dropScope(before, scope);
        if (after.size() != before.size()) {
            set(ctx, after);
        }
    }

    /** 某个范围里的一条标签作废：换镜像会把启动配置清回默认，旧的登记不再描述现状。 */
    public static void dropLabel(Context ctx, String scope, String label) {
        List<Entry> before = list(ctx);
        List<Entry> after = dropLabel(before, scope, label);
        if (after.size() != before.size()) {
            set(ctx, after);
        }
    }

    /**
     * 当前这一屏能不能应用这条改动。
     *
     * <p>「应用并重启」只重启看得见的会话：容器模式下是当前活动容器，本地模式下是
     * 本地 Shell。别的容器的会话此刻不在眼前，重启它等于暗杀用户可能在用的 tab；
     * 本地改动在容器模式下重启容器也不会让它生效。所以这类条目留作待应用，等用户
     * 切过去再应用——状态行一直显示「待应用 N」，就不会悄悄丢掉。
     *
     * @param containerMode 当前是不是容器模式
     * @param activeContainer 容器模式下的活动容器名（其它模式下可为 null）
     */
    public static boolean appliesNow(Entry e, boolean containerMode, String activeContainer) {
        if (containerMode) {
            return SCOPE_ALL.equals(e.scope)
                    || (activeContainer != null && e.scope.equals(scopeOf(activeContainer)));
        }
        return SCOPE_LOCAL.equals(e.scope);
    }
}
