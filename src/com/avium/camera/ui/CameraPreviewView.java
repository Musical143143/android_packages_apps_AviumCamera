package com.avium.camera.ui;

import android.content.Context;
import android.graphics.Matrix;
import android.util.AttributeSet;
import android.view.TextureView;

/**
 * Preview surface with a correct display transform.
 *
 * The sensor delivers frames in its native landscape buffer. This view rotates them by the
 * sensor orientation, centre-crops to fill the screen (no letterboxing), and mirrors the front
 * camera so it behaves like a mirror. It also maps touch points back into buffer coordinates for
 * tap-to-focus.
 */
public final class CameraPreviewView extends TextureView {

    private final Matrix transform = new Matrix();
    private final Matrix inverse = new Matrix();
    private final float[] point = new float[2];
    private int bufferWidth;
    private int bufferHeight;
    private int sensorOrientation = 90;
    private boolean mirrored;
    private int displayRotation;

    public CameraPreviewView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    /** Called when the engine reports the preview buffer or the active lens changed. */
    public void setBufferInfo(int width, int height, int orientation, boolean front) {
        bufferWidth = width;
        bufferHeight = height;
        sensorOrientation = orientation;
        mirrored = front;
        updateTransform();
    }

    /** Called when the device rotates. Recomputes the transform for the new orientation. */
    public void setDisplayRotation(int degrees) {
        displayRotation = degrees;
        updateTransform();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        updateTransform();
    }

    private void updateTransform() {
        int vw = getWidth();
        int vh = getHeight();
        if (vw == 0 || vh == 0 || bufferWidth == 0 || bufferHeight == 0) {
            return;
        }
        // Rotation that makes the frame upright on screen. Back cameras subtract the display
        // rotation, front cameras add it, matching the JPEG orientation the engine requests.
        int rotation = mirrored
                ? (sensorOrientation + displayRotation) % 360
                : ((sensorOrientation - displayRotation) % 360 + 360) % 360;
        // After rotating, the upright frame is swapped when the turn is a quarter or three quarters.
        // Cover the view so the preview fills it.
        boolean quarterTurn = rotation % 180 != 0;
        float uprightW = quarterTurn ? bufferHeight : bufferWidth;
        float uprightH = quarterTurn ? bufferWidth : bufferHeight;
        float scale = Math.max(vw / uprightW, vh / uprightH);

        transform.reset();
        transform.postTranslate(-bufferWidth / 2f, -bufferHeight / 2f);
        transform.postRotate(rotation);
        transform.postScale(scale, scale);
        if (mirrored) {
            transform.postScale(-1f, 1f);
        }
        transform.postTranslate(vw / 2f, vh / 2f);
        setTransform(transform);
    }

    /** Width of the preview buffer in pixels, before rotation. Overlays use it to match the frame. */
    public int getBufferWidth() {
        return bufferWidth;
    }

    public int getBufferHeight() {
        return bufferHeight;
    }

    /** Copies the current preview transform, so overlays can draw in buffer coordinates. */
    public void copyTransform(Matrix out) {
        out.set(transform);
    }

    /**
     * Converts a view-space touch point into normalized buffer coordinates in 0..1.
     * Returns null when the transform has not been computed yet.
     */
    public float[] viewToBufferNormalized(float viewX, float viewY) {
        if (bufferWidth == 0 || bufferHeight == 0 || !transform.invert(inverse)) {
            return null;
        }
        point[0] = viewX;
        point[1] = viewY;
        inverse.mapPoints(point);
        float nx = (point[0] + bufferWidth / 2f) / bufferWidth;
        float ny = (point[1] + bufferHeight / 2f) / bufferHeight;
        return new float[] {
                Math.max(0f, Math.min(1f, nx)),
                Math.max(0f, Math.min(1f, ny))
        };
    }
}
