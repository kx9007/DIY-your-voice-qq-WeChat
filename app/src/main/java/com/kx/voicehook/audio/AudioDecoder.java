package com.kx.voicehook.audio;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Locale;

/**
 * 任意音频（mp3/m4a/aac/flac/ogg/wav/amr）解码成 16bit 单声道 PCM。
 *
 * 优先自己解析 WAV（快、无依赖、不受系统支持范围限制），其余走 MediaExtractor + MediaCodec，
 * 输出格式可能是 16bit 也可能是 float，两种都处理。
 *
 * 1.0.7 起：容器靠魔数识别而不是扩展名；WAV 支持 8/16/24/32bit 与 32bit float；
 * 解码失败时给出「这个文件到底是什么」的中文诊断，而不是把
 * {@code IOException: Failed to instantiate extractor.} 原样丢给用户。
 */
public final class AudioDecoder {

    public static final class Pcm {
        public final File file;
        public final int sampleRate;
        public final int channels;
        public final long durationMs;

        Pcm(File file, int sampleRate, int channels, long durationMs) {
            this.file = file;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.durationMs = durationMs;
        }
    }

    private AudioDecoder() {
    }

    public static Pcm decode(File source, File outPcm, int targetRate) throws Exception {
        if (source == null || !source.isFile() || source.length() <= 0) {
            throw new IllegalArgumentException("音频文件不存在或为空");
        }
        int rate = Math.max(8000, Math.min(48000, targetRate));

        WavData wav = tryReadWav(source);
        short[] samples;
        int srcRate;
        if (wav != null) {
            samples = wav.samples;
            srcRate = wav.sampleRate;
        } else {
            Decoded decoded = decodeWithMediaCodec(source);
            samples = decoded.samples;
            srcRate = decoded.sampleRate;
        }
        if (samples.length == 0) {
            throw new IllegalStateException("解码后没有音频数据（文件可能只有标签没有声音）");
        }

        short[] resampled = PcmUtil.resample(samples, srcRate, rate);
        PcmUtil.write(outPcm, resampled);
        return new Pcm(outPcm, rate, 1, PcmUtil.durationMs(resampled, rate));
    }

    /** 解码进度回调：readMs 是已解码出的音频时长，totalMs 是预估总时长（≤0 表示未知） */
    public interface Progress {
        void onDecoded(long readMs, long totalMs);
    }

    /**
     * 解码到内存并回报进度（不落 PCM 文件）。
     *
     * 用在「边解码边统计已解出多少毫秒」的进度条上：喂进去的每个压缩包都带时间戳，
     * 所以这里不需要先知道总长也能算出真实百分比；总长只用于显示 "3.0s / 12.4s"。
     */
    public static Pcm decodeMono(File source, File outPcm, int targetRate, Progress progress)
            throws Exception {
        if (source == null || !source.isFile() || source.length() <= 0) {
            throw new IllegalArgumentException("音频文件不存在或为空");
        }
        int rate = Math.max(8000, Math.min(48000, targetRate));
        long totalMs = probeDurationMs(source);

        WavData wav = tryReadWav(source);
        short[] samples;
        int srcRate;
        if (wav != null) {
            samples = wav.samples;
            srcRate = wav.sampleRate;
            if (progress != null) {
                progress.onDecoded(PcmUtil.durationMs(samples, srcRate), totalMs);
            }
        } else {
            Decoded decoded = decodeWithMediaCodec(source, progress, totalMs);
            samples = decoded.samples;
            srcRate = decoded.sampleRate;
        }
        if (samples.length == 0) {
            throw new IllegalStateException("解码后没有音频数据（文件可能只有标签没有声音）");
        }
        short[] resampled = PcmUtil.resample(samples, srcRate, rate);
        PcmUtil.write(outPcm, resampled);
        return new Pcm(outPcm, rate, 1, PcmUtil.durationMs(resampled, rate));
    }

    public static long probeDurationMs(File file) {
        if (file == null || !file.isFile()) {
            return 0L;
        }
        // 系统解码器不认 SILK，先自己算一遍
        if (SilkUtil.isSilk(file)) {
            long d = SilkUtil.durationMs(file);
            if (d > 0L) {
                return d;
            }
        }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (value != null) {
                return Long.parseLong(value);
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignored) {
            }
        }
        return 0L;
    }

    // ---------------- 格式识别 ----------------

    /**
     * 看文件头说明「这是什么东西」。失败提示要能让人一眼知道该改什么，
     * 所以这里返回的是给人看的中文，而不是 mime。
     */
    public static String sniff(File file) {
        if (file == null || !file.isFile()) {
            return "文件不存在";
        }
        if (file.length() == 0L) {
            return "空文件";
        }
        byte[] h = readHead(file, 32);
        if (h == null) {
            // 分区存储下这是高频原因：文件明明「在」，宿主进程就是读不到内容
            return "读不出来（宿主没有这个路径的读取权限，或文件正被别的进程占用）";
        }
        if (h.length < 4) {
            return "太短，读不出文件头";
        }
        int n = h.length;

        if (startsWith(h, "#!SILK") || (n > 10 && (h[0] & 0xFF) == 0x02 && startsWith(h, 1, "#!SILK"))) {
            return "SILK 语音（微信/QQ 专用格式）";
        }
        if (n >= 12 && ascii(h, 0, 4).equals("RIFF") && ascii(h, 8, 4).equals("WAVE")) {
            return "WAV";
        }
        if (n >= 4 && ascii(h, 0, 4).equals("fLaC")) {
            return "FLAC";
        }
        if (n >= 4 && ascii(h, 0, 4).equals("OggS")) {
            return "OGG / Opus";
        }
        if (n >= 8 && ascii(h, 4, 4).equals("ftyp")) {
            return "M4A / MP4";
        }
        if (n >= 5 && ascii(h, 0, 5).equals("#!AMR")) {
            return "AMR";
        }
        if (n >= 3 && ascii(h, 0, 3).equals("ID3")) {
            return "MP3";
        }
        if (n >= 2 && (h[0] & 0xFF) == 0xFF && ((h[1] & 0xE0) == 0xE0)) {
            int b1 = h[1] & 0xFF;
            // ADTS 的 layer 位是 00，MPEG 音频是 01/10/11
            return ((b1 & 0x06) == 0) ? "AAC（ADTS 裸流）" : "MP3";
        }
        if (n >= 4 && ascii(h, 0, 4).equals("MAC ")) {
            return "APE";
        }
        if (n >= 4 && (h[0] & 0xFF) == 0x30 && (h[1] & 0xFF) == 0x26
                && (h[2] & 0xFF) == 0xB2 && (h[3] & 0xFF) == 0x75) {
            return "WMA / ASF";
        }
        if (n >= 4 && (h[0] & 0xFF) == 0x89 && ascii(h, 1, 3).equals("PNG")) {
            return "PNG 图片";
        }
        if (n >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) {
            return "JPEG 图片";
        }
        if (n >= 4 && ascii(h, 0, 4).equals("GIF8")) {
            return "GIF 图片";
        }
        if (n >= 4 && ascii(h, 0, 2).equals("PK")) {
            return "ZIP / APK 压缩包";
        }
        String text = ascii(h, 0, Math.min(16, n)).trim().toLowerCase(Locale.US);
        if (text.startsWith("<!doctype") || text.startsWith("<html") || text.startsWith("<?xml")) {
            return "网页 HTML（多半是下载失败，拿到的是错误页）";
        }
        if (text.startsWith("{") || text.startsWith("[")) {
            return "JSON 文本（接口返回的错误信息，不是音频）";
        }
        return "未知格式";
    }

    /**
     * 把底层异常翻成人话。message 为空时不要只留一个类名 —— 那对用户毫无信息量。
     */
    public static String explain(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String msg = t.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            Throwable cause = t.getCause();
            if (cause != null && cause.getMessage() != null && !cause.getMessage().trim().isEmpty()) {
                msg = cause.getMessage();
            }
        }
        if (msg == null || msg.trim().isEmpty()) {
            return t.getClass().getSimpleName();
        }
        // 已经是本类生成的中文诊断（unsupported 会在末尾追加一句英文原文用于排查），
        // 这里必须原样返回 —— 否则「识别为 网页 HTML」这种关键信息会被下面的兜底覆盖掉
        if (containsCjk(msg)) {
            return msg;
        }
        String lower = msg.toLowerCase(Locale.US);
        if (lower.contains("failed to instantiate extractor")) {
            return "系统媒体解码器不支持这个文件（可能不是音频，或容器格式太少见）。"
                    + "把它转成 mp3 / wav 再试";
        }
        if (lower.contains("no audio track")) {
            return "这个文件里没有音频轨（只有视频/字幕）";
        }
        return msg;
    }

    /**
     * 解码失败时的最终诊断。和 explain() 的区别：
     * 只要手上有源文件，就**一定**把「识别为 X / 字节数」带出来，
     * 不允许任何一个异常分支把它降级成「系统不支持这个文件，转 mp3 再试」这种没用的翻译。
     * 调用方应在解码步骤的 catch 里用它（而不是 explain）。
     */
    public static String diagnose(File source, Throwable t) {
        String base = explain(t);
        if (source == null || !source.isFile()) {
            return base;
        }
        // unsupported() 已经是详细版（同时也带了底层原因），不要重复拼
        if (base.contains("识别为「")) {
            return base;
        }
        String kind = sniff(source);
        StringBuilder sb = new StringBuilder(220);
        sb.append("无法解码这个音频：系统识别为「").append(kind).append("」，")
                .append(source.length()).append(" 字节，文件名 ").append(source.getName());
        if (kind.startsWith("SILK")) {
            sb.append("。SILK 是微信/QQ 的语音格式，系统解码器不认：")
                    .append("改用 silk_inject 通道，或先转成 wav/mp3");
        } else if (kind.startsWith("网页") || kind.startsWith("JSON")) {
            sb.append("。这不是音频 —— 下载链接返回了错误页/鉴权页，检查 URL 与请求头");
        } else if (kind.startsWith("PNG") || kind.startsWith("JPEG")
                || kind.startsWith("GIF") || kind.startsWith("BMP")) {
            sb.append("。这是图片，应该走发图通道");
        } else if (kind.startsWith("空文件")) {
            sb.append("。下载或导出没有成功");
        } else if (kind.startsWith("读不出来")) {
            sb.append("。宿主对这个路径没有读权限（分区存储），把它放到模块私有目录或脚本同目录");
        }
        // explain() 的兜底那句（"系统媒体解码器不支持…转成 mp3/wav"）对被识别成 WAV/MP3 的
        // 文件是误导：它本来就是 wav。这种情况要说清「其实认得出格式，是内容坏了」。
        boolean genericBase = base.startsWith("系统媒体解码器不支持");
        if (genericBase) {
            // 兜底那句到此为止：上面已经有按识别结果给出的结论了，再贴一遍只会干扰阅读
            if (!isKnownAudioKind(kind)) {
                // 非音频（网页/SILK/图片/空文件…）：上面已经说清了，不再追加
            } else if (kind.startsWith("WAV")) {
                sb.append("。模块自己的 WAV 解析也没成功：文件很可能被截断，")
                        .append("或 data 块的位深/声道信息异常");
            } else {
                sb.append("。格式本身是好的，是宿主系统的解码器打不开它：")
                        .append("文件可能被截断，或这台机器的 ROM 裁掉了该解码器；换成 wav 最稳");
            }
        } else {
            sb.append("。底层原因：").append(base);
        }
        return sb.toString();
    }

    /** 被 sniff() 认出来的「确实是音频」的格式族 */
    private static boolean isKnownAudioKind(String kind) {
        return kind.startsWith("WAV") || kind.startsWith("MP3") || kind.startsWith("M4A")
                || kind.startsWith("AAC") || kind.startsWith("AMR") || kind.startsWith("FLAC")
                || kind.startsWith("OGG") || kind.startsWith("MIDI");
    }

    /** 解码失败时拼一条能直接定位问题的中文提示 */
    private static String unsupported(File source, Throwable cause) {
        String kind = sniff(source);
        StringBuilder sb = new StringBuilder(160);
        sb.append("无法解码这个音频：系统识别为「").append(kind).append("」")
                .append("，").append(source.length()).append(" 字节");
        String name = source.getName();
        if (name != null && name.length() > 0) {
            sb.append("，文件名 ").append(name);
        }
        if (kind.startsWith("SILK")) {
            sb.append("。SILK 是微信/QQ 的语音格式，系统解码器不认；"
                    + "请用 silk_inject 通道，或先把它转成 wav/mp3");
        } else if (kind.startsWith("网页") || kind.startsWith("JSON")) {
            sb.append("。这不是音频 —— 多半是下载链接返回了错误页/鉴权页，检查 URL 或请求头");
        } else if (kind.startsWith("PNG") || kind.startsWith("JPEG") || kind.startsWith("GIF")) {
            sb.append("。这是图片，不是音频；发图请用 sendImage / 图片脚本");
        } else if ("空文件".equals(kind)) {
            sb.append("。文件是空的，下载或导出没成功");
        } else {
            sb.append("。请确认文件完整，或转成 mp3 / wav / m4a 再试")
                    .append("（系统支持范围由厂商裁剪，部分机型缺 flac/opus 解码器）");
        }
        if (cause != null && cause.getMessage() != null) {
            sb.append("\n底层错误：").append(cause.getMessage());
        }
        return sb.toString();
    }

    // ---------------- MediaCodec ----------------

    private static final class Decoded {
        final short[] samples;
        final int sampleRate;

        Decoded(short[] samples, int sampleRate) {
            this.samples = samples;
            this.sampleRate = sampleRate;
        }
    }

    private static Decoded decodeWithMediaCodec(File source) throws Exception {
        return decodeWithMediaCodec(source, null, 0L);
    }

    /**
     * 边下边解：每块新数据进来就读一段，输出按 0~55% 回报，编码再接着往上走。
     * 这是「像本地文件一样快」的关键 —— 下载和解码不再串行等待。
     */
    public static Pcm decodeGrowing(final File growing, final File outPcm, int targetRate,
                                    final long totalBytes, final long totalMs,
                                    final Progress progress) throws Exception {
        int rate = Math.max(8000, Math.min(48000, targetRate));
        MediaExtractor extractor = new MediaExtractor();
        short[] mono;
        int srcRate;
        final long openDeadline = System.currentTimeMillis() + 15000L;
        try {
            // 文件可能刚创建、头还没落盘：等到能解析容器为止
            while (true) {
                try {
                    extractor.setDataSource(growing.getAbsolutePath());
                    break;
                } catch (Throwable t) {
                    if (System.currentTimeMillis() > openDeadline) {
                        throw new IllegalStateException("等待音频头超时（15 秒）：" + t.getMessage());
                    }
                    Thread.sleep(20L);
                }
            }
            int trackIndex = -1;
            MediaFormat trackFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    trackFormat = format;
                    break;
                }
            }
            if (trackIndex < 0 || trackFormat == null) {
                throw new IllegalStateException("文件里没有音频轨");
            }
            extractor.selectTrack(trackIndex);
            srcRate = getInt(trackFormat, MediaFormat.KEY_SAMPLE_RATE, 44100);
            int channels = Math.max(1, getInt(trackFormat, MediaFormat.KEY_CHANNEL_COUNT, 1));
            int pcmEncoding = getInt(trackFormat, MediaFormat.KEY_PCM_ENCODING, 2);
            MediaCodec codec = MediaCodec.createDecoderByType(trackFormat.getString(MediaFormat.KEY_MIME));
            try {
                codec.configure(trackFormat, null, null, 0);
                codec.start();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(1024 * 512);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean inputDone = false;
                boolean outputDone = false;
                long deadline = System.currentTimeMillis() + 120000L;
                int lastPct = -1;
                while (!outputDone) {
                    if (System.currentTimeMillis() > deadline) {
                        throw new IllegalStateException("边下边解超时（120 秒）");
                    }
                    if (!inputDone) {
                        int inIndex = codec.dequeueInputBuffer(10000L);
                        if (inIndex >= 0) {
                            java.nio.ByteBuffer buffer = codec.getInputBuffer(inIndex);
                            int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                            if (size < 0) {
                                // 下载未完成就再等一会儿，别急着收尾
                                if (!downloadFinished(growing, totalBytes)) {
                                    codec.queueInputBuffer(inIndex, 0, 0, 0L, 0);
                                    Thread.sleep(30L);
                                    continue;
                                }
                                codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIndex, 0, size, extractor.getSampleTime(), 0);
                                extractor.advance();
                            }
                        }
                    }
                    int outIndex = codec.dequeueOutputBuffer(info, 10000L);
                    if (outIndex >= 0) {
                        if (info.size > 0) {
                            java.nio.ByteBuffer buffer = codec.getOutputBuffer(outIndex);
                            if (buffer != null) {
                                buffer.position(info.offset);
                                buffer.limit(info.offset + info.size);
                                byte[] chunk = new byte[info.size];
                                buffer.get(chunk);
                                bos.write(chunk);
                                if (progress != null) {
                                    long done = info.presentationTimeUs / 1000L;
                                    int pct = totalMs > 0
                                            ? (int) Math.min(55L, done * 55L / totalMs)
                                            : 25;
                                    if (pct != lastPct) {
                                        lastPct = pct;
                                        progress.onDecoded(done, totalMs);
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true;
                        }
                    } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat outFormat = codec.getOutputFormat();
                        srcRate = getInt(outFormat, MediaFormat.KEY_SAMPLE_RATE, srcRate);
                        channels = Math.max(1, getInt(outFormat, MediaFormat.KEY_CHANNEL_COUNT, channels));
                        pcmEncoding = getInt(outFormat, MediaFormat.KEY_PCM_ENCODING, pcmEncoding);
                    }
                }
                byte[] all = bos.toByteArray();
                mono = pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        ? PcmUtil.floatToMono16(all, channels)
                        : PcmUtil.toMono16(all, channels);
            } finally {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            try {
                extractor.release();
            } catch (Throwable ignored) {
            }
        }
        if (mono.length == 0) {
            throw new IllegalStateException("解码后没有音频数据");
        }
        short[] resampled = PcmUtil.resample(mono, srcRate, rate);
        PcmUtil.write(outPcm, resampled);
        return new Pcm(outPcm, rate, 1, PcmUtil.durationMs(resampled, rate));
    }

    private static boolean downloadFinished(File growing, long totalBytes) {
        if (totalBytes <= 0) {
            return true;
        }
        return growing != null && growing.length() >= totalBytes;
    }

    private static Decoded decodeWithMediaCodec(File source, Progress progress, long totalMs)
            throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            try {
                extractor.setDataSource(source.getAbsolutePath());
            } catch (IOException e) {
                // 这里是 "Failed to instantiate extractor" 的唯一来源：系统不认这个容器
                throw new IllegalStateException(unsupported(source, e));
            }
            int trackIndex = -1;
            MediaFormat trackFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    trackFormat = format;
                    break;
                }
            }
            if (trackIndex < 0 || trackFormat == null) {
                throw new IllegalStateException("文件里没有音频轨（共 " + extractor.getTrackCount()
                        + " 条轨，识别为「" + sniff(source) + "」）");
            }
            extractor.selectTrack(trackIndex);

            int sampleRate = getInt(trackFormat, MediaFormat.KEY_SAMPLE_RATE, 44100);
            int channels = Math.max(1, getInt(trackFormat, MediaFormat.KEY_CHANNEL_COUNT, 1));
            int pcmEncoding = getInt(trackFormat, MediaFormat.KEY_PCM_ENCODING, 2);

            String mime = trackFormat.getString(MediaFormat.KEY_MIME);
            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(trackFormat, null, null, 0);
            codec.start();

            ByteArrayOutputStream bos = new ByteArrayOutputStream(1024 * 512);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;
            // deadline 动态化：解码应远快于实时，固定 30s 对长音频/慢机型太短
            // （真机实录：群聊发长音频报「音频解码超时（30 秒）」）。有总时长信息时按
            // 时长 6 倍放宽，上限 180s；超时信息带上 sniff+时长便于区分文件问题/环境问题
            long startMs = System.currentTimeMillis();
            long deadline = startMs + (totalMs > 0
                    ? Math.max(30000L, Math.min(totalMs * 6L, 180000L)) : 30000L);

            while (!outputDone) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("音频解码超时（上限 "
                            + ((deadline - startMs) / 1000L) + " 秒，识别=" + sniff(source)
                            + (totalMs > 0 ? "，时长≈" + (totalMs / 1000L) + "s" : "")
                            + "）—— 长音频或设备解码器繁忙，请重试；持续失败请换短音频/换格式");
                }
                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(10000L);
                    if (inIndex >= 0) {
                        java.nio.ByteBuffer buffer = codec.getInputBuffer(inIndex);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, 10000L);
                if (outIndex >= 0) {
                    if (info.size > 0) {
                        java.nio.ByteBuffer buffer = codec.getOutputBuffer(outIndex);
                        if (buffer != null) {
                            buffer.position(info.offset);
                            buffer.limit(info.offset + info.size);
                            byte[] chunk = new byte[info.size];
                            buffer.get(chunk);
                            bos.write(chunk);
                            if (progress != null) {
                                // 输入缓冲的时间戳就是「已解到这里」的进度，不需要总长也准
                                long doneMs = info.presentationTimeUs > 0 ? info.presentationTimeUs / 1000L : 0L;
                                progress.onDecoded(Math.max(doneMs, totalMs > 0 ? Math.min(doneMs, totalMs) : doneMs),
                                        totalMs);
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFormat = codec.getOutputFormat();
                    sampleRate = getInt(outFormat, MediaFormat.KEY_SAMPLE_RATE, sampleRate);
                    channels = Math.max(1, getInt(outFormat, MediaFormat.KEY_CHANNEL_COUNT, channels));
                    pcmEncoding = getInt(outFormat, MediaFormat.KEY_PCM_ENCODING, pcmEncoding);
                }
            }

            byte[] all = bos.toByteArray();
            short[] samples = pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT
                    ? PcmUtil.floatToMono16(all, channels)
                    : PcmUtil.toMono16(all, channels);
            return new Decoded(samples, sampleRate);
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            try {
                extractor.release();
            } catch (Throwable ignored) {
            }
        }
    }

    private static int getInt(MediaFormat format, String key, int def) {
        try {
            if (format.containsKey(key)) {
                return format.getInteger(key);
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    // ---------------- WAV ----------------

    private static final class WavData {
        final short[] samples;
        final int sampleRate;

        WavData(short[] samples, int sampleRate) {
            this.samples = samples;
            this.sampleRate = sampleRate;
        }
    }

    /**
     * 自己解 WAV：只认文件头，不看扩展名（用户经常把 wav 改名成 .mp3 或 .dat）。
     * 支持 PCM 8/16/24/32bit 和 32bit float，以及 WAVE_FORMAT_EXTENSIBLE 包装的这两类。
     */
    private static WavData tryReadWav(File file) {
        if (file == null || !file.isFile() || file.length() < 44L) {
            return null;
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long total = raf.length();
            byte[] header = new byte[12];
            raf.readFully(header);
            if (!"RIFF".equals(ascii(header, 0, 4)) || !"WAVE".equals(ascii(header, 8, 4))) {
                return null;
            }
            int channels = 1;
            int sampleRate = 44100;
            int bits = 16;
            int format = 1;
            long dataOffset = -1;
            long dataLength = 0;
            boolean sawFmt = false;

            while (raf.getFilePointer() + 8 <= total) {
                byte[] idBytes = new byte[4];
                raf.readFully(idBytes);
                String chunkId = ascii(idBytes, 0, 4);
                long sizeLong = readLeInt(raf) & 0xFFFFFFFFL;
                long chunkStart = raf.getFilePointer();
                if (sizeLong < 0 || chunkStart + sizeLong > total + 8) {
                    break;
                }
                if ("fmt ".equals(chunkId)) {
                    if (sizeLong < 16) {
                        return null;
                    }
                    format = readLeShort(raf);
                    channels = Math.max(1, readLeShort(raf));
                    sampleRate = readLeInt(raf);
                    readLeInt(raf);   // byteRate
                    readLeShort(raf); // blockAlign
                    bits = readLeShort(raf);
                    if (format == 0xFFFE && sizeLong >= 40) {
                        // WAVE_FORMAT_EXTENSIBLE：真正的编码在 SubFormat GUID 的前 2 字节
                        raf.skipBytes(8);            // cbSize + validBits + channelMask
                        int sub = readLeShort(raf);  // GUID 首字段就是 format code
                        if (sub > 0) {
                            format = sub;
                        }
                    }
                    sawFmt = true;
                    raf.seek(chunkStart + sizeLong + (sizeLong & 1L));
                } else if ("data".equals(chunkId)) {
                    dataOffset = chunkStart;
                    dataLength = sizeLong;
                    break;
                } else {
                    raf.seek(chunkStart + sizeLong + (sizeLong & 1L));
                }
            }

            if (!sawFmt || dataOffset < 0 || dataLength <= 0) {
                return null;
            }
            boolean isFloat = (format == 3);
            boolean isPcm = (format == 1);
            if (!isPcm && !isFloat) {
                return null;   // 压缩 WAV（ADPCM 等）交给系统
            }
            if (bits != 8 && bits != 16 && bits != 24 && bits != 32) {
                return null;
            }
            if (isFloat && bits != 32) {
                return null;
            }

            long available = Math.min(dataLength, Math.max(0L, total - dataOffset));
            if (available > Integer.MAX_VALUE) {
                available = Integer.MAX_VALUE;
            }
            int byteCount = (int) available;
            if (byteCount <= 0) {
                return null;
            }
            byte[] data = new byte[byteCount];
            raf.seek(dataOffset);
            raf.readFully(data);
            short[] samples = PcmUtil.pcmToMono16(data, channels, bits, isFloat);
            if (samples.length == 0) {
                return null;
            }
            return new WavData(samples, sampleRate <= 0 ? 44100 : sampleRate);
        } catch (Throwable t) {
            return null;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------------- 小工具 ----------------

    private static byte[] readHead(File file, int max) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            int len = (int) Math.min(max, raf.length());
            if (len <= 0) {
                return new byte[0];
            }
            byte[] buf = new byte[len];
            raf.readFully(buf);
            return buf;
        } catch (Throwable t) {
            return null;
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String ascii(byte[] data, int offset, int len) {
        if (data == null || offset < 0 || len <= 0 || offset + len > data.length) {
            return "";
        }
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            int c = data[offset + i] & 0xFF;
            sb.append(c == 0 ? ' ' : (char) c);
        }
        return sb.toString();
    }

    private static boolean startsWith(byte[] data, String prefix) {
        return startsWith(data, 0, prefix);
    }

    private static boolean containsCjk(String s) {
        if (s == null) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                return true;
            }
        }
        return false;
    }

    private static boolean startsWith(byte[] data, int offset, String prefix) {
        if (data == null || offset < 0 || offset + prefix.length() > data.length) {
            return false;
        }
        for (int i = 0; i < prefix.length(); i++) {
            if (data[offset + i] != (byte) prefix.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static int readLeShort(RandomAccessFile raf) throws Exception {
        int b0 = raf.read();
        int b1 = raf.read();
        if (b0 < 0 || b1 < 0) {
            throw new java.io.EOFException();
        }
        return (b1 << 8) | (b0 & 0xFF);
    }

    private static int readLeInt(RandomAccessFile raf) throws Exception {
        int b0 = raf.read();
        int b1 = raf.read();
        int b2 = raf.read();
        int b3 = raf.read();
        if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) {
            throw new java.io.EOFException();
        }
        return (b3 << 24) | (b2 << 16) | (b1 << 8) | (b0 & 0xFF);
    }
}
