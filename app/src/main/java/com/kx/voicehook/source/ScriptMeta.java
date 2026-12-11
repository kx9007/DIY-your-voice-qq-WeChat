package com.kx.voicehook.source;

import java.util.Locale;

/**
 * 脚本脚本的头部元信息。
 *
 * <p>用户写的脚本是一个真正的 JavaScript 脚本，文件开头用注释声明它是什么：
 *
 * <pre>
 * /* ============================================================
 *  * 脚本名称：网易云音乐
 *  * 脚本作者：kx
 *  * 脚本版本：1.0.0
 *  * 适用类型：music
 *  * 脚本说明：搜索网易云歌曲，试听时再换一次带签名的播放地址
 *  * ============================================================ *&#47;
 * </pre>
 *
 * <p>为什么要用注释而不是在脚本里写变量：导入时要先把「这是什么」展示给用户确认，
 * 这一步绝不能执行脚本（脚本可能带网络请求、死循环）。注释是纯文本，正则就能读，
 * 安全且零成本。
 *
 * <p>键名做了中英文兼容（名称/name、作者/author、说明/desc、类型/kind、版本/version），
 * 冒号全角半角都认，也认 {@code @name xxx} 这种写法。
 */
public final class ScriptMeta {

    public static final String KIND_MUSIC = "music";
    public static final String KIND_IMAGE = "image";

    public final String name;
    public final String author;
    public final String desc;
    public final String version;
    /** music / image */
    public final String kind;
    /** 图标：http(s) 图片地址、data:image/...;base64 一串、或一个 emoji 字符 */
    public final String icon;
    /** 搜索方式说明（走哪个接口 / 需要什么参数），只在列表和安装确认里展示 */
    public final String search;

    private ScriptMeta(String name, String author, String desc, String version, String kind,
                       String icon, String search) {
        this.name = name;
        this.author = author;
        this.desc = desc;
        this.version = version;
        this.kind = kind;
        this.icon = icon;
        this.search = search;
    }

    public boolean isMusic() {
        return KIND_MUSIC.equals(kind);
    }

    public String kindLabel() {
        return KIND_IMAGE.equals(kind) ? "图片" : "音乐";
    }

    /**
     * 解析脚本头部注释。
     *
     * @throws IllegalArgumentException 缺少名称或类型非法（消息可直接展示给用户）
     */
    public static ScriptMeta parse(String text) {
        if (text == null || text.trim().isEmpty()) {
            throw new IllegalArgumentException("脚本内容为空");
        }
        String name = "";
        String author = "";
        String desc = "";
        String version = "";
        String kind = "";
        String icon = "";
        String search = "";

        String[] lines = text.split("\r?\n", -1);
        int limit = Math.min(lines.length, 60);   // 只看开头，正文里的注释不参与
        for (int i = 0; i < limit; i++) {
            String line = clean(lines[i]);
            if (line.isEmpty()) {
                continue;
            }
            String key = keyOf(line);
            if (key == null) {
                continue;
            }
            String value = valueOf(line);
            if (value.isEmpty()) {
                continue;
            }
            if (isEmpty(name) && isNameKey(key)) {
                name = value;
            } else if (isEmpty(author) && isAuthorKey(key)) {
                author = value;
            } else if (isEmpty(desc) && isDescKey(key)) {
                desc = value;
            } else if (isEmpty(version) && isVersionKey(key)) {
                version = value;
            } else if (isEmpty(kind) && isKindKey(key)) {
                kind = value;
            } else if (isEmpty(icon) && isIconKey(key)) {
                icon = value;
            } else if (isEmpty(search) && isSearchKey(key)) {
                search = value;
            }
        }

        if (isEmpty(name)) {
            throw new IllegalArgumentException("脚本缺少名称：请在文件开头写一行「// 脚本名称：xxx」");
        }
        if (isEmpty(kind)) {
            kind = KIND_MUSIC;
        }
        kind = kind.toLowerCase(Locale.ROOT).trim();
        if (kind.contains("图") || kind.contains("image") || kind.contains("pic")) {
            kind = KIND_IMAGE;
        } else if (kind.contains("音") || kind.contains("music") || kind.contains("audio")) {
            kind = KIND_MUSIC;
        } else {
            throw new IllegalArgumentException("适用类型只能是 music（音乐）或 image（图片），当前是「" + kind + "」");
        }
        if (isEmpty(author)) {
            author = "未署名";
        }
        if (isEmpty(version)) {
            version = "-";
        }
        return new ScriptMeta(name.trim(), author.trim(), desc.trim(), version.trim(), kind,
                icon.trim(), search.trim());
    }

    /** 去掉注释符号与首尾空白：{@code //}、{@code *}、{@code #}、{@code /*}、{@code *&#47;} */
    private static String clean(String raw) {
        String s = raw == null ? "" : raw.trim();
        while (s.startsWith("//") || s.startsWith("#")) {
            s = s.substring(s.startsWith("//") ? 2 : 1).trim();
        }
        while (s.startsWith("*") || s.startsWith("/*") || s.startsWith("!--")) {
            s = s.substring(s.startsWith("/*") ? 2 : (s.startsWith("!--") ? 3 : 1)).trim();
        }
        if (s.endsWith("*/")) {
            s = s.substring(0, s.length() - 2).trim();
        }
        return s;
    }

    /** 取键名（冒号/等号之前），没有分隔符返回 null */
    private static String keyOf(String line) {
        int idx = indexOfSeparator(line);
        if (idx <= 0) {
            // 支持「@name 网易云」这种写法
            if (line.startsWith("@") && line.length() > 1) {
                int space = line.indexOf(' ');
                return space > 1 ? line.substring(1, space) : line.substring(1);
            }
            return null;
        }
        String key = line.substring(0, idx).trim();
        return key.isEmpty() ? null : key;
    }

    private static String valueOf(String line) {
        int idx = indexOfSeparator(line);
        if (idx < 0) {
            if (line.startsWith("@")) {
                int space = line.indexOf(' ');
                return space > 0 && space + 1 < line.length() ? line.substring(space + 1).trim() : "";
            }
            return "";
        }
        return line.substring(idx + 1).trim();
    }

    private static int indexOfSeparator(String line) {
        int a = line.indexOf(':');
        int b = line.indexOf('：');
        int c = line.indexOf('=');
        int idx = -1;
        for (int v : new int[]{a, b, c}) {
            if (v >= 0 && (idx < 0 || v < idx)) {
                idx = v;
            }
        }
        return idx;
    }

    private static boolean isNameKey(String key) {
        String k = normalize(key);
        return k.equals("脚本名称") || k.equals("名称") || k.equals("名字") || k.equals("源名称")
                || k.equals("name") || k.equals("title") || k.equals("sourcename");
    }

    private static boolean isAuthorKey(String key) {
        String k = normalize(key);
        return k.equals("作者") || k.equals("脚本作者") || k.equals("author") || k.equals("by");
    }

    private static boolean isDescKey(String key) {
        String k = normalize(key);
        return k.equals("说明") || k.equals("描述") || k.equals("简介") || k.equals("介绍")
                || k.equals("脚本说明") || k.equals("desc") || k.equals("description")
                || k.equals("info") || k.equals("summary");
    }

    private static boolean isVersionKey(String key) {
        String k = normalize(key);
        return k.equals("版本") || k.equals("脚本版本") || k.equals("version") || k.equals("ver");
    }

    private static boolean isIconKey(String key) {
        String k = normalize(key);
        return k.equals("图标") || k.equals("icon") || k.equals("logo") || k.equals("头像");
    }

    private static boolean isSearchKey(String key) {
        String k = normalize(key);
        return k.equals("搜索") || k.equals("搜索方法") || k.equals("搜索方式") || k.equals("搜索接口")
                || k.equals("接口") || k.equals("search") || k.equals("api") || k.equals("endpoint");
    }

    private static boolean isKindKey(String key) {
        String k = normalize(key);
        return k.equals("类型") || k.equals("适用类型") || k.equals("源类型")
                || k.equals("kind") || k.equals("type") || k.equals("category");
    }

    private static String normalize(String key) {
        return key == null ? "" : key.replace(" ", "").replace("\t", "").trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
