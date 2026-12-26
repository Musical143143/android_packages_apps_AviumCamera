package com.avium.camera.camera;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Writes captured JPEG bytes into the shared media store using scoped storage.
 *
 * Files are inserted with IS_PENDING set, so gallery apps never see a half-written image.
 * Failures remove the pending row instead of leaving an orphaned entry behind.
 */
public final class PhotoSaver {

    private static final String TAG = "AviumSaver";
    public static final String RELATIVE_PATH = "DCIM/AviumCamera";

    public interface Callback {
        void onSaved(Uri uri);

        void onFailed(Exception e);
    }

    private final ContentResolver resolver;
    private final ExecutorService io = Executors.newSingleThreadExecutor(new ThreadFactory());

    public PhotoSaver(ContentResolver resolver) {
        this.resolver = resolver;
    }

    /** Saves asynchronously on a background thread. The callback runs on that thread. */
    public void save(final byte[] jpeg, final Callback callback) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Uri uri = write(jpeg);
                    callback.onSaved(uri);
                } catch (IOException | RuntimeException e) {
                    Log.e(TAG, "Failed to save photo", e);
                    callback.onFailed(e);
                }
            }
        });
    }

    public void shutdown() {
        io.shutdown();
    }

    private Uri write(byte[] jpeg) throws IOException {
        String name = "AVIUM_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                .format(new Date()) + ".jpg";

        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH);
        values.put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis());
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            throw new IOException("MediaStore refused to create the photo entry.");
        }
        try {
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    throw new IOException("Unable to open the photo for writing.");
                }
                out.write(jpeg);
                out.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return uri;
        } catch (IOException | RuntimeException e) {
            resolver.delete(uri, null, null);
            throw e;
        }
    }

    private static final class ThreadFactory implements java.util.concurrent.ThreadFactory {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "AviumPhotoSaver");
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        }
    }
}
