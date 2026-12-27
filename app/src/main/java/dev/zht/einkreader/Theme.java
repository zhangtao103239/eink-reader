package dev.zht.einkreader;

/** 阅读配色（白 / 米黄 / 护眼绿 / 夜间），全局当前配色的唯一来源。 */
final class Theme {
    static final String[] NAMES = {"白色", "米黄", "护眼绿", "夜间"};

    // 参考配色（都是低饱和、低刺激）
    private static final int[][] COLORS = {
            {0xFFFFFFFF, 0xFF000000}, // 白底黑字
            {0xFFF2E9D8, 0xFF3A342B}, // 米黄（羊皮纸）
            {0xFFCCE8CF, 0xFF1E3B23}, // 护眼绿
            {0xFF111111, 0xFFB9B9B9}, // 夜间黑底浅灰
    };

    private static int bg = 0xFFFFFFFF;
    private static int ink = 0xFF000000;

    private Theme() {}

    static void reload(android.content.Context c) {
        int m = Prefs.bgMode();
        if (m < 0 || m >= COLORS.length) m = 0;
        bg = COLORS[m][0];
        ink = COLORS[m][1];
    }

    static int bg() { return bg; }
    static int ink() { return ink; }
    static int bgOf(int mode) { return COLORS[Math.max(0, Math.min(COLORS.length - 1, mode))][0]; }
    static int inkOf(int mode) { return COLORS[Math.max(0, Math.min(COLORS.length - 1, mode))][1]; }
}
