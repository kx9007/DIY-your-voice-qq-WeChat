package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ConfigStore;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.JsonUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dalvik.system.DexFile;

/**
 * 微信 / QQ 语音发送链的「类名自动发现 + 指纹缓存」。
 *
 * <p><b>为什么需要</b>：微信几乎每个版本都会换混淆表。8.0.80(3202) 实测：
 * VoiceLogic → {@code w81.e1}，startRecord → {@code h}，
 * getAmrFullPath → {@code s}，NetSceneUploadVoice → {@code w81.o}，
 * NetSceneQueue → {@code com.tencent.mm.modelbase.s1}。
 * 把这些写死进接口文件，下个版本必然全废。这里的做法是<b>不写死任何混淆名</b>。
 *
 * <p><b>三步定位</b>（与 Wtonec 的 DexCacheManager 同思路）：
 * <ol>
 *   <li><b>语义锚点</b>：混淆不改字符串常量，VoiceLogic 里必有
 *       {@code "MicroMsg.VoiceLogic"}。先找出所有引用该串的候选类。</li>
 *   <li><b>属性 + 签名筛选</b>：一个锚点常命中多个类（队列、队列桶、调试命令都会打印
 *       同一个 TAG），再用「FINAL / 非抽象 / 方法签名」挑出真正的那个。</li>
 *   <li><b>指纹缓存</b>：把「宿主版本 + APK 指纹 + 解析结果」写入 JSON。宿主升级
 *       指纹变化 → 自动重扫；版本没变 → 直接读缓存，零开销。</li>
 * </ol>
 */
public final class DexResolver {

    private static final String CACHE_FILE = "voicehook_dex_cache.json";

    private static final String ANCHOR_VOICE_LOGIC = "MicroMsg.VoiceLogic";
    private static final String ANCHOR_UPLOAD_SCENE = "MicroMsg.NetSceneUploadVoice";
    private static final String ANCHOR_SCENE_QUEUE = "MicroMsg.NetSceneQueue";

    private static volatile boolean sResolved;
    private static volatile Link sLink;

    /** dex 扫描进度接收方（后台线程回调，接收方需自行切主线程） */
    public interface ProgressReceiver {
        void onProgress(int percent, String stage);
    }

    private static volatile ProgressReceiver sProgress;

    /** 注册进度接收方；传 null 取消 */
    public static void setProgressReceiver(ProgressReceiver r) {
        sProgress = r;
    }

    /** 报告扫描进度；接收方异常不影响扫描本身 */
    private static void progress(int percent, String stage) {
        LogX.i("适配进度 " + percent + "% " + stage);
        ProgressReceiver r = sProgress;
        if (r != null) {
            try {
                r.onProgress(percent, stage);
            } catch (Throwable ignored) {
            }
        }
    }

    private DexResolver() {
    }

    /** 解析结果；字段为 null 表示该步未定位到 */
    public static final class Link {
        public String startClass;
        public String startMethod;
        public String pathClass;
        public String pathMethod;
        public String finishClass;
        public String finishMethod;
        public String uploadClass;
        public String queueClass;
        public String queueMethod;
        public String source;
        /** 声明式扫描的角色命中诊断（新版本适配失败时看这里） */
        public String diagnostics;

        public boolean complete() {
            return startClass != null && startMethod != null
                    && pathClass != null && pathMethod != null
                    && finishClass != null && finishMethod != null
                    && uploadClass != null
                    && queueClass != null && queueMethod != null;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("startClass", startClass);
                o.put("startMethod", startMethod);
                o.put("pathClass", pathClass);
                o.put("pathMethod", pathMethod);
                o.put("finishClass", finishClass);
                o.put("finishMethod", finishMethod);
                o.put("uploadClass", uploadClass);
                o.put("queueClass", queueClass);
                o.put("queueMethod", queueMethod);
            } catch (Throwable ignored) {
            }
            return o;
        }

        static Link fromJson(JSONObject o) {
            if (o == null) {
                return null;
            }
            Link l = new Link();
            l.startClass = str(o, "startClass");
            l.startMethod = str(o, "startMethod");
            l.pathClass = str(o, "pathClass");
            l.pathMethod = str(o, "pathMethod");
            l.finishClass = str(o, "finishClass");
            l.finishMethod = str(o, "finishMethod");
            l.uploadClass = str(o, "uploadClass");
            l.queueClass = str(o, "queueClass");
            l.queueMethod = str(o, "queueMethod");
            l.source = "cache";
            return l;
        }

        private static String str(JSONObject o, String key) {
            String v = o.optString(key, "");
            return v.isEmpty() ? null : v;
        }

        @Override
        public String toString() {
            return "[" + source + "] VoiceLogic=" + startClass + "." + startMethod
                    + "(" + pathMethod + "/" + finishMethod + ")"
                    + " upload=" + uploadClass
                    + " queue=" + queueClass + "." + queueMethod
                    + (diagnostics == null || diagnostics.isEmpty() ? "" : " {" + diagnostics + "}");
        }
    }

    /** 取解析结果；缓存命中直接返回，否则扫描一次 */
    public static Link obtain() {
        if (sResolved) {
            return sLink;
        }
        synchronized (DexResolver.class) {
            if (sResolved) {
                return sLink;
            }
            try {
                progress(8, "读取宿主信息");
                String fp = fingerprint();
                Link cached = readCache(fp);
                if (cached != null && cached.complete()) {
                    sLink = cached;
                    sResolved = true;
                    LogX.i("DexResolver 缓存命中 " + cached);
                    progress(100, "缓存命中，完成");
                    return sLink;
                }
                progress(15, "扫描 dex 类结构");
                Link scanned = scan();
                progress(92, "校验定位结果");
                if (scanned != null && scanned.complete()) {
                    writeCache(fp, scanned);
                    LogX.i("DexResolver 扫描成功 " + scanned);
                } else {
                    LogX.w("DexResolver 未完整定位: " + scanned);
                }
                sLink = scanned;
                sResolved = true;
                progress(100, scanned != null && scanned.complete() ? "适配完成" : "定位不完整");
            } catch (Throwable t) {
                LogX.w("DexResolver 异常", t);
                sResolved = true;
                progress(100, "适配异常: " + t.getClass().getSimpleName());
            }
            return sLink;
        }
    }

    /** 宿主换版本时调用，下次强制重扫 */
    public static synchronized void invalidate() {
        sResolved = false;
        sLink = null;
    }

    // ---------------- 指纹与缓存 ----------------

    private static String fingerprint() {
        try {
            android.content.pm.ApplicationInfo ai = HostEnv.app().getApplicationInfo();
            android.content.pm.PackageInfo pi = HostEnv.app().getPackageManager()
                    .getPackageInfo(HostEnv.pkg(), 0);
            long size = new File(ai.sourceDir).length();
            // 追加配置版本：用户导入新 adapt 规则后即使宿主没升级也强制重扫
            int cfgRev = com.kx.voicehook.Constants.CONFIG_REVISION;
            try {
                com.kx.voicehook.core.InterfaceConfig c = ConfigStore.config();
                if (c != null && c.root != null) {
                    cfgRev = c.root.optInt("_revision", cfgRev);
                }
            } catch (Throwable ignored) {
            }
            return pi.packageName + "|" + pi.versionName + "|" + pi.versionCode + "|" + size + "|cfg" + cfgRev;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    private static File cacheFile() {
        try {
            return new File(HostEnv.app().getFilesDir(), CACHE_FILE);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Link readCache(String fp) {
        File f = cacheFile();
        if (f == null || !f.isFile() || f.length() <= 0) {
            return null;
        }
        InputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            JSONObject root = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
            if (!fp.equals(root.optString("fingerprint", ""))) {
                LogX.i("DexResolver 指纹变化，缓存作废");
                return null;
            }
            return Link.fromJson(root.optJSONObject("link"));
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void writeCache(String fp, Link link) {
        File f = cacheFile();
        if (f == null) {
            return;
        }
        FileOutputStream out = null;
        try {
            JSONObject root = new JSONObject();
            root.put("fingerprint", fp);
            root.put("savedAt", System.currentTimeMillis());
            root.put("link", link.toJson());
            out = new FileOutputStream(f);
            out.write(root.toString().getBytes("UTF-8"));
            out.flush();
        } catch (Throwable t) {
            LogX.w("写 dex 缓存失败", t);
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------------- 扫描 ----------------

    // ---------------- 配置驱动扫描（主） ----------------

    /**
     * 入口：优先按接口文件 apps.wechat.adapt 的声明式规则扫描；
     * 规则缺失/损坏/全部角色失败时退回硬编码 scanLegacy（保证老配置也能用）。
     */
    private static Link scan() {
        JSONObject adapt = loadAdapt();
        if (adapt != null && JsonUtil.boolVal(adapt, "enabled", true)
                && adapt.optJSONObject("roles") != null) {
            Link linked = scanConfigured(adapt);
            if (linked != null && linked.complete()) {
                return linked;
            }
            // 配置扫描有部分结果也比没有强：记录诊断后与 legacy 合并补全
            Link legacy = scanLegacy();
            return mergePartial(linked, legacy);
        }
        return scanLegacy();
    }

    /** 取微信的 adapt 规则；QQ/无配置返回 null */
    private static JSONObject loadAdapt() {
        try {
            com.kx.voicehook.core.InterfaceConfig cfg = ConfigStore.config();
            if (cfg == null) {
                return null;
            }
            AppConfig wx = cfg.app("wechat");
            return wx == null ? null : wx.adapt;
        } catch (Throwable t) {
            LogX.w("读 adapt 配置失败，用硬编码兜底", t);
            return null;
        }
    }

    /**
     * 按声明式规则扫描。每个 role：anchors 扫 dex → classShape 粗筛 → methods/ctor 匹配。
     * 所有命中与失败原因累积到 link.diagnostics，面板/日志可直接看。
     */
    private static Link scanConfigured(JSONObject adapt) {
        String apk = apkPath();
        if (apk == null) {
            return null;
        }
        final boolean contains = "contains".equalsIgnoreCase(
                JsonUtil.str(adapt, "matchMode", "contains"));
        JSONObject roles = adapt.optJSONObject("roles");
        if (roles == null) {
            return null;
        }

        // 先把每个 dex 读进内存，role 复用（避免重复解压 zip）
        progress(20, "读取 dex 文件");
        List<byte[]> dexBytes = readAllDex(apk);
        if (dexBytes.isEmpty()) {
            return null;
        }
        progress(35, "扫描语音核心类");

        Link link = new Link();
        link.source = "config";
        StringBuilder diag = new StringBuilder();
        List<DexAnchor.Candidate> voiceCandidates = null;

        // ---- voiceLogic：一个角色产 3 个方法 ----
        JSONObject rVoice = roles.optJSONObject("voiceLogic");
        if (rVoice != null && Json.bool(rVoice, "enabled", true)) {
            List<DexAnchor.Candidate> cands = hits(dexBytes, rVoice, contains);
            JSONObject methods = rVoice.optJSONObject("methods");
            Class<?> picked = null;
            Method start = null, path = null, finish = null;
            StringBuilder candDiag = new StringBuilder();
            for (DexAnchor.Candidate c : cands) {
                Class<?> cls = load(c.className);
                candDiag.append(c.className).append(cls == null ? "(loadFail)" : "");
                if (cls == null || !DexRule.classShapeMatches(c, cls, rVoice.optJSONObject("class"))) {
                    candDiag.append("[shapeSkip] ");
                    continue;
                }
                Method sM = DexRule.findMethod(cls,
                        methods == null ? null : methods.optJSONObject("startRecord"), null);
                if (sM == null) {
                    continue;   // startRecord 是必备锚点方法
                }
                Method s = sM;
                Method p = DexRule.findMethod(cls, methods == null ? null : methods.optJSONObject("path"), s);
                Method f = DexRule.findMethod(cls, methods == null ? null : methods.optJSONObject("finishRecord"), s);
                picked = cls;
                start = s;
                path = p;
                finish = f;
                break;   // 取第一个同时具备 start 的类
            }
            if (picked != null) {
                link.startClass = picked.getName();
                link.startMethod = start.getName();
                if (path != null) {
                    link.pathClass = picked.getName();
                    link.pathMethod = path.getName();
                }
                if (finish != null) {
                    link.finishClass = picked.getName();
                    link.finishMethod = finish.getName();
                }
                voiceCandidates = cands;
                diag.append("voiceLogic=OK(").append(picked.getName())
                        .append(" start=").append(start.getName())
                        .append(" path=").append(path == null ? "-" : path.getName())
                        .append(" finish=").append(finish == null ? "-" : finish.getName()).append(")");
            } else {
                diag.append("voiceLogic=MISS(锚点命中").append(cands.size()).append("类: ")
                        .append(candDiag).append("); ");
            }
        }
        progress(60, "扫描上传场景类");

        // ---- uploadScene ----
        JSONObject rUpload = roles.optJSONObject("uploadScene");
        if (rUpload != null && Json.bool(rUpload, "enabled", true)) {
            List<DexAnchor.Candidate> cands = hits(dexBytes, rUpload, contains);
            boolean found = false;
            for (DexAnchor.Candidate c : cands) {
                Class<?> cls = load(c.className);
                if (cls == null || !DexRule.classShapeMatches(c, cls, rUpload.optJSONObject("class"))) {
                    continue;
                }
                JSONObject ctorRule = rUpload.optJSONObject("ctor");
                for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                    if (DexRule.ctorMatches(ctor, ctorRule)) {
                        link.uploadClass = c.className;
                        found = true;
                        break;
                    }
                }
                if (found) {
                    break;
                }
            }
            diag.append(" upload=").append(found ? "OK(" + link.uploadClass + ")" : "MISS(" + cands.size() + "候选)");
        }
        progress(78, "扫描发送队列类");

        // ---- queue ----
        JSONObject rQueue = roles.optJSONObject("queue");
        if (rQueue != null && Json.bool(rQueue, "enabled", true)) {
            List<DexAnchor.Candidate> cands = hits(dexBytes, rQueue, contains);
            boolean preferFinal = Json.bool(rQueue.optJSONObject("class"), "preferFinal", false);
            DexAnchor.Candidate fallback = null;
            for (DexAnchor.Candidate c : cands) {
                Class<?> cls = load(c.className);
                if (cls == null || !DexRule.classShapeMatches(c, cls, rQueue.optJSONObject("class"))) {
                    continue;
                }
                Method dm = DexRule.findMethod(cls,
                        rQueue.optJSONObject("methods") == null ? null
                                : rQueue.optJSONObject("methods").optJSONObject("dispatch"), null);
                if (dm == null) {
                    continue;
                }
                if (!preferFinal || c.isFinal()) {
                    link.queueClass = c.className;
                    link.queueMethod = dm.getName();
                    fallback = null;
                    break;
                }
                if (fallback == null) {
                    fallback = c;
                }
            }
            if (link.queueClass == null && fallback != null) {
                link.queueClass = fallback.className;
                Class<?> fc = load(fallback.className);
                Method dm = fc == null ? null : DexRule.findMethod(fc,
                        rQueue.optJSONObject("methods").optJSONObject("dispatch"), null);
                link.queueMethod = dm == null ? "doScene" : dm.getName();
            }
            diag.append(" queue=").append(link.queueClass != null
                    ? "OK(" + link.queueClass + "." + link.queueMethod + ")"
                    : "MISS(" + cands.size() + "候选)");
        }
        progress(90, "匹配方法签名");

        // ---- 可选增强：getFullPath / voiceRecord（默认关闭，扫到写回配置由 SilkInjectSender 处理）----
        JSONObject rPath = roles.optJSONObject("getFullPath");
        if (rPath != null && Json.bool(rPath, "enabled", false)) {
            List<DexAnchor.Candidate> cands = hits(dexBytes, rPath, contains);
            boolean found = false;
            for (DexAnchor.Candidate c : cands) {
                Class<?> cls = load(c.className);
                if (cls == null) {
                    continue;
                }
                Method pm = DexRule.findMethod(cls,
                        rPath.optJSONObject("methods") == null ? null
                                : rPath.optJSONObject("methods").optJSONObject("path"), null);
                if (pm != null) {
                    found = true;
                    diag.append(" getFullPath=OK(").append(c.className).append(".").append(pm.getName()).append(")");
                    break;
                }
            }
            if (!found) {
                diag.append(" getFullPath=MISS");
            }
        }
        JSONObject rRecord = roles.optJSONObject("voiceRecord");
        if (rRecord != null && Json.bool(rRecord, "enabled", false)) {
            List<DexAnchor.Candidate> cands = hits(dexBytes, rRecord, contains);
            boolean found = false;
            for (DexAnchor.Candidate c : cands) {
                if (voiceCandidates != null && Json.bool(rRecord.optJSONObject("class"), "excludeRef", false)
                        && link.startClass != null && link.startClass.equals(c.className)) {
                    continue;
                }
                Class<?> cls = load(c.className);
                if (cls == null) {
                    continue;
                }
                if (DexRule.findField(cls, rRecord.optJSONObject("fields") == null ? null
                        : rRecord.optJSONObject("fields").optJSONObject("duration")) != null) {
                    found = true;
                    diag.append(" voiceRecord=OK(").append(c.className).append(")");
                    break;
                }
            }
            if (!found) {
                diag.append(" voiceRecord=MISS");
            }
        }

        link.diagnostics = diag.toString();
        LogX.i("DexResolver 配置扫描: " + link);
        return link;
    }

    /** 合并配置部分结果与 legacy：配置缺的字段用 legacy 补 */
    private static Link mergePartial(Link configured, Link legacy) {
        if (configured == null) {
            return legacy;
        }
        if (legacy == null) {
            return configured;
        }
        if (configured.startClass == null) { configured.startClass = legacy.startClass; configured.startMethod = legacy.startMethod; }
        if (configured.pathClass == null) { configured.pathClass = legacy.pathClass; configured.pathMethod = legacy.pathMethod; }
        if (configured.finishClass == null) { configured.finishClass = legacy.finishClass; configured.finishMethod = legacy.finishMethod; }
        if (configured.uploadClass == null) { configured.uploadClass = legacy.uploadClass; }
        if (configured.queueClass == null) { configured.queueClass = legacy.queueClass; configured.queueMethod = legacy.queueMethod; }
        configured.source = "config+legacy";
        return configured;
    }

    private static String apkPath() {
        try {
            return HostEnv.app().getApplicationInfo().sourceDir;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 读取宿主所有 classes*.dex 的字节 */
    private static List<byte[]> readAllDex(String apk) {
        List<byte[]> out = new ArrayList<>();
        if (apk == null || !new File(apk).isFile()) {
            return out;
        }
        java.util.zip.ZipFile zip = null;
        try {
            zip = new java.util.zip.ZipFile(apk);
            Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                java.util.zip.ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (name.startsWith("classes") && name.endsWith(".dex")) {
                    byte[] data = readEntry(zip, e);
                    if (data != null) {
                        out.add(data);
                    }
                }
            }
        } catch (Throwable t) {
            LogX.w("读取 dex 失败", t);
        } finally {
            if (zip != null) {
                try { zip.close(); } catch (Throwable ignored) { }
            }
        }
        LogX.i("DexResolver 读入 " + out.size() + " 个 dex");
        return out;
    }

    /** 对一组 dex 按 role 的 anchors 收集候选 */
    private static List<DexAnchor.Candidate> hits(List<byte[]> dexBytes, JSONObject role, boolean contains) {
        List<String> anchors = JsonUtil.strList(role, "anchors");
        List<DexAnchor.Candidate> out = new ArrayList<>();
        for (byte[] d : dexBytes) {
            out.addAll(DexAnchor.findAll(d, anchors, contains));
        }
        return out;
    }

    private static final class Json {
        static boolean bool(JSONObject o, String k, boolean def) {
            return o == null ? def : o.optBoolean(k, def);
        }
    }

    private static Link scanLegacy() {
        String apk = null;
        try {
            apk = HostEnv.app().getApplicationInfo().sourceDir;
        } catch (Throwable ignored) {
        }
        if (apk == null || !new File(apk).isFile()) {
            return null;
        }

        // 只加载一次 dex 列表用于校验类是否存在
        progress(20, "列举宿主类");
        List<String> allClasses = new ArrayList<>();
        DexFile dex = null;
        try {
            dex = new DexFile(apk);
            Enumeration<String> it = dex.entries();
            while (it.hasMoreElements()) {
                allClasses.add(it.nextElement());
            }
        } catch (Throwable t) {
            LogX.w("列举宿主类失败", t);
        } finally {
            if (dex != null) {
                try {
                    dex.close();
                } catch (Throwable ignored) {
                }
            }
        }
        if (allClasses.isEmpty()) {
            return null;
        }

        Map<String, List<DexAnchor.Candidate>> anchorHits = new LinkedHashMap<>();
        anchorHits.put(ANCHOR_VOICE_LOGIC, new ArrayList<DexAnchor.Candidate>());
        anchorHits.put(ANCHOR_UPLOAD_SCENE, new ArrayList<DexAnchor.Candidate>());
        anchorHits.put(ANCHOR_SCENE_QUEUE, new ArrayList<DexAnchor.Candidate>());

        ZipFile zip = null;
        int scanned = 0;
        try {
            zip = new ZipFile(apk);
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex")) {
                    continue;
                }
                byte[] data = readEntry(zip, e);
                if (data == null) {
                    continue;
                }
                scanned++;
                for (Map.Entry<String, List<DexAnchor.Candidate>> entry : anchorHits.entrySet()) {
                    entry.getValue().addAll(DexAnchor.findAll(data, entry.getKey()));
                }
            }
        } catch (Throwable t) {
            LogX.w("扫描 dex 失败", t);
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
        LogX.i("DexResolver 扫描了 " + scanned + " 个 dex");
        progress(70, "筛选语义锚点");

        Link link = new Link();
        link.source = "scan";

        // ---- VoiceLogic ----
        String voiceClass = pickVoiceLogic(anchorHits.get(ANCHOR_VOICE_LOGIC));
        if (voiceClass != null) {
            Class<?> vc = load(voiceClass);
            if (vc != null) {
                Method start = pickStart(vc);
                Method path = pickPath(vc, start);
                Method finish = pickFinish(vc);
                if (start != null) {
                    link.startClass = voiceClass;
                    link.startMethod = start.getName();
                }
                if (path != null) {
                    link.pathClass = voiceClass;
                    link.pathMethod = path.getName();
                }
                if (finish != null) {
                    link.finishClass = voiceClass;
                    link.finishMethod = finish.getName();
                }
            }
        }

        // ---- NetSceneUploadVoice ----
        String uploadClass = pickUpload(anchorHits.get(ANCHOR_UPLOAD_SCENE));
        if (uploadClass != null && load(uploadClass) != null) {
            link.uploadClass = uploadClass;
        }

        // ---- NetSceneQueue ----
        String queueClass = pickQueue(anchorHits.get(ANCHOR_SCENE_QUEUE));
        if (queueClass != null) {
            Class<?> qc = load(queueClass);
            if (qc != null) {
                Method dm = pickDispatch(qc);
                if (dm != null) {
                    link.queueClass = queueClass;
                    link.queueMethod = dm.getName();
                }
            }
        }
        return link;
    }

    private static byte[] readEntry(ZipFile zip, ZipEntry e) {
        InputStream in = null;
        try {
            in = zip.getInputStream(e);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(
                    (int) Math.max(4096, e.getSize()));
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------------- 候选筛选 ----------------

    /**
     * VoiceLogic：命中 MicroMsg.VoiceLogic 的类里，挑「有 (String,String)->String 方法」的那个。
     * 8.0.80 里是 w81.e1。
     */
    private static String pickVoiceLogic(List<DexAnchor.Candidate> hits) {
        String best = null;
        for (DexAnchor.Candidate c : hits) {
            if (c.className.contains("$$")) {
                continue;   // 内部类跳过
            }
            Class<?> cls = load(c.className);
            if (cls == null) {
                continue;
            }
            if (pickStart(cls) != null && pickFinish(cls) != null) {
                // 同时有 startRecord 和 finishRecord 签名的就是 VoiceLogic
                return c.className;
            }
            if (best == null && pickStart(cls) != null) {
                best = c.className;
            }
        }
        return best;
    }

    /**
     * NetSceneUploadVoice：命中 MicroMsg.NetSceneUploadVoice 的类里，
     * 挑「以 String 开头的构造器」且不是内部类的那个。8.0.80 里是 w81.o。
     */
    private static String pickUpload(List<DexAnchor.Candidate> hits) {
        for (DexAnchor.Candidate c : hits) {
            if (c.className.contains("$$")) {
                continue;
            }
            Class<?> cls = load(c.className);
            if (cls == null) {
                continue;
            }
            for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length >= 1 && p[0] == String.class) {
                    return c.className;
                }
            }
        }
        return null;
    }

    /**
     * NetSceneQueue：命中 MicroMsg.NetSceneQueue 的类里，挑「FINAL + 有两参投递方法」的。
     *
     * <p>同一个 TAG 会被队列、队列桶、调试命令、UI 一起打印，所以不能只看命中。
     * 队列的特征是：final 类，且有一个 (对象 scene, int|对象) -> int|boolean 的方法。
     * 8.0.80 里是 com.tencent.mm.modelbase.s1（final，实现 modelbase.u0 接口）。
     */
    private static String pickQueue(List<DexAnchor.Candidate> hits) {
        String fallback = null;
        for (DexAnchor.Candidate c : hits) {
            if (c.className.contains("$$") || c.isAbstract()) {
                continue;
            }
            Class<?> cls = load(c.className);
            if (cls == null) {
                continue;
            }
            Method dm = pickDispatch(cls);
            if (dm == null) {
                continue;
            }
            if (c.isFinal()) {
                return c.className;
            }
            if (fallback == null) {
                fallback = c.className;
            }
        }
        return fallback;
    }

    // ---------------- 方法签名 ----------------

    /** startRecord: (String,String)->String */
    private static Method pickStart(Class<?> cls) {
        for (Method m : cls.getDeclaredMethods()) {
            if (m.getReturnType() != String.class) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == String.class && p[1] == String.class) {
                return m;
            }
        }
        return null;
    }

    /** getAmrFullPath：返回 String 且含 String 参数，排除 startRecord 本身 */
    private static Method pickPath(Class<?> cls, Method exclude) {
        for (Method m : cls.getDeclaredMethods()) {
            if (m.equals(exclude) || m.getReturnType() != String.class) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length < 1 || p.length > 3) {
                continue;
            }
            boolean hasStr = false;
            for (Class<?> t : p) {
                if (t == String.class) {
                    hasStr = true;
                    break;
                }
            }
            if (hasStr) {
                return m;
            }
        }
        return null;
    }

    /** finishRecord: (String,int,int[,storage,...])->boolean */
    private static Method pickFinish(Class<?> cls) {
        for (Method m : cls.getDeclaredMethods()) {
            Class<?> ret = m.getReturnType();
            if (ret != boolean.class && ret != Boolean.class) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length < 3 || p.length > 5 || p[0] != String.class) {
                continue;
            }
            if (!isInt(p[1]) || !isInt(p[2])) {
                continue;
            }
            if (p.length >= 4 && !p[3].getName().startsWith("com.tencent.mm.storage.")) {
                continue;
            }
            return m;
        }
        return null;
    }

    /** doScene: 两参、第一个是对象、返回 int/boolean/void */
    private static Method pickDispatch(Class<?> cls) {
        for (Method m : cls.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length != 2 || p[0].isPrimitive()) {
                continue;
            }
            Class<?> ret = m.getReturnType();
            if (ret == int.class || ret == Integer.class
                    || ret == boolean.class || ret == Boolean.class
                    || ret == void.class) {
                return m;
            }
        }
        return null;
    }

    private static boolean isInt(Class<?> t) {
        return t == int.class || t == Integer.class;
    }

    private static Class<?> load(String name) {
        try {
            return Class.forName(name, false, HostEnv.cl());
        } catch (Throwable t) {
            return null;
        }
    }
}
