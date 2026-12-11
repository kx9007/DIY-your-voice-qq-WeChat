package com.kx.voicehook.hook;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.os.Bundle;
import android.view.View;

import com.kx.voicehook.Constants;
import com.kx.voicehook.LogX;
import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.ConfigStore;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.InterfaceConfig;
import com.kx.voicehook.core.ManualTalker;
import com.kx.voicehook.send.AdaptManager;
import com.kx.voicehook.send.RecordReplaceSender;
import com.kx.voicehook.send.SenderFactory;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 宿主侧安装。
 *
 * 挂载通道（相互独立，任一条命中就够）：
 * 0. Application.ActivityLifecycleCallbacks —— 主通道，公开 API，不依赖类名/方法名
 * 1. ViewRootImpl#setView —— 窗口第一次挂载内容的必经点
 * 2. Instrumentation#callActivityOnResume
 * 3. Activity#performResume / onResume
 *
 * 关键设计变更（1.0.3）：
 * 悬浮球不再要求“当前页是聊天页”“必须解析到 talker”“配置必须存在”。
 * 只要宿主进程里出现 Activity，球就挂上去。会话识别失败只会让“发送”暂时不可用，
 * 不会再让整颗球消失 —— 用户第一次装上也一定能看到东西。
 */
public final class HostHooks {

    private static final int K_RESUME = 0;
    private static final int K_PAUSE = 1;
    private static final int K_DESTROY = 2;
    /** onNewIntent：微信复用同一个聊天页切会话，必须丢掉旧的 extras 副本，否则会拿着上一个人的 id 发出去 */
    private static final int K_NEW_INTENT = 3;

    /** 已处理过的类名，避免日志刷屏 */
    private static final Set<String> SEEN = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static volatile boolean sHooked;
    private static volatile InterfaceConfig sInitial;
    private static volatile Application sApp;
    private static volatile String sLastStatus;

    /** 每个 Activity 首次见到时的 Intent extras 副本（微信 onNewIntent 后可能改写/清空） */
    private static final Map<Activity, Bundle> EXTRAS = new WeakHashMap<>();

    /** 解析结果短缓存：同一页面会被 4 条挂载通道连续触发，没必要每路都扫一遍对象图 */
    private static final Map<Activity, Cache> RESOLVE = new WeakHashMap<>();

    private static final class Cache {
        long at;
        int extrasId;
        TalkerResolver.Result result;
    }

    private HostHooks() {
    }

    public static void install(Application app, InterfaceConfig config) {
        if (app == null) {
            LogX.w("install 跳过：Application 为空");
            return;
        }
        sApp = app;
        if (config != null) {
            sInitial = config;
        }

        // 发送侧通道：与悬浮窗无关，失败不影响挂球
        try {
            AppConfig initial = config == null ? null : config.appForPackage(app.getPackageName());
            if (initial != null && initial.isSilentSend()) {
                SenderFactory.create(initial);
            }
        } catch (Throwable t) {
            LogX.w("初始化 SILK 直发通道失败", t);
        }
        // 首次进入自动适配（Wtonec 式）：后台扫 dex 定位语音链路并缓存，
        // 宿主升级指纹变化时自动重扫。适配状态在悬浮窗面板实时可见。
        try {
            AdaptManager.ensureAdapted();
        } catch (Throwable t) {
            LogX.w("启动自动适配失败", t);
        }
        try {
            RecordReplaceSender.install();
        } catch (Throwable t) {
            LogX.w("安装录音替换通道失败", t);
        }

        // 主挂载通道：任何时候都要装，哪怕配置为空
        ActivityWatcher.install(app);

        if (sHooked) {
            return;
        }
        synchronized (HostHooks.class) {
            if (sHooked) {
                return;
            }
            sHooked = true;
        }
        hookLifecycle();
    }

    // ---------------- 钩子安装（备用通道） ----------------

    private static void hookLifecycle() {
        LogX.i("安装备用挂载通道（ViewRootImpl / Instrumentation / performXxx / onXxx）");
        hookViewRoot();
        hookOne(Instrumentation.class, "callActivityOnResume", K_RESUME);
        hookOne(Instrumentation.class, "callActivityOnPause", K_PAUSE);
        hookOne(Activity.class, "performResume", K_RESUME);
        hookOne(Activity.class, "performPause", K_PAUSE);
        hookOne(Activity.class, "onResume", K_RESUME);
        // 微信复用同一个 ChattingUI 切换会话时只走 onNewIntent，不重新 onCreate —— 必须跟着刷新会话
        hookOne(Activity.class, "onNewIntent", K_NEW_INTENT);
        hookOne(Activity.class, "onPause", K_PAUSE);
        hookOne(Activity.class, "onDestroy", K_DESTROY);
    }

    private static void hookViewRoot() {
        try {
            Class<?> cls = Class.forName("android.view.ViewRootImpl");
            XposedBridge.hookAllMethods(cls, "setView", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object[] args = param.args;
                        if (args == null || args.length == 0 || !(args[0] instanceof View)) {
                            return;
                        }
                        Activity activity = activityOfView((View) args[0]);
                        if (activity != null) {
                            handleResume(activity, "viewroot");
                        }
                    } catch (Throwable t) {
                        LogX.w("setView 回调处理失败", t);
                    }
                }
            });
            LogX.i("  已挂 ViewRootImpl#setView");
        } catch (Throwable t) {
            LogX.w("  挂钩失败 ViewRootImpl#setView", t);
        }
    }

    /** decorView 的 context 是 DecorContext，需要 unwrap 到 Activity */
    private static Activity activityOfView(View view) {
        if (view == null) {
            return null;
        }
        android.content.Context ctx = view.getContext();
        for (int i = 0; i < 8 && ctx != null; i++) {
            if (ctx instanceof Activity) {
                return (Activity) ctx;
            }
            if (ctx instanceof android.content.ContextWrapper) {
                ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
            } else {
                break;
            }
        }
        return null;
    }

    private static void hookOne(final Class<?> cls, String methodName, final int kind) {
        try {
            XposedBridge.hookAllMethods(cls, methodName, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Activity activity = findActivity(param);
                        if (activity == null) {
                            return;
                        }
                        if (kind == K_RESUME) {
                            handleResume(activity, cls.getSimpleName() + "#" + "resume");
                        } else if (kind == K_NEW_INTENT) {
                            // 换了会话：旧 extras 副本必须作废，否则会拿到上一个人的 talker
                            clearExtras(activity);
                            handleResume(activity, "newIntent");
                        } else if (kind == K_PAUSE) {
                            FloatingWindowManager.hide(activity);
                        } else {
                            FloatingWindowManager.detach(activity);
                        }
                    } catch (Throwable t) {
                        LogX.w("生命周期回调处理失败", t);
                    }
                }
            });
            LogX.i("  已挂 " + cls.getSimpleName() + "#" + methodName);
        } catch (Throwable t) {
            LogX.w("  挂钩失败 " + cls.getSimpleName() + "#" + methodName, t);
        }
    }

    private static Activity findActivity(XC_MethodHook.MethodHookParam param) {
        if (param.thisObject instanceof Activity) {
            return (Activity) param.thisObject;
        }
        Object[] args = param.args;
        if (args != null) {
            for (Object a : args) {
                if (a instanceof Activity) {
                    return (Activity) a;
                }
            }
        }
        return null;
    }

    // ---------------- 统一入口 ----------------

    /**
     * 是否为「媒体选择 / 预览」类全屏弹层页面。
     *
     * <p>这些页面共同特征：类名带 album / gallery / picker / selector / emoji / preview。
     * 它们在微信里是独立 Activity（如 {@code plugin.gallery.ui.AlbumPreviewUI}），
     * 走沉浸式全屏布局，底部有"预览 / 原图 / 发送"操作栏。
     * 在这类页面挂悬浮球既没用，又会让整页内容上移，所以一律跳过。
     */
    private static boolean isMediaPickerPage(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        String s = className.toLowerCase(java.util.Locale.ROOT);
        String simple = s.substring(s.lastIndexOf('.') + 1);
        String[] deny = {"album", "gallery", "picker", "selector", "emoji",
                "imagepreview", "imgpreview", "mediapreview", "fileassistant",
                "videoplay", "videopreview",
                // 1.0.101：支付/钱包类沉浸页（服务页 WalletIndexUI、收付款、钱包等）
                // 实测挂球会让整页内容下移、状态栏下多出一段黑块（页面自己做
                // edge-to-edge，多一个铺满 decor 的子 View 就会二次分配 insets）
                "tenpay", "wallet", "payment", "payui", "serviceui",
                // 1.0.115：服务页真名是 MallIndexUIv2（mall 不是 wallet！1.0.101 靠
                // wallet 关键词挡了三天都没挡住，21:05 日志实锤类名后补上）
                "mall", "webview", "websearch", "browser", "mail", "appbrand", "miniapp", "wxapp"};
        for (String d : deny) {
            if (simple.contains(d)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 任意通道命中 resume 都走这里。多通道会重复调用，所以这里必须幂等且廉价：
     * 已有球就更新会话 + 校验挂载状态，没有球才创建。
     */
    public static void handleResume(Activity activity, String from) {
        if (activity == null) {
            return;
        }
        try {
            String pkg = activity.getPackageName();
            if (!inScope(pkg)) {
                return;
            }
            String className = activity.getClass().getName();

            InterfaceConfig config = currentConfig();
            AppConfig cfg = null;
            if (config != null) {
                cfg = config.appForPackage(pkg);
            }
            if (cfg == null && sApp != null && config != null) {
                cfg = config.appForPackage(sApp.getPackageName());
            }

            // 媒体选择/预览一类的「弹层页」永不挂球。
            //
            // 这些页面（相册选择 AlbumPreviewUI、图片预览、表情面板、文件选择）是全屏沉浸式布局：
            // 1) 悬浮球在这儿没有实际用途（不能发语音）；
            // 2) 我们的 root 是 MATCH_PARENT 挂在 decorView 上，这类页面的内容区自己靠
            //    fitsSystemWindows 分配状态栏高度，多出一个铺满的子 View 后实测会让
            //    整页内容（尤其是选图网格 + 底部发送栏）整体上移。
            // 直接不挂，宿主布局就不会被碰到。
            if (isMediaPickerPage(className)) {
                if (SEEN.add("skipmedia:" + className)) {
                    LogX.i("弹层页不挂球: " + className);
                }
                FloatingWindowManager.hide(activity);
                return;
            }
            // 1.0.113 教训：不要按 systemUiVisibility 的 LAYOUT_* 标志判断沉浸页——
            // 微信 8.0.80 大部分页面（含主页/聊天页）都带这些标志（全局 edge-to-edge），
            // 按标志过滤会把球从所有页面杀掉（1.0.112 实测"直接没有悬浮窗"）。
            // 沉浸页识别只能靠页面类名关键词（上面 isMediaPickerPage 名单），命中即跳过。

            // 1.0.119：默认只在精确白名单的聊天页挂球。
            // 之前全局挂球 + looksLikeChat 的 allow 含 "chat"，把「聊天信息 ChatInfoUI」
            // 这类二级设置页也当成聊天页 → 挂球 → 页面二次分配 insets → 内容偏移 + 黑块。
            // 这类页面本来就不能发语音，没必要挂球；只认接口文件的 chatActivities
            // 精确白名单（+ 用户手动绑定过的会话页）。关键词黑名单永远列不全，白名单治本。
            // 逃生口：显式把 ui.onlyChatPages 设为 false 可退回「任何页面都挂球」老行为。
            // config 还没加载好时不要拦（否则首装第一次进宿主看不到球，误以为没生效）
            boolean strict = config != null && config.onlyChatPages();
            if (strict) {
                boolean isChat = cfg != null && cfg.matchesActivity(className);
                if (!isChat) {
                    // 手动绑定过的会话页保留（用户显式指定要挂球）
                    isChat = !ManualTalker.get(className).isEmpty();
                }
                if (!isChat) {
                    if (SEEN.add("skip:" + className)) {
                        LogX.i("非聊天页不挂球（防黑块）: " + className);
                    }
                    FloatingWindowManager.hide(activity);
                    return;
                }
            }

            Bundle extras = cachedExtras(activity);

            TalkerResolver.Result resolved = TalkerResolver.Result.EMPTY;
            boolean manual = false;
            int extrasId = extras == null ? 0 : System.identityHashCode(extras);
            Cache cache = null;
            synchronized (RESOLVE) {
                cache = RESOLVE.get(activity);
            }
            long now = android.os.SystemClock.uptimeMillis();

            if (cache != null && cache.result != null && cache.extrasId == extrasId
                    && now - cache.at < 700) {
                // 四条通道在极短时间内连着触发，直接复用上一次结果
                resolved = cache.result;
            } else if (cfg != null) {
                try {
                    resolved = TalkerResolver.resolve(activity, cfg.talker, extras);
                } catch (Throwable t) {
                    LogX.w("解析 talker 失败: " + className, t);
                }
                // 自动解析失败 → 用用户手动绑定的会话（按页面记忆），保证“填一次就能用”
                if (!resolved.ok()) {
                    String saved = ManualTalker.get(className);
                    if (!saved.isEmpty()) {
                        resolved = new TalkerResolver.Result(saved, "手动绑定", guessType(saved, cfg));
                        manual = true;
                    }
                }
                Cache fresh = new Cache();
                fresh.at = now;
                fresh.extrasId = extrasId;
                fresh.result = resolved;
                synchronized (RESOLVE) {
                    RESOLVE.put(activity, fresh);
                }
            }
            String talker = resolved.talker;
            int chatType = resolved.chatType;

            ChatSession session = cfg == null ? null
                    : new ChatSession(activity, talker, chatType, cfg, resolved.source);

            FloatingWindowManager.attachOrUpdate(activity, session);

            boolean first = SEEN.add(className);
            if (first) {
                LogX.i("挂载悬浮球[" + from + "] " + className
                        + "  talker=" + (talker.isEmpty() ? "未识别" : talker)
                        + (resolved.ok() ? "  ←" + resolved.source : "")
                        + "  策略=" + (cfg == null ? "-" : cfg.send.strategy));
            }
            if (!resolved.ok()) {
                LogX.w("本页没识别到会话 id: " + className + "\n  扫描明细 → "
                        + TalkerResolver.lastDiag()
                        + "\n  可点面板里「会话未识别」那行手动填写一次");
            } else if (manual && first) {
                LogX.i("使用手动绑定的会话: " + talker);
            }
            reportStatus(activity, className, resolved, cfg, from);
        } catch (Throwable t) {
            LogX.e("挂载悬浮球失败: " + activity.getClass().getName(), t);
        }
    }

    private static boolean inScope(String pkg) {
        if (pkg == null) {
            return false;
        }
        return pkg.startsWith(Constants.WECHAT_PKG) || pkg.startsWith(Constants.QQ_PKG);
    }

    /**
     * 取该 Activity 的 Intent extras 副本。
     *
     * 微信打开聊天页时把会话放在 extras 里，但之后可能改写 intent（onNewIntent）。
     * 第一次见到时留一份副本，后面解析不到真份就用它。
     */
    private static Bundle cachedExtras(Activity activity) {
        if (activity == null) {
            return null;
        }
        synchronized (EXTRAS) {
            Bundle cached = EXTRAS.get(activity);
            if (cached != null) {
                return cached;
            }
        }
        Bundle now = null;
        try {
            android.content.Intent intent = activity.getIntent();
            Bundle e = intent == null ? null : intent.getExtras();
            if (e != null && !e.isEmpty()) {
                // 浅拷贝一份，避免宿主清理原 Bundle 时一起丢掉
                now = new Bundle(e);
            }
        } catch (Throwable ignored) {
        }
        if (now != null) {
            synchronized (EXTRAS) {
                EXTRAS.put(activity, now);
            }
        }
        return now;
    }

    private static void clearExtras(Activity activity) {
        if (activity == null) {
            return;
        }
        synchronized (EXTRAS) {
            EXTRAS.remove(activity);
        }
        invalidate(activity);
    }

    /** 丢掉解析缓存，下次 handleResume 重新扫一遍（点球开面板、改手动会话后调用） */
    public static void invalidate(Activity activity) {
        if (activity == null) {
            return;
        }
        synchronized (RESOLVE) {
            RESOLVE.remove(activity);
        }
    }

    private static int guessType(String talker, AppConfig cfg) {        if (talker != null && talker.toLowerCase(java.util.Locale.ROOT).endsWith("@chatroom")) {
            return 1;
        }
        return cfg == null || cfg.talker == null ? 0 : cfg.talker.defaultChatType;
    }

    private static void reportStatus(Activity activity, String className,
                                     TalkerResolver.Result resolved, AppConfig cfg, String from) {
        try {
            boolean mounted = FloatingWindowManager.isMounted(activity);
            String talker = resolved == null ? "" : resolved.talker;
            String status = (cfg == null ? "未知宿主" : cfg.label)
                    + (mounted ? " · 悬浮球已挂载 ✓" : " · 悬浮球挂载失败 ✗") + "\n"
                    + "页面: " + className + "\n"
                    + "通道: " + from + "\n"
                    + "会话: " + (talker.isEmpty()
                    ? "未识别（可在面板点会话那行手动填写）"
                    : talker + "\n识别来源: " + resolved.source) + "\n"
                    + "策略: " + (cfg == null ? "-" : cfg.send.strategy) + "\n"
                    + "配置来源: " + ConfigStore.source();
            if (!status.equals(sLastStatus)) {
                sLastStatus = status;
                ConfigStore.reportStatus(status);
            }
        } catch (Throwable ignored) {
        }
    }

    private static InterfaceConfig currentConfig() {
        try {
            InterfaceConfig c = ConfigStore.config();
            if (c != null) {
                return c;
            }
        } catch (Throwable ignored) {
        }
        return sInitial;
    }
}
