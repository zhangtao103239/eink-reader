package dev.zht.einkreader;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/** 从 mp4 中解析 Opus 音轨样本表（不依赖系统 MediaExtractor） */
final class Mp4Opus {
    static final class Track {
        int channels = 1;
        int sampleRate = 48000;
        int preSkip = 0;
        int inputRate = 48000;
        int outputGain = 0;
        int[] sampleSizes;
        long[] sampleOffsets;
        int count;

        byte[] opusHead() {
            byte[] b = new byte[19];
            byte[] magic = {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'};
            System.arraycopy(magic, 0, b, 0, 8);
            b[8] = 1;
            b[9] = (byte) channels;
            b[10] = (byte) (preSkip & 0xFF);
            b[11] = (byte) ((preSkip >> 8) & 0xFF);
            int r = inputRate > 0 ? inputRate : 48000;
            b[12] = (byte) (r & 0xFF);
            b[13] = (byte) ((r >> 8) & 0xFF);
            b[14] = (byte) ((r >> 16) & 0xFF);
            b[15] = (byte) ((r >> 24) & 0xFF);
            b[16] = (byte) (outputGain & 0xFF);
            b[17] = (byte) ((outputGain >> 8) & 0xFF);
            b[18] = 0;
            return b;
        }
    }

    private Mp4Opus() {}

    static Track parse(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            long len = raf.length();
            long[] moov = findTop(raf, len, "moov");
            if (moov == null) throw new IOException("no moov box");
            Track t = new Track();
            List<int[]> stsc = new ArrayList<>();
            long[] stco = null;
            boolean co64 = false;
            int sampleSize = 0;
            int sampleCount = 0;
            long[] sizes = null;

            // 在 moov 内递归查找所需盒子
            State st = new State();
            walk(raf, moov[0], moov[0] + moov[1], t, st);
            if (st.stblStart < 0) throw new IOException("no stbl");
            // 遍历 stbl 直接子盒
            long p = st.stblStart;
            long end = st.stblEnd;
            while (p + 8 <= end) {
                raf.seek(p);
                long sz = raf.readInt() & 0xFFFFFFFFL;
                byte[] tb = new byte[4];
                raf.readFully(tb);
                String type = new String(tb, "ISO-8859-1");
                if (sz == 1) sz = raf.readLong();
                if (sz < 8) break;
                if ("stsd".equals(type)) {
                    readStsd(raf, p + 8, p + sz, t);
                } else if ("stsz".equals(type)) {
                    raf.seek(p + 12);
                    sampleSize = raf.readInt();
                    sampleCount = raf.readInt();
                    sizes = new long[sampleCount];
                    if (sampleSize == 0) {
                        for (int i = 0; i < sampleCount; i++) sizes[i] = raf.readInt() & 0xFFFFFFFFL;
                    } else {
                        for (int i = 0; i < sampleCount; i++) sizes[i] = sampleSize;
                    }
                } else if ("stsc".equals(type)) {
                    raf.seek(p + 12);
                    int n = raf.readInt();
                    for (int i = 0; i < n; i++) {
                        int firstChunk = raf.readInt();
                        int spc = raf.readInt();
                        int desc = raf.readInt();
                        stsc.add(new int[]{firstChunk, spc, desc});
                    }
                } else if ("stco".equals(type)) {
                    raf.seek(p + 12);
                    int n = raf.readInt();
                    stco = new long[n];
                    for (int i = 0; i < n; i++) stco[i] = raf.readInt() & 0xFFFFFFFFL;
                    co64 = false;
                } else if ("co64".equals(type)) {
                    raf.seek(p + 12);
                    int n = raf.readInt();
                    stco = new long[n];
                    for (int i = 0; i < n; i++) stco[i] = raf.readLong();
                    co64 = true;
                }
                p += sz;
            }
            if (sizes == null || stco == null || stsc.isEmpty()) throw new IOException("missing sample tables");
            t.sampleSizes = new int[sampleCount];
            t.sampleOffsets = new long[sampleCount];
            t.count = sampleCount;
            int si = 0;
            for (int c = 0; c < stco.length && si < sampleCount; c++) {
                int chunkNo = c + 1;
                int spc = -1;
                for (int i = 0; i < stsc.size(); i++) {
                    int[] e = stsc.get(i);
                    if (e[0] <= chunkNo) spc = e[1];
                    else break;
                }
                if (spc <= 0) spc = 1;
                long off = stco[c];
                for (int k = 0; k < spc && si < sampleCount; k++) {
                    t.sampleSizes[si] = (int) sizes[si];
                    t.sampleOffsets[si] = off;
                    off += sizes[si];
                    si++;
                }
            }
            if (si < sampleCount) {
                t.count = si;
            }
            return t;
        } finally {
            try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    private static final class State {
        long stblStart = -1;
        long stblEnd = -1;
    }

    private static void walk(RandomAccessFile raf, long start, long end, Track t, State st) throws IOException {
        long p = start;
        while (p + 8 <= end) {
            raf.seek(p);
            long sz = raf.readInt() & 0xFFFFFFFFL;
            byte[] tb = new byte[4];
            raf.readFully(tb);
            String type = new String(tb, "ISO-8859-1");
            int hdr = 8;
            if (sz == 1) {
                sz = raf.readLong();
                hdr = 16;
            } else if (sz == 0) {
                sz = end - p;
            }
            if (sz < hdr) break;
            if ("stbl".equals(type)) {
                if (st.stblStart < 0) {
                    st.stblStart = p + hdr;
                    st.stblEnd = p + sz;
                }
            } else if ("moov".equals(type) || "trak".equals(type) || "mdia".equals(type) || "minf".equals(type)) {
                walk(raf, p + hdr, p + sz, t, st);
            }
            p += sz;
        }
    }

    private static void readStsd(RandomAccessFile raf, long start, long end, Track t) throws IOException {
        // start: version/flags(4) + entry_count(4)
        raf.seek(start + 4);
        int count = raf.readInt();
        long p = start + 8;
        for (int i = 0; i < count && p + 8 <= end; i++) {
            raf.seek(p);
            long sz = raf.readInt() & 0xFFFFFFFFL;
            byte[] tb = new byte[4];
            raf.readFully(tb);
            String type = new String(tb, "ISO-8859-1");
            if (sz < 8) break;
            if ("Opus".equals(type) || "enca".equals(type)) {
                // AudioSampleEntry: 8 头 + 6 reserved + 2 dri + 8 reserved + 2 ch + 2 bits + 2 pre + 2 res + 4 rate
                long q = p + 8 + 28;
                long qe = p + sz;
                while (q + 8 <= qe) {
                    raf.seek(q);
                    long csz = raf.readInt() & 0xFFFFFFFFL;
                    byte[] ctb = new byte[4];
                    raf.readFully(ctb);
                    String ctype = new String(ctb, "ISO-8859-1");
                    if (csz < 8) break;
                    if ("dOps".equals(ctype)) {
                        raf.seek(q + 8);
                        int version = raf.readUnsignedByte();
                        int ch = raf.readUnsignedByte();
                        int preSkip = raf.readUnsignedShort();
                        // 注意：dOps 里的 preSkip/rate 是小端？MP4 规范 OpusSpecificBox 使用大端
                        // AOSP 按大端读取：preSkip(2) big-endian
                        int inRate = raf.readInt();
                        int gain = raf.readShort();
                        int mapFamily = raf.readUnsignedByte();
                        t.channels = ch > 0 ? ch : 1;
                        t.preSkip = preSkip;
                        t.inputRate = inRate;
                        t.outputGain = gain;
                    }
                    q += csz;
                }
            }
            p += sz;
        }
    }

    private static long[] findTop(RandomAccessFile raf, long len, String want) throws IOException {
        long p = 0;
        while (p + 8 <= len) {
            raf.seek(p);
            long sz = raf.readInt() & 0xFFFFFFFFL;
            byte[] tb = new byte[4];
            raf.readFully(tb);
            String type = new String(tb, "ISO-8859-1");
            int hdr = 8;
            if (sz == 1) {
                sz = raf.readLong();
                hdr = 16;
            } else if (sz == 0) {
                sz = len - p;
            }
            if (sz < hdr) break;
            if (want.equals(type)) return new long[]{p, sz};
            p += sz;
        }
        return null;
    }
}
