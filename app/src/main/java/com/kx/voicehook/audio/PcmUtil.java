package com.kx.voicehook.audio;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * PCM 工具：16bit little-endian、单声道、重采样。
 */
public final class PcmUtil {

    private PcmUtil() {
    }

    /** 交错多声道 16bit 小端 -> 单声道 */
    public static short[] toMono16(byte[] data, int channels) {
        if (data == null || data.length < 2) {
            return new short[0];
        }
        int ch = Math.max(1, channels);
        int frames = data.length / (2 * ch);
        short[] out = new short[frames];
        for (int i = 0; i < frames; i++) {
            int sum = 0;
            for (int c = 0; c < ch; c++) {
                int idx = (i * ch + c) * 2;
                int lo = data[idx] & 0xFF;
                int hi = data[idx + 1];
                sum += (short) ((hi << 8) | lo);
            }
            out[i] = (short) (sum / ch);
        }
        return out;
    }

    /**
     * 任意位深 / 任意格式的交错 PCM -> 单声道 16bit。
     *
     * WAV 容器里的音频不一定是 16bit PCM：录音笔常见 24bit，苹果导出的常见 32bit float，
     * 老素材还有 8bit。以前只认 16bit，其余全丢给 MediaExtractor，遇到系统不支持的
     * 变体就炸「Failed to instantiate extractor」—— 这里补齐，能自己解就不求系统。
     */
    public static short[] pcmToMono16(byte[] data, int channels, int bits, boolean isFloat) {
        if (data == null || data.length == 0) {
            return new short[0];
        }
        int ch = Math.max(1, channels);
        int bytesPerSample = Math.max(1, bits / 8);
        int frameBytes = bytesPerSample * ch;
        if (frameBytes <= 0 || data.length < frameBytes) {
            return new short[0];
        }
        int frames = data.length / frameBytes;
        short[] out = new short[frames];
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames; i++) {
            int base = i * frameBytes;
            long sum = 0L;
            for (int c = 0; c < ch; c++) {
                int p = base + c * bytesPerSample;
                int v;
                if (isFloat && bytesPerSample == 4) {
                    float f = buf.getFloat(p);
                    // 注意括号：要是写成 (int) Math.max(...) * 32767，强转先发生，
                    // 小数部分全被抹掉，解出来只剩 0 / ±32767（方波）
                    v = (int) (Math.max(-1f, Math.min(1f, f)) * 32767f);
                } else if (bytesPerSample == 1) {
                    // 8bit WAV 是无符号的
                    v = ((data[p] & 0xFF) - 128) << 8;
                } else if (bytesPerSample == 2) {
                    v = (short) ((data[p + 1] << 8) | (data[p] & 0xFF));
                } else if (bytesPerSample == 3) {
                    int raw = (data[p] & 0xFF) | ((data[p + 1] & 0xFF) << 8) | (data[p + 2] << 16);
                    v = raw >> 8;
                } else {
                    v = buf.getInt(p) >> 16;
                }
                sum += v;
            }
            out[i] = (short) (sum / ch);
        }
        return out;
    }

    /** float PCM（MediaCodec 可能输出）-> short */
    public static short[] floatToMono16(byte[] data, int channels) {
        if (data == null || data.length < 4) {
            return new short[0];
        }
        int ch = Math.max(1, channels);
        int frames = data.length / (4 * ch);
        short[] out = new short[frames];
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < frames; i++) {
            float sum = 0f;
            for (int c = 0; c < ch; c++) {
                sum += buf.getFloat();
            }
            float v = sum / ch;
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v * 32767f));
        }
        return out;
    }

    public static byte[] toBytes(short[] samples) {
        if (samples == null) {
            return new byte[0];
        }
        byte[] out = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            int v = samples[i];
            out[i * 2] = (byte) (v & 0xFF);
            out[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return out;
    }

    /**
     * 重采样（1.0.97 音质关键修复）：旧实现是线性插值，无抗混叠滤波——
     * 44.1kHz→24kHz 时衰减 8~12kHz 高频（听感发闷），且 >12kHz 内容混叠折返。
     * 实测后果：同一音频 FunBox 编出 31942bps/最大帧 142B，我们只有 30134bps/127B。
     * 现改为标准加窗 sinc 多相重采样（Blackman 窗 + 1024 相位查表），
     * 与专业音频软件同款算法，保住全部有效频带。
     */
    public static short[] resample(short[] in, int inRate, int outRate) {
        if (in == null || in.length == 0 || inRate <= 0 || outRate <= 0 || inRate == outRate) {
            return in == null ? new short[0] : in;
        }
        int outLen = (int) ((long) in.length * outRate / inRate);
        if (outLen <= 0) {
            return new short[0];
        }
        short[] out = new short[outLen];
        double ratio = (double) inRate / (double) outRate;
        // 抗混叠截止频率（输入奈奎斯特归一化）：下采样=outRate/inRate，上采样=1
        double fcNorm = Math.min(1.0, (double) outRate / (double) inRate);
        int half = (int) Math.ceil(12.0 * Math.max(1.0, ratio));
        if (half * 2 >= in.length) {
            half = Math.max(1, (in.length - 1) / 2);
        }
        int taps = half * 2;
        // 多相查表：把连续相位量化到 1024 相（误差 ≤1/1024 输入采样，约 -54dB，可忽略），
        // 避免每个输出样本逐 tap 算 sin（300M 次，太慢）。表只建一次，~380KB。
        final int phases = 1024;
        double[][] tab = new double[phases][];
        for (int p = 0; p < phases; p++) {
            double frac = (double) p / phases;
            double[] row = new double[taps];
            for (int m = 0; m < taps; m++) {
                double u = frac + half - 1 - m;
                double sinc = (u == 0.0)
                        ? 1.0
                        : Math.sin(Math.PI * fcNorm * u) / (Math.PI * fcNorm * u);
                double x = u / half;
                double w = 0.42 + 0.5 * Math.cos(Math.PI * x)
                        + 0.08 * Math.cos(2 * Math.PI * x);
                row[m] = fcNorm * sinc * w;
            }
            tab[p] = row;
        }
        for (int i = 0; i < outLen; i++) {
            double t = i * ratio;
            int i0 = (int) t;
            if (i0 >= in.length) {
                i0 = in.length - 1;
            }
            double frac = t - i0;
            int p = (int) Math.round(frac * phases);
            if (p >= phases) {
                p = phases - 1;
            }
            double[] row = tab[p];
            int j0 = i0 - half + 1;
            double acc = 0.0;
            for (int m = 0; m < taps; m++) {
                int j = j0 + m;
                if (j < 0) {
                    j = 0;
                } else if (j >= in.length) {
                    j = in.length - 1;
                }
                acc += in[j] * row[m];
            }
            int v = (int) acc;
            out[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
        }
        return out;
    }

    /** 按目标时长截断/补静音 */
    public static short[] fitDuration(short[] in, int sampleRate, int maxMs, int minMs) {
        if (in == null) {
            return new short[0];
        }
        int maxFrames = Math.max(1, (int) ((long) sampleRate * maxMs / 1000));
        if (in.length > maxFrames) {
            short[] out = new short[maxFrames];
            System.arraycopy(in, 0, out, 0, maxFrames);
            return out;
        }
        int minFrames = Math.max(1, (int) ((long) sampleRate * minMs / 1000));
        if (in.length < minFrames) {
            short[] out = new short[minFrames];
            System.arraycopy(in, 0, out, 0, in.length);
            return out;
        }
        return in;
    }

    public static void write(File file, short[] samples) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(toBytes(samples));
            out.flush();
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    public static short[] read(File file) throws Exception {
        if (!file.isFile() || file.length() <= 0) {
            return new short[0];
        }
        FileInputStream in = new FileInputStream(file);
        ByteArrayOutputStream bos = new ByteArrayOutputStream((int) file.length());
        try {
            byte[] buf = new byte[8192];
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
        return toMono16(bos.toByteArray(), 1);
    }

    public static long durationMs(short[] samples, int sampleRate) {
        if (sampleRate <= 0) {
            return 0;
        }
        return (long) samples.length * 1000L / sampleRate;
    }
}
