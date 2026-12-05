package dev.dualterm.container;

import java.io.File;
import java.util.TimeZone;

/**
 * 容器的时区取值。
 *
 * <p>不注入的后果很具体：容器里 {@code date} 恒是 UTC，日志时间比手机上看到的
 * 差 8 小时，{@code cron}、{@code apt} 的日期校验、{@code tar} 的时间戳全部跟着偏。
 * 之前只注入了 {@code LANG} 没注入 {@code TZ}，就是这个状态。
 *
 * <p>两条来源，优先用能表达夏令时的那条：
 * <ol>
 *   <li>rootfs 里存在 {@code /usr/share/zoneinfo/<区名>} → 直接给区名
 *       （{@code TZ=Asia/Shanghai}），夏令时与历史偏移都由 tzdata 负责。
 *       精简镜像通常没装 tzdata，所以这条多数时候不成立。</li>
 *   <li>否则给 POSIX 偏移，区名放尖括号（东八区 {@code TZ=<UTC+8>-8}），
 *       固定偏移、不含夏令时。</li>
 * </ol>
 *
 * <p>为什么区名要加尖括号：实测 Android 12 的 musl 下 {@code TZ=UTC-8} 会把时间
 * 算对、但 {@code date} 的缩写打印成 {@code UTC}——本地时间顶着 UTC 的标签，
 * 看日志的人会误判 8 小时。加尖括号后 {@code date} 打印 {@code UTC+8}，无歧义。
 * 注意 POSIX 偏移的符号是反的：{@code <UTC+8>-8} 表示「本地时间 = UTC + 8」。
 */
public final class Tz {

    private Tz() {
    }

    /** POSIX 形式的固定偏移：东八区得到 {@code <UTC+8>-8}，整点省略分钟。 */
    public static String posix(TimeZone tz, long now) {
        int minutes = tz.getOffset(now) / 60000;
        if (minutes == 0) {
            return "UTC";
        }
        int abs = Math.abs(minutes);
        int h = abs / 60;
        int m = abs % 60;
        String tail = m == 0 ? "" : ":" + (m < 10 ? "0" + m : String.valueOf(m));
        // 名字写真实方向（+8），偏移写 POSIX 方向（-8）；两处符号相反是规范要求
        String name = "<UTC" + (minutes > 0 ? "+" : "-") + h + tail + ">";
        return name + (minutes > 0 ? "-" : "+") + h + tail;
    }

    /**
     * 容器该用的 TZ 值：rootfs 里有对应 zoneinfo 就给区名，否则给固定偏移。
     *
     * @param rootfs 容器根目录（用来判断 tzdata 在不在）
     */
    public static String forContainer(File rootfs, TimeZone tz, long now) {
        String id = tz.getID();
        if (rootfs != null && id != null && id.indexOf('/') > 0) {
            // 区名要过滤：getID() 可能返回 "GMT+08:00" 这种合成名，不能当路径用
            if (new File(new File(rootfs, "usr/share/zoneinfo"), id).isFile()) {
                return id;
            }
        }
        return posix(tz, now);
    }
}
