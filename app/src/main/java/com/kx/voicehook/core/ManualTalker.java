package com.kx.voicehook.core;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 手动绑定的会话 id（按页面类名记忆）。
 *
 * 自动解析靠反射猜微信的内部字段，换版本就可能失手。这里给一条确定性通道：
 * 用户在悬浮面板里填一次，之后自动解析失败时直接用它，不再“未识别”。
 *
 * 存在宿主私有目录（{@code /data/data/<宿主>/shared_prefs/voicehook_manual.xml}），
 * 与模块 App 无关，宿主重启后仍在。
 */
public final class ManualTalker {

    private static final String PREFS = "voicehook_manual";
    private static final String KEY_PREFIX = "talker:";

    private ManualTalker() {
    }

    private static SharedPreferences prefs() {
        Context ctx = HostEnv.app();
        if (ctx == null) {
            return null;
        }
        try {
            return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 读该页面记住的会话 id；没有则返回空串 */
    public static String get(String pageClass) {
        SharedPreferences p = prefs();
        if (p == null || pageClass == null || pageClass.isEmpty()) {
            return "";
        }
        try {
            return p.getString(KEY_PREFIX + pageClass, "");
        } catch (Throwable t) {
            return "";
        }
    }

    public static void put(String pageClass, String talker) {
        SharedPreferences p = prefs();
        if (p == null || pageClass == null || pageClass.isEmpty()) {
            return;
        }
        try {
            String value = talker == null ? "" : talker.trim();
            if (value.isEmpty()) {
                p.edit().remove(KEY_PREFIX + pageClass).apply();
            } else {
                p.edit().putString(KEY_PREFIX + pageClass, value).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    public static void clear(String pageClass) {
        put(pageClass, "");
    }
}
