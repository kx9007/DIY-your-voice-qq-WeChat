package com.kx.voicehook.net;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 搜索结果条目（音乐 / 图片通用）。
 */
public final class MediaItem {

    public String id = "";
    public String title = "";
    public String subtitle = "";
    public String coverUrl = "";
    public String mediaUrl = "";
    public long durationMs = 0L;
    /** music / image */
    public String kind = "music";

    /**
     * 延迟解析用：接口是「先搜索拿 id，再查一次换真实音频地址」的两步式时，
     * search 阶段先把第二步的 URL 拼好放这里（id 已 URL 编码），
     * 等用户真正点播放/发送时再请求一次。这样搜索不会为每条结果各发一个请求。
     */
    public String resolveUrl = "";

    /** resolve 响应里按顺序尝试的 JSON 路径，例如 ["url", "data.url", "playUrl"] */
    public String[] resolvePaths;

    /**
     * 这个条目专用的请求头（Referer / UA 等）。
     * 音乐 CDN 基本都校验 Referer，用错了就返回封面图或 403 —— 必须按条目的接口来。
     */
    public final Map<String, String> headers = new LinkedHashMap<>();

    /** 已重新解析播放地址的次数（签名过期/403 自动重试用，避免死循环） */
    public int resolveRetries = 0;
    /** 来源脚本 id，重试时可用于诊断 */
    public String sourceId = "";

    /** 脚本自定义附加数据（search 时给、resolve 时拿回来）；对象会转成 JSON 文本 */
    public String extra = "";

    /**
     * 非空 = 这一条不是「歌」，而是一个可点的搜索词（热搜榜那种）。
     * 点它不做播放，而是把词填进搜索框重新搜一次。
     */
    public String searchKeyword = "";

    public boolean isSearchShortcut() {
        return searchKeyword != null && !searchKeyword.isEmpty();
    }

    /**
     * 脚本脚本的绝对路径。非空表示这个条目来自 .js 脚本源，
     * 解析播放地址时要回到这个脚本里执行 resolve(item, ctx)。
     */
    public String scriptPath = "";

    public boolean isImage() {
        return "image".equals(kind);
    }

    public boolean hasDirectMedia() {
        return isHttp(mediaUrl);
    }

    public static boolean isHttp(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    @Override
    public String toString() {
        return title + (subtitle.isEmpty() ? "" : " - " + subtitle);
    }
}
