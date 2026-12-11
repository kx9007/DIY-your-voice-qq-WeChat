package com.kx.voicehook.app;

/**
 * 模块激活自检标记。
 * 模块 App 进程里它永远返回 false；被 Xposed 加载后 SelfHook 会把它改成 true。
 */
public final class Status {

    public static boolean isActive() {
        return false;
    }
}
