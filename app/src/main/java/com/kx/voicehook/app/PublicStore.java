package com.kx.voicehook.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 脚本的「公共副本」：放在 {@code /sdcard/Download/VoiceHook}。
 *
 * <p>为什么不用 {@code Android/data/com.kx.voicehook/files/scripts}：那是应用专属目录，
 * Android 11 起第三方 App（包括系统文件管理器）根本进不去 —— 用户点「用文件管理器打开」
 * 只会得到一句「系统不允许」。而 {@code Download} 是公共媒体目录，文件管理器、电脑 MTP、
 * 手机上任何一个文本编辑器都能直接读写。
 *
 * <p>所以形成了这条闭环：
 * <pre>
 * 模块内部副本  --导出-->  Download/VoiceHook（用电脑/编辑器随便改）
 *       ^                        |
 *       +------- 同步回来 -------+
 * </pre>
 *
 * <p>Android 10+ 一律走 MediaStore（分区存储下用 File API 写 Download 会被拦），
 * 更老的系统直接文件拷贝。
 */
public final class PublicStore {

    /** 下载目录下的子文件夹名 */
    public static final String SUB = "VoiceHook";
    /**
     * 必须用一个「后缀正好是 .js」的 MIME。
     *
     * <p>踩过的坑：早先用 {@code text/plain}，部分 ROM（OPPO/一加这套 MediaProvider）
     * 会按 MIME 推出来的后缀给 DISPLAY_NAME 再补一层，落盘变成
     * {@code QQ音乐.js.txt} —— 用户在文件管理器里改完，同步回来时就认不出是脚本了。
     */
    private static final String MIME = "application/javascript";

    private PublicStore() {
    }

    /** /sdcard/Download/VoiceHook（只用于展示路径，Android 10+ 实际写入走 MediaStore） */
    public static File dir() {
        File downloads;
        try {
            downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        } catch (Throwable t) {
            downloads = new File("/sdcard/Download");
        }
        return new File(downloads, SUB);
    }

    public static String path() {
        return dir().getAbsolutePath();
    }

    /** MediaStore 里的相对路径，必须以 / 结尾 */
    private static String relativePath() {
        return Environment.DIRECTORY_DOWNLOADS + "/" + SUB + "/";
    }

    public static boolean needsLegacyPermission(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return false;
        }
        return ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED;
    }

    /** 把模块里的脚本全部导出到下载目录，返回成功条数 */
    public static int exportAll(Context ctx) {
        List<File> files = ScriptFiles.list(ctx);
        int ok = 0;
        for (File f : files) {
            String text = ScriptFiles.read(f);
            if (text == null || text.isEmpty()) {
                continue;
            }
            if (write(ctx, f.getName(), text)) {
                ok++;
            }
        }
        return ok;
    }

    /** 导出单个文件（返回是否成功） */
    public static boolean exportOne(Context ctx, String name, String body) {
        return write(ctx, name, body, MIME);
    }

    /** 导出单个文件，指定 MIME（.json 这类不能用 .js 的 MIME，否则会被补后缀） */
    public static boolean exportOne(Context ctx, String name, String body, String mime) {
        return write(ctx, name, body, mime);
    }

    private static boolean write(Context ctx, String name, String body) {
        return write(ctx, name, body, MIME);
    }

    private static boolean write(Context ctx, String name, String body, String mime) {
        if (name == null || name.trim().isEmpty() || body == null) {
            return false;
        }
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return writeMediaStore(ctx, name, data, mime);
        }
        return writeLegacy(name, data);
    }

    private static boolean writeMediaStore(Context ctx, String name, byte[] data, String mime) {
        Uri existing = find(ctx, name);
        try {
            if (existing != null) {
                // 老版本留下的 xxx.js.txt：名字不对就直接删了重建，避免一直沿用错名
                String shown = displayNameOf(ctx, existing);
                if (shown != null && !shown.equals(name)) {
                    try {
                        ctx.getContentResolver().delete(existing, null, null);
                    } catch (Throwable ignored) {
                    }
                    existing = null;
                }
            }
            if (existing != null) {
                OutputStream out = ctx.getContentResolver().openOutputStream(existing, "wt");
                if (out == null) {
                    return false;
                }
                try {
                    out.write(data);
                    out.flush();
                } finally {
                    out.close();
                }
                return true;
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, mime == null ? MIME : mime);
            values.put(MediaStore.Downloads.RELATIVE_PATH, relativePath());
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                return false;
            }
            OutputStream out = ctx.getContentResolver().openOutputStream(uri);
            if (out == null) {
                return false;
            }
            try {
                out.write(data);
                out.flush();
            } finally {
                out.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Downloads.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, done, null, null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean writeLegacy(String name, byte[] data) {
        FileOutputStream fos = null;
        try {
            File d = dir();
            if (!d.exists() && !d.mkdirs()) {
                return false;
            }
            fos = new FileOutputStream(new File(d, name));
            fos.write(data);
            fos.flush();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 去掉 ROM 补出来的多余后缀：xxx.js.txt → xxx.js */
    private static String jsName(String raw) {
        if (raw == null) {
            return null;
        }
        String n = raw.trim();
        while (n.toLowerCase(java.util.Locale.ROOT).endsWith(".txt")) {
            n = n.substring(0, n.length() - 4);
        }
        return n;
    }

    private static boolean isScriptName(String raw) {
        if (raw == null) {
            return false;
        }
        String n = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return n.endsWith(".js") || n.endsWith(".js.txt");
    }

    private static String displayNameOf(Context ctx, Uri uri) {
        Cursor c = null;
        try {
            c = ctx.getContentResolver().query(uri,
                    new String[]{MediaStore.Downloads.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static Uri find(Context ctx, String name) {
        Cursor c = null;
        try {
            // 有的 ROM 会把 xxx.js 存成 xxx.js.txt，两种名字都要能命中
            c = ctx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Downloads._ID},
                    MediaStore.Downloads.DISPLAY_NAME + " IN (?,?) AND "
                            + MediaStore.Downloads.RELATIVE_PATH + "=?",
                    new String[]{name, name + ".txt", relativePath()}, null);
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                return android.content.ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, id);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                try {
                    c.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** 下载目录里的脚本文件名（.js） */
    public static List<String> list(Context ctx) {
        List<String> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Cursor c = null;
            try {
                c = ctx.getContentResolver().query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.Downloads.DISPLAY_NAME},
                        MediaStore.Downloads.RELATIVE_PATH + "=?",
                        new String[]{relativePath()}, null);
                while (c != null && c.moveToNext()) {
                    String n = c.getString(0);
                    if (isScriptName(n)) {
                        out.add(jsName(n));
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) {
                    try {
                        c.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            return out;
        }
        File[] files = dir().listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && f.getName().toLowerCase().endsWith(".js")) {
                    out.add(f.getName());
                }
            }
        }
        return out;
    }

    /** 读下载目录里的一个脚本内容 */
    public static String read(Context ctx, String name) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Uri uri = find(ctx, name);
            if (uri == null) {
                return "";
            }
            InputStream in = null;
            try {
                in = ctx.getContentResolver().openInputStream(uri);
                return readAll(in);
            } catch (Throwable t) {
                return "";
            } finally {
                close(in);
            }
        }
        return ScriptFiles.read(new File(dir(), name));
    }

    /**
     * 把下载目录里改过的脚本同步回模块内部副本。
     *
     * @return 实际更新的文件名列表（内容一致的不重复写）
     */
    public static List<String> syncBack(Context ctx) {
        List<String> updated = new ArrayList<>();
        for (String name : list(ctx)) {
            String remote = read(ctx, name);
            if (remote == null || remote.trim().isEmpty()) {
                continue;
            }
            File local = new File(ScriptFiles.dir(ctx), name);
            String old = local.isFile() ? ScriptFiles.read(local) : "";
            if (remote.equals(old)) {
                continue;
            }
            ScriptFiles.write(ctx, name, remote);
            updated.add(name);
        }
        return updated;
    }

    /**
     * 用系统文件管理器打开「下载/VoiceHook」。
     *
     * <p>Android 11 起 {@code Android/data} 被封锁，但 {@code Download} 是允许的，
     * 所以这里把目录换到 Download 之后，系统文件管理器就能正常进去了。
     *
     * @return 是否成功拉起
     */
    public static boolean openFolder(Context ctx) {
        // 先确保目录里有东西，否则部分文件管理器会直接跳到「最近」
        try {
            if (list(ctx).isEmpty()) {
                exportAll(ctx);
            }
        } catch (Throwable ignored) {
        }
        String folder = "content://com.android.externalstorage.documents/document/primary:"
                + Uri.encode("Download/" + SUB);
        if (startFolder(ctx, folder)) {
            return true;
        }
        if (startFolder(ctx, "content://com.android.externalstorage.documents/document/primary:Download")) {
            return true;
        }
        return startFolder(ctx, "content://com.android.externalstorage.documents/root/primary");
    }

    /**
     * 优先拉起哪一个文件管理器。
     *
     * <p>踩过的坑：直接 {@code startActivity(ACTION_VIEW)} 会弹「打开方式」选择器，
     * 里头混着 UC 网盘、网易云、笔记类 App 十来个 —— 用户根本不知道该点哪个。
     * 这里按包名从候选里挑一个正经文件管理器，指定组件直接拉起。
     */
    private static final String[][] FILE_MANAGERS = {
            {"com.android.documentsui", "com.android.documentsui.files.FilesActivity"},
            {"com.google.android.documentsui", "com.android.documentsui.files.FilesActivity"},
            {"com.android.fileexplorer", null},
            {"com.mi.android.globalFileexplorer", null},
            {"com.coloros.filemanager", null},
            {"com.oplus.filemanager", null},
            {"com.huawei.hidisk", null},
            {"com.sec.android.app.myfiles", null},
            {"com.oneplus.filemanager", null},
    };

    private static boolean startFolder(Context ctx, String raw) {
        Intent base = new Intent(Intent.ACTION_VIEW);
        base.setDataAndType(Uri.parse(raw), DocumentsContract.Document.MIME_TYPE_DIR);
        base.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        List<android.content.pm.ResolveInfo> all;
        try {
            all = ctx.getPackageManager().queryIntentActivities(
                    base, PackageManager.MATCH_DEFAULT_ONLY);
        } catch (Throwable t) {
            return false;
        }
        if (all == null || all.isEmpty()) {
            return false;
        }
        for (String[] want : FILE_MANAGERS) {
            for (android.content.pm.ResolveInfo ri : all) {
                if (ri.activityInfo == null
                        || !want[0].equals(ri.activityInfo.packageName)) {
                    continue;
                }
                if (want[1] != null && !want[1].equals(ri.activityInfo.name)) {
                    continue;
                }
                if (fire(ctx, base, ri.activityInfo.packageName, ri.activityInfo.name)) {
                    return true;
                }
            }
        }
        // 首选都没装：候选里挑包名像文件管理器的（file / document / explor）
        for (android.content.pm.ResolveInfo ri : all) {
            if (ri.activityInfo == null) {
                continue;
            }
            String pkg = ri.activityInfo.packageName.toLowerCase(java.util.Locale.ROOT);
            if ((pkg.contains("file") || pkg.contains("document") || pkg.contains("explor"))
                    && fire(ctx, base, ri.activityInfo.packageName, ri.activityInfo.name)) {
                return true;
            }
        }
        // 实在挑不出来才交给系统选择器
        try {
            ctx.startActivity(base);
            return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static boolean fire(Context ctx, Intent base, String pkg, String cls) {
        try {
            Intent intent = new Intent(base);
            intent.setClassName(pkg, cls);
            ctx.startActivity(intent);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ---------------- io ----------------

    private static String readAll(InputStream in) throws Exception {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() > 2 * 1024 * 1024) {
                break;
            }
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void close(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 从任意 content:// 读取文本（SAF 导入用） */
    public static String readUri(Context ctx, Uri uri) {
        InputStream in = null;
        try {
            in = ctx.getContentResolver().openInputStream(uri);
            return readAll(in);
        } catch (Throwable t) {
            return "";
        } finally {
            close(in);
        }
    }

    static String readFileText(File f) {
        InputStream in = null;
        try {
            in = new FileInputStream(f);
            return readAll(in);
        } catch (Throwable t) {
            return "";
        } finally {
            close(in);
        }
    }
}
