package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/**
 * Draws clipping stripes over the preview. The analysed frame is smaller than the preview buffer,
 * so the canvas is scaled to the buffer size and then given the preview's own transform. The
 * stripes therefore line up with the picture exactly, including rotation and mirroring.
 */
public final class ZebraOverlayView extends View {

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Matrix previewTransform = new Matrix();
    private Bitmap frame;
    private int bufferWidth;
    private int bufferHeight;

    public ZebraOverlayView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    /**
     * Uploads one analysed frame. {@code argb} holds width*height pixels from the engine. It is
     * copied into a bitmap immediately, so the engine may reuse its array afterwards.
     */
    public void setFrame(int[] argb, int width, int height) {
        if (frame == null || frame.getWidth() != width || frame.getHeight() != height) {
            if (frame != null) {
                frame.recycle();
            }
            frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        }
        frame.setPixels(argb, 0, width, 0, 0, width, height);
        invalidate();
    }

    /** Buffer size of the preview, which the overlay scales its analysed frame to. */
    public void setBufferSize(int width, int height) {
        bufferWidth = width;
        bufferHeight = height;
        invalidate();
    }

    /** Preview transform, copied from the TextureView whenever it changes. */
    public void setPreviewTransform(Matrix transform) {
        previewTransform.set(transform);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (frame == null || bufferWidth == 0 || bufferHeight == 0) {
            return;
        }
        canvas.save();
        canvas.concat(previewTransform);
        canvas.scale(bufferWidth / (float) frame.getWidth(), bufferHeight / (float) frame.getHeight());
        canvas.drawBitmap(frame, 0, 0, paint);
        canvas.restore();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (frame != null) {
            frame.recycle();
            frame = null;
        }
    }
}
