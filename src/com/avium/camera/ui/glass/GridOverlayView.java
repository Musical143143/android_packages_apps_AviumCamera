package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/** Rule-of-thirds grid. Drawn over the preview; it never takes touch input. */
public final class GridOverlayView extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public GridOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint.setColor(0x66FFFFFF);
        paint.setStrokeWidth(getResources().getDisplayMetrics().density);
        setClickable(false);
        setFocusable(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        canvas.drawLine(w / 3f, 0, w / 3f, h, paint);
        canvas.drawLine(2f * w / 3f, 0, 2f * w / 3f, h, paint);
        canvas.drawLine(0, h / 3f, w, h / 3f, paint);
        canvas.drawLine(0, 2f * h / 3f, w, 2f * h / 3f, paint);
    }
}
