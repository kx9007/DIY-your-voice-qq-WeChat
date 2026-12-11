package com.kx.voicehook.send;

import android.app.Activity;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.kx.voicehook.core.AppConfig;

import java.util.LinkedList;
import java.util.List;

/**
 * 在宿主界面里定位“按住 说话”按钮。
 * 优先用 id 名（兼容性最好），找不到再按文案/描述兜底，因此换版本一般不用改。
 */
final class VoiceButtonFinder {

    private VoiceButtonFinder() {
    }

    static View find(View root, AppConfig.VoiceButton hints, String pkg) {
        if (root == null || hints == null) {
            return null;
        }
        int limit = 800;
        LinkedList<View> queue = new LinkedList<>();
        queue.add(root);
        while (!queue.isEmpty() && limit-- > 0) {
            View view = queue.removeFirst();
            if (matches(view, hints, pkg)) {
                return view;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    View child = group.getChildAt(i);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        }
        return null;
    }

    static View findByIdNames(View root, List<String> idNames, String pkg) {
        if (root == null || idNames == null || idNames.isEmpty()) {
            return null;
        }
        int limit = 800;
        LinkedList<View> queue = new LinkedList<>();
        queue.add(root);
        while (!queue.isEmpty() && limit-- > 0) {
            View view = queue.removeFirst();
            if (matchesId(view, idNames, pkg)) {
                return view;
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    View child = group.getChildAt(i);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        }
        return null;
    }

    /**
     * 找「语音 / 键盘」切换按钮。微信 8.x 的聊天页默认沿用上次模式，
     * 如果用户上次用的是键盘，底部就没有「按住 说话」，必须先点这个按钮切回来。
     * 该按钮是纯图标，没有文字，只能靠 contentDescription 识别。
     */
    static View findVoiceSwitch(View root, List<String> hints) {
        if (root == null || hints == null || hints.isEmpty()) {
            return null;
        }
        int screenH = root.getHeight() > 0 ? root.getHeight()
                : root.getResources().getDisplayMetrics().heightPixels;
        // 语音/键盘切换一定在底部栏，限制在下半屏，避免命中设置页、菜单里的同名词条
        int minY = (int) (screenH * 0.5f);

        View best = null;
        LinkedList<View> queue = new LinkedList<>();
        queue.add(root);
        int limit = 900;
        while (!queue.isEmpty() && limit-- > 0) {
            View view = queue.removeFirst();
            if (view == null || !view.isShown() || view.getVisibility() != View.VISIBLE) {
                continue;
            }
            String desc = view.getContentDescription() == null
                    ? "" : normalize(view.getContentDescription().toString());
            String text = view instanceof TextView && ((TextView) view).getText() != null
                    ? normalize(((TextView) view).getText().toString()) : "";
            for (String hint : hints) {
                String target = normalize(hint);
                if (target.isEmpty()) {
                    continue;
                }
                if (desc.contains(target) || text.contains(target)) {
                    int[] loc = new int[2];
                    try {
                        view.getLocationInWindow(loc);
                    } catch (Throwable t) {
                        continue;
                    }
                    if (loc[1] < minY) {
                        // 不在底部栏，不是聊天页的那个开关
                        continue;
                    }
                    if (view.isClickable()) {
                        return view;
                    }
                    if (best == null) {
                        best = view;
                    }
                }
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    View child = group.getChildAt(i);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        }
        return best;
    }

    /**
     * 最后的兜底：聊天页底部那条「按住 说话」是横贯几乎整屏、高度约 40~60dp 的可点区域。
     * 宿主换了自定义 View（不再是 TextView）时，按形状取最靠下的那个。
     */
    static View findLongStrip(View root) {
        if (root == null) {
            return null;
        }
        int screenW = root.getWidth() > 0 ? root.getWidth()
                : root.getResources().getDisplayMetrics().widthPixels;
        float density = root.getResources().getDisplayMetrics().density;
        int minH = (int) (32 * density);
        int maxH = (int) (80 * density);
        int minW = (int) (screenW * 0.55f);

        View best = null;
        int bestBottom = -1;
        LinkedList<View> queue = new LinkedList<>();
        queue.add(root);
        int limit = 900;
        while (!queue.isEmpty() && limit-- > 0) {
            View view = queue.removeFirst();
            if (view == null || !view.isShown() || view.getVisibility() != View.VISIBLE) {
                continue;
            }
            // 文字模式下底部那条长条是输入框，点它只会弹键盘，绝不能当成“按住说话”
            if (view instanceof android.widget.EditText) {
                continue;
            }
            int w = view.getWidth();
            int h = view.getHeight();
            if (w >= minW && h >= minH && h <= maxH) {
                int[] loc = new int[2];
                try {
                    view.getLocationInWindow(loc);
                } catch (Throwable t) {
                    continue;
                }
                int bottom = loc[1] + h;
                if (bottom > bestBottom) {
                    bestBottom = bottom;
                    best = view;
                }
            }
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++) {
                    View child = group.getChildAt(i);
                    if (child != null) {
                        queue.add(child);
                    }
                }
            }
        }
        return best;
    }

    private static boolean matches(View view, AppConfig.VoiceButton hints, String pkg) {
        if (view == null || !view.isShown() || view.getVisibility() != View.VISIBLE) {
            return false;
        }
        if (matchesId(view, hints.idNames, pkg)) {
            return true;
        }
        String text = null;
        if (view instanceof TextView) {
            CharSequence cs = ((TextView) view).getText();
            text = cs == null ? "" : cs.toString();
        }
        String desc = view.getContentDescription() == null ? "" : view.getContentDescription().toString();
        for (String hint : hints.textHints) {
            String target = normalize(hint);
            if (target.isEmpty()) {
                continue;
            }
            if (text != null && normalize(text).contains(target)) {
                return true;
            }
            if (normalize(desc).contains(target)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesId(View view, List<String> idNames, String pkg) {
        if (view == null || idNames == null || pkg == null) {
            return false;
        }
        int viewId = view.getId();
        if (viewId == View.NO_ID) {
            return false;
        }
        for (String name : idNames) {
            try {
                int id = view.getResources().getIdentifier(name, "id", pkg);
                if (id != 0 && id == viewId) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static String normalize(String s) {
        if (s == null) {
            return "";
        }
        return s.replace(" ", "").replace("\u00A0", "").replace("\u3000", "").trim();
    }

    static void pressAndRelease(final View view, final int holdMs, final Runnable onRelease) {
        final long downTime = SystemClock.uptimeMillis();
        final float x = Math.max(1f, view.getWidth() / 2f);
        final float y = Math.max(1f, view.getHeight() / 2f);
        try {
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
            view.dispatchTouchEvent(down);
            down.recycle();
        } catch (Throwable ignored) {
            if (onRelease != null) {
                onRelease.run();
            }
            return;
        }
        com.kx.voicehook.core.MainThread.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    long upTime = SystemClock.uptimeMillis();
                    MotionEvent up = MotionEvent.obtain(downTime, upTime, MotionEvent.ACTION_UP, x, y, 0);
                    view.dispatchTouchEvent(up);
                    up.recycle();
                    view.setPressed(false);
                } catch (Throwable ignored) {
                } finally {
                    if (onRelease != null) {
                        onRelease.run();
                    }
                }
            }
        }, holdMs);
    }

    static Activity activityOf(View view) {
        if (view == null) {
            return null;
        }
        android.content.Context ctx = view.getContext();
        while (ctx instanceof android.content.ContextWrapper) {
            if (ctx instanceof Activity) {
                return (Activity) ctx;
            }
            ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }
}
