package dev.zht.einkreader;

import android.content.Context;
import android.os.Environment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 本地听书音频定位与预处理。
 *
 * 音频来源为番茄免费小说「AI 听书」下载的 mp4（Opus-in-MP4）。
 * 目录约定：<外部存储>/Download/番茄听书/<书名>/<章号>-<章节标题>.mp4
 * 若 mp4 仍带有 CENC 加密信息盒子（senc/tenc/sinf/saiz/saio），播放前在缓存目录生成一份
 * 把这些盒子类型改为 free 的副本（大小不变、偏移不变），系统 MediaPlayer 才能正常解码。
 */
final class AudioFiles {
    private static final String DEFAULT_ROOT = "Download/番茄听书";
    private static final String[] EXTS = {".mp4", ".m4a", ".mp3", ".aac", ".ogg", ".opus"};
    private static final String[] PATCH_TYPES = {"senc", "tenc", "sinf", "saiz", "saio"};
    private static final int MAX_MOOV = 64 * 1024 * 1024;
    private static final int MAX_CACHE_FILES = 4;

    private AudioFiles() {}

    static File defaultRoot() {
        return new File(Environment.getExternalStorageDirectory(), DEFAULT_ROOT);
    }

    static String bookTitle(String bookPath) {
        if (bookPath == null) return "";
        return BookScanner.titleOf(new File(bookPath).getName());
    }

    private static boolean isAudio(String name) {
        if (name == null) return false;
        String l = name.toLowerCase(Locale.ROOT);
        for (String e : EXTS) if (l.endsWith(e)) return true;
        return false;
    }

    private static boolean hasAudio(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null) return false;
        for (File f : fs) if (f.isFile() && isAudio(f.getName())) return true;
        return false;
    }

    /** 找到本书的音频目录；找不到返回 null */
    static File findAudioDir(String bookPath, String bookTitle) {
        String t = bookTitle == null ? "" : bookTitle.trim();
        if (t.isEmpty()) t = bookTitle(bookPath);
        if (t.isEmpty()) return null;

        List<File> candidates = new ArrayList<>();
        File root = defaultRoot();
        File txtDir = bookPath == null ? null : new File(bookPath).getParentFile();

        // 精确候选
        candidates.add(new File(root, t));
        if (txtDir != null) {
            candidates.add(new File(txtDir, t));
            candidates.add(new File(txtDir, t + "_audio"));
        }
        // 模糊候选：书名与目录名互相包含（应对书名带后缀等差异）
        addFuzzy(candidates, root, t);
        addFuzzy(candidates, txtDir, t);

        for (File d : candidates) {
            if (d != null && d.isDirectory() && hasAudio(d)) return d;
        }
        return null;
    }

    private static void addFuzzy(List<File> out, File parent, String title) {
        if (parent == null || !parent.isDirectory()) return;
        File[] fs = parent.listFiles();
        if (fs == null) return;
        for (File d : fs) {
            if (!d.isDirectory()) continue;
            String dn = d.getName();
            if (dn.equals(title)) continue;
            if (title.length() >= 2 && (dn.contains(title) || title.contains(dn))) {
                out.add(d);
            }
        }
    }

    /** 从章节标题解析章节号，失败返回 -1 */
    static int chapterNumber(String chapterTitle) {
        if (chapterTitle == null) return -1;
        String s = chapterTitle.trim();
        int di = s.indexOf('第');
        if (di < 0) return -1;
        int zhang = s.indexOf('章', di + 1);
        if (zhang < 0) return -1;
        String num = s.substring(di + 1, zhang).trim();
        if (num.isEmpty()) return -1;
        return ChapterSplitter.parseNumber(num);
    }

    /** 在音频目录中按章节号（或标题）查找对应文件，找不到返回 null */
    static File findChapterFile(File dir, int number, String chapterTitle) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] fs = dir.listFiles();
        if (fs == null) return null;
        // 1) 章号前缀精确匹配：57-xxx.mp4 / 57.xxx.mp4 / 57 xxx.mp4 / 第57章xxx.mp4
        if (number > 0) {
            String n = String.valueOf(number);
            for (File f : fs) {
                if (!f.isFile() || !isAudio(f.getName())) continue;
                String fn = f.getName();
                if (fn.startsWith(n + "-") || fn.startsWith(n + "_") || fn.startsWith(n + ".")
                        || fn.startsWith(n + " ") || fn.startsWith(n + "、")
                        || fn.startsWith("第" + n + "章")) {
                    return f;
                }
            }
        }
        // 2) 文件名开头的数字（含中文数字）与章号一致
        if (number > 0) {
            for (File f : fs) {
                if (!f.isFile() || !isAudio(f.getName())) continue;
                String fn = f.getName();
                int cut = fn.length();
                for (int i = 0; i < fn.length(); i++) {
                    char c = fn.charAt(i);
                    if (c == '-' || c == '_' || c == '.' || c == ' ' || c == '、' || c == '第' || c == '章') {
                        cut = i;
                        break;
                    }
                }
                String head = fn.substring(0, cut).trim();
                if (!head.isEmpty() && ChapterSplitter.parseNumber(head) == number) return f;
            }
        }
        // 3) 按章节标题匹配
        if (chapterTitle != null && !chapterTitle.trim().isEmpty()) {
            String t = chapterTitle.trim();
            for (File f : fs) {
                if (!f.isFile() || !isAudio(f.getName())) continue;
                String fn = f.getName();
                if (fn.startsWith(t)) return f;
                if (number > 0 && fn.contains(t)) return f;
            }
        }
        return null;
    }

    /** 返回可直接播放的文件（必要时生成去加密标记的缓存副本） */
    static File playable(Context ctx, File src) {
        if (src == null || !src.isFile()) return null;
        try {
            File cacheDir = new File(ctx.getCacheDir(), "audiobook");
            if (!cacheDir.exists()) cacheDir.mkdirs();
            String key = Integer.toHexString(src.getAbsolutePath().hashCode())
                    + "_" + src.length() + "_" + src.lastModified();
            File out = new File(cacheDir, key + ".mp4");
            if (out.isFile() && out.length() == src.length()) return out;

            byte[] moov = readMoov(src);
            if (moov == null) return src;
            boolean changed = patchMoov(moov);
            if (!changed) return src;

            File tmp = new File(cacheDir, key + ".tmp");
            writePatched(src, tmp, moov);
            if (out.exists()) out.delete();
            if (!tmp.renameTo(out)) {
                // rename 失败则直接使用 tmp
                cleanup(cacheDir, tmp.getName());
                return tmp;
            }
            cleanup(cacheDir, out.getName());
            return out;
        } catch (Throwable t) {
            return src;
        }
    }

    /** 读取 moov 盒子内容；不存在或过大返回 null */
    private static byte[] readMoov(File src) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(src, "r");
        try {
            long fileLen = raf.length();
            long p = 0;
            byte[] hdr = new byte[16];
            while (p + 8 <= fileLen) {
                raf.seek(p);
                raf.readFully(hdr, 0, 8);
                long sz = readU32(hdr, 0);
                String type = new String(hdr, 4, 4, "ISO-8859-1");
                if (sz == 1) {
                    if (p + 16 > fileLen) return null;
                    raf.readFully(hdr, 8, 8);
                    sz = readU64(hdr, 8);
                } else if (sz == 0) {
                    sz = fileLen - p;
                }
                if (sz < 8) return null;
                if ("moov".equals(type)) {
                    if (sz > MAX_MOOV) return null;
                    byte[] buf = new byte[(int) sz];
                    raf.seek(p);
                    raf.readFully(buf);
                    return buf;
                }
                p += sz;
            }
            return null;
        } finally {
            try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    /** 把 moov 内加密信息盒子的类型改为 free；有改动返回 true */
    private static boolean patchMoov(byte[] buf) {
        boolean changed = false;
        for (int i = 4; i + 4 <= buf.length; i++) {
            for (String t : PATCH_TYPES) {
                if (buf[i] == t.charAt(0) && buf[i + 1] == t.charAt(1)
                        && buf[i + 2] == t.charAt(2) && buf[i + 3] == t.charAt(3)) {
                    int boxSize = readInt(buf, i - 4);
                    if (boxSize >= 8 && i - 4 + boxSize <= buf.length) {
                        buf[i] = 'f';
                        buf[i + 1] = 'r';
                        buf[i + 2] = 'e';
                        buf[i + 3] = 'e';
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    /** 写出：moov 之前原样复制，moov 用 patch 后的内容，之后原样复制 */
    private static void writePatched(File src, File dst, byte[] moov) throws Exception {
        long moovStart = findMoovStart(src);
        long fileLen = src.length();
        InputStream in = new java.io.FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            if (moovStart < 0 || moovStart + moov.length > fileLen) {
                copyAll(in, out);
                return;
            }
            copyN(in, out, moovStart);
            out.write(moov);
            skipN(in, moovStart + moov.length);
            copyAll(in, out);
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static long findMoovStart(File src) throws Exception {
        RandomAccessFile raf = new RandomAccessFile(src, "r");
        try {
            long fileLen = raf.length();
            long p = 0;
            byte[] hdr = new byte[16];
            while (p + 8 <= fileLen) {
                raf.seek(p);
                raf.readFully(hdr, 0, 8);
                long sz = readU32(hdr, 0);
                String type = new String(hdr, 4, 4, "ISO-8859-1");
                if (sz == 1) {
                    raf.readFully(hdr, 8, 8);
                    sz = readU64(hdr, 8);
                } else if (sz == 0) {
                    sz = fileLen - p;
                }
                if (sz < 8) return -1;
                if ("moov".equals(type)) return p;
                p += sz;
            }
            return -1;
        } finally {
            try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    private static void copyN(InputStream in, FileOutputStream out, long n) throws Exception {
        byte[] buf = new byte[65536];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) break;
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static void skipN(InputStream in, long n) throws Exception {
        long left = n;
        while (left > 0) {
            long r = in.skip(left);
            if (r <= 0) {
                if (in.read() < 0) break;
                left--;
            } else {
                left -= r;
            }
        }
    }

    private static void copyAll(InputStream in, FileOutputStream out) throws Exception {
        byte[] buf = new byte[65536];
        int r;
        while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
    }

    /** 缓存文件只保留最近若干个，避免占满存储 */
    private static void cleanup(File dir, String keepName) {
        try {
            File[] fs = dir.listFiles();
            if (fs == null || fs.length <= MAX_CACHE_FILES) return;
            Arrays.sort(fs, new Comparator<File>() {
                @Override public int compare(File a, File b) {
                    return Long.compare(a.lastModified(), b.lastModified());
                }
            });
            int remove = fs.length - MAX_CACHE_FILES;
            for (int i = 0; i < fs.length && remove > 0; i++) {
                File f = fs[i];
                if (f.getName().equals(keepName)) continue;
                if (f.getName().endsWith(".tmp")) continue;
                if (f.delete()) remove--;
            }
        } catch (Throwable ignored) {}
    }

    private static long readU32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF) << 24)
                | ((long) (b[off + 1] & 0xFF) << 16)
                | ((long) (b[off + 2] & 0xFF) << 8)
                | (long) (b[off + 3] & 0xFF);
    }

    private static long readU64(byte[] b, int off) {
        return (readU32(b, off) << 32) | readU32(b, off + 4);
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }
}
