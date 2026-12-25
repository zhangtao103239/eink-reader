package dev.zht.einkreader;

import android.Manifest;
import android.app.Activity;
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
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.List;
import java.util.Locale;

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
    private boolean scannedOnce;
    private long lastBackPress;
    private SettingsPanel.Panel settingsPanel;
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
        TextView title = Ui.text(this, "书架", 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, Ui.weight1());
        header.addView(Ui.btn(this, "扫描", new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!hasStoragePerm()) requestStorage();
                else startScan();
            }
        }));
        header.addView(Ui.btn(this, "管理", new View.OnClickListener() {
            @Override public void onClick(View v) {
                manageMode = !manageMode;
                render();
            }
        }));
        header.addView(Ui.btn(this, "设置", new View.OnClickListener() {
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

        settingsPanel = SettingsPanel.create(this, new SettingsPanel.Callback() {
            @Override public void changed() { render(); }
            @Override public void pickFont() { pickFontFile(); }
        });
        settingsPanel.view.setVisibility(View.GONE);
        root.addView(settingsPanel.view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private void render() {
        if (listBox == null) return;
        listBox.removeAllViews();
        final List<Book> bs = ShelfStore.books();
        StringBuilder info = new StringBuilder("共 ").append(bs.size()).append(" 本");
        if (scanning) info.append("  ·  正在扫描存储…");
        if (manageMode) info.append("  ·  管理模式：点右侧“移除”（移除后不再自动加入）");
        if (!hasStoragePerm()) info.append(Build.VERSION.SDK_INT >= 30
                ? "  ·  未授权“所有文件访问”，点「扫描」去授权" : "  ·  未授权存储，点「扫描」授权");
        else if (bs.isEmpty() && !scanning) info.append("  ·  点右上角「扫描」查找本机 TXT / EPUB");
        else info.append("  ·  手动扫描：点右上角「扫描」");
        infoView.setText(info.toString());

        for (final Book b : bs) {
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
                row.addView(Ui.btn(this, "移除", new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        ShelfStore.remove(MainActivity.this, b.path);
                        render();
                    }
                }));
            } else {
                row.setClickable(true);
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) { openBook(b); }
                });
            }
            listBox.addView(row);
            listBox.addView(Ui.divider(this));
        }
    }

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
