package com.kx.voicehook.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.kx.voicehook.Constants;
import com.kx.voicehook.source.ScriptMeta;
import com.kx.voicehook.ui.MiuixDialog;
import com.kx.voicehook.ui.Ui;

import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 脚本文件夹：用户能真的看见自己装的脚本。
 *
 * <p>列表读的是模块外部目录（{@link ScriptFiles#dir}）。点一个文件可以看源码、
 * 重新导入到模块、另存一份到「下载」；长按直接删。
 */
public final class ScriptFolderActivity extends Activity {

    private static final int REQ_SAVE_AS = 2001;
    private static final int REQ_PICK = 2002;

    private LinearLayout listBox;
    /** 分类筛选条：全部 / 音乐 / 图片（按脚本头部「适用类型」分） */
    private LinearLayout filterRow;
    private String scriptFilter = "all";
    /** 文件 → 适用类型（key 里带了 lastModified，改过文件自然失效） */
    private final java.util.Map<String, String> kindCache = new java.util.HashMap<>();
    private TextView pathView;
    private TextView publicView;
    private String pendingSaveName = "";
    private String pendingSaveBody = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 窗口底色写死深色，配色也锁深色（系统浅色模式下才不会黑字糊在深底上）
        Ui.forceDark();
        getWindow().setBackgroundDrawable(new ColorDrawable(0xFF121418));
        setContentView(build());
        renderList();
        handleLaunchIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    /**
     * 从外部直接带链接进来：浏览器里点一个 .js 链接选「用语音助手打开」，
     * 或者 {@code adb shell am start ... --es url https://...} 都能走到这里。
     *
     * <p>延时一点再下，让界面先画出来 —— 下载失败会弹 Dialog，压在没画完的窗口上会闪。
     */
    private void handleLaunchIntent(final Intent intent) {
        if (intent == null) {
            return;
        }
        String url = intent.getStringExtra("url");
        if (TextUtils.isEmpty(url)) {
            Uri data = intent.getData();
            url = data == null ? null : data.toString();
        }
        if (TextUtils.isEmpty(url)) {
            return;
        }
        final String target = url;
        getWindow().getDecorView().postDelayed(new Runnable() {
            @Override
            public void run() {
                downloadAndInstall(target);
            }
        }, 350);
    }

    private View build() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF121418);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // 窗口本身已经在状态栏下面（没有 translucent status bar），这里再加状态栏高度会多出一大块空白
        int top = Ui.dp(this, 10);
        root.setPadding(Ui.dp(this, 18), top, Ui.dp(this, 18), Ui.dp(this, 24));
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 顶部返回
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = Ui.text(this, "‹", 26f, Ui.TEXT, false);
        Ui.pad(back, this, 0, 0, 14, 0);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back);
        TextView title = Ui.text(this, "脚本文件夹", 20f, Ui.TEXT, true);
        bar.addView(title);
        root.addView(bar);

        TextView hint = Ui.text(this,
                "导入的脚本都会在这里留一份，可以直接打开看源码、改完再导入，也能删掉。",
                11f, Ui.SUB, false);
        hint.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(hint, this, 0, 8, 0, 0);
        root.addView(hint);

        // 位置卡：内部副本 + 可编辑目录，两个都写清楚，用户不用猜文件在哪
        LinearLayout pathCard = new LinearLayout(this);
        pathCard.setOrientation(LinearLayout.VERTICAL);
        pathCard.setBackground(Ui.round(this, Ui.CARD, 14f));
        Ui.pad(pathCard, this, 14, 12, 14, 12);

        pathCard.addView(Ui.text(this, "模块内部副本（宿主读的就是这份）", 10.5f, Ui.SUB, false));
        pathView = Ui.text(this, "", 10.5f, Ui.TEXT, false);
        pathView.setTextIsSelectable(true);
        pathView.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(pathView, this, 0, 4, 0, 0);
        pathCard.addView(pathView);

        TextView pubTitle = Ui.text(this, "可编辑目录（文件管理器 / 电脑都能改）", 10.5f, Ui.SUB, false);
        Ui.pad(pubTitle, this, 0, 12, 0, 0);
        pathCard.addView(pubTitle);
        publicView = Ui.text(this, "", 10.5f, Ui.TEXT, false);
        publicView.setTextIsSelectable(true);
        publicView.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(publicView, this, 0, 4, 0, 0);
        pathCard.addView(publicView);

        LinearLayout pathActions = new LinearLayout(this);
        pathActions.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(pathActions, this, 0, 12, 0, 0);
        TextView export = Ui.primaryButton(this, "导出到下载目录");
        TextView open = Ui.secondaryButton(this, "打开目录");
        pathActions.addView(export, weightParams(0, 6));
        pathActions.addView(open, weightParams(6, 0));
        pathCard.addView(pathActions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView sync = Ui.secondaryButton(this, "从下载目录同步回来（改完的文件装回模块）");
        LinearLayout.LayoutParams syncParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        syncParams.setMargins(0, Ui.dp(this, 8), 0, 0);
        pathCard.addView(sync, syncParams);

        export.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportAll();
            }
        });
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!PublicStore.openFolder(ScriptFolderActivity.this)) {
                    showOpenHelp();
                }
            }
        });
        sync.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                syncFromDownloads();
            }
        });

        LinearLayout.LayoutParams pathParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pathParams.setMargins(0, Ui.dp(this, 14), 0, 0);
        root.addView(pathCard, pathParams);

        // 工具行
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(tools, this, 0, 12, 0, 0);
        TextView refresh = Ui.secondaryButton(this, "刷新");
        TextView pick = Ui.secondaryButton(this, "从文件管理器导入 .js");
        tools.addView(refresh, weightParams(0, 6));
        tools.addView(pick, weightParams(6, 0));
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                renderList();
            }
        });
        pick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickFromManager();
            }
        });
        root.addView(tools);

        // 网络导入单独一行：链接一般挺长，挤在「刷新」旁边输入框会很窄
        TextView net = Ui.secondaryButton(this, "从网络链接导入 .js");
        LinearLayout.LayoutParams netParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        netParams.setMargins(0, Ui.dp(this, 8), 0, 0);
        net.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                importFromUrl();
            }
        });
        root.addView(net, netParams);

        filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams filterParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        filterParams.setMargins(0, Ui.dp(this, 14), 0, 0);
        root.addView(filterRow, filterParams);

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        Ui.pad(listBox, this, 0, 12, 0, 0);
        root.addView(listBox);

        return scroll;
    }

    /** 三个筛选胶囊，各自带数量；选中的用主色填充 */
    private void renderFilter(List<File> all) {
        if (filterRow == null) {
            return;
        }
        filterRow.removeAllViews();
        int music = 0;
        int image = 0;
        for (File f : all) {
            String k = kindOf(f);
            if (ScriptMeta.KIND_IMAGE.equals(k)) {
                image++;
            } else if (ScriptMeta.KIND_MUSIC.equals(k)) {
                music++;
            }
        }
        filterRow.addView(filterChip("全部", "all", all.size()));
        filterRow.addView(filterChip("音乐", ScriptMeta.KIND_MUSIC, music));
        filterRow.addView(filterChip("图片", ScriptMeta.KIND_IMAGE, image));
    }

    private TextView filterChip(String label, final String key, int count) {
        boolean on = key.equals(scriptFilter);
        TextView tv = Ui.text(this, label + " " + count, 12f,
                on ? Ui.ON_PRIMARY : Ui.textSecondary(this), on);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(Ui.round(this, on ? Ui.primary(this) : Ui.containerHigh(this), 14f));
        Ui.pad(tv, this, 14, 7, 14, 7);
        tv.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(this, 8);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (key.equals(scriptFilter)) {
                    return;
                }
                scriptFilter = key;
                renderList();
            }
        });
        return tv;
    }

    private String filterLabel(String key) {
        if (ScriptMeta.KIND_MUSIC.equals(key)) {
            return "音乐";
        }
        if (ScriptMeta.KIND_IMAGE.equals(key)) {
            return "图片";
        }
        return "全部";
    }

    private boolean matchesFilter(File f) {
        return "all".equals(scriptFilter) || scriptFilter.equals(kindOf(f));
    }

    /** 读文件头部拿「适用类型」；解析不了（普通 js / 没有头部注释）就返回空串，只在「全部」里出现 */
    private String kindOf(File f) {
        if (f == null) {
            return "";
        }
        String cacheKey = f.getAbsolutePath() + "@" + f.lastModified();
        String cached = kindCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        String kind = "";
        java.io.InputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            if (n > 0) {
                kind = ScriptMeta.parse(new String(buf, 0, n, StandardCharsets.UTF_8)).kind;
            }
        } catch (Throwable ignored) {
            // 没有头部注释、文件读不了：都算「未声明类型」
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (kind == null) {
            kind = "";
        }
        kindCache.put(cacheKey, kind);
        return kind;
    }

    private void renderList() {
        if (pathView != null) {
            pathView.setText(ScriptFiles.dir(this).getAbsolutePath());
        }
        if (publicView != null) {
            publicView.setText(PublicStore.path() + "（共 " + PublicStore.list(this).size() + " 个）");
        }
        if (listBox == null) {
            return;
        }
        listBox.removeAllViews();
        List<File> all = ScriptFiles.list(this);
        renderFilter(all);
        List<File> files = new java.util.ArrayList<>();
        for (File f : all) {
            if (matchesFilter(f)) {
                files.add(f);
            }
        }
        if (files.isEmpty() && !all.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setBackground(Ui.round(this, Ui.CARD, 14f));
            Ui.pad(empty, this, 14, 16, 14, 16);
            empty.addView(Ui.text(this, "「" + filterLabel(scriptFilter) + "」下还没有脚本", 13f, Ui.TEXT, true));
            TextView tip = Ui.text(this, "点「全部」看全部，或导入一个这类脚本（头部写「适用类型：music / image」）。",
                    11f, Ui.SUB, false);
            tip.setLineSpacing(Ui.dp(this, 2), 1f);
            Ui.pad(tip, this, 0, 6, 0, 0);
            empty.addView(tip);
            listBox.addView(empty);
            return;
        }
        if (files.isEmpty()) {
            LinearLayout empty = new LinearLayout(this);
            empty.setOrientation(LinearLayout.VERTICAL);
            empty.setBackground(Ui.round(this, Ui.CARD, 14f));
            Ui.pad(empty, this, 14, 16, 14, 16);
            empty.addView(Ui.text(this, "这个文件夹还是空的", 13f, Ui.TEXT, true));
            TextView tip = Ui.text(this,
                    "回到首页点「导入脚本（.js）」装一个；也可以把 .js 文件用电脑/文件管理器拷进上面这个路径，"
                            + "再点「刷新」就能在这里看到。",
                    11f, Ui.SUB, false);
            tip.setLineSpacing(Ui.dp(this, 2), 1f);
            Ui.pad(tip, this, 0, 6, 0, 0);
            empty.addView(tip);
            listBox.addView(empty);
            return;
        }
        for (final File f : files) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackground(Ui.round(this, Ui.CARD, 14f));
            Ui.pad(row, this, 14, 12, 14, 12);

            TextView name = Ui.text(this, f.getName(), 13.5f, Ui.TEXT, true);
            name.setMaxLines(1);
            name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            row.addView(name);

            String kind = kindOf(f);
            String kindLabel = ScriptMeta.KIND_IMAGE.equals(kind) ? "图片"
                    : ScriptMeta.KIND_MUSIC.equals(kind) ? "音乐" : "未声明类型";
            TextView meta = Ui.text(this, kindLabel + " · " + size(f.length()) + " · " + time(f.lastModified()),
                    10.5f, Ui.SUB, false);
            Ui.pad(meta, this, 0, 3, 0, 0);
            row.addView(meta);

            LinearLayout actions = new LinearLayout(this);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            Ui.pad(actions, this, 0, 10, 0, 0);
            TextView view = Ui.secondaryButton(this, "查看");
            TextView install = Ui.secondaryButton(this, "安装到模块");
            TextView del = Ui.secondaryButton(this, "删除");
            actions.addView(view, weightParams(0, 0));
            actions.addView(install, weightParams(6, 0));
            actions.addView(del, weightParams(6, 0));
            row.addView(actions);

            view.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showDetail(f);
                }
            });
            install.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    install(f);
                }
            });
            del.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    confirmDelete(f);
                }
            });

            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            params.setMargins(0, 0, 0, Ui.dp(this, 10));
            listBox.addView(row, params);
        }
    }

    // ---------------- 单个脚本 ----------------

    private void showDetail(File f) {
        final String body = ScriptFiles.read(f);
        if (body.trim().isEmpty()) {
            toast("文件读不出来（可能是空的）");
            return;
        }
        ScriptMeta meta;
        try {
            meta = ScriptMeta.parse(body);
        } catch (Throwable t) {
            meta = null;
        }

        final Dialog dialog = new Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.round(this, Ui.PANEL, 18f));
        Ui.pad(box, this, 18, 16, 18, 14);

        box.addView(Ui.text(this, f.getName(), 15f, Ui.TEXT, true));
        if (meta != null) {
            String line = meta.kindLabel() + " · v" + meta.version + " · "
                    + (meta.author.isEmpty() ? "未署名" : meta.author);
            box.addView(Ui.text(this, meta.name + "（" + line + "）", 11f, Ui.SUB, false));
            if (!meta.desc.isEmpty()) {
                TextView desc = Ui.text(this, meta.desc, 11f, Ui.SUB, false);
                desc.setLineSpacing(Ui.dp(this, 2), 1f);
                Ui.pad(desc, this, 0, 6, 0, 0);
                box.addView(desc);
            }
        } else {
            box.addView(Ui.text(this, "头部没有元信息注释，不像是脚本", 11f, Ui.WARN, false));
        }

        TextView code = Ui.text(this, preview(body), 10f, Ui.TEXT, false);
        code.setTextIsSelectable(true);
        code.setTypeface(android.graphics.Typeface.MONOSPACE);
        code.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(code, this, 10, 10, 10, 10);
        code.setBackground(Ui.round(this, Ui.CARD_2, 10f));

        ScrollView codeScroll = new ScrollView(this);
        codeScroll.addView(code, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams codeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (getResources()
                .getDisplayMetrics().heightPixels * 0.34f));
        codeParams.setMargins(0, Ui.dp(this, 12), 0, 0);
        box.addView(codeScroll, codeParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(actions, this, 0, 14, 0, 0);
        TextView save = Ui.secondaryButton(this, "另存到下载");
        TextView install = Ui.primaryButton(this, "安装到模块");
        actions.addView(save, weightParams(0, 0));
        actions.addView(install, weightParams(8, 0));
        box.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                saveAs(f.getName(), body);
            }
        });
        install.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                install(f);
            }
        });

        dialog.setContentView(box);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.92f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void install(File f) {
        installToModule(f, false);
    }

    private void confirmDelete(final File f) {
        final Dialog dialog = new Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.round(this, Ui.PANEL, 18f));
        Ui.pad(box, this, 18, 16, 18, 14);
        box.addView(Ui.text(this, "删除文件", 15f, Ui.TEXT, true));
        TextView body = Ui.text(this,
                "从文件夹里删掉「" + f.getName() + "」？模块里已装的那份不会自动消失，"
                        + "要去悬浮球「脚本」页长按删除。", 11.5f, Ui.SUB, false);
        body.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(body, this, 0, 8, 0, 0);
        box.addView(body);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(actions, this, 0, 14, 0, 0);
        TextView cancel = Ui.secondaryButton(this, "取消");
        TextView ok = Ui.primaryButton(this, "删除");
        actions.addView(cancel, weightParams(0, 0));
        actions.addView(ok, weightParams(8, 0));
        box.addView(actions);

        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                boolean deleted = f.delete();
                toast(deleted ? "已删除" : "删除失败");
                renderList();
            }
        });

        dialog.setContentView(box);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    // ---------------- 其它 ----------------

    private void saveAs(String name, String body) {
        pendingSaveName = name;
        pendingSaveBody = body;
        // 直接写进公共的「下载/VoiceHook」，一步到位，不用再走系统的另存对话框
        boolean ok = PublicStore.exportOne(this, name, body);
        if (ok) {
            renderList();
            MiuixDialog.alert(this, "已保存到下载目录",
                    "`" + PublicStore.path() + "/" + name + "`\n\n"
                            + "用电脑或编辑器改完，回到这一页点「从下载目录同步回来」即可。", null);
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TITLE, name);
            startActivityForResult(intent, REQ_SAVE_AS);
        } catch (Throwable t) {
            toast("保存失败：" + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (requestCode == REQ_PICK) {
            String body = PublicStore.readUri(this, data.getData());
            if (body.trim().isEmpty()) {
                toast("这个文件是空的，或者读不出来");
                return;
            }
            String name = ScriptFiles.saveName(data.getData());
            ScriptFiles.write(this, name, body);
            File f = new File(ScriptFiles.dir(this), name);
            boolean ok = installToModule(f, true);
            renderList();
            toast(ok ? "已导入并装到模块：" + name : "已复制到脚本目录，但装到模块失败");
            return;
        }
        if (requestCode != REQ_SAVE_AS) {
            return;
        }
        OutputStream out = null;
        try {
            out = getContentResolver().openOutputStream(data.getData());
            if (out == null) {
                toast("写不进去");
                return;
            }
            out.write(pendingSaveBody.getBytes(StandardCharsets.UTF_8));
            out.flush();
            toast("已保存：" + pendingSaveName);
        } catch (Throwable t) {
            toast("保存失败：" + t.getMessage());
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 导出全部脚本到 /sdcard/Download/VoiceHook —— 这一步之后文件管理器/电脑都能进 */
    private void exportAll() {
        if (PublicStore.needsLegacyPermission(this)) {
            requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 3001);
            toast("先允许存储权限，再点一次导出");
            return;
        }
        int n = PublicStore.exportAll(this);
        renderList();
        if (n <= 0) {
            toast("没有可导出的脚本：先导入一个 .js");
            return;
        }
        MiuixDialog.alert(this, "已导出 " + n + " 个脚本",
                "位置：`" + PublicStore.path() + "`\n\n"
                        + "接下来可以：\n"
                        + "- 点「打开目录」用文件管理器直接改\n"
                        + "- 或者手机连电脑，在 **下载/VoiceHook** 里用 VS Code 改\n"
                        + "- 改完点「从下载目录同步回来」，自动装回模块\n\n"
                        + "> 不再走 Android/data：那个目录 Android 11 起系统就不让第三方进了。",
                null);
    }

    /** 把下载目录里改过的文件读回来，并自动装进模块（宿主立刻能用到） */
    private void syncFromDownloads() {
        List<String> updated = PublicStore.syncBack(this);
        if (updated.isEmpty()) {
            renderList();
            toast("下载目录里的文件和模块内的一致，没有需要同步的");
            return;
        }
        int installed = 0;
        for (String name : updated) {
            File f = new File(ScriptFiles.dir(this), name);
            if (installToModule(f, true)) {
                installed++;
            }
        }
        renderList();
        StringBuilder sb = new StringBuilder();
        for (String n : updated) {
            sb.append("- ").append(n).append('\n');
        }
        MiuixDialog.alert(this, "同步完成", "**已更新 " + updated.size() + " 个文件**（装回模块 "
                + installed + " 个）\n\n" + sb
                + "\n回微信/QQ 点悬浮球 →「脚本」页点一下选用即可。", null);
    }

    /** 从文件管理器挑一个 .js 导入：装上 + 留一份到内部副本 */
    private void pickFromManager() {
        try {
            // 目录里得先有东西，选择器才好直接落到 VoiceHook 里
            if (PublicStore.list(this).isEmpty()) {
                PublicStore.exportAll(this);
            }
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "text/javascript", "application/javascript", "text/plain", "*/*"});
            // 不指定初始目录的话，选择器会停在上次逛的地方（Downloads/Browser 之类），
            // 用户还得自己翻到 Download/VoiceHook，白绕一圈
            intent.putExtra("android.provider.extra.INITIAL_URI",
                    android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary:"
                            + android.net.Uri.encode("Download/" + PublicStore.SUB)));
            startActivityForResult(intent, REQ_PICK);
        } catch (Throwable t) {
            toast("打不开文件选择器：" + t.getMessage());
        }
    }

    /** 从网络链接导入：粘一个 .js 直链，下载后存成文件并装进模块（和本地导入等价） */
    private void importFromUrl() {
        MiuixDialog.promptUri(this, "从网络链接导入",
                "粘一个 **http/https 直链**就行，比如：\n"
                        + "- `raw.githubusercontent.com/用户/仓库/main/xxx.js`\n"
                        + "- `gist.githubusercontent.com/...`\n"
                        + "- `cdn.jsdelivr.net/gh/用户/仓库@main/xxx.js`\n\n"
                        + "GitHub 的 `github.com/.../blob/...` 链接也认，会自动换成 raw；\n"
                        + "不写 `https://` 也能自动补。下载后存成 `.js` 并立刻装进模块。",
                null, "", "下载", "取消", new MiuixDialog.Result() {
                    @Override
                    public void onResult(boolean ok, String text) {
                        if (ok) {
                            downloadAndInstall(text);
                        }
                    }
                });
    }

    private void downloadAndInstall(final String raw) {
        final String url = ScriptNetImport.normalize(raw);
        if (url.isEmpty()) {
            toast("先粘一个链接");
            return;
        }
        toast("开始下载…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final String body = ScriptNetImport.fetch(url);
                    final String name = ScriptNetImport.guessName(url, body);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            confirmAndInstall(url, name, body);
                        }
                    });
                } catch (final Throwable t) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                            MiuixDialog.alert(ScriptFolderActivity.this, "下载失败",
                                    msg + "\n\n链接：\n`" + url + "`\n\n"
                                            + "常见原因：\n"
                                            + "- GitHub 要的是 **Raw** 链接（`raw.githubusercontent.com`）\n"
                                            + "- 仓库是私有的、文件已经删了\n"
                                            + "- 手机当前没网\n\n"
                                            + "也可以先把文件下到手机，再用「从文件管理器导入」。", null);
                        }
                    });
                }
            }
        }, "script-net-import").start();
    }

    /**
     * 下载完先让用户看一眼「这是什么」再装 —— 和首页的导入确认保持一致。
     *
     * <p>直接装是不行的：链接是外面来的，脚本里会访问什么域名、作者是谁，
     * 至少要摆在用户眼前一次。
     */
    private void confirmAndInstall(final String url, final String name, final String body) {
        final ScriptMeta meta;
        try {
            meta = ScriptMeta.parse(body);
        } catch (Throwable t) {
            MiuixDialog.alert(this, "这不是能用的脚本",
                    "**" + (t.getMessage() == null ? "读不出头部注释" : t.getMessage()) + "**\n\n"
                            + "脚本开头必须有名称和类型，例如：\n"
                            + "```\n// 脚本名称：我的音乐\n// 适用类型：music\n```\n\n"
                            + "链接：`" + url + "`", null);
            return;
        }
        if (!body.contains("search")) {
            MiuixDialog.alert(this, "这不是能用的脚本",
                    "**里面没有 `search(ctx)` 函数**，装上也没法搜索。\n\n链接：`" + url + "`", null);
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("**").append(meta.name).append("** · ").append(meta.kindLabel())
                .append("脚本 · v").append(TextUtils.isEmpty(meta.version) ? "?" : meta.version)
                .append('\n');
        if (!TextUtils.isEmpty(meta.author)) {
            sb.append("作者：").append(meta.author).append('\n');
        }
        sb.append("\n文件名：`").append(name).append("`\n\n");
        sb.append(TextUtils.isEmpty(meta.desc) ? "（作者没有写说明）" : meta.desc).append('\n');
        if (!TextUtils.isEmpty(meta.search)) {
            sb.append("\n搜索方式：").append(meta.search).append('\n');
        }
        sb.append("\n> 装上后回微信/QQ 点悬浮球 →「脚本」页选用。"
                + "脚本只在你点搜索/试听时执行，只能联网。");
        MiuixDialog.confirm(this, "安装脚本", sb.toString(), meta.kind, "安装", "取消",
                new MiuixDialog.Result() {
                    @Override
                    public void onResult(boolean ok, String text) {
                        if (!ok) {
                            return;
                        }
                        ScriptFiles.write(ScriptFolderActivity.this, name, body);
                        File f = new File(ScriptFiles.dir(ScriptFolderActivity.this), name);
                        boolean installed = installToModule(f, true);
                        renderList();
                        showNetImportResult(url, name, body, installed);
                    }
                });
    }

    /** 导入成功：把脚本自己声明的信息摆出来，确认装的是哪个版本 */
    private void showNetImportResult(String url, String name, String body, boolean installed) {
        ScriptMeta meta = null;
        try {
            meta = ScriptMeta.parse(body);
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        if (meta != null) {
            sb.append("**").append(meta.name).append("** · ").append(meta.kindLabel())
                    .append(" · v").append(TextUtils.isEmpty(meta.version) ? "?" : meta.version)
                    .append('\n');
            if (!TextUtils.isEmpty(meta.author)) {
                sb.append("作者：").append(meta.author).append('\n');
            }
            if (!TextUtils.isEmpty(meta.desc)) {
                sb.append('\n').append(meta.desc).append('\n');
            }
        }
        sb.append("\n文件名：`").append(name).append("`\n");
        sb.append(installed
                ? "已装进模块：回微信/QQ 点悬浮球 →「脚本」页选用即可。"
                : "**已经存进脚本目录，但装进模块失败**。可以在这个页面点它，再手动装一次。");
        MiuixDialog.alert(this, installed ? "导入成功" : "已下载，但没装进模块",
                sb.toString(), meta == null ? null : meta.kind);
    }

    private boolean installToModule(File f, boolean silent) {
        String body = ScriptFiles.read(f);
        if (body.trim().isEmpty()) {
            if (!silent) {
                toast("文件是空的，装不了");
            }
            return false;
        }
        if (!body.contains("search")) {
            if (!silent) {
                toast("里面没有 search(ctx)，装了也搜不了");
            }
            return false;
        }
        try {
            Bundle args = new Bundle();
            args.putString("name", f.getName());
            args.putString("body", body);
            Bundle r = getContentResolver().call(Uri.parse(Constants.PROVIDER_URI),
                    ConfigProvider.METHOD_SOURCE_SAVE, null, args);
            boolean ok = r != null && r.getBoolean("ok", false);
            if (!silent) {
                toast(ok ? "已装到模块：" + f.getName() + "（回微信悬浮球「脚本」页选用）" : "安装失败");
            }
            return ok;
        } catch (Throwable t) {
            if (!silent) {
                toast("安装失败：" + t.getMessage());
            }
            return false;
        }
    }

    /** 所有打开方式都失败时的兜底说明（不再是「系统不允许」这种死路） */
    private void showOpenHelp() {
        copyToClipboard(PublicStore.path());
        MiuixDialog.alert(this, "路径已复制", "没有找到能打开目录的文件管理器。\n\n"
                + "手工进这个位置就行：\n`" + PublicStore.path() + "`\n\n"
                + "手机：文件管理器 → 内部存储 → **Download → VoiceHook**\n"
                + "电脑：手机连上后找 **内部存储/Download/VoiceHook**", null);
    }

    private void copyToClipboard(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("VoiceHook", text));
            }
        } catch (Throwable ignored) {
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private static String preview(String body) {
        String text = body.length() > 4000 ? body.substring(0, 4000) + "\n…（后面省略）" : body;
        return text;
    }

    private static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024f);
        }
        return String.format(Locale.US, "%.1f MB", bytes / 1024f / 1024f);
    }

    private static String time(long millis) {
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(millis));
    }

    /** NoActionBar 主题下要自己让开状态栏，不然标题贴在时间上 */
    private int statusBarHeight() {
        try {
            int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (id > 0) {
                return getResources().getDimensionPixelSize(id);
            }
        } catch (Throwable ignored) {
        }
        return Ui.dp(this, 24);
    }

    private LinearLayout.LayoutParams weightParams(int leftMarginDp, int rightMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p.setMargins(Ui.dp(this, leftMarginDp), 0, Ui.dp(this, rightMarginDp), 0);
        return p;
    }
}
