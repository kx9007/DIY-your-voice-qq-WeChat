package com.kx.voicehook.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口文件（interfaces.json）的内存模型。
 *
 * 顶层结构：
 * {
 *   "schema": 2,
 *   "ui": {...},
 *   "apps": { "wechat": {...}, "qq": {...} },
 *   "search": { "music": {...}, "image": {...} }
 * }
 */
public final class InterfaceConfig {

    public final JSONObject root;
    public final String name;
    public final JSONObject ui;
    public final JSONObject search;
    private final JSONObject apps;

    public InterfaceConfig(JSONObject root) {
        if (root == null) {
            throw new IllegalArgumentException("接口文件为空");
        }
        if (root.optJSONObject("apps") == null) {
            throw new IllegalArgumentException("接口文件缺少 apps 节点");
        }
        if (root.optJSONObject("search") == null) {
            throw new IllegalArgumentException("接口文件缺少 search 节点");
        }
        this.root = root;
        this.name = JsonUtil.str(root, "name", "未命名配置");
        this.ui = root.optJSONObject("ui") == null ? new JSONObject() : root.optJSONObject("ui");
        this.search = root.optJSONObject("search");
        this.apps = root.optJSONObject("apps");
    }

    public AppConfig app(String key) {
        JSONObject o = apps.optJSONObject(key);
        return o == null ? null : new AppConfig(key, o);
    }

    public AppConfig appForPackage(String pkg) {
        if (pkg == null) {
            return null;
        }
        for (String key : JsonUtil.keys(apps)) {
            if (key.startsWith("_")) {
                continue;
            }
            JSONObject o = apps.optJSONObject(key);
            if (o == null) {
                continue;
            }
            AppConfig cfg = new AppConfig(key, o);
            if (cfg.matchesPackage(pkg)) {
                return cfg;
            }
        }
        return null;
    }

    public List<String> appKeys() {
        List<String> out = new ArrayList<>();
        for (String key : JsonUtil.keys(apps)) {
            if (!key.startsWith("_") && apps.optJSONObject(key) != null) {
                out.add(key);
            }
        }
        return out;
    }

    // ---------------- search ----------------

    public JSONObject searchGroup(String type) {
        return JsonUtil.obj(search, type);
    }

    public String activeProvider(String type) {
        JSONObject group = searchGroup(type);
        return JsonUtil.str(group, "active", "");
    }

    /** 返回可用（enabled != false 且不带 _ 前缀）的接口 id -> 显示名 */
    public Map<String, String> providers(String type) {
        Map<String, String> out = new LinkedHashMap<>();
        JSONObject group = searchGroup(type);
        JSONObject providers = JsonUtil.obj(group, "providers");
        if (providers == null) {
            return out;
        }
        for (String id : JsonUtil.keys(providers)) {
            if (id.startsWith("_")) {
                continue;
            }
            JSONObject p = providers.optJSONObject(id);
            if (p == null || !JsonUtil.boolVal(p, "enabled", true)) {
                continue;
            }
            out.put(id, JsonUtil.str(p, "label", id));
        }
        return out;
    }

    public JSONObject provider(String type, String id) {
        return JsonUtil.obj(JsonUtil.obj(searchGroup(type), "providers"), id);
    }

    public JSONObject activeProviderObject(String type) {
        String id = activeProvider(type);
        JSONObject p = provider(type, id);
        if (p == null) {
            for (String candidate : providers(type).keySet()) {
                p = provider(type, candidate);
                if (p != null) {
                    break;
                }
            }
        }
        return p;
    }

    public String providerLabel(String type, String id) {
        JSONObject p = provider(type, id);
        return JsonUtil.str(p, "label", id);
    }

    // ---------------- ui ----------------

    public int maxResults() {
        return Math.max(1, Math.min(50, JsonUtil.intVal(ui, "maxResults", 20)));
    }

    public int panelWidthDp() {
        return Math.max(280, Math.min(480, JsonUtil.intVal(ui, "panelWidthDp", 336)));
    }

    public String bubbleText() {
        String s = JsonUtil.str(ui, "bubbleText", "音");
        return s.length() > 2 ? s.substring(0, 2) : s;
    }

    public boolean showPreview() {
        return JsonUtil.boolVal(ui, "showPreview", true);
    }

    /**
     * Activity 类名没命中 chatActivities 时，是否按“类名像聊天页”兜底挂载悬浮窗。
     * 宿主升级后类名变动时，靠这个开关保证悬浮窗还能出现（默认开启）。
     */
    public boolean attachFallback() {
        return JsonUtil.boolVal(ui, "attachFallback", true);
    }

    /**
     * 是否只在聊天页显示悬浮球（1.0.119 起默认 true）。
     *
     * 默认 true：只在 chatActivities 精确白名单命中的页面挂球。二级页面（聊天信息、
     * 钱包、浏览器等）挂球会触发它们二次分配 insets，导致内容偏移 + 黑块；这些页面
     * 本来也不能发语音，挂球没有用途。白名单比关键词黑名单更彻底，不用逐版本补漏。
     *
     * 逃生口：把接口文件里的 ui.onlyChatPages 显式设为 false，可退回「任何页面都挂球」
     * 的老行为（方便排查模块是否生效，或在首页也能看到球）。
     */
    public boolean onlyChatPages() {
        return JsonUtil.boolVal(ui, "onlyChatPages", true);
    }

    /** 是否把“未命中的 Activity 类名”写进 LSPosed 日志，便于补配置（默认开启） */
    public boolean debugLog() {
        return JsonUtil.boolVal(ui, "debugLog", true);
    }

    public String prettyJson() {
        try {
            return root.toString(2);
        } catch (Throwable t) {
            return String.valueOf(root);
        }
    }

    /** 修改某个搜索类型的 active provider，返回新的 JSON 文本 */
    public String withActiveProvider(String type, String providerId) {
        try {
            JSONObject group = searchGroup(type);
            if (group == null) {
                return root.toString();
            }
            group.put("active", providerId);
            JSONArray keys = root.names();
            return root.toString(2);
        } catch (Throwable t) {
            return root.toString();
        }
    }
}
