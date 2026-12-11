package com.kx.voicehook.net;

import com.kx.voicehook.LogX;
import com.kx.voicehook.audio.AudioDecoder;
import com.kx.voicehook.core.InterfaceConfig;
import com.kx.voicehook.core.JsonUtil;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 素材下载器：把「搜到的 URL」变成「确认是音频/图片的本地文件」。
 *
 * 为什么要单独一层：以前的下载是 `Http.download` 裸取字节，HTTP 200 就落盘。
 * 但防盗链接口常常返回 200 + 一段 HTML，运营商劫持也会返回 200 + 广告页，
 * 于是文件被写成 `.mp3`，一路走到解码器才炸「Failed to instantiate extractor」——
 * 错误现象和「格式不支持」完全一样，没法判断。
 *
 * 这里在落盘后立刻嗅探文件头，把「下载到的其实是网页」提前暴露出来。
 */
public final class Fetcher {

    /** 很多 CDN 对非浏览器 UA 直接返 403，默认装成浏览器更省事；用户配了就用用户的 */
    private static final String BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Mobile Safari/537.36";

    /** 期望拿到什么：ANY 只拦明显不是文件的东西（网页/JSON/空），AUDIO/IMAGE 还会校验类型 */
    public static final int ANY = 0;
    public static final int AUDIO = 1;
    public static final int IMAGE = 2;

    public static final class Result {        public final File file;
        public final String kind;
        public final String error;
        public final int httpCode;

        private Result(File file, String kind, String error, int httpCode) {
            this.file = file;
            this.kind = kind;
            this.error = error;
            this.httpCode = httpCode;
        }

        public boolean ok() {
            return error == null && file != null && file.isFile();
        }
    }

    private Fetcher() {
    }

    /**
     * 拼下载用的请求头：默认浏览器 UA + 当前脚本自己的 headers。
     * 自建接口的 Authorization / Referer 就是靠这里生效的。
     */
    public static Map<String, String> headersFor(InterfaceConfig cfg, String type) {
        return headersFor(cfg, type, null);
    }

    /**
     * @param extra 条目自带的请求头（provider.playHeaders / resolve.headers）。
     *              优先级高于 provider 的搜索请求头 —— 搜接口和音乐 CDN 往往要不同的 Referer。
     */
    public static Map<String, String> headersFor(InterfaceConfig cfg, String type,
                                                Map<String, String> extra) {
        Map<String, String> headers = new LinkedHashMap<>();
        boolean hasUa = false;
        JSONObject provider = cfg == null ? null : cfg.activeProviderObject(type);
        if (provider != null) {
            JSONObject headerObj = JsonUtil.obj(provider, "headers");
            if (headerObj != null) {
                for (String key : JsonUtil.keys(headerObj)) {
                    String value = headerObj.optString(key, "");
                    if (value == null || value.isEmpty()) {
                        continue;
                    }
                    if ("User-Agent".equalsIgnoreCase(key)) {
                        hasUa = true;
                    }
                    headers.put(key, value);
                }
            }
        }
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                headers.put(e.getKey(), e.getValue());
                if ("User-Agent".equalsIgnoreCase(e.getKey())) {
                    hasUa = true;
                }
            }
        }
        if (!hasUa) {
            headers.put("User-Agent", BROWSER_UA);
        }
        return headers;
    }

    /**
     * 条目专用请求头：只取条目自带的 headers（搜索时绑定的 playHeaders / resolve.headers），
     * 完全不读当前宿主的 active provider —— 这是切换宿主后 403 的根因之一：
     * 条目属于网易云，切到 QQ 后配置 active 变成别的源，headersFor(config,...) 会混入
     * 错误源的 Referer/UA，CDN 校验不过就 403。Referer 必须在搜索时就绑死在条目上、
     * 跨宿主不变。这里再加一个浏览器 UA 兜底（条目没带 UA 时）。
     */
    public static Map<String, String> headersForItem(Map<String, String> itemHeaders) {
        Map<String, String> headers = new LinkedHashMap<>();
        boolean hasUa = false;
        if (itemHeaders != null) {
            for (Map.Entry<String, String> e : itemHeaders.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                headers.put(e.getKey(), e.getValue());
                if ("User-Agent".equalsIgnoreCase(e.getKey())) {
                    hasUa = true;
                }
            }
        }
        if (!hasUa) {
            headers.put("User-Agent", BROWSER_UA);
        }
        return headers;
    }

    public static Result fetch(String url, Map<String, String> headers, File dir,
                               String extHint, int expect, int timeoutMs, int maxBytes) {
        return fetch(url, headers, dir, extHint, expect, timeoutMs, maxBytes, null);
    }

    /** 带下载进度：read 为已下载字节，total 为 Content-Length（未知 -1） */
    public static Result fetch(String url, Map<String, String> headers, File dir,
                               String extHint, int expect, int timeoutMs, int maxBytes,
                               final Http.ProgressListener listener) {
        return fetch(url, headers, dir, extHint, expect, timeoutMs, maxBytes, 0L, listener);
    }

    /**
     * 带「只取前 maxRangeBytes 字节」的版本：maxRangeBytes > 0 时用 HTTP Range 只取开头，
     * 进度分母是整文件大小（Response.total），所以百分比是真的。
     */
    public static Result fetch(String url, Map<String, String> headers, File dir,
                               String extHint, int expect, int timeoutMs, int maxBytes,
                               long maxRangeBytes, final Http.ProgressListener listener) {
        if (url == null || url.isEmpty()) {
            return new Result(null, "", "没有可下载的地址", 0);
        }
        if (dir == null) {
            return new Result(null, "", "没有可用的缓存目录", 0);
        }
        if (!dir.exists() && !dir.mkdirs()) {
            return new Result(null, "", "缓存目录创建失败：" + dir, 0);
        }
        try {
            Http.ProgressListener pipe = listener == null ? null : new Http.ProgressListener() {
                @Override
                public void onProgress(long read, long total) {
                    listener.onProgress(read, total);
                }
            };
            int useTimeout = timeoutMs <= 0 ? 25000 : timeoutMs;
            int useMax = maxBytes <= 0 ? 40 * 1024 * 1024 : maxBytes;
            Http.Response response = maxRangeBytes > 0
                    ? Http.execRange(url, headers, maxRangeBytes, useTimeout, useMax, pipe)
                    : Http.exec(url, "GET", headers, null, useTimeout, useMax, pipe);
            if (!response.ok()) {
                String snippet = snippet(response.body);
                return new Result(null, "", "HTTP " + response.code
                        + (snippet.isEmpty() ? "" : "（" + snippet + "）"), response.code);
            }
            if (response.bytes.length == 0) {
                return new Result(null, "", "下载到的内容为空（HTTP " + response.code + "）", response.code);
            }

            // extHint 可能带前导点（extOf 返回 ".jpg"），拼接前剥掉，避免出现 "483..jpg"
            String ext = extHint == null ? "bin" : extHint.replaceFirst("^\\.+", "");
            File target = new File(dir, "vh_dl_" + System.currentTimeMillis()
                    + "_" + (int) (Math.random() * 1000) + "." + ext);
            FileOutputStream out = new FileOutputStream(target);
            try {
                out.write(response.bytes);
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }

            String kind = AudioDecoder.sniff(target);
            LogX.i("下载完成 " + response.bytes.length + " 字节，识别为 " + kind
                    + "（" + (response.contentType == null ? "?" : response.contentType) + "）");

            boolean bad = (expect == IMAGE && isNotImage(kind))
                    || (expect == AUDIO && isNotAudio(kind))
                    || (expect == ANY && isBlocked(kind));
            if (bad) {
                String what = expect == IMAGE ? "图片" : (expect == AUDIO ? "音频" : "可用的文件");
                String tip = expect == IMAGE
                        ? "。检查图片地址是否需要鉴权"
                        : "。多半是下载链接返回了网页/错误页：检查 URL、Referer、是否需要登录，或换个脚本";
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                return new Result(null, kind, "下载到的不是" + what + "：识别为「" + kind + "」" + tip,
                        response.code);
            }
            return new Result(target, kind, null, response.code);
        } catch (Throwable t) {
            String msg = t.getMessage();
            if (msg == null || msg.trim().isEmpty()) {
                msg = t.getClass().getSimpleName();
            }
            String lower = msg.toLowerCase(Locale.US);
            if (lower.contains("cleartext")) {
                msg = "宿主禁止明文 HTTP（Android 9+ 默认策略）。把这个地址换成 https，"
                        + "或改用能走我们下载器的接口";
            } else if (lower.contains("unable to resolve host") || lower.contains("unknownhost")) {
                msg = "域名解析失败（网络/DNS 问题）：" + msg;
            } else if (lower.contains("timed out") || lower.contains("timeout")) {
                msg = "下载超时（源站太慢或被墙）：" + msg;
            }
            return new Result(null, "", "下载失败：" + msg, 0);
        }
    }

    /** 明显不是音频：网页、JSON 错误、压缩包、图片、空文件、读不出来 */
    public static boolean isNotAudio(String kind) {
        if (kind == null) {
            return true;
        }
        if (kind.contains("网页") || kind.contains("JSON") || kind.contains("ZIP")
                || kind.contains("图片") || kind.contains("空文件") || kind.contains("读不出来")) {
            return true;
        }
        // "未知格式" 不拦：可能是嗅探没覆盖到但系统支持的容器（aiff/caf/opus 裸流等）
        return false;
    }

    /** 连「是什么文件都算不上」的内容：网页、JSON 错误、压缩包、空文件、读不出来 */
    public static boolean isBlocked(String kind) {
        if (kind == null) {
            return true;
        }
        return kind.contains("网页") || kind.contains("JSON") || kind.contains("ZIP")
                || kind.contains("空文件") || kind.contains("读不出来");
    }

    public static boolean isNotImage(String kind) {
        if (kind == null) {
            return true;
        }
        return !(kind.contains("PNG") || kind.contains("JPEG") || kind.contains("GIF")
                || kind.contains("WebP") || kind.contains("BMP"));
    }

    /** 按嗅探结果给扩展名，别让文件名继续骗人 */
    public static String extFor(String kind, String fallback) {
        if (kind == null) {
            return fallback == null ? "bin" : fallback;
        }
        if (kind.startsWith("WAV")) {
            return "wav";
        }
        if (kind.startsWith("MP3")) {
            return "mp3";
        }
        if (kind.startsWith("M4A")) {
            return "m4a";
        }
        if (kind.startsWith("FLAC")) {
            return "flac";
        }
        if (kind.startsWith("OGG")) {
            return "ogg";
        }
        if (kind.startsWith("AMR")) {
            return "amr";
        }
        if (kind.startsWith("AAC")) {
            return "aac";
        }
        if (kind.startsWith("SILK")) {
            return "silk";
        }
        if (kind.contains("PNG")) {
            return "png";
        }
        if (kind.contains("JPEG")) {
            return "jpg";
        }
        if (kind.contains("GIF")) {
            return "gif";
        }
        return fallback == null ? "bin" : fallback;
    }

    private static String snippet(String body) {
        if (body == null) {
            return "";
        }
        String s = body.replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() > 120) {
            s = s.substring(0, 120) + "…";
        }
        return s;
    }
}
