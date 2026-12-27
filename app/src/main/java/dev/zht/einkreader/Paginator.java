package dev.zht.einkreader;

import android.graphics.Canvas;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import java.util.Arrays;

/** 章节排版与分页（StaticLayout），支持段首缩进两格、行距、动态字号 */
final class Paginator {
    static final class PageLayout {
        StaticLayout sl;
        int[] map;          // 显示串索引 -> 章内原始字符索引
        int linesPerPage;
        int lineCount;
        int pageCount;
        int lineHeight;
    }

    private static final class IntList {
        int[] a = new int[2048];
        int n;
        void add(int v) {
            if (n == a.length) a = Arrays.copyOf(a, a.length * 2);
            a[n++] = v;
        }
    }

    /** 不能出现在行首的标点（句末/收尾类） */
    private static final String CLOSING = "、。，．！？：；）】」』》〉”’…％‰,.;:!?)]}\"'";
    /** 不能出现在行尾的标点（开头/引出类） */
    private static final String OPENING = "（【「『《〈“‘([{";

    private Paginator() {}

    static PageLayout build(String raw, TextPaint paint, int width, int height, boolean indent, float lineMult) {
        StringBuilder sb = new StringBuilder(raw.length() + raw.length() / 16 + 16);
        IntList map = new IntList();
        int pos = 0, len = raw.length();
        while (pos < len) {
            int nl = raw.indexOf('\n', pos);
            int end = nl < 0 ? len : nl;
            int s = pos, e = end;
            while (s < e && (raw.charAt(s) == ' ' || raw.charAt(s) == '\t' || raw.charAt(s) == '\u3000')) s++;
            while (e > s && (raw.charAt(e - 1) == ' ' || raw.charAt(e - 1) == '\t' || raw.charAt(e - 1) == '\u3000')) e--;
            if (s < e) {
                String line = raw.substring(s, e);
                if (sb.length() > 0) {
                    sb.append('\n');
                    map.add(Math.max(0, s - 1));
                }
                if (indent && !ChapterSplitter.isHeading(line)) {
                    sb.append('\u3000');
                    map.add(s);
                    sb.append('\u3000');
                    map.add(s);
                }
                for (int i = s; i < e; i++) {
                    char c = raw.charAt(i);
                    // 行首禁则放开：句末标点前插入零宽空格（U+200B），允许标点另起一行，
                    // 这样上一行可以排满，不会被“标点不能打头”的规则硬挤短。
                    if (CLOSING.indexOf(c) >= 0) { sb.append('\u200B'); map.add(i); }
                    sb.append(c);
                    map.add(i);
                    // 行末禁则放开：开括号/开引号后插入零宽空格，允许它留在行尾。
                    if (OPENING.indexOf(c) >= 0) { sb.append('\u200B'); map.add(i); }
                }
            }
            if (nl < 0) break;
            pos = nl + 1;
        }
        String display = sb.toString();
        if (display.isEmpty()) display = " ";
        StaticLayout sl = StaticLayout.Builder
                .obtain(display, 0, display.length(), paint, Math.max(20, width))
                .setLineSpacing(0f, lineMult)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build();
        int lines = Math.max(1, sl.getLineCount());
        int lineH = sl.getLineBottom(0) - sl.getLineTop(0);
        if (lineH <= 0) lineH = Math.max(1, Math.round(paint.getTextSize() * lineMult));
        int lpp = Math.max(1, height / lineH);
        PageLayout p = new PageLayout();
        p.sl = sl;
        p.map = Arrays.copyOf(map.a, Math.max(1, map.n));
        p.lineCount = lines;
        p.linesPerPage = lpp;
        p.lineHeight = lineH;
        p.pageCount = Math.max(1, (lines + lpp - 1) / lpp);
        return p;
    }

    /** 章内原始字符偏移 -> 所在页 */
    static int pageForOffset(PageLayout p, int origOffset) {
        if (p == null || p.map == null || p.map.length == 0) return 0;
        int lo = 0, hi = p.map.length - 1, ans = p.map.length - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (p.map[mid] >= origOffset) {
                ans = mid;
                hi = mid - 1;
            } else {
                lo = mid + 1;
            }
        }
        int line = p.sl.getLineForOffset(Math.min(ans, p.sl.getText().length()));
        int page = line / p.linesPerPage;
        if (page >= p.pageCount) page = p.pageCount - 1;
        if (page < 0) page = 0;
        return page;
    }

    /** 某页第一个字符对应的章内原始偏移 */
    static int startOffsetOfPage(PageLayout p, int page) {
        if (p == null || p.map == null || p.map.length == 0) return 0;
        int line = Math.min(page * p.linesPerPage, p.lineCount - 1);
        if (line < 0) line = 0;
        int disp = p.sl.getLineStart(line);
        if (disp >= p.map.length) disp = p.map.length - 1;
        if (disp < 0) disp = 0;
        return p.map[disp];
    }

    /** 某页在章内原始文本中的 [start, end) 范围（用于听书朗读） */
    static int[] pageRange(PageLayout p, int page) {
        if (p == null || p.map == null || p.map.length == 0) return new int[]{0, 0};
        int l0 = Math.min(Math.max(0, page) * p.linesPerPage, p.lineCount - 1);
        int l1 = Math.min(l0 + p.linesPerPage - 1, p.lineCount - 1);
        int dispStart = Math.max(0, p.sl.getLineStart(l0));
        int dispEnd = Math.max(dispStart, p.sl.getLineEnd(l1) - 1);
        int i0 = Math.min(dispStart, p.map.length - 1);
        int i1 = Math.min(dispEnd, p.map.length - 1);
        int a = p.map[i0];
        int b = p.map[i1] + 1;
        if (b < a) b = a;
        return new int[]{a, b};
    }

    static void drawPage(Canvas c, PageLayout p, int page, int left, int top, int width, int height) {
        if (p == null) return;
        int line = Math.min(page * p.linesPerPage, p.lineCount - 1);
        if (line < 0) return;
        // 关键：裁剪高度必须精确等于“整行数 × 行高”。
        // 若用内容区总高（含除不尽的余数像素），下一章页首行会从底部露出半行，下一页又完整显示 → 视觉上“重复一行”。
        int pageH = Math.min(height, p.lineHeight * p.linesPerPage);
        c.save();
        c.clipRect(left, top, left + width, top + pageH);
        c.translate(left, top - p.sl.getLineTop(line));
        p.sl.draw(c);
        c.restore();
    }
}
