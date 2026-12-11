package com.kx.voicehook.core;

import android.app.Application;

import java.io.File;

/**
 * 宿主进程环境（微信 / QQ）。
 */
public final class HostEnv {

    private static Application sApp;
    private static ClassLoader sClassLoader;
    private static String sPkg;
    private static String sProcess;
    private static String sModulePath;

    private HostEnv() {
    }

    public static void setModulePath(String path) {
        if (path != null && !path.isEmpty()) {
            sModulePath = path;
        }
    }

    public static void init(Application app, ClassLoader cl, String pkg, String process) {
        sApp = app;
        sClassLoader = cl != null ? cl : app.getClassLoader();
        sPkg = pkg;
        sProcess = process;
    }

    public static Application app() {
        return sApp;
    }

    public static ClassLoader cl() {
        return sClassLoader != null ? sClassLoader : (sApp != null ? sApp.getClassLoader() : HostEnv.class.getClassLoader());
    }

    public static String pkg() {
        return sPkg;
    }

    public static String process() {
        return sProcess;
    }

    public static boolean ready() {
        return sApp != null && sPkg != null;
    }

    /**
     * 模块 APK 路径：优先 initZygote 传入的 modulePath，
     * 否则从 Xposed 的 module classloader 描述里解析（module=/data/app/.../base.apk）。
     */
    public static String modulePath() {
        if (sModulePath != null && new File(sModulePath).isFile()) {
            return sModulePath;
        }
        try {
            String desc = HostEnv.class.getClassLoader() == null ? "" : HostEnv.class.getClassLoader().toString();
            int idx = desc.indexOf("module=");
            if (idx >= 0) {
                int start = idx + "module=".length();
                int end = desc.length();
                int comma = desc.indexOf(',', start);
                int bracket = desc.indexOf(']', start);
                if (comma > start && comma < end) {
                    end = comma;
                }
                if (bracket > start && bracket < end) {
                    end = bracket;
                }
                String path = desc.substring(start, end).trim();
                if (new File(path).isFile()) {
                    sModulePath = path;
                    return path;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
