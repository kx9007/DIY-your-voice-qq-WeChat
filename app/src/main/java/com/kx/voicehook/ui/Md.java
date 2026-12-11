package com.kx.voicehook.ui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 轻量 Markdown 渲染器（零依赖，纯 Spannable）。
 *
 * <p>脚本作者弹窗时往往想写得好看一点：加个标题、列表、强调、代码块，
 * 甚至给某几个字上色。系统原生 TextView 什么都不认，这里自己解一层，
 * 排版按 miuix 的观感来（标题带主色、引用带竖条、代码块带底、分隔线灰条）。
 *
 * <p>支持：
 * <pre>
 * # 一级标题   ## 二级标题   ### 三级标题
 * **粗体**  *斜体*  `行内代码`  ~~删除线~~
 * - 无序列表   1. 有序列表   &gt; 引用   --- 分隔线
 * ``` 代码块 ```
 * [文字](链接) —— 只上色，不跳转（宿主里弹浏览器容易出事）
 * | 表头 | 表头 |  表格
 * &lt;color=#ff0000&gt;红字&lt;/color&gt;  /  &lt;font color="red"&gt;红字&lt;/font&gt;
 * </pre>
 *
 * <p>不认识的行原样输出，所以普通文本（没有 Markdown）不会被打乱。
 */
public final class Md {

    /** 渲染配色：由调用方按当前主题填 */
    public static final class Style {
        public int text = 0xFF000000;
        public int sub = 0x99999999;
        public int accent = 0xFF3482FF;
        public int codeBg = 0x14FFFFFF;
        public int divider = 0x33FFFFFF;
        public float basePx = 36f;

        public Style() {
        }

        public Style(int text, int sub, int accent, int codeBg, int divider, float basePx) {
            this.text = text;
            this.sub = sub;
            this.accent = accent;
            this.codeBg = codeBg;
            this.divider = divider;
            this.basePx = basePx;
        }
    }

    private static final int SPAN = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;

    private Md() {
    }

    public static CharSequence render(String src, Style st) {
        SpannableStringBuilder out = new SpannableStringBuilder();
        if (src == null || src.isEmpty()) {
            return out;
        }
        String text = src.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = text.split("\n", -1);
        boolean inCode = false;
        boolean lastTable = false;
        StringBuilder code = new StringBuilder();

        for (int idx = 0; idx < lines.length; idx++) {
            String raw = lines[idx];
            String line = raw.trim();

            if (line.startsWith("```")) {
                if (inCode) {
                    appendCode(out, code, st);
                    code.setLength(0);
                    inCode = false;
                } else {
                    inCode = true;
                }
                lastTable = false;
                continue;
            }
            if (inCode) {
                code.append(raw).append('\n');
                continue;
            }
            if (line.isEmpty()) {
                out.append('\n');
                lastTable = false;
                continue;
            }
            if (isHr(line)) {
                int s = out.length();
                out.append("────────────");
                out.setSpan(new ForegroundColorSpan(st.divider), s, out.length(), SPAN);
                out.append('\n');
                lastTable = false;
                continue;
            }

            int level = headingLevel(line);
            if (level > 0) {
                String content = line.substring(level).trim();
                int s = out.length();
                inline(out, content, st, st.basePx);
                float scale = level == 1 ? 1.45f : (level == 2 ? 1.24f : 1.09f);
                out.setSpan(new RelativeSizeSpan(scale), s, out.length(), SPAN);
                out.setSpan(new StyleSpan(Typeface.BOLD), s, out.length(), SPAN);
                if (level <= 2) {
                    out.setSpan(new ForegroundColorSpan(st.accent), s, out.length(), SPAN);
                }
                out.append('\n');
                lastTable = false;
                continue;
            }

            if (line.startsWith(">")) {
                String content = line.substring(1).trim();
                int s = out.length();
                out.append("▎ ");
                out.setSpan(new ForegroundColorSpan(st.accent), s, out.length(), SPAN);
                int c0 = out.length();
                inline(out, content, st, st.basePx);
                out.setSpan(new ForegroundColorSpan(st.sub), c0, out.length(), SPAN);
                out.append('\n');
                lastTable = false;
                continue;
            }

            if (isBullet(line)) {
                out.append("•  ");
                inline(out, line.substring(2).trim(), st, st.basePx);
                out.append('\n');
                lastTable = false;
                continue;
            }

            int ordered = orderedMarker(line);
            if (ordered > 0) {
                int s = out.length();
                out.append(String.valueOf(ordered)).append(".  ");
                out.setSpan(new ForegroundColorSpan(st.accent), s, out.length(), SPAN);
                inline(out, line.substring(ordered > 9 ? 3 : 2).trim(), st, st.basePx);
                out.append('\n');
                lastTable = false;
                continue;
            }

            if (line.startsWith("|")) {
                if (isTableSeparator(line)) {
                    lastTable = false;
                    continue;
                }
                boolean header = !lastTable;
                String[] cells = splitRow(line);
                for (int c = 0; c < cells.length; c++) {
                    if (c > 0) {
                        int s = out.length();
                        out.append("  │  ");
                        out.setSpan(new ForegroundColorSpan(st.divider), s, out.length(), SPAN);
                    }
                    int c0 = out.length();
                    inline(out, cells[c], st, st.basePx);
                    if (header && out.length() > c0) {
                        out.setSpan(new StyleSpan(Typeface.BOLD), c0, out.length(), SPAN);
                    }
                }
                out.append('\n');
                lastTable = true;
                continue;
            }

            lastTable = false;
            inline(out, line, st, st.basePx);
            out.append('\n');
        }
        if (inCode && code.length() > 0) {
            appendCode(out, code, st);
        }
        return out;
    }

    // ---------------- 块级渲染（原生 View，表格升级） ----------------

    /**
     * 1.0.107：整体渲染为原生 View 树 —— 用 | 搭的表格不再是「│」分隔的纯文本行，
     * 而是真实边框表格：圆角外框、主色表头、斑马纹行、列分隔线（观感对齐
     * 主流文档站的参数表，但配色按模块主题走）。其余块（标题/列表/代码/引用…）
     * 仍走 {@link #render} 的 Spannable 排版，脚本作者无感。
     *
     * <p>代码块里的 | 永远是代码（围栏优先）；表格块要求整段连续 | 行，
     * 中间夹普通文本会拆成两张表，不会误吞正文。
     */
    public static LinearLayout renderBlocks(Context ctx, String src, Style st) {
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        if (src == null || src.isEmpty()) {
            return root;
        }
        String[] lines = src.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        StringBuilder plain = new StringBuilder();
        List<String[]> rows = new ArrayList<>();
        boolean inCode = false;
        for (String raw : lines) {
            String line = raw.trim();
            if (line.startsWith("```")) {
                flushTable(ctx, root, rows, st);
                inCode = !inCode;
                plain.append(raw).append('\n');
                continue;
            }
            if (inCode) {
                plain.append(raw).append('\n');
                continue;
            }
            if (line.startsWith("|")) {
                if (isTableSeparator(line)) {
                    continue;   // 对齐行只定义列，不进数据
                }
                rows.add(splitRow(line));
                continue;
            }
            flushTable(ctx, root, rows, st);
            plain.append(raw).append('\n');
        }
        flushTable(ctx, root, rows, st);
        String body = plain.toString();
        if (!body.trim().isEmpty()) {
            TextView tv = new TextView(ctx);
            tv.setText(Md.render(body, st));
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, st.basePx);
            tv.setLineSpacing(dp(ctx, 4), 1f);
            tv.setTextColor(st.text);
            root.addView(tv, matchWidth());
        }
        return root;
    }

    /** 把累计的表格行落成一张带边框的表，加进 root */
    private static void flushTable(Context ctx, LinearLayout root, List<String[]> rows, Style st) {
        if (rows.isEmpty()) {
            return;
        }
        int cols = 1;
        for (String[] r : rows) {
            cols = Math.max(cols, r.length);
        }
        // 列宽权重 = 各列最大可视宽度（CJK 记 2）：参数名列窄、说明列宽，接近文档站观感
        float[] weights = new float[cols];
        for (String[] r : rows) {
            for (int c = 0; c < cols; c++) {
                float len = visualLen(c < r.length ? r[c] : "");
                weights[c] = Math.max(weights[c], Math.max(4f, Math.min(22f, len)));
            }
        }
        int headerBg = (st.accent & 0x00FFFFFF) | 0x2E000000;   // 主色 ~18% 透明度
        int headerLine = (st.accent & 0x00FFFFFF) | 0x59000000; // 表头下沿主色加强线

        LinearLayout table = new LinearLayout(ctx);
        table.setOrientation(LinearLayout.VERTICAL);
        table.setBackground(Ui.roundStroke(ctx, st.codeBg, 10f, 1f, st.divider));

        for (int i = 0; i < rows.size(); i++) {
            boolean header = i == 0;
            if (i > 0) {
                View line = new View(ctx);
                line.setBackgroundColor(header ? headerLine : st.divider);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, header ? dp(ctx, 1.4f) : dp(ctx, 0.8f));
                table.addView(line, lp);
            }
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (header) {
                row.setBackgroundColor(headerBg);
            } else if (i % 2 == 0) {
                row.setBackgroundColor(st.codeBg);   // 斑马纹
            }
            String[] cells = rows.get(i);
            for (int c = 0; c < cols; c++) {
                if (c > 0) {
                    View sep = new View(ctx);
                    sep.setBackgroundColor(st.divider);
                    LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                            dp(ctx, 0.8f), ViewGroup.LayoutParams.MATCH_PARENT);
                    sp.topMargin = dp(ctx, 5);
                    sp.bottomMargin = dp(ctx, 5);
                    row.addView(sep, sp);
                }
                TextView tv = new TextView(ctx);
                CharSequence cs = render(c < cells.length ? cells[c] : "", st);
                if (cs.length() > 0 && cs.charAt(cs.length() - 1) == '\n') {
                    cs = cs.subSequence(0, cs.length() - 1);
                }
                tv.setText(cs);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                        st.basePx * (header ? 1.0f : 0.95f));
                tv.setTextColor(header ? st.accent : st.text);
                if (header) {
                    tv.setTypeface(Typeface.DEFAULT_BOLD);
                }
                tv.setPadding(dp(ctx, 9), dp(ctx, 6), dp(ctx, 9), dp(ctx, 6));
                row.addView(tv, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, weights[c]));
            }
            table.addView(row, matchWidth());
        }

        LinearLayout.LayoutParams tp = matchWidth();
        tp.setMargins(0, dp(ctx, 4), 0, dp(ctx, 6));
        root.addView(table, tp);
    }

    /** 可视宽度：CJK 全角记 2，其它记 1 —— 权重才贴合真实观感 */
    private static float visualLen(String s) {
        if (s == null) {
            return 0;
        }
        float n = 0;
        for (int i = 0; i < s.length(); i++) {
            n += s.charAt(i) > 0x2E80 ? 2f : 1f;
        }
        return n;
    }

    private static LinearLayout.LayoutParams matchWidth() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static int dp(Context ctx, float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 只要纯文本（列表预览用） */
    public static String plain(String src) {        if (src == null) {
            return "";
        }
        String s = src.replaceAll("(?s)```.*?```", " ")
                .replaceAll("[#*_`>|]", "")
                .replaceAll("<[^>]*>", "")
                .replaceAll("\\[([^\\]]*)]\\([^)]*\\)", "$1");
        return s.replaceAll("[ \\t]+", " ").trim();
    }

    // ---------------- 块级 ----------------

    private static void appendCode(SpannableStringBuilder out, StringBuilder code, Style st) {
        String body = code.toString();
        if (body.endsWith("\n")) {
            body = body.substring(0, body.length() - 1);
        }
        if (body.isEmpty()) {
            return;
        }
        out.append('\n');
        int s = out.length();
        String[] ls = body.split("\n", -1);
        for (int i = 0; i < ls.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            out.append("  ").append(ls[i]);
        }
        int e = out.length();
        if (e > s) {
            out.setSpan(new TypefaceSpan("monospace"), s, e, SPAN);
            out.setSpan(new BackgroundColorSpan(st.codeBg), s, e, SPAN);
            out.setSpan(new RelativeSizeSpan(0.92f), s, e, SPAN);
        }
        out.append('\n');
    }

    private static boolean isHr(String line) {
        String s = line.replace(" ", "");
        return s.length() >= 3
                && (s.equals("---") || s.equals("***") || s.equals("___")
                || s.equals("-----") || s.equals("----------"));
    }

    private static int headingLevel(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == '#') {
            i++;
        }
        if (i == 0 || i > 6 || i >= line.length()) {
            return 0;
        }
        return line.charAt(i) == ' ' || line.charAt(i) == '\t' ? i : 0;
    }

    private static boolean isBullet(String line) {
        if (line.length() < 3) {
            return false;
        }
        char c = line.charAt(0);
        return (c == '-' || c == '*' || c == '+' || c == '·') && line.charAt(1) == ' ';
    }

    private static int orderedMarker(String line) {
        int i = 0;
        while (i < line.length() && i < 3 && Character.isDigit(line.charAt(i))) {
            i++;
        }
        if (i == 0 || i + 1 >= line.length()) {
            return 0;
        }
        char dot = line.charAt(i);
        if ((dot == '.' || dot == ')' || dot == '、') && line.charAt(i + 1) == ' ') {
            try {
                return Integer.parseInt(line.substring(0, i));
            } catch (Throwable t) {
                return 0;
            }
        }
        return 0;
    }

    private static boolean isTableSeparator(String line) {
        String s = line.replace("|", "").replace(":", "").replace("-", "").replace(" ", "");
        return line.contains("-") && s.isEmpty();
    }

    private static String[] splitRow(String line) {
        String body = line.trim();
        if (body.startsWith("|")) {
            body = body.substring(1);
        }
        if (body.endsWith("|")) {
            body = body.substring(0, body.length() - 1);
        }
        return body.split("\\|", -1);
    }

    // ---------------- 行内 ----------------

    private static void inline(SpannableStringBuilder out, String s, Style st, float sizePx) {
        if (s == null || s.isEmpty()) {
            return;
        }
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) {
                out.append(s.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c == '`') {
                int j = s.indexOf('`', i + 1);
                if (j > i + 1) {
                    int s0 = out.length();
                    out.append(s, i + 1, j);
                    out.setSpan(new TypefaceSpan("monospace"), s0, out.length(), SPAN);
                    out.setSpan(new BackgroundColorSpan(st.codeBg), s0, out.length(), SPAN);
                    out.setSpan(new ForegroundColorSpan(st.accent), s0, out.length(), SPAN);
                    i = j + 1;
                    continue;
                }
            }
            if (s.startsWith("**", i)) {
                int j = s.indexOf("**", i + 2);
                if (j > i + 2) {
                    int s0 = out.length();
                    inline(out, s.substring(i + 2, j), st, sizePx);
                    out.setSpan(new StyleSpan(Typeface.BOLD), s0, out.length(), SPAN);
                    i = j + 2;
                    continue;
                }
            }
            if (s.startsWith("~~", i)) {
                int j = s.indexOf("~~", i + 2);
                if (j > i + 2) {
                    int s0 = out.length();
                    inline(out, s.substring(i + 2, j), st, sizePx);
                    out.setSpan(new StrikethroughSpan(), s0, out.length(), SPAN);
                    i = j + 2;
                    continue;
                }
            }
            if (c == '*' || c == '_') {
                int j = s.indexOf(c, i + 1);
                if (j > i + 1) {
                    int s0 = out.length();
                    inline(out, s.substring(i + 1, j), st, sizePx);
                    out.setSpan(new StyleSpan(Typeface.ITALIC), s0, out.length(), SPAN);
                    i = j + 1;
                    continue;
                }
            }
            if (c == '[') {
                int close = s.indexOf(']', i + 1);
                if (close > i && close + 1 < n && s.charAt(close + 1) == '(') {
                    int end = s.indexOf(')', close + 2);
                    if (end > close) {
                        int s0 = out.length();
                        inline(out, s.substring(i + 1, close), st, sizePx);
                        out.setSpan(new ForegroundColorSpan(st.accent), s0, out.length(), SPAN);
                        i = end + 1;
                        continue;
                    }
                }
            }
            if (c == '<') {
                int consumed = colorTag(out, s, i, st);
                if (consumed > i) {
                    i = consumed;
                    continue;
                }
                int br = closeTag(s, i);
                if (br > i) {
                    out.append('\n');
                    i = br;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
    }

    /** &lt;color=#f00&gt; / &lt;font color="#f00"&gt; / &lt;b&gt;&lt;i&gt;&lt;u&gt;，返回消费到的下标 */
    private static int colorTag(SpannableStringBuilder out, String s, int start, Style st) {
        int gt = s.indexOf('>', start);
        if (gt < 0) {
            return start;
        }
        String tag = s.substring(start + 1, gt).trim();
        String lower = tag.toLowerCase(Locale.ROOT);
        if (lower.startsWith("br")) {
            out.append('\n');
            return gt + 1;
        }
        if (lower.equals("b")) {
            int end = indexOfClose(s, "b", gt + 1);
            if (end > 0) {
                int s0 = out.length();
                inline(out, s.substring(gt + 1, end), st, st.basePx);
                out.setSpan(new StyleSpan(Typeface.BOLD), s0, out.length(), SPAN);
                return end + 4;
            }
            return start;
        }
        if (lower.equals("i")) {
            int end = indexOfClose(s, "i", gt + 1);
            if (end > 0) {
                int s0 = out.length();
                inline(out, s.substring(gt + 1, end), st, st.basePx);
                out.setSpan(new StyleSpan(Typeface.ITALIC), s0, out.length(), SPAN);
                return end + 4;
            }
            return start;
        }
        if (lower.equals("u")) {
            int end = indexOfClose(s, "u", gt + 1);
            if (end > 0) {
                int s0 = out.length();
                inline(out, s.substring(gt + 1, end), st, st.basePx);
                out.setSpan(new android.text.style.UnderlineSpan(), s0, out.length(), SPAN);
                return end + 4;
            }
            return start;
        }
        int color = 0;
        String name = "color";
        if (lower.startsWith("color") || lower.startsWith("font")) {
            name = lower.startsWith("font") ? "font" : "color";
            color = colorFromTag(tag);
        } else if (lower.startsWith("span")) {
            name = "span";
            color = colorFromTag(tag);
        } else {
            return start;
        }
        if (color == 0) {
            return start;
        }
        int end = indexOfClose(s, name, gt + 1);
        if (end < 0) {
            return start;
        }
        int s0 = out.length();
        inline(out, s.substring(gt + 1, end), st, st.basePx);
        if (out.length() > s0) {
            out.setSpan(new ForegroundColorSpan(color), s0, out.length(), SPAN);
        }
        return end + name.length() + 3;
    }

    private static int closeTag(String s, int start) {
        int gt = s.indexOf('>', start);
        if (gt < 0) {
            return start;
        }
        String tag = s.substring(start + 1, gt).trim().toLowerCase(Locale.ROOT);
        return tag.equals("br") || tag.equals("br/") || tag.equals("br /") ? gt + 1 : start;
    }

    private static int indexOfClose(String s, String name, int from) {
        String needle = "</" + name;
        String lower = s.toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(needle, from);
        return idx;
    }

    /** 从标签里抠颜色：`color=#ff0000` / `color="red"` / `color: rgb(0,0,0)` */
    private static int colorFromTag(String tag) {
        String t = tag;
        int at = t.toLowerCase(Locale.ROOT).indexOf("color");
        if (at >= 0) {
            t = t.substring(at + 5);
        }
        int eq = 0;
        while (eq < t.length() && (t.charAt(eq) == '=' || t.charAt(eq) == ':' || t.charAt(eq) == ' '
                || t.charAt(eq) == '\t' || t.charAt(eq) == '"' || t.charAt(eq) == '\'')) {
            eq++;
        }
        if (eq >= t.length()) {
            return 0;
        }
        int end = eq;
        while (end < t.length()) {
            char c = t.charAt(end);
            if (c == '"' || c == '\'' || c == ' ' || c == ';' || c == '/') {
                break;
            }
            end++;
        }
        if (end <= eq) {
            return 0;
        }
        return parseColor(t.substring(eq, end));
    }

    public static int parseColor(String raw) {
        if (raw == null) {
            return 0;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return 0;
        }
        if (v.startsWith("#")) {
            String hex = v.substring(1);
            if (hex.length() == 3) {
                hex = "" + hex.charAt(0) + hex.charAt(0) + hex.charAt(1) + hex.charAt(1)
                        + hex.charAt(2) + hex.charAt(2);
            }
            if (hex.length() == 8) {
                hex = hex.substring(2);   // #AARRGGBB 只取 RGB
            }
            if (hex.length() != 6) {
                return 0;
            }
            try {
                return 0xFF000000 | Integer.parseInt(hex, 16);
            } catch (Throwable t) {
                return 0;
            }
        }
        if (v.startsWith("rgb")) {
            int a = v.indexOf('(');
            int b = v.indexOf(')');
            if (a > 0 && b > a) {
                String[] parts = v.substring(a + 1, b).split(",");
                if (parts.length >= 3) {
                    try {
                        return Color.rgb((int) Float.parseFloat(parts[0].trim()),
                                (int) Float.parseFloat(parts[1].trim()),
                                (int) Float.parseFloat(parts[2].trim()));
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (v.equals("red")) return 0xFFFF3B30;
        if (v.equals("orange")) return 0xFFFF9500;
        if (v.equals("yellow")) return 0xFFFFCC00;
        if (v.equals("green")) return 0xFF34C759;
        if (v.equals("teal")) return 0xFF00B39B;
        if (v.equals("blue")) return 0xFF3482FF;
        if (v.equals("purple")) return 0xFF9B59FF;
        if (v.equals("pink")) return 0xFFFF6B9D;
        if (v.equals("gray") || v.equals("grey")) return 0xFF8E8E93;
        if (v.equals("white")) return 0xFFFFFFFF;
        if (v.equals("black")) return 0xFF000000;
        return 0;
    }
}
