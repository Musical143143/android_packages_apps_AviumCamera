package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * A generic horizontal slider over a 0..1 fraction. The caller maps the fraction to a value
 * (linear for ISO and focus, logarithmic for shutter), so this view knows nothing about units.
 */
public final class GlassSliderView extends View {

    public interface OnFractionChangedListener {
        void onFractionChanged(float fraction);
    }

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF track = new RectF();
    private final float thumbRadius;
    private final float trackHeight;
    private float fraction;
    private OnFractionChangedListener listener;

    public GlassSliderView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        thumbRadius = 9f * density;
        trackHeight = 3f * density;
        trackPaint.setColor(0x55FFFFFF);
        fillPaint.setColor(0xFFFFD60A);
        thumbPaint.setColor(0xFFFFFFFF);
    }

    public void setOnFractionChangedListener(OnFractionChangedListener l) {
        this.listener = l;
    }

    /** Sets the position without notifying the listener. */
    public void setFraction(float value) {
        fraction = Math.max(0f, Math.min(1f, value));
        invalidate();
    }

    public float getFraction() {
        return fraction;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float cy = getHeight() / 2f;
        float padding = thumbRadius + 2f;
        track.set(padding, cy - trackHeight / 2f, w - padding, cy + trackHeight / 2f);
        canvas.drawRoundRect(track, trackHeight, trackHeight, trackPaint);
        float thumbX = padding + fraction * (w - 2f * padding);
        canvas.drawRect(track.left, track.top, thumbX, track.bottom, fillPaint);
        canvas.drawCircle(thumbX, cy, thumbRadius, thumbPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                getParent().requestDisallowInterceptTouchEvent(true);
                float padding = thumbRadius + 2f;
                float next = (event.getX() - padding) / (getWidth() - 2f * padding);
                next = Math.max(0f, Math.min(1f, next));
                if (next != fraction) {
                    fraction = next;
                    invalidate();
                    if (listener != null) {
                        listener.onFractionChanged(fraction);
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            default:
                return true;
        }
    }
}
