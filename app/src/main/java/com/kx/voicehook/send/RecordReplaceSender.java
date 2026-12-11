package com.kx.voicehook.send;

import android.app.Activity;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.view.View;

import com.kx.voicehook.LogX;
import com.kx.voicehook.audio.AudioDecoder;
import com.kx.voicehook.audio.PcmUtil;
import com.kx.voicehook.audio.SilkCodec;
import com.kx.voicehook.audio.SilkUtil;
import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.MainThread;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 录音替换通道（QQ 默认，微信也可用）。
 *
 * 原理（参考开源项目 HookWxYYDemo 的 AudioRecord 方案）：
 * 1. Hook android.media.AudioRecord#read，把麦克风数据换成我们准备好的 PCM；
 * 2. 找到聊天界面的“按住 说话”按钮，模拟 ACTION_DOWN → 等待音频时长 → ACTION_UP；
 * 3. 宿主自己完成 SILK 编码和发送，因此不存在格式/版本兼容问题。
 *
 * 代价：会短暂出现录音动画，且必须在前台聊天页执行。
 */
public final class RecordReplaceSender implements VoiceSender {

    private static volatile Feeder sFeeder;
    private static volatile boolean sInstalled;
    private static volatile boolean sReplacedLogged;

    public static synchronized void install() {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        try {
            final XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    // 抓宿主录音链路的真实调用栈（仅首次）——silk_inject 拿它当类名候选，
                    // 学到以后下次发送就能走静默直发，不用再模拟按住
                    VoiceChainDiscovery.capture();
                    Feeder feeder = sFeeder;
                    if (feeder == null || param.args == null || param.args.length == 0) {
                        return;
                    }
                    try {
                        AudioRecord record = (AudioRecord) param.thisObject;
                        int rate = safeRate(record);
                        int channels = safeChannels(record);
                        Object first = param.args[0];
                        if (first instanceof byte[]) {
                            byte[] buffer = (byte[]) first;
                            int offset = intArg(param.args, 1, 0);
                            int size = intArg(param.args, 2, buffer.length - offset);
                            int written = fillBytes(feeder, buffer, offset, size, rate, channels);
                            if (written > 0) {
                                param.setResult(written);
                                noteReplaced(written, rate, channels);
                            }
                        } else if (first instanceof short[]) {
                            short[] buffer = (short[]) first;
                            int offset = intArg(param.args, 1, 0);
                            int size = intArg(param.args, 2, buffer.length - offset);
                            int written = fillShorts(feeder, buffer, offset, size, rate, channels);
                            if (written > 0) {
                                param.setResult(written);
                                noteReplaced(written * 2, rate, channels);
                            }
                        } else if (first instanceof ByteBuffer) {
                            ByteBuffer buffer = (ByteBuffer) first;
                            int size = intArg(param.args, 1, buffer.remaining());
                            byte[] tmp = new byte[Math.max(0, size)];
                            int written = fillBytes(feeder, tmp, 0, size, rate, channels);
                            if (written > 0) {
                                buffer.put(tmp, 0, written);
                                param.setResult(written);
                                noteReplaced(written, rate, channels);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            java.util.Set<?> hooks = XposedBridge.hookAllMethods(AudioRecord.class, "read", hook);
            LogX.i("AudioRecord 替换通道已安装，覆盖 " + (hooks == null ? 0 : hooks.size()) + " 个 read 重载");
        } catch (Throwable t) {
            LogX.w("安装 AudioRecord 替换失败", t);
        }
    }

    /** 只在第一次替换时打日志：确认宿主确实在读麦克风，且我们的数据已经喂进去了 */
    private static void noteReplaced(int bytes, int rate, int channels) {
        if (sReplacedLogged) {
            return;
        }
        sReplacedLogged = true;
        LogX.i("已替换录音数据（首批 " + bytes + " 字节，宿主采样率 " + rate
                + "Hz / " + channels + " 声道）—— 这样发出去的就是我们的音频");
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs) {
        return send(session, sourceAudio, silkFile, durationMs, null);
    }

    private static void report(Stage stage, String name, int percent, String detail) {
        if (stage != null) {
            stage.on(name, Math.max(0, Math.min(100, percent)), detail);
        }
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs,
                       Stage stage) {
        if (session == null || !session.isReady()) {
            return Result.fail("当前会话未识别");
        }
        if (MainThread.isMain()) {
            return Result.fail("录音替换通道不能在主线程调用");
        }
        Activity activity = session.activity;
        AppConfig app = session.app;

        File pcmFile = new File(activity.getCacheDir(), "vh_rec_" + System.currentTimeMillis() + ".pcm");
        // 提到 try 外面：catch 里要靠它做「识别为 X」的诊断，不能因为作用域丢掉关键信息
        File source = null;
        try {
            // 源可能是用户随手丢进来的任意文件：能自己解的自己解，SILK 走 native，
            // 其余交给系统解码器（失败时 AudioDecoder 会给出中文诊断）
            if (sourceAudio != null && sourceAudio.isFile() && sourceAudio.length() > 0) {
                source = sourceAudio;
            } else if (silkFile != null && silkFile.isFile() && silkFile.length() > 0) {
                source = silkFile;
            }
            if (source == null) {
                return Result.fail("没有可用的音频源");
            }
            LogX.i("发送源: " + source.getAbsolutePath() + "（" + source.length() + " 字节，"
                    + "识别为 " + AudioDecoder.sniff(source) + "）");
            report(stage, "准备音频", 15, AudioDecoder.sniff(source));
            if (SilkUtil.isSilk(source)) {
                // 系统解码器不认 SILK，这里必须自己转，否则就是
                // "IOException: Failed to instantiate extractor."
                if (!SilkCodec.ensureLoaded(activity)) {
                    return Result.fail("这是 SILK 语音（微信/QQ 格式），但本机没有 SILK 解码库："
                            + SilkCodec.loadError() + "。请先转成 wav/mp3，或改用 silk_inject 通道");
                }
                int code = new SilkCodec().silkToPcm(source.getAbsolutePath(),
                        pcmFile.getAbsolutePath(), 24000);
                if (code != 0) {
                    return Result.fail("SILK 解码失败（code=" + code + "）");
                }
            } else {
                // 解码进度占 15%~60%，按已解出的毫秒数算，不是假动画
                AudioDecoder.decodeMono(source, pcmFile, 24000, new AudioDecoder.Progress() {
                    @Override
                    public void onDecoded(long readMs, long totalMs) {
                        int pct = totalMs > 0
                                ? 15 + (int) Math.min(45L, readMs * 45L / totalMs)
                                : 35;
                        report(stage, "解码音频", pct,
                                totalMs > 0 ? String.format(java.util.Locale.US, "%.1fs / %.1fs",
                                        readMs / 1000f, totalMs / 1000f) : "");
                    }
                });
            }
            short[] samples = PcmUtil.read(pcmFile);
            if (samples.length == 0) {
                return Result.fail("PCM 为空");
            }
            install();
            report(stage, "准备录音替换", 60, "");
            return simulate(activity, app, samples, durationMs, stage);
        } catch (Throwable t) {
            LogX.w("录音替换发送失败", t);
            return Result.fail(AudioDecoder.diagnose(source, t));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            pcmFile.delete();
        }
    }

    private Result simulate(final Activity activity, final AppConfig app, short[] samples,
                            int durationMs, final Stage stage) {
        // 上限 60000 是微信对时长字段的硬校验；SILK 文件不裁剪，播放按帧走完整内容
        final int holdMs = Math.min(60000, Math.max(1200, durationMs)) + Math.max(0, app.voiceButton.longPressExtraMs);
        final Feeder feeder = new Feeder(samples, 24000);
        sFeeder = feeder;

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean settled = new AtomicBoolean(false);
        final AtomicReference<String> error = new AtomicReference<>();
        final AtomicBoolean pressed = new AtomicBoolean(false);
        final AtomicInteger attempt = new AtomicInteger(0);

        final Runnable[] step = new Runnable[1];
        step[0] = new Runnable() {
            @Override
            public void run() {
                int n = attempt.get();
                try {
                    View root = activity.getWindow().getDecorView();
                    View button = VoiceButtonFinder.find(root, app.voiceButton, activity.getPackageName());

                    if (button != null) {
                        report(stage, "找到「按住说话」", 72, "");
                    }
                    if (button == null && app.voiceButton.longStripFallback && n >= 2) {
                        // 宿主把“按住说话”改成自定义 View 了，按形状取最靠下的长条
                        button = VoiceButtonFinder.findLongStrip(root);
                        if (button != null) {
                            LogX.i("按钮按文字没找到，已用长条形状兜底: " + button.getClass().getName());
                        }
                    }

                    if (button == null) {
                        if (n == 0) {
                            // 可能当前是键盘模式，先点语音切换图标，等 700ms 再找
                            View toggle = VoiceButtonFinder.findVoiceSwitch(root, app.voiceButton.switchHints);
                            if (toggle == null) {
                                toggle = VoiceButtonFinder.findByIdNames(root,
                                        app.voiceButton.ensureVoiceModeIdNames, activity.getPackageName());
                            }
                            if (toggle != null) {
                                try {
                                    toggle.performClick();
                                } catch (Throwable ignored) {
                                }
                                LogX.i("未找到「按住说话」，已点击语音切换按钮: " + toggle.getClass().getName());
                            } else {
                                LogX.w("未找到「按住说话」，也没找到语音切换按钮");
                            }
                            attempt.set(1);
                            MainThread.postDelayed(step[0], 700);
                            return;
                        }
                        if (n == 1) {
                            // 微信切换有过渡动画，再等一轮（这一轮之后 n>=2，会走形状兜底）
                            attempt.set(2);
                            MainThread.postDelayed(step[0], 800);
                            return;
                        }
                        error.set("没找到「按住 说话」。\n请先在聊天框左下角点一下语音图标，"
                                + "让底部出现「按住 说话」，然后再点发送。\n"
                                + "（也可以把该按钮的文案加进接口文件 apps.*.voiceButton.textHints）");
                        settle(latch, settled);
                        return;
                    }

                    pressed.set(true);
                    LogX.i("开始模拟按住说话: " + button.getClass().getName() + "  hold=" + holdMs + "ms");
                    settle(latch, settled);
                    // 按住期间的进度：宿主这段时间才在编码，按时间推进到 95%
                    report(stage, "按住说话·宿主编码中", 78,
                            String.format(java.util.Locale.US, "%.1fs", holdMs / 1000f));
                    final long holdStart = System.currentTimeMillis();
                    final long hold = holdMs;
                    final Runnable tick = new Runnable() {
                        @Override
                        public void run() {
                            long elapsed = System.currentTimeMillis() - holdStart;
                            if (elapsed >= hold || !pressed.get()) {
                                return;
                            }
                            int pct = 78 + (int) Math.min(17L, elapsed * 17L / Math.max(1L, hold));
                            report(stage, "按住说话·宿主编码中", pct,
                                    String.format(java.util.Locale.US, "%.1fs / %.1fs",
                                            elapsed / 1000f, hold / 1000f));
                            MainThread.postDelayed(this, 250);
                        }
                    };
                    MainThread.postDelayed(tick, 250);
                    VoiceButtonFinder.pressAndRelease(button, holdMs, new Runnable() {
                        @Override
                        public void run() {
                            report(stage, "宿主发送中", 96, "");
                            MainThread.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    if (sFeeder == feeder) {
                                        sFeeder = null;
                                    }
                                }
                            }, 1500);
                        }
                    });
                } catch (Throwable t) {
                    LogX.w("模拟按住说话失败", t);
                    error.set(t.getClass().getSimpleName() + ": " + t.getMessage());
                    settle(latch, settled);
                }
            }
        };

        MainThread.post(step[0]);
        try {
            latch.await(holdMs + 9000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        if (!pressed.get()) {
            sFeeder = null;
            if (settled.compareAndSet(false, true)) {
                // 超时退出：把后续计划的重试也停掉
                attempt.set(9);
            }
            String msg = error.get();
            return Result.fail(msg == null ? "未能触发录音（界面未就绪）" : msg);
        }
        return Result.ok("正在模拟按住说话 " + String.format(java.util.Locale.CHINA, "%.1f", holdMs / 1000f)
                + "s，由宿主自己编码并发送。静默直发的类名已随本次录音自动学习，下次发送会自动切换");
    }

    /** 只有第一次到达终态时才放行，避免重试过程中提前返回 */
    private static void settle(CountDownLatch latch, AtomicBoolean settled) {
        if (settled.compareAndSet(false, true)) {
            latch.countDown();
        }
    }

    // ---------------- PCM 注入 ----------------

    private static final class Feeder {
        private final short[] src;
        private final int srcRate;
        private double pos;
        private boolean finished;
        private long fedFrames;
        private boolean fedLogged;

        Feeder(short[] src, int srcRate) {
            this.src = src;
            this.srcRate = Math.max(8000, srcRate);
            this.finished = src.length == 0;
        }

        void fill(short[] out, int frames, int dstRate, int channels) {
            double step = (double) srcRate / Math.max(8000, dstRate);
            for (int i = 0; i < frames; i++) {
                short value = 0;
                if (!finished) {
                    int i0 = (int) pos;
                    if (i0 >= src.length - 1) {
                        finished = true;
                    } else {
                        int i1 = i0 + 1;
                        double frac = pos - i0;
                        value = (short) (src[i0] + (src[i1] - src[i0]) * frac);
                        pos += step;
                    }
                } else if (!fedLogged) {
                    // 源 PCM 已全部喂完：打一条诊断日志，验收时用它确认
                    // 「PCM 喂入」环节真的完成了（之后宿主继续读到的都是静音）
                    fedLogged = true;
                    LogX.i("录音数据喂入完成: 共 " + fedFrames + " 帧（"
                            + String.format(java.util.Locale.US, "%.1f", fedFrames * 1000d / dstRate)
                            + "ms @ " + dstRate + "Hz / " + channels + "声道），源长度 "
                            + src.length + " 帧");
                }
                for (int c = 0; c < channels; c++) {
                    out[i * channels + c] = value;
                }
            }
            fedFrames += frames;
        }
    }

    private static int fillBytes(Feeder feeder, byte[] buffer, int offset, int size, int rate, int channels) {
        int ch = Math.max(1, channels);
        int frameBytes = 2 * ch;
        int frames = size / frameBytes;
        if (frames <= 0) {
            return 0;
        }
        short[] tmp = new short[frames * ch];
        feeder.fill(tmp, frames, rate, ch);
        int limit = Math.min(size, frames * frameBytes);
        int written = 0;
        for (int i = 0; i < frames; i++) {
            for (int c = 0; c < ch; c++) {
                int index = offset + i * frameBytes + c * 2;
                if (index + 1 >= buffer.length) {
                    return written;
                }
                short value = tmp[i * ch + c];
                buffer[index] = (byte) (value & 0xFF);
                buffer[index + 1] = (byte) ((value >> 8) & 0xFF);
                written += 2;
                if (written >= limit) {
                    return written;
                }
            }
        }
        return written;
    }

    private static int fillShorts(Feeder feeder, short[] buffer, int offset, int size, int rate, int channels) {
        int ch = Math.max(1, channels);
        int frames = Math.min(size / ch, (buffer.length - offset) / ch);
        if (frames <= 0) {
            return 0;
        }
        short[] tmp = new short[frames * ch];
        feeder.fill(tmp, frames, rate, ch);
        System.arraycopy(tmp, 0, buffer, offset, frames * ch);
        return frames * ch;
    }

    private static int intArg(Object[] args, int index, int def) {
        if (args != null && index < args.length && args[index] instanceof Integer) {
            return (Integer) args[index];
        }
        return def;
    }

    private static int safeRate(AudioRecord record) {
        try {
            int rate = record.getSampleRate();
            if (rate > 0) {
                return rate;
            }
        } catch (Throwable ignored) {
        }
        return 16000;
    }

    private static int safeChannels(AudioRecord record) {
        try {
            int channels = record.getChannelCount();
            if (channels > 0) {
                return channels;
            }
        } catch (Throwable ignored) {
        }
        try {
            int config = record.getChannelConfiguration();
            return config == AudioFormat.CHANNEL_IN_STEREO ? 2 : 1;
        } catch (Throwable ignored) {
        }
        return 1;
    }
}
