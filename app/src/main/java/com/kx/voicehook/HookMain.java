package com.kx.voicehook;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;

import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ConfigStore;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.InterfaceConfig;
import com.kx.voicehook.hook.HostHooks;
import com.kx.voicehook.hook.SelfHook;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 模块入口（assets/xposed_init -> com.kx.voicehook.HookMain）。
 *
 * 结构遵循 LSPosed 模块的标准写法：
 * - 实现 {@link IXposedHookZygoteInit} 拿 modulePath（读内置 assets 用）
 * - 实现 {@link IXposedHookLoadPackage}，在作用域内的进程里初始化
 * - 初始化时机挂两路：Application#onCreate（常规）与 Activity#onCreate（兜底，
 *   应对宿主 Application 不调 super 的极端情况）
 *
 * 1.0.3 起不再按进程名过滤：微信/QQ 的界面进程各版本不固定，
 * 一旦过滤错，模块就静默地什么都不做。多进程各挂一份没有副作用，
 * 悬浮球的 Activity 回调只会在真正有界面的进程里触发。
 */
public class HookMain implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    private static volatile boolean sBooted;

    @Override
    public void initZygote(StartupParam startupParam) {
        HostEnv.setModulePath(startupParam == null ? null : startupParam.modulePath);
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lp) {
        if (lp == null || lp.packageName == null) {
            return;
        }
        if (Constants.MODULE_PKG.equals(lp.packageName)) {
            SelfHook.install(lp);
            return;
        }
        if (!lp.packageName.startsWith(Constants.WECHAT_PKG)
                && !lp.packageName.startsWith(Constants.QQ_PKG)) {
            return;
        }

        XposedBridge.log("[VoiceHook] 模块被注入进程: " + lp.packageName
                + " / " + lp.processName);

        // ① 常规入口：Application.onCreate 之后初始化（此时 Context / ClassLoader 都就绪）
        try {
            XposedBridge.hookAllMethods(Application.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof Application) {
                        boot((Application) param.thisObject, lp);
                    }
                }
            });
        } catch (Throwable t) {
            LogX.e("hook Application.onCreate 失败", t);
        }

        // ② 系统必经点兜底
        try {
            XposedBridge.hookAllMethods(Instrumentation.class, "callApplicationOnCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object arg = param.args != null && param.args.length > 0 ? param.args[0] : null;
                            if (arg instanceof Application) {
                                boot((Application) arg, lp);
                            }
                        }
                    });
        } catch (Throwable t) {
            LogX.w("hook Instrumentation.callApplicationOnCreate 失败", t);
        }

        // ③ 最后的兜底：第一个 Activity 起来时，也能拿到 Application 完成初始化
        try {
            XposedBridge.hookAllMethods(Activity.class, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    Application app = ((Activity) param.thisObject).getApplication();
                    if (app != null) {
                        boot(app, lp);
                    }
                }
            });
        } catch (Throwable t) {
            LogX.w("hook Activity.onCreate 失败", t);
        }
    }

    private static void boot(Application app, XC_LoadPackage.LoadPackageParam lp) {
        if (app == null || sBooted) {
            return;
        }
        synchronized (HookMain.class) {
            if (sBooted) {
                return;
            }
            sBooted = true;
        }
        try {
            HostEnv.init(app, lp.classLoader, lp.packageName, lp.processName);
            ConfigStore.init(app);

            InterfaceConfig config = ConfigStore.config();
            AppConfig appConfig = null;
            if (config != null) {
                appConfig = config.appForPackage(lp.packageName);
                if (appConfig == null) {
                    boolean wechat = lp.packageName.startsWith(Constants.WECHAT_PKG);
                    appConfig = config.app(wechat ? Constants.APP_WECHAT : Constants.APP_QQ);
                }
            }

            String label = appConfig == null ? lp.packageName : appConfig.label;
            LogX.i("================ VoiceHook " + Constants.VERSION_NAME + " 已就绪 ================");
            LogX.i("  宿主: " + label + " (" + lp.packageName + " / " + lp.processName + ")");
            LogX.i("  策略: " + (appConfig == null ? "-" : appConfig.send.strategy)
                    + "   配置来源: " + ConfigStore.source());
            boolean strict = config != null && config.onlyChatPages();
            LogX.i("  挂球页面: " + (strict
                    ? "仅白名单页面（微信=LauncherUI/聊天页；二级页面不挂，防黑块）"
                    : "任意页面（onlyChatPages=false）"));
            LogX.i("  脚本目录: " + new java.io.File(app.getFilesDir(), "voicehook/scripts"));
            LogX.i("=======================================================");

            ConfigStore.reportStatus((appConfig == null ? label : appConfig.label)
                    + " · 已注入进程 ✓\n"
                    + "进程: " + lp.processName + "\n"
                    + "策略: " + (appConfig == null ? "-" : appConfig.send.strategy) + "\n"
                    + "配置来源: " + ConfigStore.source() + "\n"
                    + "等待 Activity 出现以挂载悬浮球…");

            // 配置为空也照样安装挂载通道，先让球出来，发送再慢慢配
            HostHooks.install(app, config);
        } catch (Throwable t) {
            LogX.e("模块初始化失败", t);
            sBooted = false;
        }
    }
}
