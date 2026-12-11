package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.audio.SilkUtil;
import com.kx.voicehook.core.AppConfig;
import com.kx.voicehook.core.ChatSession;
import com.kx.voicehook.core.HostEnv;
import com.kx.voicehook.core.JsonUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * QQ NT silk_inject 直发通道（QQ 9.3.25 / vc15220 实测，QAuxiliary 同款路线）。
 *
 * <p><b>主路线（QAuxiliary 实证，QQ≥9.0.8）</b>：
 * <ol>
 *   <li>{@code QRoute.api(IRelationNTUinAndUidApi).getUidFromUin(uin)} → uid；</li>
 *   <li>{@code new Contact(chatType=1, uid, "")} 凭空构造（不依赖捕获）；</li>
 *   <li>{@code QRoute.api(IMsgUtilApi).createPttElement(silkPath, duration, waves)}
 *       构建语音元素（kernel 自己读文件算 md5 并上传）；</li>
 *   <li>{@code QRoute.api(IMsgService).sendMsg(contact, list, callbackProxy)} 直发。</li>
 * </ol>
 *
 * <p><b>兜底链</b>：getUidFromUin 返回空 → 复用捕获的 Contact（hook sendMsg 抓的）；
 * createPttElement 失败 → NapCat 式手工构造 PttElement（filePath/md5/fileSize 全字段）。
 * IOperateCallback 用动态代理，结果码打日志。
 *
 * <p><b>时长单位</b>：QAux 传毫秒成功（权重最高，默认 ms），NapCat 传秒成功——两说矛盾，
 * 做成配置 {@code durationUnit: "ms"|"sec"}；同时 hook {@code PttElement.setDuration}
 * 打 QQ 自己写入的真值，用户手发一条语音即定案。
 */
public final class QqSilkInjectSender implements VoiceSender {

    private final AppConfig app;
    private final JSONObject nt;
    private String initError;

    // ---------------- 捕获状态（全 QQ 进程共享） ----------------

    /** 捕获到的 MsgServiceImpl 实例（或 kernel 侧 CppProxy，看 prefer 配置） */
    private static volatile Object sServiceInstance;
    /** CppProxy.sendMsg 第一个 long 参数（序列号），kernel 兜底调用时复用 */
    private static volatile long sKernelSeq;
    private static volatile boolean sHooked;

    /** 捕获的 Contact：key = chatType|peerUid */
    private static final LinkedHashMap<String, CapturedContact> sContacts =
            new LinkedHashMap<String, CapturedContact>(16, 0.75f, false);

    /**
     * 模块自身 sendMsg 调用标记：发送前 set(true)、finally 里还原 false。
     * hookSendMsg 里看到标记就跳过捕获——否则模块用 uin 直构的 Contact
     * 会把自己缓存进去，把真实 Contact 的位置占掉（chatType/peerUid 全是猜的值）。
     */
    private static final ThreadLocal<Boolean> sSelfSend = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    /** kernel sendMsg 回调结果（等待回调后再判定成功/失败） */
    static final class CallResult {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        volatile int code = Integer.MIN_VALUE;
        volatile String msg = "";
    }

    private static final class CapturedContact {
        final Object contact;
        final int chatType;
        final String peerUid;
        final String guildId;
        final String dump;

        CapturedContact(Object contact, int chatType, String peerUid, String guildId, String dump) {
            this.contact = contact;
            this.chatType = chatType;
            this.peerUid = peerUid;
            this.guildId = guildId;
            this.dump = dump;
        }
    }

    /** 捕获到的最近一条真实 PttElement 字段快照（用户手动发语音时记录） */
    private static volatile String sLastPttDump;

    public QqSilkInjectSender(AppConfig app) {
        this.app = app;
        this.nt = app == null || app.send.nt == null ? new JSONObject() : app.send.nt;
    }

    /** 初始化失败原因（null = 就绪）。SenderFactory 用它决定要不要回退。 */
    public String initError() {
        return initError;
    }

    public synchronized void init() {
        if (initError != null) {
            return;
        }
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> contactCls = classOf(cl, "contactClass",
                    "com.tencent.qqnt.kernelpublic.nativeinterface.Contact");
            if (contactCls == null) {
                initError = "Contact 类未找到（com.tencent.qqnt.kernelpublic.nativeinterface.Contact）";
                return;
            }
            // Contact 真值持久化恢复：QQ 重启后无需重新手发消息
            loadPersistedContacts(contactCls);
            // 工厂方法实参真值观测（用户手动发图时抓 createPicElement 实参）
            hookCreateFactories(cl);
            // QAuxiliary 主路线类核查（缺一个不致命——uid 转换失败会走捕获兜底，
            // createPttElement 失败走 NapCat 手工构造，只影响路线选择）
            Class<?> qrouteCls = classOf(cl, "qrouteClass",
                    "com.tencent.mobileqq.qroute.QRoute");
            Class<?> relationCls = classOf(cl, "relationApiClass",
                    "com.tencent.relation.common.api.IRelationNTUinAndUidApi");
            Class<?> msgUtilCls = classOf(cl, "msgUtilApiClass",
                    "com.tencent.qqnt.msg.api.IMsgUtilApi");
            Class<?> msgApiCls = classOf(cl, "msgServiceApiClass",
                    "com.tencent.qqnt.msg.api.IMsgService");
            Class<?> pttCls = classOf(cl, "pttClass",
                    "com.tencent.qqnt.kernel.nativeinterface.PttElement");
            boolean qauxReady = qrouteCls != null && relationCls != null
                    && msgUtilCls != null && msgApiCls != null;
            if (!qauxReady) {
                LogX.w("QAuxiliary 路线类不齐（将依赖捕获/NapCat 兜底）: qroute=" + qrouteCls
                        + " relation=" + relationCls + " msgUtil=" + msgUtilCls
                        + " msgService=" + msgApiCls);
            }
            if (!sHooked) {
                sHooked = true;
                // sendMsg 捕获：Contact 样本诊断 + 服务实例兜底
                Class<?> msgServiceCls = classOf(cl, "msgServiceClass",
                        "com.tencent.qqnt.msg.api.impl.MsgServiceImpl");
                Class<?> kernelCls = classOf(cl, "kernelClass",
                        "com.tencent.qqnt.kernel.nativeinterface.IKernelMsgService$CppProxy");
                if (msgServiceCls != null) {
                    hookSendMsg(msgServiceCls, "MsgServiceImpl", 0);
                }
                if (kernelCls != null) {
                    hookSendMsg(kernelCls, "IKernelMsgService$CppProxy", 1);
                }
                // PttElement.setDuration 真值捕获：用户手动发一条语音，duration 单位即定案
                if (pttCls != null) {
                    hookPttSetDuration(pttCls);
                }
            }
            LogX.i("QQ NT 直发通道就绪: 主路线=QRoute(QAuxiliary 同款 getUidFromUin+createPttElement)"
                    + " qauxReady=" + qauxReady
                    + " | 兜底=捕获 Contact(" + sContacts.size() + " 个)/NapCat 手工构造"
                    + " | durationUnit=" + JsonUtil.str(nt, "durationUnit", "ms"));
        } catch (Throwable t) {
            initError = "QQ NT 直发初始化失败: " + t;
            LogX.w("QQ NT 直发初始化失败", t);
        }
    }

    /**
     * hook PttElement.setDuration(int)：两个开源项目对时长单位说法矛盾
     * （QAux 传毫秒成功 / NapCat 传秒成功），用户手动发一条真实语音后这里打出
     * QQ 自己写入的真值 —— 60s 录音 setDuration=60 则是秒、=60000 则是毫秒。
     */
    private void hookPttSetDuration(Class<?> pttCls) {
        try {
            XposedBridge.hookAllMethods(pttCls, "setDuration", new XC_MethodHook() {
                private int logged;

                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length == 0
                            || !(param.args[0] instanceof Integer)) {
                        return;
                    }
                    int v = (Integer) param.args[0];
                    if (logged++ < 10) {   // 前几次都打，之后节流
                        LogX.i("诊断 PttElement.setDuration 真值=" + v
                                + "（宿主自己写入，时长单位定案依据：60s 录音=60 则秒、"
                                + "=60000 则毫秒；对照配置 apps.qq.send.nt.durationUnit）");
                    }
                }
            });
            LogX.i("已 hook PttElement.setDuration（时长单位真值捕获）");
        } catch (Throwable t) {
            LogX.w("hook PttElement.setDuration 失败", t);
        }
    }

    private static void report(Stage stage, String name, int percent, String detail) {
        if (stage != null) {
            stage.on(name, Math.max(0, Math.min(100, percent)), detail);
        }
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs) {
        return send(session, sourceAudio, silkFile, durationMs, null);
    }

    @Override
    public Result send(ChatSession session, File sourceAudio, File silkFile, int durationMs,
                       Stage stage) {
        if (session == null || !session.isReady()) {
            return Result.fail("当前会话未识别（talker 为空）");
        }
        if (silkFile == null || !silkFile.isFile() || silkFile.length() <= 0) {
            return Result.fail("SILK 文件不存在或为空");
        }
        try {
            return doSend(session, silkFile, durationMs, stage);
        } catch (Throwable t) {
            LogX.w("QQ NT 直发失败", t);
            return Result.fail(t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    // ---------------- 发送 ----------------

    /**
     * QQ 图片 / 文件直发（NapCat 配方，与语音同一条 sendMsg 链）。
     *
     * <p>NapCat 实证：NT kernel 的 sendMsg 接受 PicElement / FileElement，
     * 本地路径直接给 sourcePath / filePath，kernel 自己读文件、算 md5、上传。
     * 图片要填宽高和 picType（1000 jpg / 1001 png / 2000 gif / 1002 webp / 1005 bmp），
     * 文件只要 fileName + filePath + fileSize。-elementType PIC=2 / FILE=3（PTT=4）。
     *
     * @param image true=发图片（PicElement），false=发文件（FileElement）
     */
    public VoiceSender.Result sendMedia(ChatSession session, File file, boolean image, Stage stage) {
        if (session == null || !session.isReady()) {
            return VoiceSender.Result.fail("当前会话未识别（talker 为空）");
        }
        if (file == null || !file.isFile() || file.length() <= 0) {
            return VoiceSender.Result.fail(image ? "图片文件不存在" : "文件不存在或为空");
        }
        String what = image ? "图片" : "文件";
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> callbackCls = classOf(cl, "callbackClass",
                    "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback");
            Class<?> contactCls = classOf(cl, "contactClass",
                    "com.tencent.qqnt.kernelpublic.nativeinterface.Contact");
            if (callbackCls == null || contactCls == null) {
                return VoiceSender.Result.fail("NT 消息类未找到: contact=" + contactCls
                        + " callback=" + callbackCls);
            }

            String talker = session.talker;
            report(stage, "定位会话 Contact", 15, talker);
            String guildId = JsonUtil.str(nt, "guildId", "");
            String uid = qrouteUid(cl, talker);
            // chatType 推断与 doSend 同款：uid 命中 → 好友 1；uid 空 → 群聊兜底 2
            // （getUidFromUin/getFriendUidFromUin 只映射好友，群聊没有 uid）
            int chatType = session.chatType > 0 ? session.chatType
                    : (uid != null && !uid.isEmpty()
                            ? JsonUtil.intVal(nt, "chatType", 1)
                            : JsonUtil.intVal(nt, "chatType", 2));
            // 优先复用捕获的真实 Contact（用户在本会话手发过任何消息即有，chatType/peerUid 全真值），
            // uin 直构只作兜底。真值实证：u_ 开头 uid 的好友会话 chatType=1（默认兜底也用 1，别猜 2）
            CapturedContact hit = findContact(talker);
            if (hit == null && uid != null && !uid.isEmpty() && !uid.equals(talker)) {
                hit = findContact(uid);   // peerUid 是 uid 形态时按转换结果再匹配一次
            }
            Object contact;
            String peerDesc;
            if (hit != null) {
                contact = hit.contact;
                peerDesc = "捕获复用 chatType=" + hit.chatType + " peerUid=" + hit.peerUid;
            } else {
                String peerId = (uid != null && !uid.isEmpty()) ? uid : talker;
                try {
                    contact = contactCls.getConstructor(int.class, String.class, String.class)
                            .newInstance(chatType, peerId, guildId);
                    peerDesc = "chatType=" + chatType + " peerUid=" + peerId
                            + (peerId.equals(talker) ? "（uin 直构）" : "（uin→uid）");
                } catch (Throwable ctorErr) {
                    return VoiceSender.Result.fail("Contact 构造失败且未捕获目标会话"
                            + "（请在 QQ 里打开与 " + talker + " 的会话发一条消息后重试）：" + ctorErr);
                }
            }

            report(stage, image ? "构建图片元素" : "构建文件元素", 35,
                    (file.length() / 1024) + " KB");
            String picMd5 = null;
            if (image) {
                // 真值对照修复（用户手动发图 ground truth）：
                // sourcePath 必须落在 kernel 的 rich media 发送缓存约定目录，且文件名按
                // "_<md5小写>_<时间戳>_<原名>" 仿造 —— 原 cache 根目录被 kernel 拒收的头号嫌疑
                picMd5 = md5Hex(file);
                file = stageRichMediaCache(session.activity, file, picMd5);
            }
            Object element;
            if (image) {
                // 工厂路线（与语音 createPttElement 同构）：IMsgUtilApi.createPicElement
                // 实参照抄 QQ 真值（8 参 createPicElement(path, true, 0, null, 300.0f, null,
                // false, null)，回退 3 参 (path, true, 0)——boolean 真值是 true）
                Object picObj = tryBuildPicViaFactory(cl, file, picMd5);
                element = null;
                if (picObj != null) {
                    try {
                        element = wrapAndPatchPic(cl, picObj, file, picMd5);
                    } catch (Throwable t) {
                        LogX.w("工厂产物补字段失败，退手工构造", t);
                    }
                }
                if (element == null) {
                    element = buildPicNapCat(cl, file, picMd5);   // 手工构造降级（保留）
                }
            } else {
                // 文件也走工厂路线（createFileElement(String path) -> MsgElement，静态枚举实证），
                // 失败退手工构造
                Object fileObj = tryBuildViaNamedFactory(cl, "createFileElement", file.getAbsolutePath());
                element = null;
                if (fileObj != null) {
                    try {
                        element = wrapAndPatchFile(cl, fileObj, file);
                    } catch (Throwable t) {
                        LogX.w("文件工厂产物补字段失败，退手工构造", t);
                    }
                }
                if (element == null) {
                    element = buildFileNapCat(cl, file);
                }
            }
            ArrayList<Object> elements = new ArrayList<>();
            elements.add(element);
            // 真值验收（21:21:43 实录）：QQ 自己 sendMsg 列表里放的是 MsgElement 包装类，
            // 绝不拆成裸 PicElement/FileElement——否则 kernel 拿不到 elementType，
            // rich media transfer failed。语音链路的裸 PttElement 能用是 kernel 的
            // PTT 兼容分支，图片/文件严格按真值走 MsgElement，这里打日志验收
            LogX.i("我们发送 elements[0] 类名: " + element.getClass().getName()
                    + "（真值应为 MsgElement）");

            // 回调等待：code!=0 要如实报失败（如 rich media transfer failed），不假成功
            CallResult cb = new CallResult();
            Object callback = newCallbackProxy(cl, callbackCls, cb);
            report(stage, "sendMsg 网络直发", 70, peerDesc);
            Method sendM = null;
            Object service = null;
            try {
                Class<?> msgApiCls = classOf(cl, "msgServiceApiClass",
                        "com.tencent.qqnt.msg.api.IMsgService");
                if (msgApiCls != null) {
                    service = qrouteApi(cl, msgApiCls);
                    if (service != null) {
                        sendM = findSendMethod(service.getClass());
                    }
                }
            } catch (Throwable t) {
                LogX.w("QRoute IMsgService 获取失败，回退捕获实例: " + t);
            }
            if (sendM == null) {
                service = sServiceInstance;
                if (service != null) {
                    sendM = findSendMethod(service.getClass());
                }
            }
            if (sendM == null) {
                return VoiceSender.Result.fail("sendMsg 入口不可用（QRoute 与捕获实例都失败）");
            }
            Class<?>[] pt = sendM.getParameterTypes();
            Object[] callArgs = new Object[pt.length];
            int contactIdx = 0;
            if (pt.length >= 4 && pt[0] == long.class) {
                callArgs[0] = sKernelSeq;
                contactIdx = 1;
            }
            callArgs[contactIdx] = contact;
            callArgs[contactIdx + 1] = elements;
            int cbIdx = pt.length - 1;
            if (pt[cbIdx - 1] == java.util.HashMap.class) {
                // attr 真值（21:21:43 实录）：{0=MsgAttributeInfo{attrType=0}, 7={attrType=7}}。
                // 第一轮按 lead 结论先传空 attr（低概率是失败原因）；若 MsgElement 修复后
                // 仍 code!=0，再反射构造 MsgAttributeInfo(attrType=0/7, 其余 null/0) 补上
                callArgs[cbIdx - 1] = new java.util.HashMap<Object, Object>();
            }
            callArgs[cbIdx] = callback;
            sendM.setAccessible(true);
            // 标记模块自身调用：hookSendMsg 跳过捕获，避免 uin 直构的 Contact 污染缓存
            sSelfSend.set(Boolean.TRUE);
            try {
                sendM.invoke(service, callArgs);
            } finally {
                sSelfSend.set(Boolean.FALSE);
            }
            report(stage, "等待 kernel 回调", 90, "");
            int cbTimeoutMs = JsonUtil.intVal(nt, "callbackTimeoutMs", 30000);
            boolean done;
            try {
                done = cb.latch.await(Math.max(1000, cbTimeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                done = false;
            }
            if (!done) {
                return VoiceSender.Result.fail("等待 kernel 回调超时（"
                        + Math.max(1000, cbTimeoutMs) + "ms），消息是否发出未知");
            }
            if (cb.code != 0) {
                LogX.w("QQ " + what + "直发被 kernel 拒绝: code=" + cb.code + " msg=" + cb.msg);
                return VoiceSender.Result.fail("QQ 直发失败: code=" + cb.code
                        + (cb.msg == null || cb.msg.isEmpty() ? "" : " " + cb.msg));
            }
            LogX.i(what + "已投递(QQ 直发): talker=" + talker + " [" + peerDesc + "]"
                    + " file=" + file.getAbsolutePath() + " 大小=" + file.length() + "B"
                    + " 回调 code=0");
            return VoiceSender.Result.ok(what + "已直发（kernel 受理）");
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable root = ite.getCause() != null ? ite.getCause() : ite;
            LogX.w("QQ sendMsg(" + what + ") 抛出异常", root);
            return VoiceSender.Result.fail("sendMsg 异常: " + root.getClass().getSimpleName()
                    + (root.getMessage() == null ? "" : ": " + root.getMessage()));
        } catch (Throwable t) {
            LogX.w("QQ NT " + what + "直发失败", t);
            return VoiceSender.Result.fail(t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    /**
     * NapCat createValidSendPicElement 同款 + 用户手动发图真值对照修复（ground truth diff）。
     * 真实 PicElement 关键形态（8.0.x 真机 dump）：
     * md5HexStr=小写；originImageMd5=同一 md5 的大写（我们原来漏了）；summary=null（不是 ""）；
     * isFlashPic/isInApplicationDataPath 显式 false；storeID=0/templateID=0；
     * thumbFileSize=0；fileBizId/invalidState/picElemExtraType/picSubSubType/progress/
     * transferStatus=null（不设即 null）。
     * fileName/sourcePath 由 sendMedia 预先 staged 到 rich_media_send_cache（见 stageRichMediaCache）。
     */
    private Object buildPicNapCat(ClassLoader cl, File image, String md5) throws Exception {
        Class<?> picCls = classOf(cl, "picClass",
                "com.tencent.qqnt.kernel.nativeinterface.PicElement");
        Class<?> elementCls = classOf(cl, "msgElementClass",
                "com.tencent.qqnt.kernel.nativeinterface.MsgElement");
        if (picCls == null || elementCls == null) {
            throw new IllegalStateException("pic/element 类未找到: " + picCls + "/" + elementCls);
        }
        if (md5 == null || md5.isEmpty()) {
            md5 = md5Hex(image);
        }
        if (md5 == null || md5.isEmpty()) {
            LogX.w("图片 md5 计算失败，置空（kernel 会按 sourcePath 重算）: " + image.getAbsolutePath());
            md5 = "";
        }
        Object pic = picCls.getDeclaredConstructor().newInstance();
        fillPicFields(pic, image, md5);
        LogX.i("诊断 PicElement(手工构造): " + dumpObject(pic, "PicElement"));
        Object element = elementCls.getDeclaredConstructor().newInstance();
        setInt(element, "setElementType", 2);   // NapCat ElementType.PIC
        setObj(element, "setPicElement", pic);
        return element;
    }

    /**
     * PicElement 公开字段填充（真值对照后的最终形态）。
     * 手工构造与工厂路线共用：工厂产物也用它把已知真值字段补齐。
     */
    private void fillPicFields(Object pic, File image, String md5) throws Exception {
        setString(pic, "setMd5HexStr", md5);                       // 小写（真值）
        setString(pic, "setOriginImageMd5", md5.toUpperCase(java.util.Locale.ROOT));  // 大写（真值）
        setSizeValue(pic, "setFileSize", image.length());
        int[] wh = imageSize(image);
        setInt(pic, "setPicWidth", wh[0]);
        setInt(pic, "setPicHeight", wh[1]);
        setString(pic, "setFileName", image.getName());
        setString(pic, "setSourcePath", image.getAbsolutePath());
        setBool(pic, "setOriginal", true);
        if (!setNumberFlexible(pic, "setPicType", picTypeOf(image.getName()))) {
            LogX.w("PicElement.picType 设置失败（setter 全部重载 + 字段直写都不行），按原样发送");
        }
        trySetInt(pic, "setPicSubType", 0);
        trySetInt(pic, "setStoreID", 0);
        trySetInt(pic, "setTemplateID", 0);
        trySetBool(pic, "setIsFlashPic", false);                   // 真值显式 false（软设置）
        trySetBool(pic, "setIsInApplicationDataPath", false);      // 真值显式 false（软设置）
        trySetString(pic, "setFileUuid", "");
        trySetString(pic, "setFileSubId", "");
        trySetSizeValue(pic, "setThumbFileSize", 0L);
        trySetString(pic, "setSummary", null);                     // 真值是 null，不是 ""
    }

    // ---------------- 工厂路线（与语音 createPttElement 同构） ----------------

    private static volatile boolean sCreateMethodsDumped;

    /** 按名字找 IMsgUtilApi 上「单 String 参数」的工厂方法直接调用（createFileElement 实证） */
    private Object tryBuildViaNamedFactory(ClassLoader cl, String name, String path) {
        try {
            Class<?> api = classOf(cl, "msgUtilApiClass",
                    "com.tencent.qqnt.msg.api.IMsgUtilApi");
            Object impl = qrouteApi(cl, api);
            if (impl == null) {
                return null;
            }
            for (Method m : api.getMethods()) {
                if (!name.equals(m.getName()) || m.getParameterTypes().length != 1
                        || m.getParameterTypes()[0] != String.class) {
                    continue;
                }
                m.setAccessible(true);
                Object ret = m.invoke(impl, path);
                LogX.i("工厂 " + name + "(String) 调用成功, ret="
                        + (ret == null ? "null" : ret.getClass().getName()));
                return ret;
            }
            LogX.i("IMsgUtilApi 未找到 " + name + "(String) 单参工厂");
            return null;
        } catch (Throwable t) {
            LogX.w("工厂 " + name + " 调用失败", t);
            return null;
        }
    }

    /** 文件工厂产物（MsgElement）内部 FileElement 补 fileName/filePath/fileSize 真值 */
    private Object wrapAndPatchFile(ClassLoader cl, Object factoryRet, File file) throws Exception {
        if (factoryRet == null) {
            return null;
        }
        Object fe = null;
        try {
            fe = factoryRet.getClass().getMethod("getFileElement").invoke(factoryRet);
        } catch (Throwable ignored) {
        }
        if (fe == null) {
            LogX.w("文件工厂返回缺 FileElement: " + factoryRet.getClass().getName());
            return null;
        }
        setString(fe, "setFileName", file.getName());
        setString(fe, "setFilePath", file.getAbsolutePath());
        setSizeValue(fe, "setFileSize", file.length());
        trySetString(fe, "setFolderId", "");
        trySetString(fe, "setFileMd5", md5Hex(file));
        LogX.i("诊断 FileElement(工厂路线): " + dumpObject(fe, "FileElement"));
        return factoryRet;
    }

    /**
     * 工厂路线：QQ 自己调的是 8 参工厂 {@code createPicElement(path, true, 0, null,
     * 300.0f, null, false, Function1)}（21:21:43 工厂观测真值）。
     * 调用顺序：① 8 参精确实参照抄真值（[1]boolean=true、[4]float=300.0f、[7]Function1=null）；
     * ② 3 参 (path, true, 0)——boolean 真值是 true；③ 其余 create*Pic* 通用盲调兜底。
     * 工厂内部完成 kernel 侧登记，返回 MsgElement 直接进 elements（不拆包），
     * 内部 PicElement 再由 {@link #wrapAndPatchPic} 补真值字段。
     */
    private Object tryBuildPicViaFactory(ClassLoader cl, File image, String md5) {
        try {
            Class<?> api = classOf(cl, "msgUtilApiClass",
                    "com.tencent.qqnt.msg.api.IMsgUtilApi");
            Object impl = qrouteApi(cl, api);
            if (impl == null) {
                LogX.w("工厂路线: IMsgUtilApi 实例获取失败");
                return null;
            }
            if (!sCreateMethodsDumped) {
                sCreateMethodsDumped = true;
                dumpCreateMethods(api);
            }
            String path = image.getAbsolutePath();
            // ① 8 参精确实参（真值：boolean=true、float=300.0f、尾参 Function1=null）
            for (Method m : api.getMethods()) {
                if (!"createPicElement".equals(m.getName())) {
                    continue;
                }
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 8 && ps[0] == String.class && ps[1] == boolean.class
                        && ps[4] == float.class) {
                    try {
                        m.setAccessible(true);
                        Object ret = m.invoke(impl, path, Boolean.TRUE, 0, null,
                                300.0f, null, Boolean.FALSE, null);
                        LogX.i("工厂 createPicElement(8参真值实参) 调用成功, ret="
                                + (ret == null ? "null" : ret.getClass().getName()));
                        return ret;
                    } catch (Throwable t) {
                        LogX.w("工厂 createPicElement(8参) 精确调用失败: " + t);
                    }
                }
            }
            // ② 3 参 (path, true, 0)：boolean 真值是 true（不是 false）
            for (Method m : api.getMethods()) {
                if (!"createPicElement".equals(m.getName())) {
                    continue;
                }
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && ps[0] == String.class && ps[1] == boolean.class
                        && ps[2] == int.class) {
                    try {
                        m.setAccessible(true);
                        Object ret = m.invoke(impl, path, Boolean.TRUE, 0);
                        LogX.i("工厂 createPicElement(3参 path,true,0) 调用成功, ret="
                                + (ret == null ? "null" : ret.getClass().getName()));
                        return ret;
                    } catch (Throwable t) {
                        LogX.w("工厂 createPicElement(3参) 调用失败: " + t);
                    }
                }
            }
            // ③ 其余 create*Pic* 变体通用盲调兜底（基本类型按真值语义：boolean=true）
            String[] strings = {path, image.getName(),
                    md5 == null ? "" : md5, ""};
            for (Method m : api.getMethods()) {
                String n = m.getName();
                if (!n.startsWith("create") || !n.toLowerCase(java.util.Locale.ROOT).contains("pic")
                        || "createPicElement".equals(n)) {
                    continue;
                }
                Class<?>[] ps = m.getParameterTypes();
                Object[] args = new Object[ps.length];
                int strIdx = 0;
                boolean ok = true;
                for (int i = 0; i < ps.length; i++) {
                    Class<?> p = ps[i];
                    if (p == String.class) {
                        args[i] = strIdx < strings.length ? strings[strIdx++] : "";
                    } else if (p == int.class || p == Integer.class) {
                        args[i] = 0;
                    } else if (p == long.class || p == Long.class) {
                        args[i] = 0L;
                    } else if (p == boolean.class || p == Boolean.class) {
                        args[i] = Boolean.TRUE;   // 真值：QQ 自己传 true
                    } else if (p == float.class || p == Float.class) {
                        args[i] = 300.0f;
                    } else if (p == ArrayList.class || p == List.class) {
                        args[i] = new ArrayList<>();
                    } else if (p == java.util.HashMap.class || p == java.util.Map.class) {
                        args[i] = new java.util.HashMap<>();
                    } else {
                        ok = false;
                        break;
                    }
                }
                if (!ok) {
                    LogX.i("工厂 " + n + " 含未知类型参数（"
                            + java.util.Arrays.toString(ps) + "），跳过盲调");
                    continue;
                }
                try {
                    m.setAccessible(true);
                    Object ret = m.invoke(impl, args);
                    LogX.i("工厂 " + n + java.util.Arrays.toString(ps)
                            + " 调用成功, ret=" + (ret == null ? "null" : ret.getClass().getName()));
                    return ret;
                } catch (Throwable t) {
                    LogX.i("工厂 " + n + " 盲调失败: " + t);
                }
            }
            LogX.i("IMsgUtilApi 无可用的 createPicElement 工厂，走手工构造");
            return null;
        } catch (Throwable t) {
            LogX.w("工厂路线异常", t);
            return null;
        }
    }

    /** 枚举并打印 IMsgUtilApi 全部 create*Element 方法签名（人工核对用，进程一次） */
    private static void dumpCreateMethods(Class<?> api) {
        try {
            StringBuilder sb = new StringBuilder("IMsgUtilApi 工厂方法清单:");
            for (Method m : api.getMethods()) {
                String n = m.getName();
                if (n.startsWith("create")) {
                    sb.append("\n  ").append(n).append(java.util.Arrays.toString(m.getParameterTypes()))
                            .append(" -> ").append(m.getReturnType().getSimpleName());
                }
            }
            LogX.i(sb.toString());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 工厂产物补真值字段。返回值<b>必为 MsgElement 包装</b>（真值：sendMsg 列表元素类名
     * = MsgElement，绝不把裸 PicElement 放进 elements）：
     * 工厂返回 MsgElement → 原样保留，取出内部 PicElement 补字段；
     * 工厂返回裸 PicElement（理论兜底）→ 包进新 MsgElement(elementType=2)。
     */
    private Object wrapAndPatchPic(ClassLoader cl, Object factoryRet, File image, String md5)
            throws Exception {
        if (factoryRet == null) {
            return null;
        }
        Class<?> picCls = classOf(cl, "picClass",
                "com.tencent.qqnt.kernel.nativeinterface.PicElement");
        Class<?> elementCls = classOf(cl, "msgElementClass",
                "com.tencent.qqnt.kernel.nativeinterface.MsgElement");
        if (picCls == null || elementCls == null) {
            throw new IllegalStateException("pic/element 类未找到");
        }
        if (md5 == null || md5.isEmpty()) {
            md5 = md5Hex(image);
        }
        Object pic;
        Object element;
        if (picCls.isInstance(factoryRet)) {
            pic = factoryRet;
            element = elementCls.getDeclaredConstructor().newInstance();
            setInt(element, "setElementType", 2);
            setObj(element, "setPicElement", pic);
        } else {
            element = factoryRet;
            pic = null;
            try {
                Method g = factoryRet.getClass().getMethod("getPicElement");
                pic = g.invoke(factoryRet);
            } catch (Throwable ignored) {
            }
            if (pic == null) {
                LogX.w("工厂返回的不是 PicElement/MsgElement 形态: "
                        + factoryRet.getClass().getName());
                return null;
            }
        }
        fillPicFields(pic, image, md5);   // 工厂登记后补公开真值字段
        LogX.i("诊断 PicElement(工厂路线): " + dumpObject(pic, "PicElement"));
        return element;
    }

    /**
     * hook 工厂方法观测真值：用户手动发图时 QQ 自己调用 createPicElement 的实参
     * 就是工厂签名+语义的 ground truth（发一次即得）。进程 init 时安装。
     */
    private void hookCreateFactories(ClassLoader cl) {
        try {
            Class<?> api = classOf(cl, "msgUtilApiClass",
                    "com.tencent.qqnt.msg.api.IMsgUtilApi");
            Object impl = qrouteApi(cl, api);
            if (impl == null) {
                return;
            }
            int[] count = {0};
            for (Method m : api.getMethods()) {
                String n = m.getName();
                if (!n.startsWith("create") || !n.toLowerCase(java.util.Locale.ROOT)
                        .contains("element")) {
                    continue;
                }
                final String label = n;
                try {
                    XposedBridge.hookAllMethods(impl.getClass(), n, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (count[0]++ > 10) {
                                return;
                            }
                            StringBuilder sb = new StringBuilder("捕获工厂实参 " + label + ":");
                            Object[] a = param.args;
                            if (a != null) {
                                for (int i = 0; i < a.length; i++) {
                                    Object v = a[i];
                                    String s = String.valueOf(v);
                                    if (s.length() > 120) {
                                        s = s.substring(0, 120) + "…";
                                    }
                                    sb.append(" [").append(i).append(']')
                                            .append(m.getParameterTypes()[i].getSimpleName())
                                            .append('=').append(s);
                                }
                            }
                            LogX.i(sb.toString());
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            LogX.i("已 hook IMsgUtilApi create*Element 工厂（实参真值观测，前 10 次打日志）");
        } catch (Throwable t) {
            LogX.i("工厂 hook 安装失败: " + t);
        }
    }

    /**
     * 把图片 staged 进 kernel 的 rich media 发送缓存约定目录：
     * {@code <hostCacheDir>/rich_media_send_cache/_<md5>_<时间戳>_<原名>}，
     * 返回 staged 文件。真值实证 kernel 只认这个目录形态。
     */
    private static File stageRichMediaCache(android.content.Context ctx, File image, String md5)
            throws Exception {
        File dir = new File(ctx.getCacheDir(), "rich_media_send_cache");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("rich_media_send_cache 目录创建失败: " + dir);
        }
        String safeName = image.getName().replaceAll("[\\\\/:*?\"<>|]", "_");
        File staged = new File(dir, "_" + md5 + "_" + System.currentTimeMillis() + "_" + safeName);
        java.io.FileInputStream in = new java.io.FileInputStream(image);
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(staged);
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
        LogX.i("图片已 staged 到发送缓存: " + staged.getAbsolutePath()
                + "（md5=" + md5 + "，仿真实 fileName 命名）");
        return staged;
    }

    /**
     * NapCat createValidSendFileElement 同款：fileName + folderId + filePath + fileSize
     * 四个字段（NapCat 不设 fileMd5，kernel 自己算），folderId/fileMd5 用 trySet 兜底。
     */
    private Object buildFileNapCat(ClassLoader cl, File file) throws Exception {
        Class<?> fileCls = classOf(cl, "fileElementClass",
                "com.tencent.qqnt.kernel.nativeinterface.FileElement");
        Class<?> elementCls = classOf(cl, "msgElementClass",
                "com.tencent.qqnt.kernel.nativeinterface.MsgElement");
        if (fileCls == null || elementCls == null) {
            throw new IllegalStateException("file/element 类未找到: " + fileCls + "/" + elementCls);
        }
        Object fe = fileCls.getDeclaredConstructor().newInstance();
        setString(fe, "setFileName", file.getName());
        setString(fe, "setFilePath", file.getAbsolutePath());
        setSizeValue(fe, "setFileSize", file.length());
        trySetString(fe, "setFolderId", "");
        trySetString(fe, "setFileMd5", md5Hex(file));
        LogX.i("诊断 FileElement: " + dumpObject(fe, "FileElement"));
        Object element = elementCls.getDeclaredConstructor().newInstance();
        setInt(element, "setElementType", 3);   // NapCat ElementType.FILE
        setObj(element, "setFileElement", fe);
        return element;
    }

    /** fileSize 在 NT 里可能是 long 也可能是 String（NapCat 就传 toString），两个 setter 都试 */
    private static void setSizeValue(Object target, String setter, long value) throws Exception {
        for (Class<?> type : new Class<?>[]{long.class, int.class, String.class}) {
            try {
                Method m = null;
                try {
                    m = target.getClass().getMethod(setter, type);
                } catch (Throwable ignored) {
                }
                if (m == null) {
                    m = findDeclared(target.getClass(), setter, type);
                }
                if (m != null) {
                    m.setAccessible(true);
                    m.invoke(target, type == String.class ? String.valueOf(value)
                            : type == long.class ? value : (int) value);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        throw new NoSuchMethodException(setter + "(long|int|String)");
    }

    private static Method findDeclared(Class<?> cls, String name, Class<?> type) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, type);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    // ---- 可选字段软设置（NapCat 里的空值字段）：某版本缺 setter 时记日志而不抛异常，
    //      避免一个无关紧要的字段让整次发送失败 ----

    private static void trySetInt(Object target, String setter, int value) {
        try {
            setInt(target, setter, value);
        } catch (Throwable t) {
            LogX.i("可选字段 " + target.getClass().getSimpleName() + "." + setter + "(int) 缺失，跳过");
        }
    }

    private static void trySetString(Object target, String setter, String value) {
        try {
            setString(target, setter, value);
        } catch (Throwable t) {
            LogX.i("可选字段 " + target.getClass().getSimpleName() + "." + setter + "(String) 缺失，跳过");
        }
    }

    private static void trySetBool(Object target, String setter, boolean value) {
        try {
            setBool(target, setter, value);
        } catch (Throwable t) {
            LogX.i("可选字段 " + target.getClass().getSimpleName() + "." + setter + "(Boolean) 缺失，跳过");
        }
    }

    private static void trySetSizeValue(Object target, String setter, long value) {
        try {
            setSizeValue(target, setter, value);
        } catch (Throwable t) {
            LogX.i("可选字段 " + target.getClass().getSimpleName() + "." + setter + "(size) 缺失，跳过");
        }
    }

    /**
     * 数字字段柔性设置（QQ 9.3.25 实证：PicElement.setPicType(int) 不存在导致 picType=null，
     * rich media transfer failed 的嫌疑之一）：
     * <ol>
     *   <li>遍历同名 setter 的<b>全部重载</b>（int/long/Integer/short/String…），逐个按形参类型转换后调用；</li>
     *   <li>setter 全失败则<b>反射直写字段</b>（setPicType → picType，大小写两种形态都试）。</li>
     * </ol>
     * @return true=任一途径写入成功
     */
    private static boolean setNumberFlexible(Object target, String setter, int value) {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(setter) || m.getParameterTypes().length != 1) {
                    continue;
                }
                Object arg = coerceNumber(m.getParameterTypes()[0], value);
                if (arg == null) {
                    continue;
                }
                try {
                    m.setAccessible(true);
                    m.invoke(target, arg);
                    LogX.i("诊断 " + target.getClass().getSimpleName() + "." + setter
                            + " 经重载 " + m.getParameterTypes()[0].getSimpleName() + " 写入 " + value);
                    return true;
                } catch (Throwable ignored) {
                }
            }
        }
        // setter 全失败：按字段名直写（setPicType → PicType / picType）
        String base = setter.startsWith("set") ? setter.substring(3) : setter;
        String[] names = {base, Character.toLowerCase(base.charAt(0)) + base.substring(1)};
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (String fname : names) {
                try {
                    Field f = c.getDeclaredField(fname);
                    f.setAccessible(true);
                    Object arg = coerceNumber(f.getType(), value);
                    if (arg == null) {
                        continue;
                    }
                    f.set(target, arg);
                    LogX.i("诊断 " + target.getClass().getSimpleName() + "." + fname
                            + " 字段直写 " + value + "（类型 " + f.getType().getSimpleName() + "）");
                    return true;
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    /** 按形参/字段类型把 int 值转成可写入的对象；不支持的类型返回 null */
    private static Object coerceNumber(Class<?> t, int value) {
        if (t == int.class || t == Integer.class) {
            return value;
        }
        if (t == long.class || t == Long.class) {
            return (long) value;
        }
        if (t == short.class || t == Short.class) {
            return (short) value;
        }
        if (t == double.class || t == Double.class) {
            return (double) value;
        }
        if (t == float.class || t == Float.class) {
            return (float) value;
        }
        if (t == String.class) {
            return String.valueOf(value);
        }
        if (t == Object.class) {
            return value;
        }
        return null;
    }

    /** NapCat PicType：1000 jpg / 1001 png / 2000 gif / 1002 webp / 1005 bmp，其他按 jpg */
    private static int picTypeOf(String name) {
        String n = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        if (n.endsWith(".png")) {
            return 1001;
        }
        if (n.endsWith(".gif")) {
            return 2000;
        }
        if (n.endsWith(".webp")) {
            return 1002;
        }
        if (n.endsWith(".bmp")) {
            return 1005;
        }
        return 1000;
    }

    /** 只读边界解码拿宽高（不加载整张图进内存） */
    private static int[] imageSize(File image) {
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(image.getAbsolutePath(), o);
            if (o.outWidth > 0 && o.outHeight > 0) {
                return new int[]{o.outWidth, o.outHeight};
            }
        } catch (Throwable ignored) {
        }
        return new int[]{100, 100};
    }

    private Result doSend(ChatSession session, File silkFile, int durationMs, Stage stage) {
        String talker = session.talker;
        try {
            ClassLoader cl = HostEnv.cl();
            Class<?> contactCls = classOf(cl, "contactClass",
                    "com.tencent.qqnt.kernelpublic.nativeinterface.Contact");
            Class<?> callbackCls = classOf(cl, "callbackClass",
                    "com.tencent.qqnt.kernel.nativeinterface.IOperateCallback");
            if (contactCls == null || callbackCls == null) {
                return Result.fail("NT 消息类未找到: contact=" + contactCls
                        + " callback=" + callbackCls);
            }

            // ---- 时长（单位可配：QAux 实证毫秒权重最高，默认 ms；用户手发语音的
            //      setDuration 真值日志出来后可定案改配置） ----
            boolean ms = durationInMs();
            int duration = ms ? Math.max(1, durationMs)
                    : (int) Math.max(1L, ((durationMs + 999L) / 1000L));

            // ---- 1) Contact：捕获复用优先（缓存里是 hook sendMsg 抓的真值，chatType/peerUid
            //      全真；真值实证 u_ uid 好友会话 chatType=1），uin 直构只作兜底（语音已实证
            //      可用但与图片分支统一，减少变量） ----
            report(stage, "定位会话 Contact", 15, talker);
            Object contact = null;
            String peerDesc = "";
            String guildId = JsonUtil.str(nt, "guildId", "");
            String uid = qrouteUid(cl, talker);
            // chatType 推断（群聊语音 30s 超时回归修复）：会话解析值 >0 时最准优先用；
            // 否则按 uid 解析结果推断——getUidFromUin/getFriendUidFromUin 只映射好友
            // （群聊没有 uid），命中 → 好友 chatType=1 + uid；未命中 → 大概率群聊 →
            // chatType=2 + 群号 uin（恢复 1.0.67 前行为，当时群聊语音实测能发。
            // 1.0.68 把默认改成 1 后，无捕获 Contact 的群聊落 chatType=1 路由失败，
            // kernel 不回调 → 等待超时）
            int chatType = session.chatType > 0 ? session.chatType
                    : (uid != null && !uid.isEmpty()
                            ? JsonUtil.intVal(nt, "chatType", 1)
                            : JsonUtil.intVal(nt, "chatType", 2));
            CapturedContact hit = findContact(talker);
            if (hit == null && uid != null && !uid.isEmpty() && !uid.equals(talker)) {
                hit = findContact(uid);   // peerUid 是 uid 形态时按转换结果再匹配一次
            }
            if (hit != null) {
                contact = hit.contact;
                peerDesc = "捕获复用 chatType=" + hit.chatType + " peerUid=" + hit.peerUid;
                LogX.i("诊断 Contact 捕获复用: " + peerDesc);
            } else {
                String peerId = (uid != null && !uid.isEmpty()) ? uid : talker;
                try {
                    contact = contactCls.getConstructor(int.class, String.class, String.class)
                            .newInstance(chatType, peerId, guildId);
                    peerDesc = "chatType=" + chatType + " peerUid=" + peerId
                            + (peerId.equals(talker) ? "（uin 直构）" : "（uin→uid）");
                    LogX.i("诊断 Contact 构造: " + peerDesc + " guildId=\"" + guildId + "\"");
                } catch (Throwable ctorErr) {
                    return Result.fail("Contact 构造失败且未捕获目标会话"
                            + "（请打开 QQ 与 " + talker + " 的会话发一条消息后重试）：" + ctorErr);
                }
            }

            // ---- 2) PTT 元素：主路线 IMsgUtilApi.createPttElement，失败回退 NapCat 手工构造 ----
            report(stage, "构建 PTT 元素", 35, (silkFile.length() / 1024) + " KB");
            Object element = null;
            String route = "未知";
            try {
                element = qrouteCreatePtt(cl, silkFile.getAbsolutePath(), duration);
                route = "QAux createPttElement";
            } catch (Throwable t) {
                LogX.w("QAux createPttElement 失败，回退 NapCat 手工构造: " + t);
            }
            if (element == null) {
                element = buildPttNapCat(cl, silkFile, duration, ms);
                route = "NapCat 手工构造";
            }
            ArrayList<Object> elements = new ArrayList<>();
            elements.add(element);
            LogX.i("诊断 PTT 元素(" + route + "): path=" + silkFile.getAbsolutePath()
                    + " 大小=" + silkFile.length() + "B 文件实际=" + SilkUtil.durationMs(silkFile)
                    + "ms 字段时长=" + duration + (ms ? "ms" : "s")
                    + (sLastPttDump == null ? "" : " | 真实样本对照: " + sLastPttDump));

            // ---- 3) 发送：主路线 QRoute.api(IMsgService).sendMsg(Contact,list,callback)，
            //         兜底捕获的 MsgServiceImpl/CppProxy 实例 ----
            Object callback = newCallbackProxy(cl, callbackCls);
            report(stage, "sendMsg 网络直发", 70, peerDesc);
            Method sendM = null;
            Object service = null;
            try {
                Class<?> msgApiCls = classOf(cl, "msgServiceApiClass",
                        "com.tencent.qqnt.msg.api.IMsgService");
                if (msgApiCls != null) {
                    service = qrouteApi(cl, msgApiCls);
                    if (service != null) {
                        sendM = findSendMethod(service.getClass());
                    }
                }
            } catch (Throwable t) {
                LogX.w("QRoute IMsgService 获取失败，回退捕获实例: " + t);
            }
            if (sendM == null) {
                service = sServiceInstance;
                if (service != null) {
                    sendM = findSendMethod(service.getClass());
                }
            }
            if (sendM == null) {
                return Result.fail("sendMsg 入口不可用（QRoute 与捕获实例都失败）。"
                        + "请先在 QQ 里随便发一条消息后重试");
            }
            Class<?>[] pt = sendM.getParameterTypes();
            Object[] callArgs = new Object[pt.length];
            int contactIdx = 0;
            if (pt.length >= 4 && pt[0] == long.class) {
                // kernel 兜底签名: sendMsg(long, Contact, ArrayList, [HashMap,] callback)
                callArgs[0] = sKernelSeq;
                contactIdx = 1;
            }
            callArgs[contactIdx] = contact;
            callArgs[contactIdx + 1] = elements;
            int cbIdx = pt.length - 1;
            if (pt[cbIdx - 1] == java.util.HashMap.class) {
                callArgs[cbIdx - 1] = new java.util.HashMap<Object, Object>();
            }
            callArgs[cbIdx] = callback;
            LogX.i("诊断 QQ sendMsg 调用: " + sendM.getDeclaringClass().getSimpleName()
                    + "." + sendM.getName() + " 参数形态=" + Arrays.toString(pt)
                    + " contact=[" + peerDesc + "] elements=1 个 PTT 路线=" + route);
            sendM.setAccessible(true);
            // 语音路径同样加自调用标记（防 Contact 缓存污染）；回调只打日志（语音已真机验证，不改判定逻辑）
            sSelfSend.set(Boolean.TRUE);
            try {
                sendM.invoke(service, callArgs);
            } finally {
                sSelfSend.set(Boolean.FALSE);
            }
            report(stage, "已提交 kernel 上传", 95, "");
            LogX.i("语音已投递(QQ 直发): talker=" + talker + " [" + peerDesc + "]"
                    + " file=" + silkFile.getAbsolutePath()
                    + " 大小=" + silkFile.length() + "B"
                    + " 字段时长=" + duration + (ms ? "ms" : "s")
                    + " 路线=" + route);
            return Result.ok("语音已直发（" + duration + (ms ? "ms" : "s")
                    + "，等待 QQ 上传完成）");
        } catch (InvocationTargetException ite) {
            Throwable root = ite.getCause() != null ? ite.getCause() : ite;
            LogX.w("QQ sendMsg 抛出异常", root);
            return Result.fail("sendMsg 异常: " + root.getClass().getSimpleName()
                    + (root.getMessage() == null ? "" : ": " + root.getMessage()));
        } catch (Throwable t) {
            LogX.w("QQ NT 直发失败", t);
            return Result.fail(t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    /**
     * 时长单位：send.durationUnit（apps.qq.send 层）优先，退 nt.durationUnit；
     * 默认 "ms" —— QAuxiliary 与我们同平台且直发成功，权重最高。用户手动发一条真实
     * 语音后，{@code PttElement.setDuration} 真值日志出来即可定案，改配置不用改代码。
     */
    private boolean durationInMs() {
        String cfg = app != null && app.send.durationUnit != null
                && !app.send.durationUnit.isEmpty()
                ? app.send.durationUnit
                : JsonUtil.str(nt, "durationUnit", "ms");
        return !"sec".equalsIgnoreCase(cfg) && !"seconds".equalsIgnoreCase(cfg)
                && !"s".equalsIgnoreCase(cfg);
    }

    /** QRoute.api(IRelationNTUinAndUidApi).getUidFromUin(uin)（失败再试 getFriendUidFromUin） */
    private static String qrouteUid(ClassLoader cl, String uin) {
        try {
            Class<?> qroute = Class.forName("com.tencent.mobileqq.qroute.QRoute", false, cl);
            Class<?> api = Class.forName(
                    "com.tencent.relation.common.api.IRelationNTUinAndUidApi", false, cl);
            Object impl = qroute.getMethod("api", Class.class).invoke(null, api);
            LogX.i("诊断 uin→uid 服务实例: " + impl.getClass().getName()
                    + "（QRoute.api 返回；返回 null/异常说明服务未就绪）");
            boolean numeric = uin != null && uin.matches("\\d+");
            // 重载探测：getUidFromUin 可能收 String 也可能收 long（QAux 传的形态随版本变）
            for (String name : new String[]{"getUidFromUin", "getFriendUidFromUin"}) {
                for (Method m : api.getMethods()) {
                    if (!name.equals(m.getName()) || m.getParameterTypes().length != 1) {
                        continue;
                    }
                    Class<?> p = m.getParameterTypes()[0];
                    Object arg = null;
                    if (p == String.class) {
                        arg = uin;
                    } else if ((p == long.class || p == Long.class) && numeric) {
                        arg = Long.parseLong(uin);
                    } else {
                        continue;
                    }
                    try {
                        Object uid = m.invoke(impl, arg);
                        if (uid instanceof String && !((String) uid).isEmpty()) {
                            LogX.i("诊断 uin→uid 命中: " + name + "(" + p.getSimpleName()
                                    + ") -> " + uid);
                            return (String) uid;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            LogX.i("诊断 uin→uid: uin=" + uin + " uid=(空！全部重载未命中"
                    + "——可能 QQ 本地关系库未就绪或该 uin 无 NT 侧档案，"
                    + "依赖 Contact 捕获持久化兜底)");
            return null;
        } catch (Throwable t) {
            LogX.w("诊断 uin→uid 失败: " + t);
            return null;
        }
    }

    /** QRoute.api(IMsgUtilApi).createPttElement(path, duration, waveAmplitudes) → MsgElement */
    private static Object qrouteCreatePtt(ClassLoader cl, String silkPath, int duration)
            throws Exception {
        Class<?> qroute = Class.forName("com.tencent.mobileqq.qroute.QRoute", false, cl);
        Class<?> api = Class.forName("com.tencent.qqnt.msg.api.IMsgUtilApi", false, cl);
        Object impl = qroute.getMethod("api", Class.class).invoke(null, api);
        ArrayList<Integer> waves = new ArrayList<>();
        for (int i = 0; i < 30; i++) {   // QAux 同款：30 个随意振幅值
            waves.add(20);
        }
        Method m = null;
        for (Method cand : api.getMethods()) {
            if ("createPttElement".equals(cand.getName())
                    && cand.getParameterTypes().length == 3) {
                m = cand;
                break;
            }
        }
        if (m == null) {
            throw new NoSuchMethodException("IMsgUtilApi.createPttElement(String,I,ArrayList)");
        }
        Object element = m.invoke(impl, silkPath, duration, waves);
        if (element == null) {
            throw new IllegalStateException("createPttElement 返回 null");
        }
        return element;
    }

    /** QRoute.api(Class) 通用调用 */
    private static Object qrouteApi(ClassLoader cl, Class<?> apiCls) throws Exception {
        Class<?> qroute = Class.forName("com.tencent.mobileqq.qroute.QRoute", false, cl);
        return qroute.getMethod("api", Class.class).invoke(null, apiCls);
    }

    /** IOperateCallback 动态代理：结果码打日志（语音路径用，不等待回调） */
    private Object newCallbackProxy(ClassLoader cl, Class<?> callbackCls) {
        return newCallbackProxy(cl, callbackCls, null);
    }

    /**
     * IOperateCallback 动态代理。
     * @param out 非 null 时把 onResult 的 code/msg 写进去并放行 latch（图片/文件路径等待回调后判定成败）
     */
    private Object newCallbackProxy(ClassLoader cl, Class<?> callbackCls, final CallResult out) {
        return Proxy.newProxyInstance(cl, new Class<?>[]{callbackCls},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("onResult".equals(method.getName())) {
                            int code = args != null && args.length > 0
                                    && args[0] instanceof Integer ? (Integer) args[0] : -1;
                            String msg = args != null && args.length > 1 && args[1] != null
                                    ? String.valueOf(args[1]) : "";
                            LogX.i("诊断 sendMsg callback: code=" + code + " msg=" + msg
                                    + (code == 0 ? "（已受理）" : "（非 0，见上方 msg）"));
                            if (out != null) {
                                out.code = code;
                                out.msg = msg;
                                out.latch.countDown();
                            }
                        } else {
                            LogX.d("sendMsg callback 其他方法: " + method.getName()
                                    + " args=" + Arrays.toString(args));
                        }
                        return null;
                    }
                });
    }

    /**
     * NapCat 备选路线：手工全字段构造 PttElement + MsgElement
     * （QAux createPttElement 失败时启用；kernel 自己读文件算 md5，md5HexStr 仅作参考）。
     */
    private Object buildPttNapCat(ClassLoader cl, File silkFile, int duration, boolean ms)
            throws Exception {
        Class<?> pttCls = classOf(cl, "pttClass",
                "com.tencent.qqnt.kernel.nativeinterface.PttElement");
        Class<?> elementCls = classOf(cl, "msgElementClass",
                "com.tencent.qqnt.kernel.nativeinterface.MsgElement");
        if (pttCls == null || elementCls == null) {
            throw new IllegalStateException("ptt/element 类未找到: " + pttCls + "/" + elementCls);
        }
        Object ptt = pttCls.getDeclaredConstructor().newInstance();
        long size = silkFile.length();
        setInt(ptt, "setDuration", duration);
        setString(ptt, "setFilePath", silkFile.getAbsolutePath());
        setString(ptt, "setFileName", silkFile.getName());
        setLong(ptt, "setFileSize", size);
        setString(ptt, "setMd5HexStr", md5Hex(silkFile));
        setInt(ptt, "setFormatType", JsonUtil.intVal(nt, "formatType", 1));
        setInt(ptt, "setVoiceType", JsonUtil.intVal(nt, "voiceType", 1));
        setInt(ptt, "setVoiceChangeType", JsonUtil.intVal(nt, "voiceChangeType", 0));
        setInt(ptt, "setStoreID", JsonUtil.intVal(nt, "storeID", 0));
        setInt(ptt, "setAutoConvertText", JsonUtil.intVal(nt, "autoConvertText", 0));
        setBool(ptt, "setCanConvert2Text", JsonUtil.boolVal(nt, "canConvert2Text", true));
        if (nt.has("isInApplicationDataPath")) {
            setBool(ptt, "setIsInApplicationDataPath",
                    nt.optBoolean("isInApplicationDataPath", false));
        }
        ArrayList<Integer> waves = new ArrayList<>();
        JSONArray waveCfg = nt.optJSONArray("waveAmplitudes");
        if (waveCfg != null && waveCfg.length() > 0) {
            for (int i = 0; i < waveCfg.length(); i++) {
                waves.add(waveCfg.optInt(i));
            }
        } else {
            // NapCat 同款 15 点波形（语音气泡上的振幅条）
            int[] def = {0, 18, 9, 23, 16, 17, 16, 15, 44, 17, 24, 20, 14, 15, 17};
            for (int v : def) {
                waves.add(v);
            }
        }
        setObj(ptt, "setWaveAmplitudes", waves);
        setString(ptt, "setFileSubId", "");
        Object element = elementCls.getDeclaredConstructor().newInstance();
        setInt(element, "setElementType", JsonUtil.intVal(nt, "elementType", 4));
        setObj(element, "setPttElement", ptt);
        return element;
    }


    /**
     * 找缓存里目标会话的 Contact：peerUid 精确匹配优先，其次 dump 全文含 talker
     * （防止 peerUid 是 uid 而非 uin 时匹配不上）。
     */
    private static CapturedContact findContact(String talker) {
        if (talker == null || talker.isEmpty()) {
            return null;
        }
        synchronized (sContacts) {
            CapturedContact fuzzy = null;
            for (CapturedContact c : sContacts.values()) {
                if (talker.equals(c.peerUid)) {
                    return c;
                }
                if (fuzzy == null && c.dump != null && c.dump.contains(talker)) {
                    fuzzy = c;
                }
            }
            return fuzzy;
        }
    }

    // ---------------- 捕获 hook ----------------

    /**
     * hook sendMsg 全部重载：捕获 service 实例、Contact（缓存 + dump）、
     * PttElement 全字段（用户手发语音时顺带拿到时长单位等实参）。
     *
     * @param contactArgIndex Contact 在参数里的位置（MsgServiceImpl=0，CppProxy=1）
     */
    private void hookSendMsg(Class<?> cls, String label, final int contactArgIndex) {
        try {
            XposedBridge.hookAllMethods(cls, "sendMsg", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    // 模块自身的 sendMsg（uin 直构 Contact）不参与捕获，
                    // 缓存里只留用户/宿主真实发出的 Contact（chatType/peerUid 全真值）
                    if (Boolean.TRUE.equals(sSelfSend.get())) {
                        return;
                    }
                    try {
                        if (param.thisObject != null) {
                            sServiceInstance = param.thisObject;
                        }
                        Object[] a = param.args;
                        if (a == null || a.length <= contactArgIndex) {
                            return;
                        }
                        // CppProxy 首参是 long 序列号
                        if (contactArgIndex == 1 && a[0] instanceof Long) {
                            sKernelSeq = (Long) a[0];
                        }
                        if (a[contactArgIndex] != null) {
                            captureContact(a[contactArgIndex]);
                        }
                        for (Object arg : a) {
                            if (arg instanceof java.util.ArrayList) {
                                dumpPttElements((java.util.ArrayList<?>) arg);
                            } else if (arg instanceof java.util.HashMap) {
                                dumpAttrMap((java.util.HashMap<?, ?>) arg);
                            }
                        }
                    } catch (Throwable t) {
                        LogX.d("捕获 sendMsg 参数失败: " + t);
                    }
                }
            });
            LogX.i("已 hook " + label + ".sendMsg（捕获 Contact/服务实例/PttElement 样本）");
        } catch (Throwable t) {
            LogX.w("hook " + label + ".sendMsg 失败", t);
        }
    }

    private void captureContact(Object contact) {
        int chatType = -1;
        String peerUid = "";
        String guildId = "";
        try {
            for (Method m : contact.getClass().getMethods()) {
                if (m.getParameterTypes().length != 0) {
                    continue;
                }
                String n = m.getName();
                try {
                    if ("getChatType".equals(n)) {
                        chatType = ((Number) m.invoke(contact)).intValue();
                    } else if ("getPeerUid".equals(n)) {
                        peerUid = String.valueOf(m.invoke(contact));
                    } else if ("getGuildId".equals(n)) {
                        guildId = String.valueOf(m.invoke(contact));
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
        String key = chatType + "|" + peerUid;
        CapturedContact existing;
        synchronized (sContacts) {
            existing = sContacts.get(key);
        }
        if (existing != null) {
            return;   // 同一会话只 dump 一次
        }
        String dump = dumpObject(contact, "Contact");
        CapturedContact cc = new CapturedContact(contact, chatType, peerUid, guildId, dump);
        synchronized (sContacts) {
            sContacts.put(key, cc);
            while (sContacts.size() > 32) {   // 淘汰最旧的捕获
                String eldest = sContacts.keySet().iterator().next();
                sContacts.remove(eldest);
            }
        }
        persistContacts();
        LogX.i("诊断 Contact 捕获: chatType=" + chatType + " peerUid=" + peerUid
                + " | " + dump + " | 缓存总数=" + sContacts.size()
                + "（已持久化，QQ 重启不丢）");
    }

    // ---------------- Contact 持久化（真值跨重启存活） ----------------

    /**
     * 捕获的真实 Contact 序列化到 {@code <filesDir>/voicehook/contacts.json}。
     * 存的是重构参数（chatType/peerUid/guildId + dump），Contact 对象本身用
     * kernel 构造器 (int,String,String) 重构——与模块直构同一 API，真值键值对。
     */
    private static void persistContacts() {
        try {
            android.content.Context ctx = HostEnv.app();
            if (ctx == null) {
                return;
            }
            org.json.JSONArray arr = new org.json.JSONArray();
            synchronized (sContacts) {
                for (CapturedContact c : sContacts.values()) {
                    org.json.JSONObject o = new org.json.JSONObject();
                    o.put("chatType", c.chatType);
                    o.put("peerUid", c.peerUid);
                    o.put("guildId", c.guildId == null ? "" : c.guildId);
                    o.put("dump", c.dump == null ? "" : c.dump);
                    arr.put(o);
                }
            }
            java.io.File dir = new java.io.File(ctx.getFilesDir(), "voicehook");
            if (!dir.exists() && !dir.mkdirs()) {
                LogX.w("Contact 持久化目录创建失败");
                return;
            }
            java.io.File f = new java.io.File(dir, "contacts.json");
            java.io.FileOutputStream out = new java.io.FileOutputStream(f);
            try {
                out.write(arr.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            LogX.w("Contact 持久化失败", t);
        }
    }

    /** QQ 进程启动时恢复持久化的 Contact（模块 init 时调用，重构失败的单条跳过） */
    private void loadPersistedContacts(Class<?> contactCls) {
        try {
            android.content.Context ctx = HostEnv.app();
            if (ctx == null || contactCls == null) {
                return;
            }
            java.io.File f = new java.io.File(
                    new java.io.File(ctx.getFilesDir(), "voicehook"), "contacts.json");
            if (!f.isFile()) {
                return;
            }
            byte[] buf = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            int read = 0;
            try {
                while (read < buf.length) {
                    int n = in.read(buf, read, buf.length - read);
                    if (n <= 0) {
                        break;
                    }
                    read += n;
                }
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            org.json.JSONArray arr = new org.json.JSONArray(new String(buf, 0, read,
                    java.nio.charset.StandardCharsets.UTF_8));
            int restored = 0;
            for (int i = 0; i < arr.length(); i++) {
                try {
                    org.json.JSONObject o = arr.getJSONObject(i);
                    int chatType = o.optInt("chatType", -1);
                    String peerUid = o.optString("peerUid", "");
                    String guildId = o.optString("guildId", "");
                    if (chatType < 0 || peerUid.isEmpty()) {
                        continue;
                    }
                    Object contact = contactCls.getConstructor(int.class, String.class,
                            String.class).newInstance(chatType, peerUid, guildId);
                    CapturedContact cc = new CapturedContact(contact, chatType, peerUid,
                            guildId, o.optString("dump", "") + " [持久化恢复]");
                    synchronized (sContacts) {
                        if (!sContacts.containsKey(chatType + "|" + peerUid)) {
                            sContacts.put(chatType + "|" + peerUid, cc);
                            restored++;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            if (restored > 0) {
                LogX.i("Contact 持久化恢复 " + restored + " 个（QQ 重启不丢，无需重新手发消息）");
            }
        } catch (Throwable t) {
            LogX.w("Contact 持久化恢复失败", t);
        }
    }

    /** 捕获到的真实 PicElement/FileElement 全字段快照（用户手动发图/发文件时记录），供真值对照 */
    private static volatile String sLastPicDump;
    private static volatile String sLastFileDump;

    /**
     * dump ArrayList 里的 MsgElement 元素样本（用户手动发送时的最终裁决真值）：
     * PttElement（语音）、PicElement（图片）、FileElement（文件）。
     * 每类只记首次，避免刷屏；全字段反射 dump，与模块构造值逐项对照。
     */
    private static volatile int sElementsClassLogged;

    private void dumpPttElements(java.util.ArrayList<?> list) {
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            if (sElementsClassLogged++ < 5) {
                LogX.i("捕获 elements 元素类名: " + item.getClass().getName());
            }
            try {
                Object ptt = null;
                Object pic = null;
                Object file = null;
                for (Method m : item.getClass().getMethods()) {
                    if (m.getParameterTypes().length != 0) {
                        continue;
                    }
                    String n = m.getName();
                    try {
                        if ("getPttElement".equals(n)) {
                            ptt = m.invoke(item);
                        } else if ("getPicElement".equals(n)) {
                            pic = m.invoke(item);
                        } else if ("getFileElement".equals(n)) {
                            file = m.invoke(item);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                if (ptt != null) {
                    String dump = dumpObject(ptt, "PttElement");
                    sLastPttDump = dump;
                    LogX.i("诊断 PttElement 实参捕获（用户真实语音）: " + dump
                            + " ← duration/formatType/isInApplicationDataPath 的最终裁决，"
                            + "与构造参数对照，不一致时改 apps.qq.send.nt 配置");
                }
                if (pic != null) {
                    if (sLastPicDump == null) {
                        sLastPicDump = dumpObject(pic, "PicElement");
                        LogX.i("捕获真实 PicElement（用户手动发送）: " + sLastPicDump
                                + " ← 与模块构造值逐字段对照：重点 thumbFileSize/thumb 路径、"
                                + "fileName 命名、md5HexStr 大小写、sourcePath 目录形态、"
                                + "picSubSubType/downloadIndex/fileBizId/originImageMd5 等空值字段");
                    }
                }
                if (file != null) {
                    if (sLastFileDump == null) {
                        sLastFileDump = dumpObject(file, "FileElement");
                        LogX.i("捕获真实 FileElement（用户手动发送）: " + sLastFileDump);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static volatile boolean sAttrDumped;

    /** 用户手动发图时 sendMsg 的 attr HashMap 真值（首捕获打日志） */
    private static void dumpAttrMap(java.util.HashMap<?, ?> map) {
        if (sAttrDumped || map == null || map.isEmpty()) {
            return;
        }
        sAttrDumped = true;
        StringBuilder sb = new StringBuilder("捕获 sendMsg attr 真值: {");
        for (java.util.Map.Entry<?, ?> e : map.entrySet()) {
            String v = String.valueOf(e.getValue());
            if (v.length() > 120) {
                v = v.substring(0, 120) + "…";
            }
            sb.append(e.getKey()).append('=').append(v).append(", ");
        }
        LogX.i(sb.append('}').toString());
    }

    /** 反射 dump 对象的 String/int/long/boolean/Integer/Boolean 字段值（诊断） */
    private static String dumpObject(Object o, String label) {
        StringBuilder sb = new StringBuilder(label).append("{");
        try {
            boolean first = true;
            for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        Class<?> t = f.getType();
                        Object v = f.get(o);
                        if (t == String.class || t == int.class || t == long.class
                                || t == boolean.class || t == Integer.class
                                || t == Boolean.class || t == Float.class
                                || t == Double.class) {
                            if (!first) {
                                sb.append(", ");
                            }
                            first = false;
                            sb.append(f.getName()).append("=").append(v);
                        } else if (v != null && (t.isArray()
                                || java.util.Collection.class.isAssignableFrom(t)
                                || java.util.Map.class.isAssignableFrom(t))) {
                            // 集合/数组/Map（如 thumbPath）也要进对照 diff：只截前 200 字符防刷屏
                            String s = String.valueOf(v);
                            if (s.length() > 200) {
                                s = s.substring(0, 200) + "…";
                            }
                            if (!first) {
                                sb.append(", ");
                            }
                            first = false;
                            sb.append(f.getName()).append("=[").append(s).append("]");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.append("}").toString();
    }

    // ---------------- 反射小工具 ----------------

    private Class<?> classOf(ClassLoader cl, String cfgKey, String def) {
        List<String> names = new ArrayList<>();
        String primary = JsonUtil.str(nt, cfgKey, "");
        if (!primary.isEmpty()) {
            names.add(primary);
        }
        names.addAll(JsonUtil.strList(nt, cfgKey + "Candidates"));
        if (names.isEmpty()) {
            names.add(def);
        }
        for (String name : names) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 找 sendMsg：Contact 开头 + ArrayList + callback 结尾；兼容 5 参 kernel 版 */
    private static Method findSendMethod(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!"sendMsg".equals(m.getName())) {
                    continue;
                }
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 4
                        && !p[0].isPrimitive() && p[1] == java.util.ArrayList.class
                        && p[2] == java.util.HashMap.class
                        && !p[3].isPrimitive()) {
                    return m;
                }
                if (p.length == 5 && p[0] == long.class
                        && !p[1].isPrimitive() && p[2] == java.util.ArrayList.class
                        && p[3] == java.util.HashMap.class
                        && !p[4].isPrimitive()) {
                    return m;
                }
            }
        }
        return null;
    }

    private static void setInt(Object target, String setter, int value) throws Exception {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(setter, int.class);
                m.setAccessible(true);
                m.invoke(target, value);
                return;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + setter + "(int)");
    }

    private static void setLong(Object target, String setter, long value) throws Exception {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(setter, long.class);
                m.setAccessible(true);
                m.invoke(target, value);
                return;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + setter + "(long)");
    }

    private static void setString(Object target, String setter, String value) throws Exception {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(setter, String.class);
                m.setAccessible(true);
                m.invoke(target, value);
                return;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + setter + "(String)");
    }

    private static void setBool(Object target, String setter, boolean value) throws Exception {
        // 优先包装类型 Boolean（PttElement.setIsInApplicationDataPath 是 Boolean），
        // 再试基本类型 boolean
        for (Class<?> box : new Class<?>[]{Boolean.class, boolean.class}) {
            for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                try {
                    Method m = c.getDeclaredMethod(setter, box);
                    m.setAccessible(true);
                    m.invoke(target, value);
                    return;
                } catch (NoSuchMethodException ignored) {
                }
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + setter + "(Boolean)");
    }

    private static void setObj(Object target, String setter, Object value) throws Exception {
        Class<?> vCls = value.getClass();
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(setter) || m.getParameterTypes().length != 1) {
                    continue;
                }
                Class<?> p = m.getParameterTypes()[0];
                if (p.isAssignableFrom(vCls) || p == Object.class) {
                    m.setAccessible(true);
                    m.invoke(target, value);
                    return;
                }
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + setter
                + "(" + vCls.getName() + ")");
    }

    private static String md5Hex(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            java.io.InputStream in = new java.io.FileInputStream(f);
            try {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
