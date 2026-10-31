package com.dsh.padkeymap.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.dsh.padkeymap.EvdevMap;
import com.dsh.padkeymap.KeyNames;
import com.dsh.padkeymap.R;

/**
 * 界面小零件的工厂。
 *
 * <p>设计系统里凡是「要动态生成、且横竖屏都要长得一样」的东西都放这里，
 * 避免同一套视觉在多个地方各写一遍。
 *
 * <p>键帽（keycap）是这套界面的核心视觉语言：映射规则、方案对照、捕捉结果
 * 全都用键帽表达，用户一眼就能把它和键盘上的实体键对应起来。
 */
public final class Ui {

    /** 键帽配色：普通 / 主色（目标键）/ 灰（占位） */
    public static final int KEY_NORMAL = 0;
    public static final int KEY_ACCENT = 1;
    public static final int KEY_MUTE   = 2;

    private Ui() { }

    public static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    public static int col(Context c, int colorRes) {
        return c.getResources().getColor(colorRes, c.getTheme());
    }

    /**
     * 造一颗键帽。
     *
     * <p>TextView 没法直接「应用样式」，所以用 {@link ContextThemeWrapper}
     * 把 {@code @style/Key} 套进构造上下文 —— 这样尺寸、字重、内边距
     * 全都来自样式表，改样式表就全局生效。
     */
    public static TextView keycap(Context c, String text, int variant) {
        TextView tv = new TextView(new ContextThemeWrapper(c, R.style.Key));
        tv.setText(text);
        tv.setSingleLine(true);
        switch (variant) {
            case KEY_ACCENT:
                tv.setBackgroundResource(R.drawable.bg_key_accent);
                tv.setTextColor(col(c, R.color.key_accent_text));
                break;
            case KEY_MUTE:
                tv.setBackgroundResource(R.drawable.bg_key_mute);
                tv.setTextColor(col(c, R.color.key_mute_text));
                break;
            default:
                tv.setBackgroundResource(R.drawable.bg_key);
                tv.setTextColor(col(c, R.color.key_text));
                break;
        }
        return tv;
    }

    /** 把一颗键帽塞进水平容器，用标准高度 */
    public static TextView addKeycap(Context c, LinearLayout row, String text, int variant) {
        return addKeycap(c, row, text, variant, c.getResources().getDimension(R.dimen.key_h));
    }

    /** 指定高度的版本（方案对照表里用矮一点的键帽，省纵向空间） */
    public static TextView addKeycap(Context c, LinearLayout row, String text, int variant, float heightPx) {
        TextView tv = keycap(c, text, variant);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, (int) heightPx);
        if (row.getChildCount() > 0) lp.setMarginStart(dp(c, 4));
        row.addView(tv, lp);
        return tv;
    }

    /**
     * 把一串 evdev 码渲染成键帽（组合键就是多颗并排）。
     *
     * @param accent true 用主色键帽（表示「产出的键」）
     */
    public static void addCombo(Context c, LinearLayout row, int[] evdev, boolean accent) {
        for (int ev : evdev) {
            int ac = EvdevMap.toAndroid(ev);
            String name = ac > 0 ? KeyNames.name(ac) : ("evdev " + ev);
            addKeycap(c, row, name, accent ? KEY_ACCENT : KEY_NORMAL);
        }
    }

    /** 矮键帽高度，给方案对照表用 */
    public static float smallKeyHeight(Context c) {
        return c.getResources().getDimension(R.dimen.key_h_sm);
    }

    /** 键帽之间的「→」 */
    public static void addArrow(Context c, LinearLayout row) {
        TextView tv = new TextView(c);
        tv.setText("→");
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, c.getResources().getDimension(R.dimen.fs_label));
        tv.setTextColor(col(c, R.color.text_tertiary));
        tv.setIncludeFontPadding(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(c, 6));
        lp.setMarginEnd(dp(c, 6));
        row.addView(tv, lp);
    }

    /** 水平方向上的一段空白 */
    public static void addGap(Context c, LinearLayout row, int dp) {
        View v = new View(c);
        row.addView(v, new LinearLayout.LayoutParams(dp(c, dp), 1));
    }

    /** 竖向的一段空白 */
    public static void addVGap(Context c, LinearLayout col, int dp) {
        View v = new View(c);
        col.addView(v, new LinearLayout.LayoutParams(1, dp(c, dp)));
    }

    /** 竖向小标题（键帽行前面那个「源键」标签） */
    public static TextView label(Context c, String text) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, c.getResources().getDimension(R.dimen.fs_label));
        tv.setTextColor(col(c, R.color.text_secondary));
        tv.setIncludeFontPadding(false);
        tv.setTypeface(Typeface.DEFAULT);
        return tv;
    }

    /** 按下时「缩一下再弹回」——比默认的灰色涟漪轻快，也更像原生 Material */
    public static void pop(View v) {
        v.animate().cancel();
        v.setScaleX(0.97f);
        v.setScaleY(0.97f);
        v.animate().scaleX(1f).scaleY(1f)
                .setDuration(180)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }

    /** 过滤：把键名和键码都参与匹配，输 ctrl、17、语言 都能命中 */
    public static boolean matches(String name, int keycode, String q) {
        if (q == null || q.isEmpty()) return true;
        String s = q.toLowerCase();
        if (name.toLowerCase().contains(s)) return true;
        return String.valueOf(keycode).contains(s);
    }
}
