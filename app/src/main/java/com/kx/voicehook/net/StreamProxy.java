package com.kx.voicehook.net;

import com.kx.voicehook.LogX;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 本地流代理：MediaPlayer ←(127.0.0.1)← 本类 ←(带 headers)← 源站
 *
 * 为什么不让 MediaPlayer 直接播 URL：
 * 1) 抓流发生在 mediaserver 里，UA 固定是 stagefright/1.2，也带不了 Referer ——
 *    稍有防盗链的接口必然 403，而错误只有一句 {@code Failed to instantiate extractor}；
 * 2) 直连拿不到 HTTP 状态码，出了问题分不清「403」「被墙超时」「返回的其实是网页」；
 * 3) 用户要的是「在线听」，不能为了试听把几十兆音频落到磁盘。
 *
 * 代理把这三件事一次解决：请求头我们说了算、状态码我们看得见、数据边拉边转不落盘。
 * MediaPlayer 那边只是看到一个普通的 http 流。
 */
public final class StreamProxy {

    private final ServerSocket server;
    private final String upstreamUrl;
    private final Map<String, String> headers;
    private final Thread acceptor;
    private volatile boolean closed;
    private volatile String lastProblem;

    private StreamProxy(ServerSocket server, String upstreamUrl, Map<String, String> headers) {
        this.server = server;
        this.upstreamUrl = upstreamUrl;
        this.headers = headers == null ? new LinkedHashMap<String, String>() : headers;
        this.acceptor = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "vh-stream-proxy");
        this.acceptor.setDaemon(true);
    }

    public static StreamProxy start(String url, Map<String, String> headers) throws IOException {
        ServerSocket socket = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        socket.setReuseAddress(true);
        StreamProxy proxy = new StreamProxy(socket, url, headers);
        proxy.acceptor.start();
        return proxy;
    }

    /** 给 MediaPlayer 用的地址 */
    public String localUrl() {
        return "http://127.0.0.1:" + server.getLocalPort() + "/stream";
    }

    /** 非 null 表示上游明确出了问题（HTTP 错误 / 返回网页），可直接展示给用户 */
    public String lastProblem() {
        return lastProblem;
    }

    public void close() {
        closed = true;
        try {
            server.close();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 内部 ----------------

    private void acceptLoop() {
        while (!closed) {
            final Socket client;
            try {
                client = server.accept();
            } catch (Throwable t) {
                // 关闭时 accept 会抛 SocketException，属正常退出
                break;
            }
            // 每个连接独立线程处理：MediaPlayer 流式播放会并发开 2 条连接
            // （一条探头部/元数据 + 一条拉数据），串行 accept 会让第二条
            // 被第一条的转发阻塞 —— 表现为「开始播放立即停止、没有声音」
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        handle(client);
                    } finally {
                        closeQuietly(client);
                    }
                }
            }, "vh-proxy-conn");
            worker.setDaemon(true);
            worker.start();
        }
    }

    /** 一个连接：读请求 → 拉上游 → 流式回写。串行处理即可，MediaPlayer 一般只开 1~2 条 */
    private void handle(Socket client) {
        try {
            client.setSoTimeout(30000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 8192);
            OutputStream out = client.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String range = null;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0 && "range".equalsIgnoreCase(line.substring(0, idx).trim())) {
                    range = line.substring(idx + 1).trim();
                }
            }

            HttpURLConnection conn = null;
            try {
                // 自己跟 302：HttpURLConnection 不跨协议跳转（https→http 直接放弃），
                // 而音乐接口的 &redirect=1 常常这么干 —— 表现就是播放器 what=1。
                String target = upstreamUrl;
                String location = null;
                for (int hop = 0; hop <= 6 && !closed; hop++) {
                    conn = (HttpURLConnection) new URL(target).openConnection();
                    conn.setConnectTimeout(12000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(false);
                    conn.setUseCaches(false);
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            conn.setRequestProperty(e.getKey(), e.getValue());
                        }
                    }
                    if (range != null && !range.isEmpty()) {
                        conn.setRequestProperty("Range", range);
                    }
                    int hopCode = conn.getResponseCode();
                    if (hopCode != 301 && hopCode != 302 && hopCode != 303
                            && hopCode != 307 && hopCode != 308) {
                        break;
                    }
                    location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        break;
                    }
                    target = new URL(new URL(target), location).toString();
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                    conn = null;
                }

                int code = conn.getResponseCode();
                String contentType = conn.getContentType();
                if (code >= 400) {
                    lastProblem = "源站返回 HTTP " + code + "（可能需要 Referer/鉴权，或这个源在你所在网络不可用）";
                    writeError(out, 502, lastProblem);
                    return;
                }
                String type = contentType == null ? "" : contentType.toLowerCase(Locale.US);
                if (type.contains("text/html") || type.contains("application/json")) {
                    // 200 但内容是网页/JSON：典型的重定向到登录页、防盗链提示页
                    lastProblem = "这个地址返回的是" + (type.contains("json") ? "JSON" : "网页")
                            + "，不是音频（多半是防盗链或需要登录）";
                    writeError(out, 502, lastProblem);
                    return;
                }

                InputStream upstream = conn.getInputStream();
                long length = conn.getContentLengthLong();
                StringBuilder head = new StringBuilder(160);
                head.append(code == 206 ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
                head.append("Content-Type: ").append(contentType == null ? "application/octet-stream" : contentType)
                        .append("\r\n");
                head.append("Accept-Ranges: bytes\r\n");
                if (length >= 0) {
                    head.append("Content-Length: ").append(length).append("\r\n");
                }
                String contentRange = conn.getHeaderField("Content-Range");
                if (contentRange != null) {
                    head.append("Content-Range: ").append(contentRange).append("\r\n");
                }
                head.append("Connection: close\r\n\r\n");
                out.write(head.toString().getBytes("UTF-8"));
                out.flush();

                byte[] buffer = new byte[16 * 1024];
                int n;
                long total = 0;
                // 限速转发：MediaPlayer 对 HTTP 源不缓存全量数据 —— 如果把文件
                // 全速灌完（loopback 上 3MB 只要零点几秒），start 时流已 EOF、
                // 无数据可播，150ms 内就 onCompletion，表现为「点了没声音」。
                // 允许先超前 burst 一段（保证 prepare 快），之后按 ~512KB/s 匀速供数据：
                // 太快会秒灌到 EOF 让 start 无声；太慢会让 MediaPlayer 在 prepare 阶段
                // 超时断开（实测 256KB/s 时只转发 1.29MB 就断了，2.1MB 源没播起来）。
                // burst 提到 1MB，让 prepare 阶段一次吃饱。
                long startedAt = android.os.SystemClock.elapsedRealtime();
                final long burst = 1024 * 1024;
                while (!closed && (n = upstream.read(buffer)) > 0) {
                    out.write(buffer, 0, n);
                    out.flush();
                    total += n;
                    long ahead = total - burst;
                    if (ahead > 0) {
                        long expectMs = ahead / 512;   // 512 B/ms = 512KB/s
                        long actualMs = android.os.SystemClock.elapsedRealtime() - startedAt;
                        if (expectMs > actualMs) {
                            Thread.sleep(Math.min(expectMs - actualMs, 500));
                        }
                    }
                }
                LogX.i("试听流结束：" + upstreamUrl
                        + "（code=" + code + " type=" + contentType
                        + " len=" + length + " 转发=" + total + " 字节）");
            } finally {
                if (conn != null) {
                    try {
                        conn.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            // 播放器主动断开（用户点停止 / 播完）会走到这里，属正常
            String msg = String.valueOf(t.getMessage());
            if (!closed && !msg.contains("Socket closed") && !msg.contains("Broken pipe")) {
                LogX.w("试听代理异常: " + msg);
            }
        } finally {
            closeQuietly(client);
        }
    }

    private static void writeError(OutputStream out, int code, String message) throws IOException {
        byte[] body = message.getBytes("UTF-8");
        String head = "HTTP/1.1 " + code + " Bad Gateway\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(64);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                int len = sb.length();
                if (len > 0 && sb.charAt(len - 1) == '\r') {
                    sb.setLength(len - 1);
                }
                return sb.toString();
            }
            if (sb.length() > 8192) {
                break;
            }
            sb.append((char) c);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
