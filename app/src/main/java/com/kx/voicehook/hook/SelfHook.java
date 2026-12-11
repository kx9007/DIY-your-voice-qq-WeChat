package com.kx.voicehook.hook;

import com.kx.voicehook.LogX;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 模块自身激活自检：宿主是模块 App 时 hook 掉 Status.isActive() 让它返回 true。
 */
public final class SelfHook {

    private SelfHook() {
    }

    public static void install(XC_LoadPackage.LoadPackageParam lp) {
        try {
            XposedHelpers.findAndHookMethod("com.kx.voicehook.app.Status", lp.classLoader, "isActive",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            param.setResult(true);
                        }
                    });
        } catch (Throwable t) {
            LogX.w("模块自检 hook 失败（通常不影响使用）: " + t);
        }
    }
}
