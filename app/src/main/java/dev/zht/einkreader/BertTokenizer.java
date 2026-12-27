package dev.zht.einkreader;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 只做中文 BERT 需要的分词：逐字切分 + 英文数字按字母段 + [CLS]/[SEP]/[UNK]/[PAD]。 */
final class BertTokenizer {
    private final Map<String, Integer> vocab = new HashMap<>();
    final int clsId, sepId, unkId, padId;

    BertTokenizer(InputStream vocabIn) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(vocabIn, StandardCharsets.UTF_8));
        String line;
        int i = 0;
        while ((line = br.readLine()) != null) {
            vocab.put(line.trim(), i++);
        }
        br.close();
        clsId = id("[CLS]");
        sepId = id("[SEP]");
        unkId = id("[UNK]");
        padId = id("[PAD]");
    }

    int id(String tok) {
        Integer v = vocab.get(tok);
        return v == null ? 0 : v;
    }

    /** 中英混合粗切：汉字/标点逐字，连续字母数字成词，小写化。 */
    List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        int i = 0, n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (isSpace(c)) { i++; continue; }
            if (isAlnum(c)) {
                int j = i;
                StringBuilder sb = new StringBuilder();
                while (j < n && isAlnum(text.charAt(j))) {
                    sb.append(Character.toLowerCase(text.charAt(j)));
                    j++;
                }
                out.add(sb.toString());
                i = j;
            } else {
                out.add(String.valueOf(c));
                i++;
            }
        }
        return out;
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u3000';
    }

    private static boolean isAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }

    /** 返回 {inputIds, attentionMask}，已截断到 maxLen。 */
    static final class Enc {
        long[] ids;
        long[] mask;
        int len;
    }

    Enc encode(String text, int maxLen) {
        List<String> toks = tokenize(text);
        int cap = Math.max(3, maxLen) - 2;
        if (toks.size() > cap) toks = toks.subList(0, cap);
        int total = toks.size() + 2;
        Enc e = new Enc();
        e.ids = new long[total];
        e.mask = new long[total];
        e.ids[0] = clsId;
        e.mask[0] = 1;
        for (int i = 0; i < toks.size(); i++) {
            e.ids[i + 1] = id(toks.get(i));
            e.mask[i + 1] = 1;
        }
        e.ids[total - 1] = sepId;
        e.mask[total - 1] = 1;
        e.len = total;
        return e;
    }
}
