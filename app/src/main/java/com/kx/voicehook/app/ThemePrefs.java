package com.kx.voicehook.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.kx.voicehook.Constants;
import com.kx.voicehook.ui.Ui;

/**
 * 主题色偏好设置（音乐 / 图片 / 其他 三套）。
 *
 * <p>存的是色板下标，不是颜色值 —— 色板将来加颜色，旧设置也不会串色。
 * 模块 App 写自己进程的 SharedPreferences，宿主进程通过 {@code ConfigProvider}
 * 的 query 读到同样三个值（见 {@link Ui#loadKindPalette(Context)}）。
 */
public final class ThemePrefs {

    public static final String KEY_MUSIC = "theme_music";
    public static final String KEY_IMAGE = "theme_image";
    public static final String KEY_OTHER = "theme_other";

    private ThemePrefs() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static int music(Context ctx) {
        return prefs(ctx).getInt(KEY_MUSIC, Ui.DEFAULT_MUSIC);
    }

    public static int image(Context ctx) {
        return prefs(ctx).getInt(KEY_IMAGE, Ui.DEFAULT_IMAGE);
    }

    public static int other(Context ctx) {
        return prefs(ctx).getInt(KEY_OTHER, Ui.DEFAULT_OTHER);
    }

    public static void set(Context ctx, String key, int idx) {
        prefs(ctx).edit().putInt(key, idx).apply();
    }

    /** 把三条设置灌进 Ui 的静态色（模块 App 自己预览 / 弹窗也跟着变） */
    public static void apply(Context ctx) {
        Ui.setKindPalette(music(ctx), image(ctx), other(ctx));
    }
}
