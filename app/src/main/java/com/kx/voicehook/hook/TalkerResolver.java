package com.kx.voicehook.hook;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import com.kx.voicehook.core.AppConfig;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 解析当前聊天会话的 talker（微信 wxid / 群 xxx@chatroom，QQ uin）。
 *
 * <h3>1.0.5 的定位思路</h3>
 *
 * 前几版按「字段名像不像 talker」找，微信混淆后字段名全是 a/b/c，必然找不到。
 * 而且微信把会话状态放在 <b>管理器单例的静态字段</b>、<b>消息列表容器</b>、
 * <b>androidx Fragment 的 arguments</b> 里 —— 前几版恰好把这三类全跳过了：
 *
 * <ul>
 *   <li>BAD_TYPE 黑名单里有 Manager/Storage/Msg/Message/Item → 直接把存放会话的类排除；</li>
 *   <li>遇到 static 字段一律 continue；</li>
 *   <li>Collection / Map 不下钻；</li>
 *   <li>Fragment 只问 {@code activity.getFragmentManager()}（framework），
 *       微信 8.x 是 androidx，这个调用永远返回空表。</li>
 * </ul>
 *
 * 现在改成「值长什么样 + 广度足够」：
 * <ol>
 *   <li>接口文件 intentKeys（最高分）</li>
 *   <li>Intent extras 全量（含 onCreate 时缓存的副本）</li>
 *   <li>androidx / framework Fragment arguments</li>
 *   <li>对象图广度扫描：实例字段 + 静态字段 + 容器 + 深度 4</li>
 *   <li>无参 getter 探测</li>
 * </ol>
 *
 * 值形态分：wxid_xxx / xxx@chatroom = 60，gh_xxx = 40，纯数字 uin = 15，普通 id = 6。
 * 字段名带 self/my/login/account 的降权（那是自己的账号，不是聊天对象）。
 */
public final class TalkerResolver {

    /** 解析结果（talker + 来源 + 会话类型） */
    public static final class Result {
        public static final Result EMPTY = new Result("", "", 0);

        public final String talker;
        public final String source;
        public final int chatType;

        Result(String talker, String source, int chatType) {
            this.talker = talker == null ? "" : talker;
            this.source = source == null ? "" : source;
            this.chatType = chatType;
        }

        public boolean ok() {
            return talker.length() > 0;
        }

        public String describe() {
            return ok() ? talker + "  ←  " + source : "";
        }
    }

    // ---------------- 值形态 ----------------

    private static final Pattern P_CHATROOM =
            Pattern.compile("(?i)^[a-z0-9_\\-@\\.]{3,80}@(chatroom|openim|im)$");
    private static final Pattern P_WXID = Pattern.compile("(?i)^wxid_[a-z0-9_\\-]{3,64}$");
    private static final Pattern P_GH = Pattern.compile("(?i)^gh_[a-z0-9_]{3,48}$");
    private static final Pattern P_UIN = Pattern.compile("^\\d{5,12}$");
    private static final Pattern P_ID = Pattern.compile("^[A-Za-z0-9_\\-\\.]{5,64}$");

    /** 字段/方法名带这些词 → 大概率就是会话 id */
    private static final Pattern F_TALKER = Pattern.compile(
            "(?i)(talker|chat_?user|chat_?name|username|user_?name|peer_?uin|session_?id)");
    private static final Pattern F_CHAT = Pattern.compile("(?i)(chat|conversation|aio|contact)");

    /** 字段名带这些词 → 是自己（登录账号/个人资料），要降权，绝不能当发送对象 */
    private static final Pattern F_SELF = Pattern.compile(
            "(?i)(self|my_?user|my_?name|my_?uin|login|account|userinfo|user_?info|profile|owner|alias)");

    /** 无参 getter 探测名单 */
    private static final Pattern M_PROBE = Pattern.compile(
            "(?i)^get(chat)?(talker|chat_?user|chat_?name|username|user_?name|peer_?uin|uin|session_?id)$");

    /**
     * 真正不要下钻的类型（会爆栈/爆内存的 UI 与线程对象）。
     * 注意：Manager / Storage / Msg / Message / Item 一律不排除 —— 微信的会话就在这些类里。
     */
    private static final Pattern BAD_TYPE = Pattern.compile(
            "(?i).*(Adapter|BaseAdapter|RecyclerView|View|Layout|Drawable|Bitmap|Thread|"
                    + "Handler|Looper|Cursor|Animator|Paint|Typeface|Window|Dialog|FragmentManager).*");

    private static final int MAX_DEPTH = 4;
    private static final int MAX_OBJECTS = 800;
    private static final int MAX_COLLECTION = 6;

    /** 最近一次解析的诊断摘要（未识别时写进日志，便于定位） */
    private static volatile String sLastDiag = "";

    private TalkerResolver() {
    }

    public static String lastDiag() {
        return sLastDiag;
    }

    public static String resolveTalker(Activity activity, AppConfig.Talker rule) {
        return resolve(activity, rule).talker;
    }

    public static int resolveChatType(Activity activity, AppConfig.Talker rule) {
        return resolve(activity, rule).chatType;
    }

    public static Result resolve(Activity activity, AppConfig.Talker rule) {
        return resolve(activity, rule, null);
    }

    /**
     * @param cachedExtras Activity 第一次 handleResume 时缓存的 extras 副本。
     *                     微信在 onNewIntent 后可能改写/清空 intent，缓存一份避免“刚进来能认、片刻后认不到”。
     */
    public static Result resolve(Activity activity, AppConfig.Talker rule, Bundle cachedExtras) {
        // 固定会话优先级最高：配置里写了 talker.fixedTalker 就完全不解析当前页面，
        // 保证测试时稳定发到 filehelper，不受 intent / fragment / 对象图误判影响。
        // 默认空字符串，不改变既有行为。
        if (rule != null && rule.fixedTalker != null && !rule.fixedTalker.isEmpty()) {
            sLastDiag = "固定会话(talker.fixedTalker)=" + rule.fixedTalker;
            return new Result(rule.fixedTalker, "配置固定会话",
                    guessChatType(rule.fixedTalker, null, rule));
        }
        if (activity == null) {
            return Result.EMPTY;
        }
        Best best = new Best();
        Diag diag = new Diag();

        Intent intent = safeIntent(activity);
        Bundle extras = safeExtras(intent);
        if ((extras == null || extras.isEmpty()) && cachedExtras != null && !cachedExtras.isEmpty()) {
            extras = cachedExtras;
            diag.note("extras 用缓存副本");
        }

        // ① 配置里的 intent key（最高优先级）
        if (extras != null && rule != null && rule.intentKeys != null) {
            for (String key : rule.intentKeys) {
                consider(best, diag, extras.get(key), 100 + nameScore(key), "intent." + key, 999);
            }
        }

        // ② extras 全量扫描
        if (extras != null) {
            for (String key : extras.keySet()) {
                consider(best, diag, extras.get(key), 40 + nameScore(key), "intent*." + key, 999);
            }
        }

        if (best.score < 100) {
            // ③ Fragment arguments（androidx + framework 都问）
            List<Object> fragments = fragmentsOf(activity, diag);
            for (Object fragment : fragments) {
                Bundle args = argsOf(fragment);
                if (args == null) {
                    continue;
                }
                for (String key : args.keySet()) {
                    consider(best, diag, args.get(key), 60 + nameScore(key),
                            "fragment." + simpleName(fragment) + "." + key, 999);
                }
            }

            // ④ 对象图广度扫描
            IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
            IdentityHashMap<Class<?>, Boolean> statics = new IdentityHashMap<>();
            scan(activity, 0, best, diag, seen, statics, "activity");
            probeGetter(activity, 0, best, diag, "activity");
            for (Object fragment : fragments) {
                scan(fragment, 1, best, diag, seen, statics, "fragment:" + simpleName(fragment));
                probeGetter(fragment, 1, best, diag, "fragment:" + simpleName(fragment));
            }

            // ⑤ 方法探测（getTalker() 之类）
            if (rule != null && rule.methodNames != null) {
                for (String name : rule.methodNames) {
                    consider(best, diag, invokeString(activity, name), 90,
                            "method." + name, 999);
                }
            }
        }

        sLastDiag = diag.brief(best);

        if (!best.ok()) {
            return Result.EMPTY;
        }
        return new Result(best.value, best.source, guessChatType(best.value, extras, rule));
    }

    private static int guessChatType(String talker, Bundle extras, AppConfig.Talker rule) {
        if (talker != null && P_CHATROOM.matcher(talker).matches()) {
            return 1;
        }
        if (extras != null && rule != null && rule.chatTypeIntentKey != null) {
            try {
                int type = extras.getInt(rule.chatTypeIntentKey, -1);
                if (type >= 0) {
                    return type;
                }
            } catch (Throwable ignored) {
            }
        }
        return rule == null ? 0 : rule.defaultChatType;
    }

    // ---------------- 打分 ----------------

    private static final class Best {
        String value;
        String source;
        int score = -1;

        boolean ok() {
            return value != null && value.length() > 0;
        }
    }

    private static void consider(Best best, Diag diag, Object raw, int base, String source, int cap) {
        String value = stringOf(raw);
        if (value == null) {
            return;
        }
        int vs = valueScore(value);
        if (vs < 0) {
            return;
        }
        int score = base + vs;
        // 自己的账号降权：selfUsername / myUser / loginName 之类
        if (F_SELF.matcher(lastSegment(source)).find()) {
            score -= 40;
        }
        // 弱特征（长得像 id 但没有强前缀）+ 弱来源 → 降权，避免把 msgId / 时间戳当会话
        if (vs < 30 && base < 30) {
            score -= 10;
        }
        if (score > cap) {
            score = cap;
        }
        diag.offer(source, value, score);
        if (score < 40) {
            return;
        }
        if (score > best.score) {
            best.score = score;
            best.value = value;
            best.source = source + "(score=" + score + ")";
        }
    }

    /** 值的形态分；< 0 表示明确不是会话 id */
    private static int valueScore(String value) {
        String v = value.trim();
        if (v.length() < 2 || v.length() > 96) {
            return -1;
        }
        if (v.equals("0") || v.equalsIgnoreCase("null") || v.equalsIgnoreCase("true")
                || v.equalsIgnoreCase("false")) {
            return -1;
        }
        if (v.indexOf(' ') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\t') >= 0) {
            return -1;
        }
        if (v.indexOf('/') >= 0 || v.indexOf('\\') >= 0) {
            return -1;
        }
        String lower = v.toLowerCase(Locale.ROOT);
        if (lower.contains("http") || lower.contains("://")) {
            return -1;
        }
        if (v.contains(".")) {
            // 包名 / 类名 / 文件名 / 域名一律不是 talker（wxid 不含点）
            return -1;
        }
        if (v.contains("#") || v.contains("{") || v.contains("[") || v.contains(":")
                || v.contains("\"") || v.contains("=") || v.contains(",")) {
            return -1;
        }
        if (P_CHATROOM.matcher(v).matches()) {
            return 60;
        }
        if (P_WXID.matcher(v).matches()) {
            return 60;
        }
        if (P_GH.matcher(v).matches()) {
            return 40;
        }
        if (P_UIN.matcher(v).matches()) {
            // 纯数字：uin 可能，但 msgId / 时间戳也可能是，给低分靠来源分救
            return 15;
        }
        if (P_ID.matcher(v).matches()) {
            return 6;
        }
        return -1;
    }

    private static int nameScore(String key) {
        if (key == null || key.isEmpty()) {
            return 0;
        }
        String k = key.toLowerCase(Locale.ROOT);
        if (F_TALKER.matcher(k).find()) {
            return 45;
        }
        if (F_CHAT.matcher(k).find()) {
            return 15;
        }
        return 0;
    }

    // ---------------- 对象图扫描 ----------------

    private static void scan(Object node, int depth, Best best, Diag diag,
                             IdentityHashMap<Object, Boolean> seen,
                             IdentityHashMap<Class<?>, Boolean> statics, String path) {
        if (node == null || depth > MAX_DEPTH || seen.size() > MAX_OBJECTS) {
            return;
        }
        if (seen.put(node, Boolean.TRUE) != null) {
            return;
        }

        // 容器：聊天的消息列表就藏在这里（第一条 item 的 talker 就是会话 id）
        if (node instanceof Collection) {
            int i = 0;
            for (Object item : (Collection<?>) node) {
                if (i++ >= MAX_COLLECTION || seen.size() > MAX_OBJECTS) {
                    break;
                }
                scan(item, depth + 1, best, diag, seen, statics, path + "[" + (i - 1) + "]");
            }
            return;
        }
        if (node instanceof Map) {
            int i = 0;
            for (Object item : ((Map<?, ?>) node).values()) {
                if (i++ >= MAX_COLLECTION || seen.size() > MAX_OBJECTS) {
                    break;
                }
                scan(item, depth + 1, best, diag, seen, statics, path + "{val}");
            }
            return;
        }
        if (node instanceof CharSequence || node instanceof Number
                || node instanceof Boolean || node.getClass().isArray()) {
            return;
        }

        for (Class<?> cls = node.getClass(); cls != null && cls != Object.class;
             cls = cls.getSuperclass()) {
            String cn = cls.getName();
            if (!isScanClass(cn)) {
                break;
            }
            scanFields(cls, node, depth, best, diag, seen, statics, path);
        }
    }

    private static void scanFields(Class<?> cls, Object node, int depth, Best best, Diag diag,
                                   IdentityHashMap<Object, Boolean> seen,
                                   IdentityHashMap<Class<?>, Boolean> statics, String path) {
        Field[] fields;
        try {
            fields = cls.getDeclaredFields();
        } catch (Throwable t) {
            return;
        }
        for (Field field : fields) {
            try {
                if (field.isSynthetic()) {
                    continue;
                }
                Class<?> type = field.getType();
                if (type.isPrimitive()) {
                    continue;
                }
                field.setAccessible(true);
                String name = field.getName();

                if (Modifier.isStatic(field.getModifiers())) {
                    // 静态字段单独处理（每个类只扫一次）：微信把当前会话放在管理器单例的静态字段里
                    if (statics.put(cls, Boolean.TRUE) == null) {
                        scanStatics(cls, best, diag, statics, path + "::" + cls.getSimpleName());
                    }
                    continue;
                }

                Object value = field.get(node);
                if (value == null) {
                    continue;
                }
                if (value instanceof CharSequence || value instanceof Number) {
                    // 实例字段可信度高于静态字段：微信里实例字段基本就是“本页面的会话”
                    consider(best, diag, value, 20 + nameScore(name) - depth * 4,
                            path + "." + name, 999);
                    continue;
                }
                if (!descendable(value)) {
                    continue;
                }
                scan(value, depth + 1, best, diag, seen, statics, path + "." + name);
                probeGetter(value, depth + 1, best, diag, path + "." + name);
            } catch (Throwable ignored) {
                // 字段访问失败（混淆 / 隐藏 API / 安全异常）直接跳过
            }
        }
    }

    /**
     * 管理器单例的静态字段：分上限 55，永远不盖过实例字段（实例字段能拿 100+）。
     * 这样既能命中“会话存在全局管理器”的机型，又不会被别的静态缓存带偏。
     */
    private static void scanStatics(Class<?> cls, Best best, Diag diag,
                                    IdentityHashMap<Class<?>, Boolean> statics, String path) {
        Field[] fields;
        try {
            fields = cls.getDeclaredFields();
        } catch (Throwable t) {
            return;
        }
        for (Field field : fields) {
            try {
                if (!Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }
                Class<?> type = field.getType();
                if (type != String.class && type != CharSequence.class
                        && type != int.class && type != long.class) {
                    continue;
                }
                if (type.isPrimitive() && Modifier.isFinal(field.getModifiers())) {
                    continue; // 常量（如 "Chat_User"）没意义
                }
                field.setAccessible(true);
                Object value = field.get(null);
                if (value == null) {
                    continue;
                }
                consider(best, diag, value, 14 + nameScore(field.getName()),
                        "static:" + cls.getSimpleName() + "." + field.getName(), 55);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 允许下钻的对象：宿主自己的类 + androidx 的 Fragment（微信 UI 用 androidx） */
    private static boolean descendable(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Class || value instanceof ClassLoader) {
            return false;
        }
        Class<?> cls = value.getClass();
        if (cls.isArray() || cls.isPrimitive()) {
            return false;
        }
        String name = cls.getName();
        if (!isScanClass(name)) {
            return false;
        }
        // 容器单独处理，这里放行
        if (value instanceof Collection || value instanceof Map) {
            return true;
        }
        return !BAD_TYPE.matcher(cls.getSimpleName()).matches();
    }

    private static boolean isScanClass(String cn) {
        return cn.startsWith("com.tencent") || cn.startsWith("androidx.fragment");
    }

    /** 对宿主对象做一次无参 getter 探测：getTalker() / getUsername() / getPeerUin() ... */
    private static void probeGetter(Object target, int depth, Best best, Diag diag, String path) {
        if (target == null || depth > MAX_DEPTH) {
            return;
        }
        Method[] methods;
        try {
            methods = target.getClass().getMethods();
        } catch (Throwable t) {
            return;
        }
        int probes = 0;
        for (Method method : methods) {
            if (probes >= 4) {
                break;
            }
            try {
                if (method.getParameterTypes().length != 0) {
                    continue;
                }
                Class<?> rt = method.getReturnType();
                if (rt != String.class && rt != CharSequence.class
                        && rt != int.class && rt != long.class) {
                    continue;
                }
                if (!M_PROBE.matcher(method.getName()).matches()) {
                    continue;
                }
                probes++;
                method.setAccessible(true);
                Object value = method.invoke(target);
                consider(best, diag, value, 25 + nameScore(method.getName()) - depth * 4,
                        path + "." + method.getName() + "()", 999);
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------- 诊断 ----------------

    /** 记录候选与扫描规模，未识别时把摘要写进日志 */
    private static final class Diag {
        private final Map<String, int[]> top = new LinkedHashMap<>();
        private final Map<String, String> values = new LinkedHashMap<>();
        private int offered;
        private final StringBuilder notes = new StringBuilder();

        void note(String text) {
            if (notes.length() > 0) {
                notes.append(';');
            }
            notes.append(text);
        }

        void offer(String source, String value, int score) {
            offered++;
            String key = source;
            int[] old = top.get(key);
            if (old == null || old[0] < score) {
                top.put(key, new int[]{score});
                values.put(key, value);
            }
        }

        String brief(Best best) {
            StringBuilder sb = new StringBuilder();
            sb.append("扫描候选=").append(offered);
            if (best.ok()) {
                sb.append(" 命中=").append(best.value).append('@').append(best.score);
            }
            sb.append(" | top:");
            int n = 0;
            for (Map.Entry<String, int[]> e : top.entrySet()) {
                if (n++ >= 6) {
                    break;
                }
                sb.append(' ').append(e.getKey()).append('=').append(values.get(e.getKey()))
                        .append('(').append(e.getValue()[0]).append(')');
            }
            if (notes.length() > 0) {
                sb.append(" | ").append(notes);
            }
            return sb.toString();
        }
    }

    // ---------------- 基础设施 ----------------

    private static Intent safeIntent(Activity activity) {
        try {
            return activity.getIntent();
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bundle safeExtras(Intent intent) {
        try {
            return intent == null ? null : intent.getExtras();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 同时取 androidx 与 framework 的 Fragment。
     *
     * 微信 8.x 的聊天页是 androidx FragmentActivity，{@code activity.getFragmentManager()}
     * 返回的是 framework 的 FragmentManager（空的），所以旧版这条路径永远拿不到东西。
     */
    private static List<Object> fragmentsOf(Activity activity, Diag diag) {
        List<Object> out = new ArrayList<>();
        try {
            android.app.FragmentManager fm = activity.getFragmentManager();
            List<android.app.Fragment> list = fm == null ? null : fm.getFragments();
            if (list != null) {
                out.addAll(list);
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = activity.getClass().getMethod("getSupportFragmentManager");
            m.setAccessible(true);
            Object fm = m.invoke(activity);
            if (fm != null) {
                Method get = fm.getClass().getMethod("getFragments");
                get.setAccessible(true);
                Object list = get.invoke(fm);
                if (list instanceof List) {
                    for (Object o : (List<?>) list) {
                        if (o != null) {
                            out.add(o);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        if (out.isEmpty()) {
            diag.note("无 Fragment");
        } else {
            diag.note("Fragment=" + out.size());
        }
        return out;
    }

    private static Bundle argsOf(Object fragment) {
        if (fragment == null) {
            return null;
        }
        try {
            Method get = fragment.getClass().getMethod("getArguments");
            get.setAccessible(true);
            Object v = get.invoke(fragment);
            return v instanceof Bundle ? (Bundle) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String stringOf(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof CharSequence) {
            String s = raw.toString().trim();
            return s.isEmpty() ? null : s;
        }
        if (raw instanceof Number) {
            // QQ 的 uin 常以 long 形式塞进 extras
            return String.valueOf(((Number) raw).longValue());
        }
        return null;
    }

    private static String invokeString(Object target, String name) {
        if (target == null || name == null || name.isEmpty()) {
            return null;
        }
        for (Class<?> cls = target.getClass(); cls != null && cls != Object.class;
             cls = cls.getSuperclass()) {
            try {
                Method method = cls.getDeclaredMethod(name);
                method.setAccessible(true);
                return stringOf(method.invoke(target));
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static String lastSegment(String source) {
        if (source == null) {
            return "";
        }
        int idx = Math.max(source.lastIndexOf('.'), source.lastIndexOf('['));
        return idx < 0 ? source : source.substring(idx + 1);
    }

    private static String simpleName(Object o) {
        if (o == null) {
            return "?";
        }
        String n = o.getClass().getName();
        int idx = n.lastIndexOf('.');
        return idx < 0 ? n : n.substring(idx + 1);
    }
}
