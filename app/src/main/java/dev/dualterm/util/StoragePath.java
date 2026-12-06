package dev.dualterm.util;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;

import java.io.File;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 系统目录选择器（SAF）给的 {@code content://} 树 URI → 真实宿主路径。
 *
 * <p>绑定挂载要的是路径：proot 的 {@code -b} 只认 {@code /sdcard/Download} 这种位置，
 * 不认 {@code content://com.android.externalstorage.documents/tree/primary%3ADownload}。
 * 所以在选择器回来时把树 URI 里的 document id 还原成绝对路径，填进输入框——
 * 用户仍然可以手改，选择器只是省掉打字。
 *
 * <p>document id 的形态由各自的 DocumentsProvider 决定，这里只认能落到真实目录上的三种：
 * <ul>
 *   <li>{@code primary:Download} —— 内置存储，根是 {@code /storage/emulated/0}；</li>
 *   <li>{@code 1A2B-3C4D:Music} —— 可移动卷（SD 卡 / U 盘），前缀是卷的 UUID；</li>
 *   <li>{@code raw:/storage/...} —— 「下载」这类根直接给出绝对路径；</li>
 *   <li>{@code home:} —— 界面上的「文档」根，落在内置存储的 {@code Documents}。</li>
 * </ul>
 * 其它来源（网盘、相册、第三方 provider）的 id 是它们自己的编号，映射不出来的返回
 * {@code null}，由调用方提示「手动输入」——猜一个路径比报错更糟。
 *
 * <p>映射是纯字符串逻辑，不碰 Context（卷列表由调用方查好传进来），这样桌面回归能直接测。
 */
public final class StoragePath {

    private StoragePath() {
    }

    /** 从目录选择器返回的树 URI 还原宿主路径；还原不了返回 {@code null}。 */
    public static String fromTreeUri(Context ctx, Uri treeUri) {
        if (ctx == null || treeUri == null) {
            return null;
        }
        String docId;
        try {
            docId = DocumentsContract.getTreeDocumentId(treeUri);
        } catch (RuntimeException e) {
            // 不是树 URI（普通 document URI，或 path 段不足），当作映射不出来
            return null;
        }
        return fromDocumentId(docId, primaryRoot(), volumeDirs(ctx));
    }

    /**
     * 纯逻辑：document id → 绝对路径。
     *
     * @param primaryRoot 内置存储根（通常是 {@code /storage/emulated/0}）
     * @param volumeDirs  可移动卷 UUID（小写）→ 挂载目录；可为空
     * @return 绝对路径；映射不了返回 {@code null}
     */
    public static String fromDocumentId(String docId, String primaryRoot,
                                        Map<String, String> volumeDirs) {
        if (docId == null) {
            return null;
        }
        String id = docId.trim();
        if (id.isEmpty()) {
            return null;
        }
        // 「下载」根的 id 直接就是绝对路径：raw:/storage/emulated/0/Download
        if (id.startsWith("raw:")) {
            String abs = id.substring(4);
            if (!abs.startsWith("/") || hasParentSegment(abs)) {
                return null;
            }
            return trimSlash(abs);
        }
        int colon = id.indexOf(':');
        String prefix = colon < 0 ? id : id.substring(0, colon);
        String rest = colon < 0 ? "" : id.substring(colon + 1);
        if (hasParentSegment(rest)) {
            return null;
        }
        String root;
        if ("home".equals(prefix)) {
            root = join(primaryRoot, "Documents");
        } else if ("primary".equals(prefix)) {
            root = primaryRoot;
        } else {
            String key = prefix.toLowerCase(Locale.ROOT);
            root = volumeDirs == null ? null : volumeDirs.get(key);
        }
        if (root == null) {
            return null;
        }
        return trimSlash(join(root, rest));
    }

    /** 内置存储根。 */
    @SuppressWarnings("deprecation") // getExternalStorageDirectory：从 API 29 起被标记过时，但返回值仍是主存储的真实路径
    private static String primaryRoot() {
        File dir = Environment.getExternalStorageDirectory();
        return dir == null ? null : dir.getAbsolutePath();
    }

    /** 可移动卷的 UUID → 挂载目录。取不到的卷不放进表里，映射时自然返回 null。 */
    private static Map<String, String> volumeDirs(Context ctx) {
        Map<String, String> out = new HashMap<>();
        try {
            StorageManager sm = (StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
            if (sm == null) {
                return out;
            }
            for (StorageVolume v : sm.getStorageVolumes()) {
                String uuid = v.getUuid();
                if (uuid == null || uuid.isEmpty()) {
                    continue;
                }
                String dir = null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    File d = v.getDirectory();
                    if (d != null) {
                        dir = d.getAbsolutePath();
                    }
                }
                if (dir == null) {
                    // API 29 及以下拿不到 getDirectory()：可移动卷的标准挂载点就是 /storage/<UUID>
                    dir = "/storage/" + uuid;
                }
                out.put(uuid.toLowerCase(Locale.ROOT), dir);
            }
        } catch (RuntimeException ignored) {
            // 卷列表拿不到就只剩内置存储可用，不值得把选择器整条路废掉
        }
        return out;
    }

    private static String join(String root, String rest) {
        if (root == null) {
            return null;
        }
        String a = trimSlash(root);
        String b = trimSlash(rest);
        if (b.isEmpty()) {
            return a;
        }
        return a.isEmpty() ? b : a + "/" + b;
    }

    private static String trimSlash(String p) {
        if (p == null) {
            return null;
        }
        int end = p.length();
        while (end > 0 && p.charAt(end - 1) == '/') {
            end--;
        }
        int start = 0;
        while (start < end && p.charAt(start) == '/') {
            start++;
        }
        String s = p.substring(start, end);
        return p.startsWith("/") ? "/" + s : s;
    }

    /** 含 {@code ..} 的段一律拒绝：拼出来的路径必须还在它自己那棵树下。 */
    private static boolean hasParentSegment(String path) {
        if (path == null) {
            return false;
        }
        for (String seg : path.split("/")) {
            if ("..".equals(seg)) {
                return true;
            }
        }
        return false;
    }
}
