package com.kx.voicehook.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

import com.kx.voicehook.Constants;

/**
 * 跨进程配置桥。
 *
 * 模块 App 把自己保存的接口文件通过 ContentProvider 暴露给宿主进程（微信/QQ），
 * 这是 Android 11+ 分区存储下唯一稳定的共享方式（外部文件、私有目录都读不到对方的）。
 *
 * 只暴露当前生效的接口文件，不提供 write/delete；save 通过 call() 显式调用。
 */
public final class ConfigProvider extends ContentProvider {

    public static final String COL_JSON = "json";
    public static final String METHOD_SAVE = "save";
    public static final String METHOD_CLEAR = "clear";
    /** 宿主把「挂载状态」回写到这里，模块 App 首页直接展示 */
    public static final String METHOD_STATUS = "status";
    public static final String KEY_STATUS = "voicestatus";

    /** 主题色：音乐 / 图片 / 其他 各存一个色板下标（见 Ui.PALETTE），宿主 query 读取 */
    public static final String COL_THEME_MUSIC = "theme_music";
    public static final String COL_THEME_IMAGE = "theme_image";
    public static final String COL_THEME_OTHER = "theme_other";
    public static final String METHOD_THEME_SAVE = "theme_save";
    /** 宿主读主题色用 call（query 跨进程时 cursor 有时拿不到行，call 稳） */
    public static final String METHOD_THEME_GET = "theme_get";

    /**
     * 脚本桥：一个脚本 = 一个源（搜索 + 解析同文件）。
     * - {@link #METHOD_SOURCE_SAVE}：模块 App 导入脚本后写入（extras: name / body）
     * - {@link #METHOD_SOURCE_LIST}：宿主进程调用，取回全部脚本（names[] / bodies[]）
     * - {@link #METHOD_SOURCE_DELETE}：按 name 删除
     */
    public static final String METHOD_SOURCE_SAVE = "source_save";
    public static final String METHOD_SOURCE_LIST = "source_list";
    public static final String METHOD_SOURCE_DELETE = "source_delete";
    /** 调试用：不打开微信也能跑一次脚本搜索，验证脚本是否写得对 */
    public static final String METHOD_SOURCE_TEST = "source_test";

    private static final String PREFS_SOURCES = "voicehook_sources";
    private static final String PREFS_SOURCES_META = "voicehook_sources_meta";
    private static final String SOURCE_PREFIX = "source:";
    /** 脚本格式从 JSON 换成 .js 脚本后的一次性清理标记 */
    private static final String KEY_SOURCES_RESET = "reset_to_js_v1";

    private SharedPreferences prefs;
    private SharedPreferences sourcePrefs;

    @Override
    public boolean onCreate() {
        Context context = getContext();
        if (context != null) {
            prefs = context.getSharedPreferences(Constants.PREFS_NAME, Context.MODE_PRIVATE);
            sourcePrefs = context.getSharedPreferences(PREFS_SOURCES, Context.MODE_PRIVATE);
            resetSourcesOnce(context);
        }
        return prefs != null;
    }

    /**
     * 脚本改成 .js 脚本格式后，旧的 JSON 源（曾经随包内置的网易云/QQ 音乐）必须彻底清掉。
     * 用户要求「一个内置源都不能有」，所以在第一次启动新版时把源仓库整体清空，
     * 之后完全由用户自己导入脚本。宿主那边由 SourceStore.pruneHostDir 同步删除落盘副本。
     */
    private void resetSourcesOnce(Context context) {
        if (sourcePrefs == null) {
            return;
        }
        SharedPreferences meta = context.getSharedPreferences(PREFS_SOURCES_META, Context.MODE_PRIVATE);
        if (meta.getBoolean(KEY_SOURCES_RESET, false)) {
            return;
        }
        sourcePrefs.edit().clear().apply();
        meta.edit().putBoolean(KEY_SOURCES_RESET, true).apply();
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        // 按调用方要的列返回：以前固定三列，调用方 getString(0) 拿到的其实是 _id，
        // 于是「读状态」「读 json」两条路都一直是空的。
        String[] cols = projection != null && projection.length > 0
                ? projection
                : new String[]{"_id", COL_JSON, KEY_STATUS,
                COL_THEME_MUSIC, COL_THEME_IMAGE, COL_THEME_OTHER};
        MatrixCursor cursor = new MatrixCursor(cols);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            row[i] = valueOf(cols[i]);
        }
        cursor.addRow(row);
        return cursor;
    }

    private Object valueOf(String col) {
        if ("_id".equals(col)) {
            return 1;
        }
        if (COL_JSON.equals(col)) {
            return prefs == null ? "" : prefs.getString(Constants.PREFS_KEY_JSON, "");
        }
        if (KEY_STATUS.equals(col)) {
            return prefs == null ? "" : prefs.getString(KEY_STATUS, "");
        }
        if (COL_THEME_MUSIC.equals(col)) {
            return prefs == null ? -1 : prefs.getInt(COL_THEME_MUSIC, -1);
        }
        if (COL_THEME_IMAGE.equals(col)) {
            return prefs == null ? -1 : prefs.getInt(COL_THEME_IMAGE, -1);
        }
        if (COL_THEME_OTHER.equals(col)) {
            return prefs == null ? -1 : prefs.getInt(COL_THEME_OTHER, -1);
        }
        return null;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle result = new Bundle();
        if (METHOD_STATUS.equals(method)) {
            String text = extras == null ? null : extras.getString("text");
            if (text != null && prefs != null) {
                prefs.edit().putString(KEY_STATUS, text).apply();
                result.putBoolean("ok", true);
            } else {
                result.putBoolean("ok", false);
            }
            return result;
        }
        if (METHOD_THEME_GET.equals(method)) {
            result.putInt(COL_THEME_MUSIC, prefs == null ? -1 : prefs.getInt(COL_THEME_MUSIC, -1));
            result.putInt(COL_THEME_IMAGE, prefs == null ? -1 : prefs.getInt(COL_THEME_IMAGE, -1));
            result.putInt(COL_THEME_OTHER, prefs == null ? -1 : prefs.getInt(COL_THEME_OTHER, -1));
            result.putBoolean("ok", prefs != null);
            return result;
        }
        if (METHOD_THEME_SAVE.equals(method)) {            if (extras != null && prefs != null) {
                prefs.edit()
                        .putInt(COL_THEME_MUSIC, extras.getInt(COL_THEME_MUSIC, -1))
                        .putInt(COL_THEME_IMAGE, extras.getInt(COL_THEME_IMAGE, -1))
                        .putInt(COL_THEME_OTHER, extras.getInt(COL_THEME_OTHER, -1))
                        .apply();
                result.putBoolean("ok", true);
            } else {
                result.putBoolean("ok", false);
            }
            return result;
        }
        if (METHOD_SAVE.equals(method)) {
            String json = extras == null ? null : extras.getString(COL_JSON);
            if (json != null && !json.trim().isEmpty() && prefs != null) {
                prefs.edit().putString(Constants.PREFS_KEY_JSON, json).apply();
                result.putBoolean("ok", true);
            } else {
                result.putBoolean("ok", false);
            }
            return result;
        }
        if (METHOD_CLEAR.equals(method)) {
            if (prefs != null) {
                prefs.edit().remove(Constants.PREFS_KEY_JSON).apply();
            }
            result.putBoolean("ok", true);
            return result;
        }
        if (METHOD_SOURCE_SAVE.equals(method)) {
            String name = extras == null ? null : extras.getString("name");
            String body = extras == null ? null : extras.getString("body");
            // body_b64：单行 base64，方便 adb / 脚本等无法可靠传多行文本的调用方
            String b64 = extras == null ? null : extras.getString("body_b64");
            if (body == null || body.isEmpty()) {
                try {
                    if (b64 != null && !b64.isEmpty()) {
                        body = new String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT),
                                java.nio.charset.StandardCharsets.UTF_8);
                    }
                } catch (Throwable ignored) {
                }
            }
            if (name != null && !name.trim().isEmpty() && body != null && !body.isEmpty()
                    && body.length() < 512 * 1024 && sourcePrefs != null) {
                sourcePrefs.edit().putString(SOURCE_PREFIX + name.trim(), body).apply();
                // 同时留一份到「看得见」的文件夹（模块外部目录），用户能在 App 里翻、能改再导入
                ScriptFiles.write(getContext(), name.trim(), body);
                result.putBoolean("ok", true);
            } else {
                result.putBoolean("ok", false);
            }
            return result;
        }
        if (METHOD_SOURCE_DELETE.equals(method)) {
            String name = extras == null ? null : extras.getString("name");
            if (name != null && sourcePrefs != null) {
                sourcePrefs.edit().remove(SOURCE_PREFIX + name.trim()).apply();
                ScriptFiles.delete(getContext(), name.trim());
                result.putBoolean("ok", true);
            } else {
                result.putBoolean("ok", false);
            }
            return result;
        }
        if (METHOD_SOURCE_LIST.equals(method)) {
            java.util.Map<String, ?> all = sourcePrefs == null
                    ? java.util.Collections.<String, Object>emptyMap() : sourcePrefs.getAll();
            java.util.List<String> names = new java.util.ArrayList<>();
            java.util.List<String> bodies = new java.util.ArrayList<>();
            int total = 0;
            for (java.util.Map.Entry<String, ?> e : all.entrySet()) {
                if (!e.getKey().startsWith(SOURCE_PREFIX) || !(e.getValue() instanceof String)) {
                    continue;
                }
                String body = (String) e.getValue();
                if (total + body.length() > 300 * 1024) {
                    break;
                }
                total += body.length();
                names.add(e.getKey().substring(SOURCE_PREFIX.length()));
                bodies.add(body);
            }
            result.putStringArray("names", names.toArray(new String[0]));
            result.putStringArray("bodies", bodies.toArray(new String[0]));
            result.putBoolean("ok", true);
            return result;
        }
        if (METHOD_SOURCE_TEST.equals(method)) {
            return testSource(extras, result);
        }
        return super.call(method, arg, extras);
    }

    /**
     * 调试通道：拿已保存的脚本跑一次搜索，把「几条结果 / 第一条是什么 / 报什么错」直接返回。
     * 用途是不用打开微信就能确认脚本本身写对了（真机排查最爱卡在「悬浮窗没反应」）。
     */
    private Bundle testSource(Bundle extras, Bundle result) {
        String name = extras == null ? null : extras.getString("name");
        String keyword = extras == null ? null : extras.getString("keyword");
        if (keyword == null || keyword.trim().isEmpty()) {
            keyword = "周杰伦";
        }
        String body = name == null || sourcePrefs == null ? null
                : sourcePrefs.getString(SOURCE_PREFIX + name.trim(), null);
        if (body == null || body.isEmpty()) {
            result.putBoolean("ok", false);
            result.putString("msg", "脚本不存在：" + name);
            return result;
        }
        java.io.File dir = getContext() == null ? null : getContext().getCacheDir();
        if (dir == null) {
            result.putBoolean("ok", false);
            result.putString("msg", "没有缓存目录");
            return result;
        }
        java.io.File script = new java.io.File(dir, "selftest_" + System.currentTimeMillis() + ".js");
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(script);
            try {
                fos.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                fos.flush();
            } finally {
                try {
                    fos.close();
                } catch (Throwable ignored) {
                }
            }
            com.kx.voicehook.source.ScriptMeta meta =
                    com.kx.voicehook.source.ScriptMeta.parse(body);
            org.json.JSONObject provider = new org.json.JSONObject();
            provider.put("id", "selftest");
            provider.put("label", meta.name);
            provider.put("scriptPath", script.getAbsolutePath());
            java.util.List<com.kx.voicehook.net.MediaItem> items =
                    com.kx.voicehook.source.JsSource.search(provider, meta.kind, keyword, 1, 3);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < items.size() && i < 3; i++) {
                com.kx.voicehook.net.MediaItem it = items.get(i);
                sb.append(i + 1).append(". ").append(it.title);
                if (!it.subtitle.isEmpty()) {
                    sb.append(" - ").append(it.subtitle);
                }
                sb.append(it.mediaUrl.isEmpty() ? "（两步式）" : "（直链）").append('\n');
            }
            result.putBoolean("ok", true);
            result.putInt("count", items.size());
            // 两步式源顺手把第一条的播放地址也解析一遍，等于把「试听」链路走通
            if (!items.isEmpty()) {
                try {
                    String url = com.kx.voicehook.net.MediaResolver.resolve(items.get(0));
                    sb.append("\n解析播放地址 OK：").append(shortUrl(url));
                } catch (Throwable t) {
                    sb.append("\n解析播放地址失败：").append(t.getMessage());
                }
            }
            result.putString("msg", items.isEmpty() ? "搜索成功但 0 条结果" : sb.toString().trim());
        } catch (Throwable t) {
            result.putBoolean("ok", false);
            String msg = t.getMessage();
            result.putString("msg", msg == null || msg.trim().isEmpty()
                    ? t.getClass().getSimpleName() : msg);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            script.delete();
        }
        return result;
    }

    /** 只留协议+主机+前 40 个字符，避免把整条签名地址打进日志 */
    private static String shortUrl(String url) {
        if (url == null) {
            return "-";
        }
        String s = url.length() > 60 ? url.substring(0, 60) + "…" : url;
        return s;
    }

    @Override
    public String getType(Uri uri) {
        return "vnd.android.cursor.item/voicehook-config";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
