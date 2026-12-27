package dev.zht.einkreader;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 书架：按分组显示，支持排序、扫描、管理与进入阅读 */
public final class MainActivity extends Activity {
    private static final int REQ_PERM = 2001;
    private static final int REQ_FONT = 2002;
    private static final int REQ_ALL_FILES = 2003;

    private FrameLayout root;
    private LinearLayout listBox;
    private TextView infoView;
    private boolean scanning;
    private boolean manageMode;
    private boolean groupMode;
    private String curGroup = "";
    private boolean scannedOnce;
    private long lastBackPress;
    private SettingsPanel.Panel settingsPanel;

    private LinearLayout sortOverlay;
    private final TextView[] sortBtns = new TextView[4];


    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs.init(this);
        ShelfStore.init(this);
        Ui.refreshTheme(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        buildUi();
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        Ui.refreshTheme(this);
        applyFullscreen();
        int merged = SyncStore.importFromFile(getApplicationContext());
        render();
        if (merged > 0) toast("已从同步文件合并 " + merged + " 本书的进度");
    }

    @Override protected void onPause() {
        super.onPause();
        SyncStore.export(getApplicationContext());
    }

    void applyFullscreen() {
        View decor = getWindow().getDecorView();
        if (!Prefs.fullscreen()) { decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE); return; }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            android.view.WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(android.view.WindowInsets.Type.statusBars() | android.view.WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyFullscreen();
    }

    private boolean hasStoragePerm() {
        if (Build.VERSION.SDK_INT >= 30) {
            // Android 11+：TXT/EPUB 不在 MediaStore 里，需要「所有文件访问权限」才能遍历 /sdcard
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Intent it = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                it.setData(Uri.parse("package:" + getPackageName()));
                startActivityForResult(it, REQ_ALL_FILES);
            } catch (Throwable t) {
                try {
                    startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), REQ_ALL_FILES);
                } catch (Throwable t2) {
                    toast("无法打开权限设置，请手动到系统设置中给本应用开启“所有文件访问权限”");
                }
            }
            return;
        }
        requestPermissions(new String[]{
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
        }, REQ_PERM);
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == REQ_PERM) {
            if (hasStoragePerm()) {
                startScan();
            } else {
                render();
                toast("没有存储权限，无法扫描本地书籍");
            }
        }
    }

    // ---------------- UI ----------------

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.WHITE);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 6));
        TextView title = Ui.text(this, "书架", 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, Ui.weight1());
        header.addView(headerBtn("扫描", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!hasStoragePerm()) requestStorage();
                else startScan();
            }
        }));
        header.addView(headerBtn("排序", new View.OnClickListener() {
            @Override public void onClick(View v) {
                refreshSortButtons();
                sortOverlay.setVisibility(View.VISIBLE);
                sortOverlay.bringToFront();
            }
        }));
        header.addView(headerBtn("管理", new View.OnClickListener() {
            @Override public void onClick(View v) {
                manageMode = !manageMode;
                if (manageMode) {
                    groupMode = false;
                    curGroup = "";
                }
                render();
            }
        }));
        header.addView(headerBtn("设置", new View.OnClickListener() {
            @Override public void onClick(View v) {
                settingsPanel.refreshFont(MainActivity.this);
                settingsPanel.refreshTtsKey();
                settingsPanel.hidePicker();
                settingsPanel.view.setVisibility(View.VISIBLE);
                settingsPanel.view.bringToFront();
            }
        }));
        content.addView(header);

        infoView = Ui.text(this, "", 13);
        infoView.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), Ui.dp(this, 6));
        content.addView(infoView);
        content.addView(Ui.divider(this));

        ScrollView sv = new ScrollView(this);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalScrollBarEnabled(false);
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 10);
        listBox.setPadding(p, p, p, p);
        sv.addView(listBox);
        content.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildSortOverlay();

        settingsPanel = SettingsPanel.create(this, new SettingsPanel.Callback() {
            @Override public void changed() { render(); }
            @Override public void pickFont() { pickFontFile(); }
        });
        settingsPanel.view.setVisibility(View.GONE);
        root.addView(settingsPanel.view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private TextView headerBtn(String s, View.OnClickListener l) {
        TextView t = Ui.btn(this, s, l);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        return t;
    }

    private LinearLayout overlayShell(String title, View.OnClickListener onClose) {
        LinearLayout overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        overlay.setBackgroundColor(Ui.WHITE);
        overlay.setClickable(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 6));
        TextView t = Ui.text(this, title, 22);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(t, Ui.weight1());
        header.addView(Ui.btn(this, "关闭", onClose));
        overlay.addView(header);
        overlay.addView(Ui.divider(this));
        return overlay;
    }

    private ScrollView overlayScroll(LinearLayout overlay, LinearLayout box) {
        ScrollView sv = new ScrollView(this);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalScrollBarEnabled(false);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        box.setPadding(p, p, p, p);
        sv.addView(box, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        overlay.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return sv;
    }

    private void buildSortOverlay() {
        sortOverlay = overlayShell("排序", new View.OnClickListener() {
            @Override public void onClick(View v) { sortOverlay.setVisibility(View.GONE); }
        });
        LinearLayout box = new LinearLayout(this);
        overlayScroll(sortOverlay, box);
        addSortOptions(box, new String[]{"最近阅读", "标题", "大小", "文件时间"});
        refreshSortButtons();
        sortOverlay.setVisibility(View.GONE);
        root.addView(sortOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void addSortOptions(LinearLayout box, String[] labels) {
        TextView h = Ui.text(this, "排序方式", 17);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 8));
        box.addView(h);
        LinearLayout row = null;
        for (int i = 0; i < labels.length; i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                box.addView(row, Ui.matchWrap());
            }
            final int idx = i;
            TextView b = Ui.btn(this, labels[i], new View.OnClickListener() {
                @Override public void onClick(View v) {
                    Prefs.setShelfSort(idx);
                    refreshSortButtons();
                    render();
                }
            });
            sortBtns[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            int g = Ui.dp(this, 8);
            lp.setMargins(i % 2 == 0 ? 0 : g / 2, 0, i % 2 == 0 ? g / 2 : 0, g);
            row.addView(b, lp);
        }
    }

    private void refreshSortButtons() {
        for (int i = 0; i < sortBtns.length; i++) {
            if (sortBtns[i] != null) sortBtns[i].setSelected(i == Prefs.shelfSort());
        }
    }

    private void enterGroup(String name) {
        groupMode = true;
        curGroup = name;
        manageMode = false;
    }

    private void exitGroup() {
        groupMode = false;
        curGroup = "";
    }

    /** 给书选分组：点选已有分组，或新建分组 */
    private void promptGroup(final Book b) {
        final List<String> groups = ShelfStore.groupNames();
        final List<String> items = new ArrayList<>(groups);
        items.add("取消分组");
        items.add("＋ 新建分组…");
        new AlertDialog.Builder(this)
                .setTitle("分组：" + b.title)
                .setItems(items.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        if (which < groups.size()) {
                            ShelfStore.setGroup(MainActivity.this, b.path, groups.get(which));
                            render();
                        } else if (which == groups.size()) {
                            ShelfStore.setGroup(MainActivity.this, b.path, "");
                            render();
                        } else {
                            promptNewGroup(b);
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 新建分组名（也可用于重命名当前分组名），确定后把书放入该分组 */
    private void promptNewGroup(final Book b) {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        et.setTextColor(Ui.BLACK);
        et.setBackgroundColor(Ui.WHITE);
        et.setHint("新分组名");
        et.setText(b.group == null ? "" : b.group);
        et.setSelection(et.getText().length());
        int p = Ui.dp(this, 16);
        et.setPadding(p, p, p, p);
        new AlertDialog.Builder(this)
                .setTitle("新建分组")
                .setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        String name = et.getText().toString().trim();
                        if (name.isEmpty()) {
                            toast("分组名不能为空");
                            return;
                        }
                        ShelfStore.setGroup(MainActivity.this, b.path, name);
                        render();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void render() {
        if (listBox == null) return;
        listBox.removeAllViews();
        final List<Book> bs = ShelfStore.books();
        StringBuilder info = new StringBuilder("共 ").append(bs.size()).append(" 本");
        if (scanning) info.append("  ·  正在扫描存储…");
        if (manageMode) info.append("  ·  管理模式：展开全部分组，可改分组或移除");
        if (!hasStoragePerm()) info.append(Build.VERSION.SDK_INT >= 30
                ? "  ·  未授权“所有文件访问”，点「扫描」去授权" : "  ·  未授权存储，点「扫描」授权");
        else if (bs.isEmpty() && !scanning) info.append("  ·  点右上角「扫描」查找本机 TXT / EPUB");
        else info.append("  ·  手动扫描：点右上角「扫描」");
        infoView.setText(info.toString());

        sortBooks(bs);

        if (groupMode && !curGroup.isEmpty()) {
            List<Book> sub = new ArrayList<>();
            for (Book b : bs) {
                String g = b.group == null ? "" : b.group.trim();
                if (curGroup.equals(g)) sub.add(b);
            }
            if (sub.isEmpty()) {
                // 分组里已经没有书，自动退出分组视图
                exitGroup();
            } else {
                // 当前分组头部：返回分组列表 + 换分组通过行内「分组」按钮
                LinearLayout bar = new LinearLayout(this);
                bar.setOrientation(LinearLayout.HORIZONTAL);
                bar.setGravity(Gravity.CENTER_VERTICAL);
                bar.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
                TextView gt = Ui.text(this, "分组：" + curGroup + "  ·  " + sub.size() + " 本", 17);
                gt.setTypeface(Typeface.DEFAULT_BOLD);
                bar.addView(gt, Ui.weight1());
                bar.addView(headerBtn("返回分组", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        exitGroup();
                        render();
                    }
                }));
                listBox.addView(bar);
                listBox.addView(Ui.divider(this));
                for (final Book b : sub) {
                    listBox.addView(bookRow(b));
                    listBox.addView(Ui.divider(this));
                }
                return;
            }
        }

        // 默认按分组显示：折叠成文件夹，首页每组最多露出 2 本，其余收进分组
        Map<String, List<Book>> groups = groupByUser(bs);
        boolean first = true;
        for (Map.Entry<String, List<Book>> e : groups.entrySet()) {
            if (!first) listBox.addView(Ui.divider(this));
            final String gname = e.getKey();
            final List<Book> list = e.getValue();

            LinearLayout gh = new LinearLayout(this);
            gh.setOrientation(LinearLayout.HORIZONTAL);
            gh.setGravity(Gravity.CENTER_VERTICAL);
            gh.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 4));
            TextView gt = Ui.text(this, gname + "  ·  " + list.size() + " 本", 17);
            gt.setTypeface(Typeface.DEFAULT_BOLD);
            gh.addView(gt, Ui.weight1());
            gh.addView(headerBtn("进入", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    enterGroup(gname);
                    render();
                }
            }));
            listBox.addView(gh);

            int limit = manageMode ? list.size() : Math.min(2, list.size());
            for (int i = 0; i < limit; i++) {
                listBox.addView(bookRow(list.get(i)));
                listBox.addView(Ui.divider(this));
            }
            int rest = list.size() - limit;
            if (rest > 0) {
                LinearLayout more = new LinearLayout(this);
                more.setOrientation(LinearLayout.HORIZONTAL);
                more.setGravity(Gravity.CENTER_VERTICAL);
                more.setPadding(Ui.dp(this, 4), Ui.dp(this, 8), 0, Ui.dp(this, 8));
                TextView mt = Ui.text(this, "… 还有 " + rest + " 本，点此查看全部", 14);
                more.addView(mt, Ui.weight1());
                more.setClickable(true);
                more.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        enterGroup(gname);
                        render();
                    }
                });
                listBox.addView(more);
                listBox.addView(Ui.divider(this));
            }
            first = false;
        }
    }

    private View bookRow(final Book b) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView tTitle = Ui.text(this, b.title, 19);
        tTitle.setSingleLine(true);
        tTitle.setEllipsize(TextUtils.TruncateAt.END);
        tTitle.setPadding(0, 0, 0, Ui.dp(this, 2));
        texts.addView(tTitle);
        File f = new File(b.path);
        String sub;
        if (!f.exists()) {
            sub = "文件不存在";
        } else {
            String pct = b.chars > 0 ? ("已读 " + b.percent() + "%") : "未读";
            String fmt = b.path.toLowerCase(Locale.ROOT).endsWith(".epub") ? "EPUB  ·  " : "";
            sub = fmt + pct + "  ·  " + formatSize(b.size);
        }
        TextView tInfo = Ui.text(this, sub, 13);
        tInfo.setPadding(0, 0, 0, 0);
        texts.addView(tInfo);
        row.addView(texts, Ui.weight1());

        if (manageMode) {
            row.addView(headerBtn("分组", new View.OnClickListener() {
                @Override public void onClick(View v) { promptGroup(b); }
            }));
            row.addView(headerBtn("移除", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    ShelfStore.remove(MainActivity.this, b.path);
                    render();
                }
            }));
        } else {
            if (groupMode) {
                row.addView(headerBtn("换分组", new View.OnClickListener() {
                    @Override public void onClick(View v) { promptGroup(b); }
                }));
            }
            row.setClickable(true);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { openBook(b); }
            });
        }
        return row;
    }

    private void sortBooks(List<Book> bs) {
        final Collator col = Collator.getInstance(Locale.CHINA);
        final int mode = Prefs.shelfSort();
        Collections.sort(bs, new Comparator<Book>() {
            @Override public int compare(Book a, Book b) {
                int c;
                switch (mode) {
                    case 1: c = col.compare(safe(a.title), safe(b.title)); break;
                    case 2: c = Long.compare(b.size, a.size); break;
                    case 3: c = Long.compare(b.mtime, a.mtime); break;
                    default: c = Long.compare(b.lastRead, a.lastRead); break;
                }
                if (c != 0) return c;
                c = col.compare(safe(a.title), safe(b.title));
                if (c != 0) return c;
                return safe(a.path).compareTo(safe(b.path));
            }
        });
    }

    /** 按用户自定义分组归组：中文拼音序，未分组置底 */
    private Map<String, List<Book>> groupByUser(List<Book> all) {
        Map<String, List<Book>> out = new LinkedHashMap<>();
        final Collator col = Collator.getInstance(Locale.CHINA);
        Map<String, List<Book>> m = new java.util.TreeMap<>(new Comparator<String>() {
            @Override public int compare(String a, String b) {
                int c = col.compare(a, b);
                return c != 0 ? c : a.compareTo(b);
            }
        });
        List<Book> un = new ArrayList<>();
        for (Book b : all) {
            String k = b.group == null ? "" : b.group.trim();
            if (k.isEmpty()) {
                un.add(b);
                continue;
            }
            List<Book> l = m.get(k);
            if (l == null) {
                l = new ArrayList<>();
                m.put(k, l);
            }
            l.add(b);
        }
        out.putAll(m);
        if (!un.isEmpty()) out.put("（未分组）", un);
        return out;
    }

    private static String safe(String s) { return s == null ? "" : s; }

    private void openBook(Book b) {
        Intent it = new Intent(this, ReaderActivity.class);
        it.putExtra("path", b.path);
        startActivity(it);
        overridePendingTransition(0, 0);
    }

    // ---------------- 扫描 ----------------

    private void startScan() {
        if (scanning) return;
        scanning = true;
        render();
        final android.content.Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                final List<Book> found = BookScanner.scan(app);
                main.post(new Runnable() {
                    @Override public void run() {
                        ShelfStore.mergeScanned(MainActivity.this, found);
                        scanning = false;
                        scannedOnce = true;
                        render();
                    }
                });
            }
        }, "scan").start();
    }

    // ---------------- 字体 ----------------

    private void pickFontFile() {
        Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("*/*");
        try {
            startActivityForResult(it, REQ_FONT);
        } catch (Throwable t) {
            toast("无法打开文件选择器");
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_ALL_FILES) {
            if (hasStoragePerm()) startScan();
            else {
                render();
                toast("未授予“所有文件访问权限”，无法扫描 /sdcard 下的 TXT/EPUB");
            }
            return;
        }
        if (req == REQ_FONT && res == RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        final String p = Fonts.importFont(getApplicationContext(), uri);
                        main.post(new Runnable() {
                            @Override public void run() {
                                Prefs.setFontKey(p);
                                settingsPanel.refreshFont(MainActivity.this);
                                settingsPanel.onFontImported();
                            }
                        });
                    } catch (final Throwable e) {
                        main.post(new Runnable() {
                            @Override public void run() {
                                toast("字体导入失败：" + e.getClass().getSimpleName());
                            }
                        });
                    }
                }
            }, "font").start();
        }
    }

    @Override public void onBackPressed() {
        if (settingsPanel != null && settingsPanel.isPickerVisible()) {
            settingsPanel.hidePicker();
            return;
        }
        if (settingsPanel != null && settingsPanel.view.getVisibility() == View.VISIBLE) {
            settingsPanel.view.setVisibility(View.GONE);
            return;
        }
        if (sortOverlay != null && sortOverlay.getVisibility() == View.VISIBLE) {
            sortOverlay.setVisibility(View.GONE);
            return;
        }
        if (groupMode) {
            exitGroup();
            render();
            return;
        }
        if (manageMode) {
            manageMode = false;
            render();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBackPress < 2000L) {
            finish();
            return;
        }
        lastBackPress = now;
        toast("再按一次返回键退出");
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024L) return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        if (bytes >= 1024L) return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        return bytes + " B";
    }

    private void toast(String s) {
        Toast.makeText(getApplicationContext(), s, Toast.LENGTH_SHORT).show();
    }
}
