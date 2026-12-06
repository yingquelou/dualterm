import dev.dualterm.util.StoragePath;

import java.util.HashMap;
import java.util.Map;

/**
 * 绑定目录「浏览」按钮的路径还原（桌面 JVM，只测纯字符串逻辑）。
 *
 * <p>系统目录选择器给的是 {@code content://.../tree/primary%3ADownload} 这种树 URI，
 * 而 proot 的 {@code -b} 只认 {@code /sdcard/Download} 这样的真实路径。中间的换算是把
 * document id 拼回绝对路径，规则全在 {@link StoragePath}。这里盯两件事：该还原的要
 * 一字不差地还原（内置存储、SD 卡、「下载」、文档根）；映射不出来的必须返回 null，
 * 不能猜——猜出来的路径会让容器挂到别处，或者干脆挂不上还看不出为什么。
 */
public class PathTest {

    private static final String PRIMARY = "/storage/emulated/0";

    private static int pass = 0;
    private static int fail = 0;

    public static void main(String[] args) {
        testPrimary();
        testHome();
        testRemovable();
        testRaw();
        testReject();
        testParentSegment();

        System.out.println("----");
        System.out.println(pass + " PASS, " + fail + " FAIL");
        if (fail > 0) {
            System.exit(1);
        }
    }

    /* -------------------- 内置存储 -------------------- */

    static void testPrimary() {
        eq("primary:Download", PRIMARY + "/Download", map("primary:Download"));
        eq("primary: 多级", PRIMARY + "/DCIM/Camera", map("primary:DCIM/Camera"));
        eq("primary: 空 = 根", PRIMARY, map("primary:"));
        eq("primary: 尾斜杠去掉", PRIMARY + "/Download", map("primary:Download/"));
        eq("前后空白", PRIMARY + "/Music", map("  primary:Music  "));
    }

    /* -------------------- 文档根 -------------------- */

    static void testHome() {
        eq("home: 无子路径", PRIMARY + "/Documents", map("home"));
        eq("home: 带子路径", PRIMARY + "/Documents/notes", map("home:notes"));
    }

    /* -------------------- 可移动卷 -------------------- */

    static void testRemovable() {
        Map<String, String> vols = new HashMap<>();
        vols.put("1a2b-3c4d", "/storage/1A2B-3C4D");
        eq("SD 卡根", "/storage/1A2B-3C4D", map("1A2B-3C4D:", vols));
        eq("SD 卡子目录", "/storage/1A2B-3C4D/Music", map("1A2B-3C4D:Music", vols));
        eq("UUID 不分大小写", "/storage/1A2B-3C4D/Music", map("1a2b-3c4d:Music", vols));
    }

    /* -------------------- raw: 直给绝对路径 -------------------- */

    static void testRaw() {
        eq("raw 绝对路径", PRIMARY + "/Download", map("raw:" + PRIMARY + "/Download"));
        eq("raw 根", PRIMARY, map("raw:" + PRIMARY + "/"));
        eq("raw 相对路径拒绝", null, map("raw:Download"));
    }

    /* -------------------- 映射不出来 -------------------- */

    static void testReject() {
        eq("null", null, StoragePath.fromDocumentId(null, PRIMARY, null));
        eq("空串", null, map(""));
        eq("只有空白", null, map("   "));
        // 网盘 / 第三方 provider 的 id 是它们自己的编号，没有冒号可分
        eq("不透明 id", null, map("1AbCdEfGh1234567"));
        // 有冒号但前缀不是 primary/home/已知卷
        eq("未知卷", null, map("9999-9999:Music"));
        eq("无卷表", null, StoragePath.fromDocumentId("1A2B-3C4D:Music", PRIMARY, null));
        // 主存储根都拿不到就别硬拼出个相对路径
        eq("无主存储根", null, StoragePath.fromDocumentId("primary:Download", null, null));
        eq("未知前缀", null, map("files:Download"));
    }

    /* -------------------- 越界 -------------------- */

    static void testParentSegment() {
        eq("primary 里的 ..", null, map("primary:../etc"));
        eq("子路径里的 ..", null, map("primary:Download/../../etc"));
        eq("raw 里的 ..", null, map("raw:" + PRIMARY + "/../etc"));
        // 文件名里带两个点但不是 .. 段，属于正常名字
        eq("a..b 不是越界", PRIMARY + "/a..b", map("primary:a..b"));
    }

    /* -------------------- 工具 -------------------- */

    static String map(String docId) {
        return map(docId, null);
    }

    static String map(String docId, Map<String, String> vols) {
        return StoragePath.fromDocumentId(docId, PRIMARY, vols);
    }

    static void eq(String name, String expect, String actual) {
        boolean same = expect == null ? actual == null : expect.equals(actual);
        if (same) {
            pass++;
            System.out.println("PASS  " + name);
        } else {
            fail++;
            System.out.println("FAIL  " + name + "  期望 " + q(expect) + " 实际 " + q(actual));
        }
    }

    static String q(String s) {
        return s == null ? "null" : "\"" + s + "\"";
    }
}
