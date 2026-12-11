package com.kx.voicehook.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * miuix（HyperOS）风格的通用弹窗：脚本 alert / confirm / prompt 与模块内提示共用。
 *
 * <p>规范要点（对照 miuix 的 Dialog 组件）：
 * <ul>
 *   <li>卡片 24dp 连续圆角、容器底色、顶部一条随「脚本类型」变色的小色条</li>
 *   <li>标题 16.5sp 粗体，正文 12.5sp，行距宽松，正文支持 Markdown（见 {@link Md}）</li>
 *   <li>按钮是胶囊，主按钮填充强调色、次按钮容器色，等宽并排</li>
 *   <li>尺寸自适应：内容少窗口就小，超过半屏才出现滚动</li>
 * </ul>
 *
 * <p>两种承载方式：
 * <ul>
 *   <li>{@link #alert}/{@link #confirm}/{@link #prompt} —— 独立 Dialog 窗口，模块 App 里用</li>
 *   <li>{@link #alertOverlay}/{@link #confirmOverlay}/{@link #promptOverlay} —— 挂在宿主里
 *       悬浮窗的根容器上。宿主进程里另开 Dialog 窗口会被悬浮球盖住、还收不到点击（实测），
 *       所以走自家遮罩层，层级和触摸都由我们说了算。</li>
 * </ul>
 */
public final class MiuixDialog {

    /** 结果回调：ok=点了主按钮，text=输入框内容（alert 时为空） */
    public interface Result {
        void onResult(boolean ok, String text);
    }

    /** 关闭动作（Dialog 或遮罩层各有一套） */
    interface Dismisser {
        void dismiss();
    }

    private MiuixDialog() {
    }

    /** promptUri 设置、buildCard 消费：这一次的输入框要不要用 URI 键盘 */
    private static boolean sUriInput;

    // ---------------- Dialog 版（模块 App） ----------------

    public static Dialog alert(Context ctx, String title, String body) {
        return alert(ctx, title, body, null);
    }

    public static Dialog alert(Context ctx, String title, String body, String kind) {
        return dialog(ctx, title, body, kind, "知道了", null, false, null, null);
    }

    public static Dialog alert(Context ctx, String title, String body, String kind, String okText) {
        return dialog(ctx, title, body, kind, okText == null ? "知道了" : okText,
                null, false, null, null);
    }

    public static Dialog confirm(Context ctx, String title, String body, String kind,
                                 String okText, String cancelText, Result cb) {
        return dialog(ctx, title, body, kind, okText == null ? "确定" : okText,
                cancelText == null ? "取消" : cancelText, false, null, cb);
    }

    public static Dialog prompt(Context ctx, String title, String body, String kind,
                                String defaultValue, String okText, String cancelText, Result cb) {
        return dialog(ctx, title, body, kind, okText == null ? "确定" : okText,
                cancelText == null ? "取消" : cancelText, true, defaultValue, cb);
    }

    /**
     * 专门的「粘链接」输入框：单行 + URI 类型。
     *
     * <p>普通输入框是多行文本框，中文输入法会一直开着，打字时全是候选词；
     * URL 里还有 {@code : / . -} 这些符号，拼音键盘上得来回切。改成 URI 类型后
     * 键盘直接是英文符号页，粘链接和手打都顺。
     */
    public static Dialog promptUri(Context ctx, String title, String body, String kind,
                                   String defaultValue, String okText, String cancelText, Result cb) {
        sUriInput = true;
        try {
            return dialog(ctx, title, body, kind, okText == null ? "确定" : okText,
                    cancelText == null ? "取消" : cancelText, true, defaultValue, cb);
        } finally {
            sUriInput = false;
        }
    }

    private static Dialog dialog(Context ctx, String title, String body, String kind,
                                 String okText, final String cancelText, boolean withInput,
                                 String defaultValue, Result cb) {
        final Dialog dialog = new Dialog(ctx);
        final Dismisser dismisser = new Dismisser() {
            @Override
            public void dismiss() {
                try {
                    dialog.dismiss();
                } catch (Throwable ignored) {
                }
            }
        };
        LinearLayout card = buildCard(ctx, title, body, kind, okText, cancelText,
                withInput, defaultValue, cb, dismisser);
        dialog.setContentView(card);
        dialog.setCanceledOnTouchOutside(cancelText != null);
        dialog.setCancelable(true);
        try {
            dialog.show();
        } catch (Throwable t) {
            return dialog;
        }
        Window window = dialog.getWindow();
        if (window != null) {
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int w = (int) Math.min(dm.widthPixels * 0.88f, Ui.dp(ctx, 380));
            window.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setDimAmount(0.45f);
        }
        return dialog;
    }

    // ---------------- 遮罩版（宿主进程，挂在悬浮窗 root 上） ----------------

    public static View alertOverlay(ViewGroup host, Context ctx, String title, String body,
                                    String kind) {
        return overlay(host, ctx, title, body, kind, "知道了", null, false, null, null);
    }

    public static View confirmOverlay(ViewGroup host, Context ctx, String title, String body,
                                      String kind, String okText, String cancelText, Result cb) {
        return overlay(host, ctx, title, body, kind, okText == null ? "确定" : okText,
                cancelText == null ? "取消" : cancelText, false, null, cb);
    }

    public static View promptOverlay(ViewGroup host, Context ctx, String title, String body,
                                     String kind, String defaultValue, String okText,
                                     String cancelText, Result cb) {
        return overlay(host, ctx, title, body, kind, okText == null ? "确定" : okText,
                cancelText == null ? "取消" : cancelText, true, defaultValue, cb);
    }

    /** 列表选择回调：index 是选项下标（labels 的下标） */
    public interface Choice {
        void onPick(int index);
    }

    /**
     * 列表选择浮层（音质档位这类单选场景）：卡片里竖排选项行，
     * 点一个选项关窗回调，底部保留「取消」。视觉沿用 buildCard 的卡片骨架。
     */
    public static View choiceOverlay(ViewGroup host, Context ctx, String title,
                                     String[] labels, String kind, final Choice cb) {
        if (host == null || labels == null || labels.length == 0) {
            return null;
        }
        final FrameLayout scrim = new FrameLayout(ctx);
        scrim.setBackgroundColor(0x8C000000);
        scrim.setClickable(true);
        scrim.setFocusable(true);
        scrim.setElevation(Ui.dp(ctx, 48));   // 与 confirmOverlay 同高，盖住面板卡片

        final Dismisser dismisser = new Dismisser() {
            @Override
            public void dismiss() {
                try {
                    host.removeView(scrim);
                } catch (Throwable ignored) {
                }
            }
        };

        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int accent = Ui.kindAccent(ctx, kind);
        int panel = Ui.isDark(ctx) ? Ui.BACKGROUND_DARK : Ui.BACKGROUND_LIGHT;
        int textColor = Ui.isDark(ctx) ? Ui.ON_BACKGROUND_DARK : Ui.ON_BACKGROUND_LIGHT;
        int subColor = Ui.isDark(ctx) ? Ui.ON_BG_VARIANT_DARK : Ui.ON_BG_VARIANT_LIGHT;

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundStroke(ctx, panel, 24f, 0.8f,
                Ui.isDark(ctx) ? 0x33FFFFFF : 0x14000000));
        box.setClickable(true);
        Ui.pad(box, ctx, 20, 18, 20, 16);

        View bar = new View(ctx);
        bar.setBackground(Ui.round(ctx, accent, 3f));
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                Ui.dp(ctx, 28), Ui.dp(ctx, 3.5f));
        barParams.setMargins(0, 0, 0, Ui.dp(ctx, 12));
        box.addView(bar, barParams);

        TextView titleView = Ui.text(ctx, title, 16.5f, textColor, true);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(titleView);

        LinearLayout options = new LinearLayout(ctx);
        options.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView opt = new TextView(ctx);
            opt.setText(labels[i]);
            opt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            opt.setTextColor(textColor);
            opt.setBackground(Ui.roundStroke(ctx,
                    Ui.isDark(ctx) ? 0x14FFFFFF : 0x0A000000, 10f, 0.8f,
                    Ui.isDark(ctx) ? 0x26FFFFFF : 0x12000000));
            Ui.pad(opt, ctx, 14, 11, 14, 11);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(ctx, i == 0 ? 12 : 8);
            opt.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismisser.dismiss();
                    cb.onPick(idx);
                }
            });
            options.addView(opt, lp);
        }

        ScrollView scroll = new BoundedScrollView(ctx, (int) (dm.heightPixels * 0.5f));
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(options, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView cancel = Ui.secondaryButton(ctx, "取消");
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.topMargin = Ui.dp(ctx, 14);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismisser.dismiss();
            }
        });
        box.addView(cancel, cancelLp);

        int w = (int) Math.min(dm.widthPixels * 0.88f, Ui.dp(ctx, 380));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(
                w, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        scrim.addView(box, cardLp);
        host.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scrim.bringToFront();
        return scrim;
    }

    private static View overlay(final ViewGroup host, Context ctx, String title, String body,
                                String kind, String okText, final String cancelText,
                                boolean withInput, String defaultValue, Result cb) {
        if (host == null) {
            return null;
        }
        final FrameLayout scrim = new FrameLayout(ctx);
        scrim.setBackgroundColor(0x8C000000);
        scrim.setClickable(true);
        scrim.setFocusable(true);
        // 关键：宿主里所有浮层都在同一个 decorView 里，触摸是按 Z(elevation) 分发的。
        // 面板卡片 16dp、悬浮球也有 elevation，遮罩必须比它们都高，否则点击会被下面那层吃掉。
        scrim.setElevation(Ui.dp(ctx, 48));

        final Dismisser dismisser = new Dismisser() {
            @Override
            public void dismiss() {
                try {
                    host.removeView(scrim);
                } catch (Throwable ignored) {
                }
            }
        };

        LinearLayout card = buildCard(ctx, title, body, kind, okText, cancelText,
                withInput, defaultValue, cb, dismisser);
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int w = (int) Math.min(dm.widthPixels * 0.88f, Ui.dp(ctx, 380));
        scrim.addView(card, new FrameLayout.LayoutParams(
                w, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // 点空白处 = 取消（和系统弹窗一致）
        if (cancelText != null) {
            scrim.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    dismisser.dismiss();
                }
            });
        }
        host.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scrim.bringToFront();
        return scrim;
    }

    // ---------------- 卡片本体 ----------------

    /** 只触发一次的回调包装：遮罩移除、按钮点击都走它，不会重复回调 */
    static final class OnceResult implements Result {
        private final Result inner;
        private boolean fired;

        OnceResult(Result inner) {
            this.inner = inner;
        }

        @Override
        public void onResult(boolean ok, String text) {
            fire(ok, text);
        }

        void fire(boolean ok, String text) {
            if (fired) {
                return;
            }
            fired = true;
            if (inner != null) {
                inner.onResult(ok, text);
            }
        }
    }

    private static LinearLayout buildCard(final Context ctx, String title, String body, String kind,
                                          String okText, final String cancelText, boolean withInput,
                                          String defaultValue, Result rawCb,
                                          final Dismisser dismisser) {
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        int accent = Ui.kindAccent(ctx, kind);
        int panel = Ui.isDark(ctx) ? Ui.BACKGROUND_DARK : Ui.BACKGROUND_LIGHT;
        int textColor = Ui.isDark(ctx) ? Ui.ON_BACKGROUND_DARK : Ui.ON_BACKGROUND_LIGHT;
        int subColor = Ui.isDark(ctx) ? Ui.ON_BG_VARIANT_DARK : Ui.ON_BG_VARIANT_LIGHT;

        final OnceResult cb = rawCb == null ? null : new OnceResult(rawCb);

        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(Ui.roundStroke(ctx, panel, 24f, 0.8f,
                Ui.isDark(ctx) ? 0x33FFFFFF : 0x14000000));
        box.setClickable(true);   // 吃掉点击，别透传到遮罩
        Ui.pad(box, ctx, 20, 18, 20, 16);

        View bar = new View(ctx);
        bar.setBackground(Ui.round(ctx, accent, 3f));
        LinearLayout.LayoutParams barParams = new LinearLayout.LayoutParams(
                Ui.dp(ctx, 28), Ui.dp(ctx, 3.5f));
        barParams.setMargins(0, 0, 0, Ui.dp(ctx, 12));
        box.addView(bar, barParams);

        if (!isEmpty(title)) {
            TextView titleView = Ui.text(ctx, title, 16.5f, textColor, true);
            titleView.setMaxLines(3);
            titleView.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(titleView);
        }

        boolean hasBody = !isEmpty(body);
        Md.Style style = new Md.Style(textColor, subColor, accent,
                Ui.isDark(ctx) ? 0x1FFFFFFF : 0x0D000000,
                Ui.isDark(ctx) ? 0x33FFFFFF : 0x1A000000,
                TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, dm));

        final EditText input;
        if (withInput) {
            input = new EditText(ctx);
            input.setText(defaultValue == null ? "" : defaultValue);
            if (sUriInput) {
                input.setSingleLine(true);
                input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
                input.setHint("在这里粘贴链接");
            } else {
                input.setHint("在这里输入");
                input.setSingleLine(false);
                input.setMinLines(1);
                input.setMaxLines(4);
                input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
            }
            input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            input.setTextColor(textColor);
            input.setHintTextColor(subColor);
            input.setBackground(Ui.round(ctx, Ui.isDark(ctx) ? 0xFF2D2D2D : 0xFFF0F0F0, 12f));
            Ui.pad(input, ctx, 12, 10, 12, 10);
            sUriInput = false;
        } else {
            input = null;
        }

        LinearLayout inner = new LinearLayout(ctx);
        inner.setOrientation(LinearLayout.VERTICAL);
        if (hasBody) {
            // 1.0.107：块级渲染 —— | 表格升级为原生边框表格（主色表头/斑马纹/列分隔线），
            // 其余 Markdown 块仍走 Md.render 的 Spannable 排版
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.setMargins(0, Ui.dp(ctx, 10), 0, 0);
            inner.addView(Md.renderBlocks(ctx, body, style), cp);
        }
        if (input != null) {
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ip.setMargins(0, Ui.dp(ctx, 12), 0, 0);
            inner.addView(input, ip);
        }
        if (inner.getChildCount() > 0) {
            ScrollView scroll = new BoundedScrollView(ctx, (int) (dm.heightPixels * 0.46f));
            scroll.setVerticalScrollBarEnabled(false);
            scroll.addView(inner, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            box.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Ui.pad(actions, ctx, 0, 18, 0, 0);

        if (cancelText != null) {
            TextView cancel = Ui.secondaryButton(ctx, cancelText);
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp1.setMargins(0, 0, Ui.dp(ctx, 8), 0);
            actions.addView(cancel, lp1);
            cancel.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    // 先关窗再回调：回调里脚本可能立刻弹下一个窗，
                    // 顺序反了会出现「新窗被旧窗盖住」的鬼影
                    dismisser.dismiss();
                    if (cb != null) {
                        cb.fire(false, "");
                    }
                }
            });
        }

        TextView ok = Ui.primaryButton(ctx, okText);
        ok.setTextColor(Color.WHITE);
        actions.addView(ok, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ok.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String value = input == null || input.getText() == null
                        ? "" : input.getText().toString();
                dismisser.dismiss();
                if (cb != null) {
                    cb.fire(true, value);
                }
            }
        });
        box.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (input != null) {
            input.requestFocus();
        }
        return box;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** 内容短就贴合内容，超过上限才滚动 —— 弹窗不会出现一大片空白 */
    static final class BoundedScrollView extends ScrollView {
        private final int maxHeightPx;

        BoundedScrollView(Context context, int maxHeightPx) {
            super(context);
            this.maxHeightPx = maxHeightPx;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(
                    maxHeightPx, MeasureSpec.AT_MOST));
        }
    }
}
