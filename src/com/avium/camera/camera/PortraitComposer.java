package com.avium.camera.camera;

/**
 * Software portrait effect: keeps an elliptical subject region sharp and softens the rest.
 *
 * This is an approximation, not depth. The subject region is a feathered ellipse around the
 * detected face, so it does not follow hair, shoulders or edges. It runs only when the lens has no
 * depth output (see CameraCatalog.Lens.supportsDepth) and is labelled as an estimate in the UI.
 * Pure Java, no Android dependencies.
 */
final class PortraitComposer {
    /** Width of the feathered transition, as a fraction of the ellipse radius. */
    static final float FEATHER = 0.15f;

    private PortraitComposer() {}

    /** A detected face, in upright-normalised coordinates (the saved photo's orientation). */
    static final class Face {
        /** Centre between the eyes, as a fraction of the upright width and height. */
        final float x;
        final float y;
        /** Eye distance as a fraction of the upright width. */
        final float eyeShare;

        Face(float x, float y, float eyeShare) {
            this.x = x;
            this.y = y;
            this.eyeShare = eyeShare;
        }
    }

    /**
     * Subject ellipse {cx, cy, rx, ry} in pixels for a face in a w-by-h image. Heuristic: the head
     * sits below the eye line, and the ellipse is taller than wide. Estimated, not measured.
     */
    static float[] subjectEllipse(Face face, int w, int h) {
        float eye = face.eyeShare * w;
        float cx = face.x * w;
        float cy = face.y * h + eye * 0.6f;
        return new float[] {cx, cy, eye * 2.0f, eye * 2.8f};
    }

    /**
     * @param argb        pixels, row-major, ARGB, w*h
     * @param cx,cy       subject ellipse centre in pixels
     * @param rx,ry       subject ellipse radii in pixels
     * @param blurRadius  box blur radius in pixels for the background
     * @return a new ARGB array with the background softened; alpha is forced to opaque
     */
    static int[] compose(int[] argb, int w, int h, float cx, float cy, float rx, float ry, int blurRadius) {
        int[] blurred = boxBlur(argb, w, h, Math.max(1, blurRadius));
        int[] out = argb.clone();
        blend(out, blurred, w, h, cx, cy, rx, ry);
        return out;
    }

    /**
     * Writes into {@code sharp} the blend of itself (inside the subject ellipse) and {@code soft}
     * (outside it), feathered. Both arrays are full-size ARGB; {@code soft} is not modified.
     */
    static void blend(int[] sharp, int[] soft, int w, int h, float cx, float cy, float rx, float ry) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                float dx = (x - cx) / rx;
                float dy = (y - cy) / ry;
                float d = (float) Math.sqrt(dx * dx + dy * dy);
                float a = subjectWeight(d);
                if (a >= 1f) {
                    continue;
                }
                int i = y * w + x;
                int s = sharp[i];
                int t = soft[i];
                int r = mix((s >> 16) & 0xFF, (t >> 16) & 0xFF, a);
                int g = mix((s >> 8) & 0xFF, (t >> 8) & 0xFF, a);
                int b = mix(s & 0xFF, t & 0xFF, a);
                sharp[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    /** Subject weight for a normalised ellipse distance d: 1 inside, 0 outside, smooth in the feather band. */
    static float subjectWeight(float d) {
        float lo = 1f - FEATHER;
        float hi = 1f + FEATHER;
        if (d <= lo) {
            return 1f;
        }
        if (d >= hi) {
            return 0f;
        }
        float t = (d - lo) / (hi - lo);
        return 1f - t * t * (3f - 2f * t);
    }

    static int mix(int sharp, int soft, float subjectWeight) {
        int v = Math.round(sharp * subjectWeight + soft * (1f - subjectWeight));
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /** Separable box blur with clamped edges, one pass horizontally and one vertically. */
    static int[] boxBlur(int[] argb, int w, int h, int radius) {
        int[] tmp = new int[w * h];
        int[] out = new int[w * h];
        int span = 2 * radius + 1;
        for (int y = 0; y < h; y++) {
            blurLine(argb, tmp, y * w, 1, w, radius, span);
        }
        for (int x = 0; x < w; x++) {
            blurLine(tmp, out, x, w, h, radius, span);
        }
        return out;
    }

    /** Blurs one line of pixels (stride step) in place from src to dst, per channel. */
    private static void blurLine(int[] src, int[] dst, int offset, int step, int length, int radius, int span) {
        int sr = 0;
        int sg = 0;
        int sb = 0;
        for (int k = -radius; k <= radius; k++) {
            int p = src[offset + clamp(k, length) * step];
            sr += (p >> 16) & 0xFF;
            sg += (p >> 8) & 0xFF;
            sb += p & 0xFF;
        }
        for (int i = 0; i < length; i++) {
            dst[offset + i * step] = 0xFF000000 | ((sr / span) << 16) | ((sg / span) << 8) | (sb / span);
            int add = src[offset + clamp(i + radius + 1, length) * step];
            int sub = src[offset + clamp(i - radius, length) * step];
            sr += ((add >> 16) & 0xFF) - ((sub >> 16) & 0xFF);
            sg += ((add >> 8) & 0xFF) - ((sub >> 8) & 0xFF);
            sb += (add & 0xFF) - (sub & 0xFF);
        }
    }

    private static int clamp(int i, int length) {
        return i < 0 ? 0 : (i >= length ? length - 1 : i);
    }
}
