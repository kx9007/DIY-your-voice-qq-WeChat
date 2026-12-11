package com.kx.voicehook.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 悬浮窗视觉基础库 —— 复刻 compose-miuix-ui（Xiaomi HyperOS 设计语言）。
 *
 * <p>原库是 Kotlin Compose Multiplatform，无法用于本 Xposed 模块的 Java 原生 View 体系；
 * 这里按其官方配色表与组件规范精确还原：HyperOS 主色/表面容器三级、
 * squircle 连续曲率圆角的观感、按压反馈、细腻排版。全部程序化构建，
 * 不加载模块资源（宿主进程里加载模块资源麻烦且容易崩），零外部依赖。
 *
 * <p>配色跟随系统深浅色：{@link #init(Context)} 在悬浮窗创建时调用一次，
 * 把当前主题色写入静态字段，现有 {@code Ui.PANEL} 等引用无需改动即可自适应。
 */
public final class Ui {

    // ---------- HyperOS 官方配色（miuix ColorScheme，ARGB）----------
    public static final int PRIMARY_LIGHT = 0xFF3482FF;
    public static final int PRIMARY_DARK = 0xFF277AF7;
    public static final int ON_PRIMARY = 0xFFFFFFFF;
    public static final int PRIMARY_VARIANT_LIGHT = 0xFF3482FF;
    public static final int PRIMARY_VARIANT_DARK = 0xFF0073DD;
    public static final int PRIMARY_CONTAINER_LIGHT = 0xFF5D9BFF;
    public static final int PRIMARY_CONTAINER_DARK = 0xFF338FE4;
    public static final int TERTIARY_CONTAINER_LIGHT = 0xFFEAF2FF;
    public static final int TERTIARY_CONTAINER_DARK = 0xFF2B3B54;
    public static final int ON_TERTIARY_LIGHT = 0xFF3482FF;
    public static final int ON_TERTIARY_DARK = 0xFF4788FF;

    public static final int BACKGROUND_LIGHT = 0xFFFFFFFF;
    public static final int BACKGROUND_DARK = 0xFF242424;
    public static final int SURFACE_LIGHT = 0xFFF7F7F7;
    public static final int SURFACE_DARK = 0xFF000000;
    public static final int SURFACE_VARIANT_LIGHT = 0xFFFFFFFF;
    public static final int SURFACE_VARIANT_DARK = 0xFF242424;

    public static final int CONTAINER_LIGHT = 0xFFFFFFFF;
    public static final int CONTAINER_DARK = 0xFF242424;
    public static final int CONTAINER_HIGH_LIGHT = 0xFFF0F0F0;
    public static final int CONTAINER_HIGH_DARK = 0xFF292929;
    public static final int CONTAINER_HIGHEST_LIGHT = 0xFFE8E8E8;
    public static final int CONTAINER_HIGHEST_DARK = 0xFF2D2D2D;

    public static final int ON_BACKGROUND_LIGHT = 0xFF000000;
    public static final int ON_BACKGROUND_DARK = 0xE6FFFFFF;
    public static final int ON_BG_VARIANT_LIGHT = 0xFF8C93B0;
    public static final int ON_BG_VARIANT_DARK = 0xFF787E96;
    public static final int ON_CONTAINER_VARIANT_LIGHT = 0xFF959595;
    public static final int ON_CONTAINER_VARIANT_DARK = 0xFF737373;

    public static final int OUTLINE_LIGHT = 0xFFD9D9D9;
    public static final int OUTLINE_DARK = 0xFF404040;
    public static final int DIM_LIGHT = 0x4D000000;
    public static final int DIM_DARK = 0x99000000;

    public static final int ERROR_LIGHT = 0xFFE94634;
    public static final int ERROR_DARK = 0xFFF12522;
    public static final int SUCCESS_LIGHT = 0xFF21A675;
    public static final int SUCCESS_DARK = 0xFF4CD6A0;
    public static final int WARN_LIGHT = 0xFFFF9500;
    public static final int WARN_DARK = 0xFFFFB020;

    // ---------- 类型主题色（可在模块 App 里改：默认 音乐=红 / 图片=蓝 / 其他=绿）----------
    /** 可选色板：红 橙 琥珀 绿 青 蓝 紫 粉 */
    public static final int[] PALETTE = {
            0xFFE5484D, 0xFFF76B15, 0xFFFFB020, 0xFF30A46C,
            0xFF00A98F, 0xFF3C7BFF, 0xFF8E4EC6, 0xFFE93D82,
    };
    public static final String[] PALETTE_NAMES = {
            "红", "橙", "琥珀", "绿", "青", "蓝", "紫", "粉",
    };
    /** 默认：音乐红、图片蓝、其他（脚本/接口）绿 */
    public static final int DEFAULT_MUSIC = 0;
    public static final int DEFAULT_IMAGE = 5;
    public static final int DEFAULT_OTHER = 3;

    private static volatile int sMusicIdx = DEFAULT_MUSIC;
    private static volatile int sImageIdx = DEFAULT_IMAGE;
    private static volatile int sOtherIdx = DEFAULT_OTHER;

    // ---------- 当前主题色（init 时按系统深浅色赋值，默认深色）----------
    public static int SCRIM = DIM_DARK;
    public static int PANEL = BACKGROUND_DARK;
    public static int CARD = CONTAINER_HIGH_DARK;
    public static int CARD_2 = CONTAINER_HIGHEST_DARK;
    public static int TEXT = ON_BACKGROUND_DARK;
    public static int SUB = ON_BG_VARIANT_DARK;
    public static int ACCENT = PRIMARY_DARK;
    public static int OK = SUCCESS_DARK;
    public static int WARN = WARN_DARK;
    public static int DANGER = ERROR_DARK;

    /** 当前生效的强调色：null 表示跟随默认主色，music/image 时换成各自色 */
    private static volatile String sKind;
    /** 模块 App 里被 {@link #forceDark()} 锁成深色后，{@link #isDark(Context)} 也一律返回 true */
    private static volatile boolean sForcedDark;

    private Ui() {
    }

    /** 当前主题色（跟随系统深浅色） */
    public static void init(Context ctx) {
        boolean dark = isDark(ctx);
        SCRIM = dark ? DIM_DARK : DIM_LIGHT;
        PANEL = dark ? BACKGROUND_DARK : BACKGROUND_LIGHT;
        CARD = dark ? CONTAINER_HIGH_DARK : CONTAINER_HIGH_LIGHT;
        CARD_2 = dark ? CONTAINER_HIGHEST_DARK : SURFACE_LIGHT;
        TEXT = dark ? ON_BACKGROUND_DARK : ON_BACKGROUND_LIGHT;
        SUB = dark ? ON_BG_VARIANT_DARK : ON_BG_VARIANT_LIGHT;
        ACCENT = dark ? PRIMARY_DARK : PRIMARY_LIGHT;
        OK = dark ? SUCCESS_DARK : SUCCESS_LIGHT;
        WARN = dark ? WARN_DARK : WARN_LIGHT;
        DANGER = dark ? ERROR_DARK : ERROR_LIGHT;
    }

    /**
     * 强制使用深色配色。
     *
     * <p>模块 App 的两个 Activity 窗口底色都写死成 {@code 0xFF121418}（深色），
     * 但 {@link #init(Context)} 是跟系统深浅色走的 —— 系统处在浅色模式时
     * 文字会被刷成黑色，糊在深底上什么都看不见。所以模块 App 里直接锁死深色。
     * 宿主进程（悬浮窗）不走这里，那边仍然跟随宿主自己的深浅色。
     */
    public static void forceDark() {
        sForcedDark = true;
        SCRIM = DIM_DARK;
        PANEL = BACKGROUND_DARK;
        CARD = CONTAINER_HIGH_DARK;
        CARD_2 = CONTAINER_HIGHEST_DARK;
        TEXT = ON_BACKGROUND_DARK;
        SUB = ON_BG_VARIANT_DARK;
        ACCENT = PRIMARY_DARK;
        OK = SUCCESS_DARK;
        WARN = WARN_DARK;
        DANGER = ERROR_DARK;
    }

    public static void applyKind(Context ctx, String kind) {
        init(ctx);
        sKind = kind;
    }

    public static String kind() {
        return sKind;
    }

    /** 音乐页红、图片页蓝，其它（脚本/接口页）绿 —— 三套色都能在模块 App 里换 */
    public static int kindAccent(Context ctx, String kind) {
        if ("image".equals(kind)) {
            return paletteColor(ctx, sImageIdx);
        }
        if ("music".equals(kind)) {
            return paletteColor(ctx, sMusicIdx);
        }
        return paletteColor(ctx, sOtherIdx);
    }

    /** 当前页面生效的强调色（按钮、选中的 tab、进度条都用它） */
    public static int accentActive(Context ctx) {
        return sKind == null ? primary(ctx) : kindAccent(ctx, sKind);
    }

    public static int musicIdx() {
        return sMusicIdx;
    }

    public static int imageIdx() {
        return sImageIdx;
    }

    public static int otherIdx() {
        return sOtherIdx;
    }

    /**
     * 设置三套类型色（色板下标，见 {@link #PALETTE}）。
     * 负数/越界一律回落到默认色，免得配置文件被改坏了整块面板变透明。
     */
    public static void setKindPalette(int music, int image, int other) {
        sMusicIdx = clampIdx(music, DEFAULT_MUSIC);
        sImageIdx = clampIdx(image, DEFAULT_IMAGE);
        sOtherIdx = clampIdx(other, DEFAULT_OTHER);
    }

    private static int clampIdx(int idx, int def) {
        return idx >= 0 && idx < PALETTE.length ? idx : def;
    }

    /** 色板取色：深色模式提亮一档，否则红/紫在深底上糊成一团 */
    public static int paletteColor(Context ctx, int idx) {
        int base = PALETTE[clampIdx(idx, 0)];
        return isDark(ctx) ? mix(base, 0xFFFFFFFF, 0.22f) : base;
    }

    /**
     * 读三套类型色。
     *
     * <p>宿主进程（微信/QQ）和模块 App 是两个 UID，SharedPreferences 互不可见；
     * ContentProvider 能过，但受 Android 11 包可见性影响 —— 模块 App 进程没起来时
     * 调用会直接 "Unknown authority"。所以做两级：
     * <ol>
     *   <li>能问到模块 App 就以它为准，顺手把结果缓存到宿主自己的私有目录；</li>
     *   <li>问不到就读上次缓存（用户在模块 App 里改完，只要打开过一次就会留下缓存）。</li>
     * </ol>
     * 都拿不到才用默认 红/蓝/绿。
     */
    public static void loadKindPalette(Context ctx) {
        if (ctx == null) {
            return;
        }
        // ① 问模块 App
        try {
            android.os.Bundle r = ctx.getContentResolver().call(
                    android.net.Uri.parse(com.kx.voicehook.Constants.PROVIDER_URI),
                    "theme_get", null, null);
            if (r != null && r.getBoolean("ok", false)) {
                applyTheme(r.getInt("theme_music", -1), r.getInt("theme_image", -1),
                        r.getInt("theme_other", -1), "模块App");
                saveThemeCache(ctx);
                return;
            }
        } catch (Throwable t) {
            com.kx.voicehook.LogX.d("主题色: 问不到模块 App（" + t.getMessage() + "），看缓存");
        }
        // ② 宿主自己的缓存
        if (readThemeCache(ctx)) {
            return;
        }
        com.kx.voicehook.LogX.i("主题色：没有设置，用默认 红/蓝/绿");
    }

    /** 缓存文件放在各自进程的私有目录里：宿主读宿主自己的，模块 App 读自己的 */
    private static java.io.File themeCacheFile(Context ctx) {
        try {
            java.io.File dir = new java.io.File(ctx.getFilesDir(), "voicehook");
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            return new java.io.File(dir, "theme.txt");
        } catch (Throwable t) {
            return null;
        }
    }

    private static void saveThemeCache(Context ctx) {
        java.io.File f = themeCacheFile(ctx);
        if (f == null) {
            return;
        }
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            try {
                fos.write((sMusicIdx + "," + sImageIdx + "," + sOtherIdx).getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean readThemeCache(Context ctx) {
        java.io.File f = themeCacheFile(ctx);
        if (f == null || !f.isFile() || f.length() <= 0 || f.length() > 64) {
            return false;
        }
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            String text;
            try {
                byte[] buf = new byte[(int) f.length()];
                int n = in.read(buf);
                text = new String(buf, 0, Math.max(0, n), "UTF-8").trim();
            } finally {
                in.close();
            }
            String[] parts = text.split(",");
            if (parts.length < 3) {
                return false;
            }
            applyTheme(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim()), "缓存");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void applyTheme(int music, int image, int other, String via) {
        setKindPalette(music, image, other);
        com.kx.voicehook.LogX.i("主题色读取(" + via + ")：" + music + "/" + image + "/" + other
                + " -> " + sMusicIdx + "/" + sImageIdx + "/" + sOtherIdx);
    }

    public static boolean isDark(Context ctx) {
        if (sForcedDark) {
            return true;
        }
        int mask = ctx.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return mask == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    // 语义取值（供需要显式指定深浅色的新代码）
    public static int primary(Context c) { return isDark(c) ? PRIMARY_DARK : PRIMARY_LIGHT; }
    public static int surface(Context c) { return isDark(c) ? SURFACE_DARK : SURFACE_LIGHT; }
    public static int container(Context c) { return isDark(c) ? CONTAINER_DARK : CONTAINER_LIGHT; }
    public static int containerHigh(Context c) { return isDark(c) ? CONTAINER_HIGH_DARK : CONTAINER_HIGH_LIGHT; }
    public static int containerHighest(Context c) { return isDark(c) ? CONTAINER_HIGHEST_DARK : CONTAINER_HIGHEST_LIGHT; }
    public static int tertiaryContainer(Context c) { return isDark(c) ? TERTIARY_CONTAINER_DARK : TERTIARY_CONTAINER_LIGHT; }
    public static int onTertiary(Context c) { return isDark(c) ? ON_TERTIARY_DARK : ON_TERTIARY_LIGHT; }
    public static int textPrimary(Context c) { return isDark(c) ? ON_BACKGROUND_DARK : ON_BACKGROUND_LIGHT; }
    public static int textSecondary(Context c) { return isDark(c) ? ON_BG_VARIANT_DARK : ON_BG_VARIANT_LIGHT; }
    public static int outline(Context c) { return isDark(c) ? OUTLINE_DARK : OUTLINE_LIGHT; }
    public static int divider(Context c) { return isDark(c) ? 0xFF393939 : 0xFFE0E0E0; }
    public static int scrim(Context c) { return isDark(c) ? DIM_DARK : DIM_LIGHT; }

    public static int dp(Context ctx, float value) {
        return (int) (ctx.getResources().getDisplayMetrics().density * value + 0.5f);
    }

    // ---------- squircle 圆角 drawable ----------

    /** 平滑圆角背景。HyperOS 的 squircle 观感：中 large 圆角 + 连续曲率，这里用圆角近似。 */
    public static GradientDrawable squircle(Context ctx, int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    /** 顶部两角圆角、底部直角（底部弹窗） */
    public static GradientDrawable squircleTop(Context ctx, int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        float r = dp(ctx, radiusDp);
        d.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
        return d;
    }

    public static GradientDrawable round(Context ctx, int color, float radiusDp) {
        return squircle(ctx, color, radiusDp);
    }

    public static GradientDrawable roundStroke(Context ctx, int color, float radiusDp,
                                               float strokeDp, int strokeColor) {
        GradientDrawable d = round(ctx, color, radiusDp);
        d.setStroke(dp(ctx, strokeDp), strokeColor);
        return d;
    }

    /**
     * 面板底色：顶部是「类型色」淡染、往下过渡到面板底色。
     * 音乐页偏蓝、图片页偏青，两个页面一打开就能分清。
     */
    public static GradientDrawable kindCard(Context ctx, String kind) {
        int base = isDark(ctx) ? BACKGROUND_DARK : BACKGROUND_LIGHT;
        int accent = kindAccent(ctx, kind);
        int top = mix(base, accent, isDark(ctx) ? 0.16f : 0.09f);
        GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{top, base, base});
        d.setCornerRadius(dp(ctx, 20));
        d.setStroke(dp(ctx, 0.8f), isDark(ctx) ? 0x33FFFFFF : 0x14000000);
        return d;
    }

    /** 列表行底色：跟当前类型同色系的淡染 */
    public static GradientDrawable kindRow(Context ctx, String kind) {
        int base = isDark(ctx) ? CONTAINER_HIGH_DARK : CONTAINER_HIGH_LIGHT;
        int accent = kindAccent(ctx, kind);
        return round(ctx, mix(base, accent, isDark(ctx) ? 0.08f : 0.05f), 14f);
    }

    public static int mix(int base, int accent, float ratio) {
        float r = Math.max(0f, Math.min(1f, ratio));
        return Color.argb(255,
                (int) (Color.red(base) * (1 - r) + Color.red(accent) * r),
                (int) (Color.green(base) * (1 - r) + Color.green(accent) * r),
                (int) (Color.blue(base) * (1 - r) + Color.blue(accent) * r));
    }

    /** Markdown 文本（按当前主题配色） */
    public static CharSequence md(Context ctx, String body, float sp) {
        Md.Style style = new Md.Style(
                textPrimary(ctx),
                textSecondary(ctx),
                accentActive(ctx),
                isDark(ctx) ? 0x1FFFFFFF : 0x0D000000,
                isDark(ctx) ? 0x33FFFFFF : 0x1A000000,
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp,
                        ctx.getResources().getDisplayMetrics()));
        return Md.render(body, style);
    }

    // ---------- 按压反馈 ----------

    /** 带按压高亮的背景（miuix 的按压 indication） */
    private static Drawable pressable(Context ctx, int baseColor, float radiusDp) {
        float r = dp(ctx, radiusDp);
        int pressed = isDark(ctx) ? lighten(baseColor, 0.12f) : darken(baseColor, 0.08f);
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, solidRound(pressed, r));
        sld.addState(new int[]{android.R.attr.state_focused}, solidRound(pressed, r));
        sld.addState(new int[]{}, solidRound(baseColor, r));
        return sld;
    }

    private static GradientDrawable solidRound(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radiusPx);
        return d;
    }

    private static int darken(int color, float f) {
        return Color.argb(Color.alpha(color),
                (int) (Color.red(color) * (1 - f)),
                (int) (Color.green(color) * (1 - f)),
                (int) (Color.blue(color) * (1 - f)));
    }

    private static int lighten(int color, float f) {
        return Color.argb(Color.alpha(color),
                (int) (Color.red(color) + (255 - Color.red(color)) * f),
                (int) (Color.green(color) + (255 - Color.green(color)) * f),
                (int) (Color.blue(color) + (255 - Color.blue(color)) * f));
    }

    // ---------- 文本 ----------

    public static TextView text(Context ctx, String value, float sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        tv.setIncludeFontPadding(false);
        return tv;
    }

    // ---------- 按钮 ----------

    /** 主按钮：主色填充 + 白字，16dp 圆角，最小高度 40dp */
    public static TextView primaryButton(Context ctx, String value) {
        TextView tv = text(ctx, value, 13f, ON_PRIMARY, true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(pressable(ctx, accentActive(ctx), dp(ctx, 16)));
        int v = dp(ctx, 11);
        tv.setPadding(dp(ctx, 16), v, dp(ctx, 16), v);
        tv.setMinHeight(dp(ctx, 40));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    /**
     * 给「复用中的」主按钮重新上色。
     *
     * <p>列表行是 convertView 复用的，按钮只在第一次创建时按当时的强调色画了背景，
     * 之后主题一换背景色不会自己变 —— 每次 bind 都得重新刷一遍。
     */
    public static void tintPrimaryButton(Context ctx, TextView tv) {
        if (tv == null) {
            return;
        }
        tv.setTextColor(ON_PRIMARY);
        tv.setBackground(pressable(ctx, accentActive(ctx), dp(ctx, 16)));
    }

    /** 次按钮：容器色填充 + 主色字 */    public static TextView secondaryButton(Context ctx, String value) {
        TextView tv = text(ctx, value, 13f, accentActive(ctx), true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(pressable(ctx, containerHigh(ctx), dp(ctx, 16)));
        int v = dp(ctx, 11);
        tv.setPadding(dp(ctx, 16), v, dp(ctx, 16), v);
        tv.setMinHeight(dp(ctx, 40));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    /** 兼容旧调用（按传入色） */
    public static TextView button(Context ctx, String value, int bgColor, int textColor) {
        TextView tv = text(ctx, value, 12.5f, textColor, true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(pressable(ctx, bgColor, dp(ctx, 12)));
        tv.setPadding(dp(ctx, 12), dp(ctx, 9), dp(ctx, 12), dp(ctx, 9));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    // ---------- 输入框 ----------

    public static EditText editText(Context ctx, String hint) {
        EditText et = new EditText(ctx);
        et.setSingleLine(true);
        et.setHint(hint);
        et.setHintTextColor(textSecondary(ctx));
        et.setTextColor(textPrimary(ctx));
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        et.setBackground(round(ctx, containerHigh(ctx), 12f));
        et.setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10));
        et.setMinHeight(dp(ctx, 44));
        return et;
    }

    // ---------- 分段控件 TabRow ----------

    public static TextView segmentTab(Context ctx, String label, boolean selected) {
        TextView tv = text(ctx, label, 12.5f,
                selected ? ON_PRIMARY : textSecondary(ctx), selected);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(pressable(ctx, selected ? accentActive(ctx) : container(ctx), dp(ctx, 12)));
        tv.setPadding(dp(ctx, 4), dp(ctx, 9), dp(ctx, 4), dp(ctx, 9));
        tv.setClickable(true);
        return tv;
    }

    // ---------- 线性进度条 ----------

    public static ProgressBar progressBar(Context ctx) {
        ProgressBar pb = new ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        pb.setProgress(0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            pb.setProgressTintList(ColorStateList.valueOf(accentActive(ctx)));
            pb.setProgressBackgroundTintList(ColorStateList.valueOf(
                    isDark(ctx) ? 0x26FFFFFF : 0x0F000000));
        }
        return pb;
    }

    // ---------- 列表设置项行（Preference）----------

    public static ViewGroup preferenceRow(Context ctx, String title, String summary, View endWidget) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(ctx, 16);
        row.setPadding(pad, dp(ctx, 12), pad, dp(ctx, 12));
        row.setBackground(pressable(ctx, container(ctx), dp(ctx, 12)));

        android.widget.LinearLayout texts = new android.widget.LinearLayout(ctx);
        texts.setOrientation(android.widget.LinearLayout.VERTICAL);
        texts.addView(text(ctx, title, 14f, textPrimary(ctx), false));
        if (summary != null && !summary.isEmpty()) {
            TextView s = text(ctx, summary, 11f, textSecondary(ctx), false);
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(ctx, 3);
            texts.addView(s, lp);
        }
        row.addView(texts, new android.widget.LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (endWidget != null) {
            row.addView(endWidget);
        }
        return row;
    }

    public static void pad(View view, Context ctx, float l, float t, float r, float b) {
        view.setPadding(dp(ctx, l), dp(ctx, t), dp(ctx, r), dp(ctx, b));
    }

    /**
     * 可点行的按压反馈：平时全透明、按下时一层淡淡的提亮。
     *
     * <p>分组卡片里的设置行不能像按钮那样有独立底色（会把卡片切成一截一截的），
     * 只能靠这层透明态高亮告诉用户「这一行能点」。
     */
    public static Drawable selectable(Context ctx, float radiusDp) {
        int pressed = isDark(ctx) ? 0x1FFFFFFF : 0x12000000;
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_pressed}, solidRound(pressed, dp(ctx, radiusDp)));
        sld.addState(new int[]{android.R.attr.state_focused}, solidRound(pressed, dp(ctx, radiusDp)));
        sld.addState(new int[]{}, new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        return sld;
    }

    public static void toast(Context ctx, String message) {
        try {
            Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }
}
