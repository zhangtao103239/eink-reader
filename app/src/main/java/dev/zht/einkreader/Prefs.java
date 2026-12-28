package dev.zht.einkreader;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    private static SharedPreferences sp;

    private Prefs() {}

    static void init(Context c) {
        if (sp == null) {
            sp = c.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
            // 一次性迁移：新版页脚留白已收紧（默认 0 即等于旧版约 -8），旧的负下边距自动补偿
            if (!sp.getBoolean("bottomMarginV2", false)) {
                int old = sp.getInt("marginBottomDp", 0);
                int nv = Math.min(0, old + 8);
                sp.edit().putInt("marginBottomDp", nv).putBoolean("bottomMarginV2", true).apply();
            }
        }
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
    static int marginBottomDp() { return sp.getInt("marginBottomDp", 0); }
    static void setMarginBottomDp(int v) { sp.edit().putInt("marginBottomDp", v).apply(); }

    static boolean indent() { return sp.getBoolean("indent", true); }
    static void setIndent(boolean v) { sp.edit().putBoolean("indent", v).apply(); }

    static boolean invert() { return sp.getBoolean("invert", false); }
    static void setInvert(boolean v) { sp.edit().putBoolean("invert", v).apply(); }

    /** 阅读配色：0 白 / 1 米黄 / 2 护眼绿 / 3 夜间 */
    static int bgMode() {
        int m = sp.getInt("bgMode", -1);
        if (m < 0) return sp.getBoolean("invert", false) ? 3 : 0;
        return m;
    }
    static void setBgMode(int m) { sp.edit().putInt("bgMode", m).apply(); }

    static boolean keepOn() { return sp.getBoolean("keepOn", true); }
    static void setKeepOn(boolean v) { sp.edit().putBoolean("keepOn", v).apply(); }

    static String fontKey() { return sp.getString("fontKey", Fonts.DEFAULT); }
    static void setFontKey(String v) { sp.edit().putString("fontKey", v).apply(); }

    /** 沉浸式全屏（隐藏状态栏/导航栏） */
    static boolean fullscreen() { return sp.getBoolean("fullscreen", true); }
    static void setFullscreen(boolean v) { sp.edit().putBoolean("fullscreen", v).apply(); }

    /** 点击屏幕左右两侧都翻到下一页（中间仍是工具栏） */
    static boolean tapBothNext() { return sp.getBoolean("tapBothNext", false); }
    static void setTapBothNext(boolean v) { sp.edit().putBoolean("tapBothNext", v).apply(); }

    /** 听书：MiMo TTS API Key（用户自行填写） */
    static String ttsKey() { return sp.getString("ttsKey", ""); }
    static void setTtsKey(String v) { sp.edit().putString("ttsKey", v == null ? "" : v.trim()).apply(); }

    /** 听书：DeepSeek TTS API Key（用户自行填写） */
    static String ttsKeyDeepSeek() { return sp.getString("ttsKeyDeepSeek", ""); }
    static void setTtsKeyDeepSeek(String v) { sp.edit().putString("ttsKeyDeepSeek", v == null ? "" : v.trim()).apply(); }

    /** 听书提供商：0 MiMo / 1 DeepSeek / 2 MiMo+DeepSeek 混用（旁白 DeepSeek tide，对话 MiMo） */
    static final int TTS_MIMO = 0, TTS_DEEPSEEK = 1, TTS_HYBRID = 2;
    static String[] ttsProviderNames() { return new String[]{"MiMo TTS", "DeepSeek TTS", "MiMo+DeepSeek 混用"}; }
    static int ttsProvider() {
        int p = sp.getInt("ttsProvider", TTS_MIMO);
        return (p < 0 || p > 2) ? TTS_MIMO : p;
    }
    static void setTtsProvider(int v) { sp.edit().putInt("ttsProvider", Math.max(0, Math.min(2, v))).apply(); }

    /** 听书时播放内置背景音乐 */
    static boolean bgmOn() { return sp.getBoolean("bgmOn", true); }
    static void setBgmOn(boolean v) { sp.edit().putBoolean("bgmOn", v).apply(); }

    /** 听书运行账本：service 正在听书时置 true（进程被杀后能知道要不要恢复） */
    static boolean ttsActive() { return sp.getBoolean("ttsActive", false); }
    static void setTtsActive(boolean v) { sp.edit().putBoolean("ttsActive", v).apply(); }

    /** 听书续播位置：书籍路径 + 全书字符偏移 */
    static String ttsResumePath() { return sp.getString("ttsResumePath", ""); }
    static int ttsResumeOffset() { return sp.getInt("ttsResumeOffset", 0); }
    static void setTtsResume(int globalOffset) {
        if (sp == null) return;
        sp.edit().putInt("ttsResumeOffset", Math.max(0, globalOffset)).apply();
    }
    static void setTtsResumePath(String path) {
        if (sp == null) return;
        sp.edit().putString("ttsResumePath", path == null ? "" : path).apply();
    }

    /** 左滑右滑都翻到下一页 */
    static boolean swipeBothNext() { return sp.getBoolean("swipeBothNext", false); }
    static void setSwipeBothNext(boolean v) { sp.edit().putBoolean("swipeBothNext", v).apply(); }

    /** 书架排序：0 最近阅读 / 1 标题 / 2 大小 / 3 文件时间 */
    static int shelfSort() { return sp.getInt("shelfSort", 0); }
    static void setShelfSort(int v) { sp.edit().putInt("shelfSort", v).apply(); }
}
