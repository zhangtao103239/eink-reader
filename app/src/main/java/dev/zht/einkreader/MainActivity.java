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
import android.text.InputType;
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
import java.util.TreeMap;

/** 书架：自动扫描本地 TXT、显示进度、进入阅读 */
public final class MainActivity extends Activity {
    private static final int REQ_PERM = 2001;
    private static final int REQ_FONT = 2002;
    private static final int REQ_ALL_FILES = 2003;

    private FrameLayout root;
    private LinearLayout listBox;
    private TextView infoView;
    private boolean scanning;
    private boolean manageMode;
    private boolean groupManageMode;
    private boolean scannedOnce;
    private long lastBackPress;
    private SettingsPanel.Panel settingsPanel;
    private LinearLayout sortOverlay;
    private final TextView[] sortBtns = new TextView[4];
    private final TextView[] groupBtns = new TextView[4];
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs.init(this);
        ShelfStore.init(this);
        buildUi();
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        int merged = SyncStore.importFromFile(getApplicationContext());
        render();
        if (merged > 0) toast("已从同步文件合并 " + merged + " 本书的进度");
    }

    @Override protected void onPause() {
        super.onPause();
        SyncStore.export(getApplicationContext());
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
        root.setBackgroundColor(Color.WHITE);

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
                if (manageMode) groupManageMode = false;
                render();
            }
        }));
        header.addView(headerBtn("设置", new View.OnClickListener() {
            @Override public void onClick(View v) {
                settingsPanel.refreshFont(MainActivity.this);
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

    private void buildSortOverlay() {
        sortOverlay = new LinearLayout(this);
        sortOverlay.setOrientation(LinearLayout.VERTICAL);
        sortOverlay.setBackgroundColor(Color.WHITE);
        sortOverlay.setClickable(true);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 6));
        TextView t = Ui.text(this, "排序与分组", 22);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(t, Ui.weight1());
        header.addView(Ui.btn(this, "关闭", new View.OnClickListener() {
            @Override public void onClick(View v) { sortOverlay.setVisibility(View.GONE); }
        }));
        sortOverlay.addView(header);
        sortOverlay.addView(Ui.divider(this));

        ScrollView sv = new ScrollView(this);
        sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 16);
        box.setPadding(p, p, p, p);
        sv.addView(box, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sortOverlay.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        addOptionGroup(box, "排序", new String[]{"最近阅读", "标题", "大小", "文件时间"}, true);
        addOptionGroup(box, "分组", new String[]{"不分组", "自己分组", "按文件夹", "按阅读状态"}, false);

        refreshSortButtons();
        sortOverlay.setVisibility(View.GONE);
        root.addView(sortOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void addOptionGroup(LinearLayout box, String title, String[] labels, final boolean isSort) {
        TextView h = Ui.text(this, title, 17);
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
                    if (isSort) {
                        Prefs.setShelfSort(idx);
                    } else {
                        Prefs.setShelfGroup(idx);
                        // 选“自己分组”时进入分组编辑模式，每行多了「分组」按钮
                        groupManageMode = (idx == 1);
                        manageMode = false;
                    }
                    refreshSortButtons();
                    render();
                }
            });
            if (isSort) sortBtns[i] = b;
            else groupBtns[i] = b;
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
        for (int i = 0; i < groupBtns.length; i++) {
            if (groupBtns[i] != null) groupBtns[i].setSelected(i == Prefs.shelfGroup());
        }
    }

    /** 弹出输入框，给书设置自定义分组；输入空串则取消分组 */
    private void promptGroup(final Book b) {
        final EditText et = new EditText(this);
        et.setSingleLine(true);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        et.setTextColor(Color.BLACK);
        et.setBackgroundColor(Color.WHITE);
        et.setHint("分组名（留空=取消分组）");
        et.setText(b.group == null ? "" : b.group);
        et.setSelection(et.getText().length());
        int p = Ui.dp(this, 16);
        et.setPadding(p, p, p, p);
        new AlertDialog.Builder(this)
                .setTitle("分组：" + b.title)
                .setView(et)
                .setPositiveButton("确定", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        ShelfStore.setGroup(MainActivity.this, b.path, et.getText().toString());
                        render();
                    }
                })
                .setNeutralButton("取消分组", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        ShelfStore.setGroup(MainActivity.this, b.path, "");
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
        if (manageMode) info.append("  ·  管理模式：点右侧“移除”（移除后不再自动加入）");
        if (groupManageMode) info.append("  ·  分组编辑：点行尾「分组」给书指定分组");
        if (!hasStoragePerm()) info.append(Build.VERSION.SDK_INT >= 30
                ? "  ·  未授权“所有文件访问”，点「扫描」去授权" : "  ·  未授权存储，点「扫描」授权");
        else if (bs.isEmpty() && !scanning) info.append("  ·  点右上角「扫描」查找本机 TXT / EPUB");
        else info.append("  ·  手动扫描：点右上角「扫描」");
        infoView.setText(info.toString());

        sortBooks(bs);
        Map<String, List<Book>> groups = groupBooks(bs);
        boolean grouped = Prefs.shelfGroup() != 0;
        boolean first = true;
        for (Map.Entry<String, List<Book>> e : groups.entrySet()) {
            if (grouped) {
                if (!first) listBox.addView(Ui.divider(this));
                TextView gh = Ui.text(this, e.getKey() + "  ·  " + e.getValue().size() + " 本", 16);
                gh.setTypeface(Typeface.DEFAULT_BOLD);
                gh.setPadding(0, Ui.dp(this, 12), 0, Ui.dp(this, 4));
                listBox.addView(gh);
            }
            for (final Book b : e.getValue()) {
                listBox.addView(bookRow(b));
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
        if (groupManageMode && b.group != null && !b.group.isEmpty()) {
            // 自定义分组模式下，在副标题后追加当前分组名
            sub = sub + "  ·  分组：" + b.group;
        }
        TextView tInfo = Ui.text(this, sub, 13);
        tInfo.setPadding(0, 0, 0, 0);
        texts.addView(tInfo);
        row.addView(texts, Ui.weight1());

        if (manageMode) {
            row.addView(Ui.btn(this, "移除", new View.OnClickListener() {
                @Override public void onClick(View v) {
                    ShelfStore.remove(MainActivity.this, b.path);
                    render();
                }
            }));
        } else if (groupManageMode) {
            row.addView(Ui.btn(this, "分组", new View.OnClickListener() {
                @Override public void onClick(View v) { promptGroup(b); }
            }));
        } else {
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

    private Map<String, List<Book>> groupBooks(List<Book> all) {
        Map<String, List<Book>> out = new LinkedHashMap<>();
        int mode = Prefs.shelfGroup();
        if (mode == 0) {
            out.put("", all);
            return out;
        }
        if (mode == 1) {
            // 用户自定义分组：按中文拼音序排列，未分组的兜底一组放最后
            final Collator col = Collator.getInstance(Locale.CHINA);
            Map<String, List<Book>> m = new TreeMap<>(new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    int c = col.compare(a, b);
                    return c != 0 ? c : a.compareTo(b);
                }
            });
            for (Book b : all) {
                String k = b.group == null ? "" : b.group.trim();
                if (k.isEmpty()) k = "（未分组）";
                List<Book> l = m.get(k);
                if (l == null) {
                    l = new ArrayList<>();
                    m.put(k, l);
                }
                l.add(b);
            }
            List<Book> un = m.remove("（未分组）");
            out.putAll(m);
            if (un != null) out.put("（未分组）", un);
            return out;
        }
        if (mode == 2) {
            final Collator col = Collator.getInstance(Locale.CHINA);
            Map<String, List<Book>> m = new TreeMap<>(new Comparator<String>() {
                @Override public int compare(String a, String b) {
                    int c = col.compare(a, b);
                    return c != 0 ? c : a.compareTo(b);
                }
            });
            for (Book b : all) {
                String k = folderLabel(b.path);
                List<Book> l = m.get(k);
                if (l == null) {
                    l = new ArrayList<>();
                    m.put(k, l);
                }
                l.add(b);
            }
            out.putAll(m);
            return out;
        }
        String[] order = {"在读", "未读", "已读完"};
        for (String k : order) {
            List<Book> l = new ArrayList<>();
            for (Book b : all) if (k.equals(readStateOf(b))) l.add(b);
            if (!l.isEmpty()) out.put(k, l);
        }
        return out;
    }

    private static String readStateOf(Book b) {
        if (b.chars > 0 && b.offset >= b.chars) return "已读完";
        if (b.lastRead > 0 || b.offset > 0) return "在读";
        return "未读";
    }

    private static String folderLabel(String path) {
        String p = path == null ? "" : path;
        int i = p.lastIndexOf('/');
        String dir = i > 0 ? p.substring(0, i) : "";
        String root = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (dir.startsWith(root)) dir = dir.substring(root.length());
        else if (dir.startsWith("/storage/emulated/0")) dir = dir.substring("/storage/emulated/0".length());
        else if (dir.startsWith("/sdcard")) dir = dir.substring("/sdcard".length());
        while (dir.startsWith("/")) dir = dir.substring(1);
        return dir.isEmpty() ? "根目录" : dir;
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
        if (groupManageMode) {
            groupManageMode = false;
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
