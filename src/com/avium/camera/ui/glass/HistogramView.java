package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * Luma histogram over the preview. Bars are scaled to the tallest bin, but the scale is
 * smoothed across frames so the graph does not jump on every update.
 */
public final class HistogramView extends View {

    private static final float SMOOTHING = 0.35f;

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final float[] shown = new float[256];
    private float scale = 1f;

    public HistogramView(Context context, AttributeSet attrs) {
        super(context, attrs);
        barPaint.setColor(0xCCFFFFFF);
        framePaint.setColor(0x33FFFFFF);
        framePaint.setStyle(Paint.Style.STROKE);
        framePaint.setStrokeWidth(getResources().getDisplayMetrics().density);
    }

    /** Takes a 256-bin luma histogram from one analysed frame. */
    public void setBins(int[] bins, int totalPixels) {
        if (totalPixels <= 0) {
            return;
        }
        float tallest = 1f;
        for (int i = 0; i < 256; i++) {
            float fraction = bins[i] / (float) totalPixels;
            shown[i] = fraction;
            if (fraction > tallest) {
                tallest = fraction;
            }
        }
        scale = scale + (tallest - scale) * SMOOTHING;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        rect.set(0, 0, w, h);
        canvas.drawRoundRect(rect, 6f, 6f, framePaint);
        float barWidth = w / 256f;
        for (int i = 0; i < 256; i++) {
            float bar = Math.min(1f, shown[i] / Math.max(scale, 0.0001f)) * h;
            if (bar > 0.5f) {
                canvas.drawRect(i * barWidth, h - bar, (i + 1) * barWidth, h, barPaint);
            }
        }
    }
}
