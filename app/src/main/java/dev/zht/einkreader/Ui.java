package dev.zht.einkreader;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 墨水屏控件工厂：纯白底 + 纯黑字，按下反色，无任何动画 */
final class Ui {
    static int BLACK = Color.BLACK;
    static int WHITE = Color.WHITE;

    /** 跟阅读配色同步（每次进入页面/改设置时调用） */
    static void refreshTheme(Context c) {
        Theme.reload(c);
        WHITE = Theme.bg();
        BLACK = Theme.ink();
    }

    private Ui() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static TextView text(Context c, String s, float sp) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(BLACK);
        t.setBackgroundColor(WHITE);
        t.setPadding(dp(c, 6), dp(c, 6), dp(c, 6), dp(c, 6));
        return t;
    }

    /** 描边按钮：按下时黑底白字（反色反馈，无动画） */
    static TextView btn(Context c, String s, View.OnClickListener l) {
        TextView t = text(c, s, 16);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(c, 48));
        t.setPadding(dp(c, 12), dp(c, 8), dp(c, 12), dp(c, 8));
        int stroke = Math.max(1, dp(c, 1));
        StateListDrawable bg = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(BLACK);
        pressed.setStroke(stroke, BLACK);
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(WHITE);
        normal.setStroke(stroke, BLACK);
        bg.addState(new int[]{android.R.attr.state_pressed}, pressed);
        bg.addState(new int[]{android.R.attr.state_selected}, pressed);
        bg.addState(new int[]{}, normal);
        t.setBackground(bg);
        t.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_pressed}, {android.R.attr.state_selected}, {}},
                new int[]{WHITE, WHITE, BLACK}));
        t.setClickable(true);
        t.setFocusable(true);
        if (l != null) t.setOnClickListener(l);
        return t;
    }

    /** 白底黑描边，按下反色的通用背景（供卡片/行使用） */
    static android.graphics.drawable.StateListDrawable borderBg(Context c) {
        int stroke = Math.max(1, dp(c, 1));
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(BLACK);
        pressed.setStroke(stroke, BLACK);
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(WHITE);
        normal.setStroke(stroke, BLACK);
        bg.addState(new int[]{android.R.attr.state_pressed}, pressed);
        bg.addState(new int[]{}, normal);
        return bg;
    }

    static ColorStateList inkColors() {
        return new ColorStateList(
                new int[][]{{android.R.attr.state_pressed}, {}},
                new int[]{WHITE, BLACK});
    }

    static View divider(Context c) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        v.setBackgroundColor(BLACK);
        return v;
    }

    static LinearLayout.LayoutParams weight1() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
