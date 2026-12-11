package com.kx.voicehook.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.kx.voicehook.Constants;
import com.kx.voicehook.LogX;
import com.kx.voicehook.audio.AudioDecoder;
import com.kx.voicehook.audio.SilkCodec;
import com.kx.voicehook.audio.SilkConverter;
import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.ConfigStore;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.InterfaceConfig;
import com.kx.voicehook.core.MainThread;
import com.kx.voicehook.core.ManualTalker;
import com.kx.voicehook.core.ModuleAssets;
import com.kx.voicehook.net.Fetcher;
import com.kx.voicehook.net.Http;
import com.kx.voicehook.net.ImageLoader;
import com.kx.voicehook.net.MediaItem;
import com.kx.voicehook.net.MediaResolver;
import com.kx.voicehook.net.SearchEngine;
import com.kx.voicehook.net.StreamProxy;
import com.kx.voicehook.send.AdaptManager;
import com.kx.voicehook.send.ImageSender;
import com.kx.voicehook.send.SenderFactory;
import com.kx.voicehook.send.VoiceSender;
import com.kx.voicehook.source.JsSource;
import com.kx.voicehook.source.SourceDef;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 悬浮球 + 搜索面板。
 *
 * 直接加在聊天 Activity 的 decorView 上，所以不需要 SYSTEM_ALERT_WINDOW 权限，
 * 也不会出现“在其他应用上层显示”的授权弹窗。
 */
public final class FloatingWindow {

    private final Activity activity;
    private final FrameLayout root;
    /** 悬浮球容器：空闲时是头像，播放音乐时变专辑封面 + 彩虹进度环 */
    private final FrameLayout bubble;
    private TextView bubbleLabel;
    private ImageView bubbleAvatar;
    /** APK 里打包的离线头像，网络头像没下来时显示的就是它 */
    private Bitmap bubbleOffline;
    private ImageView bubbleCover;
    private MusicRingView bubbleRing;
    private String bubbleTextDefault = "音";

    /** 悬浮球默认头像：在线用这张，没网就用 APK 里打包的同一张 */
    private static final String BUBBLE_AVATAR_URL =
            "https://q.qlogo.cn/headimg_dl?dst_uin=1661993235&spec=640&img_type=jpg";
    private static final String BUBBLE_AVATAR_ASSET = "bubble_avatar.jpg";
    private final DisplayMetrics metrics;
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    private ChatSession session;
    private AppConfig app;
    private int mountRetries;
    private boolean mountLogged;

    private FrameLayout scrim;
    private LinearLayout card;
    private LinearLayout tabsRow;
    private LinearLayout searchRow;
    private LinearLayout footerRow;
    private ListView listView;
    private EditText searchInput;
    private TextView statusView;
    private TextView adaptView;
    private ProgressBar adaptProgress;
    private TextView adaptStage;
    private TextView chatLabel;
    private TextView kindChip;
    private TextView searchButton;
    private TextView configText;
    private TextView tabMusic;
    private TextView tabImage;
    private TextView tabScript;
    private TextView tabConfig;
    private ScrollView configScroll;

    /** 脚本页：脚本列表（一个脚本 = 一个源，搜索+解析同文件），和音乐/图片列表互斥显示 */
    private LinearLayout scriptTools;
    private ListView scriptList;
    private SourceAdapter scriptAdapter;
    /** 当前显示（已按分类过滤）的脚本 */
    private final List<SourceDef> scripts = new ArrayList<>();
    /** 全部脚本，过滤前的那份底表 —— 切分类只是换显示，不动它 */
    private final List<SourceDef> allScripts = new ArrayList<>();
    /** 脚本页顶部的分类筛选条：全部 / 音乐 / 图片 */
    private LinearLayout scriptFilterRow;
    /** all / music / image */
    private String scriptFilter = "all";
    /** 上一次待在「音乐/图片」页时是哪一类：进脚本页时筛选项直接跟着它走 */
    private String lastKind = "music";
    /** 图片页顶部的分组 / 排序 / 布局条（脚本没声明分组时就只有布局切换） */
    private HorizontalScrollView galleryBar;
    private LinearLayout galleryChips;
    private ScrollView waterfallScroll;
    private LinearLayout waterfallList;
    private final List<com.kx.voicehook.source.JsSource.Group> imageGroups = new ArrayList<>();
    private final List<com.kx.voicehook.source.JsSource.Group> imageSorts = new ArrayList<>();
    /** 当前分组 id（空=全部）、排序 id（空=默认）、是否瀑布流 */
    private String imageGroup = "";
    private String imageSort = "";
    private boolean imageWaterfall = false;

    /** 悬浮球封面已经转过的角度（暂停不清零，下次接着转） */
    private float coverAngle = 0f;
    private boolean coverSpinning = false;
    private Runnable coverSpinRunnable;

    private final List<MediaItem> items = new ArrayList<>();
    private Adapter adapter;
    /** 分页：当前第几页、还有没有下一页、正在加载下一页 */
    private int searchPage = 1;
    private boolean hasMore = false;
    private boolean loadingMore = false;
    /** 当前列表是「榜单/首页」还是关键词搜索结果（决定状态栏文案与分页文案） */
    private boolean homeMode = true;
    private boolean searching;
    /** 每次搜索自增：切 tab/换源后，旧请求回来时靠它丢弃，免得把上一页的结果塞进新列表 */
    private int searchSeq = 0;
    private long lastHomeAt = 0L;

    private String mode = "music";
    private String keyword = "";
    private boolean busy;
    private boolean destroyed;
    private boolean visible = true;
    private volatile long reShowDelayMs = 0L;

    private MediaPlayer player;
    private String playingUrl;

    /** 发送进度弹窗（1.0.10）：静默发送全程可见、不抢触摸，完成自动关闭 */
    private FrameLayout progressOverlay;
    private TextView progressTitle;
    private TextView progressStep;
    private TextView progressDetail;
    private ProgressBar progressBar;
    /** 当前进度条标题的媒体类型（图片/文件/语音）：startSend 按条目类型动态设置 */
    private volatile String sendKind = "语音";
    /** 试听进度条（1.0.10）：播放中显示，可拖动 */
    private LinearLayout previewRow;
    private SeekBar seekBar;
    private TextView timeLabel;
    private volatile boolean seekDragging;
    private volatile boolean tickRunning;
    /** 在线试听用的本地流代理（播完/停止即关闭，不落盘） */
    private StreamProxy previewProxy;
    /** 当前播放/正在解析的条目（用对象身份判断，两步式接口没有确定 URL） */
    private MediaItem playingItem;
    private Dialog activeDialog;

    public FloatingWindow(Activity activity, ChatSession session) {
        this.activity = activity;
        this.session = session;
        this.app = session != null && session.app != null ? session.app : resolveApp();
        this.metrics = activity.getResources().getDisplayMetrics();
        // 复刻 miuix(HyperOS) 视觉：按系统深浅色刷新主题色
        Ui.init(activity);
        // 音乐红 / 图片蓝 / 其他绿，具体用哪个由模块 App 的「主题色」决定
        Ui.loadKindPalette(activity);

        // 脚本里的 alert / toast / store 走这里：弹窗用悬浮窗自己的样式，存储用模块的 prefs
        com.kx.voicehook.source.JsSource.setUiBridge(new com.kx.voicehook.source.JsSource.UiBridge() {
            @Override
            public void alert(final String title, final String message) {
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed) {
                            showInfoDialog(title, message);
                        }
                    }
                });
            }

            /**
             * confirm / prompt 是阻塞的：脚本线程在这里等用户点完。
             * 弹窗挂在悬浮窗自己的 root 上（不开新窗口），层级和触摸都可控。
             * 万一脚本是在主线程跑的（极少），退回「弹了就走」，绝不死锁。
             */
            @Override
            public boolean confirm(final String title, final String message) {
                if (destroyed) {
                    return false;
                }
                final boolean[] result = new boolean[]{false};
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    MiuixDialog.confirmOverlay(root, activity, title, message, mode,
                            "确定", "取消", null);
                    return false;
                }
                final java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            MiuixDialog.confirmOverlay(root, activity, title, message, mode,
                                    "确定", "取消", new MiuixDialog.Result() {
                                        @Override
                                        public void onResult(boolean ok, String text) {
                                            result[0] = ok;
                                            latch.countDown();
                                        }
                                    });
                        } catch (Throwable t) {
                            latch.countDown();
                        }
                    }
                });
                try {
                    latch.await(180, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                    Thread.currentThread().interrupt();
                }
                return result[0];
            }

            @Override
            public String prompt(final String title, final String message, final String def) {
                if (destroyed) {
                    return null;
                }
                final String[] result = new String[]{null};
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    MiuixDialog.promptOverlay(root, activity, title, message, mode, def,
                            "确定", "取消", null);
                    return null;
                }
                final boolean[] done = new boolean[]{false};
                final java.util.concurrent.CountDownLatch latch =
                        new java.util.concurrent.CountDownLatch(1);
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            MiuixDialog.promptOverlay(root, activity, title, message, mode, def,
                                    "确定", "取消", new MiuixDialog.Result() {
                                        @Override
                                        public void onResult(boolean ok, String text) {
                                            result[0] = ok ? text : null;
                                            latch.countDown();
                                        }
                                    });
                        } catch (Throwable t) {
                            latch.countDown();
                        }
                    }
                });
                try {
                    latch.await(300, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Throwable ignored) {
                    Thread.currentThread().interrupt();
                }
                return result[0];
            }

            @Override
            public void toast(final String message) {
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed) {
                            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }

            @Override
            public Context context() {
                return activity;
            }
        });

        root = new FrameLayout(activity) {
            /**
             * 不参与宿主的 WindowInsets 分发。
             *
             * 挂在 decorView 平级时，MATCH_PARENT 的子 View 会一起参与 insets 计算，
             * 微信聊天页（CoordinatorLayout + fitsSystemWindows）会因此重新分配状态栏高度，
             * 表现就是整个聊天界面往上跳一截。这里把 insets 全部吞掉，宿主布局不受影响。
             */
            @Override
            public android.view.WindowInsets onApplyWindowInsets(android.view.WindowInsets insets) {
                return insets;
            }
        };
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setFitsSystemWindows(false);
        bubble = buildBubble();
        root.addView(bubble, bubbleParams());
        // 适配状态实时刷新（后台扫描在独立线程，完成/失败都会回调到这里）
        AdaptManager.addListener(new AdaptManager.Listener() {
            @Override
            public void onAdaptStateChanged(int state, String hostVersion, String detail) {
                refreshAdaptRow();
            }

            @Override
            public void onProgress(int percent, String stage) {
                updateAdaptProgress(percent, stage);
            }
        });
    }

    /** 会话还没解析出来时（比如刚进宿主首页），从配置里直接拿当前宿主的 AppConfig */
    private static AppConfig resolveApp() {
        try {
            InterfaceConfig cfg = ConfigStore.config();
            if (cfg != null) {
                AppConfig a = cfg.appForPackage(HostEnv.pkg());
                if (a != null) {
                    return a;
                }
                return cfg.app(HostEnv.pkg() != null && HostEnv.pkg().startsWith(Constants.WECHAT_PKG)
                        ? Constants.APP_WECHAT : Constants.APP_QQ);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static void toast(Context ctx, String message) {
        Ui.toast(ctx, message);
    }

    /** 球是否真的在窗口里（不是只加了个没人管的 View） */
    public boolean isMounted() {
        try {
            return !destroyed && root.getParent() != null && root.isAttachedToWindow();
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------- 生命周期 ----------------

    /**
     * 挂载。三条策略依次尝试，任何一条成功就算数：
     * 1. decorView（首选，能盖住宿主内容、不用悬浮窗权限）
     * 2. android.R.id.content（decor 被重建或拒绝时的备用父容器）
     * 3. 延时重试（宿主 setContentView 晚于 onCreate 的常见时序问题）
     */
    public void attach() {
        if (destroyed) {
            return;
        }
        mountRetries = 0;
        ensureAttached();
        // 布局完成后再校验一次：装饰视图被重建、或 addView 发生在 measure 之前，球会“出现过又消失”
        scheduleCheck(0);
        scheduleCheck(120);
        scheduleCheck(400);
    }

    public void ensureAttached() {
        if (destroyed) {
            return;
        }
        try {
            if (isMounted()) {
                applyVisible();
                return;
            }
            // 挂 decorView（窗口根）：这是唯一不会被宿主 setContentView / Fragment 替换掉的父容器。
            // 挂 android.R.id.content 会随微信切换聊天页被清空，悬浮球直接消失（实测）。
            //
            // 布局偏移（界面整体上移）的成因不是「挂 decor」，而是我们的 MATCH_PARENT 子 View
            // 参与了 decor 的 insets 分发，让宿主重新计算了状态栏高度。
            // 解法在 root 构造里：onApplyWindowInsets 原样返回 + setFitsSystemWindows(false)，
            // 让它只做覆盖层，不改变宿主的 insets 结果。
            ViewGroup parent = root.getParent() instanceof ViewGroup ? (ViewGroup) root.getParent() : null;
            if (parent == null) {
                parent = decor();
            }
            if (parent != null) {
                if (root.getParent() == null) {
                    parent.addView(root, fillParams(parent));
                }
                root.bringToFront();
                applyVisible();
            }
            if (isMounted() && !mountLogged) {
                mountLogged = true;
                LogX.i("悬浮球已挂载: " + activity.getClass().getName()
                        + "  父容器=" + (root.getParent() == null ? "null"
                        : root.getParent().getClass().getSimpleName()));
            }
        } catch (Throwable t) {
            LogX.w("悬浮球挂载失败（第 " + (mountRetries + 1) + " 次）: "
                    + activity.getClass().getName(), t);
            mountRetries++;
            scheduleCheck(600);
        }
    }

    private void scheduleCheck(long delayMs) {
        if (destroyed || mountRetries > 8) {
            if (mountRetries > 8) {
                LogX.w("悬浮球放弃重试（已失败 " + mountRetries + " 次）: "
                        + activity.getClass().getName());
                mountRetries = 0;
            }
            return;
        }
        try {
            root.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (destroyed) {
                        return;
                    }
                    try {
                        if (!isMounted()) {
                            ensureAttached();
                        } else {
                            applyVisible();
                            if (root.getWidth() == 0 || root.getHeight() == 0) {
                                // 尺寸为 0 时球画不出来、更收不到触摸。
                                // 只调 root.requestLayout() 不够：decorView 的 measure 早已结束，
                                // 需要让父容器重新测量一次，并用 notifySubtreeAccessibilityStateChanged
                                // 之外的显式 measure/layout 兜底。
                                LogX.w("悬浮球尺寸为 0（" + root.getWidth() + "x"
                                        + root.getHeight() + "），强制重新测量");
                                remeasure();
                            }
                        }
                    } catch (Throwable t) {
                        LogX.w("悬浮球自检失败", t);
                    }
                }
            }, delayMs);
        } catch (Throwable ignored) {
        }
    }

    /** 强制让父容器重新 measure/layout 一次（尺寸为 0 的兜底） */
    private void remeasure() {
        try {
            View parent = root.getParent() instanceof View ? (View) root.getParent() : null;
            if (parent != null) {
                parent.requestLayout();
                int w = parent.getWidth() > 0 ? parent.getWidth() : metrics.widthPixels;
                int h = parent.getHeight() > 0 ? parent.getHeight() : metrics.heightPixels;
                int wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY);
                int hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY);
                parent.measure(wSpec, hSpec);
                parent.layout(parent.getLeft(), parent.getTop(),
                        parent.getLeft() + parent.getMeasuredWidth(),
                        parent.getTop() + parent.getMeasuredHeight());
                parent.invalidate();
            } else {
                root.requestLayout();
            }
        } catch (Throwable t) {
            LogX.w("强制重新测量失败", t);
        }
    }

    /**
     * 给 root 生成父容器认识的布局参数。    /**
     * 给 root 生成父容器认识的布局参数。
     *
     * <p>踩过的坑：直接传 {@code ViewGroup.LayoutParams} 给 LinearLayout / FrameLayout 时，
     * 宿主会用默认的 WRAP_CONTENT 去测量，再叠加我们自己的 MATCH_PARENT 期望，
     * 结果实测为 0x0 —— 球在屏幕上「画出来了」，但
     * 触摸矩阵是空的，点它毫无反应。必须给具体子类。
     */
    private ViewGroup.LayoutParams fillParams(ViewGroup parent) {
        if (parent instanceof android.widget.FrameLayout) {
            return new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        if (parent instanceof android.widget.LinearLayout) {
            return new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        if (parent instanceof android.widget.RelativeLayout) {
            return new android.widget.RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        return new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private void applyVisible() {
        try {
            root.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (visible) {
                bubble.bringToFront();
                bubble.setVisibility(View.VISIBLE);
            }
        } catch (Throwable ignored) {
        }
    }

    private ViewGroup decor() {
        try {
            android.view.View v = activity.getWindow() == null ? null
                    : activity.getWindow().getDecorView();
            return v instanceof ViewGroup ? (ViewGroup) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public void setVisible(boolean value) {
        if (destroyed) {
            return;
        }
        visible = value;
        applyVisible();
        if (!value) {
            hidePanel();
            // 不停播放：面板收起来音乐继续放，进度显示在悬浮球的彩虹环上
        }
    }


    public void updateSession(ChatSession newSession) {
        if (newSession == null) {
            return;
        }
        this.session = newSession;
        this.app = newSession.app;
        if (chatLabel != null) {
            chatLabel.setText(chatText());
        }
        if (scrim != null && scrim.getVisibility() == View.VISIBLE) {
            renderConfig();
        }
    }

    public void destroy() {
        destroyed = true;
        stopPreview();
        if (activeDialog != null) {
            try {
                activeDialog.dismiss();
            } catch (Throwable ignored) {
            }
            activeDialog = null;
        }
        try {
            ViewGroup parent = (ViewGroup) root.getParent();
            if (parent != null) {
                parent.removeView(root);
            }
        } catch (Throwable ignored) {
        }
        pool.shutdownNow();
    }

    // ---------------- 悬浮球 ----------------

    private int dp(float value) {
        return Ui.dp(activity, value);
    }

    private FrameLayout.LayoutParams bubbleParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(56), dp(56));
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = Math.max(0, metrics.widthPixels - dp(72));
        lp.topMargin = (int) (metrics.heightPixels * 0.35f);
        return lp;
    }

    private FrameLayout buildBubble() {
        String label = config().bubbleText();
        if (label == null || label.trim().isEmpty()) {
            label = "音";
        }
        bubbleTextDefault = label;
        FrameLayout box = new FrameLayout(activity);
        box.setClipChildren(false);
        box.setClipToPadding(false);

        // 第 1 层：默认图标 —— QQ 头像。
        // 内置一份离线图（assets/bubble_avatar.jpg，打包时就带上了），先把这张画出来，
        // 有网再把在线头像顶上去；断网/超时就一直是内置那张，不会出现空白的圆。
        bubbleOffline = ModuleAssets.bitmap(activity, BUBBLE_AVATAR_ASSET, 256);
        bubbleAvatar = new ImageView(activity);
        bubbleAvatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bubbleAvatar.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        bubbleAvatar.setClipToOutline(true);
        if (bubbleOffline != null) {
            bubbleAvatar.setImageBitmap(bubbleOffline);
        }
        box.addView(bubbleAvatar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 第 2 层：文字球。头像读不出来时才顶上（正常情况下一直藏着）
        bubbleLabel = Ui.text(activity, label, 15f, Color.WHITE, true);
        bubbleLabel.setGravity(Gravity.CENTER);
        bubbleLabel.setBackground(Ui.roundStroke(activity, Ui.ACCENT, 28f,
                1.2f, Ui.isDark(activity) ? 0x66FFFFFF : 0x33FFFFFF));
        bubbleLabel.setVisibility(bubbleOffline == null ? View.VISIBLE : View.GONE);
        box.addView(bubbleLabel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 第 3 层：播放时变专辑封面（圆形裁剪）
        bubbleCover = new ImageView(activity);
        bubbleCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bubbleCover.setVisibility(View.GONE);
        bubbleCover.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        bubbleCover.setClipToOutline(true);
        box.addView(bubbleCover, new FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER));

        // 第 4 层：圆形描边。头像/封面都是矩形裁出来的，压一圈细边才不像贴上去的
        View border = new View(activity);
        border.setBackground(Ui.roundStroke(activity, 0x00000000, 28f, 1.2f,
                Ui.isDark(activity) ? 0x66FFFFFF : 0x33FFFFFF));
        box.addView(border, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 第 5 层：彩虹进度环（随播放进度走，随节奏跳动）
        bubbleRing = new MusicRingView();
        bubbleRing.setVisibility(View.GONE);
        box.addView(bubbleRing, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 在线头像异步加载；失败就保持上面那张内置的
        ImageLoader.load(BUBBLE_AVATAR_URL, bubbleAvatar, bubbleOffline);

        box.setElevation(dp(12));
        box.setAlpha(0.96f);
        box.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private float downY;
            private int startLeft;
            private int startTop;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                // 不能用 FrameLayout.LayoutParams 强转：父容器可能是 LinearLayout/RelativeLayout，
                // 强转会抛 ClassCastException 被系统吞掉，表现就是「点球毫无反应」且不崩。
                final ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    LogX.i("悬浮球收到 DOWN: 位置=(" + (int) event.getRawX() + ","
                            + (int) event.getRawY() + ") 视图尺寸=" + v.getWidth() + "x" + v.getHeight()
                            + " root尺寸=" + root.getWidth() + "x" + root.getHeight()
                            + " params=" + (lp == null ? "null" : lp.getClass().getSimpleName()));
                }
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        if (lp instanceof ViewGroup.MarginLayoutParams) {
                            startLeft = ((ViewGroup.MarginLayoutParams) lp).leftMargin;
                            startTop = ((ViewGroup.MarginLayoutParams) lp).topMargin;
                        } else {
                            startLeft = 0;
                            startTop = 0;
                        }
                        moved = false;
                        v.setAlpha(0.85f);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        int dx = (int) (event.getRawX() - downX);
                        int dy = (int) (event.getRawY() - downY);
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) {
                            moved = true;
                        }
                        if (lp instanceof ViewGroup.MarginLayoutParams) {
                            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                            int maxLeft = Math.max(0, metrics.widthPixels - v.getWidth());
                            int maxTop = Math.max(0, metrics.heightPixels - v.getHeight());
                            mlp.leftMargin = clamp(startLeft + dx, 0, maxLeft);
                            mlp.topMargin = clamp(startTop + dy, 0, maxTop);
                            v.setLayoutParams(mlp);
                        } else {
                            // 父容器不支持 margin（极少见）：用 translation 兜底拖动
                            v.setTranslationX(v.getTranslationX() + dx);
                            v.setTranslationY(v.getTranslationY() + dy);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.setAlpha(1f);
                        LogX.i("悬浮球 UP: moved=" + moved
                                + " action=" + (event.getActionMasked() == MotionEvent.ACTION_UP ? "UP" : "CANCEL"));
                        if (!moved) {
                            try {
                                togglePanel();
                                LogX.i("togglePanel 执行完毕, scrim="
                                        + (scrim == null ? "null" : scrim.getVisibility()));
                            } catch (Throwable t) {
                                LogX.w("打开面板失败", t);
                            }
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });
        return box;
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    // ---------------- 面板 ----------------

    private void togglePanel() {
        if (scrim == null || scrim.getVisibility() != View.VISIBLE) {
            refreshSession();
            showPanel();
        } else {
            hidePanel();
        }
    }

    /**
     * 打开面板前重新识别一次会话。
     *
     * 微信会复用同一个 ChattingUI 切换不同会话（只走 onNewIntent），
     * 悬浮球上的 session 可能是上一个会话的；这里点一下球就重新解析一遍，
     * 顺便把“球挂在非聊天页 → 未识别”的情况在用户点开时自动纠正。
     */
    private void refreshSession() {
        try {
            com.kx.voicehook.hook.FloatingWindowManager.refreshSession(activity);
        } catch (Throwable t) {
            LogX.w("刷新会话识别失败", t);
        }
    }

    private void showPanel() {
        ensurePanel();
        // 主题色可能刚在模块 App 里改过：每次打开都重读一次（跨进程只能走 ContentProvider），
        // 变了就地重刷配色，不用重启微信
        Ui.loadKindPalette(activity);
        Ui.applyKind(activity, kindKeyOf(mode));
        restyleAccent();
        // 上次开微信时没网 → 那时用的是内置头像。现在有网了就补一次，
        // 已经拿到过的图在 ImageLoader 的内存缓存里，不会再发请求。
        if (bubbleAvatar != null && !ImageLoader.isCached(BUBBLE_AVATAR_URL)) {
            ImageLoader.load(BUBBLE_AVATAR_URL, bubbleAvatar, bubbleOffline);
        }
        scrim.setVisibility(View.VISIBLE);
        renderConfig();
        // 面板打开时同步适配状态；若尚未适配，顺带触发一次后台适配
        refreshAdaptRow();
        AdaptManager.ensureAdapted();
        renderStatus(keyword.isEmpty()
                ? ("image".equals(mode)
                        ? "搜索后点条目预览，点「发送这张」后台静默发出"
                        : "搜索后点条目试听（可拖进度条），点「发送」发语音")
                : ("当前关键词：" + keyword), Ui.SUB);
    }

    private void hidePanel() {
        if (scrim != null) {
            scrim.setVisibility(View.GONE);
        }
        // 关面板不等于停音乐：继续在线播放，悬浮球显示封面 + 彩虹进度环，
        // 点球重新打开面板即可接着拖进度条 / 发送。
    }

    private void ensurePanel() {
        if (scrim != null) {
            return;
        }
        scrim = new FrameLayout(activity);
        scrim.setBackgroundColor(Ui.scrim(activity));
        scrim.setClickable(true);
        scrim.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hidePanel();
            }
        });

        card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        // miuix 面板：容器底色 + 20dp 平滑圆角 + 极细描边增强层次
        card.setBackground(Ui.roundStroke(activity, Ui.PANEL, 20f,
                0.8f, Ui.outline(activity)));
        card.setClickable(true);
        card.setElevation(dp(16));
        int width = dp(config().panelWidthDp());
        int height = (int) (metrics.heightPixels * 0.72f);
        FrameLayout.LayoutParams cardParams = new FrameLayout.LayoutParams(width, height, Gravity.CENTER);
        scrim.addView(card, cardParams);
        root.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildHeader();
        buildTabs();
        buildSearchRow();
        buildConfigArea();
        buildList();
        buildScriptArea();
        buildPreviewBar();
        buildStatus();
        buildFooter();
        buildProgressOverlay();

        scrim.setVisibility(View.GONE);
        switchMode(mode);
    }

    private InterfaceConfig config() {
        InterfaceConfig cfg = ConfigStore.config();
        return cfg == null ? new InterfaceConfig(emptyRoot()) : cfg;
    }

    private org.json.JSONObject emptyRoot() {
        try {
            return new org.json.JSONObject("{\"apps\":{},\"search\":{}}");
        } catch (Throwable t) {
            return new org.json.JSONObject();
        }
    }

    private void buildHeader() {
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(header, activity, 14, 12, 10, 8);

        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        String label = app == null ? "VoiceHook 助手" : ("VoiceHook 助手 · " + app.label);
        TextView title = Ui.text(activity, label, 16f, Ui.TEXT, true);

        // 标题右侧的「音乐 / 图片」彩色 chip：当前在哪一页一眼看到
        LinearLayout titleRow = new LinearLayout(activity);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(title);
        kindChip = Ui.text(activity, "", 9.5f, Color.WHITE, true);
        kindChip.setGravity(Gravity.CENTER);
        Ui.pad(kindChip, activity, 7, 2, 7, 2);
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.setMargins(dp(8), 0, 0, 0);
        titleRow.addView(kindChip, chipLp);
        titles.addView(titleRow);
        chatLabel = Ui.text(activity, chatText(), 10.5f, Ui.SUB, false);
        // 会话识别态用 tertiary 容器 chip 呈现（miuix 三级容器）
        chatLabel.setBackground(Ui.round(activity, Ui.tertiaryContainer(activity), 8f));
        Ui.pad(chatLabel, activity, 7, 3, 7, 3);
        chatLabel.setMaxLines(1);
        chatLabel.setEllipsize(TextUtils.TruncateAt.END);
        // 未识别时点这行可以手动填会话 id —— 自动解析的确定性兜底
        chatLabel.setClickable(true);
        chatLabel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showTalkerDialog();
            }
        });
        LinearLayout.LayoutParams chatLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chatLp.topMargin = dp(6);
        titles.addView(chatLabel, chatLp);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView close = Ui.text(activity, "×", 20f, Ui.SUB, false);
        close.setGravity(Gravity.CENTER);
        close.setBackground(Ui.round(activity, Ui.containerHigh(activity), 16f));
        close.setWidth(dp(32));
        close.setHeight(dp(32));
        close.setClickable(true);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hidePanel();
            }
        });
        header.addView(close);
        card.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void buildTabs() {
        tabsRow = new LinearLayout(activity);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(tabsRow, activity, 12, 0, 12, 4);
        tabMusic = makeTab("音乐", "music");
        tabImage = makeTab("图片", "image");
        tabScript = makeTab("脚本", "script");
        tabConfig = makeTab("接口", "config");
        tabsRow.addView(tabMusic, tabParams());
        tabsRow.addView(tabImage, tabParams());
        tabsRow.addView(tabScript, tabParams());
        tabsRow.addView(tabConfig, tabParams());
        card.addView(tabsRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout.LayoutParams tabParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        return lp;
    }

    private TextView makeTab(String label, final String target) {
        TextView tv = Ui.segmentTab(activity, label, false);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchMode(target);
            }
        });
        return tv;
    }

    private void buildSearchRow() {
        searchRow = new LinearLayout(activity);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(searchRow, activity, 12, 6, 12, 4);

        searchInput = Ui.editText(activity, "搜索音乐 / 图片");
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView search = Ui.primaryButton(activity, "搜索");
        searchButton = search;
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.setMargins(dp(8), 0, 0, 0);
        searchRow.addView(search, sp);
        search.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                doSearch();
            }
        });
        card.addView(searchRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void buildConfigArea() {
        configScroll = new ScrollView(activity);
        configScroll.setVisibility(View.GONE);
        configText = Ui.text(activity, "", 11.5f, Ui.TEXT, false);
        configText.setTextIsSelectable(true);
        configText.setLineSpacing(dp(3), 1f);
        Ui.pad(configText, activity, 14, 8, 14, 8);
        configScroll.addView(configText);
        card.addView(configScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void buildList() {
        galleryBar = new HorizontalScrollView(activity);
        galleryBar.setHorizontalScrollBarEnabled(false);
        galleryBar.setVisibility(View.GONE);
        galleryChips = new LinearLayout(activity);
        galleryChips.setOrientation(LinearLayout.HORIZONTAL);
        galleryChips.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(galleryChips, activity, 10, 3, 10, 3);
        galleryBar.addView(galleryChips);
        card.addView(galleryBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        listView = new ListView(activity);
        listView.setDivider(null);
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        listView.setPadding(dp(8), 0, dp(8), dp(4));
        listView.setClipToPadding(false);
        adapter = new Adapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < items.size()) {
                    FloatingWindow.this.onItemClick(items.get(position));
                }
            }
        });
        // 滑到底自动要下一页：不用点「更多」，一直滑就一直出
        listView.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int scrollState) {
            }

            @Override
            public void onScroll(AbsListView view, int firstVisible, int visibleCount, int total) {
                if (total > 0 && firstVisible + visibleCount >= total - 2) {
                    loadMore();
                }
            }
        });
        waterfallScroll = new ScrollView(activity);
        waterfallScroll.setVisibility(View.GONE);
        waterfallList = new LinearLayout(activity);
        waterfallList.setOrientation(LinearLayout.VERTICAL);
        Ui.pad(waterfallList, activity, 8, 0, 8, 8);
        waterfallScroll.addView(waterfallList);
        card.addView(waterfallScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        card.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    /** 试听进度条行：列表和状态行之间，播放时才出现 */
    private void buildPreviewBar() {
        previewRow = new LinearLayout(activity);
        previewRow.setOrientation(LinearLayout.HORIZONTAL);
        previewRow.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(previewRow, activity, 12, 2, 12, 2);

        seekBar = new SeekBar(activity);
        seekBar.setMax(1000);
        seekBar.setFocusable(true);

        timeLabel = Ui.text(activity, "", 10f, Ui.SUB, false);
        timeLabel.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelParams.leftMargin = dp(8);

        previewRow.addView(seekBar, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        previewRow.addView(timeLabel, labelParams);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser && player != null) {
                    timeLabel.setText(fmtTime(progress) + " / " + fmtTime(bar.getMax()));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                seekDragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                seekDragging = false;
                MediaPlayer p = player;
                if (p != null) {
                    try {
                        p.seekTo(bar.getProgress());
                    } catch (Throwable ignored) {
                    }
                }
            }
        });

        previewRow.setVisibility(View.GONE);
        card.addView(previewRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            MediaPlayer p = player;
            if (!tickRunning || p == null || destroyed) {
                tickRunning = false;
                return;
            }
            try {
                int dur = p.getDuration();
                if (dur > 0) {
                    seekBar.setMax(dur);
                    if (!seekDragging) {
                        seekBar.setProgress(p.getCurrentPosition());
                    }
                    timeLabel.setText(fmtTime(p.getCurrentPosition()) + " / " + fmtTime(dur));
                }
            } catch (Throwable ignored) {
            }
            MainThread.postDelayed(this, 500);
        }
    };

    private void startTick() {
        if (tickRunning) {
            return;
        }
        tickRunning = true;
        MainThread.post(progressTick);
    }

    private void stopTick() {
        tickRunning = false;
    }

    private static String fmtTime(int ms) {
        if (ms < 0) {
            return "-:--";
        }
        int sec = ms / 1000;
        return (sec / 60) + ":" + String.format(Locale.US, "%02d", sec % 60);
    }

    /** 发送进度弹窗：挂在 root 顶层，面板隐藏时也看得见；不抢触摸，宿主照常可操作 */
    private void buildProgressOverlay() {
        progressOverlay = new FrameLayout(activity);
        progressOverlay.setClickable(false);
        progressOverlay.setFocusable(false);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundStroke(activity, Ui.PANEL, 18f,
                0.8f, Ui.outline(activity)));
        box.setElevation(dp(14));
        Ui.pad(box, activity, 16, 14, 16, 14);

        progressTitle = Ui.text(activity, "正在发送语音…", 12f, Ui.TEXT, true);
        box.addView(progressTitle);

        progressStep = Ui.text(activity, "", 11f, Ui.SUB, false);
        box.addView(progressStep, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        progressBar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setIndeterminate(true);
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barParams.topMargin = dp(6);
        box.addView(progressBar, barParams);

        progressDetail = Ui.text(activity, "", 10f, Ui.SUB, false);
        box.addView(progressDetail, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams boxParams = new FrameLayout.LayoutParams(dp(232),
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        boxParams.topMargin = dp(56);
        progressOverlay.addView(box, boxParams);
        progressOverlay.setVisibility(View.GONE);
        root.addView(progressOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** 进度条标题按媒体类型动态化（用户点名要求：发图片不能显示「发送语音」） */
    private static String sendKindOfItem(MediaItem item) {
        if (item != null && item.isImage()) {
            return "图片";
        }
        if (item != null && "file".equals(item.kind)) {
            return "文件";
        }
        return "语音";
    }

    private void showProgress(final String step) {
        MainThread.post(new Runnable() {
            @Override
            public void run() {
                if (progressOverlay == null || destroyed) {
                    return;
                }
                if (progressTitle != null) {
                    progressTitle.setText(progressTitleOverride != null
                            ? progressTitleOverride : "正在发送" + sendKind + "…");
                }
                progressStep.setText(step);
                progressDetail.setText("");
                progressBar.setIndeterminate(true);
                progressOverlay.setVisibility(View.VISIBLE);
                progressOverlay.bringToFront();
            }
        });
    }

    /** percent < 0 表示阶段不可量化（转码/发送），走不确定动画 */
    private void updateProgress(final String step, final int percent, final String detail) {
        MainThread.post(new Runnable() {
            @Override
            public void run() {
                if (progressOverlay == null || destroyed) {
                    return;
                }
                if (progressTitle != null) {
                    progressTitle.setText(progressTitleOverride != null
                            ? progressTitleOverride : "正在发送" + sendKind + "…");
                }
                progressStep.setText(step);
                progressDetail.setText(detail == null ? "" : detail);
                if (percent < 0) {
                    progressBar.setIndeterminate(true);
                } else {
                    progressBar.setIndeterminate(false);
                    progressBar.setProgress(Math.max(0, Math.min(100, percent)));
                }
            }
        });
    }

    private void hideProgress() {
        MainThread.post(new Runnable() {
            @Override
            public void run() {
                if (progressOverlay != null) {
                    progressOverlay.setVisibility(View.GONE);
                }
            }
        });
    }

    private static String humanBytes(long bytes) {
        if (bytes < 0) {
            return "?";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024f);
        }
        return String.format(Locale.US, "%.1f MB", bytes / 1048576f);
    }

    private void buildStatus() {
        // 适配状态行（Wtonec 式 dex 状态与维护）：显示适配进度，点击强制重适配
        adaptView = Ui.text(activity, "", 11f, Ui.SUB, false);
        adaptView.setMaxLines(2);
        Ui.pad(adaptView, activity, 14, 6, 14, 0);
        adaptView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 已在适配中：不重复触发、不重置进度条
                if (AdaptManager.isRunning()) {
                    return;
                }
                // 不写 statusView：那是搜索/试听状态栏，适配进度由适配行+进度条承载，
                // 写进去会一直卡到下次开面板才被 showPanel() 覆盖。
                resetAdaptProgress();
                AdaptManager.readapt();
            }
        });
        card.addView(adaptView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 适配进度条（水平，miuix 主色，随 dex 扫描阶段推进；完成后短暂显示 100% 再隐藏）
        adaptProgress = Ui.progressBar(activity);
        adaptProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams adaptBarParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        adaptBarParams.topMargin = dp(2);
        card.addView(adaptProgress, adaptBarParams);

        adaptStage = Ui.text(activity, "", 10f, Ui.SUB, false);
        Ui.pad(adaptStage, activity, 14, 2, 14, 0);
        adaptStage.setVisibility(View.GONE);
        card.addView(adaptStage, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        refreshAdaptRow();

        statusView = Ui.text(activity, "", 11f, Ui.SUB, false);
        statusView.setMaxLines(3);
        Ui.pad(statusView, activity, 14, 4, 14, 4);
        card.addView(statusView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void refreshAdaptRow() {
        if (adaptView == null) {
            return;
        }
        adaptView.setText(AdaptManager.statusText());
        adaptView.setTextColor(AdaptManager.statusColor(Ui.OK, Ui.SUB, Ui.WARN));
        // 适配结束（成功/失败）：进度条已在 100% 收尾，延迟收起避免一闪而过
        int st = AdaptManager.state();
        if (st == AdaptManager.STATE_ADAPTED || st == AdaptManager.STATE_FAILED) {
            hideAdaptProgressDelayed();
        }
    }

    /** 点击适配时重置进度条到 0 并显示 */
    private void resetAdaptProgress() {
        if (adaptProgress == null || destroyed) {
            return;
        }
        adaptProgress.setIndeterminate(false);
        adaptProgress.setProgress(0);
        adaptProgress.setVisibility(View.VISIBLE);
        if (adaptStage != null) {
            adaptStage.setText("准备中…");
            adaptStage.setVisibility(View.VISIBLE);
        }
    }

    /** 扫描阶段进度回传（已在主线程） */
    private void updateAdaptProgress(int percent, String stage) {
        if (adaptProgress == null || destroyed) {
            return;
        }
        adaptProgress.setIndeterminate(false);
        adaptProgress.setProgress(Math.max(0, Math.min(100, percent)));
        if (adaptStage != null && stage != null) {
            adaptStage.setText(percent >= 100 ? stage + " ✓" : stage + "  " + percent + "%");
            adaptStage.setVisibility(View.VISIBLE);
        }
    }

    /** 适配完成后延迟收起进度条，让用户看清 100% */
    private void hideAdaptProgressDelayed() {
        if (adaptProgress == null || adaptProgress.getVisibility() != View.VISIBLE) {
            return;
        }
        adaptProgress.setProgress(100);
        if (adaptStage != null) {
            adaptStage.setText("适配完成 ✓");
        }
        MainThread.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (destroyed || adaptProgress == null) {
                    return;
                }
                adaptProgress.setVisibility(View.GONE);
                if (adaptStage != null) {
                    adaptStage.setVisibility(View.GONE);
                }
            }
        }, 1100);
    }

    private void buildFooter() {
        footerRow = new LinearLayout(activity);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(footerRow, activity, 10, 2, 10, 12);

        TextView importer = Ui.secondaryButton(activity, "脚本目录");
        TextView switcher = Ui.secondaryButton(activity, "切换脚本");
        TextView reloader = Ui.secondaryButton(activity, "重载");
        footerRow.addView(importer, footerParams());
        footerRow.addView(switcher, footerParams());
        footerRow.addView(reloader, footerParams());

        importer.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showScriptDirDialog();
            }
        });
        switcher.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showProviderPicker("image".equals(mode) ? "image" : "music");
            }
        });
        reloader.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                reloadConfig();
            }
        });
        card.addView(footerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout.LayoutParams footerParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(dp(3), 0, dp(3), 0);
        return lp;
    }

    private void switchMode(String next) {
        mode = next;
        boolean isConfig = "config".equals(next);
        boolean isScript = "script".equals(next);
        boolean isList = !isConfig && !isScript;
        if (isList) {
            lastKind = next;
        }

        // 音乐页红、图片页蓝、脚本/接口页绿：整块面板跟着换色，切 tab 立刻能感觉到换了地方
        Ui.applyKind(activity, kindKeyOf(next));
        styleTab(tabMusic, "music".equals(next));
        styleTab(tabImage, "image".equals(next));
        styleTab(tabScript, isScript);
        styleTab(tabConfig, isConfig);
        if (card != null) {
            card.setBackground(Ui.kindCard(activity, kindKeyOf(next)));
        }
        if (searchButton != null) {
            searchButton.setBackground(Ui.round(activity, Ui.accentActive(activity), 16f));
        }
        updateKindChip();
        restyleSecondaryButtons();

        searchRow.setVisibility(isConfig || isScript ? View.GONE : View.VISIBLE);
        boolean gallery = "image".equals(next);
        if (galleryBar != null) {
            galleryBar.setVisibility(gallery ? View.VISIBLE : View.GONE);
        }
        boolean showWaterfall = gallery && imageWaterfall;
        if (listView != null) {
            listView.setVisibility(isConfig || isScript || showWaterfall ? View.GONE : View.VISIBLE);
        }
        if (waterfallScroll != null) {
            waterfallScroll.setVisibility(isConfig || isScript || !showWaterfall ? View.GONE : View.VISIBLE);
        }
        if (gallery) {
            renderGallery();
        }
        if (previewRow != null && playingItem == null) {
            previewRow.setVisibility(View.GONE);
        }
        configScroll.setVisibility(isConfig ? View.VISIBLE : View.GONE);
        if (scriptFilterRow != null) {
            scriptFilterRow.setVisibility(isScript ? View.VISIBLE : View.GONE);
        }
        if (scriptTools != null) {
            scriptTools.setVisibility(isScript ? View.VISIBLE : View.GONE);
        }
        if (scriptList != null) {
            scriptList.setVisibility(isScript ? View.VISIBLE : View.GONE);
        }
        if (isConfig) {
            renderConfig();
            return;
        }
        if (isScript) {
            // 从图片页点进来的，列表就先只留图片脚本 —— 用户要的是「这里切换的是图片脚本」
            String want = lastKind;
            if (!want.equals(scriptFilter) && !"all".equals(scriptFilter)) {
                scriptFilter = want;
            } else if ("all".equals(scriptFilter)) {
                scriptFilter = want;
            }
            reloadScripts(false);
            renderStatus(scripts.isEmpty()
                    ? "还没有脚本：打开模块 App → 「导入脚本（.js）」，搜索和解析写在同一个脚本里"
                    : ("脚本 " + scripts.size() + " 个 · 点一下选用，长按删除"), Ui.SUB);
            return;
        }

        // 音乐/图片页：每次切入都重新拉一次源（用户可能刚在模块 App 导入），注入配置
        reloadSources();
        // 换 tab 就丢掉上一页的结果与分页状态，免得把音乐续到图片列表后面
        searchPage = 1;
        hasMore = false;
        loadingMore = false;
        items.clear();
        keyword = "";
        if (searchInput != null) {
            searchInput.setText("");
        }
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        InterfaceConfig cfg = ConfigStore.config();
        boolean empty = cfg == null || cfg.providers(mode).isEmpty();
        if (empty) {
            renderStatus("还没有脚本：打开模块 App → 「导入脚本（.js）」", Ui.SUB);
            return;
        }
        // 默认事件：没搜索就直接摆上这个源的榜单/首页内容（脚本没写 home 就退回空关键词搜索）
        renderStatus("正在加载" + kindLabel() + "首页…", Ui.SUB);
        performSearch("", true);
    }

    /**
     * 底部「脚本目录 / 切换脚本 / 重载」和脚本页那两个工具按钮，文字色都是强调色，
     * 建视图时定死一次，切 tab 或换主题必须重刷一遍，否则会留着上一个页面的颜色。
     */
    private void restyleSecondaryButtons() {
        int color = Ui.accentActive(activity);
        tintSecondary(footerRow, color);
        tintSecondary(scriptTools, color);
    }

    private void tintSecondary(LinearLayout box, int color) {
        if (box == null) {
            return;
        }
        for (int i = 0; i < box.getChildCount(); i++) {
            View child = box.getChildAt(i);
            if (child instanceof TextView) {
                ((TextView) child).setTextColor(color);
            }
        }
    }

    /** 把 tab 名映射成配色 key：音乐/图片各一套，脚本与接口共用「其他」那套 */
    private String kindKeyOf(String tab) {
        if ("music".equals(tab) || "image".equals(tab)) {
            return tab;
        }
        return "other";
    }

    /**
     * 只重刷配色，不动数据：面板已开着时用户在模块 App 改了主题色，回到微信再打开面板就走这里。
     * 数据（列表、分页、关键词）原样保留，不会因为换色又搜一遍。
     */
    private void restyleAccent() {
        if (card != null) {
            card.setBackground(Ui.kindCard(activity, kindKeyOf(mode)));
        }
        styleTab(tabMusic, "music".equals(mode));
        styleTab(tabImage, "image".equals(mode));
        styleTab(tabScript, "script".equals(mode));
        styleTab(tabConfig, "config".equals(mode));
        if (searchButton != null) {
            searchButton.setBackground(Ui.round(activity, Ui.accentActive(activity), 16f));
        }
        updateKindChip();
        restyleSecondaryButtons();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        if (scriptAdapter != null) {
            scriptAdapter.notifyDataSetChanged();
        }
    }

    /** 当前页面的中文名 */
    private String kindLabel() {        if ("image".equals(mode)) {
            return "图片";
        }
        if ("music".equals(mode)) {
            return "音乐";
        }
        return "";
    }

    /** 标题旁的类型 chip：音乐/图片 + 当前脚本名 */
    private void updateKindChip() {
        if (kindChip == null) {
            return;
        }
        if (!"music".equals(mode) && !"image".equals(mode)) {
            kindChip.setVisibility(View.GONE);
            return;
        }
        kindChip.setVisibility(View.VISIBLE);
        String name = "";
        try {
            InterfaceConfig cfg = ConfigStore.config();
            if (cfg != null) {
                String active = cfg.activeProvider(mode);
                name = cfg.providerLabel(mode, active);
            }
        } catch (Throwable ignored) {
        }
        String text = kindLabel();
        if (name != null && !name.isEmpty()) {
            text = text + " · " + (name.length() > 8 ? name.substring(0, 8) + "…" : name);
        }
        kindChip.setText(text);
        kindChip.setBackground(Ui.round(activity, Ui.kindAccent(activity, mode), 8f));
    }

    /** 每次切到音乐/图片页都重新拉一遍源：用户可能刚在模块 App 导入/删除了脚本。 */
    private void reloadSources() {
        try {
            com.kx.voicehook.source.SourceStore.invalidate();
            com.kx.voicehook.source.SourceStore.refresh(activity);
            InterfaceConfig cfg = ConfigStore.config();
            if (cfg != null) {
                com.kx.voicehook.source.SourceStore.inject(activity, cfg);
            }
        } catch (Throwable t) {
            LogX.w("刷新脚本失败: " + t);
        }
    }

    private void styleTab(TextView tab, boolean selected) {
        if (tab == null) {
            return;
        }
        // miuix TabRow：选中态主色填充+白字，未选中容器底+次级字
        tab.setTextColor(selected ? Color.WHITE : Ui.textSecondary(activity));
        tab.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tab.setBackground(Ui.round(activity,
                selected ? Ui.accentActive(activity) : Ui.container(activity), 12f));
    }

    // ---------------- 搜索 ----------------

    /** 搜索按钮：输入框为空时等于「回到首页/榜单」 */
    private void doSearch() {
        String kw = searchInput == null ? "" : searchInput.getText().toString().trim();
        performSearch(kw, kw.isEmpty());
    }

    /**
     * 真正的搜索入口。
     *
     * @param kw   关键词；空字符串表示「首页模式」—— 交给脚本的 home(ctx) 出榜单，
     *             脚本没写 home 就用空关键词调 search(ctx)（老脚本行为不变）
     * @param home 是否首页模式（只影响文案与空结果提示）
     */
    private void performSearch(final String kw, final boolean home) {
        if (busy) {
            return;
        }
        if (!"music".equals(mode) && !"image".equals(mode)) {
            return;
        }
        final InterfaceConfig cfg = ConfigStore.config();
        if (cfg == null) {
            renderStatus("配置为空，重新安装模块后重启一次微信", Ui.WARN);
            return;
        }
        if (cfg.providers(mode).isEmpty()) {
            renderStatus("还没有脚本：打开模块 App → 「导入脚本（.js）」，再回这里点「脚本」选用", Ui.WARN);
            return;
        }
        keyword = kw == null ? "" : kw;
        homeMode = home;
        searchPage = 1;
        hasMore = false;
        loadingMore = false;
        items.clear();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        searching = true;
        final int seq = ++searchSeq;
        lastHomeAt = SystemClock.elapsedRealtime();
        renderStatus(home ? ("正在加载" + kindLabel() + "首页…") : "搜索中…", Ui.SUB);
        SearchEngine.searchPageAsync(cfg, mode, keyword, 1, imageGroup, imageSort,
                new SearchEngine.PageCallback() {
            @Override
            public void onSuccess(final com.kx.voicehook.source.JsSource.Page result) {
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || seq != searchSeq) {
                            return;   // 这条结果已经过期（用户切了 tab / 换了源）
                        }
                        searching = false;
                        items.clear();
                        items.addAll(result.items);
                        hasMore = result.hasMore;
                        searchPage = 1;
                        applyGalleryMeta(result);
                        if (adapter != null) {
                            adapter.notifyDataSetChanged();
                        }
                        if (result.items.isEmpty()) {
                            renderStatus(home
                                    ? ("这个脚本没有首页内容（没写 home(ctx)），直接输入关键词搜吧")
                                    : "没有结果，换个关键词或换个脚本试试", Ui.SUB);
                        } else {
                            renderStatus(pageStatus(), Ui.SUB);
                        }
                    }
                });
            }

            @Override
            public void onError(final String message) {
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || seq != searchSeq) {
                            return;
                        }
                        searching = false;
                        renderStatus((home ? "首页加载失败：" : "搜索失败：") + message, Ui.DANGER);
                    }
                });
            }
        });
    }

    /** 滑到底：再要一页，直接接在列表后面，不打断当前关键词（首页模式下继续翻榜单） */
    private void loadMore() {
        if (!hasMore || loadingMore || busy || searching || destroyed) {
            return;
        }
        if (!"music".equals(mode) && !"image".equals(mode)) {
            return;
        }
        final InterfaceConfig cfg = ConfigStore.config();
        if (cfg == null) {
            return;
        }
        loadingMore = true;
        final String type = mode;
        final int next = searchPage + 1;
        final int seq = searchSeq;
        renderStatus("正在加载第 " + next + " 页…", Ui.SUB);
        SearchEngine.searchPageAsync(cfg, type, keyword, next, imageGroup, imageSort,
                new SearchEngine.PageCallback() {
            @Override
            public void onSuccess(final com.kx.voicehook.source.JsSource.Page result) {
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        loadingMore = false;
                        if (destroyed || seq != searchSeq) {
                            return;
                        }
                        searchPage = next;
                        if (!result.items.isEmpty()) {
                            items.addAll(result.items);
                            if (adapter != null) {
                                adapter.notifyDataSetChanged();
                            }
                            if (imageWaterfall) {
                                renderWaterfall();
                            }
                        }
                        // 空页也把 hasMore 关掉，避免滑到底一直空转请求
                        hasMore = result.hasMore && !result.items.isEmpty();
                        renderStatus(pageStatus(), Ui.SUB);
                    }
                });
            }

            @Override
            public void onError(final String message) {
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        loadingMore = false;
                        hasMore = false;
                        renderStatus("第 " + next + " 页加载失败：" + message, Ui.DANGER);
                    }
                });
            }
        });
    }

    private String pageStatus() {
        String tail = hasMore ? "下滑自动加载更多" : "已经到底了";
        // 首页不一定是榜单：脚本的 home() 也可能直接给一次默认搜索的结果
        String head = homeMode ? (kindLabel() + "首页") : ("“" + keyword + "”");
        String action = "image".equals(mode) ? "点条目预览" : "点条目试听";
        return head + " · 共 " + items.size() + " 条 · " + tail + " · " + action;
    }

    private void renderStatus(String message, int color) {
        if (statusView == null) {
            return;
        }
        statusView.setText(message);
        statusView.setTextColor(color);
    }

    private void renderConfig() {
        if (configText == null) {
            return;
        }
        InterfaceConfig cfg = ConfigStore.config();
        StringBuilder sb = new StringBuilder();
        sb.append("配置来源：").append(ConfigStore.source()).append('\n');
        sb.append("配置名称：").append(cfg == null ? "-" : cfg.name).append('\n');
        sb.append("宿主：").append(app == null ? "-" : app.label)
                .append(" (").append(HostEnv.pkg()).append(")\n");
        sb.append("当前会话：").append(session == null || session.talker.isEmpty() ? "未识别" : session.talker).append('\n');
        sb.append("识别来源：").append(session == null || session.talkerSource.isEmpty() ? "-" : session.talkerSource).append('\n');
        sb.append("当前页面：").append(simplePage()).append('\n');
        sb.append("发送策略：").append(app == null ? "-" : app.send.strategy).append('\n');
        sb.append("SILK 参数：").append(silkDesc()).append('\n');
        sb.append("编码器：").append(SilkCodec.isLoaded() ? "已加载" : "未加载")
                .append(SilkCodec.isLoaded() ? "" : (" · " + SilkCodec.loadError())).append("\n\n");
        sb.append("音乐脚本：").append(providerDesc(cfg, "music")).append('\n');
        sb.append("图片脚本：").append(providerDesc(cfg, "image")).append("\n\n");
        sb.append("—— 接口文件说明 ——\n");
        sb.append("1. 导入支持两种方式：填路径读取，或直接粘贴 JSON；\n");
        sb.append("2. 换微信/QQ 版本失效时，只改 apps.*.send.steps 的类名/方法名/签名；\n");
        sb.append("3. 脚本是用户自己导入的 .js（模块 App → 导入脚本），搜索和解析都在同一个脚本里；这里只显示当前选中的脚本；\n");
        sb.append("4. SILK 编码 24000Hz / 32000bps（FunBox 实证同款）；时长默认不裁剪，气泡时长显示不超过 60s；\n");
        sb.append("5. 导入后立即生效，无需重启宿主。\n");
        configText.setText(sb.toString());
    }

    private String silkDesc() {
        if (app == null || app.silk == null) {
            return "-";
        }
        int cap = app.silk.maxDurationMs;
        return app.silk.provider + " / " + app.silk.sampleRate + "Hz / "
                + (cap > 0 ? "上限 " + (cap / 1000) + "s" : "上限不限")
                + (app.silk.isRemote() ? " / 远端转码" : " / 本地编码");
    }

    private String providerDesc(InterfaceConfig cfg, String type) {
        if (cfg == null) {
            return "-";
        }
        String active = cfg.activeProvider(type);
        if (active.isEmpty()) {
            return "未配置";
        }
        Map<String, String> all = cfg.providers(type);
        String label = cfg.providerLabel(type, active);
        return (label == null || label.isEmpty() ? active : label) + "（共 " + all.size() + " 个）";
    }

    // ---------------- 导入 / 切换 / 重载 ----------------

    /**
     * 手动指定会话 id。
     *
     * 反射猜微信内部字段换版本就可能失手，所以给一条确定性通道：填一次 → 记在本页面 →
     * 自动解析失败时直接用它。填完立即生效，不用重启宿主。
     */
    private void showTalkerDialog() {
        if (activeDialog != null && activeDialog.isShowing()) {
            return;
        }
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundStroke(activity, Ui.PANEL, 20f, 0.8f, Ui.outline(activity)));
        Ui.pad(box, activity, 18, 16, 18, 14);

        box.addView(Ui.text(activity, "手动指定会话", 17f, Ui.TEXT, true));
        TextView hint = Ui.text(activity,
                "自动识别失败时填一次，本页以后都记住它。\n"
                        + "· 微信单聊：对方 wxid，形如 wxid_abc123\n"
                        + "· 微信群聊：群 id，以 @chatroom 结尾\n"
                        + "· QQ：对方 uin（纯数字）",
                10.5f, Ui.SUB, false);
        hint.setLineSpacing(dp(2), 1f);
        Ui.pad(hint, activity, 0, 8, 0, 8);
        box.addView(hint);

        final EditText input = new EditText(activity);
        input.setSingleLine(true);
        String current = session == null ? "" : session.talker;
        if (current.isEmpty()) {
            current = ManualTalker.get(pageClass());
        }
        input.setText(current);
        input.setHint("wxid_xxx / 12345678@chatroom / QQ uin");
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        input.setTextColor(Ui.TEXT);
        input.setBackground(Ui.round(activity, Ui.containerHigh(activity), 12f));
        Ui.pad(input, activity, 10, 8, 10, 8);
        box.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final TextView result = Ui.text(activity, "当前页面：" + pageClass(), 10f, Ui.SUB, false);
        result.setMaxLines(3);
        Ui.pad(result, activity, 0, 6, 0, 4);
        box.addView(result);

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        btnLp.setMargins(0, dp(6), dp(6), dp(4));

        TextView save = Ui.primaryButton(activity, "保存并使用");
        TextView clear = Ui.secondaryButton(activity, "清除");
        row.addView(save, btnLp);
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clearLp.setMargins(dp(6), dp(6), 0, dp(4));
        row.addView(clear, clearLp);
        box.addView(row);

        Dialog dialog = new Dialog(activity);
        dialog.setContentView(box);
        dialog.setCanceledOnTouchOutside(true);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout((int) (metrics.widthPixels * 0.9f), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        activeDialog = dialog;
        dialog.setOnDismissListener(new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface di) {
                if (activeDialog == dialog) {
                    activeDialog = null;
                }
            }
        });

        save.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String value = input.getText() == null ? "" : input.getText().toString().trim();
                if (value.isEmpty()) {
                    result.setTextColor(Ui.DANGER);
                    result.setText("内容为空：填会话 id 或点「清除」");
                    return;
                }
                if (app == null) {
                    result.setTextColor(Ui.DANGER);
                    result.setText("宿主配置为空，先导入接口文件");
                    return;
                }
                ManualTalker.put(pageClass(), value);
                int type = value.toLowerCase(java.util.Locale.ROOT).endsWith("@chatroom") ? 1 : 0;
                session = new ChatSession(activity, value, type, app, "手动绑定");
                if (chatLabel != null) {
                    chatLabel.setText(chatText());
                }
                // 让宿主侧也立刻以新会话为准（丢掉解析短缓存）
                refreshSession();
                renderConfig();
                renderStatus("会话已绑定：" + value + "（本页面记住）", Ui.OK);
                dialog.dismiss();
            }
        });

        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ManualTalker.clear(pageClass());
                input.setText("");
                result.setTextColor(Ui.SUB);
                result.setText("已清除本页面的手动绑定，下次自动解析");
            }
        });
    }

    /** 脚本文件到底在哪：不让人再碰 JSON，只告诉他去哪看、去哪改 */
    private void showScriptDirDialog() {
        String internal = "(当前不可用)";
        String pub = "";
        try {
            internal = com.kx.voicehook.app.ScriptFiles.dir(activity).getAbsolutePath();
            pub = com.kx.voicehook.app.PublicStore.dir().getAbsolutePath();
        } catch (Throwable ignored) {
        }
        showInfoDialog("脚本目录",
                "**一个 .js 文件 = 一个脚本 = 一个源**，搜索和解析都写在里面。\n\n"
                        + "### 怎么装\n"
                        + "- 模块 App →「导入脚本（.js）」，装之前会弹窗告诉你名称、作者、搜索方式\n"
                        + "- 或者用文件管理器挑一个 .js 直接导入\n\n"
                        + "### 怎么改\n"
                        + "- 模块 App →「查看脚本列表」→「导出到下载目录」\n"
                        + "- 电脑/文件管理器改 `" + pub + "` 里的文件，再点「从下载目录同步」\n"
                        + "- 改完点「安装到模块」立刻生效\n\n"
                        + "### 路径\n"
                        + "模块内部副本：`" + internal + "`\n"
                        + "可编辑目录：`" + pub + "`\n\n"
                        + "> Android 11 起系统禁止第三方 App 进 `Android/data`，\n"
                        + "> 所以对外编辑统一走「下载目录」这一份。");
    }

    private void applyImported(String json, TextView result) {
        try {
            InterfaceConfig cfg = ConfigStore.importJson(activity, json);
            AppConfig refreshed = cfg.appForPackage(HostEnv.pkg());
            if (refreshed == null) {
                refreshed = cfg.app(HostEnv.pkg() != null && HostEnv.pkg().startsWith(Constants.WECHAT_PKG)
                        ? Constants.APP_WECHAT : Constants.APP_QQ);
            }
            if (refreshed != null) {
                app = refreshed;
                session = new ChatSession(activity, session.talker, session.chatType, app);
            }
            if (chatLabel != null) {
                chatLabel.setText(chatText());
            }
            renderConfig();
            result.setTextColor(Ui.OK);
            result.setText("导入成功：" + cfg.name + "（已热生效）");
            Ui.toast(activity, "接口文件已生效");
        } catch (Throwable t) {
            result.setTextColor(Ui.DANGER);
            result.setText("导入失败：" + t.getMessage());
        }
    }

    private void cycleProvider(String type) {
        InterfaceConfig cfg = ConfigStore.config();
        if (cfg == null) {
            renderStatus("接口配置为空", Ui.WARN);
            return;
        }
        Map<String, String> providers = cfg.providers(type);
        if (providers.isEmpty()) {
            renderStatus("还没有脚本：打开模块 App → 「导入脚本（.js）」，装完回这里点「切换脚本」", Ui.WARN);
            return;
        }
        List<String> ids = new ArrayList<>(providers.keySet());
        String current = cfg.activeProvider(type);
        int index = ids.indexOf(current);
        String next = ids.get((index + 1) % ids.size());
        try {
            ConfigStore.setActiveProvider(activity, type, next);
            renderConfig();
            updateKindChip();
            renderStatus("已切换脚本：" + providers.get(next) + "（" + ("image".equals(type) ? "图片" : "音乐") + "）", Ui.OK);
            if (type.equals(mode)) {
                // 换了源就把这一页的内容换成新源的首屏（榜单或空关键词搜索）
                if (keyword.isEmpty()) {
                    performSearch("", true);
                } else {
                    doSearch();
                }
            }
        } catch (Throwable t) {
            renderStatus("切换失败：" + t.getMessage(), Ui.DANGER);
        }
    }

    /**
     * 当前这一类的脚本选择器：图片页只列图片脚本、音乐页只列音乐脚本。
     *
     * <p>以前底部「切换脚本」是盲目循环下一个（只有 1 个时看着像没反应，
     * 有多个时又不知道切到谁），改成一次看全、点谁用谁。类型由 mode 决定，
     * 不会在图片页里冒出音乐脚本。
     */
    private void showProviderPicker(final String type) {
        InterfaceConfig cfg = ConfigStore.config();
        if (cfg == null) {
            renderStatus("接口配置为空，重新安装模块后重启一次微信", Ui.WARN);
            return;
        }
        final Map<String, String> providers = cfg.providers(type);
        final String active = cfg.activeProvider(type);
        final String kindName = "image".equals(type) ? "图片" : "音乐";
        if (providers.isEmpty()) {
            renderStatus("还没有" + kindName + "脚本：模块 App →「脚本 → 导入脚本（.js）」", Ui.WARN);
            return;
        }

        final Dialog dialog = new Dialog(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundStroke(activity, Ui.PANEL, 20f, 0.8f, Ui.outline(activity)));
        Ui.pad(box, activity, 16, 16, 16, 8);

        box.addView(Ui.text(activity, "选择" + kindName + "脚本", 17f, Ui.TEXT, true));
        TextView hint = Ui.text(activity,
                "共 " + providers.size() + " 个" + kindName + "脚本 · 点一个立刻切换"
                        + (providers.size() == 1 ? "（当前只有这一个）" : ""),
                10.5f, Ui.SUB, false);
        Ui.pad(hint, activity, 0, 6, 0, 8);
        box.addView(hint);

        ScrollView scroller = new ScrollView(activity);
        LinearLayout rows = new LinearLayout(activity);
        rows.setOrientation(LinearLayout.VERTICAL);
        for (final Map.Entry<String, String> e : providers.entrySet()) {
            final boolean on = e.getKey().equals(active);
            TextView row = Ui.text(activity, (on ? "✓  " : "") + e.getValue(), 13.5f,
                    on ? Ui.accentActive(activity) : Ui.TEXT, on);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(Ui.round(activity,
                    on ? Ui.containerHigh(activity) : 0, 12f));
            Ui.pad(row, activity, 12, 11, 12, 11);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(6);
            row.setLayoutParams(lp);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dialog.dismiss();
                    if (on) {
                        return;
                    }
                    try {
                        ConfigStore.setActiveProvider(activity, type, e.getKey());
                        reloadSources();
                        updateKindChip();
                        renderStatus("已切换脚本：" + e.getValue() + "（" + kindName + "）", Ui.OK);
                        if (type.equals(mode)) {
                            keyword = "";
                            if (searchInput != null) {
                                searchInput.setText("");
                            }
                            performSearch("", true);
                        }
                    } catch (Throwable t) {
                        renderStatus("切换失败：" + t.getMessage(), Ui.DANGER);
                    }
                }
            });
            rows.addView(row);
        }
        scroller.addView(rows);
        box.addView(scroller, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView cancel = Ui.secondaryButton(activity, "关闭");
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.topMargin = dp(6);
        box.addView(cancel, cancelLp);

        dialog.setContentView(box);
        dialog.show();
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(0x00000000));
            w.setLayout(Math.min(metrics.widthPixels - dp(56), dp(320)),
                    Math.min(metrics.heightPixels - dp(160), dp(460)));
        }
    }

    private void reloadConfig() {
        try {
            // 重载时也重新拉取脚本（用户可能刚在模块 App 导入）
            com.kx.voicehook.source.SourceStore.invalidate();
            com.kx.voicehook.source.SourceStore.refresh(activity);
            InterfaceConfig cfg = ConfigStore.reload(true);
            if (cfg != null) {
                AppConfig refreshed = cfg.appForPackage(HostEnv.pkg());
                if (refreshed != null) {
                    app = refreshed;
                    session = new ChatSession(activity, session.talker, session.chatType, app);
                }
                if (chatLabel != null) {
                    chatLabel.setText(chatText());
                }
            }
            renderConfig();
            // 主题色也一起重读：用户点「重载」多半就是刚在模块 App 里改过东西
            Ui.loadKindPalette(activity);
            Ui.applyKind(activity, kindKeyOf(mode));
            restyleAccent();
            renderStatus("配置已重载：" + ConfigStore.source(), Ui.OK);
        } catch (Throwable t) {
            renderStatus("重载失败：" + t.getMessage(), Ui.DANGER);
        }
    }

    // ---------------- 条目操作 ----------------

    private void onItemClick(MediaItem item) {
        if (item.isSearchShortcut()) {
            searchByKeyword(item.searchKeyword);
            return;
        }
        if (item.isImage()) {
            showImagePreview(item);
        } else {
            togglePreview(item);
        }
    }

    /** 点热搜词：把词塞进搜索框，按它重新搜一次 */
    private void searchByKeyword(String kw) {
        if (kw == null || kw.trim().isEmpty()) {
            return;
        }
        final String word = kw.trim();
        if (searchInput != null) {
            searchInput.setText(word);
        }
        performSearch(word, false);
    }

    /**
     * 图片预览：大图 + 图片信息 + 「发送」按钮。
     *
     * <p>以前点一下只弹一张图，既看不到来源，也没法决定发不发；现在默认只看不发，
     * 想发才点按钮（列表行右侧那个「发送」是快捷入口，也在）。
     */
    private void showImagePreview(final MediaItem item) {
        final String url = item.mediaUrl.isEmpty() ? item.coverUrl : item.mediaUrl;
        if (url.isEmpty()) {
            renderStatus("这一条没有图片地址", Ui.WARN);
            return;
        }
        final Dialog dialog = new Dialog(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundStroke(activity, Ui.PANEL, 22f, 0.8f, Ui.outline(activity)));
        Ui.pad(box, activity, 12, 12, 12, 12);

        int width = Math.min(metrics.widthPixels - dp(56), dp(340));
        int imageH = (int) (metrics.heightPixels * 0.44f);

        ImageView image = new ImageView(activity);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setBackground(Ui.round(activity, Ui.containerHigh(activity), 16f));
        box.addView(image, new LinearLayout.LayoutParams(width - dp(24), imageH));
        // 先上小封面秒开（i.pixiv.re 这类代理图床大图很慢），大图下来再顶掉；
        // ImageLoader 的 tag 校验保证慢的封面回来不会盖掉已经换上的大图。
        // 预览是前台场景，走 loadNow 快速池，不被列表的串行队列堵住
        if (!item.coverUrl.isEmpty() && !item.coverUrl.equals(url)) {
            ImageLoader.loadNow(item.coverUrl, image);
        }
        ImageLoader.loadNow(url, image);

        TextView title = Ui.text(activity, item.title, 14.5f, Ui.TEXT, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(10);
        box.addView(title, tp);

        TextView info = Ui.text(activity, imageInfo(item, url), 10.5f, Ui.SUB, false);
        info.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ip.topMargin = dp(5);
        box.addView(info, ip);

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ap.topMargin = dp(12);
        box.addView(actions, ap);

        TextView close = Ui.secondaryButton(activity, "关闭");
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        closeLp.rightMargin = dp(5);
        actions.addView(close, closeLp);
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        TextView send = Ui.primaryButton(activity, "发送这张");
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        sendLp.leftMargin = dp(5);
        actions.addView(send, sendLp);
        send.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                startSend(item);
            }
        });

        dialog.setContentView(box);
        dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0x00000000));
            window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    /** 预览里那几行小字：分组 / 来源脚本 / 图片域名 */
    private String imageInfo(MediaItem item, String url) {
        StringBuilder sb = new StringBuilder();
        if (!item.subtitle.isEmpty()) {
            sb.append(item.subtitle).append('\n');
        }
        String group = "";
        for (com.kx.voicehook.source.JsSource.Group g : imageGroups) {
            if (g.id.equals(imageGroup)) {
                group = g.name;
                break;
            }
        }
        if (!group.isEmpty()) {
            sb.append("分组：").append(group).append('\n');
        }
        if (!item.sourceId.isEmpty()) {
            sb.append("脚本：").append(item.sourceId).append('\n');
        }
        String host = hostOf(url);
        if (!host.isEmpty()) {
            sb.append("来源：").append(host);
        }
        String text = sb.toString().trim();
        return text.isEmpty() ? "—" : text;
    }

    private static String hostOf(String url) {
        try {
            java.net.URL u = new java.net.URL(url);
            return u.getHost();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void togglePreview(final MediaItem item) {
        LogX.i("试听点击: " + item.title + " | media=" + (item.mediaUrl.isEmpty() ? "-" : item.mediaUrl)
                + " | resolve=" + (item.resolveUrl.isEmpty() ? "-" : item.resolveUrl)
                + " | kind=" + item.kind + " | playing=" + (player != null && player.isPlaying()));
        if (playingItem == item && player != null && player.isPlaying()) {
            stopPreview();
            renderStatus("已停止试听", Ui.SUB);
            return;
        }
        if (item.mediaUrl.isEmpty() && item.resolveUrl.isEmpty()) {
            renderStatus("该条目没有可播放的地址（接口既没给 media，也没配 resolve）", Ui.WARN);
            return;
        }
        stopPreview();

        // 两步式源（有 resolveUrl）：每次试听都重新解析，拿最新签名地址。
        // 签名 URL（网易云 authSecret 等）有时效，切宿主后隔一会儿就 403；
        // 缓存的 item.mediaUrl 可能是上次的旧签名，绝不能复用。
        if (item.resolveUrl != null && !item.resolveUrl.isEmpty()) {
            item.mediaUrl = "";
            resolveAndPreview(item);
            return;
        }
        if (item.hasDirectMedia()) {
            startPreview(item, item.mediaUrl);
            return;
        }
        resolveAndPreview(item);
    }

    /**
     * 两步式接口：先按条目自己的 id 换真实音频地址，再播。
     * 抽成独立方法是为了 403 自动重试 —— 签名 URL 过期时清空 mediaUrl 后重进这里，
     * 会重新请求 getMusicUrl 拿到新签名（相当于「自动重新搜索」那一步）。
     */
    private void resolveAndPreview(final MediaItem item) {
        // 这一步以前缺了 —— 直接把 /getMusicUrl 这种 JSON 接口喂给播放器，
        // 就是 "what=1, extra=-2147483648"（播放器解不开 JSON）。
        renderStatus("正在解析播放地址：" + item.title
                + (item.resolveRetries > 0 ? "（重试 " + item.resolveRetries + "）" : "") + "…", Ui.SUB);
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final String url = MediaResolver.resolve(item);
                    LogX.i("试听地址解析成功: " + url);
                    MainThread.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) {
                                return;
                            }
                            startPreview(item, url);
                        }
                    });
                } catch (final Throwable t) {
                    LogX.w("试听地址解析失败: " + t, t);
                    MainThread.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) {
                                return;
                            }
                            renderStatus("试听失败：" + AudioDecoder.explain(t), Ui.WARN);
                        }
                    });
                }
            }
        });
    }

    /** 地址已就绪，起本地流代理 + 播放器 */
    private void startPreview(final MediaItem item, final String url) {
        stopPreview();
        renderStatus("正在连接：" + item.title + "…", Ui.SUB);

        // 在线听，不落盘：起一个本地流代理，MediaPlayer 从 127.0.0.1 边拉边播。
        // 代理存在的理由：MediaPlayer 自己抓流是在底层做的，UA 固定、带不了 Referer，
        // 稍有防盗链就 403 或拿到一张封面图，而报错只有 "Failed to instantiate extractor"。
        // 走代理后请求头我们说了算（用条目自己的 Referer），失败时还能读到真实 HTTP 状态码。
        try {
            previewProxy = StreamProxy.start(url, Fetcher.headersForItem(item.headers));
            LogX.i("试听代理已启动: " + previewProxy.localUrl());
        } catch (Throwable t) {
            LogX.w("试听代理启动失败: " + t, t);
            renderStatus("试听失败：本地代理没起来（" + AudioDecoder.explain(t) + "）", Ui.DANGER);
            return;
        }
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            player.setDataSource(previewProxy.localUrl());
            player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    mp.start();
                    LogX.i("试听开始播放: " + item.title);
                    // 行内出现「▶ 播放中」，让用户确认这次点击确实生效了
                    try {
                        adapter.notifyDataSetChanged();
                    } catch (Throwable ignored) {
                    }
                    // 进度条出现，可以拖动跳转
                    if (previewRow != null) {
                        previewRow.setVisibility(View.VISIBLE);
                    }
                    // 悬浮球变专辑封面 + 彩虹进度环（面板关了也照常显示）
                    enterMusicMode(item);
                    startTick();
                }
            });
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    stopPreview();
                }
            });
            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    // 先取出上游结论（stopPreview 会关掉 proxy 并清空），判断是不是防盗链/签名过期
                    String problem = previewProxy == null ? null : previewProxy.lastProblem();
                    LogX.w("试听播放器错误: what=" + what + " extra=" + extra + " | 上游=" + problem);
                    boolean blocked = problem != null
                            && (problem.contains("403") || problem.contains("401")
                            || problem.contains("鉴权") || problem.contains("防盗链")
                            || problem.contains("不是音频"));
                    stopPreview();

                    // 403 / 签名过期自动重试一次：重新请求 getMusicUrl 拿新签名 URL。
                    // 只对两步式源（有 resolveUrl）有效，直链源重解析也拿不到新地址。
                    if (blocked && item.resolveRetries < 1
                            && item.resolveUrl != null && !item.resolveUrl.isEmpty()) {
                        item.resolveRetries++;
                        item.mediaUrl = "";   // 强制走 resolve 重新解析，不用旧签名
                        LogX.i("试听被拒（" + problem + "），自动重新解析重试（第 "
                                + item.resolveRetries + " 次）: " + item.title);
                        resolveAndPreview(item);
                        return true;
                    }
                    renderStatus("试听失败：" + (problem != null ? problem
                            : "播放器打不开这个流（what=" + what + ", extra=" + extra
                            + "，多半不是音频）。换个脚本，或点「发」试试"), Ui.WARN);
                    return true;
                }
            });
            player.prepareAsync();
            playingUrl = url;
            playingItem = item;
            renderStatus("试听中：" + item.title + "（在线播放，不占存储；再点一次停止）", Ui.ACCENT);
        } catch (Throwable t) {
            LogX.w("试听初始化失败: " + t, t);
            stopPreview();
            renderStatus("试听失败：" + AudioDecoder.explain(t), Ui.DANGER);
        }
    }

    private void stopPreview() {
        boolean had = playingUrl != null;
        stopTick();
        exitMusicMode();
        if (previewRow != null) {
            previewRow.setVisibility(View.GONE);
        }
        if (previewProxy != null) {
            previewProxy.close();
            previewProxy = null;
        }
        if (player != null) {
            try {
                if (player.isPlaying()) {
                    player.stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                player.release();
            } catch (Throwable ignored) {
            }
            player = null;
        }
        playingUrl = null;
        playingItem = null;
        if (had) {
            try {
                adapter.notifyDataSetChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- 悬浮球音乐模式（1.0.11） ----------------

    /** 开始播放：悬浮球变专辑封面 + 彩虹进度环。面板关了也照常显示。 */
    private void enterMusicMode(MediaItem item) {
        if (destroyed || bubble == null) {
            return;
        }
        try {
            boolean hasCover = false;
            if (bubbleCover != null) {
                if (item != null && !item.coverUrl.isEmpty()) {
                    bubbleCover.setImageDrawable(null);
                    bubbleCover.setVisibility(View.VISIBLE);
                    ImageLoader.load(item.coverUrl, bubbleCover);
                    hasCover = true;
                } else {
                    bubbleCover.setVisibility(View.GONE);
                }
            }
            // 没封面就继续显示默认头像（比原来那个「♪」更像一个球）
            if (bubbleAvatar != null) {
                bubbleAvatar.setVisibility(hasCover ? View.GONE : View.VISIBLE);
            }
            if (bubbleLabel != null) {
                bubbleLabel.setVisibility(View.GONE);
            }
            if (bubbleRing != null) {
                bubbleRing.setVisibility(View.VISIBLE);
                bubbleRing.setActive(true);
            }
            // 播放时让封面慢慢转：暂停/停止只是停住，不动角度，下次接着转
            startCoverSpin();
        } catch (Throwable t) {
            LogX.w("悬浮球进入音乐模式失败", t);
        }
    }

    /**
     * 悬浮球封面旋转。
     *
     * <p>只在真的在播的时候累加角度：暂停（或换歌前停一下）时线程继续挂着但不加角度，
     * {@link #coverAngle} 一直保留，所以「暂停再从上次的位置继续转」是天然成立的。
     */
    private void startCoverSpin() {
        if (bubbleCover == null) {
            return;
        }
        coverSpinning = true;
        if (coverSpinRunnable == null) {
            coverSpinRunnable = new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !coverSpinning) {
                        return;
                    }
                    if (player != null && player.isPlaying()) {
                        coverAngle = (coverAngle + 1.2f) % 360f;
                        if (bubbleCover != null) {
                            bubbleCover.setRotation(coverAngle);
                        }
                    }
                    MainThread.postDelayed(this, 33);
                }
            };
        }
        MainThread.postDelayed(coverSpinRunnable, 33);
    }

    private void stopCoverSpin() {
        coverSpinning = false;
        // 停在当前角度，不回正 —— 下次播放从这儿继续
        if (bubbleCover != null) {
            bubbleCover.setRotation(coverAngle);
        }
    }

    /** 停止播放：悬浮球恢复成默认头像 */
    private void exitMusicMode() {
        if (bubbleRing == null) {
            return;
        }
        try {
            stopCoverSpin();
            bubbleRing.setActive(false);
            bubbleRing.setVisibility(View.GONE);
            if (bubbleCover != null) {
                bubbleCover.setVisibility(View.GONE);
            }
            if (bubbleAvatar != null) {
                bubbleAvatar.setVisibility(View.VISIBLE);
            }
            if (bubbleLabel != null) {
                bubbleLabel.setVisibility(View.GONE);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 彩虹进度环：0% → 0 线，100% → 整圈；线宽随“节奏”跳动，颜色为旋转的彩虹渐变。
     * 节奏取两组不同频正弦的叠加（视觉上像拍点），进度每 120ms 节流读一次 MediaPlayer。
     */
    private final class MusicRingView extends View {

        private static final int[] RAINBOW = {
                0xFFFF4D6D, 0xFFFF9E4D, 0xFFFFE14D, 0xFF8BFF6D, 0xFF4DFFC3,
                0xFF4DA6FF, 0xFF9B6DFF, 0xFFFF6DDC, 0xFFFF4D6D,
        };

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arcRect = new RectF();
        private final Matrix gradientMatrix = new Matrix();
        private SweepGradient gradient;
        private int gradientSize;
        private boolean active;
        private float amp = 0.5f;
        private long lastPoll;
        private int posMs;
        private int durMs;

        MusicRingView() {
            super(activity);
        }

        void setActive(boolean value) {
            active = value;
            if (value) {
                lastPoll = 0;
                posMs = 0;
                durMs = 0;
                postInvalidateOnAnimation();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!active) {
                return;
            }
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            long now = SystemClock.elapsedRealtime();

            // 节奏幅度：两个不同频率的拍子叠加，再向目标平滑，看起来像随音乐跳动
            float beat = Math.abs((float) Math.sin(now / 172.0))
                    * Math.abs((float) Math.sin(now / 289.0));
            float target = 0.30f + 0.70f * beat;
            amp += (target - amp) * 0.28f;

            // 播放进度：节流读取，别每帧都戳 MediaPlayer
            if (now - lastPoll > 120) {
                lastPoll = now;
                MediaPlayer p = player;
                if (p != null) {
                    try {
                        posMs = Math.max(0, p.getCurrentPosition());
                        durMs = Math.max(0, p.getDuration());
                    } catch (Throwable ignored) {
                    }
                }
            }
            float progress = durMs > 0 ? Math.min(1f, posMs / (float) durMs) : 0f;

            float stroke = dp(2.2f) + dp(2.4f) * amp;
            float cx = w / 2f;
            float cy = h / 2f;
            float radius = Math.min(w, h) / 2f - stroke / 2f - dp(1.5f);

            paint.setStyle(Paint.Style.STROKE);
            paint.setShader(null);
            paint.setStrokeCap(Paint.Cap.BUTT);
            paint.setStrokeWidth(dp(1.2f));
            paint.setColor(0x2EFFFFFF);
            canvas.drawCircle(cx, cy, radius, paint);

            if (radius > 0) {
                int size = (int) (radius * 2 + stroke);
                if (gradient == null || gradientSize != size) {
                    gradientSize = size;
                    gradient = new SweepGradient(cx, cy, RAINBOW, null);
                }
                gradientMatrix.setRotate((now / 40f) % 360f, cx, cy);
                gradient.setLocalMatrix(gradientMatrix);
                paint.setShader(gradient);
                paint.setStrokeWidth(stroke);
                paint.setStrokeCap(Paint.Cap.ROUND);
                arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius);
                float sweep = progress <= 0f ? 0f : Math.max(3f, 360f * progress);
                canvas.drawArc(arcRect, -90, sweep, false, paint);
            }
            postInvalidateOnAnimation();
        }
    }

    private void startSend(final MediaItem item) {
        if (busy) {
            renderStatus("正在处理上一条，请稍候…", Ui.WARN);
            return;
        }
        // 进度条标题按媒体类型动态化（图片/文件/语音）
        sendKind = sendKindOfItem(item);
        if (session == null || !session.isReady()) {
            renderStatus("会话未识别（当前页 " + simplePage()
                    + "）：点顶部「会话未识别」那行手动填一次即可，或进具体聊天窗口再点球", Ui.WARN);
            return;
        }
        if (item.mediaUrl.isEmpty() && item.resolveUrl.isEmpty()) {
            renderStatus("该条目没有可下载的地址（接口既没给 media，也没配 resolve）", Ui.WARN);
            return;
        }
        // 试听还开着就先停掉，避免和发送抢音频焦点
        if (player != null) {
            stopPreview();
        }
        final ChatSession current = session;
        // 静默直发通道（native_task / silk_inject）：不碰宿主 UI、不模拟按住说话。
        final boolean silent = current.app.isSilentSend();
        busy = true;
        if (silent) {
            // 静默通道（默认）：不碰宿主 UI、不模拟按住说话，面板不用让出去。
            // 进度弹窗全程显示，完成后自动关闭 —— 关了就是发完了。
            showProgress("准备发送…");
            renderStatus("后台发送中…", Ui.SUB);
        } else {
            // record_replace（模拟按住说话）才需要让出界面
            renderStatus("下载素材…", Ui.SUB);
            hidePanel();
            reShowDelayMs = item.durationMs > 0L ? Math.max(2500L, item.durationMs + 2500L) : 6000L;
        }

        pool.execute(new Runnable() {
            @Override
            public void run() {
                File downloaded = null;
                try {
                    if (silent) {
                        updateProgress("解析播放地址…", -1, "");
                    }
                    // 两步式接口：先换真实音频地址
                    String mediaUrl = MediaResolver.resolve(item);
                    if (item.mediaUrl.isEmpty()) {
                        item.mediaUrl = mediaUrl;
                    }
                    if (silent) {
                        updateProgress("开始…", 0, "");
                    }
                    // ---- 快路径：静默通道 + 本地编码器可用时，边下边转 ----
                    // 下载和解码/编码在时间上重叠，总耗时≈max(下载, 转码) 而不是相加
                    // 边下边转默认关闭：实测 MediaExtractor 在文件未下完时解码会读到不完整
                    // 数据，导致「时长每次都不一样、发出去播不了」。等正式验证通过再开。
                    boolean allowGrowing = current.app.silk.rangeLimitMs > 0
                            && current.app.silk.growingDecode;
                    if (silent && !item.isImage() && isLocalSilk(current.app) && allowGrowing) {
                        SilkConverter.StreamPlan plan = new SilkConverter.StreamPlan(
                                mediaUrl,
                                Fetcher.headersForItem(item.headers),
                                rangeBytesFor(current, item),
                                0L);
                        SilkConverter.Result grew = null;
                        try {
                            grew = SilkConverter.convertGrowing(activity, plan, activity.getCacheDir(),
                                    current.app.silk, silkProgress(silent));
                        } catch (Throwable t) {
                            LogX.w("边下边转失败，回退到常规流程", t);
                        }
                        if (grew != null) {
                            int dur = current.app.send.useFixedDuration()
                                    ? current.app.send.fixedDurationMs : grew.durationMs;
                            VoiceSender.Result r = SenderFactory.create(current.app)
                                    .send(current, null, grew.file, dur, senderProgress(silent));
                            if (grew.temp && grew.file != null) {
                                //noinspection ResultOfMethodCallIgnored
                                grew.file.delete();
                            }
                            finish(r.ok, r.message);
                            return;
                        }
                        if (silent) {
                            updateProgress("开始…", 0, "");
                        }
                    }
                    // 只取开头够用的字节：一首歌 4MB、我们要的往往只有几秒，
                    // 全量拉下来纯属浪费；rangeLimitMs=0 时行为和以前一致
                    final long rangeBytes0;
                    if (!item.isImage() && current.app.silk.rangeLimitMs > 0) {
                        int needMs = Math.max(current.app.silk.rangeLimitMs,
                                (int) Math.min(item.durationMs > 0 ? item.durationMs : 0L, (long) maxVoiceMs(current.app)));
                        if (needMs > 0) {
                            rangeBytes0 = needMs * 16000L / 1000;   // 128kbps 估算
                        } else {
                            rangeBytes0 = 0L;
                        }
                    } else {
                        rangeBytes0 = 0L;
                    }
                    final long rangeBytes = rangeBytes0;
                    Fetcher.Result fetched = Fetcher.fetch(mediaUrl,
                            Fetcher.headersForItem(item.headers), activity.getCacheDir(),
                            extOf(item), item.isImage() ? Fetcher.IMAGE : Fetcher.AUDIO,
                            25000, 256 * 1024 * 1024, rangeBytes,
                            silent ? new Http.ProgressListener() {
                                @Override
                                public void onProgress(final long read, final long total) {
                                    MainThread.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            updateProgress(total > 0
                                                            ? "下载中 " + (read * 100 / Math.max(1, total)) + "%"
                                                            : "下载中",
                                                    total > 0 ? (int) (read * 100 / Math.max(1, total)) : -1,
                                                    humanBytes(read) + (total > 0 ? " / " + humanBytes(total) : "")
                                                            + (rangeBytes > 0 ? "（只取开头）" : ""));
                                        }
                                    });
                                }
                            } : null);
                    if (!fetched.ok()) {
                        finish(false, fetched.error);
                        return;
                    }
                    downloaded = fetched.file;

                    if (item.isImage()) {
                        if (silent) {
                            updateProgress("正在发图…", -1, "");
                        }
                        VoiceSender.Result result = ImageSender.send(current, downloaded);
                        finish(result.ok, result.message);
                        return;
                    }

                    if ("file".equals(item.kind)) {
                        if (silent) {
                            updateProgress("正在发文件…", -1, "");
                        }
                        VoiceSender.Result result = ImageSender.sendFile(current, downloaded);
                        finish(result.ok, result.message);
                        return;
                    }

                    int duration = resolveDuration(current, item, downloaded);
                    VoiceSender.Result result;
                    if (current.app.isSilentSend()) {
                        // 下载完 → 转 SILK（解码/编码按真实进度跑）→ 交给宿主发送（按子步骤回报）。
                        // 三个阶段共用一个进度条，百分比连续、不再出现"卡在 0% 转圈"。
                        SilkConverter.Result silk = SilkConverter.convert(activity, downloaded,
                                current.app.silk, activity.getCacheDir(), silkProgress(silent));
                        duration = current.app.send.useFixedDuration()
                                ? current.app.send.fixedDurationMs : silk.durationMs;
                        result = SenderFactory.create(current.app).send(current, downloaded,
                                silk.file, duration, senderProgress(silent));
                        if (silk.temp && silk.file != null) {
                            //noinspection ResultOfMethodCallIgnored
                            silk.file.delete();
                        }
                    } else {
                        if (silent) {
                            updateProgress("准备 PCM…", -1, "");
                        } else {
                            setStatus("准备 PCM…", Ui.SUB);
                        }
                        result = SenderFactory.create(current.app).send(current, downloaded, null,
                                duration, senderProgress(silent));
                    }
                    finish(result.ok, result.message);
                } catch (Throwable t) {
                    LogX.w("发送失败", t);
                    finish(false, "失败：" + AudioDecoder.explain(t));
                } finally {
                    if (downloaded != null) {
                        //noinspection ResultOfMethodCallIgnored
                        downloaded.delete();
                    }
                    busy = false;
                }
            }
        });
    }

    /** 本地有 SILK 编码器（provider=local）才值得走「边下边转」 */
    private boolean isLocalSilk(AppConfig app) {
        return app != null && app.silk != null && !app.silk.isRemote();
    }

    /**
     * 气泡显示 / 下载估算用的时长上限：微信对时长字段硬校验 ≤60000，
     * 气泡本来最多显示 60"；SILK 文件本身不裁剪，按帧播放完整内容。
     * QQ 实测无此硬校验（可发半小时长语音，FunBox 同款直注入），故不设上限。
     */
    private static int maxVoiceMs(AppConfig app) {
        if (app != null && app.isQq()) {
            return Integer.MAX_VALUE;
        }
        return 60000;
    }

    /** 只取开头够用的字节：一首歌 4MB、我们要的往往只有几秒。0 = 不限 */
    private long rangeBytesFor(ChatSession current, MediaItem item) {
        int limit = current.app.silk.rangeLimitMs;
        if (limit <= 0) {
            return 0L;
        }
        int needMs = Math.max(limit, (int) Math.min(item.durationMs > 0 ? item.durationMs : 0L, (long) maxVoiceMs(current.app)));
        return Math.max(0, needMs) * 16000L / 1000;   // 按 128kbps 估算
    }

    /** 转码进度：静默通道走进度弹窗，record_replace 走状态栏文字 */
    private SilkConverter.Progress silkProgress(final boolean silent) {
        return new SilkConverter.Progress() {
            @Override
            public void onProgress(final String stage, final int percent, final String detail) {
                if (!silent) {
                    setStatus(stage + "…", Ui.SUB);
                    return;
                }
                updateProgress(stage, percent, detail);
            }
        };
    }

    /** 发送阶段进度，同样的分流逻辑 */
    private VoiceSender.Stage senderProgress(final boolean silent) {
        return new VoiceSender.Stage() {
            @Override
            public void on(final String stage, final int percent, final String detail) {
                if (!silent) {
                    setStatus(stage + "…", Ui.SUB);
                    return;
                }
                updateProgress(stage, percent, detail);
            }
        };
    }

    private int resolveDuration(ChatSession current, MediaItem item, File audio) {
        if (current.app.send.useFixedDuration()) {
            return current.app.send.fixedDurationMs;
        }
        long duration = item.durationMs > 0L ? item.durationMs : AudioDecoder.probeDurationMs(audio);
        if (duration <= 0L) {
            duration = 3000L;
        }
        return (int) Math.max(1000L, Math.min((long) maxVoiceMs(current.app), duration));
    }

    /** 进度标题覆盖（下载时显示「正在下载…」而不是「正在发送…」），用完记得置回 null */
    private String progressTitleOverride = null;

    /**
     * 1.0.109：图片行「复制链接」——条目自带直链就直接复制，
     * 两步式的先异步解析出最终地址再复制（避免把中间接口地址给出去）。
     */
    private void copyItemLink(final MediaItem item) {
        if (MediaItem.isHttp(item.mediaUrl)) {
            copyToClipboard(item.mediaUrl);
            return;
        }
        renderStatus("解析链接中…", Ui.SUB);
        pool.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String url = MediaResolver.resolve(item);
                    if (item.mediaUrl.isEmpty() && MediaItem.isHttp(url)) {
                        item.mediaUrl = url;
                    }
                    final String link = MediaItem.isHttp(url) ? url : item.resolveUrl;
                    MainThread.post(new Runnable() {
                        @Override
                        public void run() {
                            if (MediaItem.isHttp(link)) {
                                copyToClipboard(link);
                            } else {
                                renderStatus("该条目解析不出可复制的链接", Ui.WARN);
                            }
                        }
                    });
                } catch (Throwable t) {
                    LogX.w("复制链接解析失败", t);
                    MainThread.post(new Runnable() {
                        @Override
                        public void run() {
                            renderStatus("拿不到链接：" + AudioDecoder.explain(t), Ui.WARN);
                        }
                    });
                }
            }
        });
    }

    private void copyToClipboard(String link) {
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("VoiceHook", link));
            renderStatus("链接已复制：" + link, Ui.OK);
        } catch (Throwable t) {
            renderStatus("复制失败：" + t.getMessage(), Ui.WARN);
        }
    }

    /**
     * 1.0.109：音乐行「下载」。先读脚本的 qualities() 档位表弹音质选择，
     * 没声明的脚本就直接按默认地址下载。
     */
    private void startDownloadFlow(final MediaItem item) {
        if (busy) {
            renderStatus("正在处理上一条，请稍候…", Ui.WARN);
            return;
        }
        if (item.scriptPath == null || item.scriptPath.isEmpty()) {
            tryDownload(item, null, -1);
            return;
        }
        renderStatus("获取音质档位…", Ui.SUB);
        pool.execute(new Runnable() {
            @Override
            public void run() {
                String[][] tiers = null;
                try {
                    tiers = JsSource.qualities(item.scriptPath);
                } catch (Throwable t) {
                    LogX.w("读取音质档位失败: " + t);
                }
                final String[][] result = tiers;
                MainThread.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) {
                            return;
                        }
                        if (result == null) {
                            tryDownload(item, null, -1);
                            return;
                        }
                        String[] labels = new String[result.length];
                        for (int i = 0; i < result.length; i++) {
                            labels[i] = result[i][1] + "（" + result[i][0] + "）";
                        }
                        final String[][] picked = result;
                        MiuixDialog.choiceOverlay(root, activity,
                                "选择音质 · " + item.title, labels, "music",
                                new MiuixDialog.Choice() {
                                    @Override
                                    public void onPick(int index) {
                                        tryDownload(item, picked, index);
                                    }
                                });
                    }
                });
            }
        });
    }

    /**
     * 按档位下载：resolve(item, quality) 拿直链 → 流式下载到缓存 →
     * 存进 Download/VoiceHook/（歌曲-歌手.ext）。
     * 档位下载失败（版权 404/接口 4xx）就弹「是否降低一级」，确认后自动试下一档。
     */
    private void tryDownload(final MediaItem item, final String[][] tiers, final int index) {
        if (busy) {
            return;
        }
        busy = true;
        final boolean tiered = tiers != null && index >= 0 && index < tiers.length;
        final String quality = tiered ? tiers[index][0] : null;
        final String qualityLabel = tiered
                ? (tiers[index][1] + "（" + tiers[index][0] + "）") : "默认音质";
        progressTitleOverride = "正在下载…";
        showProgress("解析地址…");
        pool.execute(new Runnable() {
            @Override
            public void run() {
                File tmp = null;
                try {
                    updateProgress("解析 " + qualityLabel + " 地址…", -1, item.toString());
                    String url = JsSource.resolve(item, quality);
                    if (!MediaItem.isHttp(url)) {
                        throw new IllegalStateException("脚本没有给出可下载的地址");
                    }
                    updateProgress("下载中…", 0, item.toString());
                    tmp = File.createTempFile("vh_dl_", ".bin", activity.getCacheDir());
                    String[] contentType = new String[1];
                    long n = Http.downloadTo(url, item.headers, tmp, 30000,
                            300 * 1024 * 1024, 0L,
                            new Http.ProgressListener() {
                                @Override
                                public void onProgress(long read, long total) {
                                    if (total > 0) {
                                        updateProgress("下载中…",
                                                (int) Math.min(100, read * 100 / total),
                                                item.toString() + " · "
                                                        + humanBytes(read) + " / " + humanBytes(total));
                                    } else {
                                        updateProgress("下载中…", -1, humanBytes(read));
                                    }
                                }
                            }, contentType);
                    if (n <= 0) {
                        throw new IllegalStateException("下载内容为空");
                    }
                    String name = sanitizeName(item.title + "-"
                            + artistOf(item)) + extFromContentType(contentType[0], url, item);
                    updateProgress("保存文件…", -1, name);
                    saveToDownloads(activity, tmp, name);
                    finish(true, "已下载：" + name + "（" + humanBytes(n) + "）\n"
                            + "保存在 Download/VoiceHook/");
                } catch (Throwable t) {
                    LogX.w("下载失败（" + qualityLabel + "）", t);
                    handleDownloadFail(item, tiers, index, qualityLabel, t);
                } finally {
                    progressTitleOverride = null;
                    if (tmp != null) {
                        tmp.delete();
                    }
                }
            }
        });
    }

    /** 档位下载失败：还有更低档位就问用户要不要降一级重试，没有就如实报错 */
    private void handleDownloadFail(final MediaItem item, final String[][] tiers,
                                    final int index, final String failedLabel, Throwable cause) {
        busy = false;
        hideProgress();
        final boolean canLower = tiers != null && index + 1 < tiers.length;
        String reason = cause.getMessage();
        if (reason == null || reason.isEmpty()) {
            reason = cause.getClass().getSimpleName();
        }
        if (reason.length() > 120) {
            reason = reason.substring(0, 120);
        }
        final String shortReason = reason;
        if (!canLower) {
            MainThread.post(new Runnable() {
                @Override
                public void run() {
                    renderStatus("下载失败：" + shortReason, Ui.DANGER);
                }
            });
            return;
        }
        final String nextLabel = tiers[index + 1][1] + "（" + tiers[index + 1][0] + "）";
        MainThread.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                MiuixDialog.confirmOverlay(root, activity, "该音质不能下载",
                        "「" + failedLabel + "」下载失败：" + shortReason
                                + "\n\n是否降低一级，改用「" + nextLabel + "」重试？",
                        "music", "降低一级重试", "取消",
                        new MiuixDialog.Result() {
                            @Override
                            public void onResult(boolean ok, String text) {
                                if (ok) {
                                    tryDownload(item, tiers, index + 1);
                                } else {
                                    renderStatus("已取消下载", Ui.SUB);
                                }
                            }
                        });
            }
        });
    }

    /** 歌手名：副标题「歌手 · 专辑」取第一段，纯歌手直接用 */
    private static String artistOf(MediaItem item) {
        String s = item.subtitle == null ? "" : item.subtitle.trim();
        if (s.isEmpty()) {
            return "未知歌手";
        }
        int cut = s.indexOf('·');
        if (cut < 0) {
            cut = s.indexOf(" · ");
        }
        if (cut > 0) {
            s = s.substring(0, cut).trim();
        }
        return s.isEmpty() ? "未知歌手" : s;
    }

    /** 文件名只留安全字符（Windows/Android 都不认的换掉），太长截断 */
    private static String sanitizeName(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = s.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]", " ").trim();
        s = s.replaceAll(" {2,}", " ");
        if (s.length() > 80) {
            s = s.substring(0, 80).trim();
        }
        return s.isEmpty() ? "未命名" : s;
    }

    /** Content-Type → 扩展名；认不出就退回 URL 后缀，再退回按条目类型给默认 */
    private static String extFromContentType(String contentType, String url, MediaItem item) {
        String ct = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (ct.contains("mpeg") || ct.contains("mp3")) {
            return ".mp3";
        }
        if (ct.contains("flac")) {
            return ".flac";
        }
        if (ct.contains("mp4") || ct.contains("m4a")) {
            return ".m4a";
        }
        if (ct.contains("aac")) {
            return ".aac";
        }
        if (ct.contains("ogg")) {
            return ".ogg";
        }
        if (ct.contains("wav")) {
            return ".wav";
        }
        if (ct.contains("jpeg") || ct.contains("jpg")) {
            return ".jpg";
        }
        if (ct.contains("png")) {
            return ".png";
        }
        if (ct.contains("webp")) {
            return ".webp";
        }
        String clean = url == null ? "" : url;
        int query = clean.indexOf('?');
        if (query > 0) {
            clean = clean.substring(0, query);
        }
        int dot = clean.lastIndexOf('.');
        if (dot > 0 && clean.length() - dot <= 6) {
            String ext = clean.substring(dot).toLowerCase(Locale.ROOT);
            if (ext.matches("\\.[a-z0-9]{2,5}")) {
                return ext;
            }
        }
        return item != null && item.isImage() ? ".jpg" : ".mp3";
    }

    /**
     * 存到公共 Download/VoiceHook/（MediaStore 免权限，API 29+）；
     * 更老的系统退回公共 Download 目录直写。
     * 返回实际路径（失败会抛异常，由调用方提示）。
     */
    private static String saveToDownloads(android.content.Context ctx, File src, String name) throws Exception {
        // 宿主进程里用宿主 Application；模块 App 里 HostEnv 可能为空，退回面板的 Activity
        android.content.Context app = HostEnv.app() != null ? HostEnv.app() : ctx;
        if (app == null) {
            throw new IllegalStateException("拿不到上下文");
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            android.content.ContentResolver cr = app.getContentResolver();
            // 同名先查：已存在就加序号（歌名(1).mp3），不覆盖用户已有的文件
            String base = name;
            String ext = "";
            int dot = name.lastIndexOf('.');
            if (dot > 0) {
                base = name.substring(0, dot);
                ext = name.substring(dot);
            }
            String useName = name;
            for (int i = 1; i <= 99; i++) {
                android.database.Cursor c = cr.query(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{android.provider.MediaStore.MediaColumns._ID},
                        android.provider.MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                        new String[]{useName}, null);
                boolean exists = false;
                if (c != null) {
                    try {
                        exists = c.moveToFirst();
                    } finally {
                        c.close();
                    }
                }
                if (!exists) {
                    break;
                }
                useName = base + "(" + i + ")" + ext;
            }
            android.content.ContentValues v = new android.content.ContentValues();
            v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, useName);
            v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,
                    mimeFromExt(ext.isEmpty() ? name : ext));
            v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/VoiceHook");
            android.net.Uri uri = cr.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IllegalStateException("MediaStore 拒绝写入 " + useName);
            }
            java.io.OutputStream os = cr.openOutputStream(uri);
            if (os == null) {
                throw new IllegalStateException("打开输出流失败");
            }
            try {
                copyFileTo(src, os);
            } finally {
                try {
                    os.close();
                } catch (Throwable ignored) {
                }
            }
            return useName;
        }
        // API 28-：模块宿主（微信/QQ）都有存储权限，直接写公共目录
        File dir = new File(android.os.Environment
                .getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS), "VoiceHook");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("建不了目录 " + dir);
        }
        File dst = new File(dir, name);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            copyFileTo(src, out);
        } finally {
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
        return dst.getAbsolutePath();
    }

    private static void copyFileTo(File src, java.io.OutputStream out) throws Exception {
        FileInputStream in = new FileInputStream(src);
        try {
            byte[] buf = new byte[64 * 1024];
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
        }
    }

    private static String mimeFromExt(String extWithDot) {
        String e = extWithDot == null ? "" : extWithDot.toLowerCase(Locale.ROOT);
        if (e.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (e.endsWith(".flac")) {
            return "audio/flac";
        }
        if (e.endsWith(".m4a")) {
            return "audio/mp4";
        }
        if (e.endsWith(".aac")) {
            return "audio/aac";
        }
        if (e.endsWith(".ogg")) {
            return "audio/ogg";
        }
        if (e.endsWith(".wav")) {
            return "audio/wav";
        }
        if (e.endsWith(".jpg") || e.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (e.endsWith(".png")) {
            return "image/png";
        }
        if (e.endsWith(".webp")) {
            return "image/webp";
        }
        return "application/octet-stream";
    }

    private void finish(final boolean ok, final String message) {
        Runnable show = new Runnable() {
            @Override
            public void run() {
                busy = false;
                hideProgress();
                if (destroyed) {
                    return;
                }
                if (scrim != null) {
                    scrim.setVisibility(View.VISIBLE);
                }
                renderStatus(message, ok ? Ui.OK : Ui.DANGER);
            }
        };
        if (reShowDelayMs > 0L) {
            MainThread.postDelayed(show, reShowDelayMs);
            reShowDelayMs = 0L;
        } else {
            MainThread.post(show);
        }
    }

    private void setStatus(final String message, final int color) {
        MainThread.post(new Runnable() {
            @Override
            public void run() {
                renderStatus(message, color);
            }
        });
    }

    private String extOf(MediaItem item) {
        String url = item.mediaUrl == null ? "" : item.mediaUrl;
        int query = url.indexOf('?');
        if (query > 0) {
            url = url.substring(0, query);
        }
        int dot = url.lastIndexOf('.');
        if (dot > 0 && url.length() - dot <= 6) {
            String ext = url.substring(dot).toLowerCase(Locale.ROOT);
            if (ext.matches("\\.[a-z0-9]{2,5}")) {
                return ext;
            }
        }
        return item.isImage() ? ".jpg" : ".mp3";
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

    private static String readTextFile(File file) throws Exception {
        if (file == null || !file.isFile()) {
            throw new IllegalArgumentException("文件不存在：" + (file == null ? "null" : file.getAbsolutePath()));
        }
        if (file.length() > 2 * 1024 * 1024) {
            throw new IllegalArgumentException("文件超过 2MB");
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
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private String chatText() {
        if (session == null || session.talker.isEmpty()) {
            return "会话未识别 · 点此手动填写";
        }
        boolean byHand = "手动绑定".equals(session.talkerSource);
        return "会话：" + session.talker + (byHand ? "（手动）" : "");
    }

    private String pageClass() {
        try {
            return activity.getClass().getName();
        } catch (Throwable t) {
            return "";
        }
    }

    private String simplePage() {
        try {
            String n = activity.getClass().getName();
            int idx = n.lastIndexOf('.');
            return idx < 0 ? n : n.substring(idx + 1);
        } catch (Throwable t) {
            return "?";
        }
    }

    // ---------------- 脚本页（1.0.49） ----------------
    // 一个脚本 = 一个源：search(ctx) 负责搜，resolve(item, ctx) 负责换播放地址。
    // 这里只做「装了哪些 / 当前用哪个 / 删掉」，不再有第二套「执行脚本」。

    private void buildScriptArea() {
        scriptTools = new LinearLayout(activity);
        scriptTools.setOrientation(LinearLayout.HORIZONTAL);
        scriptTools.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(scriptTools, activity, 12, 6, 12, 2);

        TextView refresh = Ui.secondaryButton(activity, "刷新脚本");
        TextView help = Ui.secondaryButton(activity, "怎么写");
        scriptTools.addView(refresh, footerParams());
        scriptTools.addView(help, footerParams());
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                reloadScripts(true);
            }
        });
        help.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showScriptHelp();
            }
        });
        scriptFilterRow = new LinearLayout(activity);
        scriptFilterRow.setOrientation(LinearLayout.HORIZONTAL);
        scriptFilterRow.setGravity(Gravity.CENTER_VERTICAL);
        Ui.pad(scriptFilterRow, activity, 12, 8, 12, 0);
        scriptFilterRow.setVisibility(View.GONE);
        card.addView(scriptFilterRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scriptTools.setVisibility(View.GONE);
        card.addView(scriptTools, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scriptList = new ListView(activity);
        scriptList.setDivider(null);
        scriptList.setSelector(new ColorDrawable(Color.TRANSPARENT));
        scriptList.setPadding(dp(8), 0, dp(8), dp(4));
        scriptList.setClipToPadding(false);
        scriptAdapter = new SourceAdapter();
        scriptList.setAdapter(scriptAdapter);
        scriptList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < scripts.size()) {
                    useScript(scripts.get(position));
                }
            }
        });
        scriptList.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < scripts.size()) {
                    confirmDeleteScript(scripts.get(position));
                    return true;
                }
                return false;
            }
        });
        scriptList.setVisibility(View.GONE);
        card.addView(scriptList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private void reloadScripts(boolean announce) {
        try {
            com.kx.voicehook.source.SourceStore.invalidate();
            allScripts.clear();
            allScripts.addAll(com.kx.voicehook.source.SourceStore.refresh(activity));
        } catch (Throwable t) {
            LogX.w("加载脚本失败", t);
        }
        applyScriptFilter(announce);
    }

    /** 按当前分类把 allScripts 过滤进 scripts，再重画筛选条与列表 */
    private void applyScriptFilter(boolean announce) {
        scripts.clear();
        for (SourceDef def : allScripts) {
            if (matchesFilter(def)) {
                scripts.add(def);
            }
        }
        if (scriptAdapter != null) {
            scriptAdapter.notifyDataSetChanged();
        }
        renderScriptFilter();
        if (announce) {
            if (!allScripts.isEmpty()) {
                renderStatus(scripts.size() + " 个脚本 · 点一下选用，长按删除", Ui.SUB);
            } else {
                renderStatus("还没有脚本：打开模块 App → 「导入脚本（.js）」，一个脚本里同时写搜索和解析", Ui.SUB);
            }
        }
    }

    // ---------------- 图片页：分组 / 排序 / 布局 ----------------

    /** 搜索回来后把脚本声明的分组、排序、布局收下来，重画顶部条与瀑布流 */
    private void applyGalleryMeta(com.kx.voicehook.source.JsSource.Page result) {
        if (!"image".equals(mode) || result == null) {
            return;
        }
        imageGroups.clear();
        imageGroups.addAll(result.groups);
        imageSorts.clear();
        imageSorts.addAll(result.sorts);
        // 换了个脚本、原来选的分组不在了 —— 退回「全部」，免得筛出个空列表
        if (!imageGroup.isEmpty() && !hasGalleryId(imageGroups, imageGroup)) {
            imageGroup = "";
        }
        if (!imageSort.isEmpty() && !hasGalleryId(imageSorts, imageSort)) {
            imageSort = "";
        }
        if ("waterfall".equalsIgnoreCase(result.layout)) {
            imageWaterfall = true;
        } else if ("list".equalsIgnoreCase(result.layout)) {
            imageWaterfall = false;
        }
        renderGallery();
        if (listView != null) {
            listView.setVisibility(imageWaterfall ? View.GONE : View.VISIBLE);
        }
        if (waterfallScroll != null) {
            waterfallScroll.setVisibility(imageWaterfall ? View.VISIBLE : View.GONE);
        }
        if (imageWaterfall) {
            renderWaterfall();
        }
    }

    private boolean hasGalleryId(List<com.kx.voicehook.source.JsSource.Group> list, String id) {
        for (com.kx.voicehook.source.JsSource.Group g : list) {
            if (g.id.equals(id)) {
                return true;
            }
        }
        return false;
    }

    /** 顶部条：分组（多选一）→ 排序 → 布局开关，都是胶囊样式 */
    private void renderGallery() {
        if (galleryChips == null) {
            return;
        }
        galleryChips.removeAllViews();
        boolean any = false;
        if (imageGroups.size() > 1) {
            galleryChips.addView(galleryChip("全部", imageGroup.isEmpty(),
                    new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            if (imageGroup.isEmpty()) {
                                return;
                            }
                            imageGroup = "";
                            refreshGallery();
                        }
                    }));
            for (final com.kx.voicehook.source.JsSource.Group g : imageGroups) {
                String label = g.count > 0 ? g.name + " " + g.count : g.name;
                galleryChips.addView(galleryChip(label, g.id.equals(imageGroup),
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                if (g.id.equals(imageGroup)) {
                                    return;
                                }
                                imageGroup = g.id;
                                refreshGallery();
                            }
                        }));
            }
            any = true;
        }
        if (!imageSorts.isEmpty()) {
            if (any) {
                galleryChips.addView(galleryDivider());
            }
            for (final com.kx.voicehook.source.JsSource.Group sort : imageSorts) {
                galleryChips.addView(galleryChip(sort.name, sort.id.equals(imageSort),
                        new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                if (sort.id.equals(imageSort)) {
                                    return;
                                }
                                imageSort = sort.id;
                                refreshGallery();
                            }
                        }));
            }
            any = true;
        }
        if (any) {
            galleryChips.addView(galleryDivider());
        }
        galleryChips.addView(galleryChip(imageWaterfall ? "瀑布流" : "详细列表", true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        imageWaterfall = !imageWaterfall;
                        renderGallery();
                        if (listView != null) {
                            listView.setVisibility(imageWaterfall ? View.GONE : View.VISIBLE);
                        }
                        if (waterfallScroll != null) {
                            waterfallScroll.setVisibility(imageWaterfall ? View.VISIBLE : View.GONE);
                        }
                        if (imageWaterfall) {
                            renderWaterfall();
                        }
                        renderStatus(imageWaterfall ? "已切到瀑布流 · 点图预览" : "已切回详细列表", Ui.SUB);
                    }
                }));
    }

    /** 分组/排序变了：按新条件重新要第一页（关键词保留） */
    private void refreshGallery() {
        renderGallery();
        performSearch(keyword, keyword == null || keyword.isEmpty());
    }

    private TextView galleryChip(String label, boolean on, View.OnClickListener click) {
        TextView tv = Ui.text(activity, label, 11f,
                on ? Ui.ON_PRIMARY : Ui.textSecondary(activity), on);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(Ui.round(activity,
                on ? Ui.accentActive(activity) : Ui.containerHigh(activity), 14f));
        Ui.pad(tv, activity, 11, 5, 11, 5);
        tv.setClickable(true);
        tv.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private View galleryDivider() {
        View v = new View(activity);
        v.setBackgroundColor(Ui.outline(activity));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(14));
        lp.rightMargin = dp(6);
        v.setLayoutParams(lp);
        return v;
    }

    /** 瀑布流：两列卡片，标题在图下；分页还是靠底部「加载更多」 */
    private void renderWaterfall() {
        if (waterfallList == null) {
            return;
        }
        // 整页重建前把旧队列作废：旧格子对应的下载任务没意义了，
        // 不清掉会把新页面的封面全堵在串行队列后面
        ImageLoader.flushListQueue();
        waterfallList.removeAllViews();
        int gap = dp(6);
        LinearLayout row = null;
        for (int i = 0; i < items.size(); i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.TOP);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rowLp.bottomMargin = gap;
                waterfallList.addView(row, rowLp);
            }
            View cell = waterfallCell(items.get(i));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i % 2 == 0) {
                lp.rightMargin = gap / 2;
            } else {
                lp.leftMargin = gap / 2;
            }
            row.addView(cell, lp);
        }
        if (row != null && row.getChildCount() == 1) {
            View holder = new View(activity);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = gap / 2;
            row.addView(holder, lp);
        }
        if (items.isEmpty()) {
            TextView empty = Ui.text(activity, "这个分组下还没有图片", 12f, Ui.SUB, false);
            empty.setGravity(Gravity.CENTER);
            Ui.pad(empty, activity, 12, 24, 12, 24);
            waterfallList.addView(empty);
        }
        if (hasMore) {
            TextView more = Ui.secondaryButton(activity, "加载更多");
            more.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    loadMore();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            waterfallList.addView(more, lp);
        }
    }

    private View waterfallCell(final MediaItem item) {
        LinearLayout cell = new LinearLayout(activity);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setBackground(Ui.kindRow(activity, item.kind));
        Ui.pad(cell, activity, 4, 4, 4, 6);

        ImageView cover = new ImageView(activity);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackground(Ui.round(activity, Ui.containerHigh(activity), 10f));
        cell.addView(cover, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(112)));
        // 无封面先垫占位图；有 URL 时加载成功会顶掉占位，失败则留下占位不再白板
        cover.setImageDrawable(defaultCover(item.isImage() ? "❖" : "♪"));
        if (!item.coverUrl.isEmpty()) {
            ImageLoader.load(item.coverUrl, cover);
        }

        TextView title = Ui.text(activity, item.title, 11.5f, Ui.TEXT, false);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(5);
        cell.addView(title, tp);

        cell.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onItemClick(item);
            }
        });
        return cell;
    }

    private boolean matchesFilter(SourceDef def) {
        return "all".equals(scriptFilter) || scriptFilter.equals(def.kind);
    }

    /**
     * 无封面 / 封面加载失败时的占位图：圆角浅底 + 居中字形（音乐 ♪ / 图片 ❖）。
     * 接口故障歌（albumMid=0）拼不出有效封面，之前直接白板一片，看起来像坏了。
     */
    private android.graphics.drawable.Drawable defaultCover(String glyph) {
        try {
            int size = dp(96);
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    size, size, android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas c = new android.graphics.Canvas(bmp);
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setColor(Ui.containerHigh(activity));
            float r = size * 10f / 46f;
            c.drawRoundRect(0, 0, size, size, r, r, p);
            p.setColor(Ui.textSecondary(activity));
            p.setTextSize(size * 0.42f);
            p.setTextAlign(android.graphics.Paint.Align.CENTER);
            android.graphics.Paint.FontMetrics fm = p.getFontMetrics();
            c.drawText(glyph, size / 2f, size / 2f - (fm.ascent + fm.descent) / 2f, p);
            return new android.graphics.drawable.BitmapDrawable(activity.getResources(), bmp);
        } catch (Throwable t) {
            return null;
        }
    }

    private int countOf(String kind) {
        if ("all".equals(kind)) {
            return allScripts.size();
        }
        int n = 0;
        for (SourceDef def : allScripts) {
            if (kind.equals(def.kind)) {
                n++;
            }
        }
        return n;
    }

    /** 三个筛选胶囊：全部 / 音乐 / 图片，各自带数量；选中的用当前页强调色填充 */
    private void renderScriptFilter() {
        if (scriptFilterRow == null) {
            return;
        }
        scriptFilterRow.removeAllViews();
        scriptFilterRow.addView(filterChip("全部", "all"));
        scriptFilterRow.addView(filterChip("音乐", "music"));
        scriptFilterRow.addView(filterChip("图片", "image"));
    }

    private TextView filterChip(String label, final String key) {
        boolean on = key.equals(scriptFilter);
        int n = countOf(key);
        TextView tv = Ui.text(activity, label + " " + n, 11.5f,
                on ? Ui.ON_PRIMARY : Ui.textSecondary(activity), on);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(Ui.round(activity,
                on ? Ui.accentActive(activity) : Ui.containerHigh(activity), 14f));
        Ui.pad(tv, activity, 12, 6, 12, 6);
        tv.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (key.equals(scriptFilter)) {
                    return;
                }
                scriptFilter = key;
                applyScriptFilter(false);
                renderStatus(scripts.isEmpty()
                        ? ("「" + label + "」下还没有脚本" + (allScripts.isEmpty() ? "" : "，点「全部」看全部"))
                        : (label + " " + scripts.size() + " 个 · 点一下选用，长按删除"), Ui.SUB);
            }
        });
        return tv;
    }

    /** 点脚本 = 选用它作为这一类（音乐/图片）的当前源 */
    private void useScript(final SourceDef def) {
        if (def == null) {
            return;
        }
        try {
            ConfigStore.setActiveProvider(activity, def.kind, def.id);
            reloadSources();
            reloadScripts(false);
            updateKindChip();
            renderStatus("已选用脚本：" + def.label + "（" + def.kindLabel() + "）", Ui.OK);
            if (def.kind.equals(mode)) {
                // 选完直接把这个源的首页内容摆出来，不用再点一次搜索
                keyword = "";
                if (searchInput != null) {
                    searchInput.setText("");
                }
                performSearch("", true);
            }
        } catch (Throwable t) {
            renderStatus("切换失败：" + t.getMessage(), Ui.DANGER);
        }
    }

    private void confirmDeleteScript(final SourceDef def) {
        MiuixDialog.confirmOverlay(root, activity, "删除脚本",
                "确定删除 **" + def.label + "** 吗？\n\n"
                        + "删掉后这个源就没了，重新导入才能再用。",
                def.kind, "删除", "取消", new MiuixDialog.Result() {
                    @Override
                    public void onResult(boolean ok, String text) {
                        if (!ok) {
                            return;
                        }
                        boolean deleted = com.kx.voicehook.source.SourceStore.delete(activity, def);
                        reloadSources();
                        reloadScripts(false);
                        renderStatus(deleted ? "已删除脚本：" + def.label
                                        : "删除失败（文件可能不在本进程可写目录）",
                                deleted ? Ui.OK : Ui.WARN);
                    }
                });
    }

    private void showScriptHelp() {
        showInfoDialog("怎么写脚本", "一个 .js 文件 = 一个脚本 = 一个源，搜索（search）和解析（resolve）都写在里面：\n\n"
                + "① 开头注释（导入时弹窗会展示）：\n"
                + "   脚本名称 / 脚本作者 / 脚本版本 / 适用类型 / 脚本说明\n\n"
                + "② function search(ctx) —— 必需\n"
                + "   ctx.keyword / page / limit / kind\n"
                + "   返回数组 [{title, subtitle, cover, media, extra, headers}]\n"
                + "   或 {items: [...], hasMore: true}（决定滑到底还要不要下一页）\n\n"
                + "③ function resolve(item, ctx) —— 可选\n"
                + "   返回 {url: \"播放地址\", headers: {...}}；403 时会自动再来一次。\n\n"
                + "—— 网络 ——\n"
                + "   ctx.request(url, {method, headers, body, form, json, cookies, timeoutMs})\n"
                + "        → {ok, status, body, headers, cookies, json()}\n"
                + "   ctx.get / ctx.post / ctx.getJson / ctx.postJson\n\n"
                + "—— 工具 ——\n"
                + "   ctx.encode/decode · b64/b64d · hex/unhex\n"
                + "   ctx.md5 / sha1 / sha256 / hmacSha1 / hmacSha256\n"
                + "   ctx.parse / stringify · match / matchAll / replace\n"
                + "   ctx.now / time(格式) / uuid / random(min,max) / sleep(ms)\n\n"
                + "—— 输出 / 存储 ——\n"
                + "   ctx.log(...) 写日志；ctx.alert(标题, 内容) 弹窗；ctx.toast(内容)\n"
                + "   ctx.store.set/get/remove/clear/all 脚本级持久化\n\n"
                + "脚本只能联网（没有文件、没有 Java 反射），写错不会把微信搞崩。\n"
                + "仓库「脚本/」目录有网易云、QQ音乐两个现成脚本和两个模板。");
    }

    /** 通用提示弹窗：miuix 遮罩卡片 + Markdown 正文，点空白/按钮关闭 */
    private void showInfoDialog(String title, String body) {
        if (root == null || destroyed) {
            return;
        }
        try {
            MiuixDialog.alertOverlay(root, activity, title, body, null);
        } catch (Throwable t) {
            LogX.w("弹窗失败: " + t, t);
        }
    }

    /** 有最大高度限制的 ScrollView：内容短就贴合内容，内容长才出现滚动 */
    private static final class BoundedScrollView extends ScrollView {
        private final int maxHeightPx;

        BoundedScrollView(Context context, int maxHeightPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(
                    maxHeightPx, MeasureSpec.AT_MOST));
        }
    }

    /** 脚本列表：图标 / 类型 / 名称 / 版本 / 作者 / 搜索方式 / 说明 / 是否在用 */
    private final class SourceAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return scripts.size();
        }

        @Override
        public Object getItem(int position) {
            return scripts.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout outer;
            SourceRow row;
            if (convertView == null) {
                outer = new LinearLayout(activity);
                outer.setOrientation(LinearLayout.HORIZONTAL);
                outer.setGravity(Gravity.CENTER_VERTICAL);
                Ui.pad(outer, activity, 9, 9, 9, 9);

                FrameLayout iconBox = new FrameLayout(activity);
                ImageView icon = new ImageView(activity);
                icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iconBox.addView(icon, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                TextView glyph = Ui.text(activity, "", 15f, Ui.TEXT, true);
                glyph.setGravity(Gravity.CENTER);
                iconBox.addView(glyph, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                outer.addView(iconBox, new LinearLayout.LayoutParams(dp(46), dp(46)));

                LinearLayout texts = new LinearLayout(activity);
                texts.setOrientation(LinearLayout.VERTICAL);
                TextView title = Ui.text(activity, "", 13f, Ui.TEXT, true);
                title.setMaxLines(1);
                title.setEllipsize(TextUtils.TruncateAt.END);
                TextView meta = Ui.text(activity, "", 10f, Ui.SUB, false);
                meta.setMaxLines(1);
                meta.setEllipsize(TextUtils.TruncateAt.END);
                TextView desc = Ui.text(activity, "", 10f, Ui.SUB, false);
                desc.setMaxLines(2);
                desc.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(title);
                LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                metaLp.setMargins(0, dp(2), 0, 0);
                texts.addView(meta, metaLp);
                LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                descLp.setMargins(0, dp(3), 0, 0);
                texts.addView(desc, descLp);
                LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                textParams.setMargins(dp(10), 0, dp(8), 0);
                outer.addView(texts, textParams);

                TextView action = Ui.secondaryButton(activity, "使用");
                outer.addView(action, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                FrameLayout wrapper = new FrameLayout(activity);
                Ui.pad(wrapper, activity, 0, 0, 0, 6);
                wrapper.addView(outer, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                row = new SourceRow(outer, iconBox, icon, glyph, title, meta, desc, action);
                wrapper.setTag(row);
                convertView = wrapper;
            } else {
                row = (SourceRow) convertView.getTag();
            }

            final SourceDef def = scripts.get(position);
            row.outer.setBackground(Ui.kindRow(activity, def.kind));
            row.action.setTextColor(Ui.accentActive(activity));
            row.iconBox.setBackground(Ui.round(activity,
                    Ui.mix(Ui.isDark(activity) ? 0xFF2A2A2A : 0xFFF1F1F1,
                            Ui.kindAccent(activity, def.kind), 0.22f), 12f));
            bindIcon(row, def);

            row.title.setText(def.label);
            StringBuilder meta = new StringBuilder();
            meta.append(def.kindLabel()).append(" · v").append(def.version)
                    .append(" · ").append(def.author.isEmpty() ? "未署名" : def.author);
            if (def.search != null && !def.search.isEmpty()) {
                meta.append(" · ").append(def.search);
            }
            row.meta.setText(meta.toString());
            if (def.desc == null || def.desc.isEmpty()) {
                row.desc.setVisibility(View.GONE);
            } else {
                row.desc.setVisibility(View.VISIBLE);
                row.desc.setText(Md.plain(def.desc));
            }

            boolean active = false;
            try {
                InterfaceConfig cfg = ConfigStore.config();
                active = cfg != null && def.id.equals(cfg.activeProvider(def.kind));
            } catch (Throwable ignored) {
            }
            row.action.setText(active ? "使用中" : "使用");
            row.action.setTextColor(active ? Ui.textSecondary(activity)
                    : Ui.kindAccent(activity, def.kind));
            row.action.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    useScript(def);
                }
            });
            return convertView;
        }
    }

    /**
     * 脚本图标：支持网络图片、data:image/...;base64 一串、一个 emoji；
     * 什么都没写就退回「音 / 图」字标，不至于留一块空白。
     */
    private void bindIcon(SourceRow row, SourceDef def) {
        row.icon.setImageDrawable(null);
        row.icon.setVisibility(View.GONE);
        row.glyph.setVisibility(View.VISIBLE);
        String icon = def.icon == null ? "" : def.icon.trim();
        int accent = Ui.kindAccent(activity, def.kind);
        row.glyph.setTextColor(accent);
        if (icon.startsWith("data:image")) {
            int comma = icon.indexOf(',');
            if (comma > 0) {
                try {
                    byte[] data = android.util.Base64.decode(icon.substring(comma + 1),
                            android.util.Base64.DEFAULT);
                    android.graphics.Bitmap bmp = android.graphics.BitmapFactory
                            .decodeByteArray(data, 0, data.length);
                    if (bmp != null) {
                        row.icon.setImageBitmap(bmp);
                        row.icon.setVisibility(View.VISIBLE);
                        row.glyph.setVisibility(View.GONE);
                        return;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (icon.startsWith("http://") || icon.startsWith("https://")) {
            row.icon.setVisibility(View.VISIBLE);
            row.glyph.setVisibility(View.GONE);
            ImageLoader.load(icon, row.icon);
            return;
        }
        if (!icon.isEmpty()) {
            row.glyph.setText(icon.length() > 2 ? icon.substring(0, 2) : icon);
            return;
        }
        row.glyph.setText("image".equals(def.kind) ? "图" : "音");
    }

    private static final class SourceRow {
        final LinearLayout outer;
        final FrameLayout iconBox;
        final ImageView icon;
        final TextView glyph;
        final TextView title;
        final TextView meta;
        final TextView desc;
        final TextView action;

        SourceRow(LinearLayout outer, FrameLayout iconBox, ImageView icon, TextView glyph,
                  TextView title, TextView meta, TextView desc, TextView action) {
            this.outer = outer;
            this.iconBox = iconBox;
            this.icon = icon;
            this.glyph = glyph;
            this.title = title;
            this.meta = meta;
            this.desc = desc;
            this.action = action;
        }
    }

    // ---------------- 列表适配器 ----------------

    private final class Adapter extends BaseAdapter {

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row;
            if (convertView == null) {
                LinearLayout outer = new LinearLayout(activity);
                outer.setOrientation(LinearLayout.HORIZONTAL);
                outer.setGravity(Gravity.CENTER_VERTICAL);
                outer.setBackground(Ui.kindRow(activity, "music"));
                Ui.pad(outer, activity, 10, 10, 10, 10);

                ImageView cover = new ImageView(activity);
                cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cover.setBackground(Ui.round(activity, Ui.containerHigh(activity), 10f));
                outer.addView(cover, new LinearLayout.LayoutParams(dp(46), dp(46)));

                LinearLayout texts = new LinearLayout(activity);
                texts.setOrientation(LinearLayout.VERTICAL);
                TextView title = Ui.text(activity, "", 13f, Ui.TEXT, false);
                title.setMaxLines(1);
                title.setEllipsize(TextUtils.TruncateAt.END);
                TextView subtitle = Ui.text(activity, "", 10f, Ui.SUB, false);
                subtitle.setMaxLines(1);
                subtitle.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(title);
                LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                subParams.setMargins(0, dp(3), 0, 0);
                texts.addView(subtitle, subParams);

                LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                textParams.setMargins(dp(10), 0, dp(8), 0);
                outer.addView(texts, textParams);

                TextView extra = Ui.secondaryButton(activity, "下载");
                extra.setMaxLines(1);
                outer.addView(extra, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                LinearLayout.LayoutParams extraLp = (LinearLayout.LayoutParams) extra.getLayoutParams();
                extraLp.rightMargin = dp(6);
                extra.setLayoutParams(extraLp);

                TextView send = Ui.primaryButton(activity, "发送");
                outer.addView(send, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                FrameLayout wrapper = new FrameLayout(activity);
                Ui.pad(wrapper, activity, 0, 0, 0, 6);
                wrapper.addView(outer, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                row = new Row(outer, cover, title, subtitle, send, extra);
                wrapper.setTag(row);
                convertView = wrapper;
            } else {
                row = (Row) convertView.getTag();
            }

            final MediaItem item = items.get(position);
            row.outer.setBackground(Ui.kindRow(activity, item.kind));
            row.title.setText(item.title);
            boolean isPlayingThis = playingItem == item;
            row.subtitle.setText(isPlayingThis ? ("▶ 播放中 · " + subText(item)) : subText(item));
            row.cover.setTag(item.coverUrl);
            // 无封面先垫音符占位图（接口故障歌没有有效封面）；加载成功会顶掉，失败留着不再白板
            row.cover.setImageDrawable(defaultCover("♪"));
            if (!item.coverUrl.isEmpty()) {
                ImageLoader.load(item.coverUrl, row.cover);
            }
            // 复用行里的按钮要按当前强调色重画，否则换主题后按钮还留着上一套颜色
            Ui.tintPrimaryButton(activity, row.send);
            row.send.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    startSend(item);
                }            });
            // 热搜词这种「条目其实是搜索词」的行：右边按钮改成「搜索」，点了按词再搜
            if (item.isSearchShortcut()) {
                row.send.setText("搜索");
                row.send.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        searchByKeyword(item.searchKeyword);
                    }
                });
            } else {
                row.send.setText("发送");
            }
            // 1.0.109：音乐行「下载」（选音质存文件）、图片行「复制链接」；
            // 搜索词行没有链接可下，藏掉第二个按钮
            if (item.isSearchShortcut()) {
                row.extra.setVisibility(View.GONE);
            } else {
                row.extra.setVisibility(View.VISIBLE);
                if (item.isImage()) {
                    row.extra.setText("复制链接");
                    row.extra.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            copyItemLink(item);
                        }
                    });
                } else {
                    row.extra.setText("下载");
                    row.extra.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            startDownloadFlow(item);
                        }
                    });
                }
            }
            // 整行可点 = 试听。ListView 的 onItemClick 在行内有可点击子控件（右侧「发送」）
            // 时并不可靠 —— 手指落点稍偏就被子控件吃掉，表现为「点了没反应」。
            // 这里直接在行视图上挂监听，双保险。
            final View rowView = convertView;
            rowView.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onItemClick(item);
                }
            });
            return convertView;
        }
    }

    private String subText(MediaItem item) {
        if (item.isImage()) {
            return item.subtitle.isEmpty() ? "图片" : ("图片 · " + item.subtitle);
        }
        StringBuilder sb = new StringBuilder();
        if (!item.subtitle.isEmpty()) {
            sb.append(item.subtitle);
        }
        if (item.durationMs > 0) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(item.durationMs / 1000).append("s");
        }
        return sb.length() == 0 ? "音乐" : sb.toString();
    }

    private static final class Row {
        final LinearLayout outer;
        final ImageView cover;
        final TextView title;
        final TextView subtitle;
        final TextView send;
        /** 1.0.109：第二个操作位 —— 音乐行「下载」（选音质）、图片行「复制链接」 */
        final TextView extra;

        Row(LinearLayout outer, ImageView cover, TextView title, TextView subtitle,
            TextView send, TextView extra) {
            this.outer = outer;
            this.cover = cover;
            this.title = title;
            this.subtitle = subtitle;
            this.send = send;
            this.extra = extra;
        }
    }
}
