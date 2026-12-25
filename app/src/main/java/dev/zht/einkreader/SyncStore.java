package dev.zht.einkreader;

import android.content.Context;
import android.os.Environment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/** 书架+进度同步：导出到 /sdcard/Download/墨水阅读/progress.json，或从该文件合并。
 *  配合任意文件夹同步工具（Syncthing、FolderSync、网盘等）即可在两台手机间同步。 */
final class SyncStore {
    static final String DIR_NAME = "墨水阅读";
    static final String FILE_NAME = "progress.json";

    private SyncStore() {}

    static File file(Context c) {
        try {
            File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            File dir = new File(dl, DIR_NAME);
            if (dir.isDirectory() || dir.mkdirs() || dir.isDirectory()) {
                File f = new File(dir, FILE_NAME);
                return f;
            }
        } catch (Throwable ignored) {
        }
        File ext = c.getExternalFilesDir("sync");
        if (ext == null) ext = new File(c.getFilesDir(), "sync");
        if (!ext.isDirectory()) ext.mkdirs();
        return new File(ext, FILE_NAME);
    }

    static String displayPath(Context c) {
        File f = file(c);
        String p = f.getAbsolutePath();
        if (p.startsWith("/storage/emulated/0/")) p = "/sdcard/" + p.substring("/storage/emulated/0/".length());
        return p;
    }

    /** 导出当前书架与进度；返回导出条数，失败返回 -1 */
    static synchronized int export(Context c) {
        try {
            JSONObject root = new JSONObject();
            root.put("schema", 1);
            root.put("exportedAt", System.currentTimeMillis());
            root.put("books", ShelfStore.exportJson());
            byte[] data = root.toString().getBytes(StandardCharsets.UTF_8);
            File f = file(c);
            File tmp = new File(f.getPath() + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(data);
                fos.getFD().sync();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(f)) {
                // 有些存储不支持 rename 覆盖，退化为先删再改名
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                if (!tmp.renameTo(f)) {
                    // 最后兜底：直接写
                    FileOutputStream fos2 = new FileOutputStream(f);
                    try {
                        fos2.write(data);
                    } finally {
                        fos2.close();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
            return ShelfStore.count();
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 从同步文件合并（按 lastRead 新的胜出）；返回新增/更新的书籍数，失败或文件不存在返回 -1 */
    static synchronized int importFromFile(Context c) {
        try {
            File f = file(c);
            if (!f.isFile() || f.length() == 0) return -1;
            if (f.length() > 8L * 1024 * 1024) return -1;
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            byte[] data = new byte[(int) f.length()];
            try {
                raf.readFully(data);
            } finally {
                raf.close();
            }
            JSONObject root = new JSONObject(new String(data, StandardCharsets.UTF_8));
            if (root.optInt("schema") != 1) return -1;
            JSONArray arr = root.optJSONArray("books");
            if (arr == null) return -1;
            return ShelfStore.mergeJson(c, arr);
        } catch (Throwable t) {
            return -1;
        }
    }
}
