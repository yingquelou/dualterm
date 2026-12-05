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
 * <p>纯数据：{@link #encode}/{@link #decode} 与 {@link Entry#describe()} 不带
 * Android 依赖，桌面回归可以直接测；Context 只出现在读写入口里。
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

    /** 一条待生效的改动：作用范围 + 人话标签。 */
    public static final class Entry {
        public final String scope;
        public final String label;

        public Entry(String scope, String label) {
            this.scope = scope == null ? "" : scope;
            this.label = label == null ? "" : label;
        }

        /** 给人看的一行：<容器名> · <改了什么>；全局与本地各有一个前缀。 */
        public String describe() {
            if (SCOPE_LOCAL.equals(scope)) {
                return "本地 Shell · " + label;
            }
            if (SCOPE_ALL.equals(scope)) {
                return "所有容器 · " + label;
            }
            if (scope.startsWith("container:")) {
                return scope.substring("container:".length()) + " · " + label;
            }
            return label;
        }

        /** 这条改动是否会影响该容器（含「所有容器」）。 */
        public boolean touches(String container) {
            return SCOPE_ALL.equals(scope)
                    || (container != null && scope.equals(scopeOf(container)));
        }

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
            sb.append(e.scope).append(SEP).append(e.label);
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
            int tab = line.indexOf(SEP);
            if (tab < 0) {
                out.add(new Entry("", line));
            } else {
                out.add(new Entry(line.substring(0, tab), line.substring(tab + 1)));
            }
        }
        return out;
    }

    /** 加一条（同范围同标签只留一条）。返回新的列表，不改入参。 */
    public static List<Entry> plus(List<Entry> entries, String scope, String label) {
        List<Entry> out = new ArrayList<>(entries);
        Entry add = new Entry(scope, label);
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

    /**
     * 某个会话刚启动：它读的是当前配置，落在它身上的待应用条目就此销账。
     *
     * @param container 为空 = 本地 Shell；否则是该容器名
     *
     * <p>只销自己这一条线：`container:*`（全局改动）不销——别的容器还在用旧配置，
     * 得等它自己重启或用户点「已手动重启过」。
     */
    public static void settle(Context ctx, String container) {
        String scope = (container == null || container.isEmpty()) ? SCOPE_LOCAL : scopeOf(container);
        List<Entry> before = list(ctx);
        List<Entry> after = dropScope(before, scope);
        if (after.size() != before.size()) {
            set(ctx, after);
        }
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
        return decode(prefs(ctx).getString(KEY, ""));
    }

    public static int count(Context ctx) {
        return list(ctx).size();
    }

    public static void clear(Context ctx) {
        prefs(ctx).edit().remove(KEY).apply();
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
