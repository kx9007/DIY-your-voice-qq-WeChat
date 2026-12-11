package com.kx.voicehook.net;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * 零依赖 HTTP 客户端（HttpURLConnection），避免把 OkHttp 塞进宿主进程。
 */
public final class Http {

    private static final int DEFAULT_MAX_BYTES = 6 * 1024 * 1024;

    /** 下载进度回调（在工作线程被调， UI 更新交给调用方自己切线程） */
    public interface ProgressListener {
        void onProgress(long read, long total);
    }

    private Http() {
    }

    public static final class Response {
        public final int code;
        public final byte[] bytes;
        public final String body;
        public final String contentType;
        /** 服务端声明的总长度（Content-Length / Content-Range 的总量）；未知为 -1 */
        public final long total;
        /** 响应头（键统一小写）；脚本里的 ctx.request 靠它读 set-cookie / location */
        public final Map<String, String> headers = new java.util.LinkedHashMap<>();

        Response(int code, byte[] bytes, String body, String contentType) {
            this(code, bytes, body, contentType, -1L);
        }

        Response(int code, byte[] bytes, String body, String contentType, long total) {
            this.code = code;
            this.bytes = bytes;
            this.body = body;
            this.contentType = contentType;
            this.total = total;
        }

        public boolean ok() {
            return code >= 200 && code < 300;
        }
    }

    public static Response exec(String url, String method, Map<String, String> headers,
                                String body, int timeoutMs, int maxBytes) throws Exception {
        byte[] payload = body == null ? null : body.getBytes(Charset.forName("UTF-8"));
        return execBytes(url, method, headers, payload, timeoutMs, maxBytes);
    }

    /** 带下载进度的版本：total 来自 Content-Length，未知时为 -1（回调照样来，只有 read） */
    public static Response exec(String url, String method, Map<String, String> headers,
                                String body, int timeoutMs, int maxBytes,
                                ProgressListener listener) throws Exception {
        byte[] payload = body == null ? null : body.getBytes(Charset.forName("UTF-8"));
        return execBytes(url, method, headers, payload, timeoutMs, maxBytes, listener);
    }

    /**
     * 只取文件开头 maxRangeBytes 字节（HTTP Range）。
     *
     * 音乐源站普遍支持 206 Partial Content，而一首歌 4MB、我们要的往往只有前 5~10 秒。
     * 返回的 Response.total 是「整文件大小」（从 Content-Range 解析），
     * 调用方据此换算进度百分比：读到 82KB / 总 4.2MB 就是真的 2%，而不是假的 100%。
     */
    public static Response execRange(String url, Map<String, String> headers,
                                     long maxRangeBytes, int timeoutMs, int maxBytes,
                                     ProgressListener listener) throws Exception {
        Map<String, String> merged = new java.util.LinkedHashMap<>();
        if (headers != null) {
            merged.putAll(headers);
        }
        merged.put("Range", "bytes=0-" + Math.max(0L, maxRangeBytes - 1));
        return execBytes(url, "GET", merged, null, timeoutMs, maxBytes, listener);
    }

    /** 重定向上限。音乐接口常见 3 跳（接口 → 中转 → CDN） */
    private static final int MAX_REDIRECTS = 6;

    /**
     * 原始字节 POST（用于把音频丢给远端 SILK 转码服务）。
     *
     * 重定向自己跟，不用 HttpURLConnection 的 setInstanceFollowRedirects：
     * 后者**不会跨协议跳转**（https → http 直接放弃，返回 302 空 body）。
     * 音乐 API 的 &redirect=1 恰恰经常这么干，结果就是"下载到的不是音频"、
     * 播放器 what=1 —— 拿到的是一个空 body 或 302 本身。
     */
    public static Response execBytes(String url, String method, Map<String, String> headers,
                                     byte[] payload, int timeoutMs, int maxBytes) throws Exception {
        return execBytes(url, method, headers, payload, timeoutMs, maxBytes, null);
    }

    public static Response execBytes(String url, String method, Map<String, String> headers,
                                     byte[] payload, int timeoutMs, int maxBytes,
                                     final ProgressListener listener) throws Exception {
        // Pixiv 官方 CDN 有防盗链：不带 www.pixiv.net Referer 一律 403。
        // 脚本用 proxy=null 时拿到的是 i.pximg.net 原始地址，所有下载链路
        // （列表封面/预览/发送取图）都汇聚在这里，统一补 Referer 最省心
        if (url != null && url.contains("i.pximg.net")
                && (headers == null || !headers.containsKey("Referer"))) {
            Map<String, String> withRef = new java.util.LinkedHashMap<>();
            if (headers != null) {
                withRef.putAll(headers);
            }
            withRef.put("Referer", "https://www.pixiv.net/");
            headers = withRef;
        }
        String current = url;
        String currentMethod = method == null ? "GET" : method.toUpperCase();
        byte[] currentPayload = payload;
        String lastLocation = null;

        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setRequestMethod(currentMethod);
                conn.setConnectTimeout(timeoutMs <= 0 ? 15000 : timeoutMs);
                conn.setReadTimeout(timeoutMs <= 0 ? 15000 : timeoutMs);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setRequestProperty("Accept-Encoding", "gzip");
                conn.setRequestProperty("User-Agent", "VoiceHook/1.0 (Android)");
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null && !e.getKey().isEmpty()) {
                            conn.setRequestProperty(e.getKey(), e.getValue());
                        }
                    }
                }

                if (currentPayload != null) {
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(currentPayload.length);
                    OutputStream os = conn.getOutputStream();
                    try {
                        os.write(currentPayload);
                        os.flush();
                    } finally {
                        closeQuietly(os);
                    }
                }

                int code = conn.getResponseCode();
                if (isRedirect(code)) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        // 服务器说重定向却不给 Location：当成最终响应返回，交给上层报错
                        return new Response(code, new byte[0], "", conn.getContentType());
                    }
                    lastLocation = location;
                    current = new URL(new URL(current), location).toString();
                    // 303 一律改 GET；301/302 对 POST 也按浏览器习惯降级为 GET（不带 body）
                    if (("POST".equals(currentMethod) || "PUT".equals(currentMethod))
                            && (code == 301 || code == 302 || code == 303)) {
                        currentMethod = "GET";
                        currentPayload = null;
                    }
                    continue;
                }

                String contentType = conn.getContentType();
                InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String encoding = conn.getContentEncoding();
                if (in != null && "gzip".equalsIgnoreCase(encoding)) {
                    in = new GZIPInputStream(in);
                }
                // 整文件总长：Range 请求时 Content-Length 只是本次片段，真正总量在 Content-Range 里
                long fullTotal = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                if (fullTotal <= 0 && !"gzip".equalsIgnoreCase(encoding)) {
                    fullTotal = conn.getContentLengthLong();
                }
                final long fullForCaller = fullTotal;
                // 进度分母：gzip 时 Content-Length 是压缩后大小，不可信
                long total = listener == null || "gzip".equalsIgnoreCase(encoding)
                        ? -1L : fullTotal;
                final long t = total;
                byte[] data = readAll(in, maxBytes <= 0 ? DEFAULT_MAX_BYTES : maxBytes,
                        listener == null ? null : new ProgressListener() {
                            @Override
                            public void onProgress(long read, long totalBytes) {
                                listener.onProgress(read, t);
                            }
                        });
                String text = data == null ? "" : new String(data, charsetOf(contentType));
                Response finished = new Response(code, data == null ? new byte[0] : data, text,
                        contentType, fullForCaller);
                try {
                    for (Map.Entry<String, java.util.List<String>> e
                            : conn.getHeaderFields().entrySet()) {
                        if (e.getKey() == null || e.getValue() == null) {
                            continue;
                        }
                        StringBuilder joined = new StringBuilder();
                        for (String v : e.getValue()) {
                            if (joined.length() > 0) {
                                joined.append(", ");
                            }
                            joined.append(v);
                        }
                        finished.headers.put(e.getKey().toLowerCase(java.util.Locale.US),
                                joined.toString());
                    }
                } catch (Throwable ignored) {
                }
                return finished;
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        throw new IllegalStateException("重定向次数过多（>" + MAX_REDIRECTS + "），最后一次跳到 "
                + (lastLocation == null ? "?" : lastLocation));
    }

    /** "bytes 0-82000/4215000" -> 4215000；解析不出来返回 -1 */
    private static long parseContentRangeTotal(String header) {
        if (header == null) {
            return -1L;
        }
        int slash = header.lastIndexOf('/');
        if (slash < 0 || slash + 1 >= header.length()) {
            return -1L;
        }
        try {
            return Long.parseLong(header.substring(slash + 1).trim());
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    public static byte[] download(String url, Map<String, String> headers, int timeoutMs, int maxBytes) throws Exception {
        Response r = exec(url, "GET", headers, null, timeoutMs, maxBytes);
        if (!r.ok()) {
            throw new IllegalStateException("HTTP " + r.code + " " + url);
        }
        if (r.bytes.length == 0) {
            throw new IllegalStateException("下载内容为空");
        }
        return r.bytes;
    }

    private static Charset charsetOf(String contentType) {
        if (contentType != null) {
            int idx = contentType.toLowerCase().indexOf("charset=");
            if (idx >= 0) {
                String cs = contentType.substring(idx + 8).trim();
                int semi = cs.indexOf(';');
                if (semi > 0) {
                    cs = cs.substring(0, semi);
                }
                try {
                    return Charset.forName(cs.replace("\"", "").trim());
                } catch (Throwable ignored) {
                }
            }
        }
        return Charset.forName("UTF-8");
    }

    /**
     * 流式下载到文件：边收边写，进度按已写字节回报。
     *
     * 与 exec() 的区别是内存占用恒定（不把整个音频塞进 byte[]），
     * 所以「一边下载、一边解码、一边编码」才有可能真正省时间。
     * 返回写到文件的字节数。
     */
    public static long downloadTo(String url, Map<String, String> headers, File target,
                                  int timeoutMs, int maxBytes, long maxRangeBytes,
                                  ProgressListener listener) throws Exception {
        return downloadTo(url, headers, target, timeoutMs, maxBytes, maxRangeBytes, listener, null);
    }

    /**
     * 同上，另外把最终响应的 Content-Type 递出去（数组长度 1，可能为 null）——
     * 下载保存文件时要靠它定扩展名（audio/mpeg→mp3、audio/flac→flac…）。
     */
    public static long downloadTo(String url, Map<String, String> headers, File target,
                                  int timeoutMs, int maxBytes, long maxRangeBytes,
                                  ProgressListener listener, String[] contentTypeOut) throws Exception {
        Map<String, String> merged = new java.util.LinkedHashMap<>();
        if (headers != null) {
            merged.putAll(headers);
        }
        if (maxRangeBytes > 0) {
            merged.put("Range", "bytes=0-" + Math.max(0L, maxRangeBytes - 1));
        }
        String current = url;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(timeoutMs <= 0 ? 15000 : timeoutMs);
                conn.setReadTimeout(timeoutMs <= 0 ? 15000 : timeoutMs);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setRequestProperty("Accept-Encoding", "identity");   // 音频别压缩，方便算进度
                conn.setRequestProperty("User-Agent", "VoiceHook/1.0 (Android)");
                for (Map.Entry<String, String> e : merged.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null && !e.getKey().isEmpty()) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
                int code = conn.getResponseCode();
                if (isRedirect(code)) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        throw new IllegalStateException("HTTP " + code + "（重定向没有 Location）");
                    }
                    current = new URL(new URL(current), location).toString();
                    continue;
                }
                if (code >= 400) {
                    throw new IllegalStateException("HTTP " + code);
                }
                if (contentTypeOut != null && contentTypeOut.length > 0) {
                    contentTypeOut[0] = conn.getContentType();
                }
                long total = parseContentRangeTotal(conn.getHeaderField("Content-Range"));
                if (total <= 0) {
                    total = conn.getContentLengthLong();
                }
                InputStream in = conn.getInputStream();
                OutputStream out = new java.io.FileOutputStream(target);
                long written = 0L;
                try {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    boolean truncated = false;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        written += n;
                        if (listener != null) {
                            listener.onProgress(written, total);
                        }
                        if (maxBytes > 0 && written > maxBytes) {
                            truncated = true;
                            break;
                        }
                        // Range 已满足就停：后面的字节本来就不要
                        if (maxRangeBytes > 0 && written >= maxRangeBytes) {
                            truncated = true;
                            break;
                        }
                    }
                    if (truncated) {
                        // 主动截断属于正常路径，不需要报错
                    }
                    out.flush();
                } finally {
                    try {
                        in.close();
                    } catch (Throwable ignored) {
                    }
                    try {
                        out.close();
                    } catch (Throwable ignored) {
                    }
                }
                return written;
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        throw new IllegalStateException("重定向次数过多（>" + MAX_REDIRECTS + "）");
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws Exception {
        return readAll(in, maxBytes, null);
    }

    private static byte[] readAll(InputStream in, int maxBytes, ProgressListener listener) throws Exception {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        long lastReport = 0L;
        try {
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) {
                    throw new IllegalStateException("响应过大（>" + maxBytes + " bytes）");
                }
                bos.write(buf, 0, n);
                // 节流：最多每 200ms 通知一次，别让 UI 线程被回调淹没
                if (listener != null && System.currentTimeMillis() - lastReport >= 200) {
                    lastReport = System.currentTimeMillis();
                    listener.onProgress(total, -1L);
                }
            }
        } finally {
            closeQuietly(in);
        }
        if (listener != null) {
            listener.onProgress(total, -1L);
        }
        return bos.toByteArray();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
