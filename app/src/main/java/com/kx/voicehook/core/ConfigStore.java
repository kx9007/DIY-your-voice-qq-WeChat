package com.kx.voicehook.core;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import com.kx.voicehook.Constants;
import com.kx.voicehook.LogX;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 接口文件的加载 / 导入 / 热重载。
 *
 * 读取优先级（从高到低）：
 * 1. 模块 App 通过 ContentProvider 提供的配置（用户导入的最新版本）
 * 2. /sdcard/VoiceHook/interfaces.json（adb push 调试用，部分机型不可读会跳过）
 * 3. 宿主私有目录缓存（上一次成功加载的副本，避免提供商不可用）
 * 4. 模块 APK 内置 assets/interfaces.default.json
 * 5. 代码内兜底配置（保证任何情况下不崩）
 */
public final class ConfigStore {

    private static final int MAX_JSON_BYTES = 2 * 1024 * 1024;

    private static volatile InterfaceConfig sConfig;
    private static volatile String sRaw;
    private static volatile String sSource = "未加载";
    private static Context sApp;

    private ConfigStore() {
    }

    public static synchronized void init(Context app) {
        sApp = app == null ? null : app.getApplicationContext();
        reload(true);
    }

    public static InterfaceConfig config() {
        InterfaceConfig c = sConfig;
        if (c != null) {
            return c;
        }
        synchronized (ConfigStore.class) {
            if (sConfig == null) {
                reload(true);
            }
            return sConfig;
        }
    }

    public static String source() {
        return sSource;
    }

    public static String rawJson() {
        return sRaw;
    }

    public static synchronized InterfaceConfig reload(boolean force) {
        if (!force && sConfig != null) {
            return sConfig;
        }

        String json = null;
        String source = null;
        final int need = Constants.CONFIG_REVISION;

        String fromProvider = readProvider();
        if (accept(fromProvider, need, "模块导入")) {
            json = fromProvider;
            source = "模块导入（ContentProvider）";
        }

        if (json == null) {
            String fromExternal = readFile(Constants.externalConfigFile());
            if (accept(fromExternal, need, "外部文件")) {
                json = fromExternal;
                source = Constants.externalConfigFile().getAbsolutePath();
            }
        }

        if (json == null) {
            String fromCache = readFile(hostCacheFile());
            if (accept(fromCache, need, "宿主缓存")) {
                json = fromCache;
                source = "宿主缓存副本";
            }
        }

        if (json == null) {
            String fromAsset = readAssetFromApk();
            if (fromAsset != null) {
                json = fromAsset;
                source = "模块内置默认";
            }
        }

        if (json == null) {
            json = FALLBACK;
            source = "代码兜底";
        }

        try {
            InterfaceConfig cfg = new InterfaceConfig(new JSONObject(json));
            // 脚本独立于接口文件：加载后把导入的源注入 search.<kind>.providers，
            // 内置 providers 已清空，这样搜索/切换/试听链路全部复用现有逻辑。
            try {
                com.kx.voicehook.source.SourceStore.inject(sApp, cfg);
            } catch (Throwable t) {
                LogX.w("注入脚本失败（不影响其它配置）: " + t);
            }
            sConfig = cfg;
            sRaw = json;
            sSource = source;
            LogX.i("接口配置已加载: " + source + " / " + cfg.name);
        } catch (Throwable t) {
            LogX.e("接口配置解析失败: " + source, t);
            if (sConfig == null) {
                try {
                    sConfig = new InterfaceConfig(new JSONObject(FALLBACK));
                    sRaw = FALLBACK;
                    sSource = "代码兜底（原配置损坏）";
                } catch (Throwable ignored) {
                    // fallback 自身不可能失败
                }
            }
        }
        return sConfig;
    }

    /**
     * 导入接口文件：先校验，再落盘到 ContentProvider，最后立即生效。
     */
    public static InterfaceConfig importJson(Context context, String json) throws Exception {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("内容为空");
        }
        JSONObject obj = new JSONObject(json);
        // 用户导入的配置若没写版本号，自动打到当前版本，避免下次启动被当成旧缓存丢掉
        if (!obj.has("_revision")) {
            obj.put("_revision", Constants.CONFIG_REVISION);
        }
        // 先记住注入前的纯净文本：落盘只存它，动态源不固化进接口文件。
        // 注意 active 值（字符串 id）保留在纯净文本里，注入时会按当前源列表校验。
        final String cleanJson = obj.toString(2);
        InterfaceConfig cfg = new InterfaceConfig(obj);
        // 注入导入的脚本（内置 providers 已清空）；作用在 obj 上即 cfg.root
        try {
            com.kx.voicehook.source.SourceStore.inject(context, cfg);
        } catch (Throwable t) {
            LogX.w("注入脚本失败: " + t);
        }
        synchronized (ConfigStore.class) {
            sConfig = cfg;
            sRaw = cleanJson;           // 保存纯净版，不含注入源
            sSource = "手动导入";
        }
        writeFile(hostCacheFile(), cleanJson);
        saveToProvider(context, cleanJson);
        LogX.i("接口文件导入成功: " + cfg.name);
        return cfg;
    }

    public static InterfaceConfig setActiveProvider(Context context, String type, String providerId) throws Exception {
        // 用纯净文本（不含注入源）做基底，避免把动态源写回接口文件
        String base = sRaw;
        if (base == null || base.trim().isEmpty()) {
            base = FALLBACK;
        }
        JSONObject copy = new JSONObject(base);
        JSONObject group = copy.optJSONObject("search") == null ? null : copy.optJSONObject("search").optJSONObject(type);
        if (group == null) {
            // 配置里没这个 search 分组，用内置默认补一个空壳
            JSONObject search = copy.optJSONObject("search");
            if (search == null) {
                search = new JSONObject();
                copy.put("search", search);
            }
            group = new JSONObject();
            search.put(type, group);
        }
        group.put("active", providerId);
        return importJson(context, copy.toString(2));
    }

    // ---------------- 内部实现 ----------------

    private static int revisionOf(String json) {
        if (json == null) {
            return -1;
        }
        try {
            return new JSONObject(json).optInt("_revision", 0);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * 版本比对：低于内置版本的旧缓存一律丢弃，避免「装了新版却还在用旧策略」。
     * JSON 本身损坏也视为不可用，自动落到下一级来源。
     */
    private static boolean accept(String json, int need, String label) {
        if (json == null) {
            return false;
        }
        int rev = revisionOf(json);
        if (rev < 0) {
            LogX.w("跳过无法解析的配置来源: " + label);
            return false;
        }
        if (rev < need) {
            LogX.i("跳过旧版本配置（" + label + " _revision=" + rev + " < " + need + "）");
            return false;
        }
        return true;
    }

    /**
     * 把宿主侧的运行状态回写到模块 App（跨进程 call），首页据此展示。
     * 这是用户「看不到悬浮窗」时唯一的自查窗口：能看到状态说明模块确实进了宿主进程。
     */
    public static void reportStatus(String text) {
        Context ctx = sApp;
        if (ctx == null || text == null) {
            return;
        }
        try {
            Bundle args = new Bundle();
            args.putString("text", text);
            ctx.getContentResolver().call(Uri.parse(Constants.PROVIDER_URI), "status", null, args);
        } catch (IllegalArgumentException denied) {
            // QQ 等非模块自身进程访问模块 ContentProvider 被拒（Unknown authority），
            // 属预期内的权限隔离，静默即可——之前在 QQ 进程里每条消息刷一行很吵
        } catch (Throwable t) {
            LogX.d("回写状态失败: " + t);
        }
    }

    private static File hostCacheFile() {
        try {
            if (HostEnv.app() != null) {
                return new File(HostEnv.app().getFilesDir(), "interfaces.cache.json");
            }
        } catch (Throwable ignored) {
        }
        return new File("/data/local/tmp/voicehook.interfaces.cache.json");
    }

    private static String readProvider() {
        Context ctx = sApp;
        if (ctx == null) {
            return null;
        }
        Cursor cursor = null;
        try {
            ContentResolver resolver = ctx.getContentResolver();
            cursor = resolver.query(Uri.parse(Constants.PROVIDER_URI), new String[]{"json"}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                String json = cursor.getString(0);
                if (json != null && json.trim().startsWith("{")) {
                    return json;
                }
            }
        } catch (Throwable t) {
            LogX.d("读取 ContentProvider 配置失败: " + t);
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

    private static void saveToProvider(Context context, String json) {
        if (context == null) {
            return;
        }
        try {
            Bundle args = new Bundle();
            args.putString("json", json);
            context.getContentResolver().call(Uri.parse(Constants.PROVIDER_URI), "save", null, args);
        } catch (Throwable t) {
            LogX.w("写入 ContentProvider 失败（模块未安装或未授权）: " + t);
        }
    }

    private static String readFile(File file) {
        if (file == null || !file.isFile() || file.length() <= 0 || file.length() > MAX_JSON_BYTES) {
            return null;
        }
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            return readAll(in);
        } catch (Throwable t) {
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private static void writeFile(File file, String content) {
        if (file == null || content == null) {
            return;
        }
        FileOutputStream out = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            out = new FileOutputStream(file);
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable t) {
            LogX.w("写配置副本失败: " + t);
        } finally {
            closeQuietly(out);
        }
    }

    private static String readAssetFromApk() {
        String apk = HostEnv.modulePath();
        if (apk == null) {
            return null;
        }
        ZipFile zip = null;
        InputStream in = null;
        try {
            zip = new ZipFile(apk);
            ZipEntry entry = zip.getEntry(Constants.DEFAULT_ASSET_ENTRY);
            if (entry == null) {
                entry = zip.getEntry("interfaces.default.json");
            }
            if (entry == null) {
                return null;
            }
            in = zip.getInputStream(entry);
            return readAll(in);
        } catch (Throwable t) {
            LogX.w("读取内置接口文件失败: " + t);
            return null;
        } finally {
            closeQuietly(in);
            closeQuietly(zip);
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) {
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > MAX_JSON_BYTES) {
                throw new IllegalStateException("配置文件过大");
            }
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final String FALLBACK = """
            {
              "_revision": 5,
              "schema": 2,
              "name": "兜底配置",
              "ui": { "bubbleText": "音", "panelWidthDp": 336, "maxResults": 20, "showPreview": true, "attachFallback": true, "onlyChatPages": true, "debugLog": true },
              "apps": {
                "wechat": {
                  "label": "微信",
                  "packages": ["com.tencent.mm"],
                  "chatActivities": ["*LauncherUI", "*ChattingUI*"],
                  "send": { "strategy": "record_replace" },
                  "voiceButton": {
                    "textHints": ["按住 说话", "按住说话", "按住 录音"],
                    "switchHints": ["切换到语音输入", "语音输入"],
                    "longStripFallback": true
                  },
                  "silk": { "provider": "local", "sampleRate": 24000, "maxDurationMs": 0 }
                },
                "qq": {
                  "label": "QQ",
                  "packages": ["com.tencent.mobileqq"],
                  "chatActivities": ["*ChatActivity*", "*AIOActivity*"],
                  "send": { "strategy": "record_replace" },
                  "voiceButton": {
                    "textHints": ["按住 说话", "按住说话", "按住 发言"],
                    "switchHints": ["切换到语音", "语音输入"],
                    "longStripFallback": true
                  },
                  "silk": { "provider": "local", "sampleRate": 24000, "maxDurationMs": 0 }
                }
              },
              "search": {
                "music": { "active": "", "providers": {} },
                "image": { "active": "", "providers": {} }
              }
            }
            """;
}
