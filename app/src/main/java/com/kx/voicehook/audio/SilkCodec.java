package com.kx.voicehook.audio;

import android.content.Context;
import android.os.Build;
import android.os.Process;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.HostEnv;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * libsilk_codec.so 的 JNI 桥。
 *
 * 模块 APK 里的 native 库不会自动出现在宿主（微信/QQ）的 nativeLibraryDir，
 * 因此这里从模块 APK 中按 ABI 解出 .so 到宿主 cacheDir 再 System.load。
 *
 * 不想编 native：接口文件里把 silk.provider 设为 remote，走自建转码服务。
 */
public final class SilkCodec {

    private static final String LIB_NAME = "libsilk_codec.so";

    private static volatile boolean sLoaded;
    private static volatile String sError = "尚未尝试加载";

    public static synchronized boolean ensureLoaded(Context app) {
        if (sLoaded) {
            return true;
        }
        // 1) 极少数情况下已经通过 System.loadLibrary 可用
        try {
            System.loadLibrary("silk_codec");
            sLoaded = true;
            sError = "";
            return true;
        } catch (Throwable ignored) {
        }

        if (app == null) {
            sError = "Context 为空";
            return false;
        }
        String apk = HostEnv.modulePath();
        if (apk == null || !new File(apk).isFile()) {
            sError = "无法定位模块 APK";
            return false;
        }

        StringBuilder tried = new StringBuilder();
        for (String abi : Build.SUPPORTED_ABIS) {
            if (abi.contains("64") && !Process.is64Bit()) {
                continue;
            }
            ZipFile zip = null;
            try {
                zip = new ZipFile(apk);
                ZipEntry entry = zip.getEntry("lib/" + abi + "/" + LIB_NAME);
                if (entry == null) {
                    tried.append(abi).append("(缺失) ");
                    continue;
                }
                File dir = new File(app.getCacheDir(), "voicehook_native/" + abi);
                if (!dir.exists() && !dir.mkdirs()) {
                    tried.append(abi).append("(目录不可写) ");
                    continue;
                }
                File dst = new File(dir, "silk_codec_" + Long.toHexString(entry.getCrc()) + ".so");
                if (!dst.isFile() || dst.length() <= 0) {
                    File tmp = new File(dir, dst.getName() + ".tmp");
                    InputStream in = zip.getInputStream(entry);
                    FileOutputStream out = new FileOutputStream(tmp);
                    try {
                        byte[] buf = new byte[16 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                        }
                        out.flush();
                    } finally {
                        try {
                            in.close();
                        } catch (Throwable ignored) {
                        }
                        try {
                            out.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (!tmp.renameTo(dst)) {
                        tried.append(abi).append("(重命名失败) ");
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                        continue;
                    }
                }
                System.load(dst.getAbsolutePath());
                sLoaded = true;
                sError = "";
                LogX.i("SILK 编码器加载成功: " + abi);
                return true;
            } catch (Throwable t) {
                tried.append(abi).append("(").append(t.getClass().getSimpleName()).append(") ");
                LogX.w("加载 SILK 库失败 " + abi, t);
            } finally {
                if (zip != null) {
                    try {
                        zip.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        sError = "未找到可用的 libsilk_codec.so: " + tried;
        LogX.w(sError);
        return false;
    }

    public static String loadError() {
        return sError;
    }

    public static boolean isLoaded() {
        return sLoaded;
    }

    // ---------------- native ----------------

    public native int getFileType(String filePath);

    /** 任意格式 -> SILK（需要 native 内集成 mp3/wav 解码；未实现时返回负值，由 Java 侧回退） */
    public native int autoToSilk(String audioPath, String silkPath, int hz);

    /** 编码进度：done/total 为已编码/总帧数（每帧 20ms），在工作线程回调 */
    public interface Progress {
        void onProgress(long done, long total);
    }

    /** PCM(16bit) -> SILK，hz 为输出采样率，pcmHz/channels 为输入参数 */
    public native int pcmToSilk(String pcmPath, String silkPath, int hz, int pcmHz, int channels);

    /**
     * 同上，但编码过程中按帧回报进度（JNI 名 pcmToSilk1）。
     *
     * 单独开一个方法而不是改签名：老版本 .so 里没有 pcmToSilk1，
     * 调用会抛 UnsatisfiedLinkError，Java 侧捕获后自动退回无进度的 pcmToSilk —— 不会因为
     * 「没重编 native」就完全发不出去。
     */
    public native int pcmToSilk1(String pcmPath, String silkPath, int hz, int pcmHz, int channels,
                                 Progress progress);

    /**
     * PCM -> SILK，带码率参数（JNI 名 pcmToSilk2）。
     *
     * 长语音压缩体积用：SILK 体积只由 bitRate 决定。老 .so 没有这个符号时调用会抛
     * UnsatisfiedLinkError，Java 侧用 {@link #hasBitrateEncoder()} 探测后回退。
     */
    public native int pcmToSilk2(String pcmPath, String silkPath, int hz, int pcmHz,
                                 int channels, int bitRate, Progress progress);

    /**
     * PCM -> SILK，带码率 + DTX 参数与进度回调（JNI 名 pcmToSilk3）。
     *
     * useDtx=1：静音段只发舒适噪声帧，省下的比特给有声段（同码率下音质更好，
     * 同音质下体积更小）。老 .so 没有这个符号时调用会抛 UnsatisfiedLinkError，
     * Java 侧用 {@link #hasDtxEncoder()} 探测后回退到 pcmToSilk2 及以下。
     */
    public native int pcmToSilk3(String pcmPath, String silkPath, int hz, int pcmHz,
                                 int channels, int bitRate, int useDtx, Progress progress);

    private static volatile int sProgressEncoder = -1;   // -1 未探测 / 1 可用 / 0 不可用
    private static volatile int sBitrateEncoder = -1;    // -1 未探测 / 1 可用 / 0 不可用
    private static volatile int sDtxEncoder = -1;        // -1 未探测 / 1 可用 / 0 不可用

    /** pcmToSilk1 是否可用（老 .so 里没有这个符号，调用会抛 UnsatisfiedLinkError） */
    public static boolean hasProgressEncoder() {
        int cached = sProgressEncoder;
        if (cached >= 0) {
            return cached == 1;
        }
        boolean ok;
        try {
            // 空路径会返回负值，但不会崩；只有缺符号才会抛 UnsatisfiedLinkError
            new SilkCodec().pcmToSilk1("", "", 24000, 24000, 1, null);
            ok = true;
        } catch (UnsatisfiedLinkError e) {
            ok = false;
        } catch (Throwable t) {
            ok = true;
        }
        sProgressEncoder = ok ? 1 : 0;
        return ok;
    }

    /** pcmToSilk2 是否可用（同上，缺符号时探测会抛 UnsatisfiedLinkError） */
    public static boolean hasBitrateEncoder() {
        int cached = sBitrateEncoder;
        if (cached >= 0) {
            return cached == 1;
        }
        boolean ok;
        try {
            new SilkCodec().pcmToSilk2("", "", 24000, 24000, 1, 24000, null);
            ok = true;
        } catch (UnsatisfiedLinkError e) {
            ok = false;
        } catch (Throwable t) {
            ok = true;
        }
        sBitrateEncoder = ok ? 1 : 0;
        return ok;
    }

    /** pcmToSilk3 是否可用（同上，缺符号时探测会抛 UnsatisfiedLinkError） */
    public static boolean hasDtxEncoder() {
        int cached = sDtxEncoder;
        if (cached >= 0) {
            return cached == 1;
        }
        boolean ok;
        try {
            new SilkCodec().pcmToSilk3("", "", 24000, 24000, 1, 24000, 1, null);
            ok = true;
        } catch (UnsatisfiedLinkError e) {
            ok = false;
        } catch (Throwable t) {
            ok = true;
        }
        sDtxEncoder = ok ? 1 : 0;
        return ok;
    }

    /**
     * 静态封装：优先 pcmToSilk3（码率+DTX），退化链 pcmToSilk2（码率） ->
     * pcmToSilk1（进度） -> pcmToSilk。
     * 老路径 bitRate/useDtx 被忽略（用 native SDK 默认码率 ≈24kbps），返回 0 时体积不会变小，
     * 调用方需要自己检查文件大小决定是否报错；退化发生时打日志（诊断「实际码率」偏差用）。
     */
    public static int encodeWithBitrate(String pcmPath, String silkPath, int hz, int pcmHz,
                                        int channels, int bitRate, int useDtx, Progress progress) {
        if (hasDtxEncoder()) {
            return new SilkCodec().pcmToSilk3(pcmPath, silkPath, hz, pcmHz, channels,
                    bitRate, useDtx, progress);
        }
        if (hasBitrateEncoder()) {
            return new SilkCodec().pcmToSilk2(pcmPath, silkPath, hz, pcmHz, channels,
                    bitRate, progress);
        }
        if (hasProgressEncoder()) {
            com.kx.voicehook.LogX.w("SILK 码率参数未生效：.so 缺 pcmToSilk2/3，"
                    + "退 pcmToSilk1（native 默认码率 ≈24kbps，与目标 " + bitRate + "bps 不符）");
            return new SilkCodec().pcmToSilk1(pcmPath, silkPath, hz, pcmHz, channels, progress);
        }
        com.kx.voicehook.LogX.w("SILK 码率参数未生效：.so 只有最老 pcmToSilk，"
                + "用 native 默认码率（与目标 " + bitRate + "bps 不符）");
        return new SilkCodec().pcmToSilk(pcmPath, silkPath, hz, pcmHz, channels);
    }

    /** SILK -> PCM(16bit 单声道) */
    public native int silkToPcm(String silkPath, String pcmPath, int hz);

    public native long getDuration(String filePath);
}
