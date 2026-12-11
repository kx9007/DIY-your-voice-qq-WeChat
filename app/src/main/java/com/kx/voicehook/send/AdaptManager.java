package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.MainThread;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 宿主 dex 适配状态与维护（与 Wtonec 的 DexCacheManager 同思路）。
 *
 * <p><b>职责</b>：
 * <ul>
 *   <li><b>首次进入自动适配</b>：宿主进程起来后后台扫 dex 定位语音链路，
 *       用户无感；悬浮窗面板实时显示「适配中 / 已适配 / 未适配」。</li>
 *   <li><b>指纹维护</b>：适配结果按「包名+版本+APK 大小」缓存。宿主升级
 *       指纹变化 → 自动作废重扫；版本没变 → 直接读缓存，零开销。</li>
 *   <li><b>手动重适配</b>：面板点适配状态行可强制重扫（版本预发布、多渠道包等场景）。</li>
 * </ul>
 *
 * <p>适配引擎是 {@link DexResolver}（语义锚点 + 签名筛选），本类只管状态与触发。
 */
public final class AdaptManager {

    public static final int STATE_IDLE = 0;      // 未开始（宿主刚启动）
    public static final int STATE_ADAPTING = 1;  // 适配中（后台扫 dex）
    public static final int STATE_ADAPTED = 2;   // 已适配（缓存或扫描成功）
    public static final int STATE_FAILED = 3;    // 适配失败（扫描未命中）

    /** 适配状态变化回调（主线程） */
    public interface Listener {
        void onAdaptStateChanged(int state, String hostVersion, String detail);

        /** 扫描进度：percent 0-100，stage 为当前阶段文案。默认空实现，兼容旧监听器 */
        default void onProgress(final int percent, final String stage) {
        }
    }

    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    private static volatile int sState = STATE_IDLE;
    private static volatile String sDetail = "";
    private static volatile boolean sRunning;

    private AdaptManager() {
    }

    public static void addListener(Listener l) {
        if (l != null) {
            LISTENERS.add(l);
        }
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    public static int state() {
        return sState;
    }

    public static String detail() {
        return sDetail;
    }

    /** 是否正在适配（面板据此决定是否重置进度条） */
    public static boolean isRunning() {
        return sRunning;
    }

    /** 把后台 dex 扫描进度切到主线程转发给监听器 */
    private static void publishProgress(final int percent, final String stage) {
        MainThread.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : LISTENERS) {
                    try {
                        l.onProgress(percent, stage);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    /** 当前宿主版本名（如 8.0.80）；取不到时返回空串 */
    public static String hostVersion() {
        try {
            android.content.pm.PackageInfo pi = HostEnv.app().getPackageManager()
                    .getPackageInfo(HostEnv.pkg(), 0);
            return pi.versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 首次进入自动适配：宿主启动后调用一次。已在适配/已适配时直接返回，
     * 否则后台跑 {@link DexResolver#obtain()}（缓存命中秒回，未命中扫 dex）。
     */
    public static void ensureAdapted() {
        if (sState == STATE_ADAPTED || sRunning) {
            return;
        }
        start(false);
    }

    /** 强制重适配：作废缓存重扫 dex（面板手动触发） */
    public static void readapt() {
        DexResolver.invalidate();
        start(true);
    }

    private static void start(final boolean forced) {
        synchronized (AdaptManager.class) {
            if (sRunning) {
                return;
            }
            sRunning = true;
        }
        // QQ NT 直发（silk_inject）走 QRoute/内核 API，完全不依赖微信五步链的 dex 类，
        // 扫 dex 只会误报「适配未命中」。直接标记就绪，不给用户无意义的红字提示。
        if (isQqHost()) {
            setState(STATE_ADAPTED, "QQ NT 直发就绪（无需 dex 适配）");
            publishProgress(100, "QQ 直发无需适配");
            sRunning = false;
            return;
        }
        setState(STATE_ADAPTING, forced ? "强制重适配中…" : "首次适配中…");
        // 把 dex 扫描的阶段进度切到主线程转发给面板（DexResolver 在后台线程回调）
        DexResolver.setProgressReceiver(new DexResolver.ProgressReceiver() {
            @Override
            public void onProgress(int percent, String stage) {
                publishProgress(percent, stage);
            }
        });
        EXEC.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    DexResolver.Link link = DexResolver.obtain();
                    if (link != null && link.complete()) {
                        String detail = link.startClass + " · 上传 " + link.uploadClass;
                        setState(STATE_ADAPTED, detail);
                        LogX.i("适配完成: " + link);
                        // 顺手把发送队列 hook 起来：图片链路的捕获式直发靠它抓场景对象，
                        // 用户之后手发一张图片就能完成捕获（不用先发语音才生效）。
                        try {
                            new SilkInjectSender(com.kx.voicehook.core.ConfigStore.config()
                                    .appForPackage(HostEnv.pkg())).init();
                        } catch (Throwable t) {
                            LogX.w("队列捕获 hook 预挂失败（不影响语音发送）: " + t);
                        }
                        // 微信图片入口真值 hook 急安装：不依赖悬浮球首次发图——
                        // 用户在微信相册正常发图（SendImgProxyUI）时就要抓到 extras 真值
                        if (HostEnv.pkg().startsWith(com.kx.voicehook.Constants.WECHAT_PKG)) {
                            try {
                                WechatImageSender.installHostHooks();
                            } catch (Throwable t) {
                                LogX.w("微信发图入口 hook 急安装失败（不影响发送）: " + t);
                            }
                            // 1.0.79 回归修复：暂时停用 UploadFailureWatcher。
                            // 它 hook 了 NetSceneBase(n1) 全部 fail/error 方法——正是上传
                            // 回调所在类。能发送的 1.0.72 没有这个 hook；真机实证装上后
                            // 首传 msgSvrId=0、红色感叹号。先按干净链路恢复发送，
                            // 诊断代码用配置开关按需再启。
                            // try { UploadFailureWatcher.install(); } catch (Throwable t) {
                            //     LogX.w("上传失败监视器急安装失败（不影响发送）: " + t);
                            // }
                        }
                    } else {
                        setState(STATE_FAILED, describeMissing(link));
                        LogX.w("适配未命中: " + link);
                    }
                } catch (Throwable t) {
                    setState(STATE_FAILED, "适配异常: " + t.getClass().getSimpleName());
                    LogX.w("适配异常", t);
                } finally {
                    DexResolver.setProgressReceiver(null);
                    sRunning = false;
                }
            }
        });
    }

    private static String describeMissing(DexResolver.Link link) {
        if (link == null) {
            return "宿主 dex 不可读";
        }
        StringBuilder sb = new StringBuilder();
        if (link.startClass == null) {
            sb.append("录音管理类 ");
        }
        if (link.uploadClass == null) {
            sb.append("上传场景类 ");
        }
        if (link.queueClass == null) {
            sb.append("发送队列类 ");
        }
        if (sb.length() == 0) {
            sb.append("链路不完整 ");
        }
        sb.append("未定位，走备用通道。");
        // 配置驱动扫描的诊断：每个角色命中/缺失原因，便于新版本补 adapt 关键词
        if (link.diagnostics != null && !link.diagnostics.isEmpty()) {
            sb.append(" [").append(link.diagnostics).append("]");
        }
        return sb.toString();
    }

    /** 面板状态行文案 */
    public static String statusText() {
        switch (sState) {
            case STATE_ADAPTING:
                return "适配：正在扫描宿主 dex（首次约数秒）…";
            case STATE_ADAPTED:
                if (isQqHost()) {
                    return "适配：QQ NT 直发就绪 · 无需 dex 适配";
                }
                String v = hostVersion();
                String host = v.isEmpty() ? "当前宿主" : "微信 " + v;
                if (SenderFactory.nativeTaskReady()) {
                    return "适配：native 直发链路就绪（" + host + "）· 点按重新适配";
                }
                return "适配：已就绪（" + host + "）· 点按重新适配";
            case STATE_FAILED:
                return "适配：未命中 —— " + sDetail;
            default:
                return "适配：待启动";
        }
    }

    public static int statusColor(int okColor, int warnColor, int dangerColor) {
        switch (sState) {
            case STATE_ADAPTED:
                return okColor;
            case STATE_FAILED:
                return dangerColor;
            default:
                return warnColor;
        }
    }

    /** 是否为 QQ 宿主（NT 直发通道，不依赖 dex 适配） */
    private static boolean isQqHost() {
        String pkg = HostEnv.pkg();
        return pkg != null && (pkg.contains("mobileqq") || pkg.equals("com.tencent.mobileqq"));
    }

    private static void setState(int state, String detail) {
        sState = state;
        sDetail = detail == null ? "" : detail;
        final String version = hostVersion();
        final String d = sDetail;
        MainThread.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : LISTENERS) {
                    try {
                        l.onAdaptStateChanged(sState, version, d);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }
}
