package dev.zht.einkreader;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.xml.parsers.DocumentBuilderFactory;

/** 纯 Java EPUB 解析：container.xml -> OPF -> spine，逐个 xhtml 转纯文本，目录取 ncx/nav。
 *  不使用任何 Android API，可在 JVM 上单元测试。 */
final class EpubLoader {
    static final class Content {
        final String text;
        final List<ChapterSplitter.Chapter> chapters;

        Content(String t, List<ChapterSplitter.Chapter> chapters) {
            this.text = t;
            this.chapters = chapters;
        }
    }

    private static final long MAX_TOTAL = 64L * 1024 * 1024;
    private static final int MAX_CHAPTERS = 20000;

    private EpubLoader() {}

    static Content load(File file) throws Exception {
        if (file.length() > MAX_TOTAL) throw new TextLoader.LoadException("文件过大（>64MB）");
        ZipFile zip = new ZipFile(file);
        try {
            String opfPath = findOpf(zip);
            if (opfPath == null) throw new Exception("EPUB 缺少内容清单(container.xml)");
            byte[] opfData = readEntry(zip, opfPath);
            if (opfData == null) throw new Exception("EPUB 内容清单不存在");
            Document opf = parseXml(opfData);
            String opfDir = dirOf(opfPath);

            // manifest
            Map<String, String> idToPath = new LinkedHashMap<>();
            Map<String, String> idToType = new LinkedHashMap<>();
            Map<String, String> idToProps = new LinkedHashMap<>();
            String navPath = null;
            for (Element it : elementsByLocal(opf, "item")) {
                String id = it.getAttribute("id");
                String href = it.getAttribute("href");
                if (id.isEmpty() || href.isEmpty()) continue;
                String path = resolve(opfDir, href);
                idToPath.put(id, path);
                idToType.put(id, it.getAttribute("media-type"));
                idToProps.put(id, it.getAttribute("properties"));
                if (it.getAttribute("properties").contains("nav")) navPath = path;
            }

            // spine 顺序
            List<String> spine = new ArrayList<>();
            String tocId = null;
            for (Element sp : elementsByLocal(opf, "spine")) {
                tocId = sp.getAttribute("toc");
                break;
            }
            for (Element ref : elementsByLocal(opf, "itemref")) {
                String idref = ref.getAttribute("idref");
                String p = idToPath.get(idref);
                if (p != null) spine.add(p);
            }
            if (spine.isEmpty()) throw new Exception("EPUB 没有可读章节(spine 为空)");

            // 目录映射: entry path -> title
            Map<String, String> toc = new LinkedHashMap<>();
            if (tocId != null && idToPath.containsKey(tocId)) {
                String tocPath = idToPath.get(tocId);
                byte[] data = readEntry(zip, tocPath);
                if (data != null) {
                    String xml = TextLoader.decode(data);
                    parseNcx(xml, dirOf(tocPath), toc);
                }
            }
            if (toc.isEmpty() && navPath != null) {
                byte[] data = readEntry(zip, navPath);
                if (data != null) {
                    String html = TextLoader.decode(data);
                    parseNav(html, dirOf(navPath), toc);
                }
            }

            StringBuilder combined = new StringBuilder();
            List<ChapterSplitter.Chapter> chapters = new ArrayList<>();
            int idx = 0;
            for (String entry : spine) {
                if (chapters.size() >= MAX_CHAPTERS) break;
                String type = "";
                for (String id : idToPath.keySet()) {
                    if (entry.equals(idToPath.get(id))) {
                        type = idToType.get(id) == null ? "" : idToType.get(id);
                        break;
                    }
                }
                if (type.toLowerCase(Locale.ROOT).contains("image")) continue;
                byte[] data = readEntry(zip, entry);
                if (data == null) continue;
                String html = TextLoader.decode(data);
                String plain = htmlToText(html).trim();
                if (plain.isEmpty()) continue;
                idx++;
                String title = toc.get(entry);
                if (title == null || title.trim().isEmpty()) title = fallbackTitle(html, idx);
                title = cleanTitle(title, idx);
                if (combined.length() > 0) combined.append('\n');
                int start = combined.length();
                combined.append(plain);
                int end = combined.length();
                chapters.add(new ChapterSplitter.Chapter(title, start, end));
                if (combined.length() > MAX_TOTAL) throw new Exception("EPUB 文本过大（>64MB）");
            }
            if (chapters.isEmpty()) throw new Exception("EPUB 中没有可读文本");
            List<ChapterSplitter.Chapter> fixed = splitLong(combined.toString(), chapters);
            return new Content(combined.toString(), fixed);
        } finally {
            try { zip.close(); } catch (Throwable ignored) {}
        }
    }

    // ---------- zip / xml ----------

    private static String findOpf(ZipFile zip) throws Exception {
        byte[] data = readEntry(zip, "META-INF/container.xml");
        if (data != null) {
            try {
                Document doc = parseXml(data);
                for (Element e : elementsByLocal(doc, "rootfile")) {
                    String p = e.getAttribute("full-path");
                    if (p != null && !p.isEmpty()) return normalize(p);
                }
            } catch (Throwable ignored) {
            }
        }
        // 兜底：扫 zip 找 .opf
        Enumeration<? extends ZipEntry> en = zip.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            String n = e.getName();
            if (n.toLowerCase(Locale.ROOT).endsWith(".opf")) return n;
        }
        return null;
    }

    private static byte[] readEntry(ZipFile zip, String name) throws Exception {
        ZipEntry e = zip.getEntry(name);
        if (e == null) {
            // 有些 epub 路径带 URL 编码或前缀差异，尝试宽松匹配
            String target = normalize(name);
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry x = en.nextElement();
                if (!x.isDirectory() && normalize(x.getName()).equals(target)) { e = x; break; }
            }
        }
        if (e == null || e.isDirectory()) return null;
        InputStream in = zip.getInputStream(e);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(1024, (int) Math.min(e.getSize(), 1 << 20)));
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) > 0) {
                bos.write(buf, 0, r);
                if (bos.size() > MAX_TOTAL) throw new Exception("EPUB 条目过大");
            }
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private static Document parseXml(byte[] data) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(false);
        f.setExpandEntityReferences(false);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Throwable ignored) {}
        try { f.setFeature("http://xml.org/sax/features/external-general-entities", false); } catch (Throwable ignored) {}
        try { f.setFeature("http://xml.org/sax/features/external-parameter-entities", false); } catch (Throwable ignored) {}
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(data));
    }

    private static List<Element> elementsByLocal(Node root, String localName) {
        List<Element> out = new ArrayList<>();
        collect(root, localName, out);
        return out;
    }

    private static void collect(Node node, String localName, List<Element> out) {
        NodeList nl = node.getChildNodes();
        for (int i = 0; i < nl.getLength(); i++) {
            Node n = nl.item(i);
            if (n instanceof Element) {
                Element e = (Element) n;
                String name = e.getTagName();
                int c = name.indexOf(':');
                String local = c >= 0 ? name.substring(c + 1) : name;
                if (local.equals(localName)) out.add(e);
                collect(e, localName, out);
            }
        }
    }

    // ---------- 目录 ----------

    private static void parseNcx(String xml, String baseDir, Map<String, String> toc) {
        try {
            Document doc = parseXml(xml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            for (Element np : elementsByLocal(doc, "navPoint")) {
                Element label = null;
                Element content = null;
                for (Element e : elementsByLocal(np, "text")) { label = e; break; }
                for (Element e : elementsByLocal(np, "content")) { content = e; break; }
                if (label == null || content == null) continue;
                String src = content.getAttribute("src");
                String text = label.getTextContent();
                if (src == null || src.isEmpty()) continue;
                String path = resolve(baseDir, src);
                if (!toc.containsKey(path)) toc.put(path, cleanTitle(decodeEntities(text), 0));
            }
            if (!toc.isEmpty()) return;
        } catch (Throwable ignored) {
        }
        // 回退：正则
        Pattern p = Pattern.compile("(?is)<text[^>]*>(.*?)</text>.*?<content[^>]*src=\"([^\"]+)\"");
        Matcher m = p.matcher(xml);
        while (m.find()) {
            String title = cleanTitle(decodeEntities(stripTags(m.group(1))), 0);
            String path = resolve(baseDir, m.group(2));
            if (!toc.containsKey(path)) toc.put(path, title);
        }
    }

    private static void parseNav(String html, String baseDir, Map<String, String> toc) {
        String scope = null;
        Matcher nav = Pattern.compile("(?is)<nav\\b([^>]*)>(.*?)</nav>").matcher(html);
        while (nav.find()) {
            String attrs = nav.group(1).toLowerCase(Locale.ROOT);
            String body = nav.group(2);
            if (attrs.contains("toc") || attrs.contains("目录")) {
                scope = body;
                break;
            }
            if (scope == null) scope = body;
        }
        if (scope == null) scope = html;
        Pattern p = Pattern.compile("(?is)<a[^>]+href=\"([^\"]+)\"[^>]*>(.*?)</a>");
        Matcher m = p.matcher(scope);
        while (m.find()) {
            String src = m.group(1);
            String title = cleanTitle(decodeEntities(stripTags(m.group(2))), 0);
            if (title.isEmpty()) continue;
            String path = resolve(baseDir, src);
            if (!toc.containsKey(path)) toc.put(path, title);
        }
    }

    // ---------- 路径 ----------

    private static String dirOf(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i + 1);
    }

    private static String resolve(String baseDir, String href) {
        if (href == null) return "";
        int h = href.indexOf('#');
        if (h >= 0) href = href.substring(0, h);
        int q = href.indexOf('?');
        if (q >= 0) href = href.substring(0, q);
        href = percentDecode(href);
        if (href.startsWith("/")) return normalize(href.substring(1));
        return normalize(baseDir + href);
    }

    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) return s;
        try {
            // 自己解码，避免 URLDecoder 把 '+' 变空格
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '%' && i + 2 < s.length()) {
                    int v = Integer.parseInt(s.substring(i + 1, i + 3), 16);
                    sb.append((char) v);
                    i += 2;
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return s;
        }
    }

    private static String normalize(String p) {
        String[] parts = p.replace('\\', '/').split("/");
        List<String> st = new ArrayList<>();
        for (String s : parts) {
            if (s.isEmpty() || ".".equals(s)) continue;
            if ("..".equals(s)) {
                if (!st.isEmpty()) st.remove(st.size() - 1);
            } else st.add(s);
        }
        return String.join("/", st);
    }

    // ---------- HTML -> 纯文本 ----------

    private static String htmlToText(String html) {
        String s = html;
        s = s.replaceAll("(?is)<!--.*?-->", " ");
        s = s.replaceAll("(?is)<head\\b.*?</head>", " ");
        s = s.replaceAll("(?is)<script\\b.*?</script>", " ");
        s = s.replaceAll("(?is)<style\\b.*?</style>", " ");
        s = s.replaceAll("(?is)<br\\s*/?>", "\n");
        s = s.replaceAll("(?i)</(p|div|h[1-6]|li|tr|blockquote|section|article|pre|dd|dt|figcaption)\\s*>", "\n");
        s = s.replaceAll("(?i)<(p|div|h[1-6]|li|blockquote|tr|section|article|pre|dd|dt)\\b[^>]*>", "\n");
        s = s.replaceAll("(?is)<[^>]*>", "");
        s = decodeEntities(s);
        s = s.replace('\u00A0', ' ').replace('\u200B', ' ').replace('\uFEFF', ' ');
        s = s.replace("\r\n", "\n").replace('\r', '\n');
        // 去每行首尾空白
        String[] lines = s.split("\n", -1);
        StringBuilder sb = new StringBuilder(s.length());
        for (String line : lines) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(t);
        }
        return sb.toString();
    }

    private static String stripTags(String s) {
        return decodeEntities(s.replaceAll("(?is)<[^>]*>", "")).replace('\u00A0', ' ').trim();
    }

    private static String fallbackTitle(String html, int idx) {
        try {
            Matcher m = Pattern.compile("(?is)<h[1-3][^>]*>(.*?)</h[1-3]>").matcher(html);
            if (m.find()) {
                String t = stripTags(m.group(1));
                if (!t.isEmpty() && t.length() <= 60) return t;
            }
            Matcher t2 = Pattern.compile("(?is)<title[^>]*>(.*?)</title>").matcher(html);
            if (t2.find()) {
                String t = stripTags(t2.group(1));
                if (!t.isEmpty() && t.length() <= 60) return t;
            }
        } catch (Throwable ignored) {
        }
        return "第" + idx + "章";
    }

    private static String cleanTitle(String title, int idx) {
        String t = title == null ? "" : title.replaceAll("\\s+", " ").trim();
        if (t.length() > 45) t = t.substring(0, 45);
        if (t.isEmpty()) t = "第" + idx + "章";
        return t;
    }

    private static final Map<String, String> ENTITIES = new LinkedHashMap<>();
    static {
        ENTITIES.put("amp", "&");
        ENTITIES.put("lt", "<");
        ENTITIES.put("gt", ">");
        ENTITIES.put("quot", "\"");
        ENTITIES.put("apos", "'");
        ENTITIES.put("nbsp", " ");
        ENTITIES.put("ldquo", "“");
        ENTITIES.put("rdquo", "”");
        ENTITIES.put("lsquo", "‘");
        ENTITIES.put("rsquo", "’");
        ENTITIES.put("mdash", "—");
        ENTITIES.put("ndash", "–");
        ENTITIES.put("hellip", "…");
        ENTITIES.put("middot", "·");
        ENTITIES.put("bull", "•");
        ENTITIES.put("times", "×");
        ENTITIES.put("divide", "÷");
        ENTITIES.put("deg", "°");
        ENTITIES.put("plusmn", "±");
        ENTITIES.put("copy", "©");
        ENTITIES.put("reg", "®");
        ENTITIES.put("trade", "™");
        ENTITIES.put("laquo", "«");
        ENTITIES.put("raquo", "»");
        ENTITIES.put("ensp", " ");
        ENTITIES.put("emsp", " ");
        ENTITIES.put("thinsp", " ");
        ENTITIES.put("zwj", "");
        ENTITIES.put("zwnj", "");
        ENTITIES.put("shy", "");
        ENTITIES.put("sect", "§");
        ENTITIES.put("para", "¶");
        ENTITIES.put("euro", "€");
        ENTITIES.put("pound", "£");
        ENTITIES.put("yen", "¥");
        ENTITIES.put("cent", "¢");
        ENTITIES.put("frac12", "½");
        ENTITIES.put("frac14", "¼");
        ENTITIES.put("frac34", "¾");
        ENTITIES.put("sup2", "²");
        ENTITIES.put("sup3", "³");
        ENTITIES.put("micro", "µ");
    }

    private static String decodeEntities(String s) {
        if (s.indexOf('&') < 0) return s;
        Pattern p = Pattern.compile("&(#[xX]?[0-9a-fA-F]+|[a-zA-Z][a-zA-Z0-9]+);");
        Matcher m = p.matcher(s);
        StringBuffer sb = new StringBuffer(s.length());
        while (m.find()) {
            String tok = m.group(1);
            String rep = null;
            if (tok.startsWith("#")) {
                try {
                    int cp = tok.startsWith("#x") || tok.startsWith("#X")
                            ? Integer.parseInt(tok.substring(2), 16)
                            : Integer.parseInt(tok.substring(1));
                    if (cp >= 0 && cp <= 0x10FFFF) rep = new String(Character.toChars(cp));
                } catch (Throwable ignored) {
                }
            } else {
                String v = ENTITIES.get(tok.toLowerCase(Locale.ROOT));
                if (v != null) rep = v;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep != null ? rep : m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static List<ChapterSplitter.Chapter> splitLong(String text, List<ChapterSplitter.Chapter> in) {
        List<ChapterSplitter.Chapter> out = new ArrayList<>();
        for (ChapterSplitter.Chapter c : in) {
            if (c.length() <= 12000) {
                out.add(c);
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
                out.add(new ChapterSplitter.Chapter(t, s, e));
                s = e;
                part++;
            }
        }
        return out;
    }
}
