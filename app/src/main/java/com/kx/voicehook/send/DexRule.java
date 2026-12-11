package com.kx.voicehook.send;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 声明式 dex 适配规则引擎。
 *
 * <p>把 DexResolver 里原本硬编码的「锚点 + 类筛选 + 方法签名」全部数据化：
 * 规则来自接口文件 {@code apps.wechat.adapt}，新版本微信只需改 JSON 热生效，不用重编译。
 *
 * <p><b>类型模式</b>（{@link #typeMatches(Class, String)}）：
 * <ul>
 *   <li>{@code *} / {@code any} —— 任意类型</li>
 *   <li>{@code object} —— 任意非基本类型</li>
 *   <li>{@code String/int/boolean/long/void/short/byte/float/double/char} —— 基本或包装类型</li>
 *   <li>{@code com.xxx.Yyy} —— 精确类名（也接受简单名）</li>
 *   <li>{@code com.xxx.*} —— 包名前缀匹配</li>
 * </ul>
 *
 * <p><b>方法规则</b>：
 * <ul>
 *   <li>{@code return} —— 返回类型模式，字符串或数组（数组=任一匹配）</li>
 *   <li>{@code params} —— 从 0 位起的前缀参数模式数组</li>
 *   <li>{@code minParams/maxParams} —— 参数个数范围</li>
 *   <li>{@code anyParam} —— 要求至少一个参数匹配该模式</li>
 *   <li>{@code paramAt} —— 指定下标参数的类型约束（对象 key 为字符串下标）</li>
 *   <li>{@code exclude} —— 排除被另一条同名规则选中的方法（如 path 排除 startRecord）</li>
 * </ul>
 */
final class DexRule {

    private DexRule() {
    }

    // ---------------- 类型模式匹配 ----------------

    static boolean typeMatches(Class<?> t, String pattern) {
        if (pattern == null || pattern.isEmpty() || "*".equals(pattern) || "any".equals(pattern)) {
            return true;
        }
        if (t == null) {
            return false;
        }
        if ("object".equalsIgnoreCase(pattern)) {
            return !t.isPrimitive();
        }
        if ("primitive".equalsIgnoreCase(pattern)) {
            return t.isPrimitive();
        }
        if ("String".equals(pattern)) {
            return t == String.class;
        }
        if ("int".equals(pattern)) {
            return t == int.class || t == Integer.class;
        }
        if ("boolean".equals(pattern)) {
            return t == boolean.class || t == Boolean.class;
        }
        if ("long".equals(pattern)) {
            return t == long.class || t == Long.class;
        }
        if ("void".equals(pattern)) {
            return t == void.class || t == Void.class;
        }
        if ("short".equals(pattern)) {
            return t == short.class || t == Short.class;
        }
        if ("byte".equals(pattern)) {
            return t == byte.class || t == Byte.class;
        }
        if ("float".equals(pattern)) {
            return t == float.class || t == Float.class;
        }
        if ("double".equals(pattern)) {
            return t == double.class || t == Double.class;
        }
        if ("char".equals(pattern)) {
            return t == char.class || t == Character.class;
        }
        if (pattern.endsWith(".*")) {
            String prefix = pattern.substring(0, pattern.length() - 1);   // 保留末尾 '.'
            return t.getName().startsWith(prefix);
        }
        if (t.getName().equals(pattern)) {
            return true;
        }
        // 简单名匹配（配置写 MsgInfo 而实际是 com.tencent.mm.storage.MsgInfo）
        int dot = t.getName().lastIndexOf('.');
        return (dot < 0 ? t.getName() : t.getName().substring(dot + 1)).equals(pattern);
    }

    private static boolean returnMatches(Class<?> actual, Object retRule) {
        if (retRule == null) {
            return true;   // 未声明返回约束
        }
        if (retRule instanceof JSONArray) {
            JSONArray arr = (JSONArray) retRule;
            for (int i = 0; i < arr.length(); i++) {
                if (typeMatches(actual, arr.optString(i, ""))) {
                    return true;
                }
            }
            return false;
        }
        return typeMatches(actual, String.valueOf(retRule));
    }

    // ---------------- 类筛选 ----------------

    /** 类级布尔/前置条件（不含方法匹配），用于从锚点候选里粗筛 */
    static boolean classShapeMatches(DexAnchor.Candidate c, Class<?> cls, JSONObject classRule) {
        if (classRule == null) {
            return true;
        }
        if (Json.bool(classRule, "excludeInner", true) && c.className.contains("$$")) {
            return false;
        }
        if (Json.bool(classRule, "notAbstract", false) && c.isAbstract()) {
            return false;
        }
        return true;
    }

    // ---------------- 方法匹配 ----------------

    /**
     * 按声明式规则在类里找方法。找不到返回 null。
     *
     * @param rule      methods 下的方法规则对象
     * @param excluded  已被其他规则选中、需要排除的方法（可为 null）
     */
    static Method findMethod(Class<?> cls, JSONObject rule, Method excluded) {
        if (rule == null) {
            return null;
        }
        for (Method m : cls.getDeclaredMethods()) {
            if (excluded != null && m.equals(excluded)) {
                continue;
            }
            if (methodMatches(m, rule)) {
                return m;
            }
        }
        return null;
    }

    static boolean methodMatches(Method m, JSONObject rule) {
        if (!returnMatches(m.getReturnType(), rule.opt("return"))) {
            return false;
        }
        Class<?>[] params = m.getParameterTypes();
        int min = Json.intOf(rule, "minParams", params.length);
        int max = Json.intOf(rule, "maxParams", params.length);
        if (params.length < min || params.length > max) {
            return false;
        }
        JSONArray prefix = rule.optJSONArray("params");
        if (prefix != null) {
            int n = Math.min(prefix.length(), params.length);
            for (int i = 0; i < n; i++) {
                if (!typeMatches(params[i], prefix.optString(i, ""))) {
                    return false;
                }
            }
        }
        String anyParam = rule.optString("anyParam", "");
        if (!anyParam.isEmpty()) {
            boolean hit = false;
            for (Class<?> p : params) {
                if (typeMatches(p, anyParam)) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                return false;
            }
        }
        JSONObject paramAt = rule.optJSONObject("paramAt");
        if (paramAt != null) {
            java.util.Iterator<String> keys = paramAt.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                try {
                    int idx = Integer.parseInt(key);
                    if (idx >= params.length) {
                        return false;
                    }
                    if (!typeMatches(params[idx], paramAt.optString(key, ""))) {
                        return false;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return true;
    }

    /** 构造器匹配：目前只支持前缀参数模式数组 */
    static boolean ctorMatches(Constructor<?> ctor, JSONObject rule) {
        if (rule == null) {
            return true;
        }
        Class<?>[] params = ctor.getParameterTypes();
        JSONArray prefix = rule.optJSONArray("params");
        if (prefix == null) {
            return true;
        }
        int n = Math.min(prefix.length(), params.length);
        for (int i = 0; i < n; i++) {
            if (!typeMatches(params[i], prefix.optString(i, ""))) {
                return false;
            }
        }
        return true;
    }

    /** 按 nameHints 在类里找一个字段（用于 voiceRecord.duration 等增强角色） */
    static Field findField(Class<?> cls, JSONObject fieldRule) {
        if (fieldRule == null) {
            return null;
        }
        String type = fieldRule.optString("type", "");
        JSONArray hints = fieldRule.optJSONArray("nameHints");
        for (Field f : cls.getDeclaredFields()) {
            if (!type.isEmpty() && !typeMatches(f.getType(), type)) {
                continue;
            }
            if (hints != null) {
                boolean nameHit = false;
                for (int i = 0; i < hints.length(); i++) {
                    if (hints.optString(i, "").equals(f.getName())) {
                        nameHit = true;
                        break;
                    }
                }
                if (!nameHit) {
                    continue;
                }
            }
            return f;
        }
        return null;
    }

    // ---------------- 小工具 ----------------

    static final class Json {
        static boolean bool(JSONObject o, String k, boolean def) {
            return o == null ? def : o.optBoolean(k, def);
        }

        static int intOf(JSONObject o, String k, int def) {
            return o == null ? def : o.optInt(k, def);
        }
    }
}
