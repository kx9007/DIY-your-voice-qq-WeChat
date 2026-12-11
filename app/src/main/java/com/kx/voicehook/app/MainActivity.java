package com.kx.voicehook.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.kx.voicehook.Constants;
import com.kx.voicehook.core.InterfaceConfig;
import com.kx.voicehook.ui.MiuixDialog;
import com.kx.voicehook.ui.Ui;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 模块 App 首页：一张「名片」+ 按用途分组设置。
 *
 * <p>首页顶部是作者名片（头像 / 名称 / 版本 / LSPosed 与 Root 状态 / GitHub / 打赏），
 * 下面是四组设置：外观、脚本、运行状态、关于 —— 每行一句话说明，点进去才看详细内容，
 * 不再把一大段操作说明堆成平铺的按钮列表。
 */
public final class MainActivity extends Activity {

    private static final int REQ_SOURCE = 1003;

    /** 名片头像：和悬浮球用同一张 QQ 头像 */
    private static final String AVATAR_URL =
            "https://q.qlogo.cn/headimg_dl?dst_uin=1661993235&spec=640&img_type=jpg";
    private static final String GITHUB_URL = "https://github.com/kx9007";
    /** 窗口底色（模块 App 固定深色，见 {@link Ui#forceDark()}） */
    private static final int BG = 0xFF121418;
    private static final int DONATE = 0xFFE93D82;

    private TextView statusValue;
    private TextView configValue;
    private TextView hostValue;
    private TextView rootValue;
    private TextView scriptValue;
    /** 「隐藏桌面图标」那行的右侧状态 */
    private TextView iconValue;
    /** 「脚本列表」那行的第二行小字，刷新时要改名字列表 */
    private TextView scriptSummary;
    /** 名片上的两枚状态胶囊 */
    private TextView lspChip;
    private TextView rootChip;
    /** 主题色三行色板挂在这里，选完就地重画，不用 recreate 整个页面 */
    private LinearLayout themeRows;
    /** 宿主回写的原始状态（详情弹窗里原样展示） */
    private String hostRaw = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 窗口底色是写死的深色，配色也跟着锁死深色，系统浅色模式下才不会黑字糊在深底上
        Ui.forceDark();
        getWindow().setBackgroundDrawable(new ColorDrawable(BG));
        setContentView(buildContent());
        // 顺手把主题色写一份到公共目录：宿主进程读不到这里的 SharedPreferences
        ThemePrefs.apply(this);
        refresh();
        handleLaunchIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunchIntent(intent);
    }

    /**
     * 外部带链接进来就下脚本：{@code am start --es url https://...}，
     * 或者浏览器/分享把 URL 甩给本 App 时都走这里。界面画完再下，别让 Dialog 压在半成品窗口上。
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
                fetchScript(target);
            }
        }, 350);
    }

    // ==================== 首页 ====================

    private View buildContent() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        Ui.pad(root, this, 18, 22, 18, 28);
        scroll.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 名片：头像 + 名称版本 + 两个状态 + GitHub + 打赏
        root.addView(hero(), blockParams());

        // ---------- 外观 ----------
        root.addView(sectionTitle("外观"));
        LinearLayout lookCard = group();
        lookCard.addView(row("主题色",
                "音乐 / 图片 / 脚本页各一套强调色", null, false, null));
        addDivider(lookCard);
        themeRows = new LinearLayout(this);
        themeRows.setOrientation(LinearLayout.VERTICAL);
        lookCard.addView(themeRows);
        lookCard.addView(hint("切 tab 时整块面板跟着变。改完回微信 / QQ 重新打开一次悬浮面板生效。"));
        root.addView(lookCard, blockParams());
        renderThemeRows();

        // ---------- 通用 ----------
        root.addView(sectionTitle("通用"));
        LinearLayout generalCard = group();
        iconValue = valueText(iconHidden() ? "已隐藏" : "显示中", Ui.SUB);
        generalCard.addView(row("隐藏桌面图标",
                "隐藏后拨号盘输入 *#*#112233#*#* 重新打开",
                iconValue, true, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        toggleIcon();
                    }
                }));
        root.addView(generalCard, blockParams());

        // ---------- 脚本 ----------
        root.addView(sectionTitle("脚本"));
        LinearLayout scriptCard = group();
        scriptValue = valueText("…", Ui.TEXT);
        TextView scriptSum = Ui.text(this, "读取中…", 11f, Ui.SUB, false);
        scriptSummary = scriptSum;
        scriptCard.addView(rowView("脚本列表", scriptSum, scriptValue, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openScriptFolder();
                    }
                }));
        addDivider(scriptCard);
        scriptCard.addView(row("导入脚本（.js）", "从本地文件里挑一个 .js",
                null, true, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        pickSource();
                    }
                }));
        addDivider(scriptCard);
        scriptCard.addView(row("从网络链接导入", "粘 http/https 直链，GitHub 自动换 raw",
                null, true, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        importFromUrl();
                    }
                }));
        addDivider(scriptCard);
        scriptCard.addView(row("脚本怎么写", "home / search / resolve 三个函数",
                null, true, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showScriptHelp();
                    }
                }));
        addDivider(scriptCard);
        scriptCard.addView(row("复制脚本模板", "模板进剪贴板，改改就能导入",
                null, true, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        copyScriptTemplate();
                    }
                }));
        root.addView(scriptCard, blockParams());

        // ---------- 运行状态 ----------
        root.addView(sectionTitle("运行状态"));
        LinearLayout runCard = group();
        statusValue = valueText("检测中…", Ui.SUB);
        runCard.addView(row("模块状态", "LSPosed 是否已加载本模块", statusValue, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showStatusDetail();
                    }
                }));
        addDivider(runCard);
        rootValue = valueText("检测中…", Ui.SUB);
        runCard.addView(row("设备 Root", "只读探测，不申请 root 权限", rootValue, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showRootDetail();
                    }
                }));
        addDivider(runCard);
        hostValue = valueText("读取中…", Ui.SUB);
        runCard.addView(row("宿主运行状态", "微信 / QQ 进程回写的挂载结果", hostValue, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showHostDetail();
                    }
                }));
        addDivider(runCard);
        configValue = valueText("读取中…", Ui.TEXT);
        runCard.addView(row("内置配置", "hook 点位 / 发送链路", configValue, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        viewConfig();
                    }
                }));
        addDivider(runCard);
        runCard.addView(row("刷新状态", "重新读一次模块与宿主回报", null, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        refresh();
                        toast("已刷新");
                    }
                }));
        root.addView(runCard, blockParams());

        // ---------- 关于 ----------
        root.addView(sectionTitle("关于"));
        LinearLayout aboutCard = group();
        aboutCard.addView(row("使用说明", "从启用模块到发出第一条消息", null, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        showUsage();
                    }
                }));
        addDivider(aboutCard);
        aboutCard.addView(row("版本", "当前已安装的模块版本", valueText(versionName(), Ui.TEXT),
                false, null));
        addDivider(aboutCard);
        aboutCard.addView(row("作者 GitHub", "github.com/kx9007", null, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openGithub();
                    }
                }));
        addDivider(aboutCard);
        aboutCard.addView(row("捐赠打赏", "跳转到作者 GitHub 主页", null, true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openGithub();
                    }
                }));
        root.addView(aboutCard, blockParams());

        TextView footer = Ui.text(this,
                versionLine() + " · 仅供技术学习与研究。语音内容由你配置的接口/脚本决定，请遵守平台规则与法律法规。",
                10f, Ui.SUB, false);
        footer.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(footer, this, 4, 10, 4, 0);
        root.addView(footer);
        return scroll;
    }

    /** 名片：头像居中，下面名称、版本、两枚状态胶囊、GitHub、打赏按钮 */
    private View hero() {
        int accent = Ui.primary(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Ui.mix(Ui.CARD, accent, Ui.isDark(this) ? 0.22f : 0.10f), Ui.CARD});
        bg.setCornerRadius(Ui.dp(this, 24));
        bg.setStroke(Ui.dp(this, 0.8f), Ui.mix(Ui.CARD, accent, 0.38f));
        box.setBackground(bg);
        Ui.pad(box, this, 20, 26, 20, 18);

        box.addView(avatarView());

        TextView name = Ui.text(this, getString(com.kx.voicehook.R.string.app_name),
                21f, Ui.TEXT, true);
        LinearLayout.LayoutParams nameParams = wrapParams();
        nameParams.topMargin = Ui.dp(this, 14);
        box.addView(name, nameParams);

        TextView version = Ui.text(this, versionName() + " · 微信 / QQ 语音·图片·文件自定义 Hook",
                11f, Ui.SUB, false);
        LinearLayout.LayoutParams versionParams = wrapParams();
        versionParams.topMargin = Ui.dp(this, 5);
        box.addView(version, versionParams);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER);
        lspChip = chip("LSPosed 检测中");
        rootChip = chip("Root 检测中");
        chips.addView(lspChip);
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gap.leftMargin = Ui.dp(this, 8);
        chips.addView(rootChip, gap);
        LinearLayout.LayoutParams chipsParams = wrapParams();
        chipsParams.topMargin = Ui.dp(this, 14);
        box.addView(chips, chipsParams);

        final TextView github = Ui.text(this, "作者 GitHub · github.com/kx9007",
                11.5f, accent, true);
        LinearLayout.LayoutParams githubParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        githubParams.topMargin = Ui.dp(this, 16);
        github.setBackground(Ui.selectable(this, 10f));
        Ui.pad(github, this, 8, 5, 8, 5);
        github.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openGithub();
            }
        });
        box.addView(github, githubParams);

        TextView donate = Ui.button(this, "♥  捐赠打赏", DONATE, Color.WHITE);
        donate.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        Ui.pad(donate, this, 14, 12, 14, 12);
        LinearLayout.LayoutParams donateParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        donateParams.topMargin = Ui.dp(this, 14);
        donate.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openGithub();
            }
        });
        box.addView(donate, donateParams);
        return box;
    }

    /** 圆形头像：外圈描边 + 内层椭圆裁切；联网显示 QQ 头像，断网退回模块内置那张 */
    private View avatarView() {
        int size = Ui.dp(this, 92);
        int accent = Ui.primary(this);

        FrameLayout ring = new FrameLayout(this);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setShape(GradientDrawable.OVAL);
        ringBg.setColor(Ui.mix(Ui.CARD, accent, 0.30f));
        ringBg.setStroke(Ui.dp(this, 2.5f), accent);
        int pad = Ui.dp(this, 4);
        ring.setBackground(ringBg);
        ring.setPadding(pad, pad, pad, pad);
        ring.setLayoutParams(new LinearLayout.LayoutParams(size, size));

        ImageView avatar = new ImageView(this);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatar.setClipToOutline(true);
        avatar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        android.graphics.Bitmap fallback =
                com.kx.voicehook.core.ModuleAssets.bitmap(this, "bubble_avatar.jpg", 320);
        com.kx.voicehook.net.ImageLoader.load(AVATAR_URL, avatar, fallback);
        ring.addView(avatar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return ring;
    }

    private TextView chip(String text) {
        TextView tv = Ui.text(this, text, 10.5f, Ui.SUB, true);
        tv.setGravity(Gravity.CENTER);
        Ui.pad(tv, this, 10, 5, 10, 5);
        tv.setBackground(chipBg(Ui.SUB));
        return tv;
    }

    private GradientDrawable chipBg(int color) {
        GradientDrawable d = Ui.round(this, Ui.mix(Ui.CARD, color, 0.18f), 20f);
        d.setStroke(Ui.dp(this, 0.8f), Ui.mix(Ui.CARD, color, 0.55f));
        return d;
    }

    private void styleChip(TextView chip, String text, int color) {
        if (chip == null) {
            return;
        }
        chip.setText(text);
        chip.setTextColor(color);
        chip.setBackground(chipBg(color));
    }

    // ==================== 分组与设置行 ====================

    /** 分组小标题 */
    private View sectionTitle(String text) {
        TextView tv = Ui.text(this, text, 11.5f, Ui.SUB, true);
        tv.setLetterSpacing(0.06f);
        Ui.pad(tv, this, 6, 8, 6, 9);
        return tv;
    }

    /** 分组卡片：一块圆角容器，行与行之间只有一条细分割线 */
    private LinearLayout group() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(this, Ui.CARD, 16f));
        return card;
    }

    // ==================== 隐藏桌面图标 ====================

    /** launcher 组件当前是否被手动禁用（= 图标已隐藏） */
    private boolean iconHidden() {
        try {
            return getPackageManager().getComponentEnabledSetting(
                    new ComponentName(this, MainActivity.class))
                    == PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void toggleIcon() {
        if (!iconHidden()) {
            MiuixDialog.confirm(this, "隐藏桌面图标",
                    "隐藏后桌面看不到本 App 的图标，模块功能（悬浮球 / 发送 / 脚本）不受影响。\n\n"
                            + "重新打开的方式：\n"
                            + "· 系统拨号盘输入 *#*#112233#*#*\n"
                            + "· LSPosed 管理器 → 本模块 → 启动 App",
                    null, "隐藏", "取消", new MiuixDialog.Result() {
                        @Override
                        public void onResult(boolean ok, String text) {
                            if (!ok) {
                                return;
                            }
                            setIconHidden(true);
                            refreshIconRow();
                            toast("已隐藏。拨号盘输入 *#*#112233#*#* 可重新打开");
                        }
                    });
            return;
        }
        setIconHidden(false);
        refreshIconRow();
        toast("桌面图标已恢复显示");
    }

    private void setIconHidden(boolean hidden) {
        try {
            getPackageManager().setComponentEnabledSetting(
                    new ComponentName(this, MainActivity.class),
                    hidden ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Throwable t) {
            toast("设置失败: " + t.getMessage());
        }
    }

    private void refreshIconRow() {
        if (iconValue != null) {
            iconValue.setText(iconHidden() ? "已隐藏" : "显示中");
            iconValue.setTextColor(iconHidden() ? 0xFFFFB74D : Ui.SUB);
        }
    }

    /** 一行设置：标题 + 说明 + 右侧值 + chevron，整行可点 */
    private View row(String title, String summary, TextView value, boolean chevron,
                     View.OnClickListener click) {
        TextView sum = null;
        if (!TextUtils.isEmpty(summary)) {
            sum = Ui.text(this, summary, 11f, Ui.SUB, false);
        }
        return rowView(title, sum, value, chevron, click);
    }

    /** 说明文字由调用方持有（脚本名列表要随刷新改） */
    private View rowView(String title, TextView summary, TextView value, boolean chevron,
                         View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(row, this, 16, 13, 14, 13);
        row.setBackground(Ui.selectable(this, 12f));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Ui.text(this, title, 14f, Ui.TEXT, false));
        if (summary != null) {
            summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            summary.setTextColor(Ui.SUB);
            summary.setMaxLines(1);
            summary.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            sp.topMargin = Ui.dp(this, 3);
            texts.addView(summary, sp);
        }
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (value != null) {
            LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            vp.leftMargin = Ui.dp(this, 10);
            row.addView(value, vp);
        }
        if (chevron) {
            TextView arrow = Ui.text(this, "›", 18f, Ui.SUB, false);
            Ui.pad(arrow, this, 8, 0, 0, 2);
            row.addView(arrow);
        }
        if (click != null) {
            row.setClickable(true);
            row.setOnClickListener(click);
        }
        return row;
    }

    /** 右侧值：一行、超长省略 */
    private TextView valueText(String text, int color) {
        TextView tv = Ui.text(this, text, 12f, color, false);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setMaxWidth(Ui.dp(this, 132));
        tv.setGravity(Gravity.END);
        return tv;
    }

    /** 分组底部的补充说明 */
    private View hint(String text) {
        TextView tv = Ui.text(this, text, 10.5f, Ui.SUB, false);
        tv.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(tv, this, 16, 8, 16, 14);
        return tv;
    }

    private void addDivider(LinearLayout card) {
        View divider = new View(this);
        divider.setBackgroundColor(Ui.divider(this));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.7f)));
        lp.leftMargin = Ui.dp(this, 16);
        card.addView(divider, lp);
    }

    private LinearLayout.LayoutParams blockParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Ui.dp(this, 6);
        return lp;
    }

    private LinearLayout.LayoutParams wrapParams() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** 已安装包的版本名，避免和 build-apk.sh 里的常量对不上 */
    private String versionName() {
        try {
            return "v" + getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "v1.0.55";
        }
    }

    private String versionLine() {
        String name = versionName();
        return name.startsWith("v") ? name : "v" + name;
    }

    private void openGithub() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)));
        } catch (Throwable t) {
            copyToClipboard("作者 GitHub", GITHUB_URL);
            toast("没有浏览器，链接已复制：" + GITHUB_URL);
        }
    }

    // ---------- 主题色 ----------

    private void renderThemeRows() {
        if (themeRows == null) {
            return;
        }
        themeRows.removeAllViews();
        themeRows.addView(themeRow("音乐页", ThemePrefs.KEY_MUSIC, ThemePrefs.music(this)));
        themeRows.addView(themeRow("图片页", ThemePrefs.KEY_IMAGE, ThemePrefs.image(this)));
        themeRows.addView(themeRow("脚本 / 接口页", ThemePrefs.KEY_OTHER, ThemePrefs.other(this)));
    }

    /** 一行 = 「音乐页 · 红」+ 八个色点，选中的那个描一圈 */
    private View themeRow(final String label, final String key, final int current) {
        int safe = current >= 0 && current < Ui.PALETTE.length ? current : 0;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        Ui.pad(box, this, 16, 10, 16, 12);

        box.addView(Ui.text(this, label + " · " + Ui.PALETTE_NAMES[safe], 12.5f, Ui.TEXT, true));

        LinearLayout dots = new LinearLayout(this);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams dotsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dotsParams.topMargin = Ui.dp(this, 8);
        dots.setLayoutParams(dotsParams);

        for (int i = 0; i < Ui.PALETTE.length; i++) {
            final int idx = i;
            boolean selected = idx == safe;
            int size = Ui.dp(this, selected ? 28 : 22);
            View dot = new View(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.setMargins(0, 0, Ui.dp(this, 11), 0);
            dot.setLayoutParams(lp);
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(Ui.PALETTE[idx]);
            if (selected) {
                // 描边跟文字同色：深色下白圈，浅色下黑圈，两种主题都看得见
                bg.setStroke(Ui.dp(this, 2), Ui.TEXT);
            }
            dot.setBackground(bg);
            dot.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    ThemePrefs.set(MainActivity.this, key, idx);
                    ThemePrefs.apply(MainActivity.this);
                    renderThemeRows();
                    toast(label + "改成「" + Ui.PALETTE_NAMES[idx] + "」了");
                }
            });
            dots.addView(dot);
        }
        box.addView(dots);
        return box;
    }

    // ---------- 状态详情弹窗 ----------

    private void showStatusDetail() {
        boolean active = Status.isActive();
        MiuixDialog.alert(this, "模块状态",
                (active ? "**已激活** —— LSPosed 已经加载了本模块。"
                        : "**未激活** —— LSPosed 还没有加载本模块。") + "\n\n"
                        + "① 在 LSPosed 里启用本模块，作用域勾选微信（com.tencent.mm）和 / 或 QQ（com.tencent.mobileqq）；\n"
                        + "② 强行停止宿主后重新打开；\n"
                        + "③ 悬浮球是宿主右侧中部那颗 56dp 的圆形头像 —— 任何页面都会出现，"
                        + "看到它就说明模块生效了。",
                null);
    }

    private void showRootDetail() {
        String root = RootStatus.label(this);
        MiuixDialog.alert(this, "设备 Root",
                (root.isEmpty() ? "**未检测到 Root**"
                        : (root.startsWith("已 Root") ? "**已 Root**"
                        : "**已 Root** —— " + root)) + "\n\n"
                        + "这里只做只读探测，不会申请 root 权限、更不会执行 `su`，"
                        + "所以不会弹授权框：\n\n"
                        + "① 看有没有装 Root 管理器（Magisk / KernelSU / APatch / SuperSU）；\n"
                        + "② 看本进程的 `/proc/self/maps`、`/proc/self/mounts` 里有没有注入痕迹；\n"
                        + "③ 看系统里有没有 `su` 可执行文件。\n\n"
                        + "把管理器「隐藏」或改了包名时 ①② 都可能看不到，那就会退回「未 Root」。"
                        + "只要 LSPosed 能加载本模块，设备实际上是具备 root 能力的。",
                null);
    }

    private void showHostDetail() {
        MiuixDialog.alert(this, "宿主运行状态",
                (TextUtils.isEmpty(hostRaw)
                        ? "还没有收到宿主回报。\n\n打开微信 / QQ（任意页面即可），右侧中部应出现头像悬浮球；回到本页就会显示挂载结果。"
                        : hostRaw + "\n\n")
                        + "这行内容由微信 / QQ 进程回写：「已注入进程」说明模块进了宿主，"
                        + "「悬浮球已挂载 ✓」说明球已经在界面上。一直空着就检查作用域是否勾选、"
                        + "宿主是否被强行停止后重开。",
                null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        // ① 名片上的两枚状态 + 「模块状态」行的值
        boolean active = Status.isActive();
        statusValue.setText(active ? "已激活" : "未激活");
        statusValue.setTextColor(active ? Ui.OK : Ui.DANGER);
        styleChip(lspChip, active ? "LSPosed 已激活" : "LSPosed 未激活",
                active ? Ui.OK : Ui.DANGER);

        String root = RootStatus.label(this);
        if (root.isEmpty()) {
            styleChip(rootChip, "未 Root", Ui.SUB);
        } else if (root.startsWith("已 Root")) {
            styleChip(rootChip, root, Ui.OK);
        } else {
            styleChip(rootChip, "已 Root · " + root, Ui.OK);
        }
        if (rootValue != null) {
            rootValue.setText(root.isEmpty() ? "未 Root" : root);
            rootValue.setTextColor(root.isEmpty() ? Ui.DANGER : Ui.OK);
        }

        // ② 内置配置
        String raw = prefs().getString(Constants.PREFS_KEY_JSON, "");
        if (TextUtils.isEmpty(raw)) {
            configValue.setText("内置");
        } else {
            try {
                InterfaceConfig cfg = new InterfaceConfig(new JSONObject(raw));
                configValue.setText("自定义");
            } catch (Throwable t) {
                configValue.setText("读取失败");
            }
        }

        // ③ 宿主回报：行里只放一句短结论，完整内容进详情弹窗
        hostRaw = readHostStatus();
        if (TextUtils.isEmpty(hostRaw)) {
            hostValue.setText("等待回报");
            hostValue.setTextColor(Ui.SUB);
        } else if (hostRaw.contains("✓")) {
            hostValue.setText("悬浮球已挂载");
            hostValue.setTextColor(Ui.OK);
        } else {
            hostValue.setText("已注入进程");
            hostValue.setTextColor(Ui.WARN);
        }
        refreshScripts();
    }

    /** 已装脚本：ContentProvider 里存着，宿主来取。模块本身不含任何内置脚本。 */
    private void refreshScripts() {
        if (scriptValue == null) {
            return;
        }
        java.util.List<String> names = listPushedScripts();
        scriptValue.setText(names.isEmpty() ? "空" : names.size() + " 个");
        scriptValue.setTextColor(names.isEmpty() ? Ui.SUB : Ui.OK);
        if (scriptSummary == null) {
            return;
        }
        if (names.isEmpty()) {
            scriptSummary.setText("还没有脚本，点下面两个入口导入");
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(2, names.size()); i++) {
            if (i > 0) {
                sb.append(" · ");
            }
            sb.append(stripJs(names.get(i)));
        }
        if (names.size() > 2) {
            sb.append(" …");
        }
        scriptSummary.setText(sb.toString());
    }

    /** 列表里只显示脚本名，扩展名是废话 */
    private static String stripJs(String name) {
        if (name == null) {
            return "";
        }
        return name.toLowerCase().endsWith(".js") ? name.substring(0, name.length() - 3) : name;
    }

    private java.util.List<String> listPushedScripts() {
        java.util.List<String> out = new java.util.ArrayList<>();
        try {
            Bundle result = getContentResolver().call(Uri.parse(Constants.PROVIDER_URI),
                    ConfigProvider.METHOD_SOURCE_LIST, null, null);
            if (result != null) {
                String[] names = result.getStringArray("names");
                if (names != null) {
                    java.util.Collections.addAll(out, names);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 复制一份带头部元信息的 JS 模板：粘贴改改就能导入 */
    private void copyScriptTemplate() {
        String template = "/* ============================================================\n"
                + " * 脚本名称：我的源\n"
                + " * 脚本作者：你的名字\n"
                + " * 脚本版本：1.0.0\n"
                + " * 适用类型：music\n"
                + " * 搜索方法：GET https://example.com/api/search?q=\n"
                + " * 图标：♪\n"
                + " * 脚本说明：一句话说清这个源能搜什么。\n"
                + " * ============================================================ */\n"
                + "\n"
                + "// 打开页面时没输关键词：出榜单/首页内容（下滑会接着翻页，ctx.page 递增）\n"
                + "function home(ctx) {\n"
                + "  var res = ctx.request(\"https://example.com/api/top?page=\" + ctx.page\n"
                + "      + \"&limit=\" + ctx.limit);\n"
                + "  if (!res.ok) throw new Error(\"榜单失败 HTTP \" + res.status);\n"
                + "  var data = ctx.parse(res.body);\n"
                + "  var list = data.list || data.data || [];\n"
                + "  return {\n"
                + "    items: list.map(function (it) {\n"
                + "      return { title: it.name, subtitle: it.singerName, cover: it.cover,\n"
                + "               id: String(it.id), extra: String(it.id) };\n"
                + "    }),\n"
                + "    hasMore: list.length >= ctx.limit\n"
                + "  };\n"
                + "}\n"
                + "\n"
                + "// 用户输了关键词：返回条目数组，media 可以留空，等 resolve 再换真实地址\n"
                + "function search(ctx) {\n"
                + "  var res = ctx.request(\"https://example.com/api/search?q=\" + ctx.encode(ctx.keyword)\n"
                + "      + \"&page=\" + ctx.page);\n"
                + "  if (!res.ok) throw new Error(\"搜索失败 HTTP \" + res.status);\n"
                + "  var data = ctx.parse(res.body);\n"
                + "  var list = data.list || data.data || [];\n"
                + "  return {\n"
                + "    items: list.map(function (it) {\n"
                + "      return { title: it.name, subtitle: it.artist, cover: it.cover,\n"
                + "               extra: String(it.id) };\n"
                + "    }),\n"
                + "    hasMore: list.length >= ctx.limit\n"
                + "  };\n"
                + "}\n"
                + "\n"
                + "// 解析：点试听/发送时调用，把 extra 换成可播放地址\n"
                + "function resolve(item, ctx) {\n"
                + "  var res = ctx.request(\"https://example.com/api/url?id=\" + ctx.encode(item.extra));\n"
                + "  var data = ctx.parse(res.body);\n"
                + "  return { media: data.url };\n"
                + "}\n";
        copyToClipboard("VoiceHook 脚本模板", template);
        toast("模板已复制：存成 xxx.js 后点「导入脚本」");
    }

    private void showScriptHelp() {
        showTextDialog("脚本怎么写",
                "### 一个 .js 文件 = 一个脚本 = 一个源\n"
                        + "搜索、首页榜单、播放地址解析都写在同一个文件里。\n\n"
                        + "---\n"
                        + "### ① 开头注释（导入前会展示给用户确认）\n"
                        + "```\n"
                        + "/*\n"
                        + " * 脚本名称：QQ音乐\n"
                        + " * 脚本作者：kx\n"
                        + " * 脚本版本：1.0.0\n"
                        + " * 适用类型：music      // music 或 image\n"
                        + " * 搜索方法：GET https://api.example.com/qq/search\n"
                        + " * 图标：https://xxx/icon.png   // emoji / 网址 / base64 都行\n"
                        + " * 脚本说明：一句话说清能搜什么\n"
                        + " */\n"
                        + "```\n\n"
                        + "### ② function home(ctx) —— 可选，首页榜单\n"
                        + "打开页面 / 清空搜索框时调用，下滑会自动接着翻页。\n"
                        + "写法和 search 一样，返回 `{items, hasMore}` 或数组。\n\n"
                        + "### ③ function search(ctx) —— 必需\n"
                        + "`ctx.keyword / page / limit / kind / home`\n"
                        + "返回 `[{title, subtitle, cover, media, duration, extra, headers}]`\n"
                        + "或 `{items: [...], hasMore: true}`（hasMore 决定滑到底还要不要下一页）。\n\n"
                        + "### ④ function resolve(item, ctx) —— 可选\n"
                        + "试听/发送前调用，返回 `{url, headers}`；地址过期 403 会自动再来一次。\n\n"
                        + "---\n"
                        + "### 网络\n"
                        + "`ctx.request(url, {method, headers, body, form, json, cookies, timeoutMs})`\n"
                        + "→ `{ok, status, body, text, type, headers, cookies, json()}`\n"
                        + "还有 `ctx.get / post / getJson / postJson`。\n\n"
                        + "### 编码 / 哈希 / 文本\n"
                        + "`encode decode · b64 b64d · hex unhex`\n"
                        + "`md5 sha1 sha256 · hmacSha1 hmacSha256`\n"
                        + "`parse stringify · match matchAll replace`\n"
                        + "`now time uuid random sleep`\n\n"
                        + "### 弹窗 / 存储\n"
                        + "- `ctx.alert(标题, 内容)` —— **支持 Markdown 和彩色文字**\n"
                        + "- `ctx.confirm(标题, 内容)` —— 返回 true / false\n"
                        + "- `ctx.prompt(标题, 内容, 默认值)` —— 返回输入的字符串\n"
                        + "- `ctx.toast(内容)` / `ctx.log(...)` / `console.log(...)`\n"
                        + "- `ctx.store.set/get/remove/clear/all` —— 脚本级持久化\n\n"
                        + "> alert 里的彩色写法：`<color=#ff3b30>红字</color>` 或 `<font color=\"orange\">橙字</font>`\n\n"
                        + "脚本只能联网，读不到文件、也反射不了 Java，写错不会把微信搞崩。",
                false);
    }

    private void copyToClipboard(String label, String text) {
        try {
            ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText(label, text));
            }
        } catch (Throwable ignored) {
        }
    }

    private String readHostStatus() {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(Uri.parse(Constants.PROVIDER_URI),
                    new String[]{ConfigProvider.KEY_STATUS}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getString(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /**
     * 打开「脚本文件夹」：把用户装过的脚本原原本本列出来，能看源码、能改完再导入。
     * 接口配置（发送策略 / SILK 参数）走内置默认，不再让用户接触 JSON。
     */
    private void openScriptFolder() {
        try {
            startActivity(new Intent(this, ScriptFolderActivity.class));
        } catch (Throwable t) {
            toast("打不开脚本文件夹：" + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (requestCode != REQ_SOURCE) {
            return;
        }
        Uri uri = data.getData();
        InputStream in = null;
        try {
            in = getContentResolver().openInputStream(uri);
            String text = readText(in);
            applySource(scriptNameOf(uri, text, ".js"), text);
        } catch (Throwable t) {
            toast("读取失败：" + t.getMessage());
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private String scriptNameOf(Uri uri, String text, String defaultExt) {
        String name = "";
        try {
            name = uri.getLastPathSegment();
        } catch (Throwable ignored) {
        }
        if (name == null || name.isEmpty()) {
            name = "script_" + System.currentTimeMillis() + defaultExt;
        } else {
            int slash = name.lastIndexOf('/');
            if (slash >= 0) {
                name = name.substring(slash + 1);
            }
            if (!name.contains(".")) {
                name = name + defaultExt;
            }
        }
        return name;
    }

    private static boolean looksLikeJson(String text) {
        if (text == null) {
            return false;
        }
        String t = text.trim();
        return t.startsWith("{") || t.startsWith("[");
    }

    /** 从网络链接导入：粘一个脚本直链，下来之后走和本地文件一样的安装确认 */
    private void importFromUrl() {
        MiuixDialog.promptUri(this, "从网络链接导入",
                "粘一个 **http/https 直链**，比如 `raw.githubusercontent.com/用户/仓库/main/xxx.js`。\n\n"
                        + "GitHub 的 `blob` 链接会自动换成 raw，不写 `https://` 也会自动补。\n"
                        + "下载完会先让你确认「这是什么」，点安装才进模块。",
                null, "", "下载", "取消", new MiuixDialog.Result() {
                    @Override
                    public void onResult(boolean ok, String text) {
                        if (ok) {
                            fetchScript(text);
                        }
                    }
                });
    }

    private void fetchScript(final String raw) {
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
                            applySource(name, body);
                        }
                    });
                } catch (final Throwable t) {
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                            MiuixDialog.alert(MainActivity.this, "下载失败",
                                    msg + "\n\n链接：\n`" + url + "`\n\n"
                                            + "GitHub 请用 **Raw** 链接；私有仓库、已删除的文件都会失败。",
                                    null);
                        }
                    });
                }
            }
        }, "script-net-import").start();
    }

    private void pickSource() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "text/javascript", "application/javascript", "text/plain", "*/*"});
            startActivityForResult(intent, REQ_SOURCE);
        } catch (Throwable t) {
            toast("无法打开文件选择器：" + t.getMessage());
        }
    }

    /**
     * 导入脚本：先只读文件头注释（不执行脚本），把「这是什么」摆给用户确认，
     * 点「安装」才真正写进 provider。用户写了什么、会访问哪个域名，安装前就能看见。
     */
    private void applySource(final String name, final String body) {
        if (body == null || body.trim().isEmpty()) {
            toast("脚本内容为空");
            return;
        }
        if (looksLikeJson(body)) {
            MiuixDialog.alert(this, "这不是可用的脚本",
                    "这是**旧版 JSON 源**。现在的脚本必须是 `.js`，搜索和解析都写在同一个文件里。",
                    null);
            return;
        }
        final com.kx.voicehook.source.ScriptMeta meta;
        try {
            meta = com.kx.voicehook.source.ScriptMeta.parse(body);
        } catch (Throwable t) {
            // 网络导入时常见：下到了别的东西（别人仓库里的普通 .js、README…），
            // 用 toast 一闪而过根本看不清，必须弹出来说明缺什么
            MiuixDialog.alert(this, "这不是可用的脚本",
                    "**" + (t.getMessage() == null ? "读不出头部注释" : t.getMessage()) + "**\n\n"
                            + "脚本开头要先声明它是什么：\n"
                            + "```\n// 脚本名称：我的音乐\n// 适用类型：music\n```",
                    null);
            return;
        }
        if (!body.contains("search")) {
            MiuixDialog.alert(this, "这不是可用的脚本",
                    "里面没有 **`search(ctx)`** 函数，装上也没法搜索。", null);
            return;
        }
        final String fileName = name.toLowerCase().endsWith(".js") ? name : name + ".js";
        showInstallDialog(meta, fileName, body);
    }

    /** 安装确认弹窗：名称/类型/版本/作者/文件名/说明，确认后才写入 */
    private void showInstallDialog(final com.kx.voicehook.source.ScriptMeta meta,
                                   final String fileName, final String body) {
        final Dialog dialog = new Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.round(this, Ui.PANEL, 18f));
        Ui.pad(box, this, 20, 16, 20, 16);

        box.addView(Ui.text(this, "安装脚本", 16f, Ui.TEXT, true));

        TextView nameView = Ui.text(this, meta.name, 19f, Ui.TEXT, true);
        Ui.pad(nameView, this, 0, 12, 0, 2);
        box.addView(nameView);

        StringBuilder metaLine = new StringBuilder();
        metaLine.append(meta.kindLabel()).append("脚本 · v").append(meta.version)
                .append(" · 作者 ").append(meta.author);
        box.addView(Ui.text(this, metaLine.toString(), 11.5f, Ui.SUB, false));

        LinearLayout fileRow = new LinearLayout(this);
        fileRow.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(fileRow, this, 0, 10, 0, 0);
        fileRow.addView(Ui.text(this, "文件", 11f, Ui.SUB, false));
        TextView fileValue = Ui.text(this, fileName, 11f, Ui.TEXT, false);
        LinearLayout.LayoutParams fileParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fileParams.setMargins(Ui.dp(this, 10), 0, 0, 0);
        fileRow.addView(fileValue, fileParams);
        box.addView(fileRow);

        View divider = new View(this);
        divider.setBackgroundColor(Ui.divider(this));
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.6f)));
        dividerParams.setMargins(0, Ui.dp(this, 12), 0, 0);
        box.addView(divider, dividerParams);

        TextView descTitle = Ui.text(this, "说明", 11f, Ui.SUB, false);
        Ui.pad(descTitle, this, 0, 12, 0, 4);
        box.addView(descTitle);

        TextView desc = Ui.text(this,
                meta.desc.isEmpty() ? "（作者没有写说明）" : meta.desc, 12.5f, Ui.TEXT, false);
        desc.setLineSpacing(Ui.dp(this, 2), 1f);
        box.addView(desc);

        TextView note = Ui.text(this,
                "装上后去聊天页点悬浮球 → 「脚本」页点一下选用。"
                        + "脚本只在你点搜索/试听时执行，只能联网，读不到你的文件。",
                10.5f, Ui.SUB, false);
        note.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(note, this, 0, 12, 0, 0);
        box.addView(note);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(actions, this, 0, 16, 0, 0);

        TextView cancel = Ui.button(this, "取消", Ui.CARD_2, Ui.TEXT);
        TextView install = Ui.button(this, "安装", Ui.ACCENT, Color.WHITE);
        LinearLayout.LayoutParams leftParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        leftParams.setMargins(0, 0, Ui.dp(this, 5), 0);
        LinearLayout.LayoutParams rightParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rightParams.setMargins(Ui.dp(this, 5), 0, 0, 0);
        actions.addView(cancel, leftParams);
        actions.addView(install, rightParams);
        box.addView(actions);

        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                toast("已取消，没有导入");
            }
        });
        install.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                saveSource(fileName, body, meta.name);
            }
        });

        dialog.setContentView(box);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.9f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void saveSource(String name, String body, String label) {
        try {
            Bundle args = new Bundle();
            args.putString("name", name);
            args.putString("body", body);
            Bundle r = getContentResolver().call(Uri.parse(Constants.PROVIDER_URI),
                    ConfigProvider.METHOD_SOURCE_SAVE, null, args);
            boolean ok = r != null && r.getBoolean("ok", false);
            toast(ok ? "已安装脚本：" + label + "（进聊天页 → 悬浮球「脚本」页点一下选用）"
                    : "安装失败：名字为空或内容过大");
            refreshScripts();
        } catch (Throwable t) {
            toast("安装失败：" + t.getMessage());
        }
    }

    private void copyExample() {
        try {
            String json = readText(getAssets().open("interfaces.default.json"));
            ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("VoiceHook 接口文件", json));
            }
            toast("示例已复制，可粘贴到编辑器里改");
        } catch (Throwable t) {
            toast("读取示例失败：" + t.getMessage());
        }
    }

    private void viewConfig() {
        String raw = prefs().getString(Constants.PREFS_KEY_JSON, "");
        if (TextUtils.isEmpty(raw)) {
            try {
                raw = readText(getAssets().open("interfaces.default.json"));
            } catch (Throwable ignored) {
                raw = "（读取失败）";
            }
        }
        try {
            raw = new JSONObject(raw).toString(2);
        } catch (Throwable ignored) {
        }
        showTextDialog("当前接口配置（只读）", raw, true);
    }

    private void showUsage() {
        String text = "1. 安装 APK 后，在 LSPosed 里启用「VoiceHook」，作用域勾选微信和/或 QQ。\n\n"
                + "2. 强行停止微信/QQ 再打开。1.0.3 起任何页面右侧中部都会出现头像悬浮球，"
                + "第一次挂上时会弹一条「VoiceHook 助手已就绪」的提示。\n\n"
                + "3. 点悬浮球 → 搜索音乐/图片 → 点条目试听/预览 → 点「发送」。\n"
                + "   · 音乐：下载后转成 24kHz / 32kbps SILK（FunBox 同款音质），再交给宿主发送链；\n"
                + "   · 图片：按接口文件里的 send.image 配置发送，未配置则保存到相册目录。\n\n"
                + "4. 搜索靠脚本，模块里没有任何内置脚本：\n"
                + "   · 一个 .js 文件 = 一个脚本 = 一个源；\n"
                + "   · 开头注释写名称 / 作者 / 版本 / 适用类型 / 说明；\n"
                + "   · search(ctx) 负责搜索，resolve(item, ctx) 负责换播放地址，两者在同一个脚本里；\n"
                + "   · 本页「导入脚本（.js）」→ 弹出安装确认（展示作者与说明）→ 安装；\n"
                + "   · 进聊天页点悬浮球 → 「脚本」页点一下选用，长按删除。\n\n"
                + "4.1 「接口」页可以看到当前生效的配置来源、发送策略、SILK 参数和当前脚本，"
                + "并支持导入新接口文件、切换脚本、热重载。\n\n"
                + "5. 只想要聊天页显示悬浮球？把接口文件 ui.onlyChatPages 改成 true。\n\n"
                + "6. 换微信/QQ 版本后如果发送失败，先看 LSPosed 日志里的「VoiceHook」tag：\n"
                + "   · 提示“类未找到” → 改 apps.*.send.steps.*.classCandidates；\n"
                + "   · 提示“方法未找到” → 改 methodCandidates / paramTypes；\n"
                + "   · 提示“队列实例未捕获” → 先在聊天里正常发一条消息再重试；\n"
                + "   · 提示“SILK 编码器不可用” → 用 -PwithSilk 编译 native，或把 silk.provider 改成 remote。\n\n"
                + "7. 接口文件字段说明见 README 和 example/voicehook.interfaces.example.json。";
        showTextDialog("使用说明", text, false);
    }

    private void showTextDialog(String title, String body, boolean mono) {
        if (!mono) {
            MiuixDialog.alert(this, title, body, null);
            return;
        }
        Dialog dialog = new Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.round(this, Ui.PANEL, 16f));
        Ui.pad(box, this, 18, 16, 18, 14);

        box.addView(Ui.text(this, title, 16f, Ui.TEXT, true));

        TextView content = Ui.text(this, body, mono ? 10f : 12f, Ui.TEXT, false);
        if (mono) {
            content.setTypeface(Typeface.MONOSPACE);
        }
        content.setTextIsSelectable(true);
        content.setLineSpacing(Ui.dp(this, 2), 1f);
        Ui.pad(content, this, 0, 10, 0, 10);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int height = (int) (getResources().getDisplayMetrics().heightPixels * 0.6f);
        box.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height));

        TextView close = Ui.button(this, "关闭", Ui.ACCENT, Color.WHITE);
        LinearLayout.LayoutParams closeParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        closeParams.setMargins(0, Ui.dp(this, 10), 0, 0);
        box.addView(close, closeParams);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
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

    private SharedPreferences prefs() {
        return getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static String readText(InputStream in) throws Exception {
        if (in == null) {
            throw new IllegalArgumentException("输入流为空");
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > 2 * 1024 * 1024) {
                throw new IllegalStateException("文件超过 2MB");
            }
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private void toast(String message) {
        try {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
