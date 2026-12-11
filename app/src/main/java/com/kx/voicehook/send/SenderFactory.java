package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.AppConfig;

/**
 * 按接口文件里的 strategy 选择发送通道。
 *
 * silk_inject 实例做了缓存：它内部会 hook 发送队列来捕获实例，
 * 每次发送都 new 一个会重复挂 hook。
 * silk_inject 初始化失败（宿主版本类名对不上）时自动回退 record_replace，
 * 让发送不中断；类扫描结果每次发送会重试，宿主链路就绪后自动切回静默直发。
 */
public final class SenderFactory {

    private static volatile SilkInjectSender sSilkSender;
    private static volatile String sSilkKey;
    private static volatile NativeTaskSender sNativeSender;
    private static volatile QqSilkInjectSender sQqSender;
    private static volatile String sQqKey;

    /** native_task（8.0.80 专用直发链路）是否已就绪，用于适配状态展示 */
    public static boolean nativeTaskReady() {
        return sNativeSender != null;
    }

    private SenderFactory() {
    }

    public static VoiceSender create(AppConfig cfg) {
        if (cfg == null) {
            RecordReplaceSender.install();
            return new RecordReplaceSender();
        }
        // 静默直发：native_task（8.0.80 专用链路）优先，失败再试 silk_inject（通用五步链），
        // 都不行才回退 record_replace（模拟按住，兼容一切版本）
        if (cfg.isSilentSend()) {
            String key = cfg.key + "|" + cfg.send.strategy + "|"
                    + (cfg.send.steps == null ? "" : cfg.send.steps.toString());
            if (cfg.isNativeTask()) {
                VoiceSender cached = sNativeSender;
                if (cached != null) {
                    return cached;
                }
                NativeTaskSender nativeSender = new NativeTaskSender();
                nativeSender.init();
                if (nativeSender.initError() == null) {
                    sNativeSender = nativeSender;
                    return nativeSender;
                }
                LogX.w("native_task 初始化失败，回退 silk_inject: " + nativeSender.initError());
            }
            // QQ NT 直发（捕获-复用 Contact + PttElement）：QQ 宿主优先走这条，
            // 初始化失败（类名对不上/宿主非 NT）才退回微信同款五步链扫描
            if (cfg.isQq() && cfg.isSilkInject()) {
                QqSilkInjectSender cachedQq = sQqSender;
                if (cachedQq != null && key.equals(sQqKey)) {
                    return cachedQq;
                }
                QqSilkInjectSender qqSender = new QqSilkInjectSender(cfg);
                qqSender.init();
                if (qqSender.initError() == null) {
                    synchronized (SenderFactory.class) {
                        sQqSender = qqSender;
                        sQqKey = key;
                    }
                    return qqSender;
                }
                LogX.w("QQ NT 直发初始化失败，回退微信五步链扫描: " + qqSender.initError());
            }
            SilkInjectSender cachedSilk = sSilkSender;
            if (cachedSilk != null && key.equals(sSilkKey)) {
                return cachedSilk;
            }
            SilkInjectSender sender = new SilkInjectSender(cfg);
            sender.init();
            if (sender.initError() == null) {
                synchronized (SenderFactory.class) {
                    sSilkSender = sender;
                    sSilkKey = key;
                }
                return sender;
            }
            // 初始化失败：不缓存，回退 record_replace（下次发送会重试扫描，
            // 一旦命中就自动切回静默直发）
            LogX.w("silk_inject 初始化失败，本次回退 record_replace: " + sender.initError());
        }
        RecordReplaceSender.install();
        return new RecordReplaceSender();
    }
}
