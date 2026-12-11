package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.HostEnv;

import java.io.File;
import java.io.FileInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 微信 8.0.80（versionCode 3220）静默直发通道。
 *
 * 类名与调用链来自实测 8.0.80 的开源模块 WxEntry（VoiceForwardSender / NativeBackend），
 * 流程：生成语音文件名 → 拷 SILK 到微信语音目录 → 构造发送任务 → 提交。
 * 任务由微信自己的管线执行（init / upload / send / update），全程无录音动画。
 *
 * strategy = native_task 时走这里；类名对不上自动回退 silk_inject → record_replace。
 */
public final class NativeTaskSender implements VoiceSender {

    // ---- 8.0.80 混淆类名 ----
    private static final String CLS_LOCATOR = "fi5.n0";       // 服务定位器 c(Class)
    private static final String CLS_FILE_IFACE = "ep3.u0";    // 文件服务接口
    private static final String CLS_VOICE_IFACE = "qj0.f";    // 语音服务接口
    private static final String CLS_VOICE_CTX = "jv5.x";      // 语音上下文（静态字段 j）
    private static final String CLS_VFS = "com.tencent.mm.vfs.z6";  // vfs: k/d/h/u
    private static final String CLS_PARAMS = "pj0.d";         // 发送参数 (String,String)
    private static final String CLS_PIPELINE = "xj0.x";       // 发送任务类
    private static final String CLS_ACCOUNT = "w41.z1";       // 静态 u() -> 当前账号
    private static final String CLS_VOICE = "q71.n1";         // t1(account, codec) -> 新文件名
    private static final String CLS_FORMATS = "q71.c1";       // c(String) -> 格式串
    private static final String CLS_SUBMIT = "wj0.o";         // Sj(task) 提交

    private String initError;

    private Class<?> locator;
    private Class<?> fileIface;
    private Class<?> voiceIface;
    private Class<?> voiceCtx;
    private Class<?> vfs;
    private Method accountM;
    private Method codecM;
    private Method filenameM;
    private Method targetPathM;
    private Method vfsSizeM;
    private Method vfsCopyM;
    private Method vfsMkdirM;
    private Method submitM;
    private Constructor<?> paramsCtor;
    private Constructor<?> taskCtor;
    private Field durationF;
    private Field sceneF;

    public synchronized void init() {
        resolve();
    }

    /** 初始化失败原因（null = 就绪） */
    public String initError() {
        return initError;
    }

    private synchronized void resolve() {
        if (initError != null) {
            return;
        }
        if (submitM != null) {
            return;
        }
        try {
            ClassLoader cl = HostEnv.cl();
            locator = Class.forName(CLS_LOCATOR, false, cl);
            fileIface = Class.forName(CLS_FILE_IFACE, false, cl);
            voiceIface = Class.forName(CLS_VOICE_IFACE, false, cl);
            voiceCtx = Class.forName(CLS_VOICE_CTX, false, cl);
            vfs = Class.forName(CLS_VFS, false, cl);
            Class<?> account = Class.forName(CLS_ACCOUNT, false, cl);
            Class<?> voice = Class.forName(CLS_VOICE, false, cl);
            Class<?> formats = Class.forName(CLS_FORMATS, false, cl);
            Class<?> params = Class.forName(CLS_PARAMS, false, cl);
            Class<?> pipeline = Class.forName(CLS_PIPELINE, false, cl);
            Class<?> submitSvc = Class.forName(CLS_SUBMIT, false, cl);
            Class<?> taskType = Class.forName("hr3.f0", false, cl);

            accountM = account.getDeclaredMethod("u");
            codecM = formats.getDeclaredMethod("c", String.class);
            filenameM = voice.getDeclaredMethod("t1", String.class, String.class);
            targetPathM = fileIface.getDeclaredMethod("ik", voiceCtx, String.class, boolean.class, boolean.class);
            vfsSizeM = vfs.getDeclaredMethod("k", String.class);
            vfsCopyM = vfs.getDeclaredMethod("d", String.class, String.class, boolean.class);
            vfsMkdirM = vfs.getDeclaredMethod("u", String.class);
            submitM = submitSvc.getDeclaredMethod("Sj", taskType);
            paramsCtor = params.getDeclaredConstructor(String.class, String.class);
            taskCtor = pipeline.getDeclaredConstructor(params);
            durationF = params.getDeclaredField("h");
            sceneF = params.getDeclaredField("i");

            Method[] all = {accountM, codecM, filenameM, targetPathM,
                    vfsSizeM, vfsCopyM, vfsMkdirM, submitM};
            for (Method m : all) {
                m.setAccessible(true);
            }
            paramsCtor.setAccessible(true);
            taskCtor.setAccessible(true);
            durationF.setAccessible(true);
            sceneF.setAccessible(true);

            // 契约校验（与 WxEntry 一致，避免拿错方法）
            if (accountM.getReturnType() != String.class
                    || filenameM.getReturnType() != String.class
                    || vfsSizeM.getReturnType() != long.class
                    || vfsCopyM.getReturnType() != long.class
                    || durationF.getType() != int.class
                    || sceneF.getType() != int.class) {
                throw new NoSuchMethodException("modern voice send contract mismatch");
            }
            LogX.i("微信 8.0.80 静默直发链路就绪（native_task）");
        } catch (Throwable t) {
            initError = "native_task 链路未命中（微信 8.0.80 专用，其他版本请用 silk_inject / record_replace）: "
                    + t.getClass().getSimpleName();
            LogX.w(initError);
        }
    }

    private Object service(Class<?> type) throws Exception {
        return locator.getDeclaredMethod("c", Class.class).invoke(null, type);
    }

    private static void report(Stage stage, String name, int percent, String detail) {
        if (stage != null) {
            stage.on(name, Math.max(0, Math.min(100, percent)), detail);
        }
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs) {
        return send(session, sourceAudio, silkFile, durationMs, null);
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs,
                       Stage stage) {
        if (session == null || session.talker == null || session.talker.isEmpty()) {
            return Result.fail("当前会话未识别（talker 为空）");
        }
        if (silkFile == null || !silkFile.isFile() || silkFile.length() <= 0) {
            return Result.fail("SILK 文件不存在或为空");
        }
        resolve();
        if (initError != null) {
            return Result.fail(initError);
        }
        final int duration = Math.max(1000, Math.min(60000, durationMs));
        try {
            report(stage, "读取当前账号", 10, "");
            String account = String.valueOf(accountM.invoke(null));
            String base = silkFile.getName();
            String codec = String.valueOf(codecM.invoke(null, base));
            String fresh = String.valueOf(filenameM.invoke(null, account, codec));
            if (fresh == null || fresh.isEmpty()) {
                return Result.fail("生成语音文件名失败（t1 返回空）");
            }

            Object fileSvc = service(fileIface);
            Object ctx = voiceCtx.getDeclaredField("j").get(null);
            report(stage, "生成语音文件名", 25, fresh);
            String targetPath = String.valueOf(targetPathM.invoke(fileSvc, ctx, fresh, Boolean.TRUE, Boolean.TRUE));
            if (targetPath == null || targetPath.isEmpty()) {
                return Result.fail("获取语音目标路径失败（ik 返回空）");
            }
            int slash = targetPath.lastIndexOf('/');
            if (slash > 0) {
                Object ok = vfsMkdirM.invoke(null, targetPath.substring(0, slash));
                if (!Boolean.TRUE.equals(ok)) {
                    LogX.w("语音目录创建返回 false（可能已存在），继续尝试拷贝");
                }
            }

            // 拷贝走微信 VFS（目标路径可能是虚拟路径，java.io.File 写不进去）
            report(stage, "写入微信语音目录", 45, (silkFile.length() / 1024) + " KB");
            Object copied = vfsCopyM.invoke(null, silkFile.getAbsolutePath(), targetPath, Boolean.FALSE);
            long bytes = copied instanceof Number ? ((Number) copied).longValue() : -1;
            long size = ((Number) vfsSizeM.invoke(null, targetPath)).longValue();
            if (bytes < 0 || size <= 0) {
                // VFS 不认本地路径时退回 Java 拷贝（目标是真实路径时可用）
                fallbackCopy(silkFile, new File(targetPath));
                size = ((Number) vfsSizeM.invoke(null, targetPath)).longValue();
            }
            if (size <= 0) {
                return Result.fail("SILK 拷贝失败（目标 " + targetPath + "）");
            }

            // 构造发送任务：params(recipient, file)，h=时长 ms，i=scene
            report(stage, "构造发送任务", 80, String.format(java.util.Locale.US, "%.1fs", duration / 1000f));
            Object sendParams = paramsCtor.newInstance(session.talker, fresh);
            durationF.setInt(sendParams, duration);
            sceneF.setInt(sendParams, 1);
            Object task = taskCtor.newInstance(sendParams);
            report(stage, "提交给微信", 92, "");
            submitM.invoke(service(voiceIface), task);
            report(stage, "已交给微信发送", 100, "");

            LogX.i("语音已静默投递: talker=" + session.talker + ", file=" + fresh
                    + ", dur=" + duration + "ms, size=" + size);
            return Result.ok("语音已发送（" + (duration / 1000.0) + "s，静默直发）");
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            LogX.w("native_task 发送失败", root);
            String msg = root.getMessage();
            return Result.fail(root.getClass().getSimpleName() + (msg == null ? "" : ": " + msg));
        }
    }

    private static void fallbackCopy(File src, File dst) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        FileInputStream in = new FileInputStream(src);
        java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
        try {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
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
}
