package com.kx.voicehook.core;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 单个宿主（微信 / QQ）的接口配置。
 *
 * 所有类名、方法名、签名、参数模板都来自接口文件，因此换版本时不需要重新编译模块，
 * 只需要改 JSON 后热重载。这也是“自定义导入接口文件”的核心。
 */
public final class AppConfig {

    public static final String STRATEGY_SILK_INJECT = "silk_inject";
    public static final String STRATEGY_RECORD_REPLACE = "record_replace";
    public static final String STRATEGY_NATIVE_TASK = "native_task";

    public final String key;
    public final String label;
    public final List<String> packages;
    public final List<String> chatActivities;
    public final Talker talker;
    public final Send send;
    /** dex 语义适配规则（apps.wechat.adapt），新版本靠关键词热适配，不写死混淆名 */
    public final JSONObject adapt;
    public final Silk silk;
    public final VoiceButton voiceButton;

    public AppConfig(String key, JSONObject o) {
        this.key = key;
        JSONObject src = o == null ? new JSONObject() : o;
        this.label = JsonUtil.str(src, "label", key);
        this.packages = JsonUtil.strList(src, "packages");
        this.chatActivities = JsonUtil.strList(src, "chatActivities");
        this.talker = new Talker(JsonUtil.obj(src, "talker"));
        this.send = new Send(JsonUtil.obj(src, "send"));
        this.adapt = JsonUtil.obj(src, "adapt");
        this.silk = new Silk(JsonUtil.obj(src, "silk"));
        this.voiceButton = new VoiceButton(JsonUtil.obj(src, "voiceButton"));
    }

    public boolean matchesPackage(String pkg) {
        if (pkg == null) {
            return false;
        }
        for (String p : packages) {
            if (p.contains("*") || p.contains("?")) {
                if (wildcard(p, pkg)) {
                    return true;
                }
            } else if (p.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    public boolean matchesActivity(String className) {
        if (className == null) {
            return false;
        }
        for (String p : chatActivities) {
            if (wildcard(p, className)) {
                return true;
            }
        }
        return false;
    }

    public boolean isSilkInject() {
        return STRATEGY_SILK_INJECT.equals(send.strategy);
    }

    /** 是否为 QQ 宿主（key=qq，见 interfaces.default.json 顶层 apps 键） */
    public boolean isQq() {
        return "qq".equals(key);
    }

    public boolean isNativeTask() {
        return STRATEGY_NATIVE_TASK.equals(send.strategy);
    }

    /** 静默直发通道（native_task / silk_inject 都算） */
    public boolean isSilentSend() {
        return isNativeTask() || isSilkInject();
    }

    /**
     * 类名“看起来像聊天页”，用于类名未命中 chatActivities 时的兜底挂载。
     *
     * 微信/QQ 的聊天页类名会随版本变动（ChattingUI / ChattingUIComponentActivity /
     * ChatActivity / AIOActivity / ChatFragmentActivity ...），但几乎都会带 chat / aio /
     * conversation 这类词。这里先排掉明确不是聊天的页面，再按关键词放宽。
     */
    public static boolean looksLikeChat(String className) {
        if (className == null || className.isEmpty()) {
            return false;
        }
        String s = className.toLowerCase(Locale.ROOT);
        String simple = s.substring(s.lastIndexOf('.') + 1);
        // 明确排除：设置、启动、网页、朋友圈、扫一扫等
        String[] deny = {"setting", "launcher", "splash", "webview", "web_", "browser",
                "moment", "sns", "qzone", "scan", "login", "wallet", "game", "album",
                "emoji", "search", "picker", "selector"};
        for (String d : deny) {
            if (s.contains(d)) {
                return false;
            }
        }
        String[] allow = {"chat", "aio", "conversation", "talker", "dialogue", "imui"};
        for (String a : allow) {
            if (simple.contains(a) || s.contains(a)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 「明确不是聊天页」的负向判定。
     *
     * 兜底挂载的放宽顺序：先 {@link #looksLikeChat} 命中（精准），
     * 再「不属于下面这些页面」（宽泛）。宽泛档保证第一次装上一打开宿主就能看到悬浮球，
     * 用户至少在设置里能确认模块活着；真正发送仍要求进入聊天页。
     */
    public static boolean looksLikeNonChat(String className) {
        if (className == null || className.isEmpty()) {
            return true;
        }
        String s = className.toLowerCase(Locale.ROOT);
        String[] deny = {"setting", "launcherui", "launcher", "splash", "webview", "web_",
                "browser", "moment", "sns", "qzone", "scan", "login", "wallet", "album",
                "emoji", "search", "picker", "selector", "camera", "video", "play", "record",
                "permission", "guide", "welcome", "about", "debug", "test"};
        for (String d : deny) {
            if (s.contains(d)) {
                return true;
            }
        }
        return false;
    }

    /** 简单通配符：* 任意串，? 单字符 */
    public static boolean wildcard(String pattern, String text) {
        if (pattern == null || text == null) {
            return false;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                sb.append(".*");
            } else if (c == '?') {
                sb.append('.');
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        try {
            return text.matches(sb.toString());
        } catch (Throwable t) {
            return false;
        }
    }

    public static final class Talker {
        public final List<String> intentKeys = new ArrayList<>();
        public final List<String> fieldNames = new ArrayList<>();
        public final List<String> methodNames = new ArrayList<>();
        public final String chatTypeIntentKey;
        public final int defaultChatType;
        /** 非空时强制所有会话用它（测试/固定收款助手场景）；空字符串 = 维持原解析行为 */
        public final String fixedTalker;

        Talker(JSONObject o) {
            JSONObject src = o == null ? new JSONObject() : o;
            intentKeys.addAll(JsonUtil.strList(src, "intentKeys"));
            fieldNames.addAll(JsonUtil.strList(src, "fieldNames"));
            methodNames.addAll(JsonUtil.strList(src, "methodNames"));
            chatTypeIntentKey = JsonUtil.str(src, "chatTypeIntentKey", null);
            defaultChatType = JsonUtil.intVal(src, "defaultChatType", 0);
            String fixed = JsonUtil.str(src, "fixedTalker", "");
            fixedTalker = fixed == null ? "" : fixed.trim();
        }
    }

    public static final class Send {
        public final String strategy;
        public final String durationSource;
        public final int fixedDurationMs;
        public final String prefix;
        /** QQ NT 直发时长单位："ms"（QAux 实证，默认）|"sec"（NapCat 同款）；空=用 nt.durationUnit */
        public final String durationUnit;
        public final JSONObject steps;
        public final JSONObject image;
        /** finishRecord 第 3 参 A/B 开关：0=已验证链路，1=开源实证的 scene=1；默认 0 */
        public final int finishRecordScene;
        /** NetSceneUploadVoice 构造器的 scene 参数 A/B 开关，默认 0 */
        public final int scene;
        /** voiceinfo 记录（3202: w81.d1）的定位与时长字段，用于 DB 与发送 API 时长同源 */
        public final JSONObject voiceRecord;
        /** 时长字段声明上限（ms）：微信 8.0.80(3202) 实测 ≤60000（1.0.80 实证声明
         *  191340ms 时首传、重发均失败）；SILK 文件不裁剪，按帧仍能播完整内容。
         *  0=按真实时长声明，仅供其它宿主/对照实验使用。 */
        public final int durationCapMs;
        /** 长语音分段长度（ms）：文件实际时长超过它时按帧切成多段，每段各走一次
         *  完整发送链（独立 startRecord/finishRecord/doScene）。微信 silk_inject 直发
         *  对单文件首传有体积闸门（实测 305KB 能发、745KB 需二次点击），每段 ≤60s×
         *  32kbps÷8≈240KB 能首发成功。≤0=不分段（回退单条）。 */
        public final int voiceSegmentMs;
        /** finishRecord 成功后、doScene 投递前的落盘等待（ms）：给微信 voiceinfo DB
         *  记录 / VFS 索引异步就绪的时间。实测大文件（745KB）首传失败、隔几秒手动
         *  重发成功 → 判定为时序竞争而非体积硬闸门；默认 2000ms。0=不等待。 */
        public final int settleAfterRecordMs;
        /** 1.0.91：finishRecord 内部已自带原生上传（e1.x(d1)->n1.H1），默认不再手工
         *  构造/投递 NetSceneUploadVoice——两个 scene 抢同一文件正是首传失败与
         *  转圈的根源。true=恢复旧手工投递行为，仅供对照实验。 */
        public final boolean manualDispatch;
        /** QQ NT kernel 直发参数（类名/枚举值/时长单位），QqSilkInjectSender 使用 */
        public final JSONObject nt;

        Send(JSONObject o) {
            JSONObject src = o == null ? new JSONObject() : o;
            strategy = JsonUtil.str(src, "strategy", STRATEGY_SILK_INJECT);
            durationSource = JsonUtil.str(src, "durationSource", "audio");
            fixedDurationMs = JsonUtil.intVal(src, "fixedDurationMs", 0);
            prefix = JsonUtil.str(src, "prefix", "silk_");
            durationUnit = JsonUtil.str(src, "durationUnit", "");
            steps = JsonUtil.obj(src, "steps");
            image = JsonUtil.obj(src, "image");
            finishRecordScene = JsonUtil.intVal(src, "finishRecordScene", 0);
            scene = JsonUtil.intVal(src, "scene", 0);
            voiceRecord = JsonUtil.obj(src, "voiceRecord");
            durationCapMs = JsonUtil.intVal(src, "durationCapMs", 60000);
            voiceSegmentMs = JsonUtil.intVal(src, "voiceSegmentMs", 0);
            settleAfterRecordMs = JsonUtil.intVal(src, "settleAfterRecordMs", 0);
            manualDispatch = JsonUtil.boolVal(src, "manualDispatch", false);
            nt = JsonUtil.obj(src, "nt");
        }

        public JSONObject step(String name) {
            return JsonUtil.obj(steps, name);
        }

        public boolean useFixedDuration() {
            return "fixed".equals(durationSource) && fixedDurationMs > 0;
        }
    }

    public static final class Silk {
        public final String provider;
        public final int sampleRate;
        public final int maxDurationMs;
        public final boolean tencentHeader;
        public final boolean prefixByte;
        public final JSONObject remote;
        /** 只取音频开头这么多毫秒（HTTP Range），够用就不再拉整首；≤0 表示不限 */
        public final int rangeLimitMs;
        /** 是否启用「边下边转」。默认 false：MediaExtractor 读未下完的文件会截断音频 */
        public final boolean growingDecode;
        /** 编码产物体积上限（字节），超过按目标码率二次压缩；≤0 = 不压缩。
         *  默认 1536KB：FunBox 实证微信 1.1MB SILK 能发能播，不卡 1MB；
         *  旧默认 320KB 曾把 269.8s 长音频压到 8kbps（音质差的根因） */
        public final int maxFileBytes;
        /** 码率压缩路径是否启用 DTX（静音段只发舒适噪声帧）；默认 false——DTX 对播放端
         *  兼容性是无谓风险且静音段劣化体感，FunBox 样本无 DTX */
        public final boolean useDtx;
        /** 初次编码目标码率（bps）。QQ NT silk 有 24kbps 下限校验，默认 32000（FunBox
         *  实证同款 31.9kbps，微信正常播放）；显式传参不依赖 native 默认值 */
        public final int bitRate;

        Silk(JSONObject o) {
            JSONObject src = o == null ? new JSONObject() : o;
            provider = JsonUtil.str(src, "provider", "local");
            sampleRate = JsonUtil.intVal(src, "sampleRate", 24000);
            maxDurationMs = JsonUtil.intVal(src, "maxDurationMs", 0);
            rangeLimitMs = JsonUtil.intVal(src, "rangeLimitMs", 0);
            growingDecode = JsonUtil.boolVal(src, "growingDecode", false);
            maxFileBytes = JsonUtil.intVal(src, "maxFileBytes", 1572864);
            useDtx = JsonUtil.boolVal(src, "useDtx", false);
            bitRate = JsonUtil.intVal(src, "bitRate", 32000);
            tencentHeader = JsonUtil.boolVal(src, "tencentHeader", true);
            prefixByte = JsonUtil.boolVal(src, "prefixByte", false);
            remote = JsonUtil.obj(src, "remote");
        }

        public boolean isRemote() {
            return "remote".equals(provider);
        }

        public String remoteUrl() {
            return JsonUtil.str(remote, "url", "");
        }

        public JSONObject remoteHeaders() {
            return JsonUtil.obj(remote, "headers");
        }
    }

    public static final class VoiceButton {
        public final List<String> textHints = new ArrayList<>();
        public final List<String> idNames = new ArrayList<>();
        public final List<String> ensureVoiceModeIdNames = new ArrayList<>();
        /** 语音/键盘切换按钮的 contentDescription 提示词（微信/QQ 都是图标按钮，靠描述识别最稳） */
        public final List<String> switchHints = new ArrayList<>();
        public final int longPressExtraMs;
        /** 找不到按钮时，是否退化为“底部最靠下的长条形可点区域” */
        public final boolean longStripFallback;

        VoiceButton(JSONObject o) {
            JSONObject src = o == null ? new JSONObject() : o;
            textHints.addAll(JsonUtil.strList(src, "textHints"));
            idNames.addAll(JsonUtil.strList(src, "idNames"));
            ensureVoiceModeIdNames.addAll(JsonUtil.strList(src, "ensureVoiceModeIdNames"));
            switchHints.addAll(JsonUtil.strList(src, "switchHints"));
            if (switchHints.isEmpty()) {
                // 只认「切到语音」的描述。绝不能写“键盘”——那是反向操作的按钮，
                // 在语音模式下点它会把界面切成键盘，正好把要用的按钮弄没。
                switchHints.add("切换到语音输入");
                switchHints.add("切换到语音");
                switchHints.add("语音输入");
                switchHints.add("语音键盘");
            }
            longPressExtraMs = JsonUtil.intVal(src, "longPressExtraMs", 500);
            longStripFallback = JsonUtil.boolVal(src, "longStripFallback", true);
        }

        public boolean needsToggle() {
            return !ensureVoiceModeIdNames.isEmpty() || !switchHints.isEmpty();
        }
    }
}
