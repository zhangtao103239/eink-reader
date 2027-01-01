package dev.zht.einkreader;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Qwen3 的 byte-level BPE 分词器（与 HuggingFace AutoTokenizer 对齐，不加载 chat template）。
 *  词表 vocab.json + 合并表 merges.txt；用于 QwenStyleClassifier。 */
final class QwenTokenizer {
    private static final Pattern PRE = Pattern.compile(
            "(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\\r\\n\\p{L}\\p{N}]?\\p{L}+|\\p{N}| ?[^\\s\\p{L}\\p{N}]+[\\r\\n]*|\\s*[\\r\\n]+|\\s+(?!\\S)|\\s+");

    private final Map<String, Integer> vocab = new HashMap<>();
    private final Map<String, Integer> ranks = new HashMap<>();
    private final char[] byteToChar = new char[256];
    private final int padId;

    QwenTokenizer(File vocabFile, File mergesFile) throws Exception {
        this(new FileInputStream(vocabFile), new FileInputStream(mergesFile));
    }

    QwenTokenizer(InputStream vocabIn, InputStream mergesIn) throws Exception {
        initByteMap();
        String vjson = readAll(vocabIn);
        Map<String, Object> v = Json.obj(Json.parse(vjson));
        if (v != null) {
            for (Map.Entry<String, Object> e : v.entrySet()) {
                Object val = e.getValue();
                if (val instanceof Number) vocab.put(e.getKey(), ((Number) val).intValue());
            }
        }
        try (BufferedReader br = new BufferedReader(new InputStreamReader(mergesIn, StandardCharsets.UTF_8))) {
            String line;
            int rank = 0;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                String key = line.substring(0, sp) + "\u0000" + line.substring(sp + 1);
                if (!ranks.containsKey(key)) ranks.put(key, rank++);
            }
        }
        Integer p = vocab.get("<|endoftext|>");
        padId = p == null ? 151643 : p;
    }

    int padId() { return padId; }

    private void initByteMap() {
        List<Integer> bs = new ArrayList<>();
        for (int i = '!'; i <= '~'; i++) bs.add(i);
        for (int i = 0xA1; i <= 0xAC; i++) bs.add(i);
        for (int i = 0xAE; i <= 0xFF; i++) bs.add(i);
        List<Integer> cs = new ArrayList<>(bs);
        int n = 0;
        for (int b = 0; b < 256; b++) {
            if (!bs.contains(b)) {
                bs.add(b);
                cs.add(256 + n);
                n++;
            }
        }
        for (int i = 0; i < bs.size(); i++) byteToChar[bs.get(i)] = (char) (int) cs.get(i);
    }

    private static String readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    List<Integer> encode(String text, int maxLen) {
        List<Integer> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        String norm = Normalizer.normalize(text, Normalizer.Form.NFC);
        Matcher m = PRE.matcher(norm);
        while (m.find() && out.size() < maxLen) {
            String piece = m.group();
            String mapped = toByteLevel(piece);
            for (String tok : bpe(mapped)) {
                Integer id = vocab.get(tok);
                if (id == null) {
                    // 理论上 byte-level 词表覆盖所有字节；极端情况下按字节兜底
                    for (int i = 0; i < tok.length() && out.size() < maxLen; i++) {
                        Integer bid = vocab.get(String.valueOf(tok.charAt(i)));
                        if (bid != null) out.add(bid);
                    }
                } else {
                    out.add(id);
                }
                if (out.size() >= maxLen) break;
            }
        }
        return out;
    }

    private String toByteLevel(String s) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length);
        for (byte b : bytes) sb.append(byteToChar[b & 0xff]);
        return sb.toString();
    }

    private List<String> bpe(String s) {
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < s.length(); i++) parts.add(String.valueOf(s.charAt(i)));
        while (parts.size() > 1) {
            int bestRank = Integer.MAX_VALUE;
            int bestIdx = -1;
            for (int i = 0; i < parts.size() - 1; i++) {
                Integer r = ranks.get(parts.get(i) + "\u0000" + parts.get(i + 1));
                if (r != null && r < bestRank) {
                    bestRank = r;
                    bestIdx = i;
                }
            }
            if (bestIdx < 0) break;
            String merged = parts.get(bestIdx) + parts.get(bestIdx + 1);
            List<String> next = new ArrayList<>();
            for (int i = 0; i < parts.size(); i++) {
                if (i == bestIdx) {
                    next.add(merged);
                    i++;
                } else {
                    next.add(parts.get(i));
                }
            }
            parts = next;
        }
        return parts;
    }
}
