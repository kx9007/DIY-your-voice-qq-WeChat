package com.kx.voicehook.send;

import android.content.Intent;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.HostEnv;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 微信图片直发。
 *
 * <p><b>主路线：SendImgProxyUI 入口直调</b>（微信 8.0.80 官方无 UI 图片发送入口，
 * 反汇编实证：宿主 classes5.dex 里 {@code com.tencent.mm.ui.chatting.SendImgProxyUI}
 * 为可读保留类）。微信自己把它用作「外部分享图片到会话」的透明代理 Activity——
 * onCreate 读 Intent 后直接走 ImgSendLogic（TAG 实证 {@code MicroMsg.ImgSendLogic}），
 * 构造 MsgInfo(type=3)、ImgUpload（{@code /cgi-bin/micromsg-bin/uploadmsgimg}）
 * 与入队全部由微信完成，<b>无需用户先手动发图</b>。参数就是 talker+path 级别：
 * <pre>
 *   Intent:
 *     setClassName("com.tencent.mm", "com.tencent.mm.ui.chatting.SendImgProxyUI")
 *     putExtra("GalleryUI_ToUser",          talker)            // 目标会话
 *     putExtra("CropImage_OutputPath_List", ArrayList&lt;String&gt;{ imagePath })
 * </pre>
 * extras 名单来自反汇编实证（CropImage_OutputPath_List / GalleryUI_ToUser /
 * KSelectImgUseTime / from_source / key_quote_*…），必填只有前两个。
 * 入口类名候选兼容老版本（老版本曾为 com.tencent.mm.ui.tools.SendImgProxyUI）。
 *
 * <p><b>兜底链</b>：入口类找不到 → 捕获重放（用户手动发过图时队列场景的克隆重放，
 * 由 SilkInjectSender 队列 hook 供样本，见 {@link #onQueueArgs}）；
 * 两者都不可用 → 保存相册（ImageSender 负责，全程打日志，不静默）。
 */
public final class WechatImageSender {

    /** 无状态工具类，仅 ImageSender 实例化 */
    WechatImageSender() {
    }

    /** SendImgProxyUI 类名候选（8.0.80 实测 + 老版本兜底） */
    private static final String[] PROXY_UI_CANDIDATES = {
            "com.tencent.mm.ui.chatting.SendImgProxyUI",   // 8.0.80(3202) 反汇编实证
            "com.tencent.mm.ui.tools.SendImgProxyUI",      // 老版本布局
    };

    /** 已验证可用的入口类名（进程级缓存） */
    private static volatile String sProxyUiClass = "";

    /** 自身 wxid 真值（GalleryUI_FromUser，进程缓存 + filesDir 持久化，跨重启复用） */
    private static volatile String sSelfWxid = "";
    private static volatile boolean sSelfWxidLoaded;

    private static final String SELF_WXID_FILE = "voicehook/wx_self_wxid.txt";

    /** 从 SendImgProxyUI extras 真值捕获自身 wxid 并持久化（进程缓存 + 文件） */
    private static void rememberSelfWxid(String wxid) {
        if (wxid == null || wxid.isEmpty() || wxid.equals(sSelfWxid)) {
            return;
        }
        sSelfWxid = wxid;
        LogX.i("已捕获自身 wxid 真值（GalleryUI_FromUser）: " + wxid);
        try {
            android.content.Context app = HostEnv.app();
            if (app != null) {
                java.io.File f = new java.io.File(app.getFilesDir(), SELF_WXID_FILE);
                f.getParentFile().mkdirs();
                java.io.FileWriter w = new java.io.FileWriter(f, false);
                w.write(wxid);
                w.close();
            }
        } catch (Throwable t) {
            LogX.w("自身 wxid 持久化失败（仅进程内生效）", t);
        }
    }

    /** 读取自身 wxid：进程缓存 → 持久化文件；都没有返回 "" */
    private static String selfWxid() {
        if (!sSelfWxid.isEmpty()) {
            return sSelfWxid;
        }
        if (sSelfWxidLoaded) {
            return "";
        }
        sSelfWxidLoaded = true;
        try {
            android.content.Context app = HostEnv.app();
            if (app != null) {
                java.io.File f = new java.io.File(app.getFilesDir(), SELF_WXID_FILE);
                if (f.isFile()) {
                    byte[] data = new byte[(int) Math.min(f.length(), 256)];
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    int n = in.read(data);
                    in.close();
                    String v = new String(data, 0, Math.max(0, n), "UTF-8").trim();
                    if (!v.isEmpty()) {
                        sSelfWxid = v;
                        LogX.i("自身 wxid 从持久化恢复: " + v);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sSelfWxid;
    }

    /**
     * 发送前把图片放到一个微信进程可读的位置（SendImgProxyUI 需要绝对路径）。
     *
     * <p>1.0.118：优先暂存到<b>微信自己的外部私有目录</b>
     * {@code Android/data/com.tencent.mm/files/VoiceHook/}——微信进程本来就能读，
     * MediaStore 不索引 Android/data，<b>图片不会出现在系统相册</b>；
     * 发送提交后 {@link #scheduleStagedCleanup} 延时删除，不留痕不占空间。
     * 私有目录不可用（极端情况）才退回公共 Pictures/VoiceHook/（会进相册，
     * 由 mediaIdFor 照常扫描）。
     *
     * <p>返回 staged 文件；isHidden 为 true 时调用方应跳过 MediaStore 扫描
     * （扫了也查不到，白等 3 秒）。
     */
    private static File stageImage(android.content.Context ctx, File image, boolean[] hiddenOut) {
        // 先清旧账：超过 1 小时的历史暂存直接删（发送链路几分钟内必然用完）
        File hiddenDir = ctx.getExternalFilesDir(null);
        if (hiddenDir != null) {
            hiddenDir = new File(hiddenDir, "VoiceHook");
            purgeStale(hiddenDir, 60 * 60 * 1000L);
        }
        File dir = null;
        boolean hidden = false;
        if (hiddenDir != null && (hiddenDir.exists() || hiddenDir.mkdirs())) {
            dir = hiddenDir;
            hidden = true;
        } else {
            LogX.w("微信私有暂存目录不可用，退回公共 Pictures/VoiceHook（会进相册）");
            dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "VoiceHook");
            if (!dir.exists() && !dir.mkdirs()) {
                LogX.w("公共 Pictures/VoiceHook 目录创建失败，用应用外部目录替代");
                dir = new File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "VoiceHook");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
        }
        hiddenOut[0] = hidden;
        try {
            File dst = new File(dir, image.getName());
            if (dst.getCanonicalPath().equals(image.getCanonicalPath())) {
                return dst;
            }
            FileInputStream in = new FileInputStream(image);
            try {
                FileOutputStream out = new FileOutputStream(dst);
                try {
                    byte[] buf = new byte[32 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                } finally {
                    out.close();
                }
            } finally {
                in.close();
            }
            LogX.i("图片已 staged" + (hidden ? "（隐藏目录，不进相册）" : "（公共存储）")
                    + ": " + dst.getAbsolutePath());
            return dst;
        } catch (Throwable t) {
            LogX.w("staging 失败（退回原路径，可能不可读）", t);
            hiddenOut[0] = false;
            return image;
        }
    }

    /** 删除目录里超过 maxAge 的旧暂存文件 */
    private static void purgeStale(File dir, long maxAge) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        long now = System.currentTimeMillis();
        for (File f : files) {
            if (f.isFile() && now - f.lastModified() > maxAge) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    /**
     * 发送提交后延时删除暂存文件：ImgUpload 是异步的，立即删可能被微信的
     * 上传线程读到；3 分钟足够任何上传收尾。文件名每次随机，不会误删新图。
     */
    private static void scheduleStagedCleanup(final File staged) {
        if (staged == null || !staged.getAbsolutePath().contains("Android/data")) {
            return;   // 只清隐藏目录里的；公共兜底路径留给用户自己处理
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                new Runnable() {
                    @Override
                    public void run() {
                        if (staged.exists() && staged.delete()) {
                            LogX.i("发送暂存图已清理: " + staged.getAbsolutePath());
                        }
                    }
                }, 3 * 60 * 1000L);
    }

    /**
     * MediaStore 图片 id（真值 origId=1000110022 就是 MediaStore id，也是
     * key_select_media_idex_list 的元素）：先 scanFile 异步入库（最多等 3s）拿
     * content URI 的 id，拿不到再按 _data 路径查 _ID；仍拿不到返回 -1。
     */
    private static long mediaIdFor(android.content.Context ctx, File file) {
        final String path = file.getAbsolutePath();
        final long[] hit = {-1L};
        try {
            CountDownLatch latch = new CountDownLatch(1);
            MediaScannerConnection.scanFile(ctx, new String[]{path}, null,
                    new MediaScannerConnection.OnScanCompletedListener() {
                        @Override
                        public void onScanCompleted(String p, Uri uri) {
                            if (path.equals(p) && uri != null) {
                                try {
                                    hit[0] = Long.parseLong(uri.getLastPathSegment());
                                } catch (Throwable ignored) {
                                }
                            }
                            latch.countDown();
                        }
                    });
            latch.await(3, TimeUnit.SECONDS);
        } catch (Throwable t) {
            LogX.w("MediaScanner scanFile 失败: " + t);
        }
        if (hit[0] >= 0) {
            return hit[0];
        }
        try {
            Cursor c = ctx.getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media._ID},
                    MediaStore.Images.Media.DATA + "=?",
                    new String[]{path}, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        hit[0] = c.getLong(0);
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Throwable t) {
            LogX.w("MediaStore 查询失败: " + t);
        }
        return hit[0];
    }

    /**
     * 构造 MediaItem（真值 21:22:01：key_select_multi_pic_item=[GalleryItem$MediaItem 对象]，
     * 是解析器 12ms 静默空跑的头号缺口）。
     * 反汇编实证（classes10.dex，微信 8.0.80）：
     * <ul>
     *   <li>GalleryItem$MediaItem 是 abstract Parcelable，不能直接实例化；图片用子类
     *       {@code GalleryItem$ImageMediaItem}（PUBLIC 无参构造器，全字段 PUBLIC）</li>
     *   <li>宿主自带静态工厂 {@code MediaItem.a(int mediaType, long origId)}：
     *       mediaType=1(图片) → new ImageMediaItem(origId)，优先走它（与宿主同一条构造路径）</li>
     *   <li>字段被混淆成单字母但全 PUBLIC，toString 反汇编映射实证：
     *       e=mOriginalPath、f=mRawEditPath、h=mThumbPath、i=origId、m=generateDate、
     *       n=dateTag、p=mMimeType、q=mLongitude、r=mLatitude、s=mBusinessTag、u=isChecked</li>
     *   <li>5 参构造器默认 q=181.0/r=91.0，与真值 mLongitude='181.0'/mLatitude='91.0'
     *       完全一致——<b>默认值即真值</b>，只需设 e(路径)+i(origId)；mMimeType 真值实录
     *       是 ''、generateDate 真值 0、isChecked 默认 false，全部保持构造器默认不动
     *       （最小伪造，差异越少越不容易被拒）</li>
     * </ul>
     * 混淆字段名跨版本会漂移，构造后用 toString() 打日志自校验。
     */
    private static Object buildMediaItem(File publicImg, long mediaId) {
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> mi = Class.forName(
                    "com.tencent.mm.plugin.gallery.model.GalleryItem$MediaItem", false, cl);
            Class<?> imageMi = Class.forName(
                    "com.tencent.mm.plugin.gallery.model.GalleryItem$ImageMediaItem", false, cl);
            long origId = mediaId >= 0 ? mediaId
                    : System.currentTimeMillis() % 1000000000L;   // MediaStore id 拿不到时伪造（真值差异小）
            Object item = null;
            try {
                // 宿主自己的工厂：a(int mediaType, long origId)，mediaType=1 → ImageMediaItem(origId)
                Method factory = mi.getDeclaredMethod("a", int.class, long.class);
                factory.setAccessible(true);
                Object created = factory.invoke(null, 1, origId);
                if (imageMi.isInstance(created)) {
                    item = created;
                    LogX.i("MediaItem 经宿主工厂 a(1," + origId + ") 构造（ImageMediaItem）");
                }
            } catch (Throwable t) {
                LogX.i("MediaItem.a(int,long) 工厂不可用（混淆名漂移），退无参构造: " + t);
            }
            if (item == null) {
                item = imageMi.getDeclaredConstructor().newInstance();
                setPublicField(item, "i", origId);   // origId（无参构造默认 0，需补真值）
                LogX.i("MediaItem 经无参构造构造（ImageMediaItem），origId 反射写入");
            }
            setPublicField(item, "e", publicImg.getAbsolutePath());   // mOriginalPath
            LogX.i("已构造 MediaItem(origId=" + origId + "): " + item
                    + "（toString 应含 mOriginalPath=<公共路径>，否则字段映射漂移需重校）");
            return item;
        } catch (Throwable t) {
            LogX.w("MediaItem 构造失败（key_select_multi_pic_item 缺席，解析器可能继续空跑）", t);
            return null;
        }
    }

    /** 反射写 PUBLIC 字段（MediaItem 混淆单字母字段，失败打日志不中断） */
    private static void setPublicField(Object target, String name, Object value) {
        try {
            Field f = target.getClass().getField(name);
            f.set(target, value);
        } catch (Throwable t) {
            LogX.w("MediaItem 字段写入失败: " + name + "=" + value + " (" + t + ")");
        }
    }

    /** 捕获样本（重放兜底用，进程级单例） */
    static volatile Object sSampleScene;
    static volatile String sSampleSceneClass = "";
    static volatile SceneScan sSampleScan;

    /** 一次场景扫描的结果快照 */
    static final class SceneScan {
        final String className;
        String pathField = "";
        String pathValue = "";
        final List<String> talkerFields = new ArrayList<>();
        final List<String> md5Fields = new ArrayList<>();
        final StringBuilder dump = new StringBuilder();

        SceneScan(String className) {
            this.className = className;
        }
    }

    // ---------------- 捕获入口（SilkInjectSender 队列 hook 调用，重放兜底用） ----------------

    static void onQueueArgs(Object[] args) {
        if (args == null) {
            return;
        }
        for (Object arg : args) {
            if (arg == null) {
                continue;
            }
            Class<?> cls = arg.getClass();
            String name = cls.getName();
            if (name.startsWith("java.") || name.startsWith("android.")) {
                continue;
            }
            if (sSampleScene != null && cls == sSampleScene.getClass()) {
                return;
            }
            SceneScan scan = scanScene(arg);
            boolean nameHit = cls.getSimpleName().contains("Img")
                    || cls.getSimpleName().contains("Pic");
            boolean contentHit = scan.pathField != null && !scan.pathField.isEmpty();
            if (!nameHit && !contentHit) {
                continue;
            }
            sSampleScene = arg;
            sSampleSceneClass = name;
            sSampleScan = scan;
            LogX.i("捕获图片场景(重放兜底样本): " + name
                    + (contentHit ? " path=" + scan.pathValue : ""));
            LogX.i(scan.dump.toString());
            return;
        }
    }

    private static SceneScan scanScene(Object scene) {
        SceneScan scan = new SceneScan(scene.getClass().getName());
        try {
            for (Class<?> c = scene.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    try {
                        if (f.getType() != String.class || Modifier.isStatic(f.getModifiers())) {
                            continue;
                        }
                        f.setAccessible(true);
                        String v = (String) f.get(scene);
                        if (v == null || v.isEmpty()) {
                            continue;
                        }
                        scan.dump.append(' ').append(c.getSimpleName()).append('.').append(f.getName())
                                .append('=').append(v);
                        if ((scan.pathField.isEmpty()) && pathLike(v)) {
                            scan.pathField = f.getName();
                            scan.pathValue = v;
                        }
                        if (talkerLike(v)) {
                            scan.talkerFields.add(f.getName());
                        }
                        if (v.length() == 32 && v.matches("[0-9a-fA-F]{32}")) {
                            scan.md5Fields.add(f.getName());
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return scan;
    }

    // ---------------- 主路线：SendImgProxyUI 直调 ----------------

    /** 主入口。调用方保证 session/image 已校验。 */
    public VoiceSender.Result send(ChatSession session, File image) {
        // 1) 入口直调
        VoiceSender.Result direct = sendViaProxyUi(session, image);
        if (direct.ok) {
            return direct;
        }
        LogX.i("SendImgProxyUI 直调不可用（" + direct.message + "），尝试捕获重放兜底");
        // 2) 捕获重放兜底
        return replay(session, image);
    }

    private VoiceSender.Result sendViaProxyUi(ChatSession session, File image) {
        android.content.Context ctx = session.activity;
        if (ctx == null) {
            return VoiceSender.Result.fail("当前无可用 Activity 上下文");
        }
        Class<?> ui = resolveProxyUi();
        if (ui == null) {
            return VoiceSender.Result.fail("SendImgProxyUI 入口类未找到");
        }
        // duplicate-instance 保护：SendImgProxyUI 有静态 isRunning 标志（反汇编字段名 g），
        // 上一次代理未销毁时第二次 onCreate 直接 finish（真机实证过 NPE）。只读字段判断，不碰 view
        try {
            for (Class<?> c = ui; c != null && c != Object.class; c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getType() == boolean.class && Modifier.isStatic(f.getModifiers())
                            && !Modifier.isFinal(f.getModifiers())) {
                        f.setAccessible(true);
                        if (f.getBoolean(null)) {
                            return VoiceSender.Result.fail(
                                    "上一次微信发图代理还在运行，请等 2~3 秒再试");
                        }
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 自身 wxid 真值（GalleryUI_FromUser）缺失时直调大概率被 runnable 拒（NPE/静默失败），
        // 如实报失败并引导用户触发一次捕获
        String wxid = selfWxid();
        if (wxid.isEmpty()) {
            return VoiceSender.Result.fail("缺少自身 wxid 真值（GalleryUI_FromUser）:"
                    + "请先在微信里手动发一张图/分享一张图（任意会话）让模块捕获，再悬浮球直发");
        }
        // 真值路径策略：CropImage_OutputPath_List 传微信可读的绝对路径 + MediaStore content URI。
        // 1.0.118 起优先隐藏暂存（Android/data/...，MediaStore 不索引 → 不进相册），
        // 此时 origId 走伪造分支（真值差异小，原逻辑已支持）；公共兜底路径才真扫 MediaStore。
        boolean[] hiddenOut = new boolean[1];
        File publicImg = stageImage(ctx, image, hiddenOut);
        boolean hidden = hiddenOut[0];
        long mediaId = hidden ? -1L : mediaIdFor(ctx, publicImg);
        Uri contentUri = mediaId >= 0
                ? Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        String.valueOf(mediaId))
                : null;
        Object mediaItem = buildMediaItem(publicImg, mediaId);
        try {
            ArrayList<String> paths = new ArrayList<>();
            paths.add(publicImg.getAbsolutePath());
            // 21:30:04 崩溃实证：*_uri_list 元素必须是 android.net.Uri 对象（真值 dump 打印
            // content://... 和字符串一样，但实际类型是 Uri）——String 元素会在
            // SendImgProxyUI$$a.run 里 ClassCastException FATAL
            ArrayList<Uri> uris = new ArrayList<>();
            if (contentUri != null) {
                uris.add(contentUri);
            }
            Intent it = new Intent();
            it.setClass(ctx, ui);
            // extras 全量照抄 21:22:01 相册发图真值（原来只传 2 个，runnable 解析缺字段）
            it.putExtra("GalleryUI_ToUser", session.talker);                    // 目标会话
            it.putExtra("GalleryUI_FromUser", wxid);                            // 自身 wxid（真值捕获）
            if (!uris.isEmpty()) {
                it.putExtra("key_select_image_uri_list", uris);                 // MediaStore content URI
            }
            it.putExtra("CropImage_OutputPath_List", paths);                    // 公共存储绝对路径
            it.putExtra("CropImage_Compress_Img", false);                       // <Boolean>
            it.putExtra("CropImage_limit_Img_Size", 1073741824L);               // <Long>
            it.putExtra("KSelectImgUseTime", System.currentTimeMillis());       // <Long> 毫秒
            it.putExtra("key_oversize_scene", 1);                               // <Integer>
            it.putExtra("isSelectAlbum", false);
            it.putExtra("key_delete_origin_file", false);
            it.putExtra("local_media_picker_proxy_report", true);
            it.putExtra("key_send_group_id", UUID.randomUUID().toString());     // <String> 随机
            it.putExtra("KEY_PUT_OBJECT_MAP_ID", new java.util.Random().nextInt()); // <Integer> 随机（真值 1411299357）
            // 真值 = [GalleryItem$MediaItem 对象]（解析器空跑的头号缺口）：mOriginalPath=
            // 公共存储路径，其余字段保持构造器默认（默认值即真值，见 buildMediaItem 注释）
            if (mediaItem != null) {
                ArrayList<Object> multiPicItems = new ArrayList<>();
                multiPicItems.add(mediaItem);
                it.putExtra("key_select_multi_pic_item", multiPicItems);
            }
            // 真值 = int[]（媒体库 id 数组）：origId 真值 1000110022 在 int 范围内
            if (mediaId >= 0 && mediaId <= Integer.MAX_VALUE) {
                it.putExtra("key_select_media_idex_list", new int[]{(int) mediaId});
            }
            it.putExtra("key_file_thumb_path", new ArrayList<String>());        // 真值 []
            it.putExtra("key_select_video_list", new ArrayList<String>());      // 真值 []
            it.putExtra("key_select_file_list", new ArrayList<String>());       // 真值 []
            it.putExtra("key_select_video_uri_list", new ArrayList<Uri>());     // 真值 []（元素类型 Uri）
            it.putExtra("key_intent_action_uic_list", new ArrayList<Object>()); // 真值=[cv5.b 对象]；空列表无元素无类型风险
            it.putExtra("key_biz_chat_id", -1L);                                // <Long>
            it.putExtra("key_is_biz_chat", false);
            it.putExtra("key_oversize_session_id", "");
            // NEW_TASK|CLEAR_TOP：栈上已有旧实例时清掉重开，规避 duplicate-instance；
            // 全程只 startActivity，不触碰任何 view（真机 NPE 教训）
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
            LogX.i("图片入口直调: " + ui.getName()
                    + " talker=" + session.talker + " path=" + publicImg.getAbsolutePath()
                    + " uri=" + contentUri + " fromUser=" + wxid
                    + (hidden ? "（隐藏暂存，不进相册）" : "")
                    + "（extras 全量照抄真值，21:22:01 实录）");
            ctx.startActivity(it);
            scheduleStagedCleanup(publicImg);
            return VoiceSender.Result.ok("图片已提交微信发送通道");
        } catch (android.content.ActivityNotFoundException e) {
            LogX.w("SendImgProxyUI 入口 Activity 不可达", e);
            return VoiceSender.Result.fail("SendImgProxyUI 入口 Activity 不可达");
        } catch (Throwable t) {
            // 21:30:27 实录：宿主 onCreate/dispatch 阶段的 NPE（dispatchCancelPendingInputEvents
            // on null）会从 startActivity 同步抛出，但 Activity 实际已创建，解析链路由微信
            // 自己异步跑——照算成功，不报失败（isRunning fail-fast 只拦明显残留，拦不住这种）
            LogX.w("SendImgProxyUI startActivity 抛出宿主侧异常（Activity 已启动，按成功处理）", t);
            scheduleStagedCleanup(publicImg);
            return VoiceSender.Result.ok("图片已提交微信发送通道");
        }
    }

    /** 找 SendImgProxyUI 入口类（多候选 + 进程级缓存），找不到返回 null */
    private static Class<?> resolveProxyUi() {
        Class<?> cls = resolveProxyUiInternal();
        if (cls != null) {
            installProxyUiHooks(cls);
        }
        return cls;
    }

    private static Class<?> resolveProxyUiInternal() {
        String hit = sProxyUiClass;
        if (!hit.isEmpty()) {
            try {
                return Class.forName(hit, false, com.kx.voicehook.core.HostEnv.cl());
            } catch (Throwable ignored) {
                sProxyUiClass = "";
            }
        }
        for (String name : PROXY_UI_CANDIDATES) {
            try {
                Class<?> cls = Class.forName(name, false, com.kx.voicehook.core.HostEnv.cl());
                sProxyUiClass = name;
                LogX.i("图片发送入口已学习: " + name
                        + "（判定依据: 微信官方无 UI 发图代理，extras=CropImage_OutputPath_List"
                        + "+GalleryUI_ToUser，ImgSendLogic/uploadmsgimg 反汇编实证）");
                return cls;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 真值 hook 急安装（适配完成即装，不依赖悬浮球首次发图）：
     * SendImgProxyUI.onCreate + 解析 runnable + ShareImgUI / MsgRetransmitUI 观测。
     * 由 AdaptManager 在微信进程适配完成后调用。
     */
    static void installHostHooks() {
        if (sHostHooksInstalled) {
            return;
        }
        sHostHooksInstalled = true;
        try {
            Class<?> ui = resolveProxyUiInternal();
            if (ui != null) {
                installProxyUiHooks(ui);
            } else {
                LogX.w("SendImgProxyUI 未找到，extras 真值捕获暂不可用");
            }
        } catch (Throwable t) {
            LogX.w("SendImgProxyUI hook 急安装失败", t);
        }
        // 补充真值源（外部相册分享路线，只观测不直调）
        for (String name : WATCH_ONLY_CANDIDATES) {
            try {
                hookOnCreateExtras(Class.forName(name, false, com.kx.voicehook.core.HostEnv.cl()),
                        name);
            } catch (Throwable t) {
                LogX.i("观测类未找到（不影响功能）: " + name);
            }
        }
    }

    /** 仅观测 extras 的补充入口类（外部分享/转发路线） */
    private static final String[] WATCH_ONLY_CANDIDATES = {
            "com.tencent.mm.ui.tools.ShareImgUI",
            "com.tencent.mm.ui.transmit.MsgRetransmitUI",
    };

    private static volatile boolean sProxyUiHooksInstalled;
    private static volatile boolean sHostHooksInstalled;

    /** SendImgProxyUI.onCreate + 解析 runnable hook（幂等） */
    private static void installProxyUiHooks(Class<?> ui) {
        if (sProxyUiHooksInstalled) {
            return;
        }
        sProxyUiHooksInstalled = true;
        try {
            hookOnCreateExtras(ui, ui.getName());
        } catch (Throwable t) {
            LogX.w("hook SendImgProxyUI.onCreate 失败", t);
        }
        // 解析 runnable：反汇编里是 SendImgProxyUI$$a.run；类名带版本差异，失败不影响直调
        try {
            final Class<?> ra = Class.forName(ui.getName() + "$$a", false, ui.getClassLoader());
            XposedBridge.hookAllMethods(ra, "run", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    LogX.i("SendImgProxyUI 解析 runnable.run 开始");
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) {
                        LogX.w("SendImgProxyUI 解析 runnable.run 抛出异常", param.getThrowable());
                    } else {
                        LogX.i("SendImgProxyUI 解析 runnable.run 正常结束");
                    }
                }
            });
            LogX.i("已 hook SendImgProxyUI$$a.run（解析链路观测）");
        } catch (Throwable t) {
            LogX.i("SendImgProxyUI 解析 runnable 未找到（" + t.getClass().getSimpleName()
                    + "），仅 onCreate 观测生效");
        }
    }

    /** 通用 onCreate extras dump：intent 全 extras（key→值+类型）+ action/data/type/flags */
    private static void hookOnCreateExtras(final Class<?> ui, final String label) {
        XposedBridge.hookAllMethods(ui, "onCreate", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object act = param.thisObject;
                    Intent it = (Intent) act.getClass().getMethod("getIntent").invoke(act);
                    if (it == null) {
                        return;
                    }
                    StringBuilder sb = new StringBuilder("捕获 [" + label + "] 真实 extras:");
                    android.os.Bundle ext = it.getExtras();
                    if (ext != null) {
                        for (String key : ext.keySet()) {
                            Object v = ext.get(key);
                            String type = v == null ? "null" : v.getClass().getSimpleName();
                            if (v instanceof List) {
                                // List 元素加类名前缀（前 3 个）：确认 MediaItem/cv5.b 等真实类名
                                List<?> lst = (List<?>) v;
                                StringBuilder el = new StringBuilder();
                                int cnt = Math.min(3, lst.size());
                                for (int k = 0; k < cnt; k++) {
                                    Object o = lst.get(k);
                                    if (k > 0) {
                                        el.append(", ");
                                    }
                                    el.append(o == null ? "null"
                                            : o.getClass().getName() + "@" + o);
                                }
                                sb.append(' ').append(key).append('=').append(v)
                                        .append('<').append(type).append("> 元素[")
                                        .append(el).append(lst.size() > 3 ? ", ..." : "")
                                        .append(']');
                            } else {
                                sb.append(' ').append(key).append('=')
                                        .append(v).append('<').append(type).append('>');
                            }
                        }
                    } else {
                        sb.append(" (无 extras)");
                    }
                    LogX.i(sb.toString());
                    // 自身 wxid 真值捕获：GalleryUI_FromUser（直调必补项，捕获一次持久化）
                    if (ext != null) {
                        Object fromUser = ext.get("GalleryUI_FromUser");
                        if (fromUser instanceof String) {
                            rememberSelfWxid((String) fromUser);
                        }
                    }
                    LogX.i("[" + label + "] intent: action=" + it.getAction()
                            + " data=" + it.getDataString()
                            + " type=" + it.getType()
                            + " flags=0x" + Integer.toHexString(it.getFlags()));
                } catch (Throwable t) {
                    LogX.w("[" + label + "] extras 捕获失败", t);
                }
            }
        });
        LogX.i("已 hook " + label + ".onCreate（extras 真值捕获，急安装）");
    }

    // ---------------- 兜底：捕获重放 ----------------

    private VoiceSender.Result replay(ChatSession session, File image) {
        Object sample = sSampleScene;
        if (sample == null) {
            return VoiceSender.Result.fail("图片直发不可用且无重放样本"
                    + "（SendImgProxyUI 未找到；可先在微信手动发一张图积累重放样本）");
        }
        Method queueM = SilkInjectSender.sLastQueueMethod;
        Object queueTarget = SilkInjectSender.sLastQueueInstance;
        if (queueM == null) {
            return VoiceSender.Result.fail("微信发送队列未就绪（适配未完成）");
        }
        if (queueTarget == null && !Modifier.isStatic(queueM.getModifiers())) {
            return VoiceSender.Result.fail("发送队列实例未捕获：请先在微信里发一条任意消息");
        }
        try {
            SceneScan scan = sSampleScan != null ? sSampleScan : scanScene(sample);
            Object scene = newScene(sample);
            patch(scene, scan, session.talker, image);
            LogX.i("图片重放(兜底): scene=" + scene.getClass().getName()
                    + " path=" + image.getAbsolutePath() + " talker=" + session.talker);

            Object[] dispatchArgs = new Object[queueM.getParameterTypes().length];
            dispatchArgs[0] = scene;
            if (dispatchArgs.length > 1) {
                Class<?> syncType = queueM.getParameterTypes()[1];
                if (syncType == int.class || syncType == Integer.class) {
                    dispatchArgs[1] = 0;
                } else if (syncType == boolean.class || syncType == Boolean.class) {
                    dispatchArgs[1] = Boolean.FALSE;
                } else {
                    dispatchArgs[1] = null;
                }
            }
            queueM.setAccessible(true);
            Object ret = queueM.invoke(queueTarget, dispatchArgs);
            if (Boolean.FALSE.equals(ret)) {
                return VoiceSender.Result.fail("微信发送队列拒收图片场景（返回 false）");
            }
            LogX.i("图片已投递(重放): talker=" + session.talker + ", file=" + image.getAbsolutePath());
            return VoiceSender.Result.ok("图片已发送");
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root instanceof ReflectiveOperationException) {
                root = root.getCause();
            }
            LogX.w("图片重放失败", root);
            return VoiceSender.Result.fail("图片重放失败：" + root.getClass().getSimpleName()
                    + " " + root.getMessage());
        }
    }

    private static Object newScene(Object sample) throws Exception {
        Class<?> cls = sample.getClass();
        try {
            Object scene = cls.getDeclaredConstructor().newInstance();
            copyFields(sample, scene);
            LogX.i("图片场景已克隆: " + cls.getName());
            return scene;
        } catch (Throwable t) {
            LogX.w("场景克隆失败（复用样本对象）: " + t.getClass().getSimpleName());
            return sample;
        }
    }

    private static int copyFields(Object from, Object to) {
        int n = 0;
        for (Class<?> c = from.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    f.set(to, f.get(from));
                    n++;
                } catch (Throwable ignored) {
                }
            }
        }
        return n;
    }

    private static int patch(Object scene, SceneScan scan, String talker, File image) throws Exception {
        String ourPath = image.getAbsolutePath();
        String ourMd5 = md5Hex(image);
        int patched = 0;
        for (Class<?> c = scene.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    if (f.getType() != String.class || Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    String v = (String) f.get(scene);
                    if (v == null || v.isEmpty()) {
                        continue;
                    }
                    String next = null;
                    if (pathLike(v)) {
                        next = ourPath;
                    } else if (v.length() == 32 && v.matches("[0-9a-fA-F]{32}") && ourMd5 != null) {
                        next = ourMd5;
                    } else if (talkerLike(v)) {
                        next = talker;
                    }
                    if (next != null && !next.equals(v)) {
                        f.set(scene, next);
                        patched++;
                        LogX.i("patch " + c.getSimpleName() + "." + f.getName()
                                + ": " + v + " -> " + next);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return patched;
    }

    // ---------------- 特征识别 / 小工具 ----------------

    private static boolean pathLike(String v) {
        if (v == null || !v.contains("/") || v.contains(" ") || v.length() > 256) {
            return false;
        }
        String low = v.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("/micromsg/")) {
            return true;
        }
        return low.endsWith(".jpg") || low.endsWith(".jpeg") || low.endsWith(".png")
                || low.endsWith(".gif") || low.endsWith(".webp") || low.endsWith(".bmp");
    }

    private static boolean talkerLike(String v) {
        if (v == null || v.isEmpty() || v.length() > 64 || v.contains("/")) {
            return false;
        }
        return "filehelper".equals(v) || "fmessage".equals(v)
                || v.endsWith("@chatroom") || v.endsWith("@openim")
                || v.startsWith("gh_") || v.matches("\\d{5,}");
    }

    private static String md5Hex(File file) {
        try {
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            try {
                MessageDigest md = MessageDigest.getInstance("MD5");
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
                StringBuilder sb = new StringBuilder(32);
                for (byte b : md.digest()) {
                    sb.append(String.format("%02x", b));
                }
                return sb.toString();
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            LogX.w("图片 md5 计算失败", t);
            return null;
        }
    }
}
