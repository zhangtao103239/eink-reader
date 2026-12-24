package dev.zht.einkreader;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** 墨水屏风格拖拽条：纯黑白、无动画；拖动时回调 onLive，松手回调 onCommit */
final class Slider extends View {
    interface Listener {
        void onLive(int value);
        void onCommit(int value);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int min = 0, max = 100, value = 0;
    private Listener listener;
    private boolean dragging;

    Slider(Context c) {
        super(c);
        setBackgroundColor(Color.WHITE);
    }

    void setRange(int min, int max) {
        this.min = min;
        this.max = max;
        invalidate();
    }

    void setValue(int v) {
        value = Math.max(min, Math.min(max, v));
        invalidate();
    }

    int value() { return value; }

    void setListener(Listener l) { listener = l; }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        if (MeasureSpec.getMode(wSpec) == MeasureSpec.UNSPECIFIED) w = Ui.dp(getContext(), 200);
        int h = Ui.dp(getContext(), 44);
        setMeasuredDimension(w, resolveSize(h, hSpec));
    }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        int pad = Ui.dp(getContext(), 10);
        int trackH = Ui.dp(getContext(), 14);
        int top = (h - trackH) / 2;
        int left = pad, right = w - pad;
        int trackW = Math.max(1, right - left);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        c.drawRect(left, top, right, top + trackH, paint);

        float ratio = max > min ? (value - min) / (float) (max - min) : 0f;
        ratio = Math.max(0f, Math.min(1f, ratio));
        int fillRight = left + Math.round(trackW * ratio);
        paint.setColor(Color.BLACK);
        c.drawRect(left, top, fillRight, top + trackH, paint);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(1, Ui.dp(getContext(), 1)));
        paint.setColor(Color.BLACK);
        c.drawRect(left, top, right, top + trackH, paint);
        paint.setStyle(Paint.Style.FILL);

        // 滑块：竖条
        int thumbW = Ui.dp(getContext(), 6);
        int thumbH = trackH + Ui.dp(getContext(), 14);
        int cx = Math.max(left, Math.min(right, fillRight));
        int ty = (h - thumbH) / 2;
        paint.setColor(Color.BLACK);
        c.drawRect(cx - thumbW / 2f, ty, cx + thumbW / 2f, ty + thumbH, paint);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            int pad = Ui.dp(getContext(), 10);
            int left = pad, right = getWidth() - pad;
            float x = e.getX();
            float ratio = right > left ? (x - left) / (float) (right - left) : 0f;
            ratio = Math.max(0f, Math.min(1f, ratio));
            int nv = Math.round(min + ratio * (max - min));
            if (nv != value) {
                value = nv;
                invalidate();
            }
            if (action == MotionEvent.ACTION_DOWN) {
                dragging = true;
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (listener != null) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    dragging = false;
                    listener.onCommit(value);
                } else {
                    listener.onLive(value);
                }
            }
            if (action == MotionEvent.ACTION_DOWN) return true;
            return true;
        }
        return super.onTouchEvent(e);
    }
}
