package dev.zht.einkreader;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 自动切分章节目录：识别“第X章/节/回/卷/集/部/篇/话/张”、卷X、序章/楔子/番外等；找不到则按长度分节。
 *  “第X张”属常见错别字，仅当章号与前后强标题连续时才采纳，避免把正文误判成标题。 */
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

    private static final String NUM = "[0-9０-９零〇一二三四五六七八九十百千万两]+";
    // 强章节标记：第X章/节/回/卷/集/部/篇/话
    private static final Pattern DI_STRONG = Pattern.compile("第\\s*(" + NUM + ")\\s*[章节回卷集部篇话]");
    // 弱标记：第X张（“章”的错字）
    private static final Pattern DI_WEAK = Pattern.compile("第\\s*(" + NUM + ")\\s*张");
    private static final Pattern JUAN = Pattern.compile("^卷\\s*(" + NUM + ")([\\s　:：.·、\\-]|$)");
    private static final Pattern EN = Pattern.compile("^(?i)chapter\\s*(\\d+)");
    private static final String[] KEYWORDS = {
            "序章", "序言", "楔子", "引子", "前言", "尾声", "后记", "番外", "完本感言",
            "作者的话", "新书感言", "完结感言", "上架感言", "请假条"
    };
    // 章节标记后紧跟“的”基本是正文短语（如“第一章的内容”）；其他字（中/就/讲/这…）在标题里很常见，不拦
    private static final String BAD_FOLLOW = "的";

    private ChapterSplitter() {}

    static final class Candidate {
        final int start;
        final int end;
        final String title;
        final String kind;   // "strong" / "weak" / "keyword"
        final int num;       // 章号，无效为 -1

        Candidate(int start, int end, String title, String kind, int num) {
            this.start = start;
            this.end = end;
            this.title = title;
            this.kind = kind;
            this.num = num;
        }
    }

    /** 单个候选行判定（不做上下文判断） */
    static Candidate classify(int start, int end, String rawLine) {
        String t = rawLine.trim();
        if (t.isEmpty() || t.length() > 100) return null;

        // 去掉首尾成对括号/“正文”前缀后再判断
        String body = t;
        if (body.startsWith("正文")) body = body.substring(2).trim();
        body = stripBrackets(body);
        if (body.isEmpty()) return null;

        Matcher m = DI_STRONG.matcher(body);
        if (m.find() && m.start() == 0) {
            if (looksLikeProseRest(body, m.end())) return null;
            String marker = body.substring(m.end() - 1, m.end());
            // “第X节”容易与正文“第一节课…”混淆，仍走严格过滤
            if (!"节".equals(marker)) {
                // 章/回/卷/集/部/篇/话：番茄章节标题常带逗号、句号且较长，直接采纳
                return new Candidate(start, end, t, "strong", parseNumber(m.group(1)));
            }
            if (strictTitle(t)) {
                return new Candidate(start, end, t, "strong", parseNumber(m.group(1)));
            }
            return null;
        }

        // 非强标记行按原规则过滤正文句子
        if (!strictTitle(t)) return null;

        m = JUAN.matcher(body);
        if (m.find()) {
            return new Candidate(start, end, t, "strong", parseNumber(m.group(1)));
        }
        m = EN.matcher(body);
        if (m.find()) {
            return new Candidate(start, end, t, "strong", parseIntSafe(m.group(1)));
        }
        m = DI_WEAK.matcher(body);
        if (m.find() && m.start() == 0) {
            if (looksLikeProseRest(body, m.end())) return null;
            // “第三张牌”“第八十六张图片”这类只有当后文不像量词时才考虑
            String rest = body.substring(m.end()).trim();
            if (rest.startsWith("牌") || rest.startsWith("图片") || rest.startsWith("纸")
                    || rest.startsWith("嘴") || rest.startsWith("脸") || rest.startsWith("床")
                    || rest.startsWith("桌子") || rest.startsWith("椅子") || rest.startsWith("桌")
                    || rest.startsWith("地图") || rest.startsWith("表") || rest.startsWith("卡")) {
                return null;
            }
            return new Candidate(start, end, t, "weak", parseNumber(m.group(1)));
        }
        for (String k : KEYWORDS) {
            if (body.startsWith(k) && body.length() <= 30) {
                return new Candidate(start, end, t, "keyword", -1);
            }
        }
        return null;
    }

    /** 普通行标题过滤：无句号、不以标点结尾、含逗号时不能过长、长度<=48 */
    private static boolean strictTitle(String t) {
        if (t.length() > 48) return false;
        if (t.indexOf('。') >= 0) return false;
        char last = t.charAt(t.length() - 1);
        if ("、，,；;：:".indexOf(last) >= 0) return false;
        if (t.indexOf('，') >= 0 && t.length() > 20) return false;
        return true;
    }

    private static boolean looksLikeProseRest(String body, int afterMarker) {
        if (afterMarker >= body.length()) return false;
        char c = body.charAt(afterMarker);
        if (c == ' ' || c == '\t' || c == '　') return false;
        if (BAD_FOLLOW.indexOf(c) >= 0) return true;
        return false;
    }

    private static String stripBrackets(String s) {
        String t = s.trim();
        // 去掉开头的括号（如【第7章】、 （第8章））
        while (!t.isEmpty() && "【（(「《[".indexOf(t.charAt(0)) >= 0) {
            t = t.substring(1).trim();
        }
        // 去掉结尾的闭括号
        while (!t.isEmpty()) {
            char e = t.charAt(t.length() - 1);
            if ("】）)」》]".indexOf(e) >= 0) {
                t = t.substring(0, t.length() - 1).trim();
            } else break;
        }
        return t;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s); } catch (Throwable t) { return -1; }
    }

    /** 中文/全角/阿拉伯数字转 int，失败返回 -1 */
    static int parseNumber(String s) {
        if (s == null || s.isEmpty()) return -1;
        StringBuilder ascii = new StringBuilder();
        boolean allDigits = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') ascii.append(c);
            else if (c >= '０' && c <= '９') ascii.append((char) ('0' + (c - '０')));
            else { allDigits = false; break; }
        }
        if (allDigits && ascii.length() > 0) {
            try { return Integer.parseInt(ascii.toString()); } catch (Throwable t) { return -1; }
        }
        int total = 0, section = 0, number = 0;
        boolean any = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int d;
            if (c == '〇') d = 0;
            else d = "零一二三四五六七八九".indexOf(c);
            if (d >= 0) { number = d; any = true; continue; }
            if (c == '两') { number = 2; any = true; continue; }
            if (c == '十') { if (number == 0) number = 1; section += number * 10; number = 0; any = true; continue; }
            if (c == '百') { if (number == 0) number = 1; section += number * 100; number = 0; any = true; continue; }
            if (c == '千') { if (number == 0) number = 1; section += number * 1000; number = 0; any = true; continue; }
            if (c == '万') {
                if (number == 0 && section == 0) return -1;
                total += (section + number) * 10000;
                section = 0; number = 0; any = true; continue;
            }
            return -1;
        }
        if (!any) return -1;
        return total + section + number;
    }

    static List<Chapter> split(String text) {
        int n = text.length();
        List<Candidate> strong = new ArrayList<>();
        List<Candidate> weak = new ArrayList<>();
        List<int[]> weakPos = new ArrayList<>();
        int pos = 0;
        while (pos < n) {
            int nl = text.indexOf('\n', pos);
            int end = nl < 0 ? n : nl;
            String line = text.substring(pos, end);
            Candidate c = classify(pos, end, line);
            if (c != null) {
                if ("weak".equals(c.kind)) {
                    weak.add(c);
                    weakPos.add(new int[]{pos, end});
                } else {
                    strong.add(c);
                }
            }
            if (nl < 0) break;
            pos = nl + 1;
        }
        // 强标题里带逗号且章号相对前一章突然大幅倒退的，视为正文句子（如“第一卷就结束了，欢迎大家…”）
        if (strong.size() > 1) {
            List<Candidate> keep = new ArrayList<>();
            int prevNum = -1;
            for (Candidate c : strong) {
                boolean drop = false;
                if (c.title.indexOf('，') >= 0 && c.num > 0 && prevNum > 0 && c.num < prevNum - 5) {
                    drop = true;
                }
                if (!drop) {
                    keep.add(c);
                    if (c.num > 0) prevNum = c.num;
                }
            }
            strong = keep;
        }

        // 弱标题（第X张）：章号必须与前后强标题连续（允许 +1 / -1 以及并列）
        List<Candidate> weakAccepted = new ArrayList<>();
        for (Candidate c : weak) {
            if (c.num < 0) continue;
            int prev = -1, next = -1;
            for (int i = strong.size() - 1; i >= 0; i--) {
                if (strong.get(i).start < c.start) { prev = strong.get(i).num; break; }
            }
            for (int i = 0; i < strong.size(); i++) {
                if (strong.get(i).start > c.start) { next = strong.get(i).num; break; }
            }
            boolean ok = (prev > 0 && c.num == prev + 1) || (next > 0 && c.num == next - 1)
                    || (prev > 0 && c.num == prev);
            if (ok) weakAccepted.add(c);
        }

        List<Candidate> marks = new ArrayList<>(strong);
        marks.addAll(weakAccepted);
        java.util.Collections.sort(marks, new java.util.Comparator<Candidate>() {
            @Override public int compare(Candidate a, Candidate b) { return Integer.compare(a.start, b.start); }
        });
        if (marks.isEmpty()) return fallback(text);

        List<Chapter> out = new ArrayList<>();
        if (marks.get(0).start > 0) {
            int s = 0;
            while (s < marks.get(0).start && text.charAt(s) <= ' ') s++;
            if (marks.get(0).start - s > 20) out.add(new Chapter("开始", 0, marks.get(0).start));
        }
        for (int i = 0; i < marks.size(); i++) {
            int s = marks.get(i).start;
            int e = i + 1 < marks.size() ? marks.get(i + 1).start : n;
            out.add(new Chapter(marks.get(i).title, s, e));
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

    static boolean isHeading(String line) {
        return classify(0, line.length(), line) != null;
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
