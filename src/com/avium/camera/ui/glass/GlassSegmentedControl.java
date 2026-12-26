package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import com.avium.camera.R;
import com.avium.camera.ui.anim.Spring;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A horizontal row of labels on a glass pill with a spring-driven selection indicator.
 * Used for the lens chips (0.5× · 1× · 2×) and the camera mode row.
 *
 * The indicator's position is a float in item units, so a fling across two items passes
 * through the middle and labels fade in step with the motion.
 */
public final class GlassSegmentedControl extends View {

    public interface OnSelectedListener {
        void onSegmentSelected(int index);
    }

    private final List<String> items = new ArrayList<>();
    private final GlassDrawable background;
    private final Paint indicatorFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint indicatorEdge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF indicatorRect = new RectF();
    private final float labelSizeNormal;
    private final float labelSizeSelected;
    private final float inset;

    private final Spring position;
    private int selected = -1;
    private OnSelectedListener listener;
    private float touchDownX;

    public GlassSegmentedControl(Context context, AttributeSet attrs) {
        super(context, attrs);
        background = new GlassDrawable(context,
                getResources().getDimension(R.dimen.glass_radius_pill),
                context.getColor(R.color.glass_fill_strong));
        background.setCallback(this);

        float density = getResources().getDisplayMetrics().density;
        inset = 3f * density;
        labelSizeNormal = getResources().getDimension(R.dimen.label_size);
        labelSizeSelected = getResources().getDimension(R.dimen.label_size_selected);

        indicatorFill.setStyle(Paint.Style.FILL);
        indicatorFill.setColor(context.getColor(R.color.glass_fill));
        indicatorEdge.setStyle(Paint.Style.STROKE);
        indicatorEdge.setStrokeWidth(getResources().getDimension(R.dimen.glass_edge_width));
        indicatorEdge.setColor(context.getColor(R.color.glass_edge_top));

        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));

        position = new Spring(0f, value -> {
            invalidate();
        }).setStiffness(520f).setDampingRatio(0.78f);
        setClickable(true);
    }

    public void setOnSegmentSelectedListener(OnSelectedListener l) {
        this.listener = l;
    }

    /** Replaces the labels. The selection is kept if its index is still valid. */
    public void setItems(List<String> newItems) {
        items.clear();
        items.addAll(newItems);
        if (selected >= items.size()) {
            selected = items.isEmpty() ? -1 : items.size() - 1;
        }
        position.snapTo(Math.max(0, selected));
        invalidate();
    }

    public int getSelectedIndex() {
        return selected;
    }

    /** Selects an item. {@code animate} glides the indicator; otherwise it jumps. */
    public void setSelectedIndex(int index, boolean animate) {
        if (index < 0 || index >= items.size()) {
            return;
        }
        selected = index;
        if (animate) {
            position.animateTo(index);
        } else {
            position.snapTo(index);
        }
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        background.setBounds(0, 0, w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        background.draw(canvas);
        int count = items.size();
        if (count == 0) {
            return;
        }
        float itemWidth = getWidth() / (float) count;
        float height = getHeight();
        float pos = position.getValue();

        // Indicator pill follows the spring; clamp to the item bounds.
        float clamped = Math.max(0f, Math.min(count - 1, pos));
        float left = clamped * itemWidth + inset;
        indicatorRect.set(left, inset, left + itemWidth - 2f * inset, height - inset);
        float radius = indicatorRect.height() / 2f;
        canvas.drawRoundRect(indicatorRect, radius, radius, indicatorFill);
        canvas.drawRoundRect(indicatorRect, radius, radius, indicatorEdge);

        // Each label fades with its distance from the indicator position.
        float baseline = height / 2f - (labelPaint.descent() + labelPaint.ascent()) / 2f;
        for (int i = 0; i < count; i++) {
            float distance = Math.min(1f, Math.abs(pos - i));
            float emphasis = 1f - distance;
            labelPaint.setTextSize(labelSizeNormal + (labelSizeSelected - labelSizeNormal) * emphasis);
            labelPaint.setColor(blend(0x99FFFFFF, 0xFFFFFFFF, emphasis));
            float cx = (i + 0.5f) * itemWidth;
            canvas.drawText(items.get(i), cx, baseline, labelPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchDownX = event.getX();
                return true;
            case MotionEvent.ACTION_UP:
                if (items.isEmpty()) {
                    return true;
                }
                float itemWidth = getWidth() / (float) items.size();
                int index = (int) Math.max(0, Math.min(items.size() - 1, event.getX() / itemWidth));
                if (Math.abs(event.getX() - touchDownX) > getScaledTouchSlop()) {
                    return true; // Drags do not select; the control is tap-only.
                }
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                if (index != selected) {
                    setSelectedIndex(index, true);
                }
                if (listener != null) {
                    listener.onSegmentSelected(index);
                }
                performClick();
                return true;
            default:
                return true;
        }
    }

    private int getScaledTouchSlop() {
        return android.view.ViewConfiguration.get(getContext()).getScaledTouchSlop();
    }

    private static int blend(int from, int to, float t) {
        int a = (int) (((from >>> 24) & 0xFF) + (((to >>> 24) & 0xFF) - ((from >>> 24) & 0xFF)) * t);
        int r = (int) (((from >> 16) & 0xFF) + (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * t);
        int g = (int) (((from >> 8) & 0xFF) + (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * t);
        int b = (int) ((from & 0xFF) + ((to & 0xFF) - (from & 0xFF)) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** Exposed for callers that need to know the immutable label list. */
    public List<String> getItems() {
        return Collections.unmodifiableList(items);
    }

    @Override
    protected boolean verifyDrawable(android.graphics.drawable.Drawable who) {
        return who == background || super.verifyDrawable(who);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        position.cancel();
    }
}
