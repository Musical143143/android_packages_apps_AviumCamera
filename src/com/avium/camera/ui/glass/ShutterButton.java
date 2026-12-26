package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import com.avium.camera.R;
import com.avium.camera.ui.anim.Spring;

/**
 * Shutter: a glass ring with a soft white glow and a solid core that presses in with a spring.
 *
 * The glow is a static shadow layer drawn once per frame, not an animated blur, so pressing the
 * button stays cheap. The core's release overshoots slightly for a tactile feel.
 */
public final class ShutterButton extends View {

    public interface OnShutterListener {
        void onShutter();
    }

    private static final float PRESSED_SCALE = 0.84f;

    private final Paint glassPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float ringWidth;
    private final float glowRadius;
    private final Spring coreScale;
    private OnShutterListener listener;

    public ShutterButton(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        ringWidth = getResources().getDimension(R.dimen.shutter_ring_width);
        glowRadius = 12f * density;

        glassPaint.setStyle(Paint.Style.FILL);
        glassPaint.setColor(0x26FFFFFF);

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(ringWidth);
        ringPaint.setColor(context.getColor(R.color.shutter_ring));
        ringPaint.setShadowLayer(glowRadius, 0f, 0f, 0x55FFFFFF);

        corePaint.setStyle(Paint.Style.FILL);
        corePaint.setColor(context.getColor(R.color.shutter_fill));

        coreScale = new Spring(1f, value -> invalidate())
                .setStiffness(600f)
                .setDampingRatio(0.62f);
        setClickable(true);
        setContentDescription(context.getString(R.string.shutter));
        // Shadow layers need a software layer on some GPUs; the cost is limited to this view.
        setLayerType(LAYER_TYPE_SOFTWARE, null);
    }

    public void setOnShutterListener(OnShutterListener l) {
        this.listener = l;
    }

    /** Animates a brief squeeze-and-release, used for a capture triggered by volume or gesture. */
    public void pulse() {
        coreScale.snapTo(PRESSED_SCALE);
        coreScale.animateTo(1f);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float outer = Math.min(cx, cy) - ringWidth - glowRadius;
        canvas.drawCircle(cx, cy, outer, glassPaint);
        canvas.drawCircle(cx, cy, outer, ringPaint);
        float core = outer - ringWidth * 1.6f;
        canvas.drawCircle(cx, cy, core * coreScale.getValue(), corePaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                coreScale.animateTo(PRESSED_SCALE);
                return true;
            case MotionEvent.ACTION_UP:
                coreScale.animateTo(1f);
                if (event.getX() >= 0 && event.getX() <= getWidth()
                        && event.getY() >= 0 && event.getY() <= getHeight()) {
                    performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                coreScale.animateTo(1f);
                return true;
            default:
                return true;
        }
    }

    @Override
    public boolean performClick() {
        boolean handled = super.performClick();
        if (listener != null) {
            listener.onShutter();
        }
        return handled;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        coreScale.cancel();
    }
}
