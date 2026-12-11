package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.HostEnv;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 微信语音/消息上传失败真值监视器（1.0.73，首传失败红色感叹号排查）。
 *
 * <p>微信日志被压制，红色感叹号的 errType/errCode 拿不到——只能在宿主对象上 hook。
 * 落点：{@code com.tencent.mm.modelbase.n1}（NetSceneBase，发送队列实证 s1.h(n1,int)
 * 的场景基类）上所有名字含 Error/Fail 的回调方法。命中时 dump：
 * scene 类名 + 方法名 + 参数 + this 对象的 int/long/String 非零字段——
 * errType/errCode/errMsg 的真实值就在其中（具体字段名各版本混淆名不同，全量带出）。
 *
 * <p>对比路径：模块首传失败和用户手动重发成功会走同一个回调（前者失败/后者不触发），
 * 两边日志一对就能看出差异参数。急安装（AdaptManager 适配完成即挂），幂等。
 */
public final class UploadFailureWatcher {

    private static volatile boolean sInstalled;

    private UploadFailureWatcher() {
    }

    public static void install() {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> sceneBase = Class.forName("com.tencent.mm.modelbase.n1", false, cl);
            int hooked = 0;
            for (Method m : sceneBase.getDeclaredMethods()) {
                String n = m.getName();
                boolean failLike = n.toLowerCase(java.util.Locale.ROOT).contains("fail")
                        || n.toLowerCase(java.util.Locale.ROOT).contains("error");
                if (!failLike || Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            dump(param, "before");
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            dump(param, "after");
                        }
                    });
                    hooked++;
                } catch (Throwable ignored) {
                }
            }
            LogX.i("上传失败监视器已挂: NetSceneBase=" + sceneBase.getName()
                    + " 失败回调数=" + hooked + "（红色感叹号排查用，命中即 dump errType/errCode）");
        } catch (Throwable t) {
            LogX.w("上传失败监视器安装失败（不影响发送）: " + t);
        }
        hookMsgInfoStatus();
    }

    /** dump scene 类名 + 参数 + this 的 int/long/String 非默认字段（errType/errCode 就在里面） */
    private static void dump(XC_MethodHook.MethodHookParam param, String phase) {
        try {
            Object scene = param.thisObject;
            if (scene == null) {
                return;
            }
            StringBuilder sb = new StringBuilder("捕获上传失败回调[" + phase + "]: scene="
                    + scene.getClass().getName()
                    + " method=" + (param.method != null ? param.method.getName() : "?")
                    + " args=" + Arrays.toString(param.args));
            int shown = 0;
            for (Class<?> c = scene.getClass(); c != null && c != Object.class && shown < 40;
                 c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (shown >= 40) {
                        break;
                    }
                    try {
                        Class<?> t = f.getType();
                        if (t != int.class && t != long.class && t != String.class
                                && t != Integer.class && t != Long.class) {
                            continue;
                        }
                        if (Modifier.isStatic(f.getModifiers())) {
                            continue;
                        }
                        f.setAccessible(true);
                        Object v = f.get(scene);
                        if (v == null) {
                            continue;
                        }
                        if (v instanceof Number && ((Number) v).longValue() == 0L) {
                            continue;
                        }
                        if (v instanceof String && ((String) v).isEmpty()) {
                            continue;
                        }
                        sb.append(' ').append(c.getSimpleName()).append('.').append(f.getName())
                                .append('=').append(v);
                        shown++;
                    } catch (Throwable ignored) {
                    }
                }
            }
            // errCode 是失败定位的唯一真值来源，用 w 级别保证不被默认日志级别过滤
            LogX.w(sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * MsgInfo（com.tencent.mm.storage.f9）状态字段写入监视（1.0.74 追加）。
     *
     * <p>反汇编实证：w81.e1.e(...) 在发起上传前会调 {@code MsgInfo.s1(int)} 写状态字段
     * （该值直接来自 finishRecord 第 3 参）。消息发送成功/失败时宿主也会推进这个状态。
     * hook s1 即可看到状态机推进真值：我们发的消息首传失败时状态停在哪个值、
     * 用户手动重发时状态如何翻转，两边一对比就能定位失败发生在哪个阶段
     * （errCode 监视器 12:58 未触发 → 失败很可能发生在进入上传网络场景之前）。
     * 限 60 次 dump 防止正常收发消息刷屏。
     */
    private static void hookMsgInfoStatus() {
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> msgInfo = Class.forName("com.tencent.mm.storage.f9", false, cl);
            Method s1 = null;
            for (Method m : msgInfo.getDeclaredMethods()) {
                if ("s1".equals(m.getName())
                        && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0] == int.class) {
                    s1 = m;
                    break;
                }
            }
            if (s1 == null) {
                LogX.w("MsgInfo 状态写入监视器未找到 f9.s1(int)（类结构可能又变了）");
                return;
            }
            XposedBridge.hookMethod(s1, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    dumpStatus(param);
                }
            });
            LogX.i("MsgInfo 状态写入监视器已挂: " + msgInfo.getName() + ".s1(int)"
                    + "（首传失败阶段定位用，限 60 次 dump）");
        } catch (Throwable t) {
            LogX.w("MsgInfo 状态写入监视器安装失败（不影响发送）: " + t);
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger sStatusDumps =
            new java.util.concurrent.atomic.AtomicInteger();

    /**
     * 全字段 dump（1.0.75 升级）：不再按名字特征筛选，MsgInfo（f9）全部
     * 字段交给 WechatStateCollector 快照——注入窗口内产生的样本自动与
     * 正常消息的 MsgInfo 逐字段 diff，「正常有值我们为 0/null」的字段
     * 就是首传中止嫌疑人清单。限 80 次防刷屏。
     */
    private static void dumpStatus(XC_MethodHook.MethodHookParam param) {
        try {
            if (sStatusDumps.incrementAndGet() > 80) {
                return;
            }
            Object info = param.thisObject;
            if (info == null) {
                return;
            }
            Object statusArg = param.args != null && param.args.length > 0 ? param.args[0] : "?";
            WechatStateCollector.snapshotRecord("f9", "s1=" + statusArg, info,
                    WechatStateCollector.isInjectActive());
        } catch (Throwable ignored) {
        }
    }
}
