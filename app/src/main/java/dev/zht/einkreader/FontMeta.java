package dev.zht.einkreader;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.Locale;

/** 解析 TTF/OTF/TTC，给出 TTC 中简体(SC)字面的索引（用于加载 NotoSansCJK 等集合字体） */
final class FontMeta {
    static final class Info {
        final String family;
        final int ttcIndex; // 单字体为 -1

        Info(String family, int ttcIndex) {
            this.family = family == null ? "" : family;
            this.ttcIndex = ttcIndex;
        }
    }

    private FontMeta() {}

    static Info read(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            if (raf.length() < 12) return new Info("", -1);
            byte[] head = new byte[12];
            raf.seek(0);
            raf.readFully(head);
            String tag = ascii(head, 0, 4);
            if ("ttcf".equals(tag)) {
                raf.seek(8);
                long numL = readU32(raf);
                if (numL <= 0 || numL > 128) return new Info("", -1);
                int num = (int) numL;
                long[] offsets = new long[num];
                raf.seek(12);
                for (int i = 0; i < num; i++) offsets[i] = readU32(raf);
                int bestIdx = -1;
                String bestFamily = "";
                for (int i = 0; i < num; i++) {
                    String fam = readSfntFamily(raf, offsets[i]);
                    if (fam == null) continue;
                    String lower = fam.toLowerCase(Locale.ROOT);
                    boolean sc = lower.contains(" sc") || lower.endsWith("sc")
                            || lower.contains("cn") || lower.contains("gb")
                            || lower.contains("simplified") || lower.contains("hans");
                    if (sc) {
                        bestIdx = i;
                        bestFamily = fam;
                        break;
                    }
                    if (bestIdx < 0) {
                        bestIdx = i;
                        bestFamily = fam;
                    }
                }
                if (bestIdx < 0) return new Info("", -1);
                return new Info(bestFamily, bestIdx);
            }
            String fam = readSfntFamily(raf, 0);
            return new Info(fam == null ? "" : fam, -1);
        } catch (Throwable t) {
            return new Info("", -1);
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    private static String readSfntFamily(RandomAccessFile raf, long base) throws Exception {
        raf.seek(base + 4);
        int numTables = readU16(raf);
        if (numTables <= 0 || numTables > 200) return null;
        long nameOffset = -1;
        for (int i = 0; i < numTables; i++) {
            raf.seek(base + 12 + (long) i * 16);
            byte[] rec = new byte[16];
            raf.readFully(rec);
            if ("name".equals(ascii(rec, 0, 4))) {
                nameOffset = u32(rec, 8);
                break;
            }
        }
        if (nameOffset < 0 || nameOffset + 6 > raf.length()) return null;
        raf.seek(nameOffset);
        readU16(raf); // format
        int count = readU16(raf);
        int stringOff = readU16(raf);
        if (count <= 0 || count > 4096) return null;
        long strBase = nameOffset + stringOff;
        String best = null;
        int bestScore = -1;
        for (int i = 0; i < count; i++) {
            raf.seek(nameOffset + 6 + (long) i * 12);
            int platform = readU16(raf);
            readU16(raf); // encoding
            int lang = readU16(raf);
            int nameId = readU16(raf);
            int length = readU16(raf);
            int offset = readU16(raf);
            if (nameId != 1 && nameId != 4 && nameId != 16) continue;
            if (length <= 0 || length > 1024) continue;
            long p = strBase + offset;
            if (p < 0 || p + length > raf.length()) continue;
            byte[] data = new byte[length];
            raf.seek(p);
            raf.readFully(data);
            String s = decodeName(platform, data);
            if (s == null) continue;
            s = s.trim();
            if (s.isEmpty()) continue;
            int score = nameId == 16 ? 50 : nameId == 1 ? 40 : 10;
            if (platform == 3) score += 20;
            else if (platform == 0) score += 15;
            if (lang == 0x0804) score += 30;
            else if (lang == 0x0409) score += 10;
            if (score > bestScore) {
                bestScore = score;
                best = s;
            }
            if (nameId == 16 && lang == 0x0804) break;
        }
        return best;
    }

    private static String decodeName(int platform, byte[] data) {
        try {
            if (platform == 3 || platform == 0) return new String(data, "UTF-16BE");
            if (platform == 1) return new String(data, "ISO-8859-1");
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String ascii(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append((char) (b[off + i] & 0xff));
        return sb.toString();
    }

    private static int u32(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private static int readU16(RandomAccessFile raf) throws Exception {
        int a = raf.read();
        int b = raf.read();
        return ((a & 0xff) << 8) | (b & 0xff);
    }

    private static long readU32(RandomAccessFile raf) throws Exception {
        long a = raf.read() & 0xffL;
        long b = raf.read() & 0xffL;
        long c = raf.read() & 0xffL;
        long d = raf.read() & 0xffL;
        return (a << 24) | (b << 16) | (c << 8) | d;
    }
}
