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
 * Writes captured images into the shared media store using scoped storage.
 *
 * Files are inserted with IS_PENDING set, so gallery apps never see a half-written image.
 * A failed write removes the pending row instead of leaving an orphaned entry. Storage problems
 * (no space, refused insert, unwritable file) surface as {@link StorageException} so the UI can
 * say so specifically.
 */
public final class PhotoSaver {

    private static final String TAG = "AviumSaver";
    public static final String RELATIVE_PATH = "DCIM/AviumCamera";
    public static final String MIME_JPEG = "image/jpeg";
    public static final String MIME_DNG = "image/x-adobe-dng";

    /** Thrown when MediaStore cannot store the file, typically because storage is full. */
    public static final class StorageException extends IOException {
        public StorageException(String message) {
            super(message);
        }
    }

    /** Produces the file bytes. Runs on the save thread. */
    public interface StreamWriter {
        void write(OutputStream out) throws IOException;
    }

    public interface Callback {
        void onSaved(Uri uri);

        void onFailed(Exception e);
    }

    private final ContentResolver resolver;
    private final ExecutorService io = Executors.newSingleThreadExecutor(new SaveThreadFactory());

    public PhotoSaver(ContentResolver resolver) {
        this.resolver = resolver;
    }

    /** Saves already-encoded JPEG bytes. */
    public void save(final byte[] jpeg, final Callback callback) {
        saveWith(MIME_JPEG, ".jpg", new StreamWriter() {
            @Override
            public void write(OutputStream out) throws IOException {
                out.write(jpeg);
            }
        }, callback);
    }

    /**
     * Saves a JPEG after applying the photo filter, watermark and orientation. The processing runs
     * on the save thread, so the camera thread is not held while the image is decoded.
     */
    public void saveProcessed(final byte[] jpeg, final PhotoPostProcessor.Options options,
                              final Callback callback) {
        saveWith(MIME_JPEG, ".jpg", new StreamWriter() {
            @Override
            public void write(OutputStream out) throws IOException {
                out.write(PhotoPostProcessor.process(jpeg, options));
            }
        }, callback);
    }

    /**
     * Saves a file of any image type. {@code writer} runs on the save thread and must be
     * safe to run off the caller's thread. The callback runs on that thread too.
     */
    public void saveWith(final String mime, final String extension, final StreamWriter writer,
                         final Callback callback) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    callback.onSaved(write(mime, extension, writer));
                } catch (IOException | RuntimeException e) {
                    Log.e(TAG, "Failed to save " + extension, e);
                    callback.onFailed(e);
                }
            }
        });
    }

    public void shutdown() {
        io.shutdown();
    }

    private Uri write(String mime, String extension, StreamWriter writer) throws IOException {
        String name = "AVIUM_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
                .format(new Date()) + extension;

        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, mime);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_PATH);
        values.put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis());
        values.put(MediaStore.Images.Media.IS_PENDING, 1);

        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            throw new StorageException("MediaStore refused to create the file.");
        }
        try {
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    throw new StorageException("Unable to open the file for writing.");
                }
                writer.write(out);
                out.flush();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return uri;
        } catch (IOException | RuntimeException e) {
            resolver.delete(uri, null, null);
            if (e instanceof StorageException) {
                throw (StorageException) e;
            }
            // Most write failures on a full volume arrive as a generic IOException.
            throw new StorageException("Could not write the file. Storage may be full.");
        }
    }

    private static final class SaveThreadFactory implements java.util.concurrent.ThreadFactory {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "AviumPhotoSaver");
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        }
    }
}
