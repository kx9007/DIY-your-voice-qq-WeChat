package com.kx.voicehook.hook;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

import com.kx.voicehook.LogX;

/**
 * 主挂载通道：{@link Application.ActivityLifecycleCallbacks}。
 *
 * 为什么不用 hook：
 * ActivityThread 在每次 resume 时都会遍历 Application 里注册的回调，
 * 这跟宿主有没有重写 onResume、有没有调 super、类名被混淆成什么都无关，
 * 是 LSPosed 模块里最稳的“窗口出现我就知道”的入口。
 *
 * 之前 1.0.2 只挂了 Activity/Instrumentation 的方法体，一旦宿主没走到被 hook 的那个方法体，
 * 悬浮球就永远不出现 —— 这就是“连悬浮球都看不见”的根因。
 */
public final class ActivityWatcher implements Application.ActivityLifecycleCallbacks {

    private static volatile boolean sInstalled;
    private static ActivityWatcher sInstance;

    private ActivityWatcher() {
    }

    public static void install(Application app) {
        if (app == null || sInstalled) {
            return;
        }
        synchronized (ActivityWatcher.class) {
            if (sInstalled) {
                return;
            }
            sInstalled = true;
            sInstance = new ActivityWatcher();
        }
        try {
            app.registerActivityLifecycleCallbacks(sInstance);
            LogX.i("主挂载通道已注册：Application.ActivityLifecycleCallbacks");
        } catch (Throwable t) {
            sInstalled = false;
            LogX.e("注册 ActivityLifecycleCallbacks 失败（会退回方法 hook 通道）", t);
        }
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
        // 此时 decorView 已存在（onCreate 里的 setContentView 已执行完），先挂一次，
        // 减少“resume 之后才出现”的延迟感。
        HostHooks.handleResume(activity, "created");
    }

    @Override
    public void onActivityStarted(Activity activity) {
        HostHooks.handleResume(activity, "started");
    }

    @Override
    public void onActivityResumed(Activity activity) {
        HostHooks.handleResume(activity, "resumed");
    }

    @Override
    public void onActivityPaused(Activity activity) {
        try {
            FloatingWindowManager.hide(activity);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onActivityStopped(Activity activity) {
        try {
            FloatingWindowManager.hide(activity);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
        try {
            FloatingWindowManager.detach(activity);
        } catch (Throwable ignored) {
        }
    }
}
