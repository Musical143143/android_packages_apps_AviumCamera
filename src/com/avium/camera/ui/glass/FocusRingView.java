package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import com.avium.camera.R;
import com.avium.camera.ui.anim.Spring;

/**
 * Tap-to-focus indicator: a square-cornered ring that springs in from a larger size,
 * turns green once focus locks, and fades out after a short hold.
 */
public final class FocusRingView extends View {

    private static final long HOLD_MS = 900L;
    private static final float START_SCALE = 1.35f;

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float ringSize;
    private final int accent;
    private final int locked;
    private final Spring scale;
    private final Spring alpha;
    private float centerX;
    private float centerY;
    private int color;
    private final Runnable hide = new Runnable() {
        @Override
        public void run() {
            alpha.animateTo(0f);
        }
    };

    public FocusRingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        ringSize = getResources().getDimension(R.dimen.focus_ring_size);
        accent = context.getColor(R.color.accent);
        locked = context.getColor(R.color.accent_locked);
        color = accent;

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(getResources().getDisplayMetrics().density * 1.5f);

        scale = new Spring(1f, value -> invalidate()).setStiffness(360f).setDampingRatio(0.7f);
        alpha = new Spring(0f, value -> invalidate()).setStiffness(200f).setDampingRatio(1f);
        setClickable(false);
        setFocusable(false);
    }

    /** Shows the ring at ({@code x}, {@code y}) in view coordinates. */
    public void show(float x, float y, boolean focusLocked) {
        removeCallbacks(hide);
        centerX = x;
        centerY = y;
        color = focusLocked ? locked : accent;
        scale.snapTo(START_SCALE);
        scale.animateTo(1f);
        alpha.snapTo(1f);
        postDelayed(hide, HOLD_MS);
        invalidate();
    }

    /** Updates the lock colour without restarting the animation. */
    public void setLocked(boolean focusLocked) {
        color = focusLocked ? locked : accent;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float a = alpha.getValue();
        if (a <= 0.01f) {
            return;
        }
        float half = ringSize / 2f * scale.getValue();
        ringPaint.setColor(color);
        ringPaint.setAlpha((int) (255 * a));
        // Four brackets rather than a full circle reads as a camera focus target.
        float tick = half * 0.35f;
        float l = centerX - half;
        float r = centerX + half;
        float t = centerY - half;
        float b = centerY + half;
        canvas.drawLine(l, t, l + tick, t, ringPaint);
        canvas.drawLine(l, t, l, t + tick, ringPaint);
        canvas.drawLine(r, t, r - tick, t, ringPaint);
        canvas.drawLine(r, t, r, t + tick, ringPaint);
        canvas.drawLine(l, b, l + tick, b, ringPaint);
        canvas.drawLine(l, b, l, b - tick, ringPaint);
        canvas.drawLine(r, b, r - tick, b, ringPaint);
        canvas.drawLine(r, b, r, b - tick, ringPaint);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        removeCallbacks(hide);
        scale.cancel();
        alpha.cancel();
    }
}
