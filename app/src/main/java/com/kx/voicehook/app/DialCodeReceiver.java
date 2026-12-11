package com.kx.voicehook.app;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

/**
 * 拨号盘密令入口：桌面图标被「隐藏桌面图标」开关藏起来后，
 * 在系统拨号盘输入 {@code *#*#112233#*#*} 会触发这条广播，
 * 这里负责恢复桌面图标并打开主界面。
 *
 * <p>系统对 SECRET_CODE 广播的处理：拨号盘输入后直接发给声明的 receiver，
 * 不需要任何权限，被隐藏的组件是 launcher Activity 而不是 receiver，
 * 所以即使图标被禁用这里也照常收到。
 */
public final class DialCodeReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null
                || !"android.provider.Telephony.SECRET_CODE".equals(intent.getAction())) {
            return;
        }
        try {
            ComponentName cn = new ComponentName(context, MainActivity.class);
            PackageManager pm = context.getPackageManager();
            if (pm.getComponentEnabledSetting(cn)
                    != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                pm.setComponentEnabledSetting(cn,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP);
            }
            Intent main = new Intent(context, MainActivity.class);
            main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            context.startActivity(main);
        } catch (Throwable ignored) {
        }
    }
}
