package com.avium.camera.camera;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import com.avium.camera.R;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * One video recording: a MediaRecorder writing into a MediaStore entry, plus the elapsed timer,
 * pause and resume, and the checks that stop a recording before it does damage.
 *
 * The recorder does not touch the camera. {@link CameraEngine} gives it a surface, and it reports
 * back through {@link Listener}. Messages are string resource IDs so the UI can localize them.
 * Storage and thermal problems ask the caller to stop through
 * {@link Listener#onAutoStopRequested}, so the camera session is closed in the right order.
 */
public final class VideoRecorder {

    private static final String TAG = "AviumVideo";
    private static final String MIME_MP4 = "video/mp4";
    /** Refuse to start with less than this much free space. */
    private static final long MIN_FREE_TO_START_BYTES = 200L * 1024 * 1024;
    /** Stop a running recording below this much free space, keeping what was captured. */
    private static final long MIN_FREE_TO_CONTINUE_BYTES = 100L * 1024 * 1024;
    /** Bits per pixel per frame for H.264. */
    private static final double BITS_PER_PIXEL = 0.10;

    /** Output resolutions. The value is the frame height; the width follows 16:9. */
    public enum Quality {
        HD_720(720),
        FHD_1080(1080),
        UHD_4K(2160);

        public final int height;

        Quality(int height) {
            this.height = height;
        }
    }

    /** What the user asked for. The engine adjusts frame rate to what the lens supports. */
    public static final class Config {
        public final Quality quality;
        public final int fps;
        public final boolean stabilize;
        public final boolean audio;

        public Config(Quality quality, int fps, boolean stabilize, boolean audio) {
            this.quality = quality;
            this.fps = fps;
            this.stabilize = stabilize;
            this.audio = audio;
        }
    }

    public interface Listener {
        /** Called once a second with the time recorded, excluding paused time. */
        void onElapsed(long seconds);

        /** The recording is complete and the file is readable through {@code uri}. */
        void onFinished(Uri uri);

        /** The recording failed. Any partial file has been removed. */
        void onFailed(int messageRes);

        /** Storage or heat requires the recording to stop now. The caller must stop it. */
        void onAutoStopRequested(int messageRes);
    }

    private final ContentResolver resolver;
    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private MediaRecorder recorder;
    private ParcelFileDescriptor descriptor;
    private Uri uri;
    private Surface surface;
    private volatile boolean paused;
    private volatile boolean running;
    private long startedAtMs;
    private long pausedTotalMs;
    private long pausedSinceMs;

    private PowerManager.OnThermalStatusChangedListener thermalListener;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            long free = availableBytes();
            if (free >= 0 && free < MIN_FREE_TO_CONTINUE_BYTES) {
                requestAutoStop(R.string.record_auto_stop_storage);
                return;
            }
            if (!paused) {
                listener.onElapsed(elapsedMs() / 1000);
            }
            main.postDelayed(this, 1000);
        }
    };

    public VideoRecorder(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.resolver = this.context.getContentResolver();
        this.listener = listener;
    }

    /**
     * Creates the MediaStore entry and configures the MediaRecorder for {@code size}. Blocking
     * I/O, so call it from a background thread. Returns false, and reports the failure, on error.
     */
    public boolean prepare(Config config, Size size, int orientationHint) {
        long free = availableBytes();
        if (free >= 0 && free < MIN_FREE_TO_START_BYTES) {
            fail(R.string.record_error_storage);
            return false;
        }
        String name = "AVIUM_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".mp4";
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Video.Media.MIME_TYPE, MIME_MP4);
        values.put(MediaStore.Video.Media.RELATIVE_PATH, PhotoSaver.RELATIVE_PATH);
        values.put(MediaStore.Video.Media.IS_PENDING, 1);
        uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) {
            fail(R.string.record_error_storage);
            return false;
        }
        try {
            descriptor = resolver.openFileDescriptor(uri, "rw");
            if (descriptor == null) {
                throw new IOException("No file descriptor for the video.");
            }
            recorder = createRecorder();
            if (config.audio) {
                recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            }
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            if (config.audio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioSamplingRate(48000);
                recorder.setAudioChannels(2);
                recorder.setAudioEncodingBitRate(192_000);
            }
            recorder.setVideoSize(size.getWidth(), size.getHeight());
            recorder.setVideoFrameRate(config.fps);
            recorder.setVideoEncodingBitRate(bitrateFor(size, config.fps));
            recorder.setOrientationHint(orientationHint);
            recorder.setOutputFile(descriptor.getFileDescriptor());
            recorder.prepare();
            surface = recorder.getSurface();
            return true;
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Recorder setup failed", e);
            fail(R.string.record_error_setup);
            return false;
        }
    }

    private MediaRecorder createRecorder() {
        return Build.VERSION.SDK_INT >= 31
                ? new MediaRecorder(context) : new MediaRecorder();
    }

    /** Surface the camera session records into. Valid after a successful {@link #prepare}. */
    public Surface getSurface() {
        return surface;
    }

    /**
     * Begins recording. Call once the camera session has been configured with the surface.
     * Returns false if the recorder could not start; the failure has already been reported.
     */
    public boolean start() {
        if (recorder == null) {
            return false;
        }
        try {
            recorder.start();
        } catch (IllegalStateException e) {
            Log.e(TAG, "MediaRecorder.start failed", e);
            abortInternal();
            postFailed(R.string.record_error_start);
            return false;
        }
        running = true;
        startedAtMs = System.currentTimeMillis();
        pausedTotalMs = 0;
        registerThermalListener();
        main.postDelayed(tick, 1000);
        return true;
    }

    /** Pauses the recording. Paused time is excluded from the timer. */
    public void pause() {
        if (!running || paused || recorder == null) {
            return;
        }
        try {
            recorder.pause();
            pausedSinceMs = System.currentTimeMillis();
            paused = true;
        } catch (IllegalStateException e) {
            Log.w(TAG, "Pause is not supported on this device: " + e.getMessage());
        }
    }

    public void resume() {
        if (!running || !paused || recorder == null) {
            return;
        }
        try {
            recorder.resume();
            pausedTotalMs += System.currentTimeMillis() - pausedSinceMs;
            paused = false;
        } catch (IllegalStateException e) {
            Log.w(TAG, "Resume failed: " + e.getMessage());
        }
    }

    public boolean isPaused() {
        return paused;
    }

    /**
     * Stops and finishes the file. Call only after the camera session that uses {@link #getSurface}
     * has been closed, because MediaRecorder must not stop while frames are still being written.
     */
    public void stop() {
        boolean wasRunning = running;
        running = false;
        paused = false;
        main.removeCallbacks(tick);
        unregisterThermalListener();
        if (recorder == null) {
            return;
        }
        boolean ok = true;
        try {
            if (wasRunning) {
                recorder.stop();
            }
        } catch (RuntimeException e) {
            // Stopping right after starting can throw, and the output is then unusable.
            Log.w(TAG, "MediaRecorder.stop failed: " + e.getMessage());
            ok = false;
        }
        releaseRecorder();
        if (!ok || !wasRunning) {
            discardEntry();
            postFailed(R.string.record_error_too_short);
            return;
        }
        try {
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            final Uri finished = uri;
            uri = null;
            main.post(new Runnable() {
                @Override
                public void run() {
                    listener.onFinished(finished);
                }
            });
        } catch (RuntimeException e) {
            discardEntry();
            postFailed(R.string.record_error_finalize);
        }
    }

    /** Stops and removes the file, for example when the camera fails mid-recording. */
    public void abort() {
        running = false;
        paused = false;
        main.removeCallbacks(tick);
        unregisterThermalListener();
        abortInternal();
    }

    /** Removes the recording before it started and reports why, so the UI can recover. */
    public void cancel(int messageRes) {
        abort();
        postFailed(messageRes);
    }

    public long elapsedSeconds() {
        return elapsedMs() / 1000;
    }

    private long elapsedMs() {
        if (startedAtMs == 0) {
            return 0;
        }
        long now = System.currentTimeMillis();
        long pausedNow = pausedTotalMs + (paused ? now - pausedSinceMs : 0);
        return Math.max(0, now - startedAtMs - pausedNow);
    }

    private void abortInternal() {
        releaseRecorder();
        discardEntry();
    }

    private void releaseRecorder() {
        if (recorder != null) {
            try {
                recorder.reset();
                recorder.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "MediaRecorder release: " + e.getMessage());
            }
            recorder = null;
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
        if (descriptor != null) {
            try {
                descriptor.close();
            } catch (IOException ignored) {
                // Closing a finished descriptor is not an error we can act on.
            }
            descriptor = null;
        }
    }

    /** Removes the pending MediaStore entry so no empty file is left in the gallery. */
    private void discardEntry() {
        if (uri != null) {
            try {
                resolver.delete(uri, null, null);
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not remove the pending video: " + e.getMessage());
            }
            uri = null;
        }
    }

    private void fail(int messageRes) {
        discardEntry();
        postFailed(messageRes);
    }

    private void postFailed(final int messageRes) {
        main.post(new Runnable() {
            @Override
            public void run() {
                listener.onFailed(messageRes);
            }
        });
    }

    private void requestAutoStop(final int messageRes) {
        main.post(new Runnable() {
            @Override
            public void run() {
                listener.onAutoStopRequested(messageRes);
            }
        });
    }

    private void registerThermalListener() {
        if (Build.VERSION.SDK_INT < 29) {
            return;
        }
        PowerManager power = context.getSystemService(PowerManager.class);
        if (power == null) {
            return;
        }
        thermalListener = new PowerManager.OnThermalStatusChangedListener() {
            @Override
            public void onThermalStatusChanged(int status) {
                if (status >= PowerManager.THERMAL_STATUS_SEVERE) {
                    requestAutoStop(R.string.record_auto_stop_thermal);
                }
            }
        };
        power.addThermalStatusListener(context.getMainExecutor(), thermalListener);
    }

    private void unregisterThermalListener() {
        if (Build.VERSION.SDK_INT < 29 || thermalListener == null) {
            return;
        }
        PowerManager power = context.getSystemService(PowerManager.class);
        if (power != null) {
            power.removeThermalStatusListener(thermalListener);
        }
        thermalListener = null;
    }

    /** Free bytes on the shared storage, or -1 if it cannot be read. */
    private long availableBytes() {
        try {
            StatFs stat = new StatFs(Environment.getExternalStorageDirectory().getPath());
            return stat.getAvailableBytes();
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Average H.264 bitrate for the frame size and rate, in bits per second. */
    static int bitrateFor(Size size, int fps) {
        return (int) (size.getWidth() * (double) size.getHeight() * fps * BITS_PER_PIXEL);
    }
}
