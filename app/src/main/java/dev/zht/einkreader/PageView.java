package dev.zht.einkreader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

/** 纯 Canvas 绘制的阅读页：无动画，整页重绘 */
final class PageView extends View {
    interface Listener {
        void onPrev();
        void onNext();
        void onMenu();
        void onResize();
    }

    private Listener listener;
    private Paginator.PageLayout layout;
    private int page;
    private boolean invert;
    private int swipeThreshold;
    private TextPaint textPaint;
    private Paint footerPaint;
    private int marginL = 12, marginR = 12, marginTop = 12, marginBottom = 4, footerHeight = 40;
    private String chapterTitle = "";
    private String footerRight = "";

    private final int slop;
    private float downX, downY, lastX, lastY;
    private boolean moved, longFired;
    private final Runnable longPress = new Runnable() {
        @Override public void run() {
            if (!moved) {
                longFired = true;
                if (listener != null) listener.onMenu();
            }
        }
    };

    PageView(Context c) {
        super(c);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        swipeThreshold = Math.max(dp(c, 44), Math.round(c.getResources().getDisplayMetrics().widthPixels * 0.08f));
        setBackgroundColor(Color.WHITE);
    }

    void setListener(Listener l) { listener = l; }

    private static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    void setStyle(TextPaint tp, Paint fp, boolean inv, int marginLpx, int marginRpx, int marginTopPx, int marginBottomPx, int footerH) {
        textPaint = tp;
        footerPaint = fp;
        invert = inv;
        marginL = marginLpx;
        marginR = marginRpx;
        marginTop = marginTopPx;
        marginBottom = marginBottomPx;
        footerHeight = footerH;
        invalidate();
    }

    void setContent(Paginator.PageLayout pl, int p, String title, String right) {
        layout = pl;
        page = p;
        chapterTitle = title == null ? "" : title;
        footerRight = right == null ? "" : right;
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (listener != null && (w != ow || h != oh)) listener.onResize();
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawColor(invert ? Color.BLACK : Color.WHITE);
        if (layout == null || textPaint == null) return;
        int contentTop = Math.max(0, marginTop);
        int contentBottom = Math.min(h, h - marginBottom - footerHeight);
        int contentW = Math.max(60, w - marginL - marginR);
        int contentH = contentBottom - contentTop;
        if (contentW <= 0 || contentH <= 0) return;

        Paginator.drawPage(c, layout, page, marginL, contentTop, contentW, contentH);

        if (footerPaint != null) {
            Paint fp = footerPaint;
            fp.setColor(invert ? Color.WHITE : Color.BLACK);
            float baseY = h - marginBottom - fp.getTextSize() * 0.22f;
            TextPaint tp2 = new TextPaint(fp);
            CharSequence left = TextUtils.ellipsize(chapterTitle, tp2, Math.max(10, contentW * 0.6f), TextUtils.TruncateAt.END);
            c.drawText(left.toString(), marginL, baseY, fp);
            float rw = fp.measureText(footerRight);
            c.drawText(footerRight, w - marginR - rw, baseY, fp);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = lastX = e.getX();
            downY = lastY = e.getY();
            moved = false;
            longFired = false;
            removeCallbacks(longPress);
            postDelayed(longPress, 500);
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE) {
            lastX = e.getX();
            lastY = e.getY();
            if (Math.abs(lastX - downX) > slop || Math.abs(lastY - downY) > slop) {
                moved = true;
                removeCallbacks(longPress);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_UP) {
            removeCallbacks(longPress);
            if (longFired || listener == null) return true;
            float dx = lastX - downX;
            float dy = lastY - downY;
            // 水平滑动翻页：左滑 → 下一页，右滑 → 上一页；若开启“左右滑动都下一页”则任意方向都下一页
            if (Math.abs(dx) >= swipeThreshold && Math.abs(dx) > Math.abs(dy)) {
                if (Prefs.swipeBothNext()) listener.onNext();
                else if (dx < 0) listener.onNext();
                else listener.onPrev();
                return true;
            }
            if (!moved) {
                float x = lastX;
                int w = getWidth();
                if (x < w * 0.3f) {
                    if (Prefs.tapBothNext()) listener.onNext();
                    else listener.onPrev();
                } else if (x > w * 0.7f) listener.onNext();
                else listener.onMenu();
            }
            return true;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            removeCallbacks(longPress);
            return true;
        }
        return true;
    }
}
