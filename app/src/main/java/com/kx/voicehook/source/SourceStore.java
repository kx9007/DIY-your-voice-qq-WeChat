package com.kx.voicehook.source;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import com.kx.voicehook.Constants;
import com.kx.voicehook.LogX;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.InterfaceConfig;
import com.kx.voicehook.core.JsonUtil;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 脚本仓库：一个脚本 = 一个源，搜索与解析都写在同一个文件里。
 *
 * <p>没有「脚本」和「执行脚本」两套东西：脚本的 {@code search(ctx)} 负责搜，
 * {@code resolve(item, ctx)} 负责换真实播放地址，两者同文件、同一次导入。
 *
 * <p>目录与优先级（同名后者覆盖）：
 * <ol>
 *   <li>宿主私有目录 {@code files/voicehook/sources}：模块 App 导入后经 ContentProvider 推来</li>
 *   <li>/sdcard/VoiceHook/sources：adb push / 文件管理器（部分机型宿主读不到）</li>
 * </ol>
 *
 * <p>宿主私有目录是「provider 的缓存」：每次 refresh 都以 provider 的清单为准，
 * 清单里没有的旧文件会被删掉。这样用户在模块 App 里删掉（或升级后源格式变了）
 * 不会留下幽灵源 —— 内置源早就清零了，这里必须保证「没导入 = 一个源都没有」。
 *
 * <p>注入机制：{@link #inject} 把源写进 {@code config.search.<kind>.providers}，
 * provider 带 {@code _vhScript} 标记，SearchEngine 看到后交给 {@link JsSource} 执行。
 */
public final class SourceStore {

    private static final String SUB_DIR = "voicehook/sources";
    private static final int MAX_SOURCE_BYTES = 512 * 1024;

    private static final List<SourceDef> sCache = new ArrayList<>();
    private static volatile boolean sInit;
    private static volatile long sStamp = -1L;

    private SourceStore() {
    }

    // ---------------- 目录 ----------------

    public static File hostDir(Context ctx) {
        Context base = ctx;
        if (HostEnv.app() != null) {
            base = HostEnv.app();
        }
        File files = base == null ? new File("/data/local/tmp") : base.getFilesDir();
        return new File(files, SUB_DIR);
    }

    public static File externalDir() {
        File root;
        try {
            root = android.os.Environment.getExternalStorageDirectory();
        } catch (Throwable t) {
            root = new File("/sdcard");
        }
        if (root == null) {
            root = new File("/sdcard");
        }
        return new File(new File(root, "VoiceHook"), "sources");
    }

    // ---------------- 加载 ----------------

    public static List<SourceDef> all(Context ctx) {
        ensureInit(ctx);
        synchronized (SourceStore.class) {
            return Collections.unmodifiableList(new ArrayList<>(sCache));
        }
    }

    private static void ensureInit(Context ctx) {
        if (sInit) {
            return;
        }
        refresh(ctx);
    }

    /** 重新扫描（面板导入/刷新时调用） */
    public static synchronized List<SourceDef> refresh(Context ctx) {
        Map<String, SourceDef> byId = new LinkedHashMap<>();

        // ① 模块 App 推送（先拉，拿到清单才能清理旧文件）
        Set<String> pushed = pushFromProvider(ctx);
        if (pushed != null) {
            pruneHostDir(ctx, pushed);
        }

        // ② 宿主私有目录（provider 的落盘副本）
        collect(scan(hostDir(ctx)), "已导入", byId);
        // ③ 外部目录（覆盖同名，方便 adb 调试）
        collect(scan(externalDir()), "外部目录", byId);
        // ④ 旧版本留下的 JSON 步骤脚本目录：模块里已经不再有这套东西，遇到就清掉
        purgeLegacyScripts(ctx);

        List<SourceDef> out = new ArrayList<>(byId.values());
        Collections.sort(out, new Comparator<SourceDef>() {
            @Override
            public int compare(SourceDef a, SourceDef b) {
                if (a.isMusic() != b.isMusic()) {
                    return a.isMusic() ? -1 : 1;   // 音乐排在图片前
                }
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        sCache.clear();
        sCache.addAll(out);
        sStamp = System.currentTimeMillis();
        sInit = true;
        LogX.i("脚本装载完成: " + out.size() + " 个 · " + hostDir(ctx));
        return out;
    }

    public static long stamp() {
        return sStamp;
    }

    /** 让下次 all() 重新扫描（导入后调用） */
    public static void invalidate() {
        sInit = false;
    }

    private static void collect(Map<String, File> files, String origin, Map<String, SourceDef> byId) {
        for (Map.Entry<String, File> e : files.entrySet()) {
            File f = e.getValue();
            try {
                SourceDef def = SourceDef.fromScript(f, readText(f), origin);
                byId.put(def.id + "|" + def.kind, def);
            } catch (Throwable t) {
                LogX.w("跳过脚本 " + f.getName() + ": " + t.getMessage());
            }
        }
    }

    /** 只认 .js：旧的 JSON 源格式已经废弃，不该再出现在切换列表里 */
    private static Map<String, File> scan(File dir) {
        Map<String, File> out = new LinkedHashMap<>();
        if (dir == null || !dir.isDirectory()) {
            return out;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return out;
        }
        for (File f : files) {
            if (f == null || !f.isFile() || f.length() <= 0 || f.length() > MAX_SOURCE_BYTES) {
                continue;
            }
            if (f.getName().toLowerCase(Locale.ROOT).endsWith(".js")) {
                out.put(f.getName(), f);
            }
        }
        return out;
    }

    /**
     * 清掉宿主目录里「不在 provider 清单里」的文件。
     * {@code pushed} 为 null 表示 provider 不可用（宿主刚起来、模块没装），此时不能动文件。
     */
    private static void pruneHostDir(Context ctx, Set<String> pushed) {
        File dir = hostDir(ctx);
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f == null || !f.isFile()) {
                continue;
            }
            String name = f.getName();
            if (pushed.contains(name)) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            // 只清理脚本目录里我们自己放过的类型，别的文件不动
            if (!(lower.endsWith(".js") || lower.endsWith(".json") || lower.endsWith(".src")
                    || lower.endsWith(".vhs"))) {
                continue;
            }
            if (f.delete()) {
                LogX.i("清理旧脚本: " + name);
            }
        }
    }

    // ---------------- 删除 / 清理 ----------------

    /**
     * 删除一个脚本（模块 App 里的那份清单 + 宿主目录的落盘副本一起删）。
     * 只删脚本文件本身，不做别的文件操作。
     */
    public static boolean delete(Context ctx, SourceDef def) {
        if (def == null || def.script == null) {
            return false;
        }
        boolean ok = false;
        File dir = hostDir(ctx);
        File target = new File(dir, def.script.getName());
        if (target.isFile() && target.getAbsolutePath().equals(def.script.getAbsolutePath())) {
            ok = target.delete();
        } else if (def.script.isFile()) {
            // 外部目录里的脚本：只能删本地这一份
            ok = def.script.delete();
        }
        try {
            Bundle args = new Bundle();
            args.putString("name", def.script.getName());
            ctx.getContentResolver().call(Uri.parse(Constants.PROVIDER_URI),
                    "source_delete", null, args);
        } catch (Throwable t) {
            LogX.w("删除脚本失败 " + def.label + ": " + t);
        }
        sInit = false;
        return ok;
    }

    /**
     * 清掉 1.0.48 及更早版本遗留的 {@code files/voicehook/scripts}（JSON 步骤脚本 / dex 插件）。
     * 那套「执行脚本」已经合并进现在的脚本体系，留着只会在手机上多出一堆看不懂的文件。
     */
    private static void purgeLegacyScripts(Context ctx) {
        try {
            Context base = HostEnv.app() != null ? HostEnv.app() : ctx;
            if (base == null) {
                return;
            }
            File dir = new File(base.getFilesDir(), "voicehook/scripts");
            File[] files = dir.listFiles();
            if (files == null) {
                return;
            }
            for (File f : files) {
                if (f == null || !f.isFile()) {
                    continue;
                }
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (n.endsWith(".json") || n.endsWith(".dex") || n.endsWith(".vhs")) {
                    if (f.delete()) {
                        LogX.i("清理旧脚本: " + f.getName());
                    }
                }
            }
        } catch (Throwable t) {
            LogX.w("清理旧脚本目录失败: " + t);
        }
    }

    // ---------------- 注入到 InterfaceConfig ----------------

    /**
     * 把当前所有启用的源注入 config.search.&lt;kind&gt;.providers。
     * 一个源都没有时 providers 清空、active 置空，下游会提示「还没有导入脚本」。
     */
    public static synchronized void inject(Context ctx, InterfaceConfig cfg) {
        if (cfg == null || cfg.root == null) {
            return;
        }
        List<SourceDef> defs = all(ctx);
        List<SourceDef> music = SourceDef.ofKind(defs, SourceDef.KIND_MUSIC);
        List<SourceDef> image = SourceDef.ofKind(defs, SourceDef.KIND_IMAGE);

        injectKind(cfg.root, SourceDef.KIND_MUSIC, music);
        injectKind(cfg.root, SourceDef.KIND_IMAGE, image);

        LogX.i("脚本已注入: 音乐 " + music.size() + " / 图片 " + image.size());
    }

    /**
     * 从配置里剔除所有注入的源（带 _vhSource 标记的 provider）。
     * setActiveProvider / importJson 写回接口文件前调用，避免把动态源固化进配置。
     */
    public static void stripInjected(InterfaceConfig cfg) {
        if (cfg == null || cfg.root == null) {
            return;
        }
        JSONObject search = JsonUtil.obj(cfg.root, "search");
        if (search == null) {
            return;
        }
        for (String kind : new String[]{SourceDef.KIND_MUSIC, SourceDef.KIND_IMAGE}) {
            JSONObject group = JsonUtil.obj(search, kind);
            if (group == null) {
                continue;
            }
            JSONObject providers = JsonUtil.obj(group, "providers");
            if (providers == null) {
                continue;
            }
            for (String id : JsonUtil.keys(providers)) {
                JSONObject p = providers.optJSONObject(id);
                if (p != null && p.optBoolean("_vhSource", false)) {
                    providers.remove(id);
                }
            }
        }
    }

    private static void injectKind(JSONObject root, String kind, List<SourceDef> defs) {
        JSONObject search = JsonUtil.obj(root, "search");
        if (search == null) {
            try {
                search = new JSONObject();
                root.put("search", search);
            } catch (Throwable t) {
                return;
            }
        }
        JSONObject group = JsonUtil.obj(search, kind);
        if (group == null) {
            try {
                group = new JSONObject();
                search.put(kind, group);
            } catch (Throwable t) {
                return;
            }
        }
        try {
            JSONObject providers = new JSONObject();
            for (SourceDef d : defs) {
                providers.put(d.id, d.provider);
            }
            group.put("providers", providers);

            String active = JsonUtil.str(group, "active", "");
            if (!providers.has(active)) {
                group.put("active", defs.isEmpty() ? "" : defs.get(0).id);
            }
        } catch (Throwable t) {
            LogX.w("注入脚本失败 " + kind + ": " + t.getMessage());
        }
    }

    // ---------------- 模块 App 推送 ----------------

    /**
     * 从模块 App 的 ContentProvider 拉取脚本并落盘到宿主私有目录。
     *
     * @return provider 清单里的文件名；provider 不可用返回 null（此时不清理旧文件）
     */
    private static Set<String> pushFromProvider(Context ctx) {
        if (ctx == null) {
            return null;
        }
        Bundle result;
        try {
            result = ctx.getContentResolver().call(Uri.parse(Constants.PROVIDER_URI),
                    "source_list", null, null);
        } catch (Throwable t) {
            LogX.w("读取脚本清单失败: " + t);
            return null;
        }
        if (result == null) {
            LogX.w("读取脚本清单返回空（模块 App 的 provider 没响应）");
            return null;
        }
        String[] names = result.getStringArray("names");
        String[] bodies = result.getStringArray("bodies");

        File dir = hostDir(ctx);
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        Set<String> pushed = new HashSet<>();
        if (names == null || bodies == null) {
            return pushed;   // provider 可用但清单为空 → 清空所有旧源
        }
        int n = Math.min(names.length, bodies.length);
        for (int i = 0; i < n; i++) {
            String name = sanitize(names[i]);
            String body = bodies[i];
            if (name.isEmpty() || body == null || body.isEmpty()) {
                continue;
            }
            pushed.add(name);
            File target = new File(dir, name);
            try {
                String old = target.isFile() ? readText(target) : "";
                if (!body.equals(old)) {
                    FileOutputStream fos = new FileOutputStream(target);
                    try {
                        fos.write(body.getBytes(StandardCharsets.UTF_8));
                        fos.flush();
                    } finally {
                        closeQuietly(fos);
                    }
                    LogX.i("落盘脚本: " + name);
                }
            } catch (Throwable t) {
                LogX.w("落盘脚本失败 " + name + ": " + t);
            }
        }
        return pushed;
    }

    private static String sanitize(String name) {
        if (name == null) {
            return "";
        }
        String n = name.replace('\\', '/');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) {
            n = n.substring(slash + 1);
        }
        n = n.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
        if (!n.toLowerCase(Locale.ROOT).endsWith(".js")) {
            n = n.contains(".") ? n.substring(0, n.lastIndexOf('.')) + ".js" : n + ".js";
        }
        return n;
    }

    // ---------------- io ----------------

    private static String readText(File f) throws Exception {
        InputStream in = new java.io.FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_SOURCE_BYTES) {
                    throw new IllegalStateException("脚本过大");
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
