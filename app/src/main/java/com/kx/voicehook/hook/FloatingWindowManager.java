package com.kx.voicehook.hook;

import android.app.Activity;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.ui.FloatingWindow;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * 每个 Activity 一颗悬浮球，Activity 销毁时释放。
 *
 * 对外只暴露两个动作：attachOrUpdate（幂等）和 hide/detach。
 * 多路挂载通道会重复调用 attachOrUpdate，所以这里不假设调用次数。
 */
public final class FloatingWindowManager {

    private static final Map<Activity, FloatingWindow> WINDOWS = new WeakHashMap<>();

    private static volatile boolean sAnnounced;

    private FloatingWindowManager() {
    }

    public static synchronized void attachOrUpdate(Activity activity, ChatSession session) {
        if (activity == null) {
            return;
        }
        com.kx.voicehook.source.JsSource.setAppContext(activity);
        FloatingWindow window = WINDOWS.get(activity);
        if (window == null) {
            try {
                window = new FloatingWindow(activity, session);
                WINDOWS.put(activity, window);
                window.attach();
                if (!sAnnounced) {
                    sAnnounced = true;
                    announce(activity);
                }
            } catch (Throwable t) {
                LogX.e("创建悬浮球失败: " + activity.getClass().getName(), t);
                return;
            }
        } else {
            if (session != null) {
                window.updateSession(session);
            }
            window.setVisible(true);
            // 宿主切换页面/重建 decorView 时球会丢父容器，这里补挂
            window.ensureAttached();
        }
    }

    /**
     * 第一次挂上时在宿主里弹一条 toast —— 用户能立刻确认“模块真的活了”，
     * 不用去猜球在哪。
     */
    private static void announce(Activity activity) {
        try {
            FloatingWindow.toast(activity, "VoiceHook 助手已就绪：点击右侧头像悬浮球");
        } catch (Throwable ignored) {
        }
    }

    public static synchronized boolean isMounted(Activity activity) {
        FloatingWindow window = WINDOWS.get(activity);
        return window != null && window.isMounted();
    }

    /**
     * 重新解析当前会话（用户切了聊天、或球挂在非聊天页时点开了面板）。
     * 幂等：走到 {@link #attachOrUpdate} 只是更新 session 并把球补挂回去。
     */
    public static void refreshSession(Activity activity) {
        if (activity == null) {
            return;
        }
        // 用户点球就要一次“当前真相”，不能吃 700ms 的短缓存（否则切会话后还是上一个）
        HostHooks.invalidate(activity);
        HostHooks.handleResume(activity, "refresh");
    }

    public static synchronized void hide(Activity activity) {
        FloatingWindow window = WINDOWS.get(activity);
        if (window != null) {
            window.setVisible(false);
        }
    }

    public static synchronized void detach(Activity activity) {
        FloatingWindow window = WINDOWS.remove(activity);
        if (window != null) {
            window.destroy();
        }
    }

    public static synchronized int count() {
        return WINDOWS.size();
    }
}
