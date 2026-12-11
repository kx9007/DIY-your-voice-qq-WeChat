package com.kx.voicehook.audio;

import android.content.Context;

import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.JsonUtil;
import com.kx.voicehook.LogX;
import com.kx.voicehook.net.Http;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 音频 -> 微信/QQ 兼容 SILK。
 *
 * 三种来源：
 * 1. 已经是 SILK：直接校验/裁剪后使用；
 * 2. provider=remote：把音频字节 POST 给自建转码服务，返回 SILK 字节；
 * 3. provider=local：优先 native autoToSilk，失败则 Java 解码成 PCM 再 pcmToSilk。
 */
public final class SilkConverter {

    /** 半小时 128kbps 约 28MB；512MB 足够几小时音频，同时避免一次性 readAll 撑爆内存 */
    private static final int MAX_INPUT_BYTES = 512 * 1024 * 1024;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    public static final class Result {
        public final File file;
        public final int durationMs;
        public final boolean temp;
        public final String detail;

        Result(File file, int durationMs, boolean temp, String detail) {
            this.file = file;
            this.durationMs = durationMs;
            this.temp = temp;
            this.detail = detail;
        }
    }

    /**
     * 转换进度：percent 0~100 为该阶段内的真实百分比，stage 是给人看的一句话。
     * 回调在工作线程（悬浮窗负责切主线程）。
     */
    public interface Progress {
        void onProgress(String stage, int percent, String detail);
    }

    private SilkConverter() {
    }

    private static void report(Progress p, String stage, int percent, String detail) {
        if (p != null) {
            p.onProgress(stage, Math.max(0, Math.min(100, percent)), detail);
        }
    }

    public static Result convert(Context app, File source, AppConfig.Silk rule, File cacheDir) throws Exception {
        return convert(app, source, rule, cacheDir, null);
    }

    public static Result convert(Context app, File source, AppConfig.Silk rule, File cacheDir,
                                 Progress progress) throws Exception {
        if (source == null || !source.isFile() || source.length() <= 0) {
            throw new IllegalArgumentException("音频文件不存在或为空");
        }
        int maxMs = rule.maxDurationMs > 0 ? rule.maxDurationMs : Integer.MAX_VALUE;   // ≤0 = 不裁剪文件，时长字段由发送侧钳到微信 60000 硬校验

        if (SilkUtil.isSilk(source)) {
            long duration = SilkUtil.durationMs(source);
            File file = source;
            boolean temp = false;
            if (duration > maxMs) {
                file = temp(cacheDir, ".silk");
                SilkUtil.trim(source, maxMs, file);
                duration = SilkUtil.durationMs(file);
                temp = true;
            }
            report(progress, "已就绪", 100, "源文件就是 SILK，跳过编码");
            return new Result(file, clampDuration(duration, maxMs), temp, "已是 SILK");
        }

        if (rule.isRemote() && !rule.remoteUrl().isEmpty()) {
            report(progress, "上传转码", 5, humanSize(source.length()));
            return convertRemote(source, rule, cacheDir, maxMs, progress);
        }

        return convertLocal(app, source, rule, cacheDir, maxMs, progress);
    }

    private static Result convertRemote(File source, AppConfig.Silk rule, File cacheDir, int maxMs,
                                        Progress progress) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        JSONObject headerObj = rule.remoteHeaders();
        if (headerObj != null) {
            for (String key : JsonUtil.keys(headerObj)) {
                String value = headerObj.optString(key, "");
                if (!value.isEmpty()) {
                    headers.put(key, value);
                }
            }
        }
        report(progress, "上传转码", 15, "上传 " + humanSize(source.length()));
        byte[] audio = readAll(source, MAX_INPUT_BYTES);
        int timeout = JsonUtil.intVal(rule.remote, "timeoutMs", 30000);
        String method = JsonUtil.str(rule.remote, "method", "POST");
        report(progress, "上传转码", 45, "等待转码服务返回");
        Http.Response response = Http.execBytes(rule.remoteUrl(), method, headers, audio, timeout, 8 * 1024 * 1024);
        if (!response.ok()) {
            throw new IllegalStateException("转码服务返回 HTTP " + response.code);
        }
        if (!SilkUtil.isSilkBytes(response.bytes)) {
            throw new IllegalStateException("转码服务返回的数据不是 SILK（缺少 #!SILK_V3）");
        }
        report(progress, "上传转码", 85, "收到 " + humanSize(response.bytes.length) + " SILK");
        File out = temp(cacheDir, ".silk");
        write(out, response.bytes);
        long duration = SilkUtil.durationMs(out);
        boolean temp = true;
        if (duration > maxMs) {
            File trimmed = temp(cacheDir, ".silk");
            SilkUtil.trim(out, maxMs, trimmed);
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            out = trimmed;
            duration = SilkUtil.durationMs(out);
        }
        return new Result(out, clampDuration(duration, maxMs), temp, "远端转码");
    }

    private static Result convertLocal(Context app, File source, AppConfig.Silk rule, File cacheDir,
                                       int maxMs, Progress progress) throws Exception {
        if (!SilkCodec.ensureLoaded(app)) {
            throw new IllegalStateException("SILK 编码器不可用：" + SilkCodec.loadError()
                    + "（可用 -PwithSilk 编译 native，或把 silk.provider 改成 remote）");
        }
        int hz = rule.sampleRate > 0 ? rule.sampleRate : 24000;
        // 兜底时长来源：SILK 帧统计只在帧完整时可信。源音频（MP3/M4A/WAV）的容器
        // 元数据探测很便宜，编码前取一次；帧数被坏帧打断时用它纠正气泡时长。
        long sourceDurationMs = AudioDecoder.probeDurationMs(source);
        SilkCodec codec = new SilkCodec();
        File out = temp(cacheDir, ".silk");
        String detail = "native autoToSilk";
        boolean forcedReencode = false;

        int code;
        try {
            code = codec.autoToSilk(source.getAbsolutePath(), out.getAbsolutePath(), hz);
        } catch (Throwable t) {
            code = -1;
        }
        if (code != 0 || !out.isFile() || out.length() <= 0) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            code = -1;
        } else {
            long produced = SilkUtil.durationMs(out);
            if (isIncompleteEncoding(produced, sourceDurationMs, maxMs)) {
                // 实测坑：预编译 .so 的 autoToSilk 曾对 2.1MB MP3 只编出 24KB/80ms
                // 却返回 0（成功）。只信返回值就会把 80ms clamp 成 1000ms 发出去。
                LogX.w("诊断 autoToSilk 产物残缺（源=" + sourceDurationMs + "ms 产物="
                        + produced + "ms 文件=" + out.length() + "B），强制走 MediaCodec 重编");
                dumpSilkHead(out, "autoToSilk 残缺产物");
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                code = -1;
                forcedReencode = true;
            }
        }
        if (code != 0) {
            detail = forcedReencode ? "强制重编 MediaCodec PCM + pcmToSilk"
                                    : "MediaCodec PCM + pcmToSilk";
            File pcm = temp(cacheDir, ".pcm");
            try {
                // 解码阶段占整段的 0~60%：MediaCodec 每个输出包都带时间戳，
                // 所以这里给的是真进度，不是滚动的假动画
                final int[] lastPct = {-1};
                AudioDecoder.Pcm decoded = AudioDecoder.decodeMono(source, pcm, hz,
                        new AudioDecoder.Progress() {
                            @Override
                            public void onDecoded(long readMs, long totalMs) {
                                int pct = totalMs > 0
                                        ? (int) Math.min(60L, readMs * 60L / totalMs)
                                        : 30;
                                if (pct != lastPct[0]) {
                                    lastPct[0] = pct;
                                    report(progress, "解码音频", pct >> 1,
                                            totalMs > 0
                                                    ? ms(readMs) + " / " + ms(totalMs)
                                                    : ms(readMs));
                                }
                            }
                        });
                // 编码阶段占 60%~100%，按帧回报
                report(progress, "编码 SILK", 60, "共 " + ms(decoded.durationMs));
                final int[] lastEnc = {60};
                SilkCodec.Progress encProgress = new SilkCodec.Progress() {
                    @Override
                    public void onProgress(long done, long total) {
                        int pct = total > 0 ? 60 + (int) (Math.min(done, total) * 40L / total) : 80;
                        if (pct != lastEnc[0]) {
                            lastEnc[0] = pct;
                            report(progress, "编码 SILK", pct,
                                    total > 0 ? done + " / " + total + " 帧" : "");
                        }
                    }
                };
                // 初次编码显式带码率（配置 silk.bitRate，默认 32000=FunBox 同款实证值）：
                // QQ NT silk 有 "bitrate too low: need 24000 or higher" 校验，32000 高于下限
                // 没问题；不依赖 native 默认值；
                // useDtx=0 —— DTX 静音帧对播放端兼容性是无谓风险（FunBox 样本无 DTX），全路径禁用
                code = SilkCodec.encodeWithBitrate(pcm.getAbsolutePath(), out.getAbsolutePath(),
                        hz, decoded.sampleRate, decoded.channels,
                        rule.bitRate > 0 ? rule.bitRate : 32000, 0, encProgress);
                // 体积达标二次编码必须在 pcm 还在的时候做（重编要用同一份 PCM）
                if (code == 0 && out.isFile() && out.length() > 0) {
                    recompressToTargetSize(pcm, out, codec, hz, decoded.sampleRate,
                            decoded.channels, decoded.durationMs, rule.maxFileBytes, rule.useDtx);
                }
            } finally {
                //noinspection ResultOfMethodCallIgnored
                pcm.delete();
            }
        }
        if (code != 0 || !out.isFile() || out.length() <= 0) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new IllegalStateException("SILK 编码失败（code=" + code + "）");
        }
        if (rule.tencentHeader) {
            SilkUtil.ensureHeader(out, rule.prefixByte);
        }
        // 真机帧结构与假设不符时靠这些 hex 直接看前 64 字节，不再靠猜
        dumpSilkHead(out, "最终产物");
        // 第二条防线：重编后仍残缺就明确失败，绝不把 1 秒气泡投递出去
        // 0 长度帧是 SILK 的 DTX 静音帧，也是一帧 20ms；zeroFrames 只用于诊断
        int[] zeroFrames = {0};
        long recheck = SilkUtil.durationMs(out, zeroFrames);
        if (isIncompleteEncoding(recheck, sourceDurationMs, maxMs)) {
            LogX.w("诊断 编码产物时长异常（源=" + sourceDurationMs + "ms 产物=" + recheck
                    + "ms 文件=" + out.length() + "B 路径=" + detail + "）");
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw new IllegalStateException("编码产物时长异常（源 " + sourceDurationMs
                    + "ms / 产物 " + recheck + "ms）");
        }

        // 先裁到接口上限，再读时长：顺序反了的话，超长音频的气泡时长会大于真实内容，
        // 宿主按 durationMs 显示，语音条会比实际长（也被判定为"和气泡不符"）
        long frameDuration = SilkUtil.durationMs(out, zeroFrames);
        long duration = effectiveDuration(out, frameDuration, sourceDurationMs, maxMs, false);
        if (duration > maxMs) {
            File trimmed = temp(cacheDir, ".silk");
            SilkUtil.trim(out, maxMs, trimmed);
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            out = trimmed;
            // 裁剪后必须重新算：文件只剩 <=maxMs 的帧，上报时长也得跟着降下来
            duration = effectiveDuration(out, SilkUtil.durationMs(out), sourceDurationMs, maxMs, true);
        }
        // 实际码率 = 文件×8/时长：验收时一眼确认是否到了目标码率（32000=FunBox 同款）
        long effectiveBps = duration > 0
                ? (long) (out.length() * 8L / (duration / 1000d)) : 0L;
        LogX.i("诊断 编码完成: 文件=" + out.length() + "B durationMs=" + duration
                + " 实际码率=" + effectiveBps + "bps(目标" + (rule.bitRate > 0 ? rule.bitRate : 32000)
                + ")"
                + " 帧统计=" + frameDuration + "ms 静音帧=" + zeroFrames[0]
                + " 源时长=" + sourceDurationMs + "ms"
                + " 是否需要重编=" + forcedReencode + " 路径=" + detail
                + " 首字节=" + hexFirst(out) + " headerLen=" + SilkUtil.headerLength(out)
                + " 判定isSilk=" + SilkUtil.isSilk(out));
        report(progress, "编码 SILK", 100, ms(duration));
        return new Result(out, clampDuration(duration, maxMs), true, detail);
    }

    /** 流式转换的下载目标信息 */
    public static final class StreamPlan {
        public final String url;
        public final Map<String, String> headers;
        /** 最多取多少字节；0 = 不限 */
        public final long maxRangeBytes;
        public final long totalBytes;

        public StreamPlan(String url, Map<String, String> headers, long maxRangeBytes, long totalBytes) {
            this.url = url;
            this.headers = headers;
            this.maxRangeBytes = maxRangeBytes;
            this.totalBytes = totalBytes;
        }
    }

    /**
     * 边下边转：下载线程只负责写文件，转换线程在文件变大时就开始解码，
     * 所以「下载」和「解码/编码」在时间上重叠，感知等待 ≈ 两者取大，而不是相加。
     *
     * 进度分配：下载 0~25%，解码 25~65%，编码 65~100%。
     * 失败时（例如容器需要完整文件才能解析）返回 null，调用方再退回「先下完再转」。
     */
    public static Result convertGrowing(Context app, StreamPlan plan, File cacheDir,
                                        AppConfig.Silk rule, Progress progress) throws Exception {
        if (plan == null || plan.url == null || plan.url.isEmpty()) {
            return null;
        }
        if (!SilkCodec.ensureLoaded(app)) {
            return null;   // 没编码器就不折腾了，交给上层走原路径报错
        }
        final File part = temp(cacheDir, ".part");
        final long[] written = {0L};
        final long[] expected = {plan.totalBytes > 0 ? plan.totalBytes : 0L};
        final boolean[] downloadDone = {false};
        final Throwable[] downloadError = {null};

        report(progress, "下载音频", 0, "");
        Thread downloader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    long total = Http.downloadTo(plan.url, plan.headers, part, 25000,
                            256 * 1024 * 1024, plan.maxRangeBytes, new Http.ProgressListener() {
                                @Override
                                public void onProgress(long read, long totalBytes) {
                                    written[0] = read;
                                    if (totalBytes > 0) {
                                        expected[0] = totalBytes;
                                    }
                                    int pct = expected[0] > 0
                                            ? (int) Math.min(25L, read * 25L / expected[0]) : 10;
                                    report(progress, "下载音频", pct,
                                            humanSize(read) + (expected[0] > 0
                                                    ? " / " + humanSize(expected[0]) : ""));
                                }
                            });
                    downloadDone[0] = true;
                } catch (Throwable t) {
                    downloadError[0] = t;
                    downloadDone[0] = true;
                }
            }
        }, "vh-download");
        downloader.setDaemon(true);
        downloader.start();

        int hz = rule.sampleRate > 0 ? rule.sampleRate : 24000;
        File pcm = temp(cacheDir, ".pcm");
        File out = temp(cacheDir, ".silk");
        try {
            // 等文件有点内容再开始解，避免一上来 setDataSource 就失败
            long waitUntil = System.currentTimeMillis() + 2000L;
            while (part.length() < 32 * 1024 && !downloadDone[0]
                    && System.currentTimeMillis() < waitUntil) {
                Thread.sleep(20L);
            }
            if (part.length() <= 0) {
                return null;
            }
            long probeTotalMs = AudioDecoder.probeDurationMs(part);
            if (probeTotalMs <= 0) {
                probeTotalMs = 0L;
            }
            AudioDecoder.Pcm decoded;
            try {
                decoded = AudioDecoder.decodeGrowing(part, pcm, hz, expected[0], probeTotalMs,
                        new AudioDecoder.Progress() {
                            @Override
                            public void onDecoded(long readMs, long totalMs) {
                                // 解码进度压到 25~65
                                int pct = totalMs > 0
                                        ? 25 + (int) Math.min(40L, readMs * 40L / totalMs)
                                        : 40;
                                report(progress, "解码音频", pct,
                                        totalMs > 0 ? ms(readMs) + " / " + ms(totalMs) : ms(readMs));
                            }
                        });
            } catch (Throwable t) {
                LogX.w("边下边解失败，回退到先下完再转: " + t);
                downloader.join(30000L);
                if (downloadError[0] != null) {
                    throw (downloadError[0] instanceof Exception)
                            ? (Exception) downloadError[0] : new IllegalStateException(downloadError[0]);
                }
                return null;
            }
            downloader.join(60000L);
            if (downloadError[0] != null && decoded.file.length() <= 0) {
                throw (downloadError[0] instanceof Exception)
                        ? (Exception) downloadError[0] : new IllegalStateException(downloadError[0]);
            }

            report(progress, "编码 SILK", 65, "共 " + ms(decoded.durationMs));
            SilkCodec codec = new SilkCodec();
            final int[] lastEnc = {65};
            SilkCodec.Progress encProgress = new SilkCodec.Progress() {
                @Override
                public void onProgress(long done, long total) {
                    int pct = total > 0 ? 65 + (int) (Math.min(done, total) * 35L / total) : 80;
                    if (pct != lastEnc[0]) {
                        lastEnc[0] = pct;
                        report(progress, "编码 SILK", pct, total > 0 ? done + " / " + total + " 帧" : "");
                    }
                }
            };
            int code;
            // 同初次编码：显式带码率（默认 32000，QQ NT 下限 24000 之上），DTX 全路径禁用
            code = SilkCodec.encodeWithBitrate(pcm.getAbsolutePath(), out.getAbsolutePath(),
                    hz, decoded.sampleRate, decoded.channels,
                    rule.bitRate > 0 ? rule.bitRate : 32000, 0, encProgress);
            if (code != 0 || !out.isFile() || out.length() <= 0) {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                return null;
            }
            // 同样在 pcm 删除前做体积达标二次编码
            recompressToTargetSize(pcm, out, codec, hz, decoded.sampleRate,
                    decoded.channels, decoded.durationMs, rule.maxFileBytes, rule.useDtx);
            if (rule.tencentHeader) {
                SilkUtil.ensureHeader(out, rule.prefixByte);
            }
            int maxMs = rule.maxDurationMs > 0 ? rule.maxDurationMs : Integer.MAX_VALUE;   // ≤0 = 不裁剪文件，时长字段由发送侧钳到微信 60000 硬校验
            long duration = SilkUtil.durationMs(out);
            if (duration > maxMs) {
                File trimmed = temp(cacheDir, ".silk");
                SilkUtil.trim(out, maxMs, trimmed);
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                out = trimmed;
                duration = SilkUtil.durationMs(out);
            }
            if (duration <= 0) {
                duration = decoded.durationMs;
            }
            report(progress, "编码 SILK", 100, ms(duration));
            return new Result(out, clampDuration(duration, maxMs), true, "边下边转");
        } finally {
            //noinspection ResultOfMethodCallIgnored
            pcm.delete();
            //noinspection ResultOfMethodCallIgnored
            part.delete();
        }
    }

    /** 前 64 字节按 16 字节一行输出，避免 logcat 单行截断 */
    private static void dumpSilkHead(File f, String label) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            for (int line = 0; line < 4; line++) {
                StringBuilder sb = new StringBuilder(64);
                for (int i = 0; i < 16; i++) {
                    int b = in.read();
                    if (b < 0) {
                        break;
                    }
                    if (i > 0) {
                        sb.append(' ');
                    }
                    sb.append(HEX[(b >> 4) & 0x0F]).append(HEX[b & 0x0F]);
                }
                if (sb.length() == 0) {
                    break;
                }
                LogX.i("诊断 SILK HEX[" + label + " +" + (line * 16) + "] " + sb.toString());
            }
        } catch (Throwable t) {
            LogX.w("诊断 SILK HEX 读取失败: " + t);
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String hexFirst(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            int b = in.read();
            return b < 0 ? "EOF" : String.format(java.util.Locale.US, "0x%02X", b);
        } catch (Throwable t) {
            return "?";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String ms(long value) {
        if (value <= 0) {
            return "";
        }
        return String.format(java.util.Locale.US, "%.1fs", value / 1000f);
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.US, "%.0f KB", bytes / 1024f);
        }
        return String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576f);
    }

    /** 微信 <1s 提示太短，社区实测 <3s 也常失败：气泡时长下限统一抬到 2000ms */
    private static final long MIN_PLAUSIBLE_DURATION_MS = 2000L;
    /** 最后兜底：24kHz SILK 音乐约 6KB/s，只在源音频也探不出时长时用 */
    private static final long SILK_BYTES_PER_SECOND = 6000L;

    /**
     * 编码产物是否明显残缺。源音频 >5s 时，产物 <2s 或不到应有时长的一半都判残缺。
     * 注意用 {@code min(source, maxMs)} 做比较：源曲 133s 但接口上限 60s 时，
     * 60s 产物是完整的，不能误判。
     */
    private static boolean isIncompleteEncoding(long productMs, long sourceMs, int maxMs) {
        long produced = Math.max(0L, productMs);
        if (produced < MIN_PLAUSIBLE_DURATION_MS) {
            return true;
        }
        long cap = Math.max((int) MIN_PLAUSIBLE_DURATION_MS, maxMs);
        if (sourceMs > 5000L) {
            return produced * 2L < Math.min(sourceMs, (long) cap);
        }
        return false;
    }

    /**
     * 编码产物超过 maxFileBytes 时按目标码率二次压缩（FunBox 同款做法）。
     *
     * <p>1.0.85 回归修复（真机实证）：微信 8.0.80(3202) 对注入语音有约 ≤320KB
     * 的硬闸门——549KB、763KB 均首传失败（msgSvrId=0），只有 305KB 能一次发成功。
     * 能发送的 1.0.71 公式为 min(24000, max(6000, 体积上限×8×0.92÷秒数))，
     * 191s+320KB → 12604bps → 305KB。1.0.72「提升音质」时把夹取上下限写反成
     * min(32000, max(24000, ...))，导致码率被下限卡在 24k、文件压不下去，
     * 这才是「提升音质后发不出去」的真正根因（不是时长/hook/VFS/fsync）。
     * 物理约束：191s 塞进 320KB 必然只有 ~13kbps，能发与高音质在此宿主互斥。
     * 压缩不减帧：新文件时长必须与原文件一致，否则保留原文件。异常不影响主流程。
     */
    private static void recompressToTargetSize(File pcm, File out, SilkCodec codec, int hz,
                                               int pcmHz, int channels, long durationMs,
                                               int maxFileBytes, boolean useDtx) {
        if (maxFileBytes <= 0 || durationMs <= 0
                || !out.isFile() || out.length() <= maxFileBytes) {
            return;
        }
        try {
            long oldMs = SilkUtil.durationMs(out);
            if (oldMs <= 0) {
                return;
            }
            // 目标码率 = 体积上限 × 8bit × 0.92(余量) / 秒数，夹在 6k~24k（1.0.71
            // 能发公式）：上限 24k 保音质，下限 6k 兜底。关键是不可把下限抬高到 24k——
            // 那会让长音频压不进 ≤320KB 闸门，首传失败（1.0.72~1.0.84 的回归）
            long target = (long) Math.min(24000d,
                    Math.max(6000d, maxFileBytes * 8d * 0.92d / (durationMs / 1000d)));
            File compressed = temp(out.getParentFile(), ".silk");
            int code = SilkCodec.encodeWithBitrate(pcm.getAbsolutePath(),
                    compressed.getAbsolutePath(), hz, pcmHz, channels, (int) target,
                    useDtx ? 1 : 0, null);
            long after = compressed.isFile() ? compressed.length() : 0L;
            if (code != 0 || after <= 0) {
                LogX.w("码率压缩失败（code=" + code + "），保留原文件 " + out.length() + "B");
                //noinspection ResultOfMethodCallIgnored
                compressed.delete();
                return;
            }
            int[] dtxFrames = new int[1];   // 重编产物里的 0 长度 DTX 静音帧计数
            long newMs = SilkUtil.durationMs(compressed, dtxFrames);
            if (newMs <= 0 || Math.abs(newMs - oldMs) > 2000L) {
                LogX.w("码率压缩后帧数异常（原 " + oldMs + "ms 新 " + newMs + "ms），保留原文件");
                //noinspection ResultOfMethodCallIgnored
                compressed.delete();
                return;
            }
            long before = out.length();
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            if (!compressed.renameTo(out)) {
                copyFile(compressed, out);
                //noinspection ResultOfMethodCallIgnored
                compressed.delete();
            }
            LogX.i("诊断 码率压缩: 原=" + humanSize(before) + " 新=" + humanSize(out.length())
                    + " 码率=" + target + "bps 时长=" + ms(newMs) + " DTX帧=" + dtxFrames[0]);
        } catch (Throwable t) {
            LogX.w("码率压缩异常（保留原文件）: " + t);
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        FileInputStream in = new FileInputStream(src);
        try {
            FileOutputStream out = new FileOutputStream(dst);
            try {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 帧统计不可信时用源音频时长（或文件体积）兜底。
     * 主防线是上面的强制重编；这里只作为重编后仍异常时的最后手段。
     *
     * @param trimmed 文件是否已经裁到 maxMs；裁过之后绝不能上报超过 maxMs 的时长
     */
    private static long effectiveDuration(File silk, long frameMs, long sourceMs,
                                          int maxMs, boolean trimmed) {
        long duration = Math.max(0L, frameMs);
        long cap = Math.max((int) MIN_PLAUSIBLE_DURATION_MS, maxMs);
        boolean implausiblyShort = sourceMs > 5000L && duration < MIN_PLAUSIBLE_DURATION_MS;
        boolean farTooShort = sourceMs > 0L && duration * 2L < Math.min(sourceMs, cap);
        if (implausiblyShort || farTooShort || (duration <= 0L && sourceMs > 0L)) {
            long fallback = sourceMs > 0L ? sourceMs : estimateSilkDurationMs(silk);
            if (fallback > duration) {
                duration = fallback;
            }
        }
        if (trimmed) {
            duration = Math.min(duration, cap);
        }
        return duration;
    }

    private static long estimateSilkDurationMs(File silk) {
        return silk.length() * 1000L / SILK_BYTES_PER_SECOND;
    }

    private static int clampDuration(long duration, int maxMs) {
        long d = duration <= 0 ? MIN_PLAUSIBLE_DURATION_MS : duration;
        d = Math.min(d, maxMs);
        d = Math.max(d, MIN_PLAUSIBLE_DURATION_MS);
        return (int) d;
    }

    private static File temp(File dir, String suffix) {
        if (dir == null) {
            dir = new File(System.getProperty("java.io.tmpdir", "/data/local/tmp"));
        }
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, "vh_" + System.currentTimeMillis() + "_" + (int) (Math.random() * 10000) + suffix);
    }

    private static void write(File file, byte[] data) throws Exception {
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(data);
            out.flush();
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static byte[] readAll(File file, int maxBytes) throws Exception {
        long length = file.length();
        if (length <= 0 || length > maxBytes) {
            throw new IllegalStateException("文件过大或为空");
        }
        FileInputStream in = new FileInputStream(file);
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) length);
        try {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
        }
        return bos.toByteArray();
    }
}
