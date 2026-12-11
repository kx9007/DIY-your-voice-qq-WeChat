package com.kx.voicehook.send;

import android.content.Context;

import com.kx.voicehook.LogX;
import com.kx.voicehook.audio.SilkUtil;
import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.JsonUtil;
import com.kx.voicehook.core.MainThread;

import org.json.JSONArray;
import org.json.JSONObject;

import dalvik.system.DexFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * SILK 直发通道（微信默认）。
 *
 * 五步链路，全部由接口文件描述：
 *   startRecord(talker, prefix) -> fileName
 *   getFullPath(fileName, create) -> path
 *   把 SILK 文件拷到 path
 *   finishRecord(fileName, durationMs, 0) -> boolean
 *   new NetSceneUploadVoice(fileName, ...) -> doScene(scene, 0)
 *
 * 对应开源实现：Acid-WeChat 的 WeChatVoiceSender / WeKit 的“发送 SILK/MP3 语音”。
 * 队列实例通过 hook doScene / 构造器自动捕获，捕获不到时提示用户先发一条消息。
 */
public final class SilkInjectSender implements VoiceSender {

    private final AppConfig app;
    private final JSONObject steps;

    private String initError;

    /** 初始化失败原因（null = 就绪）。SenderFactory 用它决定要不要回退 record_replace。 */
    public String initError() {
        return initError;
    }

    private Class<?> startCls;
    private Class<?> pathCls;
    private Class<?> finishCls;
    private Class<?> uploadCls;
    private Class<?> queueCls;

    private Method startM;
    private Method pathM;
    private Method finishM;
    private Method queueM;

    private final List<CtorSpec> uploadCtors = new ArrayList<>();

    private volatile Object queueInstance;
    private volatile boolean queueHooked;
    /** 最近一次经过发送队列的图片场景（捕获式直发用）：类名 + 对象 + 队列实例 */
    /** 图片场景样本已迁移到 WechatImageSender（捕获+重放）；队列实例/方法保留在此供重放调用 */
    public static volatile Object sLastQueueInstance;
    public static volatile Method sLastQueueMethod;

    public SilkInjectSender(AppConfig app) {
        this.app = app;
        this.steps = app == null || app.send.steps == null ? new JSONObject() : app.send.steps;
    }

    public synchronized void init() {
        resolve();
        hookQueue();
        // 1.0.92：hook 原生发送触发点 e1.x(d1)——finishRecord(e1.u) 内部上传走
        // e1.x(d1)->n1.H1，d1 真身从这里经过。入口处对齐 h/l/x（k() 查 voiceinfo
        // 返回的是新副本，直接改副本无效）。只 hook 这一个方法、只在入口轻改字段，
        // 不复刻 1.0.73~1.0.76 那种 e1 全方法轨迹诊断（实证会干扰上传时序）。
        hookNativeSend();
        // 1.0.79 回归修复：1.0.73~1.0.76 陆续加入的 hookVoiceRecordRead /
        // hookFinishRecordTruth / WechatStateCollector.install(e1 全方法轨迹) 是诊断代码，
        // 真机实证会干扰 e1.u -> e1.x -> n1.H1 的上传时序（37 次 e1.d 重传、msgSvrId=0）。
        // 能发送的 1.0.72 的 init() 只有 resolve()+hookQueue()，这里恢复该干净链路。
        // 保留 VFS 写前建目录（修 ENOENT，纯文件操作不影响宿主上传时序）。
    }

    // ---------------- 时长读取点补写（重发 0 秒修复） ----------------

    /** 最近一次发送的 fileName -> 声明时长（重发/后续读取点据此补写 voiceinfo 时长） */
    private static final java.util.LinkedHashMap<String, Long> sLastSentDurations =
            new java.util.LinkedHashMap<>();

    private static void rememberSentDuration(String fileName, int durationMs) {
        if (fileName == null || fileName.isEmpty() || durationMs <= 0) {
            return;
        }
        synchronized (sLastSentDurations) {
            sLastSentDurations.put(fileName, (long) durationMs);
            while (sLastSentDurations.size() > 20) {
                for (String k : sLastSentDurations.keySet()) {
                    sLastSentDurations.remove(k);
                    break;
                }
            }
        }
    }

    /** 最近一次发送的 fileName -> 注入文件字节大小（e1.x 入口对齐 d1.h 用） */
    private static final java.util.LinkedHashMap<String, Long> sLastSentSizes =
            new java.util.LinkedHashMap<>();
    /** 最近一次发送的 fileName -> talker（e1.x 入口对齐 d1.x 用） */
    private static final java.util.LinkedHashMap<String, String> sLastSentTalkers =
            new java.util.LinkedHashMap<>();

    /** 1.0.96：编码产物导出到公共 Download/VoiceHook/（MediaStore 免权限写入），
     *  adb pull /sdcard/Download/VoiceHook/ 后可离线用 silk-info.py 校验码率/帧数/DTX */
    private static void exportSilkForDebug(File src) throws Exception {
        android.content.Context app = null;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            app = (android.content.Context) at.getMethod("currentApplication").invoke(null);
        } catch (Throwable ignored) {
        }
        if (app == null || src == null || !src.isFile()) {
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            android.content.ContentResolver cr = app.getContentResolver();
            String name = "VoiceHook_debug_last.silk";
            android.net.Uri collection = android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            // 同名先删，避免 Download 里堆积历史版本
            android.database.Cursor c = cr.query(collection,
                    new String[]{android.provider.MediaStore.MediaColumns._ID},
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                    new String[]{name}, null);
            if (c != null) {
                try {
                    while (c.moveToNext()) {
                        cr.delete(android.content.ContentUris.withAppendedId(collection,
                                c.getLong(0)), null, null);
                    }
                } finally {
                    c.close();
                }
            }
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream");
            v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/VoiceHook");
            android.net.Uri uri = cr.insert(collection, v);
            java.io.OutputStream os = cr.openOutputStream(uri);
            copyStream(src, os);
        } else {
            File dir = app.getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            copyStream(src, new java.io.FileOutputStream(new File(dir, "VoiceHook_debug_last.silk")));
        }
    }

    private static void copyStream(File src, java.io.OutputStream os) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
        } finally {
            try {
                in.close();
            } finally {
                os.close();
            }
        }
    }

    private static void rememberSentSize(String fileName, long bytes) {
        if (fileName == null || fileName.isEmpty() || bytes <= 0) {
            return;
        }
        synchronized (sLastSentSizes) {
            sLastSentSizes.put(fileName, bytes);
            while (sLastSentSizes.size() > 20) {
                for (String k : sLastSentSizes.keySet()) {
                    sLastSentSizes.remove(k);
                    break;
                }
            }
        }
    }

    private static void rememberSentTalker(String fileName, String talker) {
        if (fileName == null || fileName.isEmpty() || talker == null || talker.isEmpty()) {
            return;
        }
        synchronized (sLastSentTalkers) {
            sLastSentTalkers.put(fileName, talker);
            while (sLastSentTalkers.size() > 20) {
                for (String k : sLastSentTalkers.keySet()) {
                    sLastSentTalkers.remove(k);
                    break;
                }
            }
        }
    }

    /**
     * 1.0.92：hook e1.x（finishRecord 内部的原生发送触发，参数即 d1 真身）。
     * 双重作用：① 诊断——它被调说明 finishRecord 内部上传链路确实走到了；
     * ② 修复——入口处把 d1.h（文件大小，必须与注入文件一致）/d1.l（时长）/
     * d1.x（talker）按注入值强制对齐，k() 查库副本改了也没用，真身在这里改才生效。
     */
    private void hookNativeSend() {
        if (finishCls == null) {
            return;
        }
        if (sNativeHookInstalled) {
            return;
        }
        try {
            XposedBridge.hookAllMethods(finishCls, "x", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        if (param.args == null || param.args.length != 1 || param.args[0] == null) {
                            return;
                        }
                        Object rec = param.args[0];
                        LogX.i("e1.x 原生发送触发: 参数类型=" + rec.getClass().getName());
                        dumpRecordObj("e1.x-before", rec);
                        String fn = readStringField(rec, "b");
                        if (fn == null || fn.isEmpty()) {
                            fn = readStringField(rec, "d");
                        }
                        if (fn == null || fn.isEmpty()) {
                            return;
                        }
                        Long size = sLastSentSizes.get(fn);
                        Long dur = sLastSentDurations.get(fn);
                        String talker = sLastSentTalkers.get(fn);
                        if (size != null) {
                            forceField(rec, "h", size.intValue());
                        }
                        if (dur != null) {
                            forceField(rec, "l", dur.intValue());
                        }
                        if (talker != null) {
                            forceField(rec, "x", talker);
                        }
                        dumpRecordObj("e1.x-after", rec);
                    } catch (Throwable t) {
                        LogX.w("e1.x hook 处理失败: " + t);
                    }
                }
            });
            sNativeHookInstalled = true;
            LogX.i("已 hook 原生发送触发 e1.x（诊断 + d1 字段对齐）");
        } catch (Throwable t) {
            LogX.w("hook e1.x 失败（不影响发送）: " + t);
        }
    }

    /** e1.x hook 只装一次（init 可能被多次调，重复 hook 会导致回调叠加执行） */
    private static boolean sNativeHookInstalled;

    /** 读 String 字段，读不到返回 null */
    private static String readStringField(Object rec, String fieldName) {
        try {
            Field f = rec.getClass().getField(fieldName);
            f.setAccessible(true);
            Object v = f.get(rec);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 强制写字段（无视当前值），成功返回 true */
    private static boolean forceField(Object rec, String fieldName, Object value) {
        try {
            Field f = rec.getClass().getField(fieldName);
            f.setAccessible(true);
            f.set(rec, value);
            return true;
        } catch (Throwable t) {
            LogX.w("d1 字段强制写失败 " + fieldName + "（"
                    + rec.getClass().getSimpleName() + "）: " + t);
            return false;
        }
    }

    /** 对给定 d1 对象做全字段一行 dump（区别于 dumpRecordFields：不重新查库） */
    private static void dumpRecordObj(String tag, Object rec) {
        try {
            StringBuilder sb = new StringBuilder("[d1@").append(tag).append("] ");
            for (Class<?> c = rec.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object v = f.get(rec);
                        String s = String.valueOf(v);
                        sb.append(f.getName()).append('=')
                                .append(s.length() > 40 ? s.substring(0, 40) + "…" : s)
                                .append(' ');
                    } catch (Throwable ignored) {
                    }
                }
            }
            LogX.i(sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * hook voiceinfo getter（w81.e1.k）：宿主任何地方按 fileName 读录音记录时，
     * 若时长字段与我们声明的值不符就补写。
     *
     * <p>背景：syncVoiceRecordDuration 写的是 k() 返回的内存对象——d1 是纯数据类
     * （反汇编 superclass=Object），内存写不保证落 DB；重发路径从 DB 读到 0 就成了
     * 「重发气泡 0 秒」。在读取点统一补写，宿主后续无论何时读、无论是否落库，
     * 拿到的都是正确时长。
     */
    private void hookVoiceRecordRead() {
        if (finishCls == null) {
            return;
        }
        JSONObject vr = JsonUtil.obj(steps, "voiceRecord");
        final String getter = JsonUtil.str(vr, "getterMethod", "k");
        final String durationField = JsonUtil.str(vr, "durationField", "l");
        try {
            for (final Method m : finishCls.getDeclaredMethods()) {
                if (!getter.equals(m.getName()) || m.getParameterTypes().length != 1
                        || m.getParameterTypes()[0] != String.class
                        || m.getReturnType() == void.class || Modifier.isPrivate(m.getModifiers())) {
                    continue;
                }
                XposedBridge.hookAllMethods(finishCls, m.getName(), new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object rec = param.getResult();
                            if (rec == null || param.args == null || param.args.length < 1
                                    || param.args[0] == null) {
                                return;
                            }
                            String fileName = String.valueOf(param.args[0]);
                            Long want;
                            synchronized (sLastSentDurations) {
                                want = sLastSentDurations.get(fileName);
                            }
                            if (want == null) {
                                // 非注入样本：照样采集全字段作为正常样本基准（diff 用）
                                WechatStateCollector.snapshotRecord("d1", fileName, rec, false);
                                return;   // 不是我们发送的文件，别碰宿主自己的录音
                            }
                            // 注入样本：全字段快照 + 与正常样本自动 diff
                            WechatStateCollector.snapshotRecord("d1", fileName, rec, true);
                            Field f = rec.getClass().getField(durationField);
                            int cur = f.getInt(rec);
                            int expected = want.intValue();
                            if (cur != expected) {
                                f.setInt(rec, expected);
                                LogX.i("时长读取点补写: " + fileName + " " + cur + "ms -> "
                                        + expected + "ms（修复重发 0 秒）");
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
                LogX.i("已 hook voiceinfo 读取点: " + finishCls.getName() + "." + m.getName()
                        + "（时长字段 " + durationField + " 补写）");
                break;
            }
        } catch (Throwable t) {
            LogX.w("voiceinfo 读取点 hook 失败（不影响发送）: " + t);
        }
    }

    /**
     * hook finishRecord 本体抓宿主真实实参（真值，前 10 次）：用户正常录音发语音时
     * 第 3 参（消息状态初始化值）等参数的语义就是 ground truth——反汇编实证
     * e1.e(createMsgInfo) 里 MsgInfo.s1(状态) 直接来自该参，我们传 0 的语义是否正确
     * 靠这条对照确认。
     */
    private void hookFinishRecordTruth() {
        if (finishCls == null || finishM == null) {
            return;
        }
        final int[] left = {10};
        try {
            XposedBridge.hookAllMethods(finishCls, finishM.getName(), new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (left[0] <= 0) {
                        return;
                    }
                    left[0]--;
                    LogX.i("捕获 finishRecord 实参真值(剩余" + left[0] + "): "
                            + finishCls.getSimpleName() + "." + finishM.getName()
                            + " 参数=" + Arrays.toString(param.args)
                            + "（宿主正常录音时第 3 参即消息状态真值）");
                }
            });
            LogX.i("已 hook finishRecord 实参真值捕获（" + finishCls.getName()
                    + "." + finishM.getName() + "）");
        } catch (Throwable t) {
            LogX.w("finishRecord 真值 hook 失败（不影响发送）: " + t);
        }
    }

    private static void report(Stage stage, String name, int percent, String detail) {
        if (stage != null) {
            stage.on(name, Math.max(0, Math.min(100, percent)), detail);
        }
    }

    /**
     * 时长字段声明上限：微信 8.0.80(3202) 实测 ≤60000（1.0.80 实证声明 191340ms
     * 时首传、重发均失败）。SILK 文件不裁剪，按帧仍可播完整内容；首传失败另有
     * 原因（cap=60000 时重发可成功）。配置 send.durationCapMs=0 仅供对照实验。
     */
    private int durationCapMs() {
        int cap = app != null ? app.send.durationCapMs : 0;
        return cap > 0 ? cap : Integer.MAX_VALUE;
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs) {
        return send(session, sourceAudio, silkFile, durationMs, null);
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs,
                       Stage stage) {
        if (session == null || !session.isReady()) {
            return Result.fail("当前会话未识别（talker 为空）");
        }
        if (silkFile == null || !silkFile.isFile() || silkFile.length() <= 0) {
            return Result.fail("SILK 文件不存在或为空");
        }
        resolve();
        if (initError != null) {
            return Result.fail(initError);
        }

        // 1.0.88 长语音分段：微信 silk_inject 直发对单文件首次上传有体积闸门
        // （305KB 首发成功、745KB 首传失败需二次点击；FunBox 1.1MB 是 Zygisk+真实
        // 录音链路，与我们直接 doScene 的链路不同，抄不来）。
        // 所以长语音按帧切成多段，每段 ≈60s×32kbps÷8=240KB，各走一次完整发送链，
        // 成为独立语音气泡 —— 内容完整、每段都能首发成功、音质保持 32kbps。
        int segMs = app != null ? app.send.voiceSegmentMs : 0;
        long realMs = SilkUtil.durationMs(silkFile);
        if (segMs > 0 && realMs > (long) segMs + 1000L) {
            return sendSegmented(session, silkFile, realMs, segMs, stage);
        }

        // 微信 <1s 发不出去、社区实测 <3s 也常失败：下限 2000ms；上限按 send.durationCapMs
        // （微信宿主默认 60000；0=按真实时长声明仅用于对照实验，见 durationCapMs() 注释）
        final int duration = Math.max(2000, Math.min(durationCapMs(), durationMs));
        final Stage cb = stage;
        Result result = MainThread.run(new MainThread.Body<Result>() {
            @Override
            public Result run() {
                return doSend(session, silkFile, duration, cb);
            }
        }, 20000L);
        return result != null ? result : Result.fail("发送超时（宿主主线程无响应）");
    }

    /** 长语音按帧分段发送：每段一个 SILK 文件、独立 fileName、独立语音气泡 */
    private Result sendSegmented(final ChatSession session, File silkFile, long realMs,
                                 int segMs, final Stage stage) {
        java.util.List<File> parts;
        try {
            parts = SilkUtil.split(silkFile, segMs, silkFile.getParentFile());
        } catch (Throwable t) {
            return Result.fail("SILK 分段失败: " + rootCause(t).getMessage());
        }
        if (parts == null || parts.isEmpty()) {
            return Result.fail("SILK 分段失败：无有效帧（" + realMs + "ms / "
                    + silkFile.length() + "B）");
        }
        final int total = parts.size();
        LogX.i("诊断 长语音分段: 源=" + realMs + "ms " + silkFile.length() + "B -> "
                + total + " 段，每段≤" + segMs + "ms（各走独立发送链，目标首发成功）");
        int okCount = 0;
        String firstError = null;
        for (int i = 0; i < total; i++) {
            final File part = parts.get(i);
            final int segIndex = i + 1;
            long partMs = SilkUtil.durationMs(part);
            final int segDuration = Math.max(2000, Math.min(durationCapMs(),
                    partMs > 0 ? (int) partMs : segMs));
            report(stage, "发送分段 " + segIndex + "/" + total,
                    (i * 100) / total, (segDuration / 1000) + "s / " + (part.length() / 1024) + "KB");
            LogX.i("诊断 发送第 " + segIndex + "/" + total + " 段: " + part.length()
                    + "B 时长=" + segDuration + "ms");
            Result r = MainThread.run(new MainThread.Body<Result>() {
                @Override
                public Result run() {
                    return doSend(session, part, segDuration, null);
                }
            }, 20000L);
            //noinspection ResultOfMethodCallIgnored
            part.delete();
            if (r != null && r.ok) {
                okCount++;
            } else if (firstError == null) {
                firstError = r == null ? "超时" : r.message;
            }
            // 段间给宿主队列一点消化时间，避免连续投递被合并/丢弃
            if (i < total - 1) {
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        if (okCount == total) {
            return Result.ok("已分 " + total + " 段发送（完整 " + (realMs / 1000.0) + "s）");
        }
        return Result.fail("分段发送 " + okCount + "/" + total + " 段成功，首个失败: " + firstError);
    }

    // ---------------- 解析 ----------------

    private synchronized void resolve() {
        if (initError != null) {
            return;
        }
        if (startM != null && pathM != null && finishM != null && uploadCtors.size() > 0) {
            return;
        }
        ClassLoader cl = HostEnv.cl();
        JSONObject startStep = JsonUtil.obj(steps, "startRecord");
        JSONObject pathStep = JsonUtil.obj(steps, "getFullPath");
        JSONObject finishStep = JsonUtil.obj(steps, "finishRecord");
        JSONObject uploadStep = JsonUtil.obj(steps, "uploadScene");
        JSONObject dispatchStep = JsonUtil.obj(steps, "dispatch");

        // ---- 候选池：配置类名 + 运行时学到的宿主类 + dex 名字扫描 ----
        List<Class<?>> pool = new ArrayList<>();
        addIfNotNull(pool, classOf(cl, startStep));

        // ---- 配置类名失效时：用 DexResolver 扫 dex 自动定位（混淆名各版本全变）----
        // 这一步只在配置没命中时跑，且结果带指纹缓存，正常使用零开销
        if (pool.isEmpty() || findStart(pool.get(0), methodNames(startStep, "h", "startRecord")) == null) {
            DexResolver.Link hint = DexResolver.obtain();
            if (hint != null && hint.complete()) {
                LogX.i("DexResolver 自动定位成功: " + hint);
                addIfNotNull(pool, classOf(cl, "class", hint.startClass));
                mergeStep(startStep, hint.startClass, hint.startMethod);
                mergeStep(pathStep, hint.pathClass, hint.pathMethod);
                mergeStep(finishStep, hint.finishClass, hint.finishMethod);
                mergeStep(uploadStep, hint.uploadClass, null);
                mergeStep(dispatchStep, hint.queueClass, hint.queueMethod);
            }
        }
        for (String learned : VoiceChainDiscovery.learnedClasses()) {
            try {
                addIfNotNull(pool, Class.forName(learned, false, cl));
            } catch (Throwable ignored) {
            }
        }
        pool.addAll(scanClasses(cl, "VoiceMgr", "VoiceLogic", "VoiceMgrImpl"));

        // ---- startRecord：按签名挑出能用的 ----
        startM = null;
        startCls = null;
        for (Class<?> c : pool) {
            startM = findStart(c, methodNames(startStep, "startRecord"));
            if (startM == null) {
                // 类名扫出来的类方法名可能被混淆：退而求其次按签名找 (String,String)->String
                startM = findStartFuzzy(c);
                if (startM != null) {
                    LogX.i("startRecord 用模糊签名匹配: " + c.getName() + "." + startM.getName());
                }
            }
            if (startM != null) {
                startCls = c;
                break;
            }
        }
        if (startCls == null) {
            initError = "startRecord 类未找到（配置类名、学习链路、dex 扫描均未命中）。"
                    + "先手动长按发一条真实语音让模块学习本版本链路，或把 apps.*.send.strategy 改成 record_replace";
            return;
        }

        // ---- getFullPath / finishRecord：优先 startCls，不行就在候选池里继续找 ----
        List<Class<?>> fullPool = new ArrayList<>(pool);
        if (!fullPool.contains(startCls)) {
            fullPool.add(0, startCls);
        }

        pathCls = classOf(cl, pathStep);
        pathM = null;
        if (pathCls != null) {
            pathM = findPath(pathCls, methodNames(pathStep, "getAmrFullPath", "getFullPath"));
        }
        // 只有「配置里没指定类名」时才允许去候选池按签名兜底。
        // 指定了类名却找不到方法，说明类和配置不匹配，硬兜底会匹配到别的方法
        // （8.0.80 曾经在这里把 getFullPath 兜底成了 startRecord 的 h）。
        if (pathM == null && JsonUtil.str(pathStep, "class", "").isEmpty()) {
            for (Class<?> c : fullPool) {
                pathM = findPath(c, methodNames(pathStep, "getAmrFullPath", "getFullPath"));
                if (pathM != null) {
                    pathCls = c;
                    break;
                }
            }
        }
        if (pathM == null) {
            initError = startCls.getName() + " 及候选池里都没找到 getFullPath(String,boolean)";
            return;
        }

        finishCls = classOf(cl, finishStep);
        finishM = null;
        if (finishCls != null) {
            finishM = findFinish(finishCls, methodNames(finishStep, "finishRecord"));
        }
        if (finishM == null) {
            for (Class<?> c : fullPool) {
                finishM = findFinish(c, methodNames(finishStep, "finishRecord"));
                if (finishM == null) {
                    finishM = findFinish(c, new ArrayList<String>());
                }
                if (finishM != null) {
                    finishCls = c;
                    break;
                }
            }
        }
        if (finishM == null) {
            initError = startCls.getName() + " 及候选池里都没找到 finishRecord(String,int,int,...)->boolean";
            return;
        }

        uploadCls = classOf(cl, uploadStep);
        if (uploadCls == null) {
            for (Class<?> c : scanClasses(cl, "NetSceneUploadVoice")) {
                uploadCls = c;
                break;
            }
        }
        if (uploadCls == null) {
            initError = "uploadScene 类未找到（配置的类名 + 扫描 NetSceneUploadVoice 均未命中）";
            return;
        }
        buildCtorSpecs(uploadCls, uploadStep);
        if (uploadCtors.isEmpty()) {
            initError = uploadCls.getName() + " 没有可用构造器";
            return;
        }

        queueCls = classOf(cl, dispatchStep);
        if (queueCls == null) {
            for (Class<?> c : scanClasses(cl, "NetSceneQueue")) {
                queueCls = c;
                break;
            }
        }
        if (queueCls == null) {
            initError = "dispatch 类未找到（配置的类名 + 扫描 NetSceneQueue 均未命中）";
            return;
        }
        // 1.0.94 回归基线：优先 doScene(scene, sync) 两参数投递——1.0.85 实证首发
        // 成功的组合（配合 w81.o(String,int) 构造器）。1.0.90 的"单参数原生路径优先"
        // 实测消息转圈，降为找不到两参数时的回退。
        queueM = findQueueMethod(queueCls, methodNames(dispatchStep, "doScene", "b", "a"), 2);
        if (queueM == null) {
            queueM = findQueueMethod(queueCls, new ArrayList<String>(), 2);
        }
        if (queueM == null) {
            queueM = findQueueMethod(queueCls, methodNames(dispatchStep, "g"), 1);
        }
        if (queueM == null) {
            queueM = findQueueMethod(queueCls, new ArrayList<String>(), 1);
        }
        if (queueM == null) {
            initError = queueCls.getName() + " 里没找到 doScene(scene,sync) 或 g(scene)";
            return;
        }
        // 单参数 g(scene) 必须能接收我们构造的 scene 对象，否则换回两参数 doScene。
        // （s1 类里可能有别的同名单参数方法，命中错的参数类型会在 invoke 时抛异常）
        if (queueM.getParameterTypes().length == 1) {
            Class<?> sceneParam = queueM.getParameterTypes()[0];
            if (!sceneParam.isAssignableFrom(uploadCls)) {
                LogX.w("g() 参数类型 " + sceneParam.getName() + " 不接受 " + uploadCls.getName()
                        + "，回退两参数 doScene");
                queueM = findQueueMethod(queueCls, methodNames(dispatchStep, "doScene", "b", "a"), 2);
                if (queueM == null) {
                    queueM = findQueueMethod(queueCls, new ArrayList<String>(), 2);
                }
                if (queueM == null) {
                    initError = queueCls.getName() + " 里没有可用的 scene 投递方法";
                    return;
                }
            }
        }
        LogX.i("SILK 直发链路就绪: start=" + startCls.getName() + "." + startM.getName()
                + ", path=" + pathM.getName()
                + ", finish=" + finishM.getName()
                + ", upload=" + uploadCls.getSimpleName()
                + ", queue=" + queueCls.getSimpleName() + "." + queueM.getName());
    }

    /** 按类名取 Class（仅一个候选，失败返回 null） */
    private static Class<?> classOf(ClassLoader cl, String ignored, String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 把 DexResolver 的结果写进步骤配置（只改内存里的 JSONObject，不落盘）。
     * 命名保持一致：class / method / classCandidates / methodCandidates
     */
    private static void mergeStep(JSONObject step, String cls, String method) {
        if (step == null) {
            return;
        }
        try {
            if (cls != null && !cls.isEmpty()) {
                step.put("class", cls);
                JSONArray cands = new JSONArray();
                cands.put(cls);
                step.put("classCandidates", cands);
            }
            if (method != null && !method.isEmpty()) {
                step.put("method", method);
                JSONArray names = new JSONArray();
                names.put(method);
                step.put("methodCandidates", names);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void addIfNotNull(List<Class<?>> pool, Class<?> c) {
        if (c != null) {
            pool.add(c);
        }
    }

    /**
     * 扫描宿主 APK 的 dex，返回类名包含任一模式的已加载类（按名字排序，最多 80 个）。
     * 宿主升级后类名变了时兜底 —— WeChat 的 VoiceMgr / NetSceneUploadVoice /
     * NetSceneQueue 这些核心类名在绝大多数版本里都保留了可读名字。
     */
    private List<Class<?>> scanClasses(ClassLoader cl, String... patterns) {
        List<Class<?>> out = new ArrayList<>();
        if (patterns == null || patterns.length == 0) {
            return out;
        }
        String apk = null;
        try {
            if (HostEnv.app() != null) {
                apk = HostEnv.app().getApplicationInfo().sourceDir;
            }
        } catch (Throwable ignored) {
        }
        if (apk == null || !new File(apk).isFile()) {
            return out;
        }
        List<String> names = new ArrayList<>();
        DexFile dex = null;
        try {
            dex = new DexFile(apk);
            java.util.Enumeration<String> entries = dex.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement();
                for (String p : patterns) {
                    if (name.contains(p)) {
                        names.add(name);
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            LogX.w("扫描宿主 dex 失败: " + apk, t);
            return out;
        } finally {
            if (dex != null) {
                try {
                    dex.close();
                } catch (Throwable ignored) {
                }
            }
        }
        Collections.sort(names);
        int budget = 80;
        for (String name : names) {
            if (budget-- <= 0) {
                break;
            }
            try {
                out.add(Class.forName(name, false, cl));
            } catch (Throwable ignored) {
            }
        }
        if (!names.isEmpty()) {
            LogX.i("类名扫描: 命中 " + names.size() + " 个候选, 模式=" + Arrays.toString(patterns));
        }
        return out;
    }

    private Class<?> classOf(ClassLoader cl, JSONObject step) {
        List<String> names = new ArrayList<>();
        String primary = JsonUtil.str(step, "class", "");
        if (!primary.isEmpty()) {
            names.add(primary);
        }
        names.addAll(JsonUtil.strList(step, "classCandidates"));
        for (String name : names) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private List<String> methodNames(JSONObject step, String... defaults) {
        List<String> names = new ArrayList<>();
        String primary = JsonUtil.str(step, "method", "");
        if (!primary.isEmpty()) {
            names.add(primary);
        }
        names.addAll(JsonUtil.strList(step, "methodCandidates"));
        if (names.isEmpty()) {
            Collections.addAll(names, defaults);
        }
        return names;
    }

    private static List<Method> allMethods(Class<?> cls) {
        List<Method> out = new ArrayList<>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Collections.addAll(out, c.getDeclaredMethods());
        }
        return out;
    }

    private Method findStart(Class<?> cls, List<String> names) {
        for (Method m : allMethods(cls)) {
            if (!names.isEmpty() && !names.contains(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == String.class && p.length == 2
                    && p[0] == String.class && p[1] == String.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    /** 类名扫出来但方法名混淆时：按 (String,String)->String 签名找 */
    private Method findStartFuzzy(Class<?> cls) {
        for (Method m : allMethods(cls)) {
            if (Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == String.class && p.length == 2
                    && p[0] == String.class && p[1] == String.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    /**
     * 找 getAmrFullPath。
     *
     * 返回值必须是 String（路径），参数形态各版本不同：
     *   8.0.80(3202) 实测:  s(String talker, String fileName, int) -> String
     *   老版本:             getAmrFullPath(String fileName, boolean)
     *                       getFullPath(String key, String fileName, boolean)
     * 所以这里不能写死参数个数 —— 只要「返回 String 且含至少一个 String 参数」就收，
     * 优先静态方法（静态无需实例，最稳）。
     */
    private Method findPath(Class<?> cls, List<String> names) {
        Method staticHit = null;
        Method instanceHit = null;
        for (Method m : allMethods(cls)) {
            if (!names.isEmpty() && !names.contains(m.getName())) {
                continue;
            }
            if (m.getReturnType() != String.class) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length < 1 || p.length > 4) {
                continue;
            }
            // 必须至少有一个 String 参数（文件名/路径），排除 int 之类的重载
            boolean hasString = false;
            for (Class<?> t : p) {
                if (t == String.class) {
                    hasString = true;
                    break;
                }
            }
            if (!hasString) {
                continue;
            }
            m.setAccessible(true);
            if (Modifier.isStatic(m.getModifiers())) {
                if (staticHit == null) {
                    staticHit = m;
                }
            } else if (instanceHit == null) {
                instanceHit = m;
            }
        }
        return staticHit != null ? staticHit : instanceHit;
    }

    /**
     * 按签名 + 接口文件 args 模板构造 getFullPath 的实参。
     *
     * 若接口文件给了 args，则逐个按 $占位符解析（$talker/$fileName/$prefix/$durationMs 或字面量）；
     * 没给就按签名猜：String -> 路径相关的第一个 String 用 fileName，其余用 talker；
     * boolean/int -> 用 true / 0。
     */
    private Object[] buildPathArgs(Class<?>[] types, JSONObject step, ChatSession session,
                                   String fileName) {
        return buildCallArgs(types, step, session, fileName, 0);
    }

    /**
     * 按签名 + 接口文件 args 模板构造实参。
     * 支持占位符 $talker / $fileName / $prefix / $durationMs / $path 和字面量（含 null）。
     */
    private Object[] buildCallArgs(Class<?>[] types, JSONObject step, ChatSession session,
                                   String fileName, int durationMs) {
        return buildCallArgs(types, step, session, fileName, durationMs, null);
    }

    /** storageRef: 传给 VFS 方法的存储类型常量（pw5.x.j），由调用方按配置读取 */
    private Object[] buildCallArgs(Class<?>[] types, JSONObject step, ChatSession session,
                                   String fileName, int durationMs, Object storageRef) {
        JSONArray template = step == null ? null : step.optJSONArray("args");
        Object[] out = new Object[types.length];
        for (int i = 0; i < types.length; i++) {
            Object value = null;
            boolean covered = false;
            if (template != null && i < template.length()) {
                covered = true;   // 模板配了这一位：显式 null 也算「已覆盖」，不能进猜值分支
                Object raw = template.opt(i);
                if (raw == JSONObject.NULL) {
                    raw = null;
                }
                if (raw instanceof String) {
                    String t = (String) raw;
                    if ("$talker".equals(t)) {
                        value = session.talker;
                    } else if ("$fileName".equals(t)) {
                        value = fileName;
                    } else if ("$prefix".equals(t)) {
                        value = app.send.prefix == null || app.send.prefix.isEmpty() ? "silk_" : app.send.prefix;
                    } else if ("$storage".equals(t)) {
                        value = storageRef;
                    } else if ("$durationMs".equals(t)) {
                        value = durationMs;
                    } else if ("$finishRecordScene".equals(t)) {
                        // scene A/B：默认 0（已验证链路），QA 可在接口文件改 1 做真机对照
                        value = app.send.finishRecordScene;
                    } else if ("$scene".equals(t)) {
                        value = app.send.scene;
                    } else {
                        value = t;   // 字面量
                    }
                } else if (raw != null) {
                    value = raw;     // 数字 / 布尔字面量
                }
            }
            if (value == null && !covered) {
                // 没有模板：按类型猜
                Class<?> t = types[i];
                if (t == String.class) {
                    // 第一个 String 参数给文件名，第二个给 talker
                    boolean nameTaken = false;
                    for (int k = 0; k < i; k++) {
                        if (types[k] == String.class) {
                            nameTaken = true;
                            break;
                        }
                    }
                    value = nameTaken ? session.talker : fileName;
                } else if (t == boolean.class || t == Boolean.class) {
                    value = Boolean.TRUE;
                } else if (t == int.class || t == Integer.class) {
                    value = 0;
                } else if (!t.isPrimitive()) {
                    // 对象类型猜不出就传 null（宿主自己 new），不能报错
                    value = null;
                } else {
                    return null;
                }
            }
            // null 给对象类型是合法的（例如 msgInfo 传 null，宿主自己 new）；基础类型取默认值
            if (value == null) {
                if (types[i].isPrimitive()) {
                    out[i] = defaultValue(types[i]);
                } else {
                    out[i] = null;
                }
                continue;
            }
            // 类型不匹配就放弃，交给上层报错
            out[i] = coerce(value, types[i]);
            if (out[i] == null && !(types[i] == String.class && value == null)) {
                return null;
            }
        }
        return out;
    }

    private Method findFinish(Class<?> cls, List<String> names) {
        for (Method m : allMethods(cls)) {
            if (!names.isEmpty() && !names.contains(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() != boolean.class && m.getReturnType() != Boolean.class) {
                continue;
            }
            if (p.length < 3 || p.length > 5 || p[0] != String.class || !isInt(p[1]) || !isInt(p[2])) {
                continue;
            }
            if (p.length >= 4 && !p[3].getName().startsWith("com.tencent.mm.storage.")) {
                continue;
            }
            m.setAccessible(true);
            return m;
        }
        return null;
    }

    /**
     * 找 NetSceneQueue.doScene(scene, syncScene)。
     *
     * 各版本返回值不同：老版本 boolean，8.0.80(3202) 实测是 int
     * （doScene(com.tencent.mm.network.s, com.tencent.mm.modelbase.u0) -> int）。
     * 所以只校验「两个参数 + 第二个是 int」，返回值 boolean/int 都接受。
     */
    private Method findQueueMethod(Class<?> cls, List<String> names) {
        return findQueueMethod(cls, names, 2);
    }

    /**
     * 1.0.90：微信自己发语音走的是 s1.g(scene) —— 单参数方法（见 dex dump
     * w81/o 构造处 invoke-virtual s1.g:(modelbase.n1)Z）。首次投递我们却走
     * doScene(scene, sync) 两参数方法，这是「首次失败、点红色感叹号重发成功」
     * 的实例差异。wantParams=1 时优先找 s1.g 这类单参数投递方法。
     */
    private Method findQueueMethod(Class<?> cls, List<String> names, int wantParams) {
        for (Method m : allMethods(cls)) {
            if (!names.isEmpty() && !names.contains(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length != wantParams || p[0].isPrimitive()) {
                continue;
            }
            Class<?> ret = m.getReturnType();
            boolean ok = ret == boolean.class || ret == Boolean.class
                    || ret == int.class || ret == Integer.class
                    || ret == void.class;
            if (!ok) {
                continue;
            }
            m.setAccessible(true);
            return m;
        }
        return null;
    }

    private void buildCtorSpecs(Class<?> cls, JSONObject step) {
        uploadCtors.clear();
        JSONArray configs = step == null ? null : step.optJSONArray("ctors");
        if (configs != null) {
            for (int i = 0; i < configs.length(); i++) {
                JSONObject c = configs.optJSONObject(i);
                if (c == null) {
                    continue;
                }
                List<String> typeNames = JsonUtil.strList(c, "paramTypes");
                if (typeNames.isEmpty()) {
                    continue;
                }
                try {
                    Class<?>[] types = new Class<?>[typeNames.size()];
                    for (int t = 0; t < typeNames.size(); t++) {
                        types[t] = typeOf(typeNames.get(t));
                    }
                    Constructor<?> ctor = cls.getDeclaredConstructor(types);
                    ctor.setAccessible(true);
                    uploadCtors.add(new CtorSpec(ctor, c.optJSONArray("args")));
                } catch (Throwable t) {
                    LogX.w("uploadScene 构造器不匹配: " + typeNames + " -> " + t);
                }
            }
        }
        if (uploadCtors.isEmpty()) {
            for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                Class<?>[] p = ctor.getParameterTypes();
                if (p.length > 0 && p[0] == String.class) {
                    ctor.setAccessible(true);
                    uploadCtors.add(new CtorSpec(ctor, null));
                }
            }
        }
    }

    // ---------------- 执行 ----------------

    private Result doSend(ChatSession session, File silkFile, int durationMs, Stage stage) {
        // 1.0.75 全状态采集：doSend 全程开注入窗口（finally 关闭），期间宿主
        // e1/d1/f9 的状态写入都会被打 [inject] 标签，与正常录音轨迹逐字段 diff
        WechatStateCollector.markInject(true);
        try {
            Map<String, Object> ctx = new HashMap<>();
            ctx.put("talker", session.talker);
            ctx.put("durationMs", durationMs);
            ctx.put("prefix", app.send.prefix == null || app.send.prefix.isEmpty() ? "silk_" : app.send.prefix);
            ctx.put("context", HostEnv.app());
            ctx.put("self", "");
            ctx.put("scene", app.send.scene);

            JSONObject startStep = JsonUtil.obj(steps, "startRecord");
            Object startTarget = Modifier.isStatic(startM.getModifiers()) ? null : instanceOf(startCls, startStep);
            if (startTarget == null && !Modifier.isStatic(startM.getModifiers())) {
                return Result.fail("startRecord 需要实例，但拿不到 " + startCls.getSimpleName());
            }
            report(stage, "调用 VoiceLogic.startRecord", 10, session.talker);
            logChainState("startRecord 调用前", session.talker);
            Object fileNameObj = startM.invoke(startTarget, session.talker, ctx.get("prefix"));
            String fileName = fileNameObj == null ? "" : String.valueOf(fileNameObj).trim();
            if (fileName.isEmpty()) {
                return Result.fail("startRecord 返回空文件名");
            }
            ctx.put("fileName", fileName);
            logChainState("startRecord 返回 " + fileName, session.talker);
            // 1.0.82 回归修复：移除 syncVoiceRecordDuration（强制写 d1.l）——能发送的
            // 1.0.72 没有这一步，startRecord 后直接 finishRecord（时长只在第二参传递）。
            // 1.0.80/1.0.81 实证这个写回无法让首传成功，反而是与 1.0.72 的多余差异。
            // 保留 rememberSentDuration（纯内存记录，不影响宿主对象）。
            rememberSentDuration(fileName, durationMs);

            JSONObject pathStep = JsonUtil.obj(steps, "getFullPath");
            Class<?>[] pathTypes = pathM.getParameterTypes();
            Object pathTarget = Modifier.isStatic(pathM.getModifiers()) ? null : instanceOf(pathCls, pathStep);
            if (pathTarget == null && !Modifier.isStatic(pathM.getModifiers())) {
                return Result.fail("getFullPath 需要实例，但拿不到 " + pathCls.getSimpleName());
            }
            report(stage, "获取语音文件路径", 30, fileName);
            // 参数按接口文件里的 args 模板构造（$talker/$fileName/...），
            // 这样 s(String,String,int) 和 getAmrFullPath(String,boolean) 都能跑，
            // 不用在代码里写死参数个数
            // VFS 方法需要一个「存储类型」常量参数（pw5.x 的静态字段），从配置读
            Object storageRef = null;
            String storageType = JsonUtil.str(pathStep, "storageType", "");
            String storageField = JsonUtil.str(pathStep, "storageField", "");
            if (!storageType.isEmpty() && !storageField.isEmpty()) {
                storageRef = readStaticField(storageType, storageField);
            }
            Object[] pathArgs = buildCallArgs(pathTypes, pathStep, session, fileName, 0, storageRef);
            if (pathArgs == null) {
                return Result.fail("getFullPath 参数无法构造（签名 "
                        + Arrays.toString(pathTypes) + "），请在接口文件 steps.getFullPath.args 里补参数");
            }
            Object pathResult = pathM.invoke(pathTarget, pathArgs);
            String targetPath = pathResult == null ? "" : String.valueOf(pathResult);
            LogX.i("诊断 getFullPath: " + pathCls.getSimpleName() + "." + pathM.getName()
                    + " 参数=" + Arrays.toString(pathArgs)
                    + " 返回=" + pathResult
                    + " | startRecord 返回文件名=" + fileName);
            if (targetPath.isEmpty()) {
                String guess = guessVoicePath(fileName);
                LogX.w("getFullPath 返回空，按语音目录查找: " + guess);
                if (guess == null) {
                    return Result.fail("getFullPath 返回空路径（方法 " + pathM.getName()
                            + " 参数 " + Arrays.toString(pathArgs) + "）");
                }
                targetPath = guess;
            }
            File dst = new File(targetPath);
            report(stage, "写入语音目录", 45, (silkFile.length() / 1024) + " KB");
            // 诊断：把即将写入的 SILK 导出到公共 Download 目录（MediaStore，免权限），
            // adb pull /sdcard/Download/VoiceHook/ 可离线校验帧数/码率/DTX
            try {
                exportSilkForDebug(silkFile);
                LogX.i("诊断 SILK 已导出到 Download/VoiceHook/ 大小=" + silkFile.length()
                        + "B 首字节=" + firstByteHex(silkFile) + " 目标=" + targetPath);
            } catch (Throwable t) {
                LogX.w("导出诊断 SILK 失败", t);
            }
            // 必须走微信自己的 VFS 写文件。
            // 微信 8.0.80 的语音目录是 com.tencent.mm.vfs 维护的虚拟文件系统，
            // 直接用 FileOutputStream 写字节虽然能落盘，但 VFS 的元数据/索引没同步，
            // 表现为「气泡发出来了，点开没声音」—— 这是实测踩到的坑。
            boolean vfsOk = vfsCopy(silkFile, targetPath);
            if (!vfsOk) {
                LogX.w("VFS 拷贝不可用，回退 java.io 写入: " + targetPath);
                copy(silkFile, dst);
            }
            // 关键校验：写完之后目标处的实际大小必须等于源文件大小，
            // 否则播放时读到的是残缺数据（气泡在、声音没）
            try {
                Class<?> vfs = Class.forName("com.tencent.mm.vfs.z6", false, HostEnv.cl());
                for (Method m : vfs.getDeclaredMethods()) {
                    if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != long.class) {
                        continue;
                    }
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 1 && pt[0] == String.class) {
                        m.setAccessible(true);
                        long dstSize = ((Number) m.invoke(null, targetPath)).longValue();
                        LogX.i("语音写入校验: 源=" + silkFile.length() + "B 目标=" + dstSize
                                + "B path=" + targetPath + " 方式=" + (vfsOk ? "VFS" : "java.io"));
                        if (dstSize != silkFile.length()) {
                            LogX.w("目标文件大小与源不一致，宿主播放会失败");
                        }
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }

            // 1.0.92：k() 查 voiceinfo 返回的是新副本，直接改副本无效。这里只记录
            // 注入文件的大小/talker，等 finishRecord 内部走 e1.x(d1) 时由 hook 在
            // 真身上对齐 h/l/x（见 hookNativeSend）。
            rememberSentSize(fileName, silkFile.length());
            rememberSentTalker(fileName, session.talker);

            // 落盘等待挪到 finishRecord 之前：给 VFS/DB 索引稳定时间（默认 0，不再拖慢）
            int settleMs = app != null ? app.send.settleAfterRecordMs : 0;
            if (settleMs > 0) {
                LogX.i("落盘等待 " + settleMs + "ms 后调 finishRecord");
                try {
                    Thread.sleep(settleMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }

            // 参数同样按接口文件的 args 模板构造：8.0.80 是
            // u(talker, durationMs, 0, msgInfo, msgSource)，老版本是 finishRecord(fileName, dur, 0)
            Object[] finishArgs = buildCallArgs(finishM.getParameterTypes(),
                    JsonUtil.obj(steps, "finishRecord"), session, fileName, durationMs);
            if (finishArgs == null) {
                return Result.fail("finishRecord 参数构造失败（签名 "
                        + Arrays.toString(finishM.getParameterTypes()) + "）");
            }
            Object finishTarget = Modifier.isStatic(finishM.getModifiers())
                    ? null : instanceOf(finishCls, JsonUtil.obj(steps, "finishRecord"));
            report(stage, "finishRecord 登记时长", 65,
                    String.format(java.util.Locale.US, "%.1fs", durationMs / 1000f));
            LogX.i("诊断 finishRecord: " + finishCls.getName() + "." + finishM.getName()
                    + " 参数=" + java.util.Arrays.toString(finishArgs));
            Object finishRet = finishM.invoke(finishTarget, finishArgs);
            LogX.i("诊断 finishRecord 返回=" + finishRet
                    + (finishRet instanceof Throwable ? " / " + finishRet : ""));
            if (!Boolean.TRUE.equals(finishRet)) {
                return Result.fail("finishRecord 返回 " + finishRet
                        + "（参数 " + java.util.Arrays.toString(finishArgs) + "）");
            }

            // 1.0.79 回归修复：移除 1.0.76 加入的 commitVoiceUpload(e1.d)。
            // 反汇编 w81.e1.u（finishRecord）实证：它内部已把 d1.a 置为 4197728 并
            // 直接 e1.x(d1) -> n1.H1(fileName,d1) 完成上传登记，无需外部 e1.d。
            // 额外调 e1.d 会把 d1.a 改成 8192、d1.o++ 再触发一次异常上传，导致
            // 真机出现 37 次 e1.d 重传循环且 msgSvrId 始终为 0（红色感叹号）。

            // 1.0.91 核心改动：不再手工构造/投递 NetSceneUploadVoice（除非
            // send.manualDispatch=true 对照实验）。之前每版都在 finishRecord 之后又
            // 手工 new 一个 scene 投进队列——两个 scene 抢同一 fileName，手工那个
            // 不绑定消息对象、回调缺失，正是首传失败（红色感叹号）与消息转圈的根源。
            if (app == null || !app.send.manualDispatch) {
                LogX.i("跳过手工 scene 投递，由 finishRecord 内部 e1.x(d1) 原生上传");
                report(stage, "已交给宿主原生链路发送", 100, "");
                LogX.i("诊断 字段时长=" + durationMs + "ms 文件实际=" + SilkUtil.durationMs(silkFile)
                        + "ms 文件=" + silkFile.length() + "B（微信按帧播放完整内容）");
                LogX.i("语音投递完成: talker=" + session.talker + ", file=" + fileName
                        + ", dur=" + durationMs + "ms, path=" + targetPath);
                return Result.ok("语音已发送（" + (durationMs / 1000.0) + "s）");
            }
            // ---- 以下为手工投递回退路径（send.manualDispatch=true 时才走）----
            ctx.put("path", targetPath);
            report(stage, "构造 NetSceneUploadVoice", 80, "");
            Object scene = buildScene(ctx);
            if (scene == null) {
                return Result.fail("构造 NetSceneUploadVoice 失败");
            }
            ctx.put("scene", scene);

            if (!queueHooked) {
                hookQueue();
            }
            JSONObject dispatchStep = JsonUtil.obj(steps, "dispatch");
            Object queueTarget = Modifier.isStatic(queueM.getModifiers()) ? null : queueInstance;
            if (queueTarget == null && !Modifier.isStatic(queueM.getModifiers())) {
                queueTarget = findQueueInstance();
                if (queueTarget != null) {
                    queueInstance = queueTarget;
                }
            }
            if (queueTarget == null && !Modifier.isStatic(queueM.getModifiers())) {
                return Result.fail("发送队列实例未捕获：请先在聊天里发一条任意消息，再回来点发送");
            }
            report(stage, "提交到发送队列", 92, queueM.getName());
            // 1.0.90：s1.g(scene) 单参数（微信自己发/重发的真实路径）优先；
            // 回退 doScene(scene, sync) 两参数。
            Object[] dispatchArgs;
            if (queueM.getParameterTypes().length == 1) {
                dispatchArgs = new Object[]{scene};
                LogX.i("投递方式: " + queueM.getName() + "(scene) 单参数（微信原生路径）");
            } else {
                dispatchArgs = new Object[2];
                dispatchArgs[0] = scene;
                Class<?> syncType = queueM.getParameterTypes()[1];
                if (syncType == int.class || syncType == Integer.class) {
                    dispatchArgs[1] = 0;
                } else if (syncType == boolean.class || syncType == Boolean.class) {
                    dispatchArgs[1] = Boolean.FALSE;
                } else {
                    dispatchArgs[1] = null;
                }
                LogX.i("投递方式: " + queueM.getName() + "(scene,sync) 两参数（回退路径）");
            }
            Object dispatchRet = queueM.invoke(queueTarget, dispatchArgs);
            // boolean 版本 false=失败；int 版本（8.0.80）返回的是错误码，0 表示已提交
            if (Boolean.FALSE.equals(dispatchRet)) {
                return Result.fail(queueM.getName() + " 返回 false");
            }
            if (dispatchRet instanceof Number && ((Number) dispatchRet).intValue() != 0) {
                LogX.w(queueM.getName() + " 返回非 0 错误码: " + dispatchRet + "（已提交，交给宿主重试）");
            }
            report(stage, "已交给宿主发送", 100, "");
            LogX.i("诊断 字段时长=" + durationMs + "ms 文件实际=" + SilkUtil.durationMs(silkFile)
                    + "ms 文件=" + silkFile.length() + "B（微信按帧播放完整内容）");
            LogX.i("语音已投递: talker=" + session.talker + ", file=" + fileName
                    + ", dur=" + durationMs + "ms, path=" + targetPath);
            return Result.ok("语音已发送（" + (durationMs / 1000.0) + "s）");
        } catch (Throwable t) {
            Throwable root = rootCause(t);
            LogX.w("SILK 直发失败", root);
            String msg = root.getMessage();
            return Result.fail(root.getClass().getSimpleName() + (msg == null ? "" : ": " + msg));
        } finally {
            WechatStateCollector.markInject(false);
        }
    }

    /**
     * 补调 e1.d(文件名)——微信自己的「提交/触发上传」入口。
     *
     * <p>1.0.75 全状态 diff 决定性证据：正常录音轨迹在 finishRecord(e1.u) 之后
     * 必调 {@code e1.d(fileName)}（单参 String，[e1-trace][normal] #25 实证），
     * 该调用之后才出现上传 NetScene/状态翻转。我们此前从未调用 → 消息停在
     * 「待上传」→ 首传红色感叹号；手动重发 = 替微信补上这一步。
     *
     * <p>调用前先按正常样本补齐 d1 记录字段（h=文件大小 / l=时长 / x=talker /
     * i=状态3，缺省才写、不覆盖微信已写的），调用后再 dump 一次验证。
     */
    private void commitVoiceUpload(String fileName, String talker, File dst, int durationMs) {
        if (finishCls == null) {
            return;
        }
        try {
            // e1.d 之前：取 d1 记录，缺的字段补齐（与正常流程 d1.h/i/l/x 对齐）
            patchRecordBeforeCommit(fileName, talker, dst, durationMs);
            Method commit = findCommitMethod();
            if (commit == null) {
                LogX.w("e1 提交方法未找到（无单 String 参名为 d 的方法）——"
                        + "上传触发回退到队列 dispatch 兜底");
                return;
            }
            Object target = Modifier.isStatic(commit.getModifiers())
                    ? null : instanceOf(finishCls, JsonUtil.obj(steps, "finishRecord"));
            if (target == null && !Modifier.isStatic(commit.getModifiers())) {
                LogX.w("e1.d 需要实例但拿不到 VoiceLogic 单例，跳过提交调用");
                return;
            }
            commit.setAccessible(true);
            Object ret = commit.invoke(target, fileName);
            LogX.i("e1." + commit.getName() + "(提交上传) 调用完成: " + ret
                    + "（成功标志：随后出现 [上传场景创建][inject] / f9.s1 状态翻转）");
            dumpRecordFields("afterCommit", fileName);
        } catch (Throwable t) {
            Throwable root = rootCause(t);
            LogX.w("e1.d 提交上传失败（消息可能停在待上传，队列 dispatch/手动重发兜底）: "
                    + root.getClass().getSimpleName() + ": " + root.getMessage());
            WechatStateCollector.dumpCauseChain("e1.d 提交", t);
        }
    }

    /** 定位 e1.d：单参 String 名为 d 优先；其次 CharSequence/Object 单参同名 */
    private Method findCommitMethod() {
        Method fallback = null;
        for (Method m : finishCls.getDeclaredMethods()) {
            if (!"d".equals(m.getName()) || m.getParameterTypes().length != 1) {
                continue;
            }
            Class<?> p = m.getParameterTypes()[0];
            if (p == String.class) {
                return m;
            }
            if (p == CharSequence.class || p == Object.class) {
                fallback = m;
            }
        }
        return fallback;
    }

    /**
     * e1.d 之前把 d1 记录补到与正常样本一致：h=文件大小、l=时长(ms)、x=talker、
     * i=状态(正常样本读取点为 3)。只在字段还是默认值时写，不覆盖微信已写的。
     */
    private void patchRecordBeforeCommit(String fileName, String talker, File dst,
                                         int durationMs) {
        try {
            Object rec = fetchRecord(fileName);
            if (rec == null) {
                LogX.w("e1.d 前 d1 记录取不到（getter 无返回），字段补齐跳过");
                return;
            }
            dumpRecordFields("beforeCommit", fileName);
            setFieldIfDefault(rec, "h", (int) Math.min(dst.length(), Integer.MAX_VALUE));
            setFieldIfDefault(rec, "l", durationMs);
            setFieldIfDefault(rec, "x", talker);
            setFieldIfDefault(rec, "i", 3);
        } catch (Throwable t) {
            LogX.w("d1 字段补齐失败（不影响提交调用）: " + t);
        }
    }

    /** 经 voiceinfo getter（e1.k）拿 d1 记录；拿不到返回 null */
    private Object fetchRecord(String fileName) {
        JSONObject vr = JsonUtil.obj(steps, "voiceRecord");
        String getter = JsonUtil.str(vr, "getterMethod", "k");
        for (Method m : finishCls.getDeclaredMethods()) {
            if (!getter.equals(m.getName()) || m.getParameterTypes().length != 1
                    || m.getParameterTypes()[0] != String.class
                    || m.getReturnType() == void.class || Modifier.isPrivate(m.getModifiers())) {
                continue;
            }
            Object t = Modifier.isStatic(m.getModifiers())
                    ? null : instanceOf(finishCls, JsonUtil.obj(steps, "finishRecord"));
            if (t == null && !Modifier.isStatic(m.getModifiers())) {
                return null;
            }
            m.setAccessible(true);
            try {
                return m.invoke(t, fileName);
            } catch (Throwable t2) {
                return null;
            }
        }
        return null;
    }

    /** 字段为默认值（null/0/空串）时才写入——不覆盖微信自己已写的值 */
    private static void setFieldIfDefault(Object rec, String fieldName, Object value) {
        try {
            Field f = rec.getClass().getField(fieldName);
            Object cur = f.get(rec);
            boolean empty = cur == null
                    || (cur instanceof Number && ((Number) cur).longValue() == 0L)
                    || (cur instanceof String && ((String) cur).isEmpty());
            if (!empty) {
                return;
            }
            f.set(rec, value);
            LogX.i("d1 字段补齐: " + fieldName + "=" + value
                    + "（对齐正常样本，e1.d 提交前）");
        } catch (Throwable t) {
            LogX.w("d1 字段补齐失败 " + fieldName + "（字段可能不存在）: " + t);
        }
    }

    /** d1 记录全字段一行 dump（e1.d 调用前后对照验证用） */
    private void dumpRecordFields(String tag, String fileName) {
        try {
            Object rec = fetchRecord(fileName);
            if (rec == null) {
                LogX.w("[d1@" + tag + "] 记录取不到: " + fileName);
                return;
            }
            StringBuilder sb = new StringBuilder("[d1@").append(tag).append("] ").append(fileName);
            for (Class<?> c = rec.getClass(); c != null && c != Object.class;
                 c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object v = f.get(rec);
                        String s = String.valueOf(v);
                        sb.append(' ').append(f.getName()).append('=')
                                .append(s.length() > 40 ? s.substring(0, 40) + "…" : s);
                    } catch (Throwable ignored) {
                    }
                }
            }
            LogX.i(sb.toString());
        } catch (Throwable t) {
            LogX.w("[d1@" + tag + "] dump 失败: " + t);
        }
    }

    private Object buildScene(Map<String, Object> ctx) {
        for (CtorSpec spec : uploadCtors) {
            try {
                Class<?>[] types = spec.ctor.getParameterTypes();
                Object[] values = new Object[types.length];
                for (int i = 0; i < types.length; i++) {
                    String template = spec.args == null ? "" : spec.args.optString(i, "");
                    Object value = arg(template, ctx);
                    values[i] = coerce(value, types[i]);
                }
                return spec.ctor.newInstance(values);
            } catch (Throwable t) {
                LogX.d("构造 scene 失败: " + t);
            }
        }
        return null;
    }

    private Object arg(String template, Map<String, Object> ctx) {
        if (template == null || template.isEmpty() || "null".equals(template)) {
            return null;
        }
        if (template.startsWith("$")) {
            return ctx.get(template.substring(1));
        }
        if ("true".equalsIgnoreCase(template)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(template)) {
            return Boolean.FALSE;
        }
        if (template.matches("-?\\d+")) {
            try {
                return Integer.parseInt(template);
            } catch (Throwable ignored) {
            }
        }
        return template;
    }

    /**
     * 兜底：在宿主 filesDir 下的语音目录里按文件名找。
     * 微信语音目录名是内部 hash（voice2/<2位>/<file>），无法离线推算，
     * 所以只能在已有的语音目录里找同名文件。
     */
    /**
     * 用微信 VFS 把 SILK 写到语音目录。反汇编实证（classes12, vfs.z6）：
     *
     * <p>路线 A（首选）：{@code z6.K(String, boolean) -> OutputStream} —— VFS 自己的
     * 输出流，写完 close 即完成 VFS 登记。目标路径来自微信自己的 getFullPath，
     * 一定能被 VFS 解析（写入大小校验用的同类静态方法每次都命中）。
     *
     * <p>路线 B（次选）：{@code z6.d(src, dst, false) -> long}（跨路径复制）——
     * 反汇编发现它要求<b>源路径也必须能被 VFS 解析</b>（c8.a 规范化 → f3.m 挂载解析，
     * d3.a()=false 直接返回 -1）：我们传的源是 java 绝对路径（/data/.../cache/...），
     * 不在 VFS 逻辑路径表里 → 这就是「VFS 写入返回 -1」的根因。
     *
     * <p>两路都失败才回退 java.io（写得上但 VFS 元数据没登记，发送管线可能认为
     * 文件无效而静默中止——首传失败/重发成功嫌疑）。
     *
     * @return true = 已通过 VFS 写入成功
     */
    private boolean vfsCopy(File src, String targetPath) {
        // 1.0.78 根治首传失败：真机日志实证 VFS OutputStream open 目标
        // voice2/84/4f/msg_silk_xxx.amr 抛 ENOENT——getFullPath 返回的二级目录在注入
        // 场景尚未创建（正常录音由宿主 startRecord 建）。此前 copy() 里的 mkdirs()
        // 在 VFS 尝试失败「之后」才跑，文件最终靠 java.io 落盘，VFS 元数据没登记，
        // 首传 msgSvrId=0 红色感叹号、手动重发才成功。这里在 VFS 写入前先补建父目录。
        try {
            File parent = new File(targetPath).getParentFile();
            if (parent != null && !parent.exists()) {
                boolean made = parent.mkdirs();
                LogX.i("VFS 写入前补建父目录: " + parent.getAbsolutePath() + " -> " + made
                        + " exists=" + parent.exists());
            }
        } catch (Throwable t) {
            LogX.w("VFS 写入前补建父目录失败（继续尝试 VFS 写入）: " + t);
        }
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> vfs = Class.forName("com.tencent.mm.vfs.z6", false, cl);
            // 路线 A：VFS OutputStream 直写（目标路径必可解析）
            for (Method m : vfs.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != java.io.OutputStream.class) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 1 && p[0] == String.class) {
                    if (writeViaVfsStream(m, new Object[]{targetPath}, src, targetPath)) {
                        return true;
                    }
                } else if (p.length == 2 && p[0] == String.class && p[1] == boolean.class) {
                    if (writeViaVfsStream(m, new Object[]{targetPath, Boolean.FALSE}, src, targetPath)) {
                        return true;
                    }
                }
            }
            // 路线 B：z6.d 复制（要求源也可被 VFS 解析；我们源是绝对路径大概率 -1，兜底留档）
            for (Method m : vfs.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != long.class) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 3 && p[0] == String.class && p[1] == String.class
                        && p[2] == boolean.class) {
                    m.setAccessible(true);
                    Object r = m.invoke(null, src.getAbsolutePath(), targetPath, Boolean.FALSE);
                    long written = r instanceof Number ? ((Number) r).longValue() : -1L;
                    if (written > 0) {
                        LogX.i("VFS 复制成功: " + written + " 字节 -> " + targetPath);
                        return true;
                    }
                    LogX.w("VFS 复制返回 " + written
                            + "（源为 java 绝对路径不在 VFS 逻辑路径表，反汇编实证会 -1），目标 "
                            + targetPath);
                    return false;
                }
            }
            LogX.w("没找到 com.tencent.mm.vfs.z6 的 OutputStream/复制入口");
        } catch (Throwable t) {
            LogX.w("VFS 拷贝失败", t);
        }
        return false;
    }

    /** 经 VFS OutputStream 写入 src 全部字节，成功返回 true（内部自动 close 落盘+登记） */
    private boolean writeViaVfsStream(Method open, Object[] args, File src, String targetPath) {
        java.io.OutputStream os = null;
        try {
            open.setAccessible(true);
            os = (java.io.OutputStream) open.invoke(null, args);
            if (os == null) {
                LogX.w("VFS OutputStream 为 null（" + open.getName() + "），目标 " + targetPath);
                return false;
            }
            FileInputStream in = new FileInputStream(src);
            try {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                }
                os.flush();
            } finally {
                in.close();
            }
            // 1.0.83 根治首传失败：java.io 路线（1.0.72 唯一路线，能发）copy() 里有
            // out.getFD().sync() 强制 fsync；但 VFS OutputStream 路线只有 flush+close，
            // 数据仍可能滞留在页缓存——紧接着 finishRecord/上传读到不稳定内容 →
            // 首传 msgSvrId=0 红色感叹号；用户几秒后手动重发时文件早已落盘才成功。
            // 这里尽力取 OutputStream 的 FileDescriptor 做 sync，取不到就用 VFS 的
            // 文件大小静态方法做一次读校验，间接促使页缓存刷新。
            syncStream(os);
            os.close();
            LogX.i("VFS OutputStream 写入成功: " + src.length() + " 字节 -> " + targetPath
                    + "（入口 " + open.getName() + "）");
            return true;
        } catch (Throwable t) {
            LogX.w("VFS OutputStream 写入失败（" + open.getName() + "）: " + t);
            // 1.0.75 补刀：cause 全链带栈帧——VFS 拒绝写入的真实原因可能一行就破案
            WechatStateCollector.dumpCauseChain("VFS OutputStream(" + open.getName() + ")", t);
            if (os != null) {
                try {
                    os.close();
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
    }

    /**
     * 尽力对 OutputStream 做 fsync：反射找 getFD()/FileDescriptor.sync()，
     * 兼容 VFS OutputStream 可能包装了底层真实文件流的情况。失败不影响写入结果。
     */
    private static void syncStream(java.io.OutputStream os) {
        try {
            java.io.FileDescriptor fd = null;
            try {
                Method m = os.getClass().getMethod("getFD");
                m.setAccessible(true);
                Object r = m.invoke(os);
                if (r instanceof java.io.FileDescriptor) {
                    fd = (java.io.FileDescriptor) r;
                }
            } catch (Throwable ignored) {
            }
            if (fd == null) {
                // VFS 流可能把 fd 藏在字段里
                java.lang.reflect.Field[] fs = os.getClass().getDeclaredFields();
                for (java.lang.reflect.Field f : fs) {
                    if (java.io.FileDescriptor.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        fd = (java.io.FileDescriptor) f.get(os);
                        if (fd != null) {
                            break;
                        }
                    }
                }
            }
            if (fd != null) {
                fd.sync();
                LogX.i("VFS OutputStream fsync 落盘成功");
            } else {
                LogX.d("VFS OutputStream 无 exposed FileDescriptor，跳过 fsync");
            }
        } catch (Throwable t) {
            LogX.d("VFS OutputStream fsync 跳过: " + t);
        }
    }

    /** 读文件首字节，十六进制（诊断用） */
    private static String firstByteHex(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            int b = in.read();
            return b < 0 ? "EOF" : String.format(java.util.Locale.US, "0x%02X", b);
        } catch (Throwable t) {
            return "?";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private String guessVoicePath(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return null;
        }
        try {
            java.util.LinkedList<File> queue = new java.util.LinkedList<>();
            queue.add(HostEnv.app().getFilesDir());
            int visited = 0;
            while (!queue.isEmpty() && visited < 500) {
                File dir = queue.poll();
                visited++;
                File[] list = dir.listFiles();
                if (list == null) {
                    continue;
                }
                for (File f : list) {
                    if (f.isDirectory()) {
                        String n = f.getName();
                        if (n.contains("voice") || n.length() <= 2) {
                            queue.add(f);
                        }
                    } else if (fileName.equals(f.getName())) {
                        return f.getAbsolutePath();
                    }
                }
            }
        } catch (Throwable t) {
            LogX.w("查找语音文件失败", t);
        }
        return null;
    }

    private Object coerce(Object value, Class<?> type) {
        if (value == null) {
            return defaultValue(type);
        }
        if (type == long.class || type == Long.class) {
            return value instanceof Number ? ((Number) value).longValue() : value;
        }
        if (type == int.class || type == Integer.class) {
            return value instanceof Number ? ((Number) value).intValue() : value;
        }
        if (type == boolean.class || type == Boolean.class) {
            return value instanceof Boolean ? value : Boolean.valueOf(String.valueOf(value));
        }
        return value;
    }

    /**
     * 时长同源：startRecord 只插入 voiceinfo 记录、并不设置时长字段（3202 实测 h() 没写 l）。
     * 若 DB 里是 0 而 finishRecord 第二参传 2000/任意长时长，宿主上传阶段校验 voicelength
     * 与 SILK 帧数不符就静默失败。这里按开源实证把记录的时长字段写成同一个值。
     *
     * <p>3202: {@code w81.e1.k(fileName) -> w81.d1}，时长字段 {@code w81.d1.l}（int, ms，1..180000）。
     * 类/方法/字段名都可在接口文件 send.voiceRecord 里改；找不到只记日志，不阻断链路。
     */
    private void syncVoiceRecordDuration(String fileName, int durationMs) {
        if (fileName == null || fileName.isEmpty()) {
            return;
        }
        try {
            JSONObject cfg = app.send.voiceRecord;
            String recordClsName = JsonUtil.str(cfg, "class", "w81.d1");
            String ownerName = JsonUtil.str(cfg, "getterOwner",
                    startCls == null ? "" : startCls.getName());
            String getterName = JsonUtil.str(cfg, "getterMethod", "k");
            String fieldName = JsonUtil.str(cfg, "durationField", "l");
            ClassLoader cl = HostEnv.cl();
            Class<?> owner = ownerName.isEmpty() ? startCls : Class.forName(ownerName, false, cl);
            if (owner == null) {
                LogX.w("时长同源跳过：拿不到记录查询类 " + ownerName);
                return;
            }
            Method getter = null;
            for (Method m : allMethods(owner)) {
                Class<?>[] p = m.getParameterTypes();
                if (!m.getName().equals(getterName) || p.length != 1 || p[0] != String.class
                        || m.getReturnType().isPrimitive() || m.getReturnType() == void.class) {
                    continue;
                }
                getter = m;
                break;
            }
            if (getter == null) {
                LogX.w("时长同源跳过：" + owner.getName() + "." + getterName + "(String) 未找到");
                return;
            }
            getter.setAccessible(true);
            Object target = Modifier.isStatic(getter.getModifiers()) ? null : instanceOf(owner, null);
            Object record = getter.invoke(target, fileName);
            if (record == null) {
                LogX.w("时长同源跳过：" + owner.getName() + "." + getterName + "(fileName) 返回 null");
                return;
            }
            Field field = null;
            for (Class<?> c = record.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getName().equals(fieldName) && isInt(f.getType())) {
                        field = f;
                        break;
                    }
                }
                if (field != null) {
                    break;
                }
            }
            if (field == null) {
                LogX.w("时长同源跳过：记录类 " + record.getClass().getName()
                        + " 里没有 int 字段 " + fieldName);
                return;
            }
            field.setAccessible(true);
            int old = field.getInt(record);
            if (old <= 0 || old > 180000) {
                LogX.w("语音记录时长字段异常（类结构可能变了）: " + record.getClass().getName()
                        + "." + fieldName + "=" + old + "，按 finishRecord 时长强制写回");
            }
            int aligned = Math.max(2000, Math.min(durationCapMs(), durationMs));
            field.setInt(record, aligned);
            LogX.i("诊断 时长同源: " + owner.getName() + "." + getterName + "(" + fileName + ")"
                    + " -> " + record.getClass().getSimpleName() + "." + fieldName
                    + " " + old + "ms -> " + aligned + "ms（期望记录类=" + recordClsName + "）");
        } catch (Throwable t) {
            LogX.w("时长同源写回失败（不影响发送链路）: " + t);
        }
    }

    /**
     * 诊断：把 finishRecord 前的三道门实时状态打到日志。
     * u(talker,…) 的失败条件（反汇编 3202 w81.e1.u 得出）：
     * ① talker 为 null；② k(talker) 查不到 d1 录音会话记录（h() 插入）；
     * ③ c1.g(null, talker) <= 0（语音库计数，h() 插入成功才 >0）。
     */
    private void logChainState(String tag, String talker) {
        if (talker == null || talker.isEmpty() || startCls == null) {
            return;
        }
        try {
            // ①② 静态 (String)->对象 的方法逐个探：k(talker) 返回 d1 记录，l(talker) 返回 f9
            for (Method m : startCls.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        || m.getParameterTypes().length != 1
                        || m.getParameterTypes()[0] != String.class) {
                    continue;
                }
                Class<?> r = m.getReturnType();
                if (r.isPrimitive() || r == String.class || r == Boolean.class) {
                    continue;
                }
                Object o = m.invoke(null, talker);
                LogX.i("诊断[" + tag + "] " + startCls.getSimpleName() + "." + m.getName()
                        + "(talker) -> " + (o == null ? "null" : o.getClass().getName()));
            }
            // ③ 同包兄弟类 c1 的 g(null, talker) 计数（w81.e1 → w81.c1，两段式混淆名）
            String name = startCls.getName();
            int dot = name.lastIndexOf('.');
            String simple = dot > 0 ? name.substring(dot + 1) : name;
            if (simple.length() == 2 && Character.isLetter(simple.charAt(0))
                    && Character.isDigit(simple.charAt(1))) {
                String peer = name.substring(0, dot + 1) + "c1";
                try {
                    Class<?> c1 = Class.forName(peer, false, startCls.getClassLoader());
                    for (Method m : c1.getDeclaredMethods()) {
                        Class<?>[] p = m.getParameterTypes();
                        if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != int.class
                                || p.length != 2 || p[1] != String.class || p[0].isPrimitive()) {
                            continue;
                        }
                        Object v = m.invoke(null, null, talker);
                        LogX.i("诊断[" + tag + "] " + c1.getName() + "." + m.getName()
                                + "(null,talker) = " + v);
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            LogX.d("诊断[" + tag + "] 异常: " + t);
        }
    }

    private Object instanceOf(Class<?> cls, JSONObject step) {
        String mode = JsonUtil.str(step, "instance", "auto");
        if ("static".equals(mode)) {
            return null;
        }
        // 0) 服务接口：通过 kj5.n0.c(接口.class) 取实例
        //    微信的 VFS / 语音服务都是接口 + 服务中心，不能 new 也不能反射字段拿
        String serviceName = JsonUtil.str(step, "serviceClass", "");
        if (!serviceName.isEmpty()) {
            Object svc = serviceLookup(serviceName);
            if (svc != null) {
                return svc;
            }
        }
        // 1) getInstance() / getImpl() 这类无参静态工厂
        for (Method m : allMethods(cls)) {
            if (Modifier.isStatic(m.getModifiers()) && m.getParameterTypes().length == 0
                    && cls.isAssignableFrom(m.getReturnType())) {
                try {
                    m.setAccessible(true);
                    Object instance = m.invoke(null);
                    if (instance != null) {
                        return instance;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        // 2) 无参构造
        try {
            Constructor<?> ctor = cls.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (Throwable ignored) {
        }
        // 3) 静态字段
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && cls.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object instance = f.get(null);
                    if (instance != null) {
                        return instance;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /**
     * 取微信「服务中心」里的服务实例：kj5.n0.c(SomeIface.class)。
     * 8.0.80 实测：文件服务接口是 jq3.u0，返回实现类 pd0.b。
     */
    private Object serviceLookup(String ifaceName) {
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> iface = Class.forName(ifaceName, false, cl);
            Class<?> holder = Class.forName("kj5.n0", false, cl);
            for (Method m : holder.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                if (m.getParameterTypes().length != 1 || m.getParameterTypes()[0] != Class.class) {
                    continue;
                }
                m.setAccessible(true);
                Object r = m.invoke(null, iface);
                if (r != null && iface.isInstance(r)) {
                    return r;
                }
            }
        } catch (Throwable t) {
            LogX.w("取服务失败 " + ifaceName, t);
        }
        return null;
    }

    /** 读静态字段（例如存储类型常量 pw5.x.j） */
    private Object readStaticField(String clsName, String fieldName) {
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> c = Class.forName(clsName, false, cl);
            Field f = c.getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            LogX.w("读静态字段失败 " + clsName + "." + fieldName, t);
            return null;
        }
    }

    private Object defaultResourceKey(Class<?> type) {
        try {
            Field f = type.getDeclaredField("j");
            f.setAccessible(true);
            Object value = f.get(null);
            if (value != null) {
                return value;
            }
        } catch (Throwable ignored) {
        }
        for (Field f : type.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && type.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object value = f.get(null);
                    if (value != null) {
                        return value;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private void hookQueue() {
        if (queueHooked || queueM == null) {
            return;
        }
        queueHooked = true;
        final Class<?> holder = queueM.getDeclaringClass();
        sLastQueueMethod = queueM;
        try {
            XposedBridge.hookAllMethods(holder, queueM.getName(), new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        queueInstance = param.thisObject;
                        sLastQueueInstance = param.thisObject;
                    }
                    // 图片链路捕获：用户手发图片时，队列的入参里就是图片上传场景对象。
                    // 识别交给 WechatImageSender（类名特征 + 字段内容特征双层判定，命中后缓存样本）
                    try {
                        WechatImageSender.onQueueArgs(param.args);
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllConstructors(holder, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) {
                        queueInstance = param.thisObject;
                    }
                }
            });
            LogX.i("已 hook 发送队列以捕获实例: " + holder.getName());
        } catch (Throwable t) {
            LogX.w("hook 发送队列失败", t);
        }
    }

    private Object findQueueInstance() {
        Class<?> holder = queueM == null ? queueCls : queueM.getDeclaringClass();
        if (holder == null) {
            return null;
        }
        for (Field f : holder.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && holder.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object instance = f.get(null);
                    if (instance != null) {
                        return instance;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    // ---------------- 小工具 ----------------

    private static boolean isInt(Class<?> c) {
        return c == int.class || c == Integer.class;
    }

    private static boolean isBool(Class<?> c) {
        return c == boolean.class || c == Boolean.class;
    }

    private static Class<?> typeOf(String name) throws ClassNotFoundException {
        switch (name) {
            case "int":
                return int.class;
            case "long":
                return long.class;
            case "boolean":
                return boolean.class;
            case "byte":
                return byte.class;
            case "short":
                return short.class;
            case "float":
                return float.class;
            case "double":
                return double.class;
            case "java.lang.String":
                return String.class;
            case "android.content.Context":
                return Context.class;
            case "java.lang.Object":
                return Object.class;
            default:
                return Class.forName(name, false, HostEnv.cl());
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == char.class) {
            return '\0';
        }
        return null;
    }

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        while (cur instanceof InvocationTargetException && cur.getCause() != null) {
            cur = cur.getCause();
        }
        return cur;
    }

    private static void copy(File src, File dst) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        FileInputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            // 实验 B（首传失败/重发成功排查）：flush 后强制 fsync 落盘——
            // finishRecord/上传紧跟着写入发生，页缓存未刷盘时上传读到不稳定内容
            // 是首传失败的低概率嫌疑之一；重发时文件早已落盘所以能成功
            out.getFD().sync();
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class CtorSpec {
        final Constructor<?> ctor;
        final JSONArray args;

        CtorSpec(Constructor<?> ctor, JSONArray args) {
            this.ctor = ctor;
            this.args = args;
        }
    }
}
