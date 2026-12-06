package dev.dualterm.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

import dev.dualterm.R;
import dev.dualterm.container.ContainerBootstrap;
import dev.dualterm.container.ContainerRuntime;
import dev.dualterm.container.Containers;
import dev.dualterm.container.ImageImporter;
import dev.dualterm.container.Volumes;
import dev.dualterm.util.StoragePath;

/**
 * 容器 / 镜像 / 绑定目录的对话框集合（从 MainActivity 拆出）。
 *
 * <p>这里只做「装配 + 后台任务编排」，数据读写仍在 {@link Containers} /
 * {@link Volumes} / {@link ImageImporter}；与主界面有关的部分（模式 chip、
 * 会话启停、覆盖层、提示、控制台入口）通过 {@link Host} 交回宿主。
 *
 * <p>拆分目的：这些对话框合计约 700 行，只依赖容器数据层与少量宿主能力，
 * 与 tab / 会话状态零耦合，是 MainActivity 里最容易整块搬走的部分。
 */
public final class ContainerDialogs {

    /** 从 tar 导入镜像时向系统文件选择器发起的请求码。 */
    public static final int REQ_IMPORT_TAR = 3301;

    /** 绑定目录里点「浏览」时向系统目录选择器发起的请求码。 */
    public static final int REQ_VOLUME_DIR = 3302;

    /** 宿主只提供行为，不提供视图。 */
    public interface Host {
        /** 对话框用的 Context（必须是 Activity，AlertDialog 要用它的主题）。 */
        Context context();

        /** 后台任务用的全局 Context。 */
        Context appContext();

        /** 单线程后台执行器（与宿主共用，退出时统一收口）。 */
        ExecutorService background();

        /** 长 IO 专用执行器（拉取 / 导入共用一条）：不堵启动、创建等短任务。 */
        ExecutorService ioLong();

        /** 回到 UI 线程（等价于 Activity.runOnUiThread）。 */
        void runOnUi(Runnable r);

        /** 非模态进度条：显示 / 更新文案 / 隐藏（不遮屏，菜单与会话照常可用）。 */
        void showProgress(String message);

        void updateProgress(String message);

        void hideProgress();

        void toast(String message);

        void showError(String title, String message);

        boolean allFilesAccess();

        void startForResult(Intent intent, int requestCode);

        boolean inContainerMode();

        /** 把「当前模式」记成容器（内存 + 落盘），不动会话。 */
        void applyContainerMode();

        /** 刷新顶栏模式 chip。 */
        void refreshModeChip();

        /** 允许下一轮容器启动再做一次「坏容器 → 换一个」的兜底。 */
        void resetFallback();

        void startContainer(String name);

        /** 掐掉某个容器的全部 tab（停止 / 删除 / 重建容器前）。 */
        void stopContainerTabs(String name);

        void updateStatus(String extra);

        /**
         * 记一项「已保存、待重启才生效」的改动。
         *
         * <p>原来这里是一个 {@code restartContainerMode()}：加一条绑定就把正在跑的
         * 容器掐掉重开。改一个挂载不该付整条会话的代价，何况用户可能正在里面跑东西。
         * 现在只登记，由菜单里那一条统一应用。
         */
        void markPending(String scope, int labelRes);

        void openConsole();
    }

    private final Host host;

    /** 正在拉取的 tag（主线程访问）：进度条不遮屏后，防同一镜像被重复点两次。 */
    private final java.util.Set<String> pulling = new java.util.HashSet<>();

    /** 当前打开的容器管理面板：删除 / 新建 / 拉取完成后要就地重绘，已收起则忽略。 */
    private ContainerSheet sheet;

    /**
     * 刚点过「浏览」的宿主路径输入框：目录选择器回来时往这里回填。
     *
     * <p>选择器是另一个 Activity，对话框在它后面一直开着，所以回填目标要跨这一趟
     * 记住；对话框关掉（或换了目标）就置空，免得往已销毁的视图上写。
     */
    private EditText pendingVolumeHost;

    public ContainerDialogs(Host host) {
        this.host = host;
    }

    /**
     * 容器运行状态变了（起来或退出）：列表正开着就重建一次。
     *
     * <p>在属性页点「启动并切换」时，列表是压在下面的另一个窗口——它不会因为上面
     * 关掉就重新读一次数据，于是明明在跑的容器一直挂着「已停止」。
     */
    public void reloadContainerSheet() {
        if (sheet != null) {
            sheet.reloadIfShowing();
        }
    }

    /* -------------------- 绑定目录（volumes） -------------------- */

    /** 全局绑定目录（菜单入口）。 */
    public void showVolumesDialog() {
        showVolumesDialog(null, null);
    }

    /**
     * 绑定目录，两个层级同一个界面。
     *
     * @param container 为空 = 全局（对所有容器生效）；否则 = 仅这个容器的专属绑定
     *
     * <p>为什么把专属塞进同一个对话框：两级绑定是同一件事的两个范围，分成两个界面
     * 后用户看不出「这个容器的挂载到底有几条、哪条来自全局」。这里按「本容器」与
     * 「全局（只读）」两段列在一起，专属可删、全局给一句「去菜单里改」，界面本身
     * 就把层级关系讲清楚了。
     */
    public void showVolumesDialog(final String container) {
        showVolumesDialog(container, null);
    }

    /**
     * @param onChanged 任意一次增删后回调（对话框可能还开着）；用来让属性页那一行
     *                  立刻反映条数，而不是等对话框关掉
     */
    public void showVolumesDialog(final String container, final Runnable onChanged) {
        final Context ctx = host.context();
        final boolean scoped = container != null && !container.isEmpty();
        final List<String[]> own = Volumes.list(ctx, container);
        final List<String[]> globals = scoped ? Volumes.list(ctx) : new java.util.ArrayList<String[]>();
        AlertDialog.Builder builder = new AlertDialog.Builder(ctx);
        builder.setTitle(scoped
                ? ctx.getString(R.string.vol_title_scoped, container)
                : ctx.getString(R.string.vol_title_global));

        if (own.isEmpty() && globals.isEmpty()) {
            builder.setMessage(scoped
                    ? ctx.getString(R.string.vol_empty_scoped, container)
                    : ctx.getString(R.string.vol_empty_global));
        } else {
            final List<String> labels = new java.util.ArrayList<>();
            for (int i = 0; i < own.size(); i++) {
                int st = Volumes.state(own.get(i));
                // 正常行不加 ✓ 前缀：没有 ⚠ 就是正常，「每条都挂得上」不该逐条播报。
                // ⚠ 保留——它是这条绑定真的会失败（路径不存在 / 不是目录 / 读不到），
                // 属于内容而非装饰。
                labels.add((st == 0 ? "" : "⚠ " + ctx.getString(st) + " · ")
                        + Volumes.label(own.get(i))
                        + (scoped ? ctx.getString(R.string.vol_tag_own) : ""));
            }
            for (int i = 0; i < globals.size(); i++) {
                int st = Volumes.state(globals.get(i));
                labels.add((st == 0 ? "" : "⚠ " + ctx.getString(st) + " · ")
                        + Volumes.label(globals.get(i))
                        + ctx.getString(R.string.vol_tag_global));
            }
            builder.setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    if (which < own.size()) {
                        confirmRemoveVolume(container, own, which, onChanged);
                    } else {
                        host.toast(ctx.getString(R.string.vol_global_readonly));
                    }
                }
            });
        }

        builder.setPositiveButton(scoped
                        ? ctx.getString(R.string.vol_add_scoped)
                        : ctx.getString(R.string.vol_add_global),
                new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        showAddVolumeDialog(container, onChanged);
                    }
                });
        if (!own.isEmpty()) {
            builder.setNeutralButton(scoped
                            ? ctx.getString(R.string.vol_clear_scoped)
                            : ctx.getString(R.string.vol_clear_global),
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            Volumes.clear(host.context(), container);
                            markVolumesPending(container);
                            host.toast(ctx.getString(scoped
                                    ? R.string.vol_cleared_scoped : R.string.vol_cleared_all));
                            if (onChanged != null) {
                                onChanged.run();
                            }
                        }
                    });
        }
        builder.setNegativeButton(R.string.dlg_close, null);
        android.app.AlertDialog dialog = builder.show();
        if (onChanged != null) {
            // 再挂一次 dismiss：增删已经就地刷新过了，这里兜「对话框关掉时状态有变」的情况
            dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(DialogInterface d) {
                    onChanged.run();
                }
            });
        }
    }

    /** 绑定改动一律「记录待生效」，不再自动重启容器。 */
    private void markVolumesPending(String container) {
        if (container == null || container.isEmpty()) {
            host.markPending(dev.dualterm.util.PendingRestart.SCOPE_ALL, R.string.pending_volumes_all);
        } else {
            host.markPending(dev.dualterm.util.PendingRestart.scopeOf(container), R.string.pending_volumes);
        }
    }

    private void confirmRemoveVolume(final String container, final List<String[]> items,
                                     final int index, final Runnable onChanged) {
        new AlertDialog.Builder(host.context())
                .setTitle(R.string.vol_remove_title)
                .setMessage(host.context().getString(R.string.vol_remove_body,
                        Volumes.label(items.get(index))))
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.dlg_delete, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Volumes.removeAt(host.context(), container, index);
                        markVolumesPending(container);
                        host.toast(host.context().getString(R.string.vol_removed));
                        if (onChanged != null) {
                            onChanged.run();
                        }
                    }
                })
                .show();
    }

    private void showAddVolumeDialog(final String container, final Runnable onChanged) {
        final Context ctx = host.context();
        final boolean scoped = container != null && !container.isEmpty();
        float density = ctx.getResources().getDisplayMetrics().density;
        int pad = (int) (18 * density);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView hostLabel = new TextView(ctx);
        hostLabel.setText(R.string.vol_host_label);
        hostLabel.setTextSize(12);
        hostLabel.setTextColor(0xFF9AA0AE);

        // 两个路径都不预填：hint 里的 /sdcard/Download 只是个样子，填成默认值会让人以为
        // 挂载已经选好了。宿主路径本来就必须由用户指定，容器路径留空则按宿主同名目录。
        final EditText hostInput = new EditText(ctx);
        hostInput.setHint("/sdcard/Download");
        hostInput.setSingleLine(true);

        // 除了手打，还能用系统目录选择器挑一个：绑定要的是真实宿主路径，而在手机上把
        // /storage/emulated/0/... 一字一字敲对是最容易出错的一段。选完把 content:// 树
        // URI 还原成路径回填（见 util/StoragePath），输入框仍可改。
        TextView browse = new TextView(ctx);
        browse.setText(R.string.vol_browse);
        browse.setTextSize(13);
        browse.setTextColor(0xFF7CE38B);
        browse.setGravity(android.view.Gravity.CENTER_VERTICAL);
        browse.setPadding((int) (12 * density), 0, (int) (4 * density), 0);
        browse.setClickable(true);
        browse.setFocusable(true);
        browse.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickVolumeDir(hostInput);
            }
        });

        TextView guestLabel = new TextView(ctx);
        guestLabel.setText(R.string.vol_guest_label);
        guestLabel.setTextSize(12);
        guestLabel.setTextColor(0xFF9AA0AE);
        guestLabel.setPadding(0, (int) (10 * density), 0, 0);

        final EditText guest = new EditText(ctx);
        guest.setHint("/mnt/download");
        guest.setSingleLine(true);

        LinearLayout hostRow = new LinearLayout(ctx);
        hostRow.setOrientation(LinearLayout.HORIZONTAL);
        hostRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        hostRow.addView(hostInput, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        hostRow.addView(browse);

        // 常用的四个公共目录给成一排直达：选择器打不开存储根与 Download 根（Android 11+
        // 的隐私限制，见 decisions 第 39 节），而这几个恰好是最常绑的，让它们一按就到。
        LinearLayout common = new LinearLayout(ctx);
        common.setOrientation(LinearLayout.HORIZONTAL);
        common.setGravity(android.view.Gravity.CENTER_VERTICAL);
        TextView commonLabel = new TextView(ctx);
        commonLabel.setText(R.string.vol_common_label);
        commonLabel.setTextSize(12);
        commonLabel.setTextColor(0xFF9AA0AE);
        common.addView(commonLabel);
        common.addView(quickDir(R.string.vol_common_download,
                android.os.Environment.DIRECTORY_DOWNLOADS, hostInput, density));
        common.addView(quickDir(R.string.vol_common_dcim,
                android.os.Environment.DIRECTORY_DCIM, hostInput, density));
        common.addView(quickDir(R.string.vol_common_pictures,
                android.os.Environment.DIRECTORY_PICTURES, hostInput, density));
        common.addView(quickDir(R.string.vol_common_documents,
                android.os.Environment.DIRECTORY_DOCUMENTS, hostInput, density));

        box.addView(hostLabel);
        box.addView(hostRow);
        box.addView(common);
        box.addView(guestLabel);
        box.addView(guest);

        if (scoped) {
            TextView note = new TextView(ctx);
            note.setText(ctx.getString(R.string.vol_note_scoped, container));
            note.setTextSize(12);
            note.setTextColor(0xFF9AA0AE);
            box.addView(note);
        }

        final AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle(scoped
                        ? ctx.getString(R.string.vol_add_title_scoped, container)
                        : ctx.getString(R.string.vol_add_title_global))
                .setView(box)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.vol_add_confirm, null)
                .create();
        // 校验失败不关窗：字段现在是空的（不再预填），填错一次就被关掉等于让用户从头再填。
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                pendingVolumeHost = hostInput;
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                String hostPath = hostInput.getText().toString().trim();
                                String guestPath = guest.getText().toString().trim();
                                if (hostPath.isEmpty()) {
                                    host.toast(ctx.getString(R.string.vol_err_host_empty));
                                    return;
                                }
                                File hostFile = new File(hostPath);
                                if (!hostFile.exists()) {
                                    host.toast(ctx.getString(R.string.vol_err_host_missing, hostPath));
                                    return;
                                }
                                if (!hostFile.isDirectory()) {
                                    host.toast(ctx.getString(R.string.vol_err_host_not_dir, hostPath));
                                    return;
                                }
                                if (!guestPath.isEmpty() && !guestPath.startsWith("/")) {
                                    host.toast(ctx.getString(R.string.vol_err_guest_abs));
                                    return;
                                }
                                if (isExternalHostPath(hostPath) && !host.allFilesAccess()) {
                                    host.toast(ctx.getString(R.string.vol_hint_no_all_files));
                                } else if (!hostFile.canRead()) {
                                    host.toast(ctx.getString(R.string.vol_hint_unreadable));
                                }
                                Volumes.add(host.context(), container, hostPath, guestPath);
                                markVolumesPending(container);
                                host.toast(ctx.getString(R.string.vol_added));
                                if (onChanged != null) {
                                    onChanged.run();
                                }
                                dialog.dismiss();
                            }
                        });
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (pendingVolumeHost == hostInput) {
                    pendingVolumeHost = null;
                }
            }
        });
        dialog.show();
    }

    /**
     * 开系统目录选择器挑宿主目录。
     *
     * <p>用 SAF 的 {@code ACTION_OPEN_DOCUMENT_TREE}：它本身不需要存储权限，用户点哪
     * 就是哪；选完把树 URI 还原成绝对路径回填。还原不出来的（网盘、第三方 provider）
     * 只提示手动输入——那种位置本来也没有可绑的宿主路径。
     */
    private void pickVolumeDir(final EditText target) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        pendingVolumeHost = target;
        try {
            host.startForResult(intent, REQ_VOLUME_DIR);
        } catch (Exception e) {
            pendingVolumeHost = null;
            host.toast(host.context().getString(R.string.vol_no_picker, describe(e)));
        }
    }

    /** 目录选择器回来：还原成宿主路径并回填到当初点「浏览」的那个输入框。 */
    private void applyPickedVolumeDir(Uri treeUri) {
        final EditText target = pendingVolumeHost;
        if (target == null) {
            return;
        }
        final Context ctx = host.context();
        String path = StoragePath.fromTreeUri(ctx, treeUri);
        if (path == null) {
            host.toast(ctx.getString(R.string.vol_pick_unmapped));
            return;
        }
        target.setText(path);
        target.setSelection(path.length());
        // 选完再提一句「没有所有文件访问」比等到点确定更及时：此时用户刚表明要挂这个目录，
        // 而缺了那个权限容器里只会看到一个空目录。
        if (isExternalHostPath(path) && !host.allFilesAccess()) {
            host.toast(ctx.getString(R.string.vol_hint_no_all_files));
        }
    }

    /** 手机存储上的路径（/sdcard、/storage/...）：读它需要「所有文件访问」。 */
    private static boolean isExternalHostPath(String path) {
        return path.startsWith("/sdcard") || path.startsWith("/storage");
    }

    /** 一个「常用目录」直达链接：点了就把该公共目录的真实路径填进宿主路径框。 */
    private static TextView quickDir(int labelRes, String dirName, final EditText target,
                                     float density) {
        final String path = publicDir(dirName);
        TextView tv = new TextView(target.getContext());
        tv.setText(labelRes);
        tv.setTextSize(12);
        tv.setTextColor(0xFF7CE38B);
        tv.setPadding((int) (10 * density), 0, 0, 0);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                target.setText(path);
                target.setSelection(path.length());
            }
        });
        return tv;
    }

    /** 公共目录的真实路径（Download / DCIM / Pictures / Documents）。 */
    @SuppressWarnings("deprecation") // getExternalStoragePublicDirectory：API 29 起过时，返回值仍是该目录的真实路径
    private static String publicDir(String name) {
        File dir = android.os.Environment.getExternalStoragePublicDirectory(name);
        if (dir != null) {
            return dir.getAbsolutePath();
        }
        File base = android.os.Environment.getExternalStorageDirectory();
        return base == null ? "" : base.getAbsolutePath() + "/" + name;
    }

    /* -------------------- 容器管理 -------------------- */

    /** 后台补齐镜像大小缓存（对话框只读缓存，绝不在线程里递归数几万个文件）。 */
    private void refreshImageSizesAsync() {
        final Context app = host.appContext();
        host.background().execute(new Runnable() {
            @Override
            public void run() {
                boolean changed = false;
                try {
                    changed = Containers.refreshImageSizes(app);
                } catch (Throwable ignored) {
                    // 缓存补齐失败不影响列表打开
                }
                if (changed) {
                    // 大小是后台补的：补齐后重绘一次，别让镜像页一直停在「…」
                    final boolean filled = changed;
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            if (filled && sheet != null) {
                                sheet.reloadIfShowing();
                            }
                        }
                    });
                }
            }
        });
    }

    public void showContainersDialog() {
        refreshImageSizesAsync();
        final Activity activity = (Activity) host.context();
        sheet = new ContainerSheet(activity, new ContainerSheet.Actions() {
            @Override
            public void onNewContainer() {
                chooseImageForNewContainer();
            }

            @Override
            public void onOpenConsole() {
                host.openConsole();
            }

            @Override
            public void onPullImage() {
                showPullDialog();
            }

            @Override
            public void onImportTar() {
                pickArchiveForImport();
            }

            @Override
            public void onMirrorSettings() {
                showMirrorDialog();
            }

            @Override
            public void onContainerDetail(Containers.Item item) {
                showContainerDetail(item);
            }

            @Override
            public void onImageDetail(Containers.Image image) {
                showImageDetail(image);
            }
        });
        sheet.show();
    }

    private void showContainerDetail(final Containers.Item item) {
        ContainerDetail.showContainer((Activity) host.context(), item, host.background(),
                new ContainerDetail.Actions() {
                    @Override
                    public void switchTo(Containers.Item it) {
                        host.applyContainerMode();
                        host.resetFallback();
                        Containers.setActive(host.context(), it.name);
                        host.refreshModeChip();
                        host.startContainer(it.name);
                    }

                    @Override
                    public void stop(Containers.Item it) {
                        Containers.Item current = Containers.find(host.context(), it.name);
                        if (current != null && current.isRunning()) {
                            // 只掐这个容器的 tab，别的容器会话不受影响
                            host.stopContainerTabs(it.name);
                            host.updateStatus(host.context().getString(R.string.dlg_stopped, it.name));
                        }
                        sheet.reloadIfShowing();
                    }

                    @Override
                    public void remove(Containers.Item it) {
                        confirmRemoveContainer(it);
                    }

                    @Override
                    public void volumes(Containers.Item it, Runnable onClosed) {
                        showVolumesDialog(it.name, onClosed);
                    }

                    @Override
                    public void markPending(String scope, int labelRes) {
                        host.markPending(scope, labelRes);
                    }

                    @Override
                    public void reimage(Containers.Item it, Runnable onDone) {
                        pickImageToReimage(it, onDone);
                    }

                    @Override
                    public void newFrom(Containers.Image image) {
                        askContainerName(image);
                    }

                    @Override
                    public void removeImage(Containers.Image image) {
                        confirmRemoveImage(image);
                    }
                });
    }

    private void showImageDetail(final Containers.Image image) {
        ContainerDetail.showImage((Activity) host.context(), image, new ContainerDetail.Actions() {
            @Override
            public void switchTo(Containers.Item item) {
            }

            @Override
            public void stop(Containers.Item item) {
            }

            @Override
            public void remove(Containers.Item item) {
            }

            @Override
            public void volumes(Containers.Item item, Runnable onClosed) {
            }

            @Override
            public void markPending(String scope, int labelRes) {
            }

            @Override
            public void reimage(Containers.Item item, Runnable onDone) {
            }

            @Override
            public void newFrom(Containers.Image img) {
                askContainerName(img);
            }

            @Override
            public void removeImage(Containers.Image img) {
                confirmRemoveImage(img);
            }
        });
    }

    private void confirmRemoveContainer(final Containers.Item item) {
        new AlertDialog.Builder(host.context())
                .setTitle(host.context().getString(R.string.dlg_del_container_title, item.name))
                .setMessage(R.string.dlg_del_container_body)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.dlg_delete, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        // 不管是不是活动容器都先停它的 tab，否则 rootfs 目录被 proot 占着删不掉
                        host.stopContainerTabs(item.name);
                        if (!Containers.remove(host.context(), item.name)) {
                            host.toast(host.context().getString(R.string.dlg_del_failed, item.name));
                            return;
                        }
                        host.toast(host.context().getString(R.string.dlg_deleted, item.name));
                        // 活动容器落位（落到剩余第一个 / 空册）由 Containers.remove 统一处理
                        host.updateStatus(Containers.items(host.context()).isEmpty()
                                ? host.context().getString(R.string.dlg_deleted_last) : null);
                        if (sheet != null) {
                            sheet.reloadIfShowing();
                        }
                    }
                })
                .show();
    }

    /**
     * 换来源镜像：排除「它现在用的这个」，选中后二次确认。
     *
     * <p>确认框必须把「换盘」写死。用户很容易把「换镜像」理解成「升级」，而实际是
     * 整块 rootfs 换掉——装的包、改过的 `/etc`、写进 `/usr` 的东西都会消失，留下的
     * 只有 `/root`（容器目录里的 `home/`）与绑定目录。这段话说在动手之前，比事后
     * 解释「你的配置去哪儿了」便宜得多。
     */
    private void pickImageToReimage(final Containers.Item item, final Runnable onDone) {
        final Context ctx = host.context();
        // 运行中的容器换不了盘（proot 的 fd 还指着旧 rootfs 里的 inode，rename 之后
        // 那棵树就没有路径了）。这个判断 Containers.reimage 里也有，但那是最后一道——
        // 放在这里，用户才不会读完一屏「会丢失什么」才被告知「先退出会话」。
        if (item.isRunning()) {
            host.toast(ctx.getString(R.string.container_busy_reimage));
            return;
        }
        refreshImageSizesAsync();
        final List<Containers.Image> all = Containers.images(ctx);
        final List<Containers.Image> images = new ArrayList<>();
        for (Containers.Image img : all) {
            if (!img.name.equals(item.image)) {
                images.add(img); // 换成它正在用的镜像没有意义
            }
        }
        if (images.isEmpty()) {
            host.toast(ctx.getString(all.isEmpty()
                    ? R.string.container_reimage_no_images
                    : R.string.container_reimage_need_another));
            return;
        }
        String[] names = new String[images.size()];
        for (int i = 0; i < images.size(); i++) {
            long sz = Containers.cachedImageSize(ctx, images.get(i).name);
            names[i] = images.get(i).name + "   " + (sz < 0 ? "…" : Containers.humanSize(sz));
        }
        new AlertDialog.Builder(ctx)
                .setTitle(ctx.getString(R.string.container_reimage_pick_title, item.name))
                .setItems(names, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        confirmReimage(item, images.get(which), onDone);
                    }
                })
                .setNegativeButton(R.string.button_cancel, null)
                .show();
    }

    private void confirmReimage(final Containers.Item item, final Containers.Image image,
                                final Runnable onDone) {
        final Context ctx = host.context();
        long sz = Containers.cachedImageSize(ctx, image.name);
        String sizeNote = sz < 0 ? ""
                : ctx.getString(R.string.container_reimage_size_note, Containers.humanSize(sz));
        new AlertDialog.Builder(ctx)
                .setTitle(ctx.getString(R.string.container_reimage_confirm_title,
                        item.name, image.name))
                .setMessage(ctx.getString(R.string.container_reimage_confirm_body, sizeNote))
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.container_reimage_confirm_button,
                        new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        reimageAsync(item, image.name, onDone);
                    }
                })
                .show();
    }

    private void reimageAsync(final Containers.Item item, final String image,
                              final Runnable onDone) {
        host.showProgress(host.context().getString(R.string.container_reimage_progress,
                item.name, image));
        final Context app = host.appContext();
        host.background().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Containers.reimage(app, item.name, image);
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            host.toast(host.context().getString(
                                    R.string.container_reimage_done, item.name, image));
                            if (sheet != null) {
                                sheet.reloadIfShowing();
                            }
                            if (onDone != null) {
                                onDone.run(); // 属性页整页重建（shell / 启动命令都变了）
                            } else {
                                host.updateStatus(null);
                            }
                        }
                    });
                } catch (final Exception e) {
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            host.showError(host.context().getString(
                                    R.string.container_reimage_failed_title), describe(e));
                        }
                    });
                }
            }
        });
    }

    private void chooseImageForNewContainer() {        refreshImageSizesAsync();
        final Context ctx = host.context();
        final List<Containers.Image> images = Containers.images(ctx);
        if (images.isEmpty()) {
            host.toast(host.context().getString(R.string.dlg_no_images));
            return;
        }
        if (images.size() == 1) {
            askContainerName(images.get(0));
            return;
        }
        String[] names = new String[images.size()];
        for (int i = 0; i < images.size(); i++) {
            long sz = Containers.cachedImageSize(ctx, images.get(i).name);
            names[i] = images.get(i).name + "   " + (sz < 0 ? "…" : Containers.humanSize(sz));
        }
        new AlertDialog.Builder(ctx)
                .setTitle(R.string.dlg_pick_image)
                .setItems(names, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        askContainerName(images.get(which));
                    }
                })
                .setNegativeButton(R.string.button_cancel, null)
                .show();
    }

    private void askContainerName(final Containers.Image image) {
        final Context ctx = host.context();
        final EditText input = new EditText(ctx);
        input.setSingleLine(true);
        input.setHint(R.string.dlg_name_hint);
        input.setText(Containers.suggestName(ctx));
        long sz = Containers.cachedImageSize(ctx, image.name);
        String message = sz < 0
                ? ctx.getString(R.string.dlg_new_msg_plain)
                : ctx.getString(R.string.dlg_new_msg_size, Containers.humanSize(sz));
        new AlertDialog.Builder(ctx)
                .setTitle(ctx.getString(R.string.dlg_new_title, image.name))
                .setMessage(message)
                .setView(input)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.dlg_create, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        createContainerAsync(input.getText().toString().trim(), image.name);
                    }
                })
                .show();
    }

    private void createContainerAsync(final String name, final String image) {
        host.showProgress(host.context().getString(R.string.dlg_creating, name));
        final Context app = host.appContext();
        host.background().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Containers.Item created = Containers.create(app, name, image);
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            Containers.setActive(host.context(), created.name);
                            host.applyContainerMode();
                            host.refreshModeChip();
                            host.startContainer(created.name);
                            if (sheet != null) {
                                sheet.reloadIfShowing();
                            }
                        }
                    });
                } catch (final Exception e) {
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            host.showError(host.context().getString(R.string.dlg_create_failed), describe(e));
                        }
                    });
                }
            }
        });
    }

    private void confirmRemoveImage(final Containers.Image image) {
        new AlertDialog.Builder(host.context())
                .setTitle(host.context().getString(R.string.dlg_del_image_title, image.name))
                .setMessage(R.string.dlg_del_image_body)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.dlg_delete, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            Containers.removeImage(host.context(), image.name);
                            host.toast(host.context().getString(R.string.dlg_image_deleted, image.name));
                        } catch (Exception e) {
                            host.toast(describe(e));
                        }
                        if (sheet != null) {
                            sheet.reloadIfShowing();
                        }
                    }
                })
                .show();
    }

    public void showPullDialog() {
        final Context ctx = host.context();
        final EditText input = new EditText(ctx);
        input.setSingleLine(true);
        input.setHint(R.string.pull_name_hint);
        // 这里不预填镜像名：hint 里已经给了三个例子，预填等于让用户先把示例删掉才能输入自己的，
        // 而且「原样点确定」会真拉下一个 3MB 镜像。空值的语义在 Containers.pull 里是 latest，
        // 没了预填就得在门口拦一次，否则空着点确定会静默拉 alpine:latest。
        String hub = Containers.hubMirror(ctx);
        final AlertDialog dialog = new AlertDialog.Builder(ctx)
                .setTitle(R.string.pull_title)
                .setMessage(ctx.getString(R.string.pull_body,
                        hub.isEmpty() ? ctx.getString(R.string.mirror_official) : hub))
                .setView(input)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.sheet_pull, null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                String tag = input.getText().toString().trim();
                                if (tag.isEmpty()) {
                                    host.toast(ctx.getString(R.string.pull_need_name));
                                    return;
                                }
                                dialog.dismiss();
                                pullImageAsync(tag);
                            }
                        });
            }
        });
        dialog.show();
    }

    /** 换源设置：Hub 与 Alpine 两个源各一个输入框，留空=恢复官方直连。 */
    private void showMirrorDialog() {
        final Context ctx = host.context();
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * ctx.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);

        TextView l1 = new TextView(ctx);
        l1.setText(R.string.mirror_l1);
        final EditText hub = new EditText(ctx);
        hub.setSingleLine(true);
        hub.setHint("https://docker.m.daocloud.io");
        hub.setText(Containers.hubMirror(ctx));
        TextView l2 = new TextView(ctx);
        l2.setText(R.string.mirror_l2);
        final EditText alpine = new EditText(ctx);
        alpine.setSingleLine(true);
        alpine.setHint("https://mirrors.tuna.tsinghua.edu.cn/alpine");
        alpine.setText(Containers.alpineMirror(ctx));

        box.addView(l1);
        box.addView(hub);
        box.addView(l2);
        box.addView(alpine);

        new AlertDialog.Builder(ctx)
                .setTitle(R.string.mirror_title)
                .setView(box)
                .setNegativeButton(R.string.button_cancel, null)
                .setPositiveButton(R.string.startcfg_save, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            String h = Containers.setHubMirror(host.context(),
                                    hub.getText().toString().trim());
                            String a = Containers.setAlpineMirror(host.context(),
                                    alpine.getText().toString().trim());
                            host.toast(ctx.getString(R.string.mirror_saved,
                                    h.isEmpty() ? ctx.getString(R.string.mirror_official) : h,
                                    a.isEmpty() ? ctx.getString(R.string.mirror_official) : a));
                        } catch (Exception e) {
                            host.toast(ctx.getString(R.string.mirror_failed, String.valueOf(e.getMessage())));
                        }
                    }
                })
                .show();
    }

    private void pullImageAsync(final String tag) {
        if (!pulling.add(tag)) {
            host.toast(host.context().getString(R.string.pull_in_progress, tag));
            return;
        }
        host.showProgress(host.context().getString(R.string.pull_progress, tag));
        final Context appContext = host.appContext();
        host.ioLong().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String ref = Containers.pull(appContext, tag, new ContainerRuntime.Progress() {
                        @Override
                        public void onProgress(final String message) {
                            host.runOnUi(new Runnable() {
                                @Override
                                public void run() {
                                    host.updateProgress(message);
                                }
                            });
                        }
                    });
                    final String pulled = ref;
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            pulling.remove(tag);
                            host.hideProgress();
                            host.toast(host.context().getString(R.string.pull_done, pulled));
                            // 面板正开着时要立刻多出一个镜像，否则页面停在「0 个」直到重开
                            if (sheet != null) {
                                sheet.reloadIfShowing();
                            }
                            refreshImageSizesAsync();
                        }
                    });
                } catch (final Exception e) {
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            pulling.remove(tag);
                            host.hideProgress();
                            host.showError(host.context().getString(R.string.pull_failed), describe(e));
                        }
                    });
                }
            }
        });
    }

    /* -------------------- 从 tar 导入镜像 -------------------- */

    /**
     * 选一个 tar 让系统文件选择器打开（SAF，不需要存储权限）。
     * 支持 docker export 的扁平 rootfs，也支持 docker save 的层叠包（含 OCI 布局）。
     */
    public void pickArchiveForImport() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            host.startForResult(intent, REQ_IMPORT_TAR);
        } catch (Exception e) {
            host.toast(host.context().getString(R.string.imp_no_picker, describe(e)));
        }
    }

    /**
     * 文件选择器回来的结果。不是导入请求或用户取消就返回 false，由宿主继续处理。
     */
    public boolean handleResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_VOLUME_DIR) {
            // 取消也算处理过：这条请求归绑定目录，宿主不必再猜
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                applyPickedVolumeDir(data.getData());
            }
            return true;
        }
        if (requestCode != REQ_IMPORT_TAR || resultCode != android.app.Activity.RESULT_OK
                || data == null) {
            return false;
        }
        final Uri uri = data.getData();
        if (uri == null) {
            return true;
        }
        host.showProgress(host.context().getString(R.string.imp_reading));
        host.ioLong().execute(new Runnable() {
            @Override
            public void run() {
                File copied = null;
                try {
                    copied = copyUriToCache(uri);
                    final File ready = copied;
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            askImportName(ready);
                        }
                    });
                } catch (final Exception e) {
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            host.showError(host.context().getString(R.string.imp_read_failed), describe(e));
                        }
                    });
                }
            }
        });
        return true;
    }

    private File copyUriToCache(Uri uri) throws Exception {
        String name = "import-source.tar";
        try (android.database.Cursor c =
                     host.context().getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String display = c.getString(idx);
                    if (display != null && !display.isEmpty()) {
                        name = display.replaceAll("[^A-Za-z0-9._-]", "_");
                    }
                }
            }
        } catch (Exception ignored) {
            // 拿不到名字就用默认的
        }
        File dest = new File(host.context().getCacheDir(), name);
        try (InputStream in = host.context().getContentResolver().openInputStream(uri);
             OutputStream out = new java.io.FileOutputStream(dest)) {
            if (in == null) {
                throw new IOException(host.context().getString(R.string.imp_cant_open));
            }
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
        return dest;
    }

    /** 镜像名留空时用归档自带的标签（docker save 的 RepoTags / OCI 的 ref.name）。 */
    private void askImportName(final File archive) {
        final Context ctx = host.context();
        final EditText input = new EditText(ctx);
        input.setSingleLine(true);
        input.setHint(R.string.imp_name_hint);
        new AlertDialog.Builder(ctx)
                .setTitle(R.string.imp_title)
                .setMessage(ctx.getString(R.string.imp_body, archive.getName(),
                        Containers.humanSize(archive.length()), ContainerBootstrap.abi()))
                .setView(input)
                .setNegativeButton(R.string.button_cancel, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        //noinspection ResultOfMethodCallIgnored
                        archive.delete();
                    }
                })
                .setPositiveButton(R.string.sheet_import, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        importArchiveAsync(archive, input.getText().toString().trim());
                    }
                })
                .show();
    }

    private void importArchiveAsync(final File archive, final String refHint) {
        host.showProgress(host.context().getString(R.string.imp_progress));
        final Context app = host.appContext();
        host.ioLong().execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final ImageImporter.Result result = ImageImporter.importArchive(app, archive, refHint,
                            new ContainerRuntime.Progress() {
                                @Override
                                public void onProgress(final String message) {
                                    host.runOnUi(new Runnable() {
                                        @Override
                                        public void run() {
                                            host.updateProgress(message);
                                        }
                                    });
                                }
                            });
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            //noinspection ResultOfMethodCallIgnored
                            archive.delete();
                            String message = host.context().getString(R.string.imp_done_body,
                                    result.ref, result.format, result.layers);
                            if (result.note != null) {
                                message = result.note + "\n\n" + message;
                            }
                            if (sheet != null) {
                                sheet.reloadIfShowing();
                            }
                            refreshImageSizesAsync();
                            new AlertDialog.Builder(host.context())
                                    .setTitle(R.string.imp_done_title)
                                    .setMessage(message)
                                    .setPositiveButton(R.string.about_ok_done, null)
                                    .show();
                        }
                    });
                } catch (final Exception e) {
                    host.runOnUi(new Runnable() {
                        @Override
                        public void run() {
                            host.hideProgress();
                            //noinspection ResultOfMethodCallIgnored
                            archive.delete();
                            host.showError(host.context().getString(R.string.imp_failed), describe(e));
                        }
                    });
                }
            }
        });
    }

    /** 与主界面同一个渲染入口（{@link dev.dualterm.util.ResException#describe}）。 */
    private String describe(Throwable t) {
        return dev.dualterm.util.ResException.describe(host.context(), t);
    }
}
