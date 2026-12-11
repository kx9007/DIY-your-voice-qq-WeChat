package com.kx.voicehook.send;

import android.content.Context;

import com.kx.voicehook.LogX;
import com.kx.voicehook.audio.AudioDecoder;
import com.kx.voicehook.audio.SilkConverter;
import com.kx.voicehook.core.ChatSession;

import java.io.File;

/**
 * 「本地音频文件 → 一条语音」的统一出口。
 *
 * 悬浮窗的搜索发送和脚本发送走的是同一条路：这里只负责决定要不要先转 SILK，
 * 真正的宿主调用在 {@link SilkInjectSender} / {@link RecordReplaceSender} 里。
 *
 * 抽出来是有原因的：脚本通道如果自己再写一遍，两条路线的 duration 计算、临时文件
 * 清理很容易走偏 —— 出现「悬浮窗能发、脚本发不出」这种互相矛盾的 bug。
 */
public final class SendPipeline {

    /** 阶段回调（在调用线程上触发，通常是工作线程，UI 需要自己切主线程） */
    public interface Stage {
        void on(String stage);
    }

    private static final Stage NONE = new Stage() {
        @Override
        public void on(String stage) {
        }
    };

    private SendPipeline() {
    }

    public static int resolveDuration(ChatSession session, long hintMs, File audio) {
        if (session != null && session.app != null && session.app.send.useFixedDuration()) {
            return session.app.send.fixedDurationMs;
        }
        long duration = hintMs > 0L ? hintMs : AudioDecoder.probeDurationMs(audio);
        if (duration <= 0L) {
            duration = 3000L;
        }
        // 时长字段上限按 send.durationCapMs：微信默认 60000（1.0.80 实证 191340ms
        // 会让首传和重发都失败），文件本身不裁剪，按 SILK 帧仍可播放完整内容；
        // 0=按真实时长，仅供其它宿主/对照实验
        int cap = session.app.send.durationCapMs > 0
                ? session.app.send.durationCapMs : Integer.MAX_VALUE;
        return (int) Math.max(1000L, Math.min(duration, cap));
    }

    /**
     * @param durationMs 期望时长；≤0 表示按音频实际时长（或接口文件里的固定值）
     */
    public static VoiceSender.Result sendVoice(Context ctx, ChatSession session, File audio,
                                               int durationMs, Stage stage) {
        if (session == null || !session.isReady()) {
            return VoiceSender.Result.fail("会话未识别");
        }
        if (audio == null || !audio.isFile() || audio.length() <= 0) {
            return VoiceSender.Result.fail("音频文件不存在或为空");
        }
        Stage cb = stage == null ? NONE : stage;
        int duration = resolveDuration(session, durationMs, audio);
        try {
            if (session.app.isSilentSend()) {
                cb.on("转 SILK…");
                SilkConverter.Result silk = SilkConverter.convert(ctx, audio, session.app.silk,
                        ctx.getCacheDir());
                int use = session.app.send.useFixedDuration() ? session.app.send.fixedDurationMs : silk.durationMs;
                cb.on("发送中…");
                VoiceSender.Result result = SenderFactory.create(session.app)
                        .send(session, audio, silk.file, use);
                if (silk.temp && silk.file != null) {
                    //noinspection ResultOfMethodCallIgnored
                    silk.file.delete();
                }
                return result;
            }
            // record_replace 不需要本地 SILK：宿主自己编码，这里只准备 PCM
            cb.on("准备 PCM…");
            return SenderFactory.create(session.app).send(session, audio, null, duration);
        } catch (Throwable t) {
            LogX.w("发送失败", t);
            return VoiceSender.Result.fail(AudioDecoder.diagnose(audio, t));
        }
    }

    public static VoiceSender.Result sendImage(ChatSession session, File image) {
        if (session == null || !session.isReady()) {
            return VoiceSender.Result.fail("会话未识别");
        }
        if (image == null || !image.isFile() || image.length() <= 0) {
            return VoiceSender.Result.fail("图片文件不存在或为空");
        }
        return ImageSender.send(session, image);
    }
}
