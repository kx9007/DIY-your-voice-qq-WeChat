package com.kx.voicehook.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 JSON path 读取，支持 "a.b[0].c" 形式；够用且不引第三方库。
 */
public final class JsonUtil {

    private JsonUtil() {
    }

    public static Object get(Object root, String path) {
        if (root == null) {
            return null;
        }
        if (path == null || path.isEmpty()) {
            return unwrap(root);
        }
        Object cur = root;
        for (String part : path.split("\\.")) {
            if (cur == null) {
                return null;
            }
            String name = part;
            int index = -1;
            int bracket = part.indexOf('[');
            if (bracket >= 0 && part.endsWith("]")) {
                name = part.substring(0, bracket);
                try {
                    index = Integer.parseInt(part.substring(bracket + 1, part.length() - 1));
                } catch (NumberFormatException e) {
                    index = -1;
                }
            }
            if (!name.isEmpty()) {
                if (!(cur instanceof JSONObject)) {
                    return null;
                }
                cur = ((JSONObject) cur).opt(name);
                cur = unwrap(cur);
            }
            if (index >= 0) {
                if (!(cur instanceof JSONArray)) {
                    return null;
                }
                JSONArray arr = (JSONArray) cur;
                cur = index >= 0 && index < arr.length() ? unwrap(arr.opt(index)) : null;
            }
        }
        return unwrap(cur);
    }

    public static Object unwrap(Object o) {
        return o == JSONObject.NULL ? null : o;
    }

    public static String str(Object root, String path, String def) {
        Object v = get(root, path);
        if (v == null) {
            return def;
        }
        String s = String.valueOf(v);
        return s.isEmpty() ? def : s;
    }

    public static String str(JSONObject o, String key, String def) {
        if (o == null) {
            return def;
        }
        String s = o.optString(key, def);
        return s == null || s.isEmpty() ? def : s;
    }

    public static int intVal(JSONObject o, String key, int def) {
        return o == null ? def : o.optInt(key, def);
    }

    public static boolean boolVal(JSONObject o, String key, boolean def) {
        return o == null ? def : o.optBoolean(key, def);
    }

    public static JSONObject obj(JSONObject o, String key) {
        return o == null ? null : o.optJSONObject(key);
    }

    public static List<String> strList(JSONObject o, String key) {
        List<String> out = new ArrayList<>();
        if (o == null) {
            return out;
        }
        JSONArray arr = o.optJSONArray(key);
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (s != null && !s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    /** Android 的 org.json 没有 keySet()，统一走 keys() 迭代器 */
    public static List<String> keys(JSONObject o) {
        List<String> out = new ArrayList<>();
        if (o == null) {
            return out;
        }
        java.util.Iterator<String> it = o.keys();
        while (it.hasNext()) {
            String key = it.next();
            if (key != null) {
                out.add(key);
            }
        }
        return out;
    }
}
