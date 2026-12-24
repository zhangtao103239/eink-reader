package dev.zht.einkreader;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 扫描本机 .txt 文件（遍历存储 + MediaStore 补充） */
final class BookScanner {
    private BookScanner() {}

    static List<Book> scan(Context ctx) {
        Map<String, Book> out = new LinkedHashMap<>();
        try {
            File root = Environment.getExternalStorageDirectory();
            if (root != null && root.isDirectory()) {
                walk(root, out, 0, SystemClock.elapsedRealtime() + 9000, new int[]{0});
            }
        } catch (Throwable ignored) {
        }
        try {
            mediaStore(ctx, out);
        } catch (Throwable ignored) {
        }
        return new ArrayList<>(out.values());
    }

    private static void walk(File dir, Map<String, Book> out, int depth, long deadline, int[] visited) {
        if (depth > 7 || visited[0] > 25000 || SystemClock.elapsedRealtime() > deadline) return;
        File[] fs;
        try {
            fs = dir.listFiles();
        } catch (Throwable t) {
            return;
        }
        if (fs == null) return;
        for (File f : fs) {
            if (visited[0] > 25000 || SystemClock.elapsedRealtime() > deadline) return;
            visited[0]++;
            String n = f.getName();
            if (n.startsWith(".")) continue;
            boolean isDir;
            try {
                isDir = f.isDirectory();
            } catch (Throwable t) {
                continue;
            }
            if (isDir) {
                if ("obb".equals(n)) continue;
                if (depth == 0 && ("DCIM".equals(n) || "Music".equals(n) || "Movies".equals(n) || "Pictures".equals(n)
                        || "Alarms".equals(n) || "Notifications".equals(n) || "Ringtones".equals(n)
                        || "Podcasts".equals(n) || "Audiobooks".equals(n))) continue;
                walk(f, out, depth + 1, deadline, visited);
            } else if (isBookName(n)) {
                long len = f.length();
                if (len < 100) continue;
                String path = f.getAbsolutePath();
                if (!out.containsKey(path)) out.put(path, new Book(path, titleOf(n), n, len, f.lastModified()));
            }
        }
    }

    private static void mediaStore(Context ctx, Map<String, Book> out) {
        try {
            Uri uri = MediaStore.Files.getContentUri("external");
            String[] proj = {
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.DISPLAY_NAME,
                    MediaStore.Files.FileColumns.SIZE,
                    MediaStore.Files.FileColumns.DATE_MODIFIED
            };
            Cursor c = ctx.getContentResolver().query(uri, proj,
                    "_data LIKE '%.txt' OR _data LIKE '%.epub'", null, null);
            if (c == null) return;
            try {
                while (c.moveToNext()) {
                    String path = c.getString(0);
                    String name = c.getString(1);
                    if (path == null || name == null) continue;
                    if (out.containsKey(path)) continue;
                    if (!isBookName(name)) continue;
                    long size = c.getLong(2);
                    if (size < 100) continue;
                    long mtime = c.getLong(3) * 1000L;
                    out.put(path, new Book(path, titleOf(name), name, size, mtime));
                }
            } finally {
                c.close();
            }
        } catch (Throwable ignored) {
        }
    }

    static boolean isBookName(String n) {
        String l = n.toLowerCase(Locale.ROOT);
        return l.endsWith(".txt") || l.endsWith(".epub");
    }

    static String titleOf(String fileName) {
        String t = fileName;
        String l = t.toLowerCase(Locale.ROOT);
        if (l.endsWith(".txt")) t = t.substring(0, t.length() - 4);
        else if (l.endsWith(".epub")) t = t.substring(0, t.length() - 5);
        t = t.replaceFirst("_\\d{12,15}$", "");
        t = t.trim();
        if (t.isEmpty()) t = fileName;
        return t;
    }
}
