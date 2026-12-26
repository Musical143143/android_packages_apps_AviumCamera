package com.avium.camera.camera;

import android.graphics.Bitmap;
import android.graphics.PointF;
import android.media.FaceDetector;

/**
 * Finds the most prominent face in a luma analysis frame.
 *
 * The frame is rotated to upright orientation, downscaled, and passed to the
 * platform {@link FaceDetector}, which requires an RGB_565 bitmap with an even
 * width. The result is returned in sensor-normalised coordinates so it can be
 * handed straight to the engine's AF-region code. Not thread-safe: call from a
 * single background thread.
 */
final class FaceTracker {
    private static final int TARGET_WIDTH = 320;
    private static final int MAX_FACES = 4;
    /** Ignore faces whose eye distance is under this share of the detector width. */
    private static final float MIN_EYE_DISTANCE_SHARE = 0.04f;

    private final FaceDetector.Face[] faces = new FaceDetector.Face[MAX_FACES];
    private final PointF midPoint = new PointF();
    private Bitmap bitmap;
    private FaceDetector detector;
    private int detW;
    private int detH;

    /**
     * @param luma     tightly packed luma plane, w*h bytes, sensor orientation
     * @param rotation display-to-sensor rotation in degrees (0, 90, 180, 270)
     * @return {sensorX, sensorY, uprightX, uprightY, eyeShare} for the largest face: the centre in
     *         sensor-normalised coordinates (for AF), the centre in upright-normalised coordinates
     *         (matches the saved photo), and the eye distance as a share of the upright width; or null
     */
    float[] detect(byte[] luma, int w, int h, int rotation) {
        int rot = ((rotation % 360) + 360) % 360;
        boolean swap = rot == 90 || rot == 270;
        int ow = swap ? h : w;
        int oh = swap ? w : h;
        int tw = Math.min(TARGET_WIDTH, ow) & ~1;
        if (tw < 2) {
            return null;
        }
        int th = Math.max(2, (oh * tw / ow) & ~1);
        ensureDetector(tw, th);

        int[] argb = new int[tw * th];
        for (int ty = 0; ty < th; ty++) {
            float ny = (ty + 0.5f) / th;
            for (int tx = 0; tx < tw; tx++) {
                float nx = (tx + 0.5f) / tw;
                int ix = clampIndex(sensorX(nx, ny, rot) * w, w);
                int iy = clampIndex(sensorY(nx, ny, rot) * h, h);
                int v = luma[iy * w + ix] & 0xFF;
                argb[ty * tw + tx] = 0xFF000000 | (v << 16) | (v << 8) | v;
            }
        }
        bitmap.setPixels(argb, 0, tw, 0, 0, tw, th);

        int count = detector.findFaces(bitmap, faces);
        FaceDetector.Face best = null;
        float bestEyes = 0f;
        for (int i = 0; i < count; i++) {
            FaceDetector.Face f = faces[i];
            if (f != null && f.confidence() >= FaceDetector.Face.CONFIDENCE_THRESHOLD
                    && f.eyesDistance() > bestEyes) {
                best = f;
                bestEyes = f.eyesDistance();
            }
        }
        if (best == null || bestEyes < MIN_EYE_DISTANCE_SHARE * tw) {
            return null;
        }
        best.getMidPoint(midPoint);
        float ox = midPoint.x / tw;
        float oy = midPoint.y / th;
        return new float[] {sensorX(ox, oy, rot), sensorY(ox, oy, rot), ox, oy, bestEyes / tw};
    }

    /** Releases the bitmap and detector so the next call starts clean. */
    void release() {
        if (bitmap != null) {
            bitmap.recycle();
            bitmap = null;
        }
        detector = null;
        detW = 0;
        detH = 0;
    }

    private void ensureDetector(int tw, int th) {
        if (bitmap == null || detW != tw || detH != th) {
            release();
            bitmap = Bitmap.createBitmap(tw, th, Bitmap.Config.RGB_565);
            detector = new FaceDetector(tw, th, MAX_FACES);
            detW = tw;
            detH = th;
        }
    }

    /** Maps a point in upright (display) normalised space back to sensor-normalised x. */
    private static float sensorX(float ox, float oy, int rot) {
        switch (rot) {
            case 90:
                return oy;
            case 180:
                return 1f - ox;
            case 270:
                return 1f - oy;
            default:
                return ox;
        }
    }

    /** Maps a point in upright (display) normalised space back to sensor-normalised y. */
    private static float sensorY(float ox, float oy, int rot) {
        switch (rot) {
            case 90:
                return 1f - ox;
            case 180:
                return 1f - oy;
            case 270:
                return ox;
            default:
                return oy;
        }
    }

    private static int clampIndex(float value, int size) {
        int i = (int) value;
        return i < 0 ? 0 : (i >= size ? size - 1 : i);
    }
}
