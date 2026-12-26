package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import com.avium.camera.R;

import java.util.Locale;

/**
 * Horizontal exposure-compensation slider. The range and step come from the lens's
 * CONTROL_AE_COMPENSATION_RANGE / _STEP, so only values the HAL accepts can be chosen.
 */
public final class ExposureSliderView extends View {

    public interface OnExposureListener {
        void onExposureIndexChanged(int index);
    }

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF track = new RectF();
    private final float thumbRadius;
    private final float trackHeight;

    private int minIndex;
    private int maxIndex;
    private float step;
    private int index;
    private OnExposureListener listener;

    public ExposureSliderView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        thumbRadius = 9f * density;
        trackHeight = 3f * density;

        trackPaint.setColor(0x55FFFFFF);
        fillPaint.setColor(context.getColor(R.color.accent));
        thumbPaint.setColor(0xFFFFFFFF);
        textPaint.setColor(context.getColor(R.color.label_primary));
        textPaint.setTextSize(getResources().getDimension(R.dimen.label_size));
        textPaint.setTextAlign(Paint.Align.CENTER);
        setContentDescription(context.getString(R.string.exposure));
    }

    public void setOnExposureListener(OnExposureListener l) {
        this.listener = l;
    }

    /** Sets the valid index range. A degenerate range hides the slider's interactivity. */
    public void setRange(int min, int max, float evStep) {
        this.minIndex = min;
        this.maxIndex = Math.max(min, max);
        this.step = evStep;
        this.index = Math.max(minIndex, Math.min(maxIndex, index));
        setEnabled(maxIndex > minIndex && evStep > 0f);
        invalidate();
    }

    public void setIndex(int value) {
        index = Math.max(minIndex, Math.min(maxIndex, value));
        invalidate();
    }

    public int getIndex() {
        return index;
    }

    /** Whether the lens exposes any exposure compensation at all. */
    public boolean hasRange() {
        return maxIndex > minIndex && step > 0f;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        float padding = thumbRadius + 4f;
        float cy = h / 2f;
        track.set(padding, cy - trackHeight / 2f, w - padding, cy + trackHeight / 2f);
        canvas.drawRoundRect(track, trackHeight, trackHeight, trackPaint);

        float fraction = hasRange() ? (index - minIndex) / (float) (maxIndex - minIndex) : 0.5f;
        float thumbX = padding + fraction * (w - 2f * padding);
        float zeroX = padding + ((0 - minIndex) / (float) Math.max(1, maxIndex - minIndex))
                * (w - 2f * padding);
        if (hasRange()) {
            float left = Math.min(zeroX, thumbX);
            float right = Math.max(zeroX, thumbX);
            canvas.drawRect(left, track.top, right, track.bottom, fillPaint);
        }
        canvas.drawCircle(thumbX, cy, thumbRadius, thumbPaint);

        if (hasRange()) {
            float ev = index * step;
            String text = String.format(Locale.US, "EV %+.1f", ev);
            canvas.drawText(text, w / 2f, cy - thumbRadius - 4f, textPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!hasRange()) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                getParent().requestDisallowInterceptTouchEvent(true);
                float padding = thumbRadius + 4f;
                float fraction = (event.getX() - padding) / (getWidth() - 2f * padding);
                fraction = Math.max(0f, Math.min(1f, fraction));
                int next = Math.round(minIndex + fraction * (maxIndex - minIndex));
                if (next != index) {
                    index = next;
                    invalidate();
                    if (listener != null) {
                        listener.onExposureIndexChanged(index);
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                performClick();
                return true;
            default:
                return true;
        }
    }
}
