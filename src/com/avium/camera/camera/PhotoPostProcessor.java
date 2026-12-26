package com.avium.camera.camera;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Applies document flattening, a colour filter and an optional watermark to an encoded JPEG.
 *
 * Order: upright, then document flattening (if asked and a page is found), then filter, then
 * watermark. The camera JPEG keeps its orientation in EXIF and re-encoding drops EXIF, so the
 * pixels are rotated here and the output is upright without an orientation tag. If a bitmap
 * cannot be allocated, the original bytes are returned: a low-memory device loses the effect,
 * not the photo.
 */
final class PhotoPostProcessor {

    private static final String TAG = "AviumPost";
    private static final int JPEG_QUALITY = 95;
    /** Longest side of a flattened document. Keeps memory bounded on 12 MP frames. */
    private static final int MAX_SCAN_SIDE = 2400;

    static final class Options {
        final PhotoFilter filter;
        final boolean watermark;
        /** Clockwise degrees to make the pixels upright: 0, 90, 180 or 270. */
        final int rotation;
        /** Flatten the page into a scan when one is found. */
        final boolean documentScan;
        /** Face to keep sharp in portrait mode (upright-normalised), or null for no portrait effect. */
        final PortraitComposer.Face portrait;

        Options(PhotoFilter filter, boolean watermark, int rotation, boolean documentScan,
                PortraitComposer.Face portrait) {
            this.filter = filter;
            this.watermark = watermark;
            this.rotation = rotation;
            this.documentScan = documentScan;
            this.portrait = portrait;
        }

        boolean isIdentity() {
            return filter == PhotoFilter.NONE && !watermark && rotation == 0 && !documentScan
                    && portrait == null;
        }
    }

    private PhotoPostProcessor() {
    }

    static byte[] process(byte[] jpeg, Options options) {
        if (options.isIdentity()) {
            return jpeg;
        }
        Bitmap source = null;
        Bitmap oriented = null;
        Bitmap flattened = null;
        Bitmap output = null;
        Bitmap portrait = null;
        try {
            source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (source == null) {
                return jpeg;
            }
            oriented = rotate(source, options.rotation);
            Bitmap base = oriented;
            if (options.documentScan) {
                flattened = flatten(oriented);
                if (flattened != null) {
                    base = flattened;
                }
            } else if (options.portrait != null) {
                portrait = applyPortrait(oriented, options.portrait);
                if (portrait != null) {
                    base = portrait;
                }
            }
            output = Bitmap.createBitmap(base.getWidth(), base.getHeight(), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(output);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            ColorMatrix matrix = options.filter.matrix();
            if (matrix != null) {
                paint.setColorFilter(new ColorMatrixColorFilter(matrix));
            }
            canvas.drawBitmap(base, 0, 0, paint);
            if (options.watermark) {
                drawWatermark(canvas, output.getWidth(), output.getHeight());
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream(jpeg.length);
            output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
            return out.toByteArray();
        } catch (OutOfMemoryError e) {
            Log.w(TAG, "Not enough memory to process the photo; saving it unchanged");
            return jpeg;
        } finally {
            recycle(output);
            recycle(flattened);
            recycle(portrait);
            if (oriented != source) {
                recycle(oriented);
            }
            recycle(source);
        }
    }

    /**
     * Keeps the subject ellipse around the face sharp and blurs the rest. The blur is computed at a
     * quarter of the resolution and scaled back up, so memory stays near two full-size pixel arrays.
     * Returns null if it cannot run; the caller then keeps the unblurred photo.
     */
    private static Bitmap applyPortrait(Bitmap oriented, PortraitComposer.Face face) {
        int w = oriented.getWidth();
        int h = oriented.getHeight();
        int dw = Math.max(1, w / 4);
        int dh = Math.max(1, h / 4);
        Bitmap small = null;
        Bitmap softSmall = null;
        Bitmap soft = null;
        try {
            small = Bitmap.createScaledBitmap(oriented, dw, dh, true);
            int[] smallPixels = new int[dw * dh];
            small.getPixels(smallPixels, 0, dw, 0, 0, dw, dh);
            int[] blurred = PortraitComposer.boxBlur(smallPixels, dw, dh, Math.max(2, dw / 40));
            softSmall = Bitmap.createBitmap(blurred, dw, dh, Bitmap.Config.ARGB_8888);
            soft = Bitmap.createScaledBitmap(softSmall, w, h, true);
            int[] full = new int[w * h];
            oriented.getPixels(full, 0, w, 0, 0, w, h);
            int[] softFull = new int[w * h];
            soft.getPixels(softFull, 0, w, 0, 0, w, h);
            float[] e = PortraitComposer.subjectEllipse(face, w, h);
            PortraitComposer.blend(full, softFull, w, h, e[0], e[1], e[2], e[3]);
            return Bitmap.createBitmap(full, w, h, Bitmap.Config.ARGB_8888);
        } finally {
            recycle(small);
            recycle(softSmall);
            recycle(soft);
        }
    }

    /**
     * Finds the page and returns it flattened as a grayscale bitmap, or null when no page is
     * found. The detection and warp run on luma, read one row at a time to keep memory low.
     */
    private static Bitmap flatten(Bitmap oriented) {
        int w = oriented.getWidth();
        int h = oriented.getHeight();
        byte[] luma = toLuma(oriented, w, h);
        float[] corners = DocumentScanner.detect(luma, w, h);
        if (corners == null) {
            return null;
        }
        int[] size = DocumentScanner.outputSize(corners, MAX_SCAN_SIDE);
        byte[] gray = DocumentScanner.warp(luma, w, h, corners, size[0], size[1]);
        int[] argb = new int[gray.length];
        for (int i = 0; i < gray.length; i++) {
            int g = gray[i] & 0xFF;
            argb[i] = 0xFF000000 | (g << 16) | (g << 8) | g;
        }
        return Bitmap.createBitmap(argb, size[0], size[1], Bitmap.Config.ARGB_8888);
    }

    private static byte[] toLuma(Bitmap bitmap, int w, int h) {
        byte[] luma = new byte[w * h];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                int argb = row[x];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                luma[y * w + x] = (byte) ((r * 299 + g * 587 + b * 114) / 1000);
            }
        }
        return luma;
    }

    private static Bitmap rotate(Bitmap bitmap, int degrees) {
        if (degrees == 0) {
            return bitmap;
        }
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
    }

    private static void recycle(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) {
            bitmap.recycle();
        }
    }

    /** Bottom-right text, sized to the image so it reads the same at any resolution. */
    private static void drawWatermark(Canvas canvas, int width, int height) {
        String text = "AviumCamera  " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                .format(new Date());
        Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        textPaint.setTextSize(height * 0.028f);
        textPaint.setColor(0xDDFFFFFF);
        textPaint.setShadowLayer(height * 0.006f, 0, 0, 0x99000000);
        float margin = height * 0.03f;
        float x = width - margin - textPaint.measureText(text);
        float y = height - margin;
        canvas.drawText(text, x, y, textPaint);
    }
}
