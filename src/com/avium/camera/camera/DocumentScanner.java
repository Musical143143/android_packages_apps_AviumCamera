package com.avium.camera.camera;

/**
 * Finds a document in a grayscale frame and returns a flattened, top-down view of it.
 *
 * Pure Java on 8-bit luma, so it runs and is tested without Android. Detection assumes the
 * page is the largest bright region in the frame (or, failing that, the largest dark one) and
 * takes its four extreme corners. The warp is a homography from the page rectangle to the
 * detected quad, sampled bilinearly, then contrast-stretched for a scan look.
 */
public final class DocumentScanner {

    /** Detection runs on a grid of about this many pixels on its long side. */
    private static final int DETECT_GRID = 240;
    /** The page must cover at least this share of the frame. */
    private static final float MIN_PAGE_SHARE = 0.15f;
    /** The page region must fill at least this share of its own quad (holes are text). */
    private static final float MIN_FILL = 0.5f;
    /** Share of the way each corner moves toward the page centre. */
    private static final double INSET = 0.01;

    private DocumentScanner() {
    }

    /**
     * Returns the page corners in source pixels as {x0,y0, x1,y1, x2,y2, x3,y3}: top-left,
     * top-right, bottom-right, bottom-left. Null if no plausible page is found.
     */
    public static float[] detect(byte[] luma, int width, int height) {
        int step = Math.max(1, Math.max(width, height) / DETECT_GRID);
        int gw = width / step;
        int gh = height / step;
        if (gw < 8 || gh < 8) {
            return null;
        }
        int[] grid = new int[gw * gh];
        int[] hist = new int[256];
        for (int y = 0; y < gh; y++) {
            for (int x = 0; x < gw; x++) {
                int v = luma[(y * step) * width + (x * step)] & 0xFF;
                grid[y * gw + x] = v;
                hist[v]++;
            }
        }
        int threshold = otsu(hist, gw * gh);
        float[] corners = findPage(grid, gw, gh, threshold, true, width, height, step);
        if (corners == null) {
            corners = findPage(grid, gw, gh, threshold, false, width, height, step);
        }
        return corners;
    }

    /**
     * Warps the page into an {@code outW x outH} grayscale image. {@code corners} is in the
     * order returned by {@link #detect}. Output bytes are contrast-stretched.
     */
    public static byte[] warp(byte[] luma, int width, int height, float[] corners, int outW, int outH) {
        double[] h = homography(corners, outW, outH);
        byte[] out = new byte[outW * outH];
        int[] values = new int[outW * outH];
        int lo = 255;
        int hi = 0;
        for (int v = 0; v < outH; v++) {
            for (int u = 0; u < outW; u++) {
                double den = h[6] * u + h[7] * v + 1.0;
                double x = (h[0] * u + h[1] * v + h[2]) / den;
                double y = (h[3] * u + h[4] * v + h[5]) / den;
                int sample = sampleBilinear(luma, width, height, x, y);
                values[v * outW + u] = sample;
                if (sample < lo) {
                    lo = sample;
                }
                if (sample > hi) {
                    hi = sample;
                }
            }
        }
        int range = Math.max(1, hi - lo);
        for (int i = 0; i < values.length; i++) {
            int stretched = (values[i] - lo) * 255 / range;
            out[i] = (byte) Math.max(0, Math.min(255, stretched));
        }
        return out;
    }

    /** Returns the output size that keeps the page's proportions, capped at {@code maxSide}. */
    public static int[] outputSize(float[] c, int maxSide) {
        double top = dist(c[0], c[1], c[2], c[3]);
        double bottom = dist(c[6], c[7], c[4], c[5]);
        double left = dist(c[0], c[1], c[6], c[7]);
        double right = dist(c[2], c[3], c[4], c[5]);
        double w = Math.max(top, bottom);
        double hgt = Math.max(left, right);
        double scale = Math.min(1.0, maxSide / Math.max(w, hgt));
        return new int[] {Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(hgt * scale))};
    }

    private static float[] findPage(int[] grid, int gw, int gh, int threshold, boolean bright,
                                    int width, int height, int step) {
        boolean[] mask = new boolean[gw * gh];
        for (int i = 0; i < grid.length; i++) {
            mask[i] = bright ? grid[i] > threshold : grid[i] <= threshold;
        }
        int[] queue = new int[gw * gh];
        int[] region = new int[gw * gh];
        boolean[] seen = new boolean[gw * gh];
        int bestCount = 0;
        int[] best = null;
        for (int start = 0; start < mask.length; start++) {
            if (!mask[start] || seen[start]) {
                continue;
            }
            int head = 0;
            int tail = 0;
            queue[tail++] = start;
            seen[start] = true;
            int count = 0;
            while (head < tail) {
                int p = queue[head++];
                region[count++] = p;
                int x = p % gw;
                int y = p / gw;
                if (x > 0) tail = enqueue(p - 1, mask, seen, queue, tail);
                if (x < gw - 1) tail = enqueue(p + 1, mask, seen, queue, tail);
                if (y > 0) tail = enqueue(p - gw, mask, seen, queue, tail);
                if (y < gh - 1) tail = enqueue(p + gw, mask, seen, queue, tail);
            }
            if (count > bestCount) {
                bestCount = count;
                best = java.util.Arrays.copyOf(region, count);
            }
        }
        if (best == null || bestCount < MIN_PAGE_SHARE * gw * gh) {
            return null;
        }
        // Extreme points by x+y and x-y give the four corners of a convex-ish page.
        int tl = best[0];
        int br = best[0];
        int tr = best[0];
        int bl = best[0];
        long minS = Long.MAX_VALUE;
        long maxS = Long.MIN_VALUE;
        long maxD = Long.MIN_VALUE;
        long minD = Long.MAX_VALUE;
        for (int p : best) {
            long x = p % gw;
            long y = p / gw;
            long s = x + y;
            long d = x - y;
            if (s < minS) {
                minS = s;
                tl = p;
            }
            if (s > maxS) {
                maxS = s;
                br = p;
            }
            if (d > maxD) {
                maxD = d;
                tr = p;
            }
            if (d < minD) {
                minD = d;
                bl = p;
            }
        }
        float[] corners = new float[8];
        int[] order = {tl, tr, br, bl};
        for (int i = 0; i < 4; i++) {
            corners[2 * i] = (float) ((order[i] % gw) * step);
            corners[2 * i + 1] = (float) ((order[i] / gw) * step);
        }
        double quadArea = polygonArea(corners);
        if (quadArea < MIN_PAGE_SHARE * width * height) {
            return null;
        }
        double fill = bestCount * (double) step * step / quadArea;
        if (fill < MIN_FILL) {
            return null;
        }
        // Pull each corner 1% toward the centre so edge samples land on paper, not background.
        double cx = (corners[0] + corners[2] + corners[4] + corners[6]) / 4.0;
        double cy = (corners[1] + corners[3] + corners[5] + corners[7]) / 4.0;
        for (int i = 0; i < 4; i++) {
            corners[2 * i] = (float) (corners[2 * i] + (cx - corners[2 * i]) * INSET);
            corners[2 * i + 1] = (float) (corners[2 * i + 1] + (cy - corners[2 * i + 1]) * INSET);
            corners[2 * i] = Math.min(width - 1, Math.max(0, corners[2 * i]));
            corners[2 * i + 1] = Math.min(height - 1, Math.max(0, corners[2 * i + 1]));
        }
        return corners;
    }

    /** Adds {@code p} to the flood-fill queue if it is foreground and unseen; returns the new tail. */
    private static int enqueue(int p, boolean[] mask, boolean[] seen, int[] queue, int tail) {
        if (mask[p] && !seen[p]) {
            seen[p] = true;
            queue[tail] = p;
            return tail + 1;
        }
        return tail;
    }

    private static int otsu(int[] hist, int total) {
        double sum = 0;
        for (int i = 0; i < 256; i++) {
            sum += i * (double) hist[i];
        }
        double sumB = 0;
        int wB = 0;
        double bestVar = -1;
        int best = 127;
        for (int t = 0; t < 256; t++) {
            wB += hist[t];
            if (wB == 0) {
                continue;
            }
            int wF = total - wB;
            if (wF == 0) {
                break;
            }
            sumB += t * (double) hist[t];
            double mB = sumB / wB;
            double mF = (sum - sumB) / wF;
            double between = wB * (double) wF * (mB - mF) * (mB - mF);
            if (between > bestVar) {
                bestVar = between;
                best = t;
            }
        }
        return best;
    }

    private static double[] homography(float[] c, int outW, int outH) {
        // Solve for h so that (u,v) on the output rectangle maps to the source corner c.
        double[][] src = {{0, 0}, {outW - 1, 0}, {outW - 1, outH - 1}, {0, outH - 1}};
        double[][] a = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double u = src[i][0];
            double v = src[i][1];
            double x = c[2 * i];
            double y = c[2 * i + 1];
            a[2 * i] = new double[] {u, v, 1, 0, 0, 0, -x * u, -x * v, x};
            a[2 * i + 1] = new double[] {0, 0, 0, u, v, 1, -y * u, -y * v, y};
        }
        for (int col = 0; col < 8; col++) {
            int pivot = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) {
                    pivot = r;
                }
            }
            double[] tmp = a[col];
            a[col] = a[pivot];
            a[pivot] = tmp;
            double p = a[col][col];
            if (Math.abs(p) < 1e-12) {
                p = 1e-12;
            }
            for (int k = col; k < 9; k++) {
                a[col][k] /= p;
            }
            for (int r = 0; r < 8; r++) {
                if (r != col) {
                    double f = a[r][col];
                    for (int k = col; k < 9; k++) {
                        a[r][k] -= f * a[col][k];
                    }
                }
            }
        }
        double[] h = new double[8];
        for (int i = 0; i < 8; i++) {
            h[i] = a[i][8];
        }
        return h;
    }

    private static int sampleBilinear(byte[] luma, int width, int height, double x, double y) {
        if (x < 0 || y < 0 || x > width - 1 || y > height - 1) {
            return 255;
        }
        int x0 = (int) Math.floor(x);
        int y0 = (int) Math.floor(y);
        int x1 = Math.min(x0 + 1, width - 1);
        int y1 = Math.min(y0 + 1, height - 1);
        double fx = x - x0;
        double fy = y - y0;
        double top = (luma[y0 * width + x0] & 0xFF) * (1 - fx) + (luma[y0 * width + x1] & 0xFF) * fx;
        double bottom = (luma[y1 * width + x0] & 0xFF) * (1 - fx) + (luma[y1 * width + x1] & 0xFF) * fx;
        return (int) Math.round(top * (1 - fy) + bottom * fy);
    }

    private static double dist(double x0, double y0, double x1, double y1) {
        return Math.hypot(x1 - x0, y1 - y0);
    }

    private static double polygonArea(float[] c) {
        double sum = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            sum += c[2 * i] * c[2 * j + 1] - c[2 * j] * c[2 * i + 1];
        }
        return Math.abs(sum) / 2.0;
    }
}
