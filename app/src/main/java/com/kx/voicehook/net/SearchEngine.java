package com.kx.voicehook.net;

import com.kx.voicehook.core.InterfaceConfig;
import com.kx.voicehook.core.JsonUtil;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 搜索执行器：完全由接口文件描述，不绑定任何具体音乐/图片站点。
 *
 * provider 字段：
 *   method / url / headers / body / listPath / fields / maxResults / timeoutMs / urlPrefix
 * 占位符：{keyword}(已编码) {keyword_raw} {page} {page0} {offset} {limit} {timestamp}
 * fields 里的 {id}/{title} 也是编码后的，template 写法用它们拼第二步地址
 */
public final class SearchEngine {

    public interface Callback {
        void onSuccess(List<MediaItem> items);

        void onError(String message);
    }

    /** 带分页信息的回调：hasMore 决定「滚到底还要不要再要一页」 */
    public interface PageCallback {
        void onSuccess(com.kx.voicehook.source.JsSource.Page page);

        void onError(String message);
    }

    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);

    private SearchEngine() {
    }

    public static void searchAsync(final InterfaceConfig cfg, final String type, final String keyword,
                                   final int page, final Callback cb) {
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    List<MediaItem> items = searchSync(cfg, type, keyword, page);
                    cb.onSuccess(items);
                } catch (Throwable t) {
                    cb.onError(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                }
            }
        });
    }

    /** 分页搜索：滚到底时用这个再要一页 */
    public static void searchPageAsync(final InterfaceConfig cfg, final String type,
                                       final String keyword, final int page,
                                       final PageCallback cb) {
        searchPageAsync(cfg, type, keyword, page, "", "", cb);
    }

    /** 带分组/排序的分页搜索：图片页的「搞笑表情包 / 按热度」这类参数从这里进脚本 */
    public static void searchPageAsync(final InterfaceConfig cfg, final String type,
                                       final String keyword, final int page,
                                       final String group, final String sort,
                                       final PageCallback cb) {
        POOL.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    cb.onSuccess(searchPageSync(cfg, type, keyword, page, group, sort));
                } catch (Throwable t) {
                    cb.onError(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
                }
            }
        });
    }

    public static com.kx.voicehook.source.JsSource.Page searchPageSync(
            InterfaceConfig cfg, String type, String keyword, int page) throws Exception {
        return searchPageSync(cfg, type, keyword, page, "", "");
    }

    public static com.kx.voicehook.source.JsSource.Page searchPageSync(
            InterfaceConfig cfg, String type, String keyword, int page,
            String group, String sort) throws Exception {
        JSONObject provider = cfg.activeProviderObject(type);
        if (provider == null) {
            throw new IllegalStateException("还没有脚本：在模块 App 里「导入脚本（.js）」，"
                    + "再回聊天页点悬浮球 → 音乐/图片页 → 切换源");
        }
        int limit = Math.max(1, Math.min(cfg.maxResults(),
                JsonUtil.intVal(provider, "maxResults", cfg.maxResults())));
        if (provider.optBoolean("_vhScript", false)) {
            return com.kx.voicehook.source.JsSource.page(provider, type, keyword, page, limit, group, sort);
        }
        List<MediaItem> items = searchSync(cfg, type, keyword, page);
        return new com.kx.voicehook.source.JsSource.Page(items, items.size() >= limit);
    }

    public static List<MediaItem> searchSync(InterfaceConfig cfg, String type, String keyword, int page) throws Exception {
        JSONObject provider = cfg.activeProviderObject(type);
        if (provider == null) {
            throw new IllegalStateException("还没有脚本：在模块 App 里「导入脚本（.js）」，"
                    + "再回聊天页点悬浮球 → 音乐/图片页 → 切换源");
        }
        int limit = Math.min(cfg.maxResults(), JsonUtil.intVal(provider, "maxResults", cfg.maxResults()));
        limit = Math.max(1, limit);

        // 脚本源：整段搜索交给用户脚本（Rhino）执行，结果统一成 MediaItem
        if (provider.optBoolean("_vhScript", false)) {
            return com.kx.voicehook.source.JsSource.search(provider, type, keyword, page, limit);
        }

        String urlTemplate = JsonUtil.str(provider, "url", "");
        if (urlTemplate.isEmpty()) {
            throw new IllegalStateException("接口缺少 url");
        }
        String url = fill(urlTemplate, keyword, page, limit);
        String method = JsonUtil.str(provider, "method", "GET").toUpperCase(Locale.ROOT);

        Map<String, String> headers = new LinkedHashMap<>();
        JSONObject headerObj = JsonUtil.obj(provider, "headers");
        if (headerObj != null) {
            for (String key : JsonUtil.keys(headerObj)) {
                String value = headerObj.optString(key, "");
                if (!value.isEmpty()) {
                    headers.put(key, fill(value, keyword, page, limit));
                }
            }
        }

        String bodyTemplate = JsonUtil.str(provider, "body", "");
        String body = bodyTemplate.isEmpty() ? null : fill(bodyTemplate, keyword, page, limit);
        int timeout = JsonUtil.intVal(provider, "timeoutMs", 15000);

        Http.Response response = Http.exec(url, method, headers, body, timeout, 6 * 1024 * 1024);
        if (!response.ok()) {
            throw new IllegalStateException("接口返回 HTTP " + response.code);
        }

        JSONArray list = listOf(response.body, JsonUtil.str(provider, "listPath", ""));
        List<MediaItem> out = new ArrayList<>();
        for (int i = 0; i < list.length() && out.size() < limit; i++) {
            JSONObject obj = list.optJSONObject(i);
            if (obj == null) {
                continue;
            }
            MediaItem item = map(obj, provider, type);
            // 只要求「至少有一条能走通的路」：直链、封面（图片）、或第二步 resolve
            if (item.mediaUrl.isEmpty() && item.coverUrl.isEmpty() && item.resolveUrl.isEmpty()) {
                continue;
            }
            out.add(item);
        }
        return out;
    }

    private static JSONArray listOf(String body, String listPath) throws Exception {
        if (body == null) {
            throw new IllegalStateException("接口响应为空");
        }
        String text = body.trim();
        Object root;
        if (text.startsWith("[")) {
            root = new JSONArray(text);
        } else if (text.startsWith("{")) {
            root = new JSONObject(text);
        } else {
            throw new IllegalStateException("接口响应不是 JSON: " + preview(text));
        }
        Object target = listPath == null || listPath.isEmpty() ? root : JsonUtil.get(root, listPath);
        if (target instanceof JSONArray) {
            return (JSONArray) target;
        }
        throw new IllegalStateException("listPath 未指向数组: " + listPath);
    }

    private static MediaItem map(JSONObject obj, JSONObject provider, String type) {
        MediaItem item = new MediaItem();
        item.kind = type;
        item.sourceId = JsonUtil.str(provider, "id", "");
        item.id = field(obj, provider, "id");
        item.title = field(obj, provider, "title");
        item.subtitle = field(obj, provider, "subtitle");
        item.coverUrl = field(obj, provider, "cover");
        item.mediaUrl = field(obj, provider, "media");
        item.durationMs = duration(obj, provider);
        if (item.title.isEmpty()) {
            item.title = item.id.isEmpty() ? "未命名" : item.id;
        }

        // 请求头：音乐 CDN 基本都校验 Referer，用默认 UA 会拿到封面图或 403
        putHeaders(item.headers, JsonUtil.obj(provider, "playHeaders"));

        // 第二步：搜索只给 id，真实地址要再查一次
        JSONObject resolve = JsonUtil.obj(provider, "resolve");
        if (resolve != null) {
            String template = JsonUtil.str(resolve, "url", "");
            if (!template.isEmpty()) {
                item.resolveUrl = fillIds(template, item.id, item.title);
            }
            java.util.List<String> paths = JsonUtil.strList(resolve, "paths");
            if (!paths.isEmpty()) {
                item.resolvePaths = paths.toArray(new String[0]);
            }
            putHeaders(item.headers, JsonUtil.obj(resolve, "headers"));
        }

        // 封面兜底：只在图片类型下才允许「封面即素材」。
        // 音乐绝不能这么干 —— 以前 mediaUrl 为空就塞封面，结果发出去是一张 JPEG。
        if (item.mediaUrl.isEmpty() && "image".equals(type)) {
            item.mediaUrl = item.coverUrl;
        }
        if (item.coverUrl.isEmpty() && "image".equals(type)) {
            item.coverUrl = item.mediaUrl;
        }
        return item;
    }

    private static void putHeaders(Map<String, String> into, JSONObject headerObj) {
        if (headerObj == null) {
            return;
        }
        for (String key : JsonUtil.keys(headerObj)) {
            String value = headerObj.optString(key, "");
            if (value != null && !value.isEmpty()) {
                into.put(key, value);
            }
        }
    }

    private static String field(JSONObject item, JSONObject provider, String key) {
        JSONObject fields = JsonUtil.obj(provider, "fields");
        if (fields == null) {
            return "";
        }
        Object spec = fields.opt(key);
        if (spec == null || spec == JSONObject.NULL) {
            return "";
        }
        String path;
        String prefix = "";
        String suffix = "";
        if (spec instanceof JSONObject) {
            JSONObject o = (JSONObject) spec;
            // 模板写法：{"template": "https://api/getMusicUrl?mid={id}&type=128"}
            // —— 两步式接口的「第二步」地址往往就是从这里拼出来的
            String template = o.optString("template", "");
            if (!template.isEmpty()) {
                return fillIds(template, rawField(item, provider, "id"),
                        rawField(item, provider, "title"));
            }
            path = o.optString("path", "");
            prefix = o.optString("prefix", "");
            suffix = o.optString("suffix", "");
        } else {
            path = String.valueOf(spec);
        }
        if (path.isEmpty()) {
            return "";
        }
        if (prefix.isEmpty()) {
            prefix = JsonUtil.str(JsonUtil.obj(provider, "urlPrefix"), key, "");
        }
        Object value = JsonUtil.get(item, path);
        if (value == null) {
            return "";
        }
        String text = String.valueOf(value);
        if (text.isEmpty()) {
            return "";
        }
        return prefix + text + suffix;
    }

    private static long duration(JSONObject item, JSONObject provider) {
        JSONObject fields = JsonUtil.obj(provider, "fields");
        if (fields == null) {
            return 0L;
        }
        Object spec = fields.opt("duration");
        if (spec == null || spec == JSONObject.NULL) {
            return 0L;
        }
        String path;
        String unit = "ms";
        if (spec instanceof JSONObject) {
            path = ((JSONObject) spec).optString("path", "");
            unit = ((JSONObject) spec).optString("unit", "ms");
        } else {
            path = String.valueOf(spec);
        }
        Object value = JsonUtil.get(item, path);
        if (value == null) {
            return 0L;
        }
        try {
            double d = Double.parseDouble(String.valueOf(value));
            return "s".equalsIgnoreCase(unit) ? (long) (d * 1000) : (long) d;
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 取原始字段值（不处理 template，避免自我递归） */
    private static String rawField(JSONObject item, JSONObject provider, String key) {
        JSONObject fields = JsonUtil.obj(provider, "fields");
        if (fields == null) {
            return "";
        }
        Object spec = fields.opt(key);
        if (spec == null || spec == JSONObject.NULL) {
            return "";
        }
        String path = spec instanceof JSONObject
                ? ((JSONObject) spec).optString("path", "")
                : String.valueOf(spec);
        if (path.isEmpty()) {
            return "";
        }
        Object value = JsonUtil.get(item, path);
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * 替换 id 类占位符。{id} 会做 URL 编码（用户输入的歌名、mid 里带 & # % 很常见，
     * 不编码就会被当成参数分隔符，接口直接返回 400/空列表 —— 这是踩过的坑）。
     */
    private static String fillIds(String template, String id, String title) {
        return template
                .replace("{id}", encode(id))
                .replace("{id_raw}", id == null ? "" : id)
                .replace("{title}", encode(title));
    }

    private static String encode(String text) {
        try {
            return URLEncoder.encode(text == null ? "" : text, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    private static String fill(String template, String keyword, int page, int limit) {
        String encoded;
        try {
            encoded = URLEncoder.encode(keyword == null ? "" : keyword, "UTF-8");
        } catch (Throwable t) {
            encoded = "";
        }
        return template
                .replace("{keyword}", encoded)
                .replace("{keyword_raw}", keyword == null ? "" : keyword)
                .replace("{page}", String.valueOf(page))
                // 不少接口按 offset 翻页而不是 page：offset = (page-1)*limit
                .replace("{offset}", String.valueOf((Math.max(1, page) - 1) * Math.max(1, limit)))
                .replace("{page0}", String.valueOf(Math.max(1, page) - 1))
                .replace("{limit}", String.valueOf(limit))
                .replace("{timestamp}", String.valueOf(System.currentTimeMillis()));
    }

    private static String preview(String text) {
        return text.length() > 120 ? text.substring(0, 120) + "…" : text;
    }
}
