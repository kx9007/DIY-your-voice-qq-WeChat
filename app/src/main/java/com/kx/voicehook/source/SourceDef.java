package com.kx.voicehook.source;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 一个「脚本」定义 —— 现在就是一个 JavaScript 脚本文件。
 *
 * <p>脚本头部用注释声明元信息（名称/作者/版本/类型/说明），正文实现
 * {@code search(ctx)} 与可选的 {@code resolve(item, ctx)}，见 {@link JsSource}。
 *
 * <p>为什么不再用 JSON：JSON 只能描述「把哪个字段映射到哪」，遇到需要签名、需要
 * 拼二次请求、需要在本机算参数的站点就彻底没法写；脚本能表达任意逻辑，
 * 用户想加一个源不用等模块发版。
 *
 * <p>注入到接口配置时，provider 里只放 {@code _vhScript + scriptPath}，
 * 由 {@code SearchEngine} 看到标记后转交 {@link JsSource} 执行。
 */
public final class SourceDef {

    public static final String KIND_MUSIC = "music";
    public static final String KIND_IMAGE = "image";

    public final String id;
    public final String label;
    public final String kind;
    public final String author;
    public final String desc;
    public final String version;
    public final boolean enabled;
    /** 图标（url / base64 / emoji） */
    public final String icon;
    /** 搜索方式说明 */
    public final String search;
    /** 脚本文件本身 */
    public final File script;
    /** 注入到 search.&lt;kind&gt;.providers 里的 provider */
    public final JSONObject provider;
    /** 来源描述（面板展示） */
    public final String origin;

    private SourceDef(String id, String label, String kind, String author, String desc,
                      String version, boolean enabled, String icon, String search,
                      File script, JSONObject provider, String origin) {
        this.id = id;
        this.label = label;
        this.kind = kind;
        this.author = author;
        this.desc = desc;
        this.version = version;
        this.enabled = enabled;
        this.icon = icon;
        this.search = search;
        this.script = script;
        this.provider = provider;
        this.origin = origin;
    }

    public boolean isMusic() {
        return KIND_MUSIC.equals(kind);
    }

    public boolean isImage() {
        return KIND_IMAGE.equals(kind);
    }

    public String kindLabel() {
        return isImage() ? "图片" : "音乐";
    }

    /** 「名称 · 作者 xxx · v1.0」这样的单行描述，面板/弹窗共用 */
    public String summary() {
        StringBuilder sb = new StringBuilder(label);
        sb.append("（").append(kindLabel()).append(" · ");
        sb.append("v").append(version).append(" · ").append(author).append("）");
        return sb.toString();
    }

    /**
     * 从脚本文件构造源。
     *
     * @param text 已读出的脚本文本（导入时要先展示信息，所以内容由调用方读好传进来）
     */
    public static SourceDef fromScript(File file, String text, String origin) {
        ScriptMeta meta = ScriptMeta.parse(text);
        String id = idOf(file);
        JSONObject provider = new JSONObject();
        try {
            provider.put("id", id);
            provider.put("label", meta.name);
            provider.put("kind", meta.kind);
            provider.put("author", meta.author);
            provider.put("version", meta.version);
            provider.put("desc", meta.desc);
            provider.put("icon", meta.icon);
            provider.put("search", meta.search);
            provider.put("scriptPath", file.getAbsolutePath());
            provider.put("enabled", true);
            provider.put("_vhScript", true);
            provider.put("_vhSource", true);
        } catch (Throwable ignored) {
        }
        return new SourceDef(id, meta.name, meta.kind, meta.author, meta.desc, meta.version,
                true, meta.icon, meta.search, file, provider, origin);
    }

    /** 源 id 用文件名（去掉扩展名），保证同名脚本覆盖而不是并存 */
    private static String idOf(File file) {
        String name = file == null ? "source" : file.getName();
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        String cleaned = name.replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_").trim();
        return cleaned.isEmpty() ? "source" : cleaned;
    }

    @Override
    public String toString() {
        return summary();
    }

    /** 按 kind 过滤（只保留启用项） */
    public static List<SourceDef> ofKind(List<SourceDef> all, String kind) {
        List<SourceDef> out = new ArrayList<>();
        for (SourceDef s : all) {
            if (s.enabled && kind.equals(s.kind)) {
                out.add(s);
            }
        }
        return out;
    }
}
