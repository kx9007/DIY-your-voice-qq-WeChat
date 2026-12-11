package com.kx.voicehook;

import android.util.Log;

import java.lang.reflect.Method;

/**
 * 统一日志：宿主进程里同时写 XposedBridge（LSPosed 日志页可见）和 logcat；
 * 模块自身 App 进程里没有 XposedBridge，自动只写 logcat。
 */
public final class LogX {

    private static Method sXposedLog;
    private static boolean sInit;

    private LogX() {
    }

    private static synchronized void init() {
        if (sInit) {
            return;
        }
        sInit = true;
        try {
            Class<?> clz = Class.forName("de.robv.android.xposed.XposedBridge");
            sXposedLog = clz.getMethod("log", String.class);
        } catch (Throwable ignored) {
            sXposedLog = null;
        }
    }

    public static void d(String msg) {
        write(Log.DEBUG, msg, null);
    }

    public static void i(String msg) {
        write(Log.INFO, msg, null);
    }

    public static void w(String msg) {
        write(Log.WARN, msg, null);
    }

    public static void w(String msg, Throwable t) {
        write(Log.WARN, msg, t);
    }

    public static void e(String msg, Throwable t) {
        write(Log.ERROR, msg, t);
    }

    private static void write(int level, String msg, Throwable t) {
        init();
        String line = msg;
        if (t != null) {
            line = msg + " | " + Log.getStackTraceString(t);
        }
        try {
            Log.println(level, Constants.TAG, line);
        } catch (Throwable ignored) {
        }
        if (sXposedLog != null) {
            try {
                sXposedLog.invoke(null, "[VoiceHook] " + line);
            } catch (Throwable ignored) {
            }
        }
    }
}
