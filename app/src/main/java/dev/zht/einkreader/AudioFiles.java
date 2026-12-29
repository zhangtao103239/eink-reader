package dev.zht.einkreader;

import android.content.Context;
import android.os.Environment;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 本地听书音频定位。
 *
 * 音频来源为番茄免费小说「AI 听书」下载的 mp4（Opus-in-MP4）。
 * 目录约定：<外部存储>/Download/番茄听书/<书名>/<章号>-<章节标题>.mp4
 */
final class AudioFiles {
    private static final String DEFAULT_ROOT = "Download/番茄听书";
    private static final String[] EXTS = {".mp4", ".m4a", ".mp3", ".aac", ".ogg", ".opus"};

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

    /** 返回可直接播放的文件（已解密的 mp4 可直接由 Mp4Opus 解析） */
    static File playable(Context ctx, File src) {
        if (src == null || !src.isFile()) return null;
        return src;
    }
}
