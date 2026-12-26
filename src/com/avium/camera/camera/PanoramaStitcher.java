package com.avium.camera.camera;

import java.util.ArrayList;
import java.util.List;

/**
 * Horizontal panorama stitcher for a sweep taken by hand. Pure Java, no Android types, so it
 * can be tested off-device.
 *
 * Each accepted frame is registered against the previous accepted frame by a translation
 * search on luma. The score is the zero-mean absolute difference over the overlap, so a change
 * in exposure between frames does not look like a mismatch. Frames are placed on a canvas and
 * blended with weights that fall off towards each frame's edge, which hides the seams.
 *
 * Limits: translation only (no rotation, no lens distortion, no parallax correction). That is
 * exact for a steady pan about the lens' nodal point and approximate otherwise. Flat areas such
 * as sky or a blank wall are rejected rather than guessed.
 */
final class PanoramaStitcher {

    /** Minimum overlap with the previous accepted frame, as a share of frame width. */
    static final float MIN_OVERLAP = 0.25f;
    /** A frame must move at least this share of the width to be added. */
    static final float MIN_STEP = 0.10f;
    /** Largest accepted mean absolute residual (luma levels) after removing the mean offset. */
    static final float MAX_RESIDUAL = 14f;
    /** Minimum mean luma gradient; flat content cannot be registered reliably. */
    static final float MIN_TEXTURE = 3f;
    /** Vertical search range as a share of frame height. */
    static final float MAX_DRIFT = 0.12f;
    /** Upper bound on frames in one panorama, which bounds memory and canvas size. */
    static final int MAX_FRAMES = 40;

    /** Stitched output: ARGB pixels, row-major. */
    static final class Result {
        final int[] argb;
        final int width;
        final int height;

        Result(int[] argb, int width, int height) {
            this.argb = argb;
            this.width = width;
            this.height = height;
        }
    }

    private static final class Shift {
        final int dx;
        final int dy;
        final double residual;

        Shift(int dx, int dy, double residual) {
            this.dx = dx;
            this.dy = dy;
            this.residual = residual;
        }
    }

    private final List<int[]> frames = new ArrayList<>();
    private final List<int[]> positions = new ArrayList<>();
    private int frameW = -1;
    private int frameH = -1;
    private int[] lastLuma;
    private int lastX;
    private int lastY;
    private int minX;
    private int minY;
    private int maxX;
    private int maxY;

    int frameCount() {
        return frames.size();
    }

    /**
     * Try to add a frame to the panorama. Returns false, and leaves the panorama unchanged, when
     * the frame is too similar to the last one, does not register, or the panorama is full.
     * Frames must all share one size; a different size is rejected.
     */
    boolean addFrame(int[] argb, int w, int h) {
        if (argb == null || w <= 0 || h <= 0 || argb.length < w * h) {
            return false;
        }
        if (frames.size() >= MAX_FRAMES) {
            return false;
        }
        int[] luma = luma(argb, w, h);
        int x = 0;
        int y = 0;
        if (frames.isEmpty()) {
            frameW = w;
            frameH = h;
        } else {
            if (w != frameW || h != frameH) {
                return false;
            }
            Shift s = register(lastLuma, luma, w, h);
            if (s == null || Math.abs(s.dx) < MIN_STEP * w) {
                return false;
            }
            // lastLuma(x, y) matches luma(x + dx, y + dy), so this frame's origin is the
            // previous origin minus the shift.
            x = lastX - s.dx;
            y = lastY - s.dy;
        }
        if (frames.isEmpty()) {
            minX = x;
            minY = y;
            maxX = x + w;
            maxY = y + h;
        } else {
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x + w);
            maxY = Math.max(maxY, y + h);
        }
        frames.add(argb.clone());
        positions.add(new int[] {x, y});
        lastLuma = luma;
        lastX = x;
        lastY = y;
        return true;
    }

    /** Blend every accepted frame onto the canvas. Returns null when no frame was accepted. */
    Result render() {
        if (frames.isEmpty()) {
            return null;
        }
        int cw = maxX - minX;
        int ch = maxY - minY;
        int n = cw * ch;
        float[] sr = new float[n];
        float[] sg = new float[n];
        float[] sb = new float[n];
        float[] sw = new float[n];
        for (int i = 0; i < frames.size(); i++) {
            int[] f = frames.get(i);
            int ox = positions.get(i)[0] - minX;
            int oy = positions.get(i)[1] - minY;
            for (int v = 0; v < frameH; v++) {
                float wy = Math.min(v, frameH - 1 - v) + 1f;
                int row = (oy + v) * cw + ox;
                for (int u = 0; u < frameW; u++) {
                    float wgt = (Math.min(u, frameW - 1 - u) + 1f) * wy;
                    int c = f[v * frameW + u];
                    int idx = row + u;
                    sr[idx] += wgt * ((c >> 16) & 0xFF);
                    sg[idx] += wgt * ((c >> 8) & 0xFF);
                    sb[idx] += wgt * (c & 0xFF);
                    sw[idx] += wgt;
                }
            }
        }
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            if (sw[i] <= 0f) {
                out[i] = 0xFF000000;
                continue;
            }
            int r = Math.round(sr[i] / sw[i]);
            int g = Math.round(sg[i] / sw[i]);
            int b = Math.round(sb[i] / sw[i]);
            out[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return new Result(out, cw, ch);
    }

    /** Finds the translation that best aligns b with a, or null if none is trustworthy. */
    private static Shift register(int[] a, int[] b, int w, int h) {
        if (meanGradient(a, w, h) < MIN_TEXTURE) {
            return null;
        }
        int step = Math.max(2, w / 64);
        int maxDx = w - (int) Math.ceil(MIN_OVERLAP * w);
        int maxDy = Math.max(1, (int) (MAX_DRIFT * h));
        Shift best = null;
        for (int dy = -maxDy; dy <= maxDy; dy++) {
            for (int dx = -maxDx; dx <= maxDx; dx++) {
                double r = residual(a, b, w, h, dx, dy, step);
                if (r < 0) {
                    continue;
                }
                if (best == null || r < best.residual) {
                    best = new Shift(dx, dy, r);
                }
            }
        }
        if (best == null || best.residual > MAX_RESIDUAL) {
            return null;
        }
        return best;
    }

    /**
     * Mean absolute residual over the overlap after removing the mean difference (exposure),
     * sampled on a grid. Returns -1 when the overlap is too small.
     */
    private static double residual(int[] a, int[] b, int w, int h, int dx, int dy, int step) {
        int x0 = Math.max(0, -dx);
        int x1 = Math.min(w, w - dx);
        int y0 = Math.max(0, -dy);
        int y1 = Math.min(h, h - dy);
        if (x1 - x0 < MIN_OVERLAP * w || y1 - y0 < h / 2) {
            return -1;
        }
        long sum = 0;
        int n = 0;
        for (int y = y0; y < y1; y += step) {
            int ra = y * w;
            int rb = (y + dy) * w + dx;
            for (int x = x0; x < x1; x += step) {
                sum += a[ra + x] - b[rb + x];
                n++;
            }
        }
        if (n == 0) {
            return -1;
        }
        double mean = (double) sum / n;
        double acc = 0;
        for (int y = y0; y < y1; y += step) {
            int ra = y * w;
            int rb = (y + dy) * w + dx;
            for (int x = x0; x < x1; x += step) {
                acc += Math.abs((a[ra + x] - b[rb + x]) - mean);
            }
        }
        return acc / n;
    }

    private static double meanGradient(int[] l, int w, int h) {
        long acc = 0;
        int n = 0;
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x + 1 < w; x += 2) {
                acc += Math.abs(l[y * w + x + 1] - l[y * w + x]);
                n++;
            }
        }
        return n == 0 ? 0 : (double) acc / n;
    }

    static int[] luma(int[] argb, int w, int h) {
        int[] out = new int[w * h];
        for (int i = 0; i < w * h; i++) {
            int c = argb[i];
            out[i] = (77 * ((c >> 16) & 0xFF) + 150 * ((c >> 8) & 0xFF) + 29 * (c & 0xFF)) >> 8;
        }
        return out;
    }
}
