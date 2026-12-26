package com.avium.camera.camera;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java QR code decoder for a luma frame (model 2, versions 1-40).
 *
 * Pipeline: adaptive binarisation, finder-pattern search, perspective grid
 * from the three finders plus an alignment pattern, format-info decoding,
 * unmasking, Reed-Solomon error correction, and segment parsing (numeric,
 * alphanumeric, byte with ECI, but not Kanji). Returns null when nothing
 * decodes. Designed to run on a background thread.
 */
final class QrDecoder {
    /** Frames larger than this are box-downscaled to keep the integral image small. */
    private static final int MAX_PIXELS = 1_600_000;
    private static final String ALNUM = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";
    private static final int[] NUMERIC_BITS = {10, 12, 14};
    private static final int[] ALNUM_BITS = {9, 11, 13};
    private static final int[] BYTE_BITS = {8, 16, 16};
    /** Format EC bits (00=M, 01=L, 10=H, 11=Q) mapped to QrTables.EC_BLOCKS level index (L, M, Q, H). */
    private static final int[] EC_INDEX_FROM_FORMAT = {1, 0, 3, 2};
    private static final int MAX_FINDER_CANDIDATES = 6;
    private static final int MAX_CORNER_CANDIDATES = 60;
    private static final int TOP_VERSION_CANDIDATES = 6;
    /** How many times the alignment correspondence is repeated in the least-squares fit. */
    private static final int ALIGNMENT_WEIGHT = 4;
    /** Minimum matching modules (of 25) for an alignment-pattern candidate. */
    private static final int ALIGNMENT_MIN_MATCHES = 22;
    /** Minimum timing agreement (per mille) before the expensive far-corner search is attempted. */
    private static final int CORNER_SEARCH_MIN_SCORE = 850;

    private static final int[] GF_EXP = new int[512];
    private static final int[] GF_LOG = new int[256];
    /** FORMAT_CODES[data5] is the 15-bit format word (already XOR-masked) for that 5-bit value. */
    private static final int[] FORMAT_CODES = new int[32];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            GF_EXP[i] = x;
            GF_LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) {
                x ^= 0x11D;
            }
        }
        for (int i = 255; i < 512; i++) {
            GF_EXP[i] = GF_EXP[i - 255];
        }
        for (int d = 0; d < 32; d++) {
            int v = d << 10;
            for (int i = 14; i >= 10; i--) {
                if (((v >> i) & 1) != 0) {
                    v ^= 0x537 << (i - 10);
                }
            }
            FORMAT_CODES[d] = (((d << 10) | v) ^ 0x5412);
        }
    }

    private QrDecoder() {}

    /**
     * Decodes the first QR code found in a luma plane.
     *
     * @param luma tightly packed luma, w*h bytes
     * @return decoded text, or null
     */
    static String decode(byte[] luma, int w, int h) {
        int factor = 1;
        if ((long) w * h > MAX_PIXELS) {
            factor = (int) Math.ceil(Math.sqrt((double) w * h / MAX_PIXELS));
            byte[] small = downscale(luma, w, h, factor);
            w /= factor;
            h /= factor;
            luma = small;
        }
        boolean[] dark = binarize(luma, w, h);
        List<Finder> finders = findFinders(dark, w, h);
        if (finders.size() < 3) {
            return null;
        }
        int limit = Math.min(finders.size(), MAX_FINDER_CANDIDATES);
        for (int i = 0; i < limit; i++) {
            for (int j = i + 1; j < limit; j++) {
                for (int k = j + 1; k < limit; k++) {
                    String text = tryTriple(luma, dark, w, h, finders.get(i), finders.get(j), finders.get(k));
                    if (text != null) {
                        return text;
                    }
                }
            }
        }
        return null;
    }

    // ---------- Preprocessing ----------

    private static byte[] downscale(byte[] luma, int w, int h, int f) {
        int nw = w / f;
        int nh = h / f;
        byte[] out = new byte[nw * nh];
        for (int y = 0; y < nh; y++) {
            for (int x = 0; x < nw; x++) {
                int sum = 0;
                for (int dy = 0; dy < f; dy++) {
                    int row = (y * f + dy) * w + x * f;
                    for (int dx = 0; dx < f; dx++) {
                        sum += luma[row + dx] & 0xFF;
                    }
                }
                out[y * nw + x] = (byte) (sum / (f * f));
            }
        }
        return out;
    }

    /** Local-mean threshold: a pixel is dark when it is clearly darker than its neighbourhood. */
    private static boolean[] binarize(byte[] luma, int w, int h) {
        int stride = w + 1;
        int[] integral = new int[stride * (h + 1)];
        for (int y = 0; y < h; y++) {
            int rowSum = 0;
            for (int x = 0; x < w; x++) {
                rowSum += luma[y * w + x] & 0xFF;
                integral[(y + 1) * stride + x + 1] = integral[y * stride + x + 1] + rowSum;
            }
        }
        int r = Math.max(8, Math.min(w, h) / 12);
        boolean[] dark = new boolean[w * h];
        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - r);
            int y1 = Math.min(h - 1, y + r);
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - r);
                int x1 = Math.min(w - 1, x + r);
                int sum = integral[(y1 + 1) * stride + x1 + 1] - integral[y0 * stride + x1 + 1]
                        - integral[(y1 + 1) * stride + x0] + integral[y0 * stride + x0];
                int area = (x1 - x0 + 1) * (y1 - y0 + 1);
                int v = luma[y * w + x] & 0xFF;
                dark[y * w + x] = v * area < sum * 0.85;
            }
        }
        return dark;
    }

    // ---------- Finder patterns ----------

    private static final class Finder {
        double x;
        double y;
        double module;
        int hits = 1;
    }

    /** Runs measured along a line through a point; the run containing the origin is 'centre'. */
    private static final class Runs {
        final int[] len = new int[128];
        final int[] start = new int[128];
        final boolean[] dark = new boolean[128];
        int n;
        int centre;
    }

    private static List<Finder> findFinders(boolean[] dark, int w, int h) {
        List<Finder> found = new ArrayList<>();
        int[] len = new int[w + 1];
        int[] startX = new int[w + 1];
        boolean[] runDark = new boolean[w + 1];
        Runs scratch = new Runs();
        int rowStep = Math.max(1, h / 600);
        for (int y = 0; y < h; y += rowStep) {
            int base = y * w;
            int n = 0;
            boolean cur = dark[base];
            int start = 0;
            for (int x = 1; x < w; x++) {
                boolean v = dark[base + x];
                if (v != cur) {
                    len[n] = x - start;
                    startX[n] = start;
                    runDark[n] = cur;
                    n++;
                    cur = v;
                    start = x;
                }
            }
            len[n] = w - start;
            startX[n] = start;
            runDark[n] = cur;
            n++;

            for (int i = 0; i + 4 < n; i++) {
                if (!runDark[i]) {
                    continue;
                }
                int total = len[i] + len[i + 1] + len[i + 2] + len[i + 3] + len[i + 4];
                if (total < 7) {
                    continue;
                }
                double m = total / 7.0;
                int[] expect = {1, 1, 3, 1, 1};
                if (!ratioOk(len, i, expect, m)) {
                    continue;
                }
                double cx = startX[i + 2] + len[i + 2] / 2.0;
                int cxi = (int) Math.round(cx);
                if (!measure(dark, w, h, cxi, y, 0, 1, (int) (4 * m) + 3, scratch)) {
                    continue;
                }
                double t = patternCentre(scratch, expect, m);
                if (Double.isNaN(t)) {
                    continue;
                }
                addFinder(found, cx, y + t, m);
            }
        }
        found.sort((a, b) -> Integer.compare(b.hits, a.hits));
        return found;
    }

    private static void addFinder(List<Finder> found, double x, double y, double m) {
        for (Finder f : found) {
            double tol = 2.0 * Math.max(f.module, m);
            if (Math.abs(f.x - x) < tol && Math.abs(f.y - y) < tol) {
                f.x = (f.x * f.hits + x) / (f.hits + 1);
                f.y = (f.y * f.hits + y) / (f.hits + 1);
                f.module = (f.module * f.hits + m) / (f.hits + 1);
                f.hits++;
                return;
            }
        }
        Finder f = new Finder();
        f.x = x;
        f.y = y;
        f.module = m;
        found.add(f);
    }

    /** Checks a run sequence against expected module ratios with tolerance half a module per unit. */
    private static boolean ratioOk(int[] len, int off, int[] expect, double m) {
        for (int k = 0; k < expect.length; k++) {
            double e = expect[k] * m;
            if (Math.abs(len[off + k] - e) > 0.5 * e) {
                return false;
            }
        }
        return true;
    }

    /** Measures runs along a line of pixels centred on (x0,y0), stepping by (dx,dy) in [-reach, reach]. */
    private static boolean measure(boolean[] dark, int w, int h, int x0, int y0, int dx, int dy,
                                   int reach, Runs r) {
        int n = 0;
        int len = 0;
        boolean cur = false;
        int startT = -reach;
        for (int t = -reach; t <= reach; t++) {
            int px = x0 + t * dx;
            int py = y0 + t * dy;
            if (px < 0 || py < 0 || px >= w || py >= h) {
                return false;
            }
            boolean v = dark[py * w + px];
            if (t == -reach) {
                cur = v;
                len = 1;
                continue;
            }
            if (v == cur) {
                len++;
                continue;
            }
            if (n >= r.len.length) {
                return false;
            }
            r.len[n] = len;
            r.start[n] = startT;
            r.dark[n] = cur;
            n++;
            cur = v;
            startT = t;
            len = 1;
        }
        if (n >= r.len.length) {
            return false;
        }
        r.len[n] = len;
        r.start[n] = startT;
        r.dark[n] = cur;
        n++;
        r.n = n;
        r.centre = -1;
        for (int i = 0; i < n; i++) {
            if (r.start[i] <= 0 && 0 < r.start[i] + r.len[i]) {
                r.centre = i;
                break;
            }
        }
        return r.centre >= 0;
    }

    /**
     * Returns the centre (in run-offset units) of a pattern whose middle run contains the origin,
     * or NaN when the runs do not match the expected ratios.
     */
    private static double patternCentre(Runs r, int[] expect, double m) {
        int c = r.centre;
        int k = expect.length / 2;
        int off = c - k;
        if (off < 0 || off + expect.length > r.n || !r.dark[c]) {
            return Double.NaN;
        }
        for (int i = 0; i < expect.length; i++) {
            if (r.dark[off + i] != (i % 2 == 0)) {
                return Double.NaN;
            }
        }
        if (!ratioOk(r.len, off, expect, m)) {
            return Double.NaN;
        }
        int last = off + expect.length - 1;
        return (r.start[off] + r.start[last] + r.len[last]) / 2.0;
    }

    // ---------- Grid recovery ----------

    private static String tryTriple(byte[] luma, boolean[] dark, int w, int h, Finder a, Finder b, Finder c) {
        double[][] p = {{a.x, a.y}, {b.x, b.y}, {c.x, c.y}};
        // The corner (top-left) is the vertex whose angle is closest to 90 degrees.
        int tl = -1;
        double bestCos = Double.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            double[] v1 = vec(p[i], p[(i + 1) % 3]);
            double[] v2 = vec(p[i], p[(i + 2) % 3]);
            double cos = Math.abs(dot(v1, v2) / (len(v1) * len(v2) + 1e-9));
            if (cos < bestCos) {
                bestCos = cos;
                tl = i;
            }
        }
        double[] tlp = p[tl];
        double[] pp = p[(tl + 1) % 3];
        double[] qq = p[(tl + 2) % 3];
        double cross = cross(vec(tlp, pp), vec(tlp, qq));
        double[] tr = cross > 0 ? pp : qq;
        double[] bl = cross > 0 ? qq : pp;

        // Finder modules are measured wider than they are (blur and thresholding dilate dark regions),
        // so the distance-based size estimate is not reliable enough to pick the version on its own.
        // Instead, every version is scored by how well its affine grid puts the timing pattern on the
        // image, and the best few are tried in full.
        int[] bestVersions = new int[TOP_VERSION_CANDIDATES];
        int[] bestScores = new int[TOP_VERSION_CANDIDATES];
        java.util.Arrays.fill(bestScores, -1);
        for (int v = 1; v <= 40; v++) {
            int score = timingAffineScore(dark, w, h, tlp, tr, bl, v);
            for (int k = 0; k < TOP_VERSION_CANDIDATES; k++) {
                if (score > bestScores[k]) {
                    for (int j = TOP_VERSION_CANDIDATES - 1; j > k; j--) {
                        bestScores[j] = bestScores[j - 1];
                        bestVersions[j] = bestVersions[j - 1];
                    }
                    bestScores[k] = score;
                    bestVersions[k] = v;
                    break;
                }
            }
        }
        for (int k = 0; k < TOP_VERSION_CANDIDATES; k++) {
            if (bestScores[k] < 0) {
                continue;
            }
            String text = decodeGrid(luma, dark, w, h, tlp, tr, bl, bestVersions[k]);
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    /** Scores an affine grid hypothesis by how many timing modules sample as expected. */
    private static int timingAffineScore(boolean[] dark, int w, int h, double[] tl, double[] tr,
                                         double[] bl, int version) {
        int n = 4 * version + 17;
        double span = n - 7.0;
        int score = 0;
        for (int c = 8; c <= n - 9; c++) {
            double u = (c + 0.5 - 3.5) / span;
            double vRow = 3.0 / span;
            double px = tl[0] + u * (tr[0] - tl[0]) + vRow * (bl[0] - tl[0]);
            double py = tl[1] + u * (tr[1] - tl[1]) + vRow * (bl[1] - tl[1]);
            if (pixelDark(dark, w, h, px, py) == (c % 2 == 0)) {
                score++;
            }
            // Column 6: the same run of timing modules, running down the left side.
            double u2 = 3.0 / span;
            double v2 = (c + 0.5 - 3.5) / span;
            double qx = tl[0] + u2 * (tr[0] - tl[0]) + v2 * (bl[0] - tl[0]);
            double qy = tl[1] + u2 * (tr[1] - tl[1]) + v2 * (bl[1] - tl[1]);
            if (pixelDark(dark, w, h, qx, qy) == (c % 2 == 0)) {
                score++;
            }
        }
        // Normalised to a fraction (per mille) so that larger versions, which have more timing
        // modules, are not favoured.
        return score * 1000 / (2 * (n - 16));
    }

    private static boolean pixelDark(boolean[] dark, int w, int h, double x, double y) {
        int px = (int) Math.floor(x);
        int py = (int) Math.floor(y);
        if (px < 0 || py < 0 || px >= w || py >= h) {
            return false;
        }
        return dark[py * w + px];
    }

    private static String decodeGrid(byte[] luma, boolean[] dark, int w, int h, double[] tl, double[] tr,
                                     double[] bl, int version) {
        int n = 4 * version + 17;
        double moduleSize = dist(tl, tr) / (n - 7.0);

        // The homography is fitted to the three finder centres and to the measured edges of the timing
        // patterns, which lie in every version and cross the image at known module positions.
        List<double[]> pts = timingCorrespondences(luma, w, h, tl, tr, bl, n);
        double[] hm = leastSquaresHomography(pts);
        if (hm == null) {
            return null;
        }
        // The module size is taken from the fitted grid, not from the (blur-inflated) finder widths.
        moduleSize = dist(apply(hm, 3.5, 3.5), apply(hm, 4.5, 3.5));
        if (version >= 2) {
            // The alignment pattern pins down the far corner, which the timing edges cannot reach.
            int[] positions = QrTables.ALIGNMENT[version - 1];
            int c = positions[positions.length - 1];
            double[] predicted = apply(hm, c + 0.5, c + 0.5);
            double[] found = findAlignment(dark, w, h, predicted, moduleSize);
            if (found != null) {
                for (int k = 0; k < ALIGNMENT_WEIGHT; k++) {
                    pts.add(new double[] {c + 0.5, c + 0.5, found[0], found[1]});
                }
                double[] refined = leastSquaresHomography(pts);
                if (refined != null) {
                    hm = refined;
                }
            }
        }
        String text = readSymbol(dark, w, h, hm, n, version);
        if (text != null) {
            return text;
        }
        // The far corner is the least constrained part of the fit. Try small offsets there, letting the
        // Reed-Solomon check decide; only for symbols whose timing pattern already matches well.
        if (timingAffineScore(dark, w, h, tl, tr, bl, version) < CORNER_SEARCH_MIN_SCORE) {
            return null;
        }
        List<double[]> base = timingCorrespondences(luma, w, h, tl, tr, bl, n);
        double[] far = apply(hm, n - 3.5, n - 3.5);
        int steps = 4;
        for (int iy = -steps; iy <= steps; iy++) {
            for (int ix = -steps; ix <= steps; ix++) {
                List<double[]> trial = new ArrayList<>(base);
                double ox = far[0] + ix * moduleSize / (2.0 * steps);
                double oy = far[1] + iy * moduleSize / (2.0 * steps);
                for (int k = 0; k < ALIGNMENT_WEIGHT; k++) {
                    trial.add(new double[] {n - 3.5, n - 3.5, ox, oy});
                }
                double[] trialHm = leastSquaresHomography(trial);
                if (trialHm == null) {
                    continue;
                }
                text = readSymbol(dark, w, h, trialHm, n, version);
                if (text != null) {
                    return text;
                }
            }
        }
        return null;
    }

    /**
     * Fits the module-to-image homography to the three finder centres plus the sub-pixel positions of
     * the timing-pattern edges along row 6 and column 6. Returns null if the fit is degenerate.
     */
    private static List<double[]> timingCorrespondences(byte[] luma, int w, int h, double[] tl, double[] tr,
                                                        double[] bl, int n) {
        List<double[]> pts = new ArrayList<>(); // {mx, my, ix, iy}
        pts.add(new double[] {3.5, 3.5, tl[0], tl[1]});
        pts.add(new double[] {n - 3.5, 3.5, tr[0], tr[1]});
        pts.add(new double[] {3.5, n - 3.5, bl[0], bl[1]});

        double span = n - 7.0;
        double[] ux = {(tr[0] - tl[0]) / span, (tr[1] - tl[1]) / span};   // image step per module along x
        double[] uy = {(bl[0] - tl[0]) / span, (bl[1] - tl[1]) / span};   // image step per module along y
        double unitX = Math.hypot(ux[0], ux[1]);
        double unitY = Math.hypot(uy[0], uy[1]);
        double moduleSize = dist(tl, tr) / span;
        double radius = 0.6 * moduleSize;
        for (int k = 8; k <= n - 9; k++) {
            // Row 6: the edge between columns k-1 and k, at module row 6.5.
            double mx = k;
            double my = 6.5;
            double px = tl[0] + (mx - 3.5) * ux[0] + (my - 3.5) * uy[0];
            double py = tl[1] + (mx - 3.5) * ux[1] + (my - 3.5) * uy[1];
            double[] edge = findEdge(luma, w, h, px, py, ux[0] / unitX, ux[1] / unitX, radius);
            if (edge != null) {
                pts.add(new double[] {mx, my, edge[0], edge[1]});
            }
            // Column 6: the edge between rows k-1 and k, at module column 6.5.
            mx = 6.5;
            my = k;
            px = tl[0] + (mx - 3.5) * ux[0] + (my - 3.5) * uy[0];
            py = tl[1] + (mx - 3.5) * ux[1] + (my - 3.5) * uy[1];
            edge = findEdge(luma, w, h, px, py, uy[0] / unitY, uy[1] / unitY, radius);
            if (edge != null) {
                pts.add(new double[] {mx, my, edge[0], edge[1]});
            }
        }
        return pts;
    }

    /** Applies a homography to a module-space point. */
    private static double[] apply(double[] hm, double x, double y) {
        double d = hm[6] * x + hm[7] * y + 1;
        return new double[] {(hm[0] * x + hm[1] * y + hm[2]) / d, (hm[3] * x + hm[4] * y + hm[5]) / d};
    }

    /**
     * Finds the dark/light edge nearest to (px,py) along the unit direction (dx,dy), to sub-pixel
     * precision, by locating the mid-level crossing. Returns {x,y} or null when the edge has too
     * little contrast.
     */
    private static double[] findEdge(byte[] luma, int w, int h, double px, double py, double dx, double dy,
                                     double radius) {
        int steps = (int) Math.ceil(radius * 4);
        double[] values = new double[2 * steps + 1];
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (int i = -steps; i <= steps; i++) {
            double t = i * 0.25;
            double v = bilinear(luma, w, h, px + t * dx, py + t * dy);
            if (v < 0) {
                return null;
            }
            values[i + steps] = v;
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        if (max - min < 40) {
            return null;
        }
        double mid = (min + max) / 2;
        double bestT = Double.NaN;
        for (int i = -steps; i < steps; i++) {
            double a = values[i + steps] - mid;
            double b = values[i + steps + 1] - mid;
            if ((a < 0) != (b < 0)) {
                double t = (i + a / (a - b)) * 0.25;
                if (Double.isNaN(bestT) || Math.abs(t) < Math.abs(bestT)) {
                    bestT = t;
                }
            }
        }
        if (Double.isNaN(bestT)) {
            return null;
        }
        return new double[] {px + bestT * dx, py + bestT * dy};
    }

    /** Bilinear luma lookup; returns -1 outside the image. */
    private static double bilinear(byte[] luma, int w, int h, double x, double y) {
        if (x < 0 || y < 0 || x > w - 1 || y > h - 1) {
            return -1;
        }
        int x0 = (int) x;
        int y0 = (int) y;
        int x1 = Math.min(x0 + 1, w - 1);
        int y1 = Math.min(y0 + 1, h - 1);
        double fx = x - x0;
        double fy = y - y0;
        double a = luma[y0 * w + x0] & 0xFF;
        double b = luma[y0 * w + x1] & 0xFF;
        double c = luma[y1 * w + x0] & 0xFF;
        double d = luma[y1 * w + x1] & 0xFF;
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy;
    }

    /**
     * Least-squares homography from module coordinates to image coordinates (DLT normal equations).
     * Returns the 8 parameters h0..h7 with h8 = 1, or null if the system is singular.
     */
    private static double[] leastSquaresHomography(List<double[]> pts) {
        double[][] ata = new double[8][9]; // augmented: A^T A | A^T b
        for (double[] p : pts) {
            double x = p[0];
            double y = p[1];
            double u = p[2];
            double v = p[3];
            double[][] rows = {
                    {x, y, 1, 0, 0, 0, -x * u, -y * u},
                    {0, 0, 0, x, y, 1, -x * v, -y * v}};
            double[] rhs = {u, v};
            for (int r = 0; r < 2; r++) {
                for (int i = 0; i < 8; i++) {
                    for (int j = 0; j < 8; j++) {
                        ata[i][j] += rows[r][i] * rows[r][j];
                    }
                    ata[i][8] += rows[r][i] * rhs[r];
                }
            }
        }
        for (int col = 0; col < 8; col++) {
            int pivot = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(ata[r][col]) > Math.abs(ata[pivot][col])) {
                    pivot = r;
                }
            }
            if (Math.abs(ata[pivot][col]) < 1e-12) {
                return null;
            }
            double[] tmp = ata[col];
            ata[col] = ata[pivot];
            ata[pivot] = tmp;
            double div = ata[col][col];
            for (int k = col; k < 9; k++) {
                ata[col][k] /= div;
            }
            for (int r = 0; r < 8; r++) {
                if (r != col && ata[r][col] != 0) {
                    double f = ata[r][col];
                    for (int k = col; k < 9; k++) {
                        ata[r][k] -= f * ata[col][k];
                    }
                }
            }
        }
        double[] hm = new double[8];
        for (int i = 0; i < 8; i++) {
            hm[i] = ata[i][8];
        }
        return hm;
    }

    /** Reads format info, unmasks the data modules, corrects errors and parses the segments. */
    private static String readSymbol(boolean[] dark, int w, int h, double[] hm, int n, int version) {
        int formatData = readFormat(dark, w, h, hm, n);
        if (formatData < 0) {
            return null;
        }
        int ecIndex = EC_INDEX_FROM_FORMAT[formatData >> 3];
        int mask = formatData & 7;

        boolean[] fn = functionMask(version, n);
        int[][] blocks = blockLayout(version, ecIndex);
        int dataCount = 0;
        for (int[] g : blocks) {
            dataCount += g[0] * g[1];
        }
        int totalCodewords = 0;
        for (int[] g : blocks) {
            totalCodewords += g[0] * (g[1] + g[2]);
        }

        byte[] codewords = new byte[totalCodewords];
        int bitsWanted = totalCodewords * 8;
        int bitIndex = 0;
        int col = n - 1;
        boolean up = true;
        while (col > 0 && bitIndex < bitsWanted) {
            if (col == 6) {
                col--;
            }
            for (int i = 0; i < n && bitIndex < bitsWanted; i++) {
                int row = up ? n - 1 - i : i;
                for (int c = 0; c < 2 && bitIndex < bitsWanted; c++) {
                    int cc = col - c;
                    if (fn[row * n + cc]) {
                        continue;
                    }
                    boolean bit = sample(dark, w, h, hm, cc, row) ^ maskBit(mask, row, cc);
                    if (bit) {
                        codewords[bitIndex >> 3] |= (byte) (0x80 >> (bitIndex & 7));
                    }
                    bitIndex++;
                }
            }
            up = !up;
            col -= 2;
        }

        byte[] data = deinterleave(codewords, blocks);
        if (data == null) {
            return null;
        }
        return parse(data, version);
    }

    /** Returns the 5-bit format data (EC level << 3 | mask), or -1 when both copies are unreadable. */
    private static int readFormat(boolean[] dark, int w, int h, double[] hm, int n) {
        int[][] copy1 = {
                {8, 0}, {8, 1}, {8, 2}, {8, 3}, {8, 4}, {8, 5}, {8, 7}, {8, 8},
                {7, 8}, {5, 8}, {4, 8}, {3, 8}, {2, 8}, {1, 8}, {0, 8}};
        int[][] copy2 = new int[15][];
        for (int i = 0; i < 7; i++) {
            copy2[i] = new int[] {n - 1 - i, 8};
        }
        for (int i = 0; i < 8; i++) {
            copy2[7 + i] = new int[] {8, n - 8 + i};
        }
        int raw1 = readBits(dark, w, h, hm, copy1);
        int raw2 = readBits(dark, w, h, hm, copy2);
        int best1 = bestFormat(raw1);
        int best2 = bestFormat(raw2);
        if (best1 < 0 && best2 < 0) {
            return -1;
        }
        return best1 >= 0 ? best1 : best2;
    }

    private static int readBits(boolean[] dark, int w, int h, double[] hm, int[][] coords) {
        int value = 0;
        for (int i = 0; i < coords.length; i++) {
            if (sample(dark, w, h, hm, coords[i][1], coords[i][0])) {
                value |= 1 << (14 - i);
            }
        }
        return value;
    }

    private static int bestFormat(int raw) {
        int best = -1;
        int bestDist = 4;
        for (int d = 0; d < 32; d++) {
            int dist = Integer.bitCount(raw ^ FORMAT_CODES[d]);
            if (dist < bestDist) {
                bestDist = dist;
                best = d;
            }
        }
        return best;
    }

    private static boolean sample(boolean[] dark, int w, int h, double[] hm, int col, int row) {
        double d = hm[6] * (col + 0.5) + hm[7] * (row + 0.5) + 1;
        int px = (int) Math.floor((hm[0] * (col + 0.5) + hm[1] * (row + 0.5) + hm[2]) / d);
        int py = (int) Math.floor((hm[3] * (col + 0.5) + hm[4] * (row + 0.5) + hm[5]) / d);
        if (px < 0 || py < 0 || px >= w || py >= h) {
            return false;
        }
        return dark[py * w + px];
    }

    /** Alignment search near the predicted centre; returns the best match or null. */
    private static double[] findAlignment(boolean[] dark, int w, int h, double[] predicted,
                                          double module) {
        int radius = (int) Math.ceil(4 * module) + 2;
        int cx = (int) Math.round(predicted[0]);
        int cy = (int) Math.round(predicted[1]);
        // The 5-module pattern extends 2.5 modules from its centre, so the window must reach past that.
        int reach = (int) Math.ceil(3 * module) + 3;
        Runs hr = new Runs();
        Runs vr = new Runs();
        int[] expect = {1, 1, 1, 1, 1};
        double[] best = null;
        double bestDist = Double.MAX_VALUE;
        for (int y = cy - radius; y <= cy + radius; y++) {
            for (int x = cx - radius; x <= cx + radius; x++) {
                if (x < 0 || y < 0 || x >= w || y >= h || !dark[y * w + x]) {
                    continue;
                }
                if (!measure(dark, w, h, x, y, 1, 0, reach, hr)) {
                    continue;
                }
                double tx = patternCentre(hr, expect, module);
                if (Double.isNaN(tx)) {
                    continue;
                }
                if (!measure(dark, w, h, x, y, 0, 1, reach, vr)) {
                    continue;
                }
                double ty = patternCentre(vr, expect, module);
                if (Double.isNaN(ty)) {
                    continue;
                }
                double px = x + tx;
                double py = y + ty;
                // Only well-matched 5x5 patterns qualify; of those, the one nearest the prediction wins.
                if (localPatternScore(dark, w, h, px, py, module) < ALIGNMENT_MIN_MATCHES) {
                    continue;
                }
                double d = Math.hypot(px - predicted[0], py - predicted[1]);
                if (d < bestDist) {
                    bestDist = d;
                    best = new double[] {px, py};
                }
            }
        }
        return best;
    }

    /** Counts how many of the 25 modules around a candidate alignment centre match the pattern. */
    private static int localPatternScore(boolean[] dark, int w, int h, double cx, double cy, double module) {
        int score = 0;
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                boolean expected = Math.max(Math.abs(dx), Math.abs(dy)) % 2 == 0;
                if (pixelDark(dark, w, h, cx + dx * module, cy + dy * module) == expected) {
                    score++;
                }
            }
        }
        return score;
    }

    /** Marks finder, separator, timing, alignment, format and version modules as non-data. */
    private static boolean[] functionMask(int version, int n) {
        boolean[] fn = new boolean[n * n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                boolean finder = (i <= 8 && j <= 8) || (i <= 8 && j >= n - 8) || (i >= n - 8 && j <= 8);
                if (finder || i == 6 || j == 6) {
                    fn[i * n + j] = true;
                }
            }
        }
        if (version >= 2) {
            int[] pos = QrTables.ALIGNMENT[version - 1];
            int last = pos[pos.length - 1];
            for (int ax : pos) {
                for (int ay : pos) {
                    boolean overlapsFinder = (ax == 6 && ay == 6) || (ax == 6 && ay == last)
                            || (ax == last && ay == 6);
                    if (overlapsFinder) {
                        continue;
                    }
                    for (int dy = -2; dy <= 2; dy++) {
                        for (int dx = -2; dx <= 2; dx++) {
                            fn[(ay + dy) * n + (ax + dx)] = true;
                        }
                    }
                }
            }
        }
        if (version >= 7) {
            for (int i = 0; i < 6; i++) {
                for (int j = 0; j < 3; j++) {
                    fn[i * n + (n - 11 + j)] = true;
                    fn[(n - 11 + j) * n + i] = true;
                }
            }
        }
        return fn;
    }

    private static boolean maskBit(int mask, int r, int c) {
        switch (mask) {
            case 0:
                return ((r + c) & 1) == 0;
            case 1:
                return (r & 1) == 0;
            case 2:
                return c % 3 == 0;
            case 3:
                return (r + c) % 3 == 0;
            case 4:
                return (((r / 2) + (c / 3)) & 1) == 0;
            case 5:
                return (r * c) % 2 + (r * c) % 3 == 0;
            case 6:
                return (((r * c) % 2) + ((r * c) % 3)) % 2 == 0;
            default:
                return ((((r + c) % 2) + ((r * c) % 3)) % 2) == 0;
        }
    }

    /** Returns {count, dataPerBlock, ecPerBlock} groups for the version and EC level. */
    private static int[][] blockLayout(int version, int ecIndex) {
        int[] flat = QrTables.EC_BLOCKS[version - 1][ecIndex];
        int[][] groups = new int[flat.length / 3][];
        for (int g = 0; g < groups.length; g++) {
            int count = flat[g * 3];
            int total = flat[g * 3 + 1];
            int data = flat[g * 3 + 2];
            groups[g] = new int[] {count, data, total - data};
        }
        return groups;
    }

    /** De-interleaves data and EC codewords into blocks, corrects each, and returns the joined data. */
    private static byte[] deinterleave(byte[] cw, int[][] groups) {
        List<int[]> blocks = new ArrayList<>();
        for (int[] g : groups) {
            for (int i = 0; i < g[0]; i++) {
                blocks.add(new int[] {g[1], g[2]});
            }
        }
        int maxData = 0;
        int maxEc = 0;
        for (int[] b : blocks) {
            maxData = Math.max(maxData, b[0]);
            maxEc = Math.max(maxEc, b[1]);
        }
        int[][] blockBytes = new int[blocks.size()][];
        for (int i = 0; i < blocks.size(); i++) {
            blockBytes[i] = new int[blocks.get(i)[0] + blocks.get(i)[1]];
        }
        int pos = 0;
        for (int i = 0; i < maxData; i++) {
            for (int b = 0; b < blocks.size(); b++) {
                if (i < blocks.get(b)[0]) {
                    blockBytes[b][i] = cw[pos++] & 0xFF;
                }
            }
        }
        for (int i = 0; i < maxEc; i++) {
            for (int b = 0; b < blocks.size(); b++) {
                if (i < blocks.get(b)[1]) {
                    blockBytes[b][blocks.get(b)[0] + i] = cw[pos++] & 0xFF;
                }
            }
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (int b = 0; b < blocks.size(); b++) {
            int dataLen = blocks.get(b)[0];
            if (!rsCorrect(blockBytes[b], blockBytes[b].length, blocks.get(b)[1])) {
                return null;
            }
            for (int i = 0; i < dataLen; i++) {
                out.write(blockBytes[b][i]);
            }
        }
        return out.toByteArray();
    }

    // ---------- Reed-Solomon over GF(256), first consecutive root 0 ----------

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) {
            return 0;
        }
        return GF_EXP[GF_LOG[a] + GF_LOG[b]];
    }

    private static int gfDiv(int a, int b) {
        if (a == 0) {
            return 0;
        }
        return GF_EXP[(GF_LOG[a] - GF_LOG[b] + 255) % 255];
    }

    /**
     * Corrects up to ecLen/2 errors in a codeword block (data first, then EC) in place.
     * Returns false when the block is not correctable.
     */
    static boolean rsCorrect(int[] cw, int total, int ecLen) {
        int[] synd = new int[ecLen];
        boolean anyError = false;
        for (int j = 0; j < ecLen; j++) {
            int s = 0;
            int x = GF_EXP[j];
            for (int i = 0; i < total; i++) {
                s = gfMul(s, x) ^ cw[i];
            }
            synd[j] = s;
            anyError |= s != 0;
        }
        if (!anyError) {
            return true;
        }

        int[] lambda = new int[ecLen + 1];
        int[] prev = new int[ecLen + 1];
        lambda[0] = 1;
        prev[0] = 1;
        int l = 0;
        int m = 1;
        int b = 1;
        for (int nIdx = 0; nIdx < ecLen; nIdx++) {
            int d = synd[nIdx];
            for (int i = 1; i <= l; i++) {
                d ^= gfMul(lambda[i], synd[nIdx - i]);
            }
            if (d == 0) {
                m++;
                continue;
            }
            int[] t = lambda.clone();
            int coef = gfDiv(d, b);
            for (int i = 0; i + m <= ecLen; i++) {
                lambda[i + m] ^= gfMul(coef, prev[i]);
            }
            if (2 * l <= nIdx) {
                l = nIdx + 1 - l;
                prev = t;
                b = d;
                m = 1;
            } else {
                m++;
            }
        }
        if (l > ecLen / 2) {
            return false;
        }

        int[] errorIndex = new int[l];
        int found = 0;
        for (int i = 0; i < total; i++) {
            int deg = total - 1 - i;
            int xInv = GF_EXP[(255 - deg % 255) % 255];
            int s = 0;
            for (int k = l; k >= 0; k--) {
                s = gfMul(s, xInv) ^ lambda[k];
            }
            if (s == 0) {
                if (found >= l) {
                    return false;
                }
                errorIndex[found++] = i;
            }
        }
        if (found != l) {
            return false;
        }

        int[] omega = new int[ecLen];
        for (int k = 0; k < ecLen; k++) {
            int acc = 0;
            for (int j = 0; j <= Math.min(k, l); j++) {
                acc ^= gfMul(lambda[j], synd[k - j]);
            }
            omega[k] = acc;
        }
        for (int e : errorIndex) {
            int deg = total - 1 - e;
            int x = GF_EXP[deg % 255];
            int xInv = GF_EXP[(255 - deg % 255) % 255];
            int om = 0;
            for (int k = ecLen - 1; k >= 0; k--) {
                om = gfMul(om, xInv) ^ omega[k];
            }
            int deriv = 0;
            int power = 1;
            for (int k = 1; k <= l; k += 2) {
                deriv ^= gfMul(lambda[k], power);
                power = gfMul(power, gfMul(xInv, xInv));
            }
            if (deriv == 0) {
                return false;
            }
            cw[e] ^= gfMul(x, gfDiv(om, deriv));
        }

        for (int j = 0; j < ecLen; j++) {
            int s = 0;
            int x = GF_EXP[j];
            for (int i = 0; i < total; i++) {
                s = gfMul(s, x) ^ cw[i];
            }
            if (s != 0) {
                return false;
            }
        }
        return true;
    }

    // ---------- Segment parsing ----------

    private static String parse(byte[] data, int version) {
        int group = version <= 9 ? 0 : (version <= 26 ? 1 : 2);
        int totalBits = data.length * 8;
        int[] pos = {0};
        StringBuilder sb = new StringBuilder();
        Charset eci = null;
        while (totalBits - pos[0] >= 4) {
            int mode = readBits(data, pos, 4);
            if (mode == 0) {
                break;
            }
            switch (mode) {
                case 0x7: {
                    int first = readBits(data, pos, 8);
                    if (first < 0) {
                        return null;
                    }
                    int value;
                    if ((first & 0x80) == 0) {
                        value = first;
                    } else if ((first & 0xC0) == 0x80) {
                        value = ((first & 0x3F) << 8) | readBits(data, pos, 8);
                    } else if ((first & 0xE0) == 0xC0) {
                        value = ((first & 0x1F) << 16) | (readBits(data, pos, 8) << 8)
                                | readBits(data, pos, 8);
                    } else {
                        return null;
                    }
                    if (value == 3) {
                        eci = StandardCharsets.ISO_8859_1;
                    } else if (value == 26) {
                        eci = StandardCharsets.UTF_8;
                    } else {
                        return null;
                    }
                    break;
                }
                case 0x1: {
                    int count = readBits(data, pos, NUMERIC_BITS[group]);
                    if (count < 0) {
                        return null;
                    }
                    while (count >= 3) {
                        int v = readBits(data, pos, 10);
                        if (v < 0 || v > 999) {
                            return null;
                        }
                        sb.append((char) ('0' + v / 100)).append((char) ('0' + v / 10 % 10))
                                .append((char) ('0' + v % 10));
                        count -= 3;
                    }
                    if (count == 2) {
                        int v = readBits(data, pos, 7);
                        if (v < 0 || v > 99) {
                            return null;
                        }
                        sb.append((char) ('0' + v / 10)).append((char) ('0' + v % 10));
                    } else if (count == 1) {
                        int v = readBits(data, pos, 4);
                        if (v < 0 || v > 9) {
                            return null;
                        }
                        sb.append((char) ('0' + v));
                    }
                    break;
                }
                case 0x2: {
                    int count = readBits(data, pos, ALNUM_BITS[group]);
                    if (count < 0) {
                        return null;
                    }
                    while (count >= 2) {
                        int v = readBits(data, pos, 11);
                        if (v < 0 || v >= 45 * 45) {
                            return null;
                        }
                        sb.append(ALNUM.charAt(v / 45)).append(ALNUM.charAt(v % 45));
                        count -= 2;
                    }
                    if (count == 1) {
                        int v = readBits(data, pos, 6);
                        if (v < 0 || v >= 45) {
                            return null;
                        }
                        sb.append(ALNUM.charAt(v));
                    }
                    break;
                }
                case 0x4: {
                    int count = readBits(data, pos, BYTE_BITS[group]);
                    if (count < 0) {
                        return null;
                    }
                    byte[] buf = new byte[count];
                    for (int i = 0; i < count; i++) {
                        int v = readBits(data, pos, 8);
                        if (v < 0) {
                            return null;
                        }
                        buf[i] = (byte) v;
                    }
                    sb.append(decodeBytes(buf, eci));
                    break;
                }
                default:
                    // Kanji and other modes are not supported.
                    return null;
            }
        }
        return sb.toString();
    }

    private static int readBits(byte[] data, int[] pos, int count) {
        if (pos[0] + count > data.length * 8) {
            return -1;
        }
        int v = 0;
        for (int i = 0; i < count; i++) {
            int bit = (data[pos[0] >> 3] >> (7 - (pos[0] & 7))) & 1;
            v = (v << 1) | bit;
            pos[0]++;
        }
        return v;
    }

    private static String decodeBytes(byte[] buf, Charset eci) {
        if (eci != null) {
            return new String(buf, eci);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(buf)).toString();
        } catch (CharacterCodingException e) {
            return new String(buf, StandardCharsets.ISO_8859_1);
        }
    }

    // ---------- Small vector helpers ----------

    private static double[] vec(double[] from, double[] to) {
        return new double[] {to[0] - from[0], to[1] - from[1]};
    }

    private static double dot(double[] a, double[] b) {
        return a[0] * b[0] + a[1] * b[1];
    }

    private static double cross(double[] a, double[] b) {
        return a[0] * b[1] - a[1] * b[0];
    }

    private static double len(double[] v) {
        return Math.hypot(v[0], v[1]);
    }

    private static double dist(double[] a, double[] b) {
        return Math.hypot(a[0] - b[0], a[1] - b[1]);
    }

    /** Solves the 8-parameter homography mapping (sx,sy) to (dx,dy). Returns null if degenerate. */
    private static double[] solveHomography(double[] sx, double[] sy, double[] dx, double[] dy) {
        double[][] a = new double[8][9];
        for (int i = 0; i < 4; i++) {
            double x = sx[i];
            double y = sy[i];
            double u = dx[i];
            double v = dy[i];
            a[2 * i] = new double[] {x, y, 1, 0, 0, 0, -x * u, -y * u, u};
            a[2 * i + 1] = new double[] {0, 0, 0, x, y, 1, -x * v, -y * v, v};
        }
        for (int col = 0; col < 8; col++) {
            int pivot = col;
            for (int r = col + 1; r < 8; r++) {
                if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) {
                    pivot = r;
                }
            }
            if (Math.abs(a[pivot][col]) < 1e-12) {
                return null;
            }
            double[] tmp = a[col];
            a[col] = a[pivot];
            a[pivot] = tmp;
            double div = a[col][col];
            for (int k = col; k < 9; k++) {
                a[col][k] /= div;
            }
            for (int r = 0; r < 8; r++) {
                if (r != col && a[r][col] != 0) {
                    double f = a[r][col];
                    for (int k = col; k < 9; k++) {
                        a[r][k] -= f * a[col][k];
                    }
                }
            }
        }
        double[] hm = new double[8];
        for (int i = 0; i < 8; i++) {
            hm[i] = a[i][8];
        }
        return hm;
    }
}
