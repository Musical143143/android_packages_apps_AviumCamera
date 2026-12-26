package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

import com.avium.camera.R;

/**
 * A translucent glass panel: tinted fill, a top-lit edge highlight and a soft specular sheen.
 *
 * Everything is a static gradient, so the drawable costs one fill and two strokes per frame and
 * does no per-frame blur. Continuous backdrop blur over a live preview would cost far more than
 * the visual gain, so the glass effect comes from light, edges and tint instead.
 */
public final class GlassDrawable extends Drawable {

    private final float radius;
    private final float edgeWidth;
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private int fillColor;
    private int edgeTop;
    private int edgeBottom;
    private int sheenColor;

    public GlassDrawable(Context context, float radiusPx) {
        this(context, radiusPx, context.getColor(R.color.glass_fill));
    }

    public GlassDrawable(Context context, float radiusPx, int fillColor) {
        this.radius = radiusPx;
        this.edgeWidth = context.getResources().getDimension(R.dimen.glass_edge_width);
        this.fillColor = fillColor;
        this.edgeTop = context.getColor(R.color.glass_edge_top);
        this.edgeBottom = context.getColor(R.color.glass_edge_bottom);
        this.sheenColor = context.getColor(R.color.glass_sheen);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(fillColor);
        edgePaint.setStyle(Paint.Style.STROKE);
        edgePaint.setStrokeWidth(edgeWidth);
        sheenPaint.setStyle(Paint.Style.FILL);
    }

    /** Replaces the tint. Used by the segmented controls to fade between states. */
    public void setFillColor(int color) {
        if (color != fillColor) {
            fillColor = color;
            fillPaint.setColor(color);
            invalidateSelf();
        }
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        float h = bounds.height();
        float top = bounds.top;
        // Sheen covers the upper half and fades out, as light falling on a glass surface would.
        sheenPaint.setShader(new LinearGradient(0, top, 0, top + h * 0.5f,
                sheenColor, 0x00FFFFFF, Shader.TileMode.CLAMP));
        edgePaint.setShader(new LinearGradient(0, top, 0, bounds.bottom,
                edgeTop, edgeBottom, Shader.TileMode.CLAMP));
    }

    @Override
    public void draw(Canvas canvas) {
        Rect b = getBounds();
        float inset = edgeWidth / 2f;
        rect.set(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset);
        float r = Math.min(radius, Math.min(rect.width(), rect.height()) / 2f);
        canvas.drawRoundRect(rect, r, r, fillPaint);
        canvas.drawRoundRect(rect, r, r, sheenPaint);
        canvas.drawRoundRect(rect, r, r, edgePaint);
    }

    @Override
    public void setAlpha(int alpha) {
        fillPaint.setAlpha(alpha);
        sheenPaint.setAlpha(alpha);
        edgePaint.setAlpha(alpha);
        invalidateSelf();
    }

    @Override
    public void setColorFilter(ColorFilter colorFilter) {
        fillPaint.setColorFilter(colorFilter);
        sheenPaint.setColorFilter(colorFilter);
        edgePaint.setColorFilter(colorFilter);
    }

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
