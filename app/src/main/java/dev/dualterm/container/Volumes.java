package dev.dualterm.container;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

import dev.dualterm.R;
import java.util.ArrayList;
import java.util.List;

/**
 * 容器绑定目录（volume）配置，两级：全局 + 单个容器专属。
 *
 * <p>只有全局一层时，「给某个容器挂一个项目目录」要先把全局列表改一遍、用完再改回来；
 * 而全局列表一改，所有容器下次启动都跟着变。两级之后：全局放「每个容器都该看见」
 * 的东西（下载目录、共享盘），专属放「只给这个容器」的挂载，两者在启动时合并，
 * 专属覆盖同目标路径的全局项。
 *
 * <p>存成一行一条："宿主路径|容器内路径"，容器内路径为空表示按原路径挂载。
 * 全局存 {@code volumes}，专属存 {@code volumes_<容器名>}。
 * 只做数据与校验，真正拼 proot -b / docker -v 参数在各自的 Runtime 里。
 *
 * <p>注意：绑定的是宿主真实目录，容器内对该目录的写入会直接落到宿主的文件上，
 * 这是"共享目录"而不是"复制一份"——所以别把 /data 之类的系统目录绑进去。
 */
public final class Volumes {

    private static final String PREF = "dualterm";
    private static final String KEY = "volumes";
    private static final String SEP = "|";

    private Volumes() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 全局列表与某个容器专属列表各自的存储键；container 为空即全局。 */
    private static String keyFor(String container) {
        return (container == null || container.isEmpty()) ? KEY : KEY + "_" + container;
    }

    /** 全局绑定。 */
    public static List<String[]> list(Context ctx) {
        return list(ctx, null);
    }

    /** 某个容器的专属绑定；container 为空即全局。 */
    public static List<String[]> list(Context ctx, String container) {
        List<String[]> out = new ArrayList<>();
        String raw = prefs(ctx).getString(keyFor(container), "");
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String line : raw.split("\n")) {
            String s = line.trim();
            if (s.isEmpty()) {
                continue;
            }
            int bar = s.indexOf(SEP);
            if (bar < 0) {
                out.add(new String[]{s, ""});
            } else {
                out.add(new String[]{s.substring(0, bar), s.substring(bar + 1)});
            }
        }
        return out;
    }

    public static void save(Context ctx, String container, List<String[]> items) {
        StringBuilder sb = new StringBuilder();
        for (String[] item : items) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(item[0]).append(SEP).append(item[1] == null ? "" : item[1]);
        }
        String key = keyFor(container);
        if (sb.length() == 0) {
            // 空列表就清键：别在 prefs 里留一串容器名对应的空条目
            prefs(ctx).edit().remove(key).apply();
        } else {
            prefs(ctx).edit().putString(key, sb.toString()).apply();
        }
    }

    public static void add(Context ctx, String container, String host, String guest) {
        List<String[]> items = list(ctx, container);
        items.add(new String[]{host, guest == null ? "" : guest});
        save(ctx, container, items);
    }

    public static void removeAt(Context ctx, String container, int index) {
        List<String[]> items = list(ctx, container);
        if (index >= 0 && index < items.size()) {
            items.remove(index);
            save(ctx, container, items);
        }
    }

    public static void clear(Context ctx, String container) {
        prefs(ctx).edit().remove(keyFor(container)).apply();
    }

    /**
     * 启动时实际生效的挂载：全局在前、专属在后，同目标路径的全局项被专属项顶掉。
     *
     * <p>顺序有讲究：proot 的多个 -b 落到同一容器路径时后者生效，所以专属必须排在
     * 全局之后；被顶掉的全局项直接剔除而不是留给 proot 自己覆盖——省得日志里出现
     * 两条看起来都在生效的挂载。
     */
    public static List<String[]> effective(Context ctx, String container) {
        return merge(list(ctx), list(ctx, container));
    }

    /** 纯逻辑版本的合并（桌面回归直接测）。 */
    public static List<String[]> merge(List<String[]> global, List<String[]> own) {
        List<String[]> out = new ArrayList<>();
        for (String[] g : global) {
            if (!shadowed(g, own)) {
                out.add(g);
            }
        }
        out.addAll(own);
        return out;
    }

    private static boolean shadowed(String[] item, List<String[]> own) {
        String target = target(item);
        for (String[] o : own) {
            if (target.equals(target(o))) {
                return true;
            }
        }
        return false;
    }

    /** 这条绑定最终落在容器里的路径（容器内路径为空时按宿主同名路径）。 */
    public static String target(String[] item) {
        return (item[1] == null || item[1].isEmpty()) ? item[0] : item[1];
    }

    /** 展示用：/sdcard → /mnt/sdcard */
    public static String label(String[] item) {
        return item[0] + "  →  " + target(item);
    }

    /**
     * 这条绑定在宿主侧是否可用；可用返回 null，否则返回原因。
     *
     * proot 只做路径翻译，真正读文件用的是本应用的 uid/权限，
     * 所以「能绑定」不等于「能读取」——把原因显式标出来，免得容器里报
     * Permission denied 时让人以为是 App 的问题。
     */
    public static int state(String[] item) {
        File f = new File(item[0]);
        if (!f.exists()) {
            return R.string.vol_state_missing;
        }
        if (!f.isDirectory()) {
            return R.string.vol_state_not_dir;
        }
        if (!f.canRead()) {
            return R.string.vol_state_unreadable;
        }
        return 0;
    }

    /** 生成 proot 的 -b 参数值：宿主[:容器内]。宿主机上不存在就返回 null。 */
    public static String prootBindArg(String[] item) {
        if (!new File(item[0]).exists()) {
            return null;
        }
        if (item[1] == null || item[1].isEmpty()) {
            return item[0];
        }
        return item[0] + ":" + item[1];
    }

    /** 生成 docker 的 -v 参数值：宿主:容器内。 */
    public static String dockerVolumeArg(String[] item) {
        return item[0] + ":" + target(item);
    }

    /** 常见候选路径，给添加对话框做提示。 */
    public static String[] suggestions() {
        return new String[]{
                "/sdcard",
                "/sdcard/Download",
                "/storage/emulated/0/Documents",
                "/data/local/tmp"
        };
    }
}
