package com.avium.camera.ui.glass;

import android.animation.ArgbEvaluator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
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
    /** 0 = photo circle, 1 = recording square. Animated so the change is a morph, not a swap. */
    private final Spring recordMorph;
    private final ArgbEvaluator colorEvaluator = new ArgbEvaluator();
    private final int fillColor;
    private final int recordColor;
    private boolean recording;
    private boolean videoMode;
    private final RectF rect = new RectF();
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
        fillColor = context.getColor(R.color.shutter_fill);
        recordColor = context.getColor(R.color.record);
        corePaint.setColor(fillColor);

        coreScale = new Spring(1f, value -> invalidate())
                .setStiffness(600f)
                .setDampingRatio(0.62f);
        recordMorph = new Spring(0f, value -> invalidate())
                .setStiffness(260f)
                .setDampingRatio(0.8f);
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

    /**
     * Morphs the core between the photo circle and the red recording square. The label is
     * updated so screen readers announce the action the button will perform next.
     */
    public void setRecording(boolean on) {
        if (recording == on) {
            return;
        }
        recording = on;
        updateDescription();
        recordMorph.animateTo(on ? 1f : 0f);
    }

    /** In video mode the idle core is red, so the button reads as "record" before it is pressed. */
    public void setVideoMode(boolean on) {
        if (videoMode == on) {
            return;
        }
        videoMode = on;
        updateDescription();
        invalidate();
    }

    public boolean isRecording() {
        return recording;
    }

    private void updateDescription() {
        int res;
        if (recording) {
            res = R.string.record_stop;
        } else if (videoMode) {
            res = R.string.record_start;
        } else {
            res = R.string.shutter;
        }
        setContentDescription(getContext().getString(res));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float outer = Math.min(cx, cy) - ringWidth - glowRadius;
        canvas.drawCircle(cx, cy, outer, glassPaint);
        canvas.drawCircle(cx, cy, outer, ringPaint);
        float core = outer - ringWidth * 1.6f;
        float morph = Math.max(0f, Math.min(1f, recordMorph.getValue()));
        float radius = core * coreScale.getValue();
        int base = videoMode ? recordColor : fillColor;
        corePaint.setColor((Integer) colorEvaluator.evaluate(morph, base, recordColor));
        if (morph <= 0f) {
            canvas.drawCircle(cx, cy, radius, corePaint);
            return;
        }
        // The square is slightly smaller than the circle and keeps soft corners.
        float half = radius * (1f - 0.44f * morph);
        float corner = half * (1f - 0.75f * morph);
        rect.set(cx - half, cy - half, cx + half, cy + half);
        canvas.drawRoundRect(rect, corner, corner, corePaint);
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
        recordMorph.cancel();
    }
}
