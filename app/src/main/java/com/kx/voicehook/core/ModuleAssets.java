package com.kx.voicehook.core;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.LruCache;

import com.kx.voicehook.LogX;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 读模块 APK 自带的资源（assets/ 下的图片之类）。
 *
 * <p>为什么不能用 {@code ctx.getAssets()} 了事：这段代码同时跑在两个完全不同的进程里 ——
 * 模块 App 自己（这时候 ctx 是模块的 Context，getAssets 直读没问题），
 * 以及被注入的宿主（微信/QQ，这时候 ctx 是宿主的 Context，它读到的 assets 是宿主的，
 * 里面根本没有我们的文件；R.drawable 同理，资源 id 在宿主里是无效的）。
 *
 * <p>所以宿主侧走 {@link HostEnv#modulePath()} 拿到模块 APK 路径，直接当 zip 解一个 entry 出来。
 * 这条路径本来就有（配置兜底用），这里复用同一套思路。
 */
public final class ModuleAssets {

    /** 解码出来的图都不大，缓存住免得每次开面板都重新解一遍 */
    private static final LruCache<String, Bitmap> CACHE = new LruCache<>(8);

    private ModuleAssets() {
    }

    /**
     * 读一个 assets 文件。
     *
     * @param name assets 内的相对路径，如 {@code "bubble_avatar.jpg"}（不要写 assets/ 前缀）
     * @return 文件内容；读不到返回 null
     */
    public static byte[] read(Context ctx, String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        // ① 模块 App 进程：自己的 assets
        if (ctx != null) {
            InputStream in = null;
            try {
                in = ctx.getAssets().open(name);
                return readAll(in);
            } catch (Throwable ignored) {
                // 宿主进程必然走这里，正常
            } finally {
                closeQuietly(in);
            }
        }
        // ② 宿主进程：从模块 APK 里解
        String apk = HostEnv.modulePath();
        if (apk == null || !new File(apk).isFile()) {
            return null;
        }
        ZipFile zip = null;
        InputStream in = null;
        try {
            zip = new ZipFile(apk);
            ZipEntry entry = zip.getEntry("assets/" + name);
            if (entry == null) {
                entry = zip.getEntry(name);
            }
            if (entry == null) {
                return null;
            }
            in = zip.getInputStream(entry);
            return readAll(in);
        } catch (Throwable t) {
            LogX.w("读内置资源失败 " + name + ": " + t);
            return null;
        } finally {
            closeQuietly(in);
            closeQuietly(zip);
        }
    }

    /**
     * 读一张内置图并解码。
     *
     * @param maxPx 长边上限（超过就采样，避免 640×640 的图占 1.6MB）
     */
    public static Bitmap bitmap(Context ctx, String name, int maxPx) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        String key = name + "@" + maxPx;
        Bitmap cached = CACHE.get(key);
        if (cached != null && !cached.isRecycled()) {
            return cached;
        }
        byte[] data = read(ctx, name);
        if (data == null || data.length == 0) {
            return null;
        }
        Bitmap bitmap = decode(data, maxPx);
        if (bitmap != null) {
            CACHE.put(key, bitmap);
        }
        return bitmap;
    }

    private static Bitmap decode(byte[] data, int maxPx) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        int sample = 1;
        int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
        while (maxPx > 0 && maxSide / sample > maxPx * 2) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        try {
            return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        if (in == null) {
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() > 4 * 1024 * 1024) {
                break;
            }
        }
        return bos.toByteArray();
    }

    private static void closeQuietly(Object io) {
        if (io == null) {
            return;
        }
        try {
            if (io instanceof InputStream) {
                ((InputStream) io).close();
            } else if (io instanceof ZipFile) {
                ((ZipFile) io).close();
            } else if (io instanceof FileInputStream) {
                ((FileInputStream) io).close();
            }
        } catch (Throwable ignored) {
        }
    }
}
