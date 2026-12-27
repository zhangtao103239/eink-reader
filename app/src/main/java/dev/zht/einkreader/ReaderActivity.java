package dev.zht.einkreader;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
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
    private SettingsPanel.Panel settingsPanel;
    private boolean reading = false;    // 听书进行中（锁定翻页）
    private boolean autoAdvance = false; // 读完一页自动翻页继续
    private LinearLayout ttsPanel;
    private TextView ttsMenuBtn;
    private boolean ttsPanelOpen = false;
    private TextView ttsStatus;
    private TextView ttsPauseBtn;
    private TextView ttsResumeBtn;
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
                if (ttsStatus != null) ttsStatus.setText("听书：本章读完");
                updateTtsButtons(TtsService.S_IDLE);
                return;
            }
            if (curChapter + 1 < chapters.size()) {
                openChapter(curChapter + 1, 0);
                startReadCurrentPage(true);
            } else {
                autoAdvance = false;
                if (ttsStatus != null) ttsStatus.setText("听书：全书已读完");
                updateTtsButtons(TtsService.S_IDLE);
                toast("全书读完了");
            }
        }
        @Override public void onError(final String msg) {
            if (ttsStatus != null) ttsStatus.setText("听书：失败（" + msg + "）");
            updateTtsButtons(TtsService.S_IDLE);
            reading = false;
            autoAdvance = false;
            toast("听书失败：" + msg);
        }
    };

    /** 根据朗读进度把界面翻到包含该全局偏移的那一页（不重新磁盘保存 offset 之外的举动）。 */
    private void syncPageToGlobalOffset(int g) {
        if (text == null || curLayout == null || chapters.isEmpty()) return;
        g = Math.max(0, Math.min(g, Math.max(0, text.length() - 1)));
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
        root.setBackgroundColor(Color.WHITE);

        pageView = new PageView(this);
        pageView.setListener(this);
        root.addView(pageView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        loading = Ui.text(this, "正在加载…", 18);
        loading.setGravity(Gravity.CENTER);
        loading.setBackgroundColor(Color.WHITE);
        loading.setClickable(true);
        root.addView(loading, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 底部工具栏（默认隐藏）
        toolbar = new LinearLayout(this);
        toolbar.setOrientation(LinearLayout.VERTICAL);
        toolbar.setBackgroundColor(Color.WHITE);
        toolbar.addView(Ui.divider(this));
        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        btns.addView(toolBtn("目录", new View.OnClickListener() {
            @Override public void onClick(View v) { showToc(); }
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
            @Override public void onClick(View v) { toggleTtsPanel(); }
        });
        btns.addView(ttsMenuBtn, Ui.weight1());
        btns.addView(toolBtn("书架", new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        }), Ui.weight1());
        toolbar.addView(btns);

        // 听书控件（第二行，默认隐藏，点"听书"按钮展开）
        ttsPanel = new LinearLayout(this);
        ttsPanel.setOrientation(LinearLayout.VERTICAL);
        ttsPanel.addView(Ui.divider(this));
        toolbar.addView(ttsPanel);
        ttsStatus = Ui.text(this, "听书：未开始", 13);
        ttsStatus.setPadding(Ui.dp(this, 10), Ui.dp(this, 2), Ui.dp(this, 10), Ui.dp(this, 2));
        ttsPanel.addView(ttsStatus);
        LinearLayout ttsBtns = new LinearLayout(this);
        ttsBtns.setOrientation(LinearLayout.HORIZONTAL);
        ttsBtns.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
        ttsBtns.addView(toolBtn("从本页播放", new View.OnClickListener() {
            @Override public void onClick(View v) { startReadCurrentPage(); }
        }), Ui.weight1());
        ttsPauseBtn = toolBtn("暂停", new View.OnClickListener() {
            @Override public void onClick(View v) { pauseReading(); }
        });
        ttsBtns.addView(ttsPauseBtn, Ui.weight1());
        ttsResumeBtn = toolBtn("继续", new View.OnClickListener() {
            @Override public void onClick(View v) { resumeReading(); }
        });
        ttsBtns.addView(ttsResumeBtn, Ui.weight1());
        ttsBtns.addView(toolBtn("停止", new View.OnClickListener() {
            @Override public void onClick(View v) { stopReading(); }
        }), Ui.weight1());
        ttsPanel.addView(ttsBtns);
        ttsPanel.setVisibility(View.GONE);
        updateTtsButtons(TtsService.S_IDLE);
        toolbar.setVisibility(View.GONE);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.BOTTOM;
        root.addView(toolbar, tlp);

        // 目录浮层
        tocOverlay = new LinearLayout(this);
        tocOverlay.setOrientation(LinearLayout.VERTICAL);
        tocOverlay.setBackgroundColor(Color.WHITE);
        tocOverlay.setClickable(true);
        LinearLayout theader = new LinearLayout(this);
        theader.setOrientation(LinearLayout.HORIZONTAL);
        theader.setGravity(Gravity.CENTER_VERTICAL);
        theader.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 6));
        TextView tt = Ui.text(this, "目录", 22);
        tt.setTypeface(Typeface.DEFAULT_BOLD);
        theader.addView(tt, Ui.weight1());
        theader.addView(Ui.btn(this, "关闭", new View.OnClickListener() {
            @Override public void onClick(View v) { hideOverlays(); }
        }));
        tocOverlay.addView(theader);
        tocOverlay.addView(Ui.divider(this));
        tocList = new ListView(this);
        tocList.setDivider(new ColorDrawable(Color.BLACK));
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

    void applyFullscreen() {
        View decor = getWindow().getDecorView();
        if (Prefs.fullscreen()) {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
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
        tp.setColor(Prefs.invert() ? Color.WHITE : Color.BLACK);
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
        fp.setColor(Prefs.invert() ? Color.WHITE : Color.BLACK);
        footerHeight = Math.round(fp.getTextSize() * 1.6f);
        pageView.setStyle(tp, fp, Prefs.invert(), marginLpx, marginRpx, marginTopPx, marginBottomPx, footerHeight);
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

    private void showToc() {
        toolbar.setVisibility(View.GONE);
        toolbarVisible = false;
        settingsPanel.view.setVisibility(View.GONE);
        List<String> titles = new ArrayList<>(chapters.size());
        for (int i = 0; i < chapters.size(); i++) titles.add((i + 1) + ". " + chapters.get(i).title);
        ArrayAdapter<String> ad = new ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, titles) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextColor(Color.BLACK);
                tv.setBackgroundColor(Color.WHITE);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
                tv.setPadding(Ui.dp(ReaderActivity.this, 16), Ui.dp(ReaderActivity.this, 12),
                        Ui.dp(ReaderActivity.this, 16), Ui.dp(ReaderActivity.this, 12));
                tv.setTypeface(position == curChapter ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                return tv;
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
        tocOverlay.setVisibility(View.VISIBLE);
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
        String apiKey = Prefs.ttsKey();
        if (!fromAuto && (apiKey == null || apiKey.trim().isEmpty())) {
            toast("请先在「设置」里填写听书 API Key");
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
        autoAdvance = true;
        reading = true;
        if (ttsStatus != null) ttsStatus.setText("听书：准备中…");
        Intent it = new Intent(this, TtsService.class);
        it.setAction(TtsService.ACTION_START);
        it.putExtra(TtsService.EXTRA_TEXT, rest);
        it.putExtra(TtsService.EXTRA_BASE, base);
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

    /** 点"听书"菜单按钮：展开/收起上方听书控件（不自动起播） */
    private void toggleTtsPanel() {
        if (!ttsPanelOpen) {
            ttsPanel.setVisibility(View.VISIBLE);
            ttsPanelOpen = true;
        } else {
            ttsPanel.setVisibility(View.GONE);
            ttsPanelOpen = false;
        }
        // 工具栏保持可见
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
        reading = false;
        Intent it = new Intent(this, TtsService.class).setAction(TtsService.ACTION_STOP);
        startService(it);
        BgmPlayer.pause();
        updateTtsButtons(TtsService.S_IDLE);
        if (ttsStatus != null) ttsStatus.setText("听书：已停止");
    }

    private void updateTtsButtons(int state) {
        if (ttsStatus != null) {
            if (state == TtsService.S_WORKING) ttsStatus.setText("听书：请求中…");
            else if (state == TtsService.S_SPEAKING) ttsStatus.setText("听书：朗读中（已锁定翻页）");
            else if (state == TtsService.S_PAUSED) ttsStatus.setText("听书：已暂停");
            else if (!ttsStatus.getText().toString().startsWith("听书：本页已读完")
                    && !ttsStatus.getText().toString().startsWith("听书：失败")) {
                ttsStatus.setText("听书：未开始");
            }
        }
        if (ttsPauseBtn != null) {
            boolean canPause = (state == TtsService.S_SPEAKING || state == TtsService.S_WORKING);
            ttsPauseBtn.setEnabled(canPause);
            ttsPauseBtn.setAlpha(canPause ? 1f : 0.4f);
        }
        if (ttsResumeBtn != null) {
            boolean canResume = (state == TtsService.S_PAUSED);
            ttsResumeBtn.setEnabled(canResume);
            ttsResumeBtn.setAlpha(canResume ? 1f : 0.4f);
        }
    }

    private void hideOverlays() {
        if (tocOverlay != null) tocOverlay.setVisibility(View.GONE);
        if (settingsPanel != null) settingsPanel.view.setVisibility(View.GONE);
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
        super.onPause();
    }

    @Override protected void onDestroy() {
        saveProgress();
        TtsService.setListener(null);
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        TtsService.setListener(ttsListener);
        if (TtsService.isRunning()) {
            reading = true;
            updateTtsButtons(TtsService.currentState());
            // 重新打开阅读页时，跳到服务当前朗读到的位置
            if (TtsService.reportedText != null && text != null) {
                int g = TtsService.reportedBase + Math.max(0, TtsService.reportedOffset());
                if (g >= 0 && g < text.length()) relayout(g);
            }
        }
    }

    private void toast(String s) {
        Toast.makeText(getApplicationContext(), s, Toast.LENGTH_SHORT).show();
    }
}
