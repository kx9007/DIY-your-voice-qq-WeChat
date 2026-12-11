package com.kx.voicehook.send;

import com.kx.voicehook.core.ChatSession;

import java.io.File;

/**
 * 语音发送通道。
 *
 * 两条实现：
 * - SilkInjectSender：把转好的 SILK 文件直接塞进宿主发送链（微信默认）
 * - RecordReplaceSender：Hook AudioRecord 喂 PCM + 模拟“按住说话”，由宿主自己编码（QQ 默认）
 */
public interface VoiceSender {

    /**
     * 发送阶段进度：percent 0~100，stage 是一句话（"写入语音目录" / "已交给微信发送" ...）。
     * 回调在工作线程；实现里应尽量上报真实子步骤，而不是假动画。
     */
    interface Stage {
        void on(String stage, int percent, String detail);
    }

    Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs);

    /** 带进度的发送；默认忽略进度，老实现不用改 */
    default Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs,
                        Stage stage) {
        return send(session, sourceAudio, silkFile, durationMs);
    }

    final class Result {
        public final boolean ok;
        public final String message;

        private Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }

        public static Result ok(String message) {
            return new Result(true, message);
        }

        public static Result fail(String message) {
            return new Result(false, message);
        }
    }
}
