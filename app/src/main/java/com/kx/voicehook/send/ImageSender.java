package com.kx.voicehook.send;

import android.content.Context;
import android.os.Environment;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.JsonUtil;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片发送：
 * <ul>
 *   <li>QQ —— NT kernel 直发（NapCat 配方，PicElement/FileElement + sendMsg）；</li>
 *   <li>微信 —— 捕获+重放（{@link WechatImageSender}，走与语音相同的发送队列），
 *       接口配置的旧反射链路（SendMsgMgr 等）只对老版本生效，找不到类时自动落到
 *       捕获重放；仍失败才保存到相册目录兜底——每次兜底都打 {@link LogX} 日志，不静默。</li>
 * </ul>
 */
public final class ImageSender {

    private ImageSender() {
    }

    public static VoiceSender.Result send(ChatSession session, File image) {
        if (session == null || !session.isReady()) {
            return VoiceSender.Result.fail("当前会话未识别");
        }
        if (image == null || !image.isFile()) {
            return VoiceSender.Result.fail("图片文件不存在");
        }
        JSONObject cfg = session.app.send.image;
        // QQ：走 NT kernel 直发（NapCat 配方，与语音同一条 sendMsg 链），不依赖反射配置
        if (session.app.isQq() && (cfg == null || JsonUtil.boolVal(cfg, "enabled", false))) {
            if ("save".equalsIgnoreCase(JsonUtil.str(cfg, "mode", "nt"))) {
                LogX.w("QQ 图片发送被配置为 mode=save，跳过直发");
                return save(session.activity, image, "已保存到：");
            }
            return new QqSilkInjectSender(session.app).sendMedia(session, image, true, null);
        }
        // 微信：优先 SendImgProxyUI 入口直调（8.0.80 官方无 UI 发图代理，talker+path 级），
        // 退化捕获重放，最后保存兜底；接口配置的旧反射链路只对老版本有意义。
        if (cfg == null || !JsonUtil.boolVal(cfg, "enabled", false)) {
            LogX.w("微信图片直发未启用（send.image.enabled=false），降级保存");
            return save(session.activity, image, "未启用图片直发，已保存到：");
        }
        String reflectFail = tryReflect(session, image, cfg);
        if (reflectFail == null) {
            return VoiceSender.Result.ok("图片已发送");
        }
        LogX.i("反射链路不可用（" + reflectFail + "），走入口直调/捕获重放");
        VoiceSender.Result replay = new WechatImageSender().send(session, image);
        if (replay.ok) {
            return replay;
        }
        LogX.w("微信图片直发降级保存，直调原因: " + replay.message
                + "（旧反射链路: " + reflectFail + "）");
        return save(session.activity, image, "图片直发未就绪（" + replay.message + "），已保存到：");
    }

    /**
     * 旧的反射链路（配置文件 class/method 描述的直发 API）。
     * 返回 null 表示已成功发送；否则返回失败原因（供上层降级与日志）。
     */
    private static String tryReflect(ChatSession session, File image, JSONObject cfg) {
        try {
            Class<?> cls = resolveClass(cfg);
            if (cls == null) {
                // 8.0.80 走 SendImgProxyUI 直调主路线，旧反射配置缺类是预期情况，措辞别误导排查
                return "旧反射链路未配置发送类（老版本专用，可忽略）";
            }
            Method method = resolveMethod(cls, cfg);
            if (method == null) {
                return "图片发送方法未找到";
            }
            Map<String, Object> ctx = new HashMap<>();
            ctx.put("context", session.activity);
            ctx.put("talker", session.talker);
            ctx.put("path", image.getAbsolutePath());
            ctx.put("self", "");

            Object target = Modifier.isStatic(method.getModifiers()) ? null : instanceOf(cls);
            if (target == null && !Modifier.isStatic(method.getModifiers())) {
                return "图片发送实例不可用";
            }
            Object[] args = buildArgs(cfg, method, ctx);
            Object ret = method.invoke(target, args);
            if (ret instanceof Integer && ((Integer) ret) < 0) {
                return "sendImg 返回 " + ret;
            }
            LogX.i("图片已发送(反射链路): " + image.getAbsolutePath() + " -> " + session.talker);
            return null;
        } catch (Throwable t) {
            Throwable root = t;
            while (root instanceof InvocationTargetException && root.getCause() != null) {
                root = root.getCause();
            }
            LogX.w("图片反射发送失败", root);
            return "反射异常（" + root.getClass().getSimpleName() + "）";
        }
    }

    /**
     * 文件直发：QQ 走 NT kernel 的 FileElement（NapCat 配方）；微信暂无可用反射链路，
     * 退化为保存到下载目录并给出路径。
     */
    public static VoiceSender.Result sendFile(ChatSession session, File file) {
        if (session == null || !session.isReady()) {
            return VoiceSender.Result.fail("当前会话未识别");
        }
        if (file == null || !file.isFile()) {
            return VoiceSender.Result.fail("文件不存在");
        }
        if (session.app.isQq()) {
            return new QqSilkInjectSender(session.app).sendMedia(session, file, false, null);
        }
        return saveAny(session.activity, file, "微信暂不支持文件直发，已保存到：");
    }

    private static Class<?> resolveClass(JSONObject cfg) {
        List<String> names = new ArrayList<>();
        String primary = JsonUtil.str(cfg, "class", "");
        if (!primary.isEmpty()) {
            names.add(primary);
        }
        names.addAll(JsonUtil.strList(cfg, "classCandidates"));
        for (String name : names) {
            try {
                return Class.forName(name, false, HostEnv.cl());
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Class<?> typeOf(String name) throws ClassNotFoundException {
        switch (name) {
            case "int":
                return int.class;
            case "boolean":
                return boolean.class;
            case "long":
                return long.class;
            case "java.lang.String":
                return String.class;
            case "android.content.Context":
                return Context.class;
            default:
                return Class.forName(name, false, HostEnv.cl());
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == int.class) {
            return 0;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }

    private static Method resolveMethod(Class<?> cls, JSONObject cfg) {
        List<String> names = new ArrayList<>();
        String primary = JsonUtil.str(cfg, "method", "");
        if (!primary.isEmpty()) {
            names.add(primary);
        }
        names.addAll(JsonUtil.strList(cfg, "methodCandidates"));
        if (names.isEmpty()) {
            names.add("sendImg");
        }
        List<String> typeNames = JsonUtil.strList(cfg, "paramTypes");
        if (!typeNames.isEmpty()) {
            try {
                Class<?>[] types = new Class<?>[typeNames.size()];
                for (int i = 0; i < typeNames.size(); i++) {
                    types[i] = typeOf(typeNames.get(i));
                }
                for (String name : names) {
                    try {
                        Method m = cls.getDeclaredMethod(name, types);
                        m.setAccessible(true);
                        return m;
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        for (Method m : cls.getDeclaredMethods()) {
            if (!names.contains(m.getName())) {
                continue;
            }
            Class<?>[] p = m.getParameterTypes();
            if (p.length >= 3 && Context.class.isAssignableFrom(p[0])
                    && p[1] == String.class && p[2] == String.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Object[] buildArgs(JSONObject cfg, Method method, Map<String, Object> ctx) {
        Class<?>[] types = method.getParameterTypes();
        Object[] args = new Object[types.length];
        org.json.JSONArray templates = cfg.optJSONArray("args");
        for (int i = 0; i < types.length; i++) {
            String tpl = templates == null ? "" : templates.optString(i, "");
            Object value = arg(tpl, ctx);
            if (value == null && types[i].isPrimitive()) {
                value = defaultValue(types[i]);
            }
            args[i] = value;
        }
        return args;
    }

    private static Object arg(String template, Map<String, Object> ctx) {
        if (template == null || template.isEmpty() || "null".equals(template)) {
            return null;
        }
        if (template.startsWith("$")) {
            return ctx.get(template.substring(1));
        }
        if (template.matches("-?\\d+")) {
            return Integer.parseInt(template);
        }
        return template;
    }

    private static Object instanceOf(Class<?> cls) {
        for (Method m : cls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) && m.getParameterTypes().length == 0
                    && cls.isAssignableFrom(m.getReturnType())) {
                try {
                    m.setAccessible(true);
                    Object o = m.invoke(null);
                    if (o != null) {
                        return o;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && cls.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object o = f.get(null);
                    if (o != null) {
                        return o;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            Constructor<?> ctor = cls.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static VoiceSender.Result save(Context ctx, File image, String prefix) {
        return saveAny(ctx, image, prefix);
    }

    /** 任意文件的「保存兜底」：图片进 Pictures/VoiceHook，其他进 Download/VoiceHook。
     *  每次走到兜底必须留日志——之前这条路径完全无声，是「发不出去但没报错」的主因 */
    private static VoiceSender.Result saveAny(Context ctx, File file, String prefix) {
        LogX.w("发送兜底保存: " + prefix + " file=" + file.getAbsolutePath()
                + " size=" + file.length() + "B");
        File dir = new File(Environment.getExternalStoragePublicDirectory(
                file.getName().toLowerCase(java.util.Locale.ROOT).matches(".*\\.(jpg|jpeg|png|gif|webp|bmp)")
                        ? Environment.DIRECTORY_PICTURES : Environment.DIRECTORY_DOWNLOADS), "VoiceHook");
        if (!dir.exists() && !dir.mkdirs()) {
            dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "VoiceHook");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        File dst = new File(dir, file.getName());
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(file);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
            return VoiceSender.Result.ok(prefix + dst.getAbsolutePath());
        } catch (Throwable t) {
            LogX.w("兜底保存失败", t);
            return VoiceSender.Result.fail(prefix + "保存失败：" + t.getMessage());
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
