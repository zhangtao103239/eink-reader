package dev.zht.einkreader;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** 书架持久化：书籍列表 + 阅读进度 */
final class ShelfStore {
    private static final String PREF = "shelf";
    private static final String KEY = "books_v1";
    private static final ArrayList<Book> BOOKS = new ArrayList<>();
    private static boolean inited;
    private static Context app;
    private static final Set<String> IGNORED = new HashSet<>();

    private ShelfStore() {}

    static synchronized void init(Context c) {
        if (inited) return;
        inited = true;
        app = c.getApplicationContext();
        load();
    }

    private static void load() {
        BOOKS.clear();
        try {
            SharedPreferences sp = app.getSharedPreferences(PREF, Context.MODE_PRIVATE);
            String s = sp.getString(KEY, "");
            if (s == null || s.isEmpty()) return;
            JSONArray arr = new JSONArray(s);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Book b = new Book();
                b.path = o.optString("path");
                b.title = o.optString("title");
                b.name = o.optString("name");
                b.size = o.optLong("size");
                b.mtime = o.optLong("mtime");
                b.offset = o.optInt("offset");
                b.chars = o.optInt("chars");
                b.lastRead = o.optLong("lastRead");
                b.group = o.optString("group", "");
                b.groupAt = o.optLong("groupAt", 0);
                JSONArray bm = o.optJSONArray("bookmarks");
                if (bm != null) {
                    Set<Integer> set = new TreeSet<>();
                    for (int k = 0; k < bm.length(); k++) set.add(bm.optInt(k, 0));
                    b.bookmarks = new ArrayList<>(set);
                }
                if (b.path != null && !b.path.isEmpty()) BOOKS.add(b);
            }
            Set<String> ign = sp.getStringSet("ignored_v1", null);
            if (ign != null) IGNORED.addAll(ign);
        } catch (Throwable ignored) {
        }
        sort();
    }

    private static void save() {
        try {
            JSONArray arr = new JSONArray();
            for (Book b : BOOKS) {
                JSONObject o = new JSONObject();
                o.put("path", b.path);
                o.put("title", b.title);
                o.put("name", b.name);
                o.put("size", b.size);
                o.put("mtime", b.mtime);
                o.put("offset", b.offset);
                o.put("chars", b.chars);
                o.put("lastRead", b.lastRead);
                o.put("group", b.group == null ? "" : b.group);
                o.put("groupAt", b.groupAt);
                o.put("bookmarks", bmJson(b.bookmarks));
                arr.put(o);
            }
            app.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private static void sort() {
        Collections.sort(BOOKS, new Comparator<Book>() {
            @Override public int compare(Book a, Book b) {
                if (a.lastRead != b.lastRead) return Long.compare(b.lastRead, a.lastRead);
                return a.title.compareToIgnoreCase(b.title);
            }
        });
    }

    static synchronized List<Book> books() {
        return new ArrayList<>(BOOKS);
    }

    static synchronized int count() { return BOOKS.size(); }

    /** 导出全部书架条目（含进度） */
    static synchronized JSONArray exportJson() throws Exception {
        JSONArray arr = new JSONArray();
        for (Book b : BOOKS) {
            JSONObject o = new JSONObject();
            o.put("path", b.path);
            o.put("title", b.title);
            o.put("name", b.name);
            o.put("size", b.size);
            o.put("mtime", b.mtime);
            o.put("offset", b.offset);
            o.put("chars", b.chars);
            o.put("lastRead", b.lastRead);
            o.put("group", b.group == null ? "" : b.group);
            o.put("groupAt", b.groupAt);
            o.put("bookmarks", bmJson(b.bookmarks));
            arr.put(o);
        }
        return arr;
    }

    private static JSONArray bmJson(List<Integer> bm) {
        JSONArray a = new JSONArray();
        if (bm != null) for (Integer v : bm) if (v != null) a.put(v.intValue());
        return a;
    }

    /** 合并远端书架与进度：同一本书取 lastRead 较新的一方；本地没有且文件存在的书加入书架。
     *  返回新增或进度被更新的数量。 */
    static synchronized int mergeJson(Context c, JSONArray arr) {
        init(c);
        int changed = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String rPath = o.optString("path");
            String rTitle = o.optString("title");
            String rName = o.optString("name");
            long rSize = o.optLong("size");
            long rMtime = o.optLong("mtime");
            int rOffset = o.optInt("offset");
            int rChars = o.optInt("chars");
            long rLastRead = o.optLong("lastRead");
            String rGroup = o.optString("group", "");
            long rGroupAt = o.optLong("groupAt", 0);
            JSONArray rBm = o.optJSONArray("bookmarks");
            if (rPath == null || rPath.isEmpty()) continue;

            Book local = find(rPath);
            if (local == null) {
                // 路径不同但同书：按 标题+大小 匹配（两边文件放的位置可能不同）
                for (Book b : BOOKS) {
                    if (b.size == rSize && rSize > 0 && b.title != null && b.title.equals(rTitle)) {
                        local = b;
                        break;
                    }
                }
            }
            if (local != null) {
                boolean upd = false;
                long oldLocalLastRead = local.lastRead;
                if (rLastRead > oldLocalLastRead) {
                    boolean sameShape = local.chars == 0 || rChars == 0 || local.chars == rChars;
                    if (sameShape) {
                        local.offset = Math.max(0, Math.min(rOffset, rChars > 0 ? rChars : rOffset));
                        local.chars = rChars > 0 ? rChars : local.chars;
                    } else {
                        // 总字数不同（文件被替换过）：按百分比折算
                        int pct = Math.max(0, Math.min(100, local.chars > 0 ? rOffset * 100 / rChars : 0));
                        local.offset = local.chars > 0 ? local.chars * pct / 100 : rOffset;
                    }
                    local.lastRead = rLastRead;
                    upd = true;
                }
                if (!rPath.equals(local.path) && new File(rPath).isFile()) {
                    local.path = rPath;
                    upd = true;
                }
                // 书签取并集（两边各自加过的都保留）
                if (rBm != null) {
                    Set<Integer> set = new TreeSet<>(local.bookmarks);
                    for (int k = 0; k < rBm.length(); k++) set.add(rBm.optInt(k, 0));
                    if (set.size() != local.bookmarks.size()) {
                        local.bookmarks = new ArrayList<>(set);
                        upd = true;
                    }
                }
                // 分组同步：
                // 1) 远端带 groupAt（新版两端）：按分组修改时间取较新的一方（允许清空分组）
                // 2) 远端不带 groupAt（旧版）：远端非空且本地未改过分组、或远端在我改分组后读过
                String localGroup = local.group == null ? "" : local.group;
                boolean groupDiff = !rGroup.equals(localGroup);
                if (rGroupAt > 0) {
                    if (rGroupAt > local.groupAt && groupDiff) {
                        local.group = rGroup;
                        local.groupAt = rGroupAt;
                        upd = true;
                    }
                } else if (!rGroup.isEmpty() && groupDiff
                        && (local.groupAt == 0 || rLastRead > local.groupAt)) {
                    local.group = rGroup;
                    upd = true;
                }
                if (upd) changed++;
            } else if (new File(rPath).isFile()) {
                Book nb = new Book(rPath, rTitle.isEmpty() ? BookScanner.titleOf(rName) : rTitle, rName, rSize, rMtime);
                nb.offset = Math.max(0, rOffset);
                nb.chars = Math.max(0, rChars);
                nb.lastRead = rLastRead;
                nb.group = rGroup == null ? "" : rGroup;
                nb.groupAt = rGroupAt;
                if (rBm != null) {
                    Set<Integer> set = new TreeSet<>();
                    for (int k = 0; k < rBm.length(); k++) set.add(rBm.optInt(k, 0));
                    nb.bookmarks = new ArrayList<>(set);
                }
                BOOKS.add(nb);
                changed++;
            }
        }
        if (changed > 0) {
            sort();
            save();
        }
        return changed;
    }

    static synchronized Book find(String path) {
        if (path == null) return null;
        for (Book b : BOOKS) if (path.equals(b.path)) return b;
        return null;
    }

    /** 同步文件落盘后加入/更新书架条目（含进度） */
    static synchronized void upsertBook(Context c, String path, String title, String name,
                                         long size, long mtime, int offset, int chars, long lastRead) {
        init(c);
        Book b = find(path);
        if (b == null) {
            b = new Book(path, title == null || title.isEmpty() ? BookScanner.titleOf(name == null ? path : name) : title,
                    name == null ? new File(path).getName() : name, size, mtime);
            BOOKS.add(b);
        } else {
            if (title != null && !title.isEmpty()) b.title = title;
            if (name != null && !name.isEmpty()) b.name = name;
            b.size = size;
            b.mtime = mtime;
        }
        if (lastRead >= b.lastRead) {
            b.offset = Math.max(0, offset);
            b.chars = Math.max(0, chars);
            b.lastRead = lastRead;
        }
        sort();
        save();
    }

    static synchronized void mergeScanned(Context c, List<Book> scanned) {
        init(c);
        boolean changed = false;
        for (Book s : scanned) {
            if (IGNORED.contains(s.path)) continue;
            Book ex = find(s.path);
            if (ex == null) {
                BOOKS.add(s);
                changed = true;
            } else if (ex.size != s.size || ex.mtime != s.mtime || !s.title.equals(ex.title)) {
                ex.size = s.size;
                ex.mtime = s.mtime;
                ex.name = s.name;
                ex.title = s.title;
                changed = true;
            }
        }
        if (changed) {
            sort();
            save();
        }
    }

    static synchronized void updateProgress(Context c, String path, int offset, int totalChars, long time) {
        init(c);
        Book b = find(path);
        if (b == null) return;
        b.offset = Math.max(0, offset);
        b.chars = totalChars;
        b.lastRead = time;
        save();
    }

    /** 设置书籍的自定义分组（空串表示取消分组） */
    static synchronized void setGroup(Context c, String path, String group) {
        init(c);
        Book b = find(path);
        if (b == null) return;
        b.group = group == null ? "" : group.trim();
        b.groupAt = System.currentTimeMillis();
        save();
    }

    /** 某本书的全部书签（升序副本） */
    static synchronized List<Integer> bookmarks(String path) {
        Book b = find(path);
        if (b == null) return new ArrayList<>();
        return new ArrayList<>(b.bookmarks);
    }

    static synchronized boolean addBookmark(Context c, String path, int offset) {
        init(c);
        Book b = find(path);
        if (b == null) return false;
        if (b.bookmarks.contains(offset)) return false;
        b.bookmarks.add(offset);
        Collections.sort(b.bookmarks);
        save();
        return true;
    }

    static synchronized boolean removeBookmark(Context c, String path, int offset) {
        init(c);
        Book b = find(path);
        if (b == null) return false;
        if (!b.bookmarks.remove(Integer.valueOf(offset))) return false;
        save();
        return true;
    }

    /** 全部已使用的自定义分组名（中文拼音序） */
    static synchronized List<String> groupNames() {
        Set<String> s = new TreeSet<>(java.text.Collator.getInstance(java.util.Locale.CHINA));
        for (Book b : BOOKS) {
            if (b.group != null && !b.group.isEmpty()) s.add(b.group);
        }
        return new ArrayList<>(s);
    }

    static synchronized void remove(Context c, String path) {
        init(c);
        Book b = find(path);
        if (b != null) {
            BOOKS.remove(b);
            IGNORED.add(path);
            try {
                app.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                        .putStringSet("ignored_v1", new HashSet<>(IGNORED)).apply();
            } catch (Throwable ignored) {
            }
            save();
        }
    }
}
