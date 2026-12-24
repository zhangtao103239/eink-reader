package dev.zht.einkreader;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    private static SharedPreferences sp;

    private Prefs() {}

    static void init(Context c) {
        if (sp == null) sp = c.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static int fontSize() { return sp.getInt("fontSize", 24); }
    static void setFontSize(int v) { sp.edit().putInt("fontSize", v).apply(); }

    static float lineSpacing() { return sp.getFloat("lineSpacing", 1.5f); }
    static void setLineSpacing(float v) { sp.edit().putFloat("lineSpacing", v).apply(); }

    /** 字重 0..100（0 常规，越大越粗） */
    static int weight() { return sp.getInt("weight", 0); }
    static void setWeight(int v) { sp.edit().putInt("weight", v).apply(); }

    static int marginLeftDp() { return sp.getInt("marginLeftDp", sp.getInt("marginDp", 16)); }
    static void setMarginLeftDp(int v) { sp.edit().putInt("marginLeftDp", v).apply(); }

    static int marginRightDp() { return sp.getInt("marginRightDp", sp.getInt("marginDp", 16)); }
    static void setMarginRightDp(int v) { sp.edit().putInt("marginRightDp", v).apply(); }

    static int marginTopDp() { return sp.getInt("marginTopDp", 20); }
    static void setMarginTopDp(int v) { sp.edit().putInt("marginTopDp", v).apply(); }

    /** 下边距允许为负，用于压掉页脚下方多余空白 */
    static int marginBottomDp() { return sp.getInt("marginBottomDp", 4); }
    static void setMarginBottomDp(int v) { sp.edit().putInt("marginBottomDp", v).apply(); }

    static boolean indent() { return sp.getBoolean("indent", true); }
    static void setIndent(boolean v) { sp.edit().putBoolean("indent", v).apply(); }

    static boolean invert() { return sp.getBoolean("invert", false); }
    static void setInvert(boolean v) { sp.edit().putBoolean("invert", v).apply(); }

    static boolean keepOn() { return sp.getBoolean("keepOn", true); }
    static void setKeepOn(boolean v) { sp.edit().putBoolean("keepOn", v).apply(); }

    static String fontKey() { return sp.getString("fontKey", Fonts.DEFAULT); }
    static void setFontKey(String v) { sp.edit().putString("fontKey", v).apply(); }
}
