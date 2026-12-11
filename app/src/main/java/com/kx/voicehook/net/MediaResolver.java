package com.kx.voicehook.net;

import com.kx.voicehook.LogX;
import com.kx.voicehook.core.JsonUtil;

import org.json.JSONObject;

import java.util.Locale;
import java.util.Map;

/**
 * 播放地址解析器。
 *
 * 有些接口是两步式的：搜索只给 id / mid，真正的音频地址要再查一次
 * （例如 {@code /wyy/getMusicUrl?id=xxx&quality=standard} 返回 {@code {"url":"http://...mp3"}}）。
 * 接口文件里用 provider.resolve 描述第二步：
 *
 * <pre>
 * "resolve": {
 *   "url": "https://api.example.com/getMusicUrl?id={id}&quality=standard",
 *   "headers": {"Referer": "https://music.163.com/"},
 *   "paths": ["url", "data.url", "playUrl"],
 *   "timeoutMs": 8000
 * }
 * </pre>
 *
 * 解析放在「点播放 / 点发送」时才做，搜索阶段不请求 —— 一页 10 条就等于 10 个额外请求，
 * 会把搜索拖慢好几秒，而且用户通常只看第一条。
 */
public final class MediaResolver {

    private static final String[] DEFAULT_PATHS = {"url", "data.url", "playUrl", "data.playUrl"};

    private MediaResolver() {
    }

    /**
     * @return 可以直接交给播放器/下载器的地址
     * @throws IllegalStateException 带中文原因，直接可以显示给用户
     */
    public static String resolve(MediaItem item) {
        if (item == null) {
            throw new IllegalStateException("条目为空");
        }
        // 脚本源：回到用户脚本里执行 resolve(item, ctx)
        if (item.scriptPath != null && !item.scriptPath.isEmpty()) {
            try {
                String url = com.kx.voicehook.source.JsSource.resolve(item);
                LogX.i("脚本解析播放地址成功: " + trim(url));
                return url;
            } catch (IllegalStateException e) {
                throw e;
            } catch (Throwable t) {
                throw new IllegalStateException("脚本解析播放地址失败：" + explain(t));
            }
        }
        if (item.hasDirectMedia()) {
            return item.mediaUrl;
        }
        if (item.resolveUrl == null || item.resolveUrl.isEmpty()) {
            throw new IllegalStateException("这个条目没有播放地址：接口没返回 media，也没配置 resolve 第二步。"
                    + "在接口文件里给该 provider 加 fields.media 或 resolve");
        }
        return resolveByUrl(item);
    }

    private static String resolveByUrl(MediaItem item) {
        Http.Response response;
        try {
            response = Http.exec(item.resolveUrl, "GET", item.headers, null, 10000, 512 * 1024);
        } catch (Throwable t) {
            throw new IllegalStateException("请求播放地址失败：" + explain(t));
        }
        if (!response.ok()) {
            throw new IllegalStateException("播放地址接口返回 HTTP " + response.code
                    + "（可能需要 Referer / 鉴权，或这个接口挂了）");
        }
        String text = response.body == null ? "" : response.body.trim();
        if (text.isEmpty()) {
            throw new IllegalStateException("播放地址接口返回空内容（HTTP " + response.code + "）");
        }

        // 接口直接吐音频 / 302 到文件（例如 QQ 的 &redirect=1）：地址本身就能用
        if (!text.startsWith("{") && !text.startsWith("[")) {
            LogX.i("播放地址接口返回的不是 JSON，直接使用该地址：" + item.resolveUrl);
            return item.resolveUrl;
        }

        JSONObject json;
        try {
            json = new JSONObject(text);
        } catch (Throwable t) {
            throw new IllegalStateException("播放地址接口返回的不是合法 JSON：" + preview(text));
        }

        String[] paths = item.resolvePaths == null || item.resolvePaths.length == 0
                ? DEFAULT_PATHS : item.resolvePaths;
        for (String path : paths) {
            Object value = JsonUtil.get(json, path);
            if (value == null) {
                continue;
            }
            String url = String.valueOf(value);
            if (MediaItem.isHttp(url)) {
                LogX.i("播放地址解析成功（" + path + "）：" + trim(url));
                return url;
            }
        }

        // 常见失败原因：版权/地区限制、需要 VIP、参数不对
        String msg = firstNonEmpty(
                JsonUtil.str(json, "msg", ""),
                JsonUtil.str(json, "message", ""),
                JsonUtil.str(json, "error", ""));
        throw new IllegalStateException("接口没有返回可播放的地址"
                + (msg.isEmpty() ? "" : "：" + msg)
                + "。可能是版权/会员限制，换一首或换个脚本");
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }

    private static String explain(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return t.getClass().getSimpleName();
        }
        if (msg.toLowerCase(Locale.US).contains("cleartext")) {
            return "宿主禁止明文 HTTP，换成 https 接口";
        }
        return msg;
    }

    private static String preview(String text) {
        return text.length() > 120 ? text.substring(0, 120) + "…" : text;
    }

    private static String trim(String url) {
        return url.length() > 80 ? url.substring(0, 80) + "…" : url;
    }

    /** 供调试：把最终会用的请求头打出来 */
    public static String describeHeaders(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return "(无)";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }
}
