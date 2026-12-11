package com.kx.voicehook.app;

import com.kx.voicehook.net.Http;
import com.kx.voicehook.source.ScriptMeta;

import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 从网络链接导入脚本。
 *
 * <p>除了本地文件（文件管理器 / 下载目录同步），脚本还应该能直接吃一个 URL ——
 * 别人把脚本丢在 GitHub、Gist、jsDelivr 或者自己的服务器上，粘个链接就能装。
 *
 * <p>这里只做「把链接变成一段可安装的文本」，写文件和推给模块交给界面层，
 * 因为两个入口（首页、脚本页）后面的流程不一样。
 *
 * <p>几个必须替用户兜住的坑：
 * <ul>
 *   <li>不写协议头（{@code raw.githubusercontent.com/...}）→ 自动补 {@code https://}；</li>
 *   <li>GitHub / Gitee 的网页链接（{@code /blob/}）粘过来是一张 HTML 页面 →
 *       自动换成 raw 地址，否则下载到的是网页；</li>
 *   <li>链接返回 404 页面 / 登录页 / 仓库首页 → 内容是 HTML，装上去必然报错 →
 *       在下载这一步就拦下来，并说清原因。</li>
 * </ul>
 */
public final class ScriptNetImport {

    /** 脚本再大也就几百 KB，2MB 足够，防止手滑粘到视频地址 */
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int TIMEOUT_MS = 20000;
    private static final int MAX_NAME = 60;

    private ScriptNetImport() {
    }

    /** 把用户粘的东西整理成一个能请求的地址 */
    public static String normalize(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        // 有些输入法会把中文引号带上
        s = s.replace("“", "").replace("”", "").replace("‘", "").replace("’", "");
        s = s.trim();
        if (s.startsWith("//")) {
            s = "https:" + s;
        } else if (!s.matches("(?i)^[a-z][a-z0-9+.\\-]*://.*")) {
            s = "https://" + s;
        }
        // GitHub / Gitee 的「看文件」页面 → raw 直链
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("https://github.com/") && lower.contains("/blob/")) {
            s = s.replaceFirst("(?i)^https://github\\.com/", "https://raw.githubusercontent.com/");
            s = s.replaceFirst("(?i)/blob/", "/");
        } else if (lower.startsWith("https://gitee.com/") && lower.contains("/blob/")) {
            s = s.replaceFirst("(?i)/blob/", "/raw/");
        }
        return s;
    }

    /**
     * 下载脚本正文。
     *
     * @throws Exception 消息可以直接展示给用户（网络错误、HTTP 状态、拿到的是网页…）
     */
    public static String fetch(String rawUrl) throws Exception {
        String url = normalize(rawUrl);
        if (url.isEmpty()) {
            throw new IllegalArgumentException("还没有填链接");
        }
        try {
            // 早一步校验协议，别让 file:// / content:// 混进来
            URL parsed = new URL(url);
            String scheme = parsed.getProtocol() == null ? "" : parsed.getProtocol().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IllegalArgumentException("只支持 http / https 链接");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalArgumentException("链接格式不对：" + t.getMessage());
        }

        byte[] data;
        try {
            data = Http.download(url, null, TIMEOUT_MS, MAX_BYTES);
        } catch (Throwable t) {
            throw new IllegalStateException(shortError(t));
        }

        String body = new String(data, StandardCharsets.UTF_8);
        if (body.startsWith("\uFEFF")) {
            body = body.substring(1);
        }
        if (body.trim().isEmpty()) {
            throw new IllegalStateException("下载到的是空文件");
        }
        String head = body.trim().toLowerCase(Locale.ROOT);
        if (head.startsWith("<!doctype") || head.startsWith("<html")
                || head.startsWith("<?xml") || head.startsWith("<head")) {
            throw new IllegalStateException(
                    "这个链接返回的是网页，不是脚本。\n\n"
                            + "GitHub 要点文件页右上角的 **Raw**，或者直接把链接写成 "
                            + "`raw.githubusercontent.com/...`（本页会自动转换 /blob/ 链接，"
                            + "但仓库首页、登录页这种转不了）");
        }
        if (head.startsWith("{") && body.contains("\"message\"")
                && body.contains("\"documentation_url\"")) {
            throw new IllegalStateException("GitHub 返回了错误信息（文件不存在或仓库私有）：\n\n"
                    + truncate(body, 200));
        }
        return body;
    }

    /**
     * 决定文件叫什么。
     *
     * <p>优先级：链接末段本来就带 {@code .js} → 用链接的 → 脚本头部 {@code name:} →
     * 链接末段（补 {@code .js}）→ 时间戳。
     */
    public static String guessName(String rawUrl, String body) {
        String last = lastSegment(rawUrl);
        if (last != null && last.toLowerCase(Locale.ROOT).endsWith(".js")) {
            return ScriptFiles.jsName(last, null);
        }
        String meta = nameFromMeta(body);
        if (meta != null && !meta.isEmpty()) {
            return ScriptFiles.jsName(meta, null);
        }
        if (last != null && !last.isEmpty()) {
            return ScriptFiles.jsName(last, null);
        }
        return ScriptFiles.jsName("网络导入-" + System.currentTimeMillis(), null);
    }

    /** 链接末段（去掉 query / 锚点，中文会解码） */
    private static String lastSegment(String rawUrl) {
        try {
            String url = normalize(rawUrl);
            int cut = url.length();
            int q = url.indexOf('?');
            if (q >= 0) {
                cut = Math.min(cut, q);
            }
            int h = url.indexOf('#');
            if (h >= 0) {
                cut = Math.min(cut, h);
            }
            url = url.substring(0, cut);
            int slash = url.lastIndexOf('/');
            String seg = slash >= 0 ? url.substring(slash + 1) : "";
            if (seg.isEmpty()) {
                return null;
            }
            try {
                seg = URLDecoder.decode(seg, "UTF-8");
            } catch (Throwable ignored) {
            }
            // 链接里常带 %20 之类，解出来是空格没问题；控制字符不要
            seg = seg.replaceAll("[\\r\\n\\t]", "").trim();
            if (seg.length() > MAX_NAME) {
                seg = seg.substring(0, MAX_NAME);
            }
            return seg;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 读头部注释里的 name（读不到就算了，这条不是错误） */
    private static String nameFromMeta(String body) {
        try {
            ScriptMeta meta = ScriptMeta.parse(body);
            return meta.name == null ? null : meta.name.trim();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 网络异常的消息往往又长又英文，挑能看懂的那半句 */
    private static String shortError(Throwable t) {
        String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("unknownhost") || lower.contains("unable to resolve host")) {
            return "域名解析失败：检查网络，或者链接里的域名拼错没有";
        }
        if (lower.contains("timeout") || lower.contains("timed out")) {
            return "连接超时：检查网络，或者换个地址";
        }
        if (lower.contains("http 404")) {
            return "文件不存在（404）：链接可能已经删了或者写错了";
        }
        if (lower.contains("http 403")) {
            return "没有访问权限（403）：可能是私有仓库";
        }
        if (lower.contains("http ")) {
            return msg;
        }
        return msg;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }
}
