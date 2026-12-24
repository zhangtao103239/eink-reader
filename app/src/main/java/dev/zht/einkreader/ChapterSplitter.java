package dev.zht.einkreader;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 自动切分章节目录：识别“第X章/节/回/卷”、卷X、序章/楔子/番外等；找不到则按长度分节 */
final class ChapterSplitter {
    static final class Chapter {
        final String title;
        final int start;
        final int end;

        Chapter(String t, int s, int e) {
            title = t;
            start = s;
            end = e;
        }

        int length() { return end - start; }
    }

    private static final Pattern DI = Pattern.compile("^第\\s*[0-9０-９零〇一二三四五六七八九十百千万两]+\\s*[章节回卷集部篇]");
    private static final Pattern JUAN = Pattern.compile("^卷\\s*[0-9０-９零〇一二三四五六七八九十百千万两]+([\\s　:：.·、\\-]|$)");
    private static final Pattern EN = Pattern.compile("^(?i)chapter\\s+\\d+");
    private static final String[] KEYWORDS = {
            "序章", "序言", "楔子", "引子", "前言", "尾声", "后记", "番外", "完本感言",
            "作者的话", "新书感言", "完结感言"
    };

    private ChapterSplitter() {}

    static boolean isHeading(String line) {
        String t = line.trim();
        if (t.isEmpty() || t.length() > 45) return false;
        // 含句读/逗号的长句基本是正文，不是章节标题
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if ("。，；,;.".indexOf(ch) >= 0) return false;
        }
        char last = t.charAt(t.length() - 1);
        if ("、：”』！？!?".indexOf(last) >= 0) return false;
        String body = t;
        if (body.startsWith("正文")) body = body.substring(2).trim();
        if (body.isEmpty()) return false;
        if (DI.matcher(body).find()) return true;
        if (JUAN.matcher(body).find()) return true;
        if (EN.matcher(body).find()) return true;
        for (String k : KEYWORDS) {
            if (body.startsWith(k) && body.length() <= 30) return true;
        }
        return false;
    }

    static List<Chapter> split(String text) {
        int n = text.length();
        List<int[]> marks = new ArrayList<>();
        int pos = 0;
        while (pos < n) {
            int nl = text.indexOf('\n', pos);
            int end = nl < 0 ? n : nl;
            String line = text.substring(pos, end);
            if (isHeading(line)) marks.add(new int[]{pos, end});
            if (nl < 0) break;
            pos = nl + 1;
        }
        if (marks.isEmpty()) return fallback(text);

        List<Chapter> out = new ArrayList<>();
        if (marks.get(0)[0] > 0) {
            int s = 0;
            while (s < marks.get(0)[0] && text.charAt(s) <= ' ') s++;
            if (marks.get(0)[0] - s > 20) out.add(new Chapter("开始", 0, marks.get(0)[0]));
        }
        for (int i = 0; i < marks.size(); i++) {
            int s = marks.get(i)[0];
            int e = i + 1 < marks.size() ? marks.get(i + 1)[0] : n;
            String title = text.substring(s, marks.get(i)[1]).trim();
            out.add(new Chapter(title, s, e));
        }

        // 超长章节（>12000 字）再切，避免单章布局过大
        List<Chapter> fixed = new ArrayList<>();
        for (Chapter c : out) {
            if (c.length() <= 12000) {
                fixed.add(c);
                continue;
            }
            int s = c.start;
            int part = 1;
            while (s < c.end) {
                int e = Math.min(c.end, s + 6000);
                if (e < c.end) {
                    int nl = text.lastIndexOf('\n', e);
                    if (nl > s + 1000) e = nl + 1;
                }
                String t = part == 1 ? c.title : c.title + "（续" + part + "）";
                fixed.add(new Chapter(t, s, e));
                s = e;
                part++;
            }
        }
        return fixed;
    }

    private static List<Chapter> fallback(String text) {
        List<Chapter> out = new ArrayList<>();
        int n = text.length();
        if (n <= 6000) {
            out.add(new Chapter("正文", 0, n));
            return out;
        }
        int s = 0, part = 1;
        while (s < n) {
            int e = Math.min(n, s + 4000);
            if (e < n) {
                int nl = text.lastIndexOf('\n', e);
                if (nl > s + 1000) e = nl + 1;
            }
            out.add(new Chapter("第" + part + "节", s, e));
            s = e;
            part++;
        }
        return out;
    }
}
