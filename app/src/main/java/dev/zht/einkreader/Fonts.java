package dev.zht.einkreader;

import android.content.Context;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 字体：系统通用(衬线/无衬线/等宽) + 已导入 + 系统字体文件 */
final class Fonts {
    static final String DEFAULT = "serif";
    static final String PREFIX_SYSTEM = "sys:";

    static final class Choice {
        final String key;
        final String label;

        Choice(String key, String label) {
            this.key = key;
            this.label = label;
        }
    }

    private static final Map<String, SoftReference<Typeface>> TF_CACHE = new HashMap<>();

    private Fonts() {}

    // ---------- 用户导入 ----------

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "fonts");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    static List<File> imported(Context c) {
        List<File> out = new ArrayList<>();
        File[] fs = dir(c).listFiles();
        if (fs != null) {
            Arrays.sort(fs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : fs) {
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (f.isFile() && (n.endsWith(".ttf") || n.endsWith(".otf") || n.endsWith(".ttc"))) out.add(f);
            }
        }
        return out;
    }

    static String importFont(Context c, Uri uri) throws Exception {
        String disp = null;
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(uri, null, null, null, null);
            if (cur != null && cur.moveToFirst()) {
                int i = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) disp = cur.getString(i);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cur != null) try { cur.close(); } catch (Throwable ignored) {}
        }
        if (disp == null || disp.isEmpty()) disp = "font_" + System.currentTimeMillis() + ".ttf";
        disp = disp.replaceAll("[\\\\/:*?\"<>|]", "_");
        File out = new File(dir(c), disp);
        InputStream in = c.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("无法读取字体文件");
        try {
            File tmp = new File(out.getPath() + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[16384];
                int r;
                while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
                fos.getFD().sync();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(out)) {
                tmp.delete();
                throw new Exception("字体保存失败");
            }
        } finally {
            in.close();
        }
        return out.getAbsolutePath();
    }

    // ---------- 系统字体文件 ----------

    static List<File> systemFonts() {
        List<File> out = new ArrayList<>();
        String[] dirs = {"/system/fonts", "/product/fonts", "/vendor/fonts"};
        for (String d : dirs) {
            File[] fs;
            try {
                fs = new File(d).listFiles();
            } catch (Throwable t) {
                continue;
            }
            if (fs == null) continue;
            Arrays.sort(fs, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
            for (File f : fs) {
                if (!f.isFile()) continue;
                String n = f.getName().toLowerCase(Locale.ROOT);
                if (!(n.endsWith(".ttf") || n.endsWith(".ttc") || n.endsWith(".otf"))) continue;
                if (n.contains("emoji") || n.contains("music") || n.contains("symbol")
                        || n.contains("color") || n.contains("math")) continue;
                if (f.length() < 400L * 1024L) continue; // 只看大体积字体（基本是中文/多语字体）
                boolean dup = false;
                for (File e : out) if (e.getName().equals(f.getName())) { dup = true; break; }
                if (!dup) out.add(f);
            }
        }
        return out;
    }

    private static String systemKey(File f) {
        int idx = -1;
        if (f.getName().toLowerCase(Locale.ROOT).endsWith(".ttc")) {
            try {
                idx = FontMeta.read(f).ttcIndex;
            } catch (Throwable ignored) {
            }
        }
        return PREFIX_SYSTEM + f.getAbsolutePath() + "|" + idx;
    }

    // ---------- 解析 ----------

    static Typeface typeface(Context c, String key) {
        if (key == null || key.isEmpty() || DEFAULT.equals(key)) return Typeface.SERIF;
        if ("sans".equals(key)) return Typeface.SANS_SERIF;
        if ("mono".equals(key)) return Typeface.MONOSPACE;
        synchronized (TF_CACHE) {
            SoftReference<Typeface> ref = TF_CACHE.get(key);
            if (ref != null && ref.get() != null) return ref.get();
        }
        Typeface tf = buildTypeface(c, key);
        if (tf != null) {
            synchronized (TF_CACHE) {
                TF_CACHE.put(key, new SoftReference<>(tf));
            }
            return tf;
        }
        return Typeface.SERIF;
    }

    private static Typeface buildTypeface(Context c, String key) {
        try {
            String path;
            int idx = -1;
            if (key.startsWith(PREFIX_SYSTEM)) {
                String body = key.substring(PREFIX_SYSTEM.length());
                int sep = body.lastIndexOf('|');
                path = body;
                if (sep > 0) {
                    path = body.substring(0, sep);
                    try { idx = Integer.parseInt(body.substring(sep + 1)); } catch (Throwable ignored) { idx = -1; }
                }
            } else {
                path = key;
            }
            File f = new File(path);
            if (!f.isFile()) return null;
            if (path.toLowerCase(Locale.ROOT).endsWith(".ttc") && idx >= 0) {
                try {
                    Typeface tf = new Typeface.Builder(f).setTtcIndex(idx).build();
                    if (tf != null) return tf;
                } catch (Throwable ignored) {
                }
            }
            return Typeface.createFromFile(f);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 标签：只显示文件名/内置名，不做映射 */
    static String labelOf(Context c, String key) {
        if (key == null || key.isEmpty() || DEFAULT.equals(key)) return "系统衬线（默认）";
        if ("sans".equals(key)) return "系统无衬线";
        if ("mono".equals(key)) return "系统等宽";
        if (key.startsWith(PREFIX_SYSTEM)) {
            String body = key.substring(PREFIX_SYSTEM.length());
            int sep = body.lastIndexOf('|');
            String path = sep > 0 ? body.substring(0, sep) : body;
            return new File(path).getName();
        }
        return new File(key).getName();
    }

    static List<Choice> choices(Context c) {
        List<Choice> out = new ArrayList<>();
        out.add(new Choice("serif", "系统衬线（默认）"));
        out.add(new Choice("sans", "系统无衬线"));
        out.add(new Choice("mono", "系统等宽"));
        for (File f : imported(c)) out.add(new Choice(f.getAbsolutePath(), "已导入 · " + f.getName()));
        for (File f : systemFonts()) out.add(new Choice(systemKey(f), "系统 · " + f.getName()));
        return out;
    }
}
