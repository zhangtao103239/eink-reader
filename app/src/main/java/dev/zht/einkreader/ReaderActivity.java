package dev.zht.einkreader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextPaint;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 阅读页：分页渲染、点击/音量键翻页、目录、设置、进度保存 */
public final class ReaderActivity extends Activity implements PageView.Listener {
    private static final int REQ_FONT = 3001;

    private String path;
    private String text;
    private List<ChapterSplitter.Chapter> chapters = new ArrayList<>();
    private int curChapter = 0;
    private int curPage = 0;
    private Paginator.PageLayout curLayout;
    private TextPaint tp;
    private Paint fp;
    private int marginLpx = 12;
    private int marginRpx = 12;
    private int marginTopPx = 12;
    private int marginBottomPx = 4;
    private int footerHeight = 40;
    private int lastW, lastH;
    private int pendingOffset = 0;

    private FrameLayout root;
    private PageView pageView;
    private TextView loading;
    private LinearLayout toolbar;
    private boolean toolbarVisible = false;
    private LinearLayout tocOverlay;
    private ListView tocList;
    private TextView panelTitle;
    private TextView tabToc, tabBookmarks, tabSearch;
    private LinearLayout searchRow;
    private EditText searchInput;
    private LinearLayout bookmarkBar;
    private int panelTab = 0;
    private static final int TAB_TOC = 0, TAB_BOOKMARK = 1, TAB_SEARCH = 2;
    private SettingsPanel.Panel settingsPanel;
    private boolean reading = false;    // 听书进行中（锁定翻页）
    private boolean autoAdvance = false; // 读完一页自动翻页继续
    private int ttsChapter = -1;         // 当前提交给 TTS 的章号（章末进度不会污染这个值）
    private TextView ttsMenuBtn;
    private long lastVolumeDownTime = 0L;
    private static final long VOLUME_DEBOUNCE_MS = 350L;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final TtsService.Listener ttsListener = new TtsService.Listener() {
        @Override public void onState(int state) {
            if (state == TtsService.S_IDLE) reading = false;
            else reading = true;
            updateTtsButtons(state);
        }
        @Override public void onProgress(int localOffset) {
            syncPageToGlobalOffset(TtsService.reportedBase + localOffset);
        }
        @Override public void onAllDone() {
            // 本章读完 → 自动续下一章（只有用户手动停止才会中断）
            if (!autoAdvance) {
                updateTtsButtons(TtsService.S_IDLE);
                return;
            }
            // 注意：章末进度偏移 == 下一章 start，syncPageToGlobalOffset 可能已把 curChapter 推到下一章；
            // 要用提交 TTS 时的 ttsChapter 来续，否则会跳章/误判读到末尾而停止。
            int cur = ttsChapter >= 0 ? ttsChapter : curChapter;
            int next = cur + 1;
            if (next < chapters.size()) {
                ttsChapter = next;
                openChapter(next, 0);
                startReadCurrentPage(true);
            } else {
                autoAdvance = false;
                ttsChapter = -1;
                updateTtsButtons(TtsService.S_IDLE);
                toast("全书读完了");
            }
        }
        @Override public void onError(final String msg) {
            updateTtsButtons(TtsService.S_IDLE);
            reading = false;
            autoAdvance = false;
            ttsChapter = -1;
            toast("听书失败：" + msg);
        }
    };

    /** 根据朗读进度把界面翻到包含该全局偏移的那一页（不重新磁盘保存 offset 之外的举动）。 */
    private void syncPageToGlobalOffset(int g) {
        if (text == null || curLayout == null || chapters.isEmpty()) return;
        g = Math.max(0, Math.min(g, Math.max(0, text.length() - 1)));
        // 章末边界偏移会等于下一章 start，钳在提交章内，避免界面提前跳章
        if (ttsChapter >= 0 && ttsChapter < chapters.size()) {
            int chEnd = chapters.get(ttsChapter).end;
            if (g >= chEnd) g = Math.max(chapters.get(ttsChapter).start, chEnd - 1);
        }
        int ci = chapterIndexFor(g);
        if (ci != curChapter) {
            // 跨页/跨章：定位到该章内对应页
            openChapter(ci, -2);   // -2 = 按 offset 定位（见 openChapter 处理）
            if (curLayout != null) {
                int local = g - chapters.get(curChapter).start;
                curPage = Paginator.pageForOffset(curLayout, local);
            }
        } else {
            int local = g - chapters.get(curChapter).start;
            curPage = Paginator.pageForOffset(curLayout, local);
        }
        updatePage();
        saveProgress();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Prefs.init(this);
        ShelfStore.init(this);
        Ui.refreshTheme(this);
        path = getIntent() == null ? null : getIntent().getStringExtra("path");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        buildUi();
        applyFullscreen();
        TtsService.setListener(ttsListener);
        load();
    }

    // ---------------- UI 构建 ----------------

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.WHITE);

        pageView = new PageView(this);
        pageView.setListener(this);
        root.addView(pageView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        loading = Ui.text(this, "正在加载…", 18);
        loading.setGravity(Gravity.CENTER);
        loading.setBackgroundColor(Ui.WHITE);
        loading.setClickable(true);
        root.addView(loading, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 底部工具栏（默认隐藏）
        toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.VERTICAL);
        toolbar.setBackgroundColor(Ui.WHITE);
        toolbar.addView(Ui.divider(this));
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        btns.addView(toolBtn("目录", new View.OnClickListener() {
            @Override public void onClick(View v) { showPanel(TAB_TOC); }
        }), Ui.weight1());
        btns.addView(toolBtn("书签", new View.OnClickListener() {
            @Override public void onClick(View v) { toggleBookmarkHere(); }
        }), Ui.weight1());
        btns.addView(toolBtn("上章", new View.OnClickListener() {
            @Override public void onClick(View v) { openChapter(curChapter - 1, 0); }
        }), Ui.weight1());
        btns.addView(toolBtn("下章", new View.OnClickListener() {
            @Override public void onClick(View v) { openChapter(curChapter + 1, 0); }
        }), Ui.weight1());
        btns.addView(toolBtn("设置", new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        }), Ui.weight1());
        ttsMenuBtn = toolBtn("听书", new View.OnClickListener() {
            @Override public void onClick(View v) { onTtsButton(); }
        });
        btns.addView(ttsMenuBtn, Ui.weight1());
        btns.addView(toolBtn("书架", new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        }), Ui.weight1());
        toolbar.addView(btns);

        // 听书按钮 = 第一行工具栏里的「听书」：未播放时显示「听书」，播放/暂停中显示「停止」
        updateTtsButtons(TtsService.S_IDLE);
        toolbar.setVisibility(View.GONE);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.BOTTOM;
        root.addView(toolbar, tlp);

        // 目录 / 书签 / 搜索 浮层
        tocOverlay = new LinearLayout(this);
        tocOverlay.setOrientation(LinearLayout.VERTICAL);
        tocOverlay.setBackgroundColor(Ui.WHITE);
        tocOverlay.setClickable(true);
        LinearLayout theader = new LinearLayout(this);
        theader.setOrientation(LinearLayout.HORIZONTAL);
        theader.setGravity(Gravity.CENTER_VERTICAL);
        theader.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 6));
        panelTitle = Ui.text(this, "目录", 22);
        panelTitle.setTypeface(Typeface.DEFAULT_BOLD);
        theader.addView(panelTitle, Ui.weight1());
        theader.addView(Ui.btn(this, "关闭", new View.OnClickListener() {
            @Override public void onClick(View v) { hideOverlays(); }
        }));
        tocOverlay.addView(theader);
        tocOverlay.addView(Ui.divider(this));

        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        tabToc = tabBtn("目录", TAB_TOC);
        tabBookmarks = tabBtn("书签", TAB_BOOKMARK);
        tabSearch = tabBtn("搜索", TAB_SEARCH);
        tabRow.addView(tabToc, tabLp(0));
        tabRow.addView(tabBookmarks, tabLp(1));
        tabRow.addView(tabSearch, tabLp(2));
        tocOverlay.addView(tabRow);
        tocOverlay.addView(Ui.divider(this));

        // 书签工具行（仅书签页显示）
        bookmarkBar = new LinearLayout(this);
        bookmarkBar.setOrientation(LinearLayout.HORIZONTAL);
        bookmarkBar.setGravity(Gravity.CENTER_VERTICAL);
        bookmarkBar.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        TextView bmHint = Ui.text(this, "长按列表项可删除书签", 13);
        bookmarkBar.addView(bmHint, Ui.weight1());
        bookmarkBar.addView(Ui.btn(this, "＋ 当前页", new View.OnClickListener() {
            @Override public void onClick(View v) {
                addBookmarkAtCurrent();
                fillPanel();
            }
        }));
        bookmarkBar.setVisibility(View.GONE);
        tocOverlay.addView(bookmarkBar);
        tocOverlay.addView(Ui.divider(this));

        // 搜索输入行（仅搜索页显示）
        searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        searchInput = new EditText(this);
        searchInput.setSingleLine(true);
        searchInput.setHint("输入关键词");
        searchInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        searchInput.setTextColor(Ui.BLACK);
        searchInput.setHintTextColor(Color.DKGRAY);
        searchInput.setBackgroundColor(Ui.WHITE);
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        searchInput.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        searchRow.addView(searchInput, Ui.weight1());
        searchInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                runSearch();
                return true;
            }
        });
        searchRow.addView(Ui.btn(this, "搜索", new View.OnClickListener() {
            @Override public void onClick(View v) { runSearch(); }
        }));
        searchRow.setVisibility(View.GONE);
        tocOverlay.addView(searchRow);
        tocOverlay.addView(Ui.divider(this));

        tocList = new ListView(this);
        tocList.setDivider(new ColorDrawable(Ui.BLACK));
        tocList.setDividerHeight(Math.max(1, Ui.dp(this, 1)));
        tocList.setOverScrollMode(View.OVER_SCROLL_NEVER);
        tocList.setVerticalScrollBarEnabled(false);
        tocList.setSelector(new ColorDrawable(Color.TRANSPARENT));
        tocOverlay.addView(tocList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        tocOverlay.setVisibility(View.GONE);
        root.addView(tocOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 设置浮层
        settingsPanel = SettingsPanel.create(this, new SettingsPanel.Callback() {
            @Override public void changed() {
                if (text != null && curLayout != null) relayout(currentGlobalOffset());
                else applyStyle();
            }
            @Override public void pickFont() { pickFontFile(); }
        });
        settingsPanel.view.setVisibility(View.GONE);
        root.addView(settingsPanel.view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private TextView toolBtn(String s, View.OnClickListener l) {
        TextView t = Ui.btn(this, s, l);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setPadding(Ui.dp(this, 2), Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 8));
        return t;
    }

    // ---------------- 加载书籍 ----------------

    private void load() {
        if (path == null) {
            showError("缺少文件路径");
            return;
        }
        final File f = new File(path);
        if (!f.isFile()) {
            showError("文件不存在：\n" + path);
            return;
        }
        loading.setVisibility(View.VISIBLE);
        loading.setText("正在加载…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final String t;
                    final List<ChapterSplitter.Chapter> chs;
                    if (path.toLowerCase(Locale.ROOT).endsWith(".epub")) {
                        EpubLoader.Content c = EpubLoader.load(f);
                        t = c.text;
                        chs = c.chapters;
                    } else {
                        t = TextLoader.load(f);
                        chs = ChapterSplitter.split(t);
                    }
                    main.post(new Runnable() {
                        @Override public void run() { onLoaded(t, chs); }
                    });
                } catch (final Throwable e) {
                    final String m = (e.getMessage() == null || e.getMessage().isEmpty())
                            ? e.getClass().getSimpleName() : e.getMessage();
                    main.post(new Runnable() {
                        @Override public void run() { showError("加载失败：" + m); }
                    });
                }
            }
        }, "load").start();
    }

    /** 改了阅读背景色后重建界面（保证工具栏/浮层配色一起换） */
    void reapplyTheme() {
        Ui.refreshTheme(this);
        int keep = curLayout == null ? pendingOffset : currentGlobalOffset();
        pendingOffset = keep;
        recreate();
    }

    void applyFullscreen() {
        View decor = getWindow().getDecorView();
        if (!Prefs.fullscreen()) { decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE); return; }
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            // Android 11+：全面屏沉浸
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

    private void showError(String msg) {
        loading.setVisibility(View.VISIBLE);
        loading.setText(msg + "\n\n按返回键退出");
        pageView.setVisibility(View.GONE);
    }

    private void onLoaded(String t, List<ChapterSplitter.Chapter> chs) {
        if (isFinishing() || isDestroyed()) return;
        text = t;
        chapters = chs;
        loading.setVisibility(View.GONE);
        pageView.setVisibility(View.VISIBLE);
        Book book = ShelfStore.find(path);
        int offset = book == null ? 0 : Math.max(0, Math.min(book.offset, text.length()));
        pendingOffset = offset;
        applyStyle();
        if (pageView.getWidth() > 0 && pageView.getHeight() > 0) {
            relayout(offset);
        }
        ShelfStore.updateProgress(this, path, offset, text.length(), System.currentTimeMillis());
    }

    // ---------------- 排版 ----------------

    private void applyStyle() {
        int w = pageView.getWidth() > 0 ? pageView.getWidth() : getResources().getDisplayMetrics().widthPixels;
        int h = pageView.getHeight() > 0 ? pageView.getHeight() : getResources().getDisplayMetrics().heightPixels;
        lastW = w;
        lastH = h;
        marginLpx = Math.max(0, Ui.dp(this, Prefs.marginLeftDp()));
        marginRpx = Math.max(0, Ui.dp(this, Prefs.marginRightDp()));
        marginTopPx = Math.max(0, Ui.dp(this, Prefs.marginTopDp()));
        marginBottomPx = Ui.dp(this, Prefs.marginBottomDp()); // 允许负值
        tp = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        tp.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, Prefs.fontSize(), getResources().getDisplayMetrics()));
        tp.setTypeface(Fonts.typeface(this, Prefs.fontKey()));
        tp.setColor(Theme.ink());
        int weight = Math.max(0, Math.min(100, Prefs.weight()));
        if (weight > 0) {
            // 用填充+描边连续控制粗细：0→常规，100→描边 5% 字号（外扩约 2.5%）
            tp.setStyle(Paint.Style.FILL_AND_STROKE);
            tp.setStrokeWidth(tp.getTextSize() * 0.05f * weight / 100f);
            tp.setStrokeJoin(Paint.Join.ROUND);
            tp.setStrokeCap(Paint.Cap.ROUND);
        } else {
            tp.setStyle(Paint.Style.FILL);
            tp.setStrokeWidth(0f);
        }
        fp = new Paint(Paint.ANTI_ALIAS_FLAG);
        fp.setTextSize(Math.max(Ui.dp(this, 10), tp.getTextSize() * 0.5f));
        fp.setTypeface(Typeface.DEFAULT);
        fp.setColor(Theme.ink());
        footerHeight = Math.round(fp.getTextSize() * 1.6f);
        pageView.setStyle(tp, fp, false, marginLpx, marginRpx, marginTopPx, marginBottomPx, footerHeight);
        applyKeepOn();
    }

    private void applyKeepOn() {
        if (Prefs.keepOn()) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void relayout(int offset) {
        if (text == null || chapters.isEmpty()) return;
        int w = pageView.getWidth(), h = pageView.getHeight();
        if (w <= 0 || h <= 0) { pendingOffset = offset; applyStyle(); return; }
        lastW = w;
        lastH = h;
        applyStyle();
        int contentW = Math.max(60, w - marginLpx - marginRpx);
        int contentTop = Math.max(0, marginTopPx);
        int contentBottom = Math.min(h, h - marginBottomPx - footerHeight);
        int contentH = contentBottom - contentTop;
        if (contentW <= 0 || contentH <= 0) return;
        int ci = chapterIndexFor(offset);
        ChapterSplitter.Chapter ch = chapters.get(ci);
        String raw = text.substring(ch.start, ch.end);
        Paginator.PageLayout pl = Paginator.build(raw, tp, contentW, contentH, Prefs.indent(), Prefs.lineSpacing());
        curChapter = ci;
        curLayout = pl;
        int local = Math.max(0, Math.min(offset - ch.start, ch.end - ch.start));
        curPage = Paginator.pageForOffset(pl, local);
        updatePage();
        saveProgress();
    }

    private void openChapter(int idx, int desiredPage) {
        if (text == null || chapters.isEmpty()) return;
        if (idx < 0 || idx >= chapters.size()) {
            toast(idx < 0 ? "已经是第一页" : "已经是最后一页");
            return;
        }
        int w = lastW > 0 ? lastW : pageView.getWidth();
        int h = lastH > 0 ? lastH : pageView.getHeight();
        int contentW = Math.max(60, w - marginLpx - marginRpx);
        int contentTop = Math.max(0, marginTopPx);
        int contentBottom = Math.min(h, h - marginBottomPx - footerHeight);
        int contentH = contentBottom - contentTop;
        if (contentW <= 0 || contentH <= 0) return;
        ChapterSplitter.Chapter ch = chapters.get(idx);
        String raw = text.substring(ch.start, ch.end);
        Paginator.PageLayout pl = Paginator.build(raw, tp, contentW, contentH, Prefs.indent(), Prefs.lineSpacing());
        curChapter = idx;
        curLayout = pl;
        curPage = desiredPage == -2 ? 0
                : desiredPage < 0 ? pl.pageCount - 1 : Math.min(Math.max(0, desiredPage), pl.pageCount - 1);
        updatePage();
        saveProgress();
    }

    // ---------------- 翻页 ----------------

    @Override public void onNext() {
        if (curLayout == null) return;
        if (reading && !TtsService.isPaused()) { toast("听书中，请先停止播放再翻页"); return; }
        if (curPage + 1 < curLayout.pageCount) {
            curPage++;
            updatePage();
            saveProgress();
        } else if (curChapter + 1 < chapters.size()) {
            openChapter(curChapter + 1, 0);
        } else {
            toast("已经是最后一页");
        }
    }

    @Override public void onPrev() {
        if (curLayout == null) return;
        if (reading && !TtsService.isPaused()) { toast("听书中，请先停止播放再翻页"); return; }
        if (curPage > 0) {
            curPage--;
            updatePage();
            saveProgress();
        } else if (curChapter > 0) {
            openChapter(curChapter - 1, -1);
        } else {
            toast("已经是第一页");
        }
    }

    @Override public void onMenu() {
        if (tocOverlay.getVisibility() == View.VISIBLE || settingsPanel.view.getVisibility() == View.VISIBLE) {
            hideOverlays();
            return;
        }
        toolbarVisible = !toolbarVisible;
        toolbar.setVisibility(toolbarVisible ? View.VISIBLE : View.GONE);
    }

    @Override public void onResize() {
        if (text == null) return;
        int g = curLayout == null ? pendingOffset : currentGlobalOffset();
        relayout(g);
    }

    // ---------------- 状态与进度 ----------------

    private int chapterIndexFor(int offset) {
        int lo = 0, hi = chapters.size() - 1, ans = 0;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (chapters.get(mid).start <= offset) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }

    private int currentGlobalOffset() {
        if (curLayout == null || chapters.isEmpty() || text == null) return pendingOffset;
        int chStart = chapters.get(curChapter).start;
        int local = Paginator.startOffsetOfPage(curLayout, curPage);
        int g = chStart + local;
        return Math.max(0, Math.min(g, text.length()));
    }

    private void updatePage() {
        if (curLayout == null || chapters.isEmpty() || text == null) return;
        int g = currentGlobalOffset();
        int pct = text.isEmpty() ? 0 : (int) ((long) g * 100 / text.length());
        if (pct > 100) pct = 100;
        String right = (curPage + 1) + "/" + curLayout.pageCount + "  " + pct + "%";
        pageView.setContent(curLayout, curPage, chapters.get(curChapter).title, right);
    }

    private void saveProgress() {
        if (text == null || curLayout == null) return;
        ShelfStore.updateProgress(this, path, currentGlobalOffset(), text.length(), System.currentTimeMillis());
    }

    // ---------------- 目录 / 设置 / 字体 ----------------

    private LinearLayout.LayoutParams tabLp(int idx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        int g = Ui.dp(this, 8);
        lp.setMargins(idx == 0 ? 0 : g / 2, 0, idx == 2 ? 0 : g / 2, 0);
        return lp;
    }

    private TextView tabBtn(String label, final int tab) {
        TextView t = Ui.btn(this, label, new View.OnClickListener() {
            @Override public void onClick(View v) { showPanel(tab); }
        });
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        return t;
    }

    /** 打开浮层并切到指定页签：0 目录 / 1 书签 / 2 搜索 */
    private void showPanel(int tab) {
        if (text == null) return;
        panelTab = tab;
        toolbar.setVisibility(View.GONE);
        toolbarVisible = false;
        settingsPanel.view.setVisibility(View.GONE);
        tabToc.setSelected(tab == TAB_TOC);
        tabBookmarks.setSelected(tab == TAB_BOOKMARK);
        tabSearch.setSelected(tab == TAB_SEARCH);
        searchRow.setVisibility(tab == TAB_SEARCH ? View.VISIBLE : View.GONE);
        bookmarkBar.setVisibility(tab == TAB_BOOKMARK ? View.VISIBLE : View.GONE);
        if (tab == TAB_TOC) panelTitle.setText("目录");
        else if (tab == TAB_BOOKMARK) panelTitle.setText("书签");
        else panelTitle.setText("搜索");
        fillPanel();
        tocOverlay.setVisibility(View.VISIBLE);
        if (tab == TAB_SEARCH) {
            searchInput.requestFocus();
            searchInput.post(new Runnable() {
                @Override public void run() {
                    android.view.inputmethod.InputMethodManager imm =
                            (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showSoftInput(searchInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                }
            });
        }
    }

    private void fillPanel() {
        if (panelTab == TAB_TOC) fillToc();
        else if (panelTab == TAB_BOOKMARK) fillBookmarks();
        else fillSearchResults();
    }

    private TextView plainRow(String s, int sp, boolean bold) {
        TextView tv = Ui.text(this, s, sp);
        tv.setTextColor(Ui.BLACK);
        tv.setBackgroundColor(Ui.WHITE);
        tv.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private void fillToc() {
        List<String> titles = new ArrayList<>(chapters.size());
        for (int i = 0; i < chapters.size(); i++) titles.add((i + 1) + ". " + chapters.get(i).title);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, titles) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                return plainRow(getItem(position), 16, position == curChapter);
            }
        };
        tocList.setAdapter(ad);
        tocList.post(new Runnable() {
            @Override public void run() { tocList.setSelection(Math.max(0, curChapter - 2)); }
        });
        tocList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                hideOverlays();
                openChapter(position, 0);
            }
        });
        tocList.setOnItemLongClickListener(null);
    }

    // ---------------- 书签 ----------------

    private void toggleBookmarkHere() {
        if (text == null || curLayout == null) return;
        int off = currentGlobalOffset();
        if (ShelfStore.addBookmark(this, path, off)) toast("已加书签");
        else toast("当前位置已有书签");
    }

    private void addBookmarkAtCurrent() {
        if (text == null || curLayout == null) return;
        int off = currentGlobalOffset();
        if (ShelfStore.addBookmark(this, path, off)) toast("已加书签");
        else toast("当前位置已有书签");
    }

    private void fillBookmarks() {
        final List<Integer> marks = ShelfStore.bookmarks(path);
        final List<String> labels = new ArrayList<>();
        final List<Integer> offsets = new ArrayList<>();
        for (int i = 0; i < marks.size(); i++) {
            int off = Math.max(0, Math.min(marks.get(i), Math.max(0, text.length() - 1)));
            int ci = chapterIndexFor(off);
            int local = off - chapters.get(ci).start;
            String snippet = chapterSnippet(ci, local);
            String title = (i + 1) + ". " + chapters.get(ci).title
                    + (snippet.isEmpty() ? "" : "\n" + snippet);
            labels.add(title);
            offsets.add(marks.get(i));
        }
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                return plainRow(getItem(position), 15, false);
            }
        };
        tocList.setAdapter(ad);
        tocList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                int off = offsets.get(position);
                hideOverlays();
                jumpToOffset(off);
            }
        });
        tocList.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            @Override public boolean onItemLongClick(android.widget.AdapterView<?> parent, View view, final int position, long id) {
                new AlertDialog.Builder(ReaderActivity.this)
                        .setTitle("删除书签")
                        .setMessage("删除第 " + (position + 1) + " 个书签？")
                        .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                ShelfStore.removeBookmark(ReaderActivity.this, path, offsets.get(position));
                                fillBookmarks();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
                return true;
            }
        });
        if (marks.isEmpty()) {
            tocList.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1,
                    new String[]{"暂无书签，点「＋ 当前页」或工具栏「书签」添加"}) {
                @Override public View getView(int position, View convertView, ViewGroup parent) {
                    return plainRow(getItem(position), 15, false);
                }
            });
        }
    }

    /** 书签列表里显示当前位置附近的原文片段 */
    private String chapterSnippet(int chapterIdx, int localOffset) {
        if (text == null || chapterIdx < 0 || chapterIdx >= chapters.size()) return "";
        ChapterSplitter.Chapter ch = chapters.get(chapterIdx);
        int start = ch.start + Math.max(0, Math.min(localOffset, ch.end - ch.start));
        if (start >= ch.end) start = Math.max(ch.start, ch.end - 1);
        int from = Math.max(ch.start, start);
        int to = Math.min(ch.end, from + 40);
        String s = text.substring(from, to).replace('\n', ' ').trim();
        if (from + 40 < ch.end) s = s + "…";
        return s;
    }

    private void jumpToOffset(int offset) {
        if (text == null || chapters.isEmpty()) return;
        int off = Math.max(0, Math.min(offset, Math.max(0, text.length() - 1)));
        relayout(off);
    }

    // ---------------- 搜索 ----------------

    private void runSearch() {
        if (text == null) return;
        panelTab = TAB_SEARCH;
        fillSearchResults();
    }

    private void fillSearchResults() {
        final String q = searchInput.getText().toString().trim();
        final List<Integer> hits = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        if (q.isEmpty()) {
            labels.add("输入关键词后点「搜索」");
        } else {
            String lowerText = text.toLowerCase(Locale.ROOT);
            String lowerQ = q.toLowerCase(Locale.ROOT);
            int from = 0, count = 0;
            while (count < 300) {
                int idx = lowerText.indexOf(lowerQ, from);
                if (idx < 0) break;
                hits.add(idx);
                String ctx = contextOf(idx, q.length());
                String chTitle = chapters.get(chapterIndexFor(idx)).title;
                labels.add(chTitle + "\n" + ctx);
                from = idx + Math.max(1, q.length());
                count++;
            }
            if (hits.isEmpty()) labels.add("没有找到「" + q + "」");
            else if (hits.size() >= 300) labels.add("… 结果较多，仅显示前 300 条（可尝试更长的关键词）");
        }
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, labels) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                return plainRow(getItem(position), 15, false);
            }
        };
        tocList.setAdapter(ad);
        tocList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                if (position < hits.size()) {
                    hideOverlays();
                    jumpToOffset(hits.get(position));
                }
            }
        });
        tocList.setOnItemLongClickListener(null);
        tocList.post(new Runnable() {
            @Override public void run() { tocList.setSelection(0); }
        });
    }

    /** 结果摘要：命中处前后各取若干字。用原始文本、保留匹配大小写 */
    private String contextOf(int idx, int qlen) {
        int from = Math.max(0, idx - 16);
        int to = Math.min(text.length(), idx + qlen + 16);
        String s = text.substring(from, to).replace('\n', ' ').trim();
        if (from > 0) s = "…" + s;
        if (to < text.length()) s = s + "…";
        return s;
    }

    private void showSettings() {
        toolbar.setVisibility(View.GONE);
        toolbarVisible = false;
        tocOverlay.setVisibility(View.GONE);
        settingsPanel.refreshFont(this);
        settingsPanel.refreshTtsKey();
        settingsPanel.hidePicker();
        settingsPanel.view.setVisibility(View.VISIBLE);
        settingsPanel.view.bringToFront();
    }

    // ---------------- 听书 ----------------

    /** fromAuto=true 表示自动翻页续播，不重新检查 Key */
    private void startReadCurrentPage() { startReadCurrentPage(false); }

    private void startReadCurrentPage(boolean fromAuto) {
        if (text == null || curLayout == null || chapters.isEmpty()) return;
        int prov = Prefs.ttsProvider();
        boolean needMimo = prov == Prefs.TTS_MIMO || prov == Prefs.TTS_HYBRID;
        boolean needDs = prov == Prefs.TTS_DEEPSEEK || prov == Prefs.TTS_HYBRID;
        boolean missingMimo = needMimo && (Prefs.ttsKey() == null || Prefs.ttsKey().trim().isEmpty());
        boolean missingDs = needDs && (Prefs.ttsKeyDeepSeek() == null || Prefs.ttsKeyDeepSeek().trim().isEmpty());
        if (!fromAuto && (missingMimo || missingDs)) {
            toast(missingDs && missingMimo ? "请先在「设置」里填写听书 API Key（MiMo 和 DeepSeek）"
                    : missingDs ? "请先在「设置」里填写 DeepSeek TTS API Key"
                    : "请先在「设置」里填写听书 API Key");
            showSettings();
            return;
        }
        // 整章作为一个任务提交：句/段不跨页切割，自动翻页只看进度
        ChapterSplitter.Chapter ch = chapters.get(curChapter);
        int chStart = ch.start;
        int chEnd = ch.end;
        // 起始位置：本页第一个完整句子/段落的开头
        int[] rg = Paginator.pageRange(curLayout, curPage);
        int pStart = Math.max(chStart, Math.min(chStart + rg[0], chEnd));
        String head = trimToSentenceStart(text.substring(pStart, Math.min(chEnd, pStart + 400)));
        int base = pStart + Math.max(0, text.substring(pStart, Math.min(chEnd, pStart + 400)).indexOf(head));
        if (head.trim().isEmpty()) {
            toast("本章没有可朗读的文字");
            return;
        }
        String rest = text.substring(Math.min(base, chEnd), chEnd);
        ttsChapter = curChapter;
        autoAdvance = true;
        reading = true;
        Prefs.setTtsActive(true);
        Prefs.setTtsResumePath(path);
        Prefs.setTtsResume(base);
        if (!fromAuto && android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // 没有通知权限：前台服务的通知不显示，锁屏/后台时通知栏的暂停/停止按钮会看不到
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 2001);
        }
        Intent it = new Intent(this, TtsService.class);
        it.setAction(TtsService.ACTION_START);
        it.putExtra(TtsService.EXTRA_TEXT, rest);
        it.putExtra(TtsService.EXTRA_BASE, base);
        it.putExtra(TtsService.EXTRA_PATH, path);
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(it);
        else startService(it);
        updateTtsButtons(TtsService.S_WORKING);
    }

    /** 去掉开头残缺的句子/段落，从句号、问号等句末标点后开始 */
    private static String trimToSentenceStart(String s) {
        if (s == null) return "";
        String t = s.replace("\r", "").trim();
        if (t.isEmpty()) return t;
        // 如果开头就是完整句子的起点（前面没有残缺），直接返回
        String ends = "。！？!?…\n\u3000";
        // 跳过开头空白/缩进
        int i = 0;
        while (i < t.length() && (t.charAt(i) == ' ' || t.charAt(i) == '\n' || t.charAt(i) == '\u3000')) i++;
        // 若本页文字是上一页的延续（页首即句子中段），找到第一个句末标点后开始
        int cut = -1;
        for (int k = i; k < t.length() && k < 200; k++) {
            char ch = t.charAt(k);
            if (ends.indexOf(ch) >= 0 || ch == '"' || ch == '”') {
                // 标点 + 可选引号后的位置
                int j = k + 1;
                while (j < t.length() && (t.charAt(j) == '"' || t.charAt(j) == '”' || t.charAt(j) == ' ')) j++;
                if (j < t.length()) { cut = j; break; }
            }
        }
        if (cut > 0) {
            // 只有当页首不是段落起始（没有换行/全角空格前缀）时才截
            boolean startsClean = i == 0 || t.charAt(i - 1) == '\n' || t.charAt(i - 1) == '\u3000';
            if (!startsClean) return t.substring(cut).trim();
        }
        return t;
    }

    /** 听书按钮：未开播→从本页播放；播放/暂停中→停止（暂停/继续在通知栏操作） */
    private void onTtsButton() {
        int st = TtsService.currentState();
        if (st == TtsService.S_WORKING || st == TtsService.S_SPEAKING || st == TtsService.S_PAUSED) {
            stopReading();
        } else {
            startReadCurrentPage();
        }
    }

    private void pauseReading() {
        if (TtsService.isRunning() && !TtsService.isPaused()) {
            Intent it = new Intent(this, TtsService.class).setAction(TtsService.ACTION_PAUSE);
            startService(it);
        }
    }

    private void resumeReading() {
        if (TtsService.isPaused()) {
            Intent it = new Intent(this, TtsService.class).setAction(TtsService.ACTION_RESUME);
            startService(it);
        }
    }

    private void stopReading() {
        autoAdvance = false;
        ttsChapter = -1;
        reading = false;
        Prefs.setTtsActive(false);
        Intent it = new Intent(this, TtsService.class).setAction(TtsService.ACTION_STOP);
        startService(it);
        BgmPlayer.pause();
        updateTtsButtons(TtsService.S_IDLE);
    }

    private void updateTtsButtons(int state) {
        if (ttsMenuBtn == null) return;
        if (state == TtsService.S_SPEAKING || state == TtsService.S_WORKING || state == TtsService.S_PAUSED) {
            ttsMenuBtn.setText("停止");
        } else {
            ttsMenuBtn.setText("听书");
        }
    }

    private void hideOverlays() {
        hideIme();
        if (tocOverlay != null) tocOverlay.setVisibility(View.GONE);
        if (settingsPanel != null) settingsPanel.view.setVisibility(View.GONE);
    }

    private void hideIme() {
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && searchInput != null) imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
    }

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
        if (req == REQ_FONT && res == RESULT_OK && data != null && data.getData() != null) {
            final Uri uri = data.getData();
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        final String p = Fonts.importFont(ReaderActivity.this, uri);
                        main.post(new Runnable() {
                            @Override public void run() {
                                Prefs.setFontKey(p);
                                settingsPanel.refreshFont(ReaderActivity.this);
                                settingsPanel.onFontImported();
                                if (text != null && curLayout != null) relayout(currentGlobalOffset());
                                else applyStyle();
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

    // ---------------- 按键 / 生命周期 ----------------

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            onMenu();
            return true;
        }
        // 音量键：不受“左右都下一页”等特殊设置影响，且防误触（极短时间多次只翻一次）
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.getRepeatCount() > 0) return true;
            long now = System.currentTimeMillis();
            if (now - lastVolumeDownTime < VOLUME_DEBOUNCE_MS) return true;
            lastVolumeDownTime = now;
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) onNext();
            else onPrev();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_PAGE_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_SPACE) {
            onNext();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            onPrev();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            onMenu();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean onKeyUp(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_ENTER:
                return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    @Override public void onBackPressed() {
        // 返回键逐级退出浮层/工具栏，最后回到书架，不直接退出 App
        if (settingsPanel != null && settingsPanel.isPickerVisible()) {
            settingsPanel.hidePicker();
            return;
        }
        if (tocOverlay != null && tocOverlay.getVisibility() == View.VISIBLE) {
            hideIme();
            tocOverlay.setVisibility(View.GONE);
            return;
        }
        if (settingsPanel != null && settingsPanel.view.getVisibility() == View.VISIBLE) {
            settingsPanel.view.setVisibility(View.GONE);
            return;
        }
        if (toolbarVisible) {
            toolbarVisible = false;
            toolbar.setVisibility(View.GONE);
            return;
        }
        finish();
    }

    @Override public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }

    @Override protected void onPause() {
        saveProgress();
        SyncStore.export(getApplicationContext());
        super.onPause();
    }

    @Override protected void onDestroy() {
        saveProgress();
        TtsService.setListener(null);
        SyncStore.export(getApplicationContext());
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        TtsService.setListener(ttsListener);
        if (TtsService.isRunning()) {
            reading = true;
            autoAdvance = true;
            updateTtsButtons(TtsService.currentState());
            // 只有在"正在朗读"时才跳回 TTS 位置；已暂停时不要强行跳页
            // （否则用户在暂停期间翻到别处，锁屏/解锁会被拉回暂停时的旧位置）
            int st = TtsService.currentState();
            if ((st == TtsService.S_SPEAKING || st == TtsService.S_WORKING)
                    && TtsService.reportedText != null && text != null) {
                int g = TtsService.reportedBase + Math.max(0, TtsService.reportedOffset());
                if (g >= 0 && g < text.length()) relayout(g);
            }
        }
    }

    private void toast(String s) {
        Toast.makeText(getApplicationContext(), s, Toast.LENGTH_SHORT).show();
    }
}
