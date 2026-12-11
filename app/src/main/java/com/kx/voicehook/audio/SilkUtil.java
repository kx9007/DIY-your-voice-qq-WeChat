package com.kx.voicehook.audio;

import com.kx.voicehook.Constants;
import com.kx.voicehook.LogX;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * Tencent SILK v3 容器解析：
 *   [0x02] "#!SILK_V3" + 若干帧，每帧 = 2 字节小端长度 + 负载，20ms/帧。
 */
public final class SilkUtil {

    /** 单帧最大负载：24kHz/20ms 的 SILK 帧远小于这个值，超过就认为是错位读出来的假长度 */
    private static final int MAX_FRAME_BYTES = 8192;
    /** 连续读到这么多「无效长度」才放弃同步：坏帧之后通常下一帧就是好的 */
    private static final int MAX_INVALID_FRAMES = 16;
    /** 帧数硬上限取 int 天花板（约 1 亿帧 / 24 天），不再限制业务时长；循环仍有硬边界防死循环 */
    private static final int MAX_FRAMES = Integer.MAX_VALUE;
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private SilkUtil() {
    }

    public static boolean isSilk(File file) {
        if (file == null || !file.isFile() || file.length() < 9) {
            return false;
        }
        byte[] head;
        try {
            head = readHead(file, 12);
        } catch (Throwable t) {
            return false;
        }
        return isSilkBytes(head);
    }

    public static boolean isSilkBytes(byte[] b) {
        if (b == null) {
            return false;
        }
        if (b.length >= 9 && matchesHeader(b, 0)) {
            return true;
        }
        return b.length >= 10 && (b[0] & 0xFF) == 0x02 && matchesHeader(b, 1);
    }

    private static boolean matchesHeader(byte[] b, int offset) {
        for (int i = 0; i < Constants.SILK_HEADER.length(); i++) {
            if (b[offset + i] != (byte) Constants.SILK_HEADER.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 真正的帧数据起点：跳过可选的 0x02 前缀和开头连续的若干 {@code #!SILK_V3}。
     *
     * <p>真机 366517B 产物实测是 {@code 0x02 + 两个 #!SILK_V3}，旧实现只认定 10 字节头，
     * 从第二个头的 "  !" (0x2321=8483) 开始当帧长，把完整文件数成 4 帧。这里最多认 4 个
     * 连续头（32 字节窗口），既能兼容历史产物，也不会把正常帧数据误吞。
     */
    public static int headerLength(File file) {
        byte[] head = readHead(file, 32);
        if (head == null || head.length == 0) {
            return 0;
        }
        int off = (head[0] & 0xFF) == 0x02 ? 1 : 0;
        int seen = 0;
        while (seen < 4 && off + Constants.SILK_HEADER.length() <= head.length
                && matchesHeader(head, off)) {
            off += Constants.SILK_HEADER.length();
            seen++;
        }
        return off;
    }

    /** 按帧数 * 20ms 估算时长（0 长度帧也是合法帧） */
    public static long durationMs(File file) {
        return durationMs(file, null);
    }

    /**
     * 按帧数 * 20ms 估算时长。
     *
     * <p>关键真相：SILK 的 0 长度帧是 DTX 静音帧，<b>同样代表 20ms 音频</b>，不是坏帧。
     * 真机 366517B/133s 的语音里大量静音帧，旧实现把 len==0 当异常、连续 16 次就停，
     * 只数出 4 帧 = 80ms，导致「产物时长异常」误判。现在 0 长度帧照常计数、不计 invalid。
     *
     * <p>只有异常大 / 超过文件剩余字节的非法长度才走滑动窗口重新同步：前进 1 字节，
     * 拿相邻 2 字节当长度试，连续 {@link #MAX_INVALID_FRAMES} 次失败或读到文件尾才停。
     * 帧数和字节数都有硬上限，不会死循环也不会越界。
     *
     * @param zeroFramesOut 可选的长度>=1 的数组，回填 0 长度（DTX 静音）帧数量
     */
    public static long durationMs(File file, int[] zeroFramesOut) {
        if (zeroFramesOut != null && zeroFramesOut.length > 0) {
            zeroFramesOut[0] = 0;
        }
        if (!isSilk(file)) {
            return 0L;
        }
        InputStream in = null;
        try {
            int header = headerLength(file);
            long total = file.length();
            in = new BufferedInputStream(new FileInputStream(file), 16 * 1024);
            if (skipFully(in, header) < header) {
                return 0L;
            }
            long consumed = header;
            byte[] win = new byte[2];
            if (readFully(in, win, 2) < 2) {
                return 0L;
            }
            consumed += 2L;
            int frames = 0;
            int invalid = 0;
            boolean badReported = false;
            while (frames < MAX_FRAMES) {
                int len = (win[0] & 0xFF) | ((win[1] & 0xFF) << 8);
                long remaining = total - consumed;
                if (len == 0) {
                    // DTX 静音帧：只有 2 字节头、无负载，但照样是一帧 20ms
                    frames++;
                    invalid = 0;
                    if (zeroFramesOut != null && zeroFramesOut.length > 0) {
                        zeroFramesOut[0]++;
                    }
                    if (readFully(in, win, 2) < 2) {
                        break;
                    }
                    consumed += 2L;
                    continue;
                }
                if (len <= MAX_FRAME_BYTES && len <= remaining && skipFully(in, len) == len) {
                    consumed += len;
                    frames++;
                    invalid = 0;
                    if (readFully(in, win, 2) < 2) {
                        break;
                    }
                    consumed += 2L;
                    continue;
                }
                // 非法长度（异常大 / 超过剩余字节 / 负载被截断）：滑动 1 字节重新找帧边界
                if (!badReported) {
                    badReported = true;
                    long badOffset = Math.max(0L, consumed - 2L);
                    LogX.w("诊断 SILK 非法帧: offset=" + badOffset + " len=" + len
                            + " 8字节=" + hexAt(file, badOffset));
                }
                if (++invalid >= MAX_INVALID_FRAMES) {
                    break;
                }
                int b = in.read();
                if (b < 0) {
                    break;
                }
                win[0] = win[1];
                win[1] = (byte) b;
                consumed++;
            }
            return (long) frames * Constants.SILK_FRAME_MS;
        } catch (Throwable t) {
            return 0L;
        } finally {
            closeQuietly(in);
        }
    }

    /** 超过 maxMs 的部分裁掉（重新写一个文件） */
    public static File trim(File src, int maxMs, File dst) throws Exception {
        int maxFrames = Math.max(1, maxMs / Constants.SILK_FRAME_MS);
        int headerLen = headerLength(src);
        byte[] header = readHead(src, headerLen);
        InputStream in = null;
        BufferedOutputStream out = null;
        try {
            in = new BufferedInputStream(new FileInputStream(src), 16 * 1024);
            skipFully(in, headerLen);
            File parent = dst.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            out = new BufferedOutputStream(new FileOutputStream(dst), 16 * 1024);
            out.write(header);
            // 与 durationMs() 用同一套重新同步策略：否则裁剪时遇到坏帧提前停，
            // 文件被截短，而上报的时长仍按完整帧数算，气泡和文件又对不上。
            long total = src.length();
            long consumed = headerLen;
            byte[] win = new byte[2];
            int frames = 0;
            int invalid = 0;
            if (readFully(in, win, 2) < 2) {
                out.flush();
                return dst;
            }
            consumed += 2L;
            while (frames < maxFrames) {
                int len = (win[0] & 0xFF) | ((win[1] & 0xFF) << 8);
                long remaining = total - consumed;
                if (len == 0) {
                    // DTX 静音帧：原样写回 2 字节头（无负载），并计入 20ms 时长
                    out.write(win);
                    frames++;
                    invalid = 0;
                    if (readFully(in, win, 2) < 2) {
                        break;
                    }
                    consumed += 2L;
                    continue;
                }
                if (len > 0 && len <= MAX_FRAME_BYTES && len <= remaining) {
                    byte[] payload = new byte[len];
                    if (readFully(in, payload, len) < len) {
                        break;
                    }
                    consumed += len;
                    out.write(win);
                    out.write(payload);
                    frames++;
                    invalid = 0;
                    if (readFully(in, win, 2) < 2) {
                        break;
                    }
                    consumed += 2L;
                    continue;
                }
                if (++invalid >= MAX_INVALID_FRAMES) {
                    break;
                }
                int b = in.read();
                if (b < 0) {
                    break;
                }
                win[0] = win[1];
                win[1] = (byte) b;
                consumed++;
            }
            out.flush();
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
        return dst;
    }

    /**
     * 按帧把长 SILK 切成多段，每段自带完整头、时长 ≤ segmentMs。
     *
     * <p>用途：微信 silk_inject 直发链路对单个文件的首次上传有体积闸门（实测 305KB 能发、
     * 745KB 首传失败需二次点击），但分段后每段 ≈60s×32kbps÷8=240KB 能首发成功。每段是
     * 独立文件，由发送侧各走一次 startRecord→finishRecord→doScene，成为独立语音气泡。
     *
     * <p>帧边界切分是安全的：SILK 每帧独立解码（FunBox 的「音频剪辑」就是从预编码 SILK
     * 里拖圆点取任意帧区间），播放器能从任意帧开始播。0 长度 DTX 帧也照常携带。
     * 解析与 {@link #durationMs(File, int[])} / {@link #trim} 共用同一套重新同步策略。
     *
     * @return 每段一个文件（写在 dir 里，调用方负责删）；无有效帧返回空列表
     */
    public static List<File> split(File src, int segmentMs, File dir) throws Exception {
        List<File> out = new ArrayList<File>();
        if (!isSilk(src) || segmentMs <= 0) {
            return out;
        }
        int maxFrames = Math.max(1, segmentMs / Constants.SILK_FRAME_MS);
        int headerLen = headerLength(src);
        byte[] header = readHead(src, headerLen);
        long total = src.length();
        InputStream in = null;
        BufferedOutputStream cur = null;
        File curFile = null;
        int curFrames = 0;
        byte[] win = new byte[2];
        int invalid = 0;
        try {
            in = new BufferedInputStream(new FileInputStream(src), 16 * 1024);
            skipFully(in, headerLen);
            long consumed = headerLen;
            if (readFully(in, win, 2) < 2) {
                return out;
            }
            consumed += 2L;
            while (true) {
                if (curFile == null) {
                    curFile = new File(dir == null ? new File(System.getProperty("java.io.tmpdir", "/data/local/tmp"))
                            : dir, "vh_seg_" + System.currentTimeMillis() + "_" + out.size() + ".silk");
                    File parent = curFile.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    cur = new BufferedOutputStream(new FileOutputStream(curFile), 16 * 1024);
                    cur.write(header);
                    curFrames = 0;
                }
                int len = (win[0] & 0xFF) | ((win[1] & 0xFF) << 8);
                long remaining = total - consumed;
                boolean wrote = false;
                if (len == 0) {
                    // DTX 静音帧：2 字节头，无负载，照样是一帧 20ms
                    cur.write(win);
                    curFrames++;
                    invalid = 0;
                    wrote = true;
                    if (readFully(in, win, 2) < 2) {
                        break;
                    }
                    consumed += 2L;
                } else if (len > 0 && len <= MAX_FRAME_BYTES && len <= remaining) {
                    byte[] payload = new byte[len];
                    if (readFully(in, payload, len) < len) {
                        break;
                    }
                    consumed += len;
                    cur.write(win);
                    cur.write(payload);
                    curFrames++;
                    invalid = 0;
                    wrote = true;
                    if (readFully(in, win, 2) < 2) {
                        break;
                    }
                    consumed += 2L;
                } else {
                    // 坏帧：滑动 1 字节重新找边界，与 durationMs/trim 一致
                    if (++invalid >= MAX_INVALID_FRAMES) {
                        break;
                    }
                    int b = in.read();
                    if (b < 0) {
                        break;
                    }
                    win[0] = win[1];
                    win[1] = (byte) b;
                    consumed++;
                }
                if (wrote && curFrames >= maxFrames) {
                    cur.flush();
                    cur.close();
                    cur = null;
                    out.add(curFile);
                    curFile = null;
                    curFrames = 0;
                }
            }
            if (cur != null) {
                cur.flush();
                if (curFrames > 0) {
                    out.add(curFile);
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    curFile.delete();
                }
            }
        } finally {
            closeQuietly(in);
            closeQuietly(cur);
        }
        return out;
    }

    /** 裸 SILK 帧补上头（远端转码服务经常只返回负载） */
    /**
     * 确保 SILK 文件头符合宿主要求。
     *
     * <p>两种合法形态：
     * <ul>
     *   <li>{@code #!SILK_V3}（9 字节）—— 开源工具默认</li>
     *   <li>{@code 0x02 + #!SILK_V3}（10 字节）—— 微信 8.0.80 本地语音实际用的形态</li>
     * </ul>
     *
     * <p>坑一：这里不能再用 {@code isSilk(file)} 做提前返回 —— 我们自己的文件本身就是 SILK
     * （以 #!SILK_V3 开头），会直接返回导致 0x02 永远补不上；而微信播放器读的就是这个字节，
     * 结果是「气泡发出去了，点开没声音」。所以按首字节判断是否已经带前缀。
     *
     * <p>坑二（真机实证）：native pcmToSilk 的产物<b>已经带了 #!SILK_V3</b>，旧实现在这种情况下
     * 又写了一遍 0x02 + SILK_HEADER，变成两个头，帧统计从第二个头开始全乱。现在已带头的
     * 文件只补 0x02，绝不重复写完整头。
     */
    public static void ensureHeader(File file, boolean prefixByte) throws Exception {
        if (file == null || !file.isFile() || file.length() < 9) {
            return;
        }
        byte[] head = readHead(file, 12);
        if (head == null || head.length < 9) {
            return;
        }
        boolean alreadyPrefixed = (head[0] & 0xFF) == 0x02;
        boolean hasMagic = matchesHeader(head, 0);
        if (!hasMagic && !alreadyPrefixed) {
            // 既不是 #!SILK_V3 也不是 0x02 前缀：不是 SILK，不碰
            return;
        }
        if (alreadyPrefixed || !prefixByte) {
            // 已经有前缀，或调用方不需要前缀：保持原样
            return;
        }
        File tmp = new File(file.getAbsolutePath() + ".hdr.tmp");
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(file);
            out = new FileOutputStream(tmp);
            // 文件已有 #!SILK_V3：只补一个 0x02，原文件（含它自己的头）整段拷过去
            out.write(0x02);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
        if (!tmp.renameTo(file)) {
            copy(tmp, file);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void copy(File src, File dst) throws Exception {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    /** 只读方式取指定 offset 的 8 字节 hex，不影响正在扫描的流 */
    private static String hexAt(File file, long offset) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            if (offset < 0L || offset >= raf.length()) {
                return "";
            }
            raf.seek(offset);
            byte[] b = new byte[8];
            int n = raf.read(b);
            if (n <= 0) {
                return "";
            }
            StringBuilder sb = new StringBuilder(n * 3);
            for (int i = 0; i < n; i++) {
                if (i > 0) {
                    sb.append(' ');
                }
                int v = b[i] & 0xFF;
                sb.append(HEX[v >> 4]).append(HEX[v & 0x0F]);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "?";
        } finally {
            closeQuietly(raf);
        }
    }

    private static byte[] readHead(File file, int length) {
        if (file == null || !file.isFile()) {
            return new byte[0];
        }
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] buf = new byte[length];
            int n = in.read(buf);
            if (n <= 0) {
                return new byte[0];
            }
            if (n == length) {
                return buf;
            }
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        } catch (Throwable t) {
            return new byte[0];
        } finally {
            closeQuietly(in);
        }
    }

    private static long skipFully(InputStream in, long count) throws Exception {
        long remaining = count;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    break;
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
        return count - remaining;
    }

    private static int readFully(InputStream in, byte[] buf, int length) throws Exception {
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n < 0) {
                break;
            }
            offset += n;
        }
        return offset;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
