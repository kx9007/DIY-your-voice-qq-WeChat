package com.kx.voicehook.app;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 脚本文件夹：把导入的脚本在手机上留一份「看得见、摸得着」的副本。
 *
 * <p>宿主（微信/QQ）进程里的脚本是它自己私有目录里的，用户根本进不去；
 * 这里再存一份到模块自己的外部目录
 * {@code /sdcard/Android/data/com.kx.voicehook/files/scripts}，
 * 用户在「查看脚本列表」里能翻、能看源码、能删、能再导入，也能用电脑 adb 拉下来改。
 */
public final class ScriptFiles {

    private static final String DIR_NAME = "scripts";
    private static final int MAX_BYTES = 1024 * 1024;

    private ScriptFiles() {
    }

    public static File dir(Context ctx) {
        File d = null;
        try {
            d = ctx.getExternalFilesDir(DIR_NAME);
        } catch (Throwable ignored) {
        }
        if (d == null) {
            d = new File(ctx.getFilesDir(), DIR_NAME);
        }
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    /** 导入脚本时同步写一份副本；失败不影响主流程（宿主那边已经有内容了） */
    public static void write(Context ctx, String name, String body) {
        if (name == null || name.trim().isEmpty() || body == null) {
            return;
        }
        File target = new File(dir(ctx), safe(name));
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(target);
            fos.write(body.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable ignored) {
        } finally {
            close(fos);
        }
    }

    public static boolean delete(Context ctx, String name) {
        if (name == null || name.trim().isEmpty()) {
            return false;
        }
        File f = new File(dir(ctx), safe(name));
        try {
            return f.isFile() && f.delete();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 目录里的 .js（含 .vhs），按修改时间倒序 */
    public static List<File> list(Context ctx) {
        List<File> out = new ArrayList<>();
        File[] files = dir(ctx).listFiles();
        if (files == null) {
            return out;
        }
        for (File f : files) {
            if (!f.isFile()) {
                continue;
            }
            String lower = f.getName().toLowerCase();
            if (lower.endsWith(".js") || lower.endsWith(".vhs") || lower.endsWith(".txt")) {
                out.add(f);
            }
        }
        Collections.sort(out, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        return out;
    }

    public static String read(File f) {
        if (f == null || !f.isFile()) {
            return "";
        }
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_BYTES) {
                    break;
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            close(in);
        }
    }

    /** 路径里只留安全的文件名，避免 ../ 之类的意外 */
    private static String safe(String name) {
        String n = name.trim();
        int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (slash >= 0) {
            n = n.substring(slash + 1);
        }
        n = n.replace("..", "_");
        if (n.isEmpty()) {
            n = "script_" + System.currentTimeMillis() + ".js";
        }
        return n;
    }

    private static void close(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 目录相对 /sdcard 的路径，给「用系统文件管理器打开」拼 uri 用 */
    public static String relativePath(Context ctx) {
        String abs = dir(ctx).getAbsolutePath();
        int idx = abs.indexOf("/Android/");
        if (idx > 0) {
            return abs.substring(idx + 1);
        }
        return abs;
    }

    public static List<String> names(Context ctx) {
        List<String> out = new ArrayList<>();
        for (File f : list(ctx)) {
            out.add(f.getName());
        }
        return out;
    }

    /**
     * 把任意来源的名字（链接末段、脚本头部 name、用户输入）整理成一个安全的 {@code .js} 文件名。
     *
     * <p>和 {@link #saveName(Uri)} 的区别是这个不依赖 SAF，网络导入要用。
     */
    public static String jsName(String raw, String fallback) {
        String n = raw == null ? "" : raw.trim();
        if (n.isEmpty() && fallback != null) {
            n = fallback.trim();
        }
        if (n.isEmpty()) {
            n = "script_" + System.currentTimeMillis();
        }
        n = safe(n);
        if (n.length() > 60) {
            n = n.substring(0, 60);
        }
        if (!n.toLowerCase().endsWith(".js")) {
            int dot = n.lastIndexOf('.');
            // "abc.txt" → "abc.js"；"abc" → "abc.js"
            n = (dot > 0 ? n.substring(0, dot) : n) + ".js";
        }
        return n;
    }

    /** 从 SAF 的 Uri 里抠一个安全的文件名（保持 .js 后缀） */
    public static String saveName(Uri uri) {        String name = "";
        try {
            name = uri == null ? "" : uri.getLastPathSegment();
        } catch (Throwable ignored) {
        }
        if (name == null || name.trim().isEmpty()) {
            name = "script_" + System.currentTimeMillis() + ".js";
        }
        name = safe(name);
        String lower = name.toLowerCase();
        if (!lower.endsWith(".js")) {
            int dot = name.lastIndexOf('.');
            name = (dot > 0 ? name.substring(0, dot) : name) + ".js";
        }
        return name;
    }

    public static List<String> allExtensions() {
        return Arrays.asList("js", "vhs", "txt");
    }
}
