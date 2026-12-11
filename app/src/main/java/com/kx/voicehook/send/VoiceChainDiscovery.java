package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.HostEnv;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 语音链路自学习（1.0.15）。
 *
 * 接口文件里的类名赶不上微信改版 —— 与其猜，不如抓现行：
 * 宿主自己录音时必然要读 AudioRecord，我们在 read hook 里抓一次调用栈，
 * 宿主包内的调用链类名就是这个版本真实在用的录音链路。
 * SilkInjectSender 解析类时会优先试这些“抓到现行”的类。
 *
 * 触发时机：用户手动长按发一条真实语音，或模块模拟按住说话的任意一次录音。
 */
public final class VoiceChainDiscovery {

    private static final CopyOnWriteArrayList<String> CLASSES = new CopyOnWriteArrayList<>();
    private static volatile boolean sCaptured;
    private static volatile boolean sLogged;

    private VoiceChainDiscovery() {
    }

    /** 在 AudioRecord.read 的 hook 里调用：抓宿主调用栈（仅第一次生效） */
    public static void capture() {
        if (sCaptured) {
            return;
        }
        sCaptured = true;
        try {
            String hostPkg = HostEnv.pkg();
            if (hostPkg == null || hostPkg.isEmpty()) {
                return;
            }
            StackTraceElement[] stack = new Throwable("voicehook-discover").getStackTrace();
            List<String> found = new ArrayList<>();
            for (StackTraceElement e : stack) {
                String cls = e.getClassName();
                // 宿主包内的帧才有效；去掉 hook 自身 / xposed 桥接帧
                if (cls.startsWith(hostPkg) && !found.contains(cls) && found.size() < 12) {
                    found.add(cls);
                }
            }
            if (found.isEmpty()) {
                // 宿主可能走了别的包名，重置允许下次再试
                sCaptured = false;
                return;
            }
            CLASSES.addAll(found);
            if (!sLogged) {
                sLogged = true;
                LogX.i("语音链路已学习（" + found.size() + " 个宿主类）: " + found);
            }
        } catch (Throwable ignored) {
            sCaptured = false;
        }
    }

    /** 已学习的宿主类名（可能为空） */
    public static List<String> learnedClasses() {
        return CLASSES;
    }
}
