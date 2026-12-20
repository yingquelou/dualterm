package dev.dualterm.container;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一个目标（某个容器，或本地 Shell）的命名启动配置集合。
 *
 * <p>当前生效的配置仍单独存在原来的 prefs 键里（容器 {@code start_cfg_<名>} /
 * 本地 {@code local_start_cfg}），运行时读的始终只有那一份；本类只管「用户存下来的
 * 备选配置」，供启动配置对话框载入 / 删除，用户选中其中一个并按保存后才改写当前配置。
 * 这样启动路径不需要知道「配置有很多套」，旧数据也不需要迁移。
 *
 * <p>序列化按行存：每行 {@code 名称<TAB>配置}，两段都做转义（名称里的制表符、换行、
 * 反斜杠，以及配置本身的多行文本），所以名称和命令里带什么字符都不会把格式写坏。
 * 纯 Java（不碰 Context），桌面 JVM 可测。
 */
public final class StartProfiles {

    public static final StartProfiles EMPTY = new StartProfiles(new ArrayList<>());

    /** 一条命名配置；名字与内容均不可变。 */
    public static final class Entry {
        public final String name;
        public final StartConfig cfg;

        Entry(String name, StartConfig cfg) {
            this.name = name;
            this.cfg = cfg;
        }
    }

    private final List<Entry> entries;

    private StartProfiles(List<Entry> entries) {
        this.entries = entries;
    }

    public List<Entry> entries() {
        return Collections.unmodifiableList(entries);
    }

    public int size() {
        return entries.size();
    }

    /** 按名称查（去掉首尾空白后比较）；没有返回 null。 */
    public Entry find(String name) {
        String key = name == null ? "" : name.trim();
        if (key.isEmpty()) {
            return null;
        }
        for (Entry e : entries) {
            if (e.name.equals(key)) {
                return e;
            }
        }
        return null;
    }

    /**
     * 当前生效配置命中的已保存配置名；没有同内容项返回空串。
     * 用于打开对话框时回填名称，以及判断「当前是不是某个命名配置」。
     */
    public String matchName(StartConfig cfg) {
        if (cfg == null) {
            return "";
        }
        String target = cfg.serialize();
        for (Entry e : entries) {
            if (e.cfg.serialize().equals(target)) {
                return e.name;
            }
        }
        return "";
    }

    /** 新增或同名覆盖（保持原位置）；空名称直接忽略，配置按给定值存。 */
    public StartProfiles put(String name, StartConfig cfg) {
        String key = name == null ? "" : name.trim();
        if (key.isEmpty() || cfg == null) {
            return this;
        }
        List<Entry> next = new ArrayList<>(entries);
        for (int i = 0; i < next.size(); i++) {
            if (next.get(i).name.equals(key)) {
                next.set(i, new Entry(key, cfg));
                return new StartProfiles(next);
            }
        }
        next.add(new Entry(key, cfg));
        return new StartProfiles(next);
    }

    /** 按名称删除；不存在原样返回。 */
    public StartProfiles remove(String name) {
        String key = name == null ? "" : name.trim();
        if (key.isEmpty()) {
            return this;
        }
        List<Entry> next = new ArrayList<>(entries);
        boolean changed = false;
        for (int i = next.size() - 1; i >= 0; i--) {
            if (next.get(i).name.equals(key)) {
                next.remove(i);
                changed = true;
            }
        }
        return changed ? new StartProfiles(next) : this;
    }

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(StartConfig.escape(e.name)).append('\t')
                    .append(StartConfig.escape(e.cfg.serialize()));
        }
        return sb.toString();
    }

    /** 损坏的数据逐行跳过；没有任何合法条目时返回 {@link #EMPTY}。 */
    public static StartProfiles parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            return EMPTY;
        }
        StartProfiles out = EMPTY;
        for (String rawLine : raw.split("\n")) {
            String line = rawLine.endsWith("\r")
                    ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            if (line.isEmpty()) {
                continue;
            }
            int tab = line.indexOf('\t');
            if (tab <= 0) {
                continue;
            }
            String name = StartConfig.unescape(line.substring(0, tab)).trim();
            if (name.isEmpty()) {
                continue;
            }
            String payload = StartConfig.unescape(line.substring(tab + 1));
            if (payload.isEmpty()) {
                continue;
            }
            out = out.put(name, StartConfig.parse(payload));
        }
        return out;
    }
}
