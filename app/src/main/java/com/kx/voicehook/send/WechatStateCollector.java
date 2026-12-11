package com.kx.voicehook.send;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.HostEnv;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/**
 * 微信语音链路全状态采集器（1.0.75，彻底逆向打法）。
 *
 * <p>参照 QQ 图片 PicElement diff 破局的成功经验：不再逐点猜修，
 * 而是把微信「正常按住说话录音发送」的完整内部状态抓出来，与注入发送的
 * 状态逐字段 diff，「正常有值我们为 0/null」的字段就是首传中止嫌疑人清单。
 *
 * <p>采集项：
 * <ul>
 * <li><b>a. e1 全方法轨迹</b>：{@code w81.e1}（VoiceLogic）所有方法的调用序列，
 *     start/finish 之间微信自己做了什么一目了然；注入窗口内调用打 [inject] 标签；</li>
 * <li><b>b. d1 记录全字段</b>：voiceinfo（w81.d1）在读取点被访问时全字段 dump，
 *     注入样本自动与最近一条正常样本逐字段 diff；</li>
 * <li><b>c. MsgInfo（f9）全字段</b>：状态写入点全字段 dump + diff（配合
 *     UploadFailureWatcher 的 s1 hook 调用）；</li>
 * <li><b>d. 语音上传 NetScene</b>：vp4.c 构造器 hook——正常录音时它怎么被创建、
 *     参数是什么；我们发送时它有没有被创建（没被创建 = 失败在更早阶段）。</li>
 * </ul>
 *
 * <p>注入窗口：doSend 全程（同步）+ 15s 宽限（异步队列线程里的 s1/场景创建
 * 也大概率落在窗口内）。宽限期内用户恰好手动录音会被误标为注入——概率低，
 * 且 diff 引擎以「正常样本」为基准只被非窗口样本覆盖，误标只影响单条日志。
 */
public final class WechatStateCollector {

    private static volatile boolean sInstalled;
    private static volatile boolean sInjectMarked;
    private static volatile long sInjectWindowUntil;

    /** 每类快照的正常样本基准（kind -> 字段名 -> 值） */
    private static final Map<String, Map<String, String>> sRefSnapshots =
            new LinkedHashMap<>();

    /** e1 轨迹与 f9 dump 的限流 */
    private static final AtomicInteger sTraceLines = new AtomicInteger();
    private static final AtomicInteger sF9Dumps = new AtomicInteger();

    private static final int TRACE_LINE_CAP = 500;
    private static final int F9_DUMP_CAP = 80;
    private static final long INJECT_GRACE_MS = 15_000L;
    private static final int MAX_FIELDS = 150;
    private static final int MAX_DIFF_LINES = 60;
    private static final int MAX_STR = 80;

    private WechatStateCollector() {
    }

    /** doSend 进入时开窗，finally 里 {@link #markInject(boolean)} 关窗 */
    public static void markInject(boolean on) {
        if (on) {
            sInjectMarked = true;
            sInjectWindowUntil = System.currentTimeMillis() + INJECT_GRACE_MS;
            LogX.i("[采集] 注入窗口开启（15s 宽限）: 期间 e1/d1/f9 状态写入将打 [inject] 标签");
        } else {
            sInjectMarked = false;
        }
    }

    /** 当前是否处于注入窗口（标记中 或 关窗后 15s 宽限内） */
    public static boolean isInjectActive() {
        if (sInjectMarked) {
            return true;
        }
        return System.currentTimeMillis() < sInjectWindowUntil;
    }

    /**
     * 安装全部采集 hook（幂等）。e1Cls 即 w81.e1（VoiceLogic），可能为 null
     * （适配失败时只装 f9/场景监视器，不影响发送）。
     */
    public static synchronized void install(Class<?> e1Cls) {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        if (e1Cls != null) {
            installE1Trace(e1Cls);
        } else {
            LogX.w("[采集] e1 类未解析，轨迹采集跳过（不影响其余采集项）");
        }
        hookVfsUploadScene();
    }

    // ---------------- a. e1 全方法轨迹 ----------------

    /**
     * hook e1 全部声明方法（含静态/私有），before-hook 打调用序列：
     * [inject|normal] #序号 类名.方法名 参数摘要。限 {@value #TRACE_LINE_CAP} 行防刷屏。
     */
    private static void installE1Trace(final Class<?> e1Cls) {
        try {
            int hooked = 0;
            for (final Method m : e1Cls.getDeclaredMethods()) {
                if (m.isSynthetic()) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            traceCall(e1Cls, m, param.args);
                        }
                    });
                    hooked++;
                } catch (Throwable ignored) {
                }
            }
            LogX.i("[采集] e1 全方法轨迹已挂: " + e1Cls.getName() + " 方法数=" + hooked
                    + "（限 " + TRACE_LINE_CAP + " 行；[inject]=注入窗口内 [normal]=宿主正常链路）");
        } catch (Throwable t) {
            LogX.w("[采集] e1 轨迹安装失败（不影响发送）: " + t);
        }
    }

    private static void traceCall(Class<?> e1Cls, Method m, Object[] args) {
        try {
            if (sTraceLines.incrementAndGet() > TRACE_LINE_CAP) {
                return;
            }
            StringBuilder sb = new StringBuilder("[e1-trace][")
                    .append(isInjectActive() ? "inject" : "normal").append("] #")
                    .append(sTraceLines.get()).append(' ')
                    .append(e1Cls.getSimpleName()).append('.').append(m.getName()).append('(');
            if (args != null) {
                for (int i = 0; i < args.length; i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append(shortVal(args[i]));
                }
            }
            sb.append(')');
            LogX.i(sb.toString());
        } catch (Throwable ignored) {
        }
    }

    // ---------------- b/c. d1/f9 全字段快照 + 自动 diff ----------------

    /**
     * 记录对象全字段快照。非注入样本成为该 kind 的「正常样本基准」；
     * 注入样本自动与基准逐字段 diff，「正常有值我们为 0/null」的字段标 ★嫌疑人。
     *
     * @param kind   快照类别（"d1" / "f9"）
     * @param idDesc 标识描述（fileName 或 s1 状态值）
     * @param obj    被采集对象
     * @param isOurs 是否注入窗口内产生
     */
    public static void snapshotRecord(String kind, String idDesc, Object obj, boolean isOurs) {
        try {
            if (obj == null) {
                return;
            }
            Map<String, String> fields = dumpFields(obj);
            fields.put("_id", idDesc == null ? "?" : idDesc);
            if (!isOurs) {
                synchronized (sRefSnapshots) {
                    sRefSnapshots.put(kind, fields);
                }
                LogX.i("[正常样本] " + kind + " " + idDesc + " 全字段 " + fields.size()
                        + " 项（成为 diff 基准）: " + compact(fields));
            } else {
                Map<String, String> ref;
                synchronized (sRefSnapshots) {
                    ref = sRefSnapshots.get(kind);
                }
                if (ref == null) {
                    LogX.w("[注入样本] " + kind + " " + idDesc
                            + " 全字段: " + compact(fields)
                            + "（尚无正常样本基准，请先正常录一条语音再发注入样本）");
                } else {
                    diffAgainstRef(kind, idDesc, ref, fields);
                }
            }
        } catch (Throwable t) {
            LogX.w("[采集] " + kind + " 快照失败: " + t);
        }
    }

    /** 逐字段 diff：只输出有差异的字段，按嫌疑等级分级 */
    private static void diffAgainstRef(String kind, String idDesc,
                                       Map<String, String> ref, Map<String, String> ours) {
        int lines = 0;
        StringBuilder suspects = new StringBuilder();
        StringBuilder diffs = new StringBuilder();
        for (Map.Entry<String, String> e : ref.entrySet()) {
            if (lines > MAX_DIFF_LINES) {
                break;
            }
            String name = e.getKey();
            if ("_id".equals(name)) {
                continue;
            }
            String refVal = e.getValue();
            String ourVal = ours.get(name);
            if (refVal.equals(ourVal)) {
                continue;
            }
            boolean refDefault = isDefault(refVal);
            boolean ourDefault = ourVal == null || isDefault(ourVal);
            if (refDefault && ourDefault) {
                continue;   // 两边都是默认值，等价
            }
            if (ourDefault) {
                // 正常有值我们为 0/null —— 首传中止嫌疑人
                suspects.append(' ').append(name).append(": 正常=").append(refVal)
                        .append(" 我们=").append(ourVal == null ? "字段不存在" : ourVal);
                lines++;
            } else {
                diffs.append(' ').append(name).append(": 正常=").append(refVal)
                        .append(" 我们=").append(ourVal);
                lines++;
            }
        }
        // 注入侧独有的非默认字段（正常没有的我们写了值，也是疑点）
        StringBuilder extra = new StringBuilder();
        for (Map.Entry<String, String> e : ours.entrySet()) {
            if ("_id".equals(e.getKey()) || isDefault(e.getValue())) {
                continue;
            }
            if (!ref.containsKey(e.getKey())) {
                extra.append(' ').append(e.getKey()).append('=').append(e.getValue());
            }
        }
        if (suspects.length() == 0 && diffs.length() == 0 && extra.length() == 0) {
            LogX.i("[diff] " + kind + " " + idDesc + " 与正常样本逐字段比对：无差异");
            return;
        }
        if (suspects.length() > 0) {
            LogX.w("【" + kind + " diff】★首传嫌疑人（正常有值我们为0/null）" + idDesc + ":"
                    + suspects);
        }
        if (diffs.length() > 0) {
            LogX.w("【" + kind + " diff】普通差异 " + idDesc + ":" + diffs);
        }
        if (extra.length() > 0) {
            LogX.w("【" + kind + " diff】注入侧新增字段 " + idDesc + ":" + extra);
        }
        LogX.i("[diff] " + kind + " " + idDesc + " 注入样本全字段: " + compact(ours));
    }

    private static boolean isDefault(String v) {
        return v == null || v.isEmpty() || "0".equals(v) || "false".equals(v)
                || "null".equals(v) || "0.0".equals(v);
    }

    /** 全字段 dump：基本类型/Boxed/String 取值，byte[] 取长度，其余取类型名 */
    private static Map<String, String> dumpFields(Object obj) {
        Map<String, String> out = new LinkedHashMap<>();
        int shown = 0;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class
                && shown < MAX_FIELDS; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (shown >= MAX_FIELDS || Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    out.put(c.getSimpleName() + "." + f.getName(), fieldVal(f.get(obj)));
                    shown++;
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }

    private static String fieldVal(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof String) {
            String s = (String) v;
            return s.length() > MAX_STR ? s.substring(0, MAX_STR) + "…" : s;
        }
        if (v instanceof Number || v instanceof Boolean || v instanceof Character) {
            return String.valueOf(v);
        }
        if (v instanceof byte[]) {
            byte[] b = (byte[]) v;
            return "byte[" + b.length + "]";
        }
        if (v instanceof Map || v instanceof java.util.Collection) {
            return v.getClass().getSimpleName() + "(size=" + sizeOf(v) + ")";
        }
        String s = String.valueOf(v);
        if (s.length() <= 40 && !s.contains(v.getClass().getName() + "@")) {
            return v.getClass().getSimpleName() + "(" + s + ")";
        }
        return v.getClass().getName();
    }

    private static int sizeOf(Object v) {
        if (v instanceof Map) {
            return ((Map<?, ?>) v).size();
        }
        if (v instanceof java.util.Collection) {
            return ((java.util.Collection<?>) v).size();
        }
        return -1;
    }

    private static String shortVal(Object v) {
        if (v == null) {
            return "null";
        }
        String s = String.valueOf(v);
        return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    private static String compact(Map<String, String> fields) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Map.Entry<String, String> e : fields.entrySet()) {
            if (n++ >= 30) {
                sb.append(" …(其余 ").append(fields.size() - 30).append(" 项略)");
                break;
            }
            if (n > 1) {
                sb.append(' ');
            }
            sb.append(e.getKey()).append('=').append(shortVal(e.getValue()));
        }
        return sb.toString();
    }

    // ---------------- d. 语音上传 NetScene（vp4.c）监视 ----------------

    /**
     * hook 语音上传 NetScene（com.tencent.mm.vfs.vp4.c）全部构造器：
     * 正常录音时它怎么被创建、参数是什么；我们发送时有没有被创建
     * （没被创建 = 失败发生在更早阶段，比如 voiceinfo 校验不过）。
     * 类名找不到时打 w 提示，不阻塞其余采集。
     */
    private static void hookVfsUploadScene() {
        String[] candidates = {
                "com.tencent.mm.vfs.vp4.c",
        };
        for (final String name : candidates) {
            try {
                ClassLoader cl = HostEnv.cl();
                Class<?> sceneCls = Class.forName(name, false, cl);
                XposedBridge.hookAllConstructors(sceneCls, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            LogX.w("[上传场景创建][" + (isInjectActive() ? "inject" : "normal")
                                    + "] " + name + " ctor args=" + Arrays.toString(param.args));
                        } catch (Throwable ignored) {
                        }
                    }
                });
                LogX.i("[采集] 语音上传场景监视已挂: " + name
                        + "（构造器；正常录音时应被创建，我们发送时若无则失败在更早阶段）");
                return;
            } catch (ClassNotFoundException ignored) {
                // 尝试下一个候选
            } catch (Throwable t) {
                LogX.w("[采集] 上传场景监视失败 " + name + ": " + t);
                return;
            }
        }
        LogX.w("[采集] 未找到语音上传场景类 com.tencent.mm.vfs.vp4.c"
                + "（版本混淆名可能不同），场景创建监视跳过");
    }

    // ---------------- 异常 cause 全链 dump ----------------

    /**
     * 把 InvocationTargetException 的 cause 全链带完整栈帧打出来——
     * VFS OutputStream 拒绝写入的真实原因可能一行就破案（1.0.75 补刀）。
     */
    public static void dumpCauseChain(String label, Throwable t) {
        try {
            Throwable cur = t;
            int depth = 0;
            while (cur != null && depth < 6) {
                StringBuilder sb = new StringBuilder("[异常链] ").append(label)
                        .append(" [").append(depth).append("] ")
                        .append(cur.getClass().getName()).append(": ")
                        .append(cur.getMessage());
                LogX.w(sb.toString());
                StackTraceElement[] st = cur.getStackTrace();
                for (int i = 0; i < st.length && i < 10; i++) {
                    LogX.w("    at " + st[i]);
                }
                cur = cur.getCause();
                depth++;
            }
        } catch (Throwable ignored) {
        }
    }
}
