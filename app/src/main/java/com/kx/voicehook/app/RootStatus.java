package com.kx.voicehook.app;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * 设备 Root 自检（只读探测，不弹权限框）。
 *
 * <p>为什么不用 {@code su -c id} 那种办法：现代 Magisk / KernelSU 都会弹授权框，
 * 为了在首页显示一行状态就去打断用户、还可能被用户点「拒绝」从而误判，得不偿失。
 * 这里改成几条静态线索，从强到弱：
 * <ol>
 *   <li>装着哪个 Root 管理器（Magisk / KernelSU / APatch / SuperSU …）；
 *       Android 11 起要能在清单 {@code <queries>} 里声明才看得见，已声明。
 *       把管理器「隐藏」或改名之后就查不到了，所以还要看下面两条。</li>
 *   <li>本进程的 {@code /proc/self/maps}、{@code /proc/self/mounts} 里有没有
 *       zygisk / magisk / ksud 之类注入痕迹 —— 被注入的进程自己就能看到，
 *       不需要任何权限，是目前对「隐藏了管理器的 Magisk」最可靠的旁证。</li>
 *   <li>系统里有没有 {@code su} 可执行文件、是否 {@code test-keys} 调试签名。</li>
 * </ol>
 *
 * <p>最后一条兜底：如果 LSPosed 已经加载了本模块（{@link Status#isActive()}），
 * 设备必然具备 root 级注入能力，此时显示「已 Root」而不是「未 Root」——
 * 不然首页会出现「LSPosed 已激活 + 未 Root」这种自相矛盾的画面。
 *
 * <p>被 Magisk DenyList / Shizuku 完整隐藏时以上都看不到，那就如实显示未 Root。
 */
public final class RootStatus {

    private static final String TAG = "VoiceHook";

    /** 包名 + 显示名，顺序即优先级（同时装多个时认第一个） */
    private static final String[][] MANAGERS = {
            {"com.topjohnwu.magisk", "Magisk"},
            {"com.rifsxd.ksunext", "KernelSU Next"},
            {"me.weishu.kernelsu", "KernelSU"},
            {"me.bmax.apatch", "APatch"},
            {"eu.chainfire.supersu", "SuperSU"},
            {"com.koushikdutta.superuser", "Superuser"},
            {"com.kingroot.kinguser", "KingRoot"},
            {"com.zachspong.temprootremovejb", "TempRoot"},
    };

    /** 常规 su 落点；老设备上这些路径真实存在，新设备上通常只能靠管理器判断 */
    private static final String[] SU_PATHS = {
            "/system/bin/su", "/system/xbin/su", "/system/sbin/su", "/sbin/su",
            "/su/bin/su", "/vendor/bin/su", "/data/local/su", "/data/local/bin/su",
            "/data/local/xbin/su", "/system/bin/.ext/su", "/system/bin/failsafe/su",
            "/debug_ramdisk/su",
    };

    /** 一次探测结果缓存：Activity 反复 onResume 不必每次都查一遍包管理器 */
    private static String sLabel;

    private RootStatus() {
    }

    /**
     * @return 已 Root 时返回管理器名（如 {@code "Magisk"}、{@code "KernelSU"}，
     *         只知道有 root 不知道是谁时返回 {@code "已 Root"}）；未 Root 返回空串。
     */
    public static String label(Context ctx) {
        if (sLabel != null) {
            return sLabel;
        }
        sLabel = detect(ctx);
        return sLabel;
    }

    /** 是否已 Root（等价于 {@link #label(Context)} 非空） */
    public static boolean isRooted(Context ctx) {
        return !label(ctx).isEmpty();
    }

    private static String detect(Context ctx) {
        String byPkg = detectByPackage(ctx);
        if (!byPkg.isEmpty()) {
            Log.i(TAG, "Root 检测：管理器 = " + byPkg);
            return byPkg;
        }
        String byMount = scanProc("/proc/self/mounts", 256 * 1024);
        if (byMount != null) {
            Log.i(TAG, "Root 检测：挂载痕迹 = " + byMount);
            return byMount;
        }
        String byMaps = scanProc("/proc/self/maps", 1024 * 1024);
        if (byMaps != null) {
            Log.i(TAG, "Root 检测：maps 痕迹 = " + byMaps);
            return byMaps;
        }
        if (hasSuBinary()) {
            Log.i(TAG, "Root 检测：找到 su 可执行文件");
            return "已 Root";
        }
        String tags = Build.TAGS;
        if (tags != null && tags.contains("test-keys")) {
            Log.i(TAG, "Root 检测：test-keys 调试签名");
            return "已 Root";
        }
        if (Status.isActive()) {
            Log.i(TAG, "Root 检测：只能确认 LSPosed 已加载，按已 Root 显示");
            return "已 Root";
        }
        Log.i(TAG, "Root 检测：没有任何 root 痕迹");
        return "";
    }

    private static String detectByPackage(Context ctx) {
        if (ctx == null) {
            return "";
        }
        android.content.pm.PackageManager pm = ctx.getPackageManager();
        for (String[] row : MANAGERS) {
            try {
                pm.getPackageInfo(row[0], 0);
                return row[1];
            } catch (Throwable ignored) {
                // 没装 / 被包可见性挡住，都算「这条路看不到」
            }
        }
        return "";
    }

    private static boolean hasSuBinary() {
        for (String path : SU_PATHS) {
            try {
                if (new File(path).exists()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /**
     * 扫一个 /proc 文件，命中已知注入痕迹就返回对应的 Root 方案名。
     * 只读自己的进程信息，任何权限都不用申请。
     */
    private static String scanProc(String path, int maxBytes) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new FileReader(path));
            String line;
            int read = 0;
            while ((line = reader.readLine()) != null) {
                read += line.length() + 1;
                if (read > maxBytes) {
                    break;
                }
                String hit = match(line);
                if (hit != null) {
                    return hit;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** 一行内容 → 命中哪个方案（大小写都不敏感，Magisk 的挂载点写法比较随意） */
    private static String match(String line) {
        String l = line.toLowerCase();
        if (l.contains("ksud") || l.contains("/data/adb/ksu") || l.contains("kernelsu")) {
            return "KernelSU";
        }
        if (l.contains("apatch")) {
            return "APatch";
        }
        // magisk / zygisk 都算 Magisk 系（Zygisk Next 之类也是挂在 Magisk 上跑的）
        if (l.contains("magisk") || l.contains("zygisk")) {
            return "Magisk";
        }
        if (l.contains("superuser") || l.contains("supersu")) {
            return "SuperSU";
        }
        return null;
    }
}
