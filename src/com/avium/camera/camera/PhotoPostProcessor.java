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
 * Applies a colour filter and an optional watermark to an encoded JPEG.
 *
 * The camera JPEG keeps its orientation in EXIF, and re-encoding drops EXIF. So the pixels are
 * rotated here by the same angle, and the output is upright without an orientation tag. If the
 * bitmap cannot be allocated, the original bytes are returned unchanged: a low-memory device
 * loses the effect, not the photo.
 */
final class PhotoPostProcessor {

    private static final String TAG = "AviumPost";
    private static final int JPEG_QUALITY = 95;

    static final class Options {
        final PhotoFilter filter;
        final boolean watermark;
        /** Clockwise degrees to make the pixels upright: 0, 90, 180 or 270. */
        final int rotation;

        Options(PhotoFilter filter, boolean watermark, int rotation) {
            this.filter = filter;
            this.watermark = watermark;
            this.rotation = rotation;
        }

        boolean isIdentity() {
            return filter == PhotoFilter.NONE && !watermark && rotation == 0;
        }
    }

    private PhotoPostProcessor() {
    }

    static byte[] process(byte[] jpeg, Options options) {
        if (options.isIdentity()) {
            return jpeg;
        }
        Bitmap source = null;
        Bitmap upright = null;
        Bitmap output = null;
        try {
            source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
            if (source == null) {
                return jpeg;
            }
            upright = rotate(source, options.rotation);
            output = Bitmap.createBitmap(upright.getWidth(), upright.getHeight(),
                    Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(output);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            ColorMatrix matrix = options.filter.matrix();
            if (matrix != null) {
                paint.setColorFilter(new ColorMatrixColorFilter(matrix));
            }
            canvas.drawBitmap(upright, 0, 0, paint);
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
            if (source != null) {
                source.recycle();
            }
            if (upright != null && upright != source) {
                upright.recycle();
            }
            if (output != null) {
                output.recycle();
            }
        }
    }

    private static Bitmap rotate(Bitmap bitmap, int degrees) {
        if (degrees == 0) {
            return bitmap;
        }
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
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
