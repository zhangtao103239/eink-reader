package dev.zht.einkreader;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    static synchronized Book find(String path) {
        if (path == null) return null;
        for (Book b : BOOKS) if (path.equals(b.path)) return b;
        return null;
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
