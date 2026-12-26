package com.avium.camera.camera;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Owns the Camera2 pipeline: device lifecycle, the preview session, JPEG still capture,
 * zoom, focus, exposure compensation, flash and scene modes.
 *
 * Every Camera2 call runs on a dedicated background thread, so the UI thread never blocks
 * on the camera HAL. Listener callbacks are delivered on the main thread.
 *
 * The preview surface (a SurfaceTexture owned by the view) is kept across lens switches,
 * so switching lenses does not tear down the view or flash the screen.
 */
public final class CameraEngine {

    private static final String TAG = "AviumEngine";

    /** Preferred preview aspect (4:3, the native aspect of most phone sensors). */
    private static final float PREVIEW_ASPECT = 4f / 3f;
    /** Upper bound on preview pixels to keep the GPU and thermal budget reasonable. */
    private static final long MAX_PREVIEW_PIXELS = 1920L * 1440L;
    private static final int JPEG_MAX_IMAGES = 3;
    private static final int JPEG_QUALITY = 95;
    private static final int MAX_OPEN_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 600;

    public interface Listener {
        /** Preview is running on {@code lens}. */
        void onPreviewReady(CameraCatalog.Lens lens);

        /** The preview buffer size or orientation changed; the view must re-apply its transform. */
        void onPreviewBufferChanged(int width, int height, int sensorOrientation, boolean front);

        /** Zoom ratio actually applied (clamped to the lens range). */
        void onZoomChanged(float zoom);

        /** Focus at a normalized point finished. {@code locked} is true when AF reported a lock. */
        void onFocusResult(float normX, float normY, boolean locked);

        void onPhotoSaved(Uri uri);

        void onPhotoFailed(Exception cause);

        /** A recoverable (fatal == false) or unrecoverable (fatal == true) camera error. */
        void onCameraError(String message, boolean fatal);
    }

    private final Context context;
    private final CameraManager cameraManager;
    private final PhotoSaver photoSaver;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final HandlerThread thread;
    private final Handler bg;

    private Listener listener;

    // ---- Camera state; only touched on the background thread. ----
    private CameraCatalog.Lens lens;
    private boolean started;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CameraCharacteristics characteristics;
    private ImageReader jpegReader;
    private Surface previewSurface;
    private SurfaceTexture previewTexture;
    private int openRetries;
    private boolean opening;

    private float zoom = 1f;
    private int evIndex;
    private boolean flashOn;
    private CameraMode mode = CameraMode.PHOTO;
    private MeteringRectangle[] focusRegions;

    public CameraEngine(Context context, CameraManager cameraManager, PhotoSaver photoSaver) {
        this.context = context.getApplicationContext();
        this.cameraManager = cameraManager;
        this.photoSaver = photoSaver;
        this.thread = new HandlerThread("AviumCameraEngine");
        this.thread.start();
        this.bg = new Handler(thread.getLooper());
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    // ------------------------------------------------------------------
    // Public API. Safe to call from the UI thread; work is posted to bg.
    // ------------------------------------------------------------------

    /** Attaches the preview target. The texture is owned by the caller. */
    public void attachPreview(final SurfaceTexture texture) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                if (previewTexture == texture) {
                    return;
                }
                releasePreviewSurface();
                previewTexture = texture;
                previewSurface = new Surface(texture);
                if (started && device != null) {
                    rebuildSession();
                }
            }
        });
    }

    /** Detaches the preview target when its surface is destroyed. */
    public void detachPreview() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                closeSession();
                releasePreviewSurface();
            }
        });
    }

    /** Starts the camera on {@code target}. Opening only happens when the preview surface is known. */
    public void start(final CameraCatalog.Lens target) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                started = true;
                openRetries = 0;
                lens = target;
                zoom = clampZoom(zoom, target);
                openCamera();
            }
        });
    }

    /** Releases the camera. Call from onStop so the camera is free for other apps. */
    public void stop() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                started = false;
                closeCamera();
            }
        });
    }

    /**
     * Switches to {@code target}. If it is a physical lens of the camera that is already open,
     * only the zoom ratio changes and the session is kept, which avoids a visible reopen.
     */
    public void switchLens(final CameraCatalog.Lens target) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                if (lens != null && device != null && lens.cameraId.equals(target.cameraId)) {
                    lens = target;
                    setZoomInternal(target.zoomRatio);
                    return;
                }
                lens = target;
                zoom = clampZoom(target.zoomRatio, target);
                closeCamera();
                started = true;
                openCamera();
            }
        });
    }

    public void setZoom(final float ratio) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                setZoomInternal(ratio);
            }
        });
    }

    public void setExposureIndex(final int index) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                evIndex = clampEv(index);
                applyRepeating();
            }
        });
    }

    public void setFlash(final boolean on) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                flashOn = on && lens != null && lens.hasFlash;
                applyRepeating();
            }
        });
    }

    public void setMode(final CameraMode newMode) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                if (newMode == mode) {
                    return;
                }
                mode = newMode;
                if (lens != null && !newMode.isSupportedBy(lens)) {
                    mode = CameraMode.PHOTO;
                }
                applyRepeating();
            }
        });
    }

    /** Tap-to-focus. {@code normX}/{@code normY} are in the 0..1 buffer space of the preview. */
    public void focusAt(final float normX, final float normY) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                triggerFocus(normX, normY);
            }
        });
    }

    /** Captures a JPEG still and saves it through {@link PhotoSaver}. */
    public void capturePhoto() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                captureStill();
            }
        });
    }

    /** Stops the background thread. The engine must not be used afterwards. */
    public void release() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                started = false;
                closeCamera();
                releasePreviewSurface();
                thread.quitSafely();
            }
        });
    }

    // ------------------------------------------------------------------
    // Background-thread implementation.
    // ------------------------------------------------------------------

    private void openCamera() {
        if (lens == null || device != null || opening) {
            return;
        }
        if (context.checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            postError("Camera permission is not granted.", true);
            return;
        }
        try {
            characteristics = cameraManager.getCameraCharacteristics(lens.cameraId);
            opening = true;
            cameraManager.openCamera(lens.cameraId, deviceCallback, bg);
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            opening = false;
            Log.e(TAG, "openCamera failed", e);
            postError("Unable to open camera " + lens.cameraId, false);
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        if (openRetries >= MAX_OPEN_RETRIES) {
            postError("The camera could not be opened.", true);
            return;
        }
        openRetries++;
        bg.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (started && device == null) {
                    openCamera();
                }
            }
        }, RETRY_DELAY_MS * openRetries);
    }

    private final CameraDevice.StateCallback deviceCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice cameraDevice) {
            opening = false;
            openRetries = 0;
            device = cameraDevice;
            if (!started) {
                closeCamera();
                return;
            }
            rebuildSession();
        }

        @Override
        public void onDisconnected(CameraDevice cameraDevice) {
            opening = false;
            cameraDevice.close();
            if (device == cameraDevice) {
                closeSession();
                device = null;
            }
            if (started) {
                postError("Camera disconnected.", false);
                scheduleRetry();
            }
        }

        @Override
        public void onError(CameraDevice cameraDevice, int error) {
            Log.e(TAG, "Camera device error " + error);
            opening = false;
            cameraDevice.close();
            if (device == cameraDevice) {
                closeSession();
                device = null;
            }
            if (started) {
                postError("The camera stopped unexpectedly. Retrying…", false);
                scheduleRetry();
            }
        }
    };

    /** Creates the preview + JPEG session for the current lens, once the preview surface is known. */
    private void rebuildSession() {
        closeSession();
        if (device == null || previewSurface == null || lens == null || characteristics == null) {
            return;
        }
        try {
            StreamConfigurationMap map = characteristics.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) {
                postError("Camera exposes no stream configuration.", true);
                return;
            }
            Size preview = choosePreviewSize(map.getOutputSizes(SurfaceTexture.class));
            Size still = chooseStillSize(map.getOutputSizes(ImageFormat.JPEG), preview);
            if (preview == null || still == null) {
                postError("No usable preview or photo size for this lens.", true);
                return;
            }

            previewTexture.setDefaultBufferSize(preview.getWidth(), preview.getHeight());
            final int width = preview.getWidth();
            final int height = preview.getHeight();
            final int orientation = lens.sensorOrientation;
            final boolean front = lens.front;
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) {
                        listener.onPreviewBufferChanged(width, height, orientation, front);
                    }
                }
            });

            if (jpegReader == null || jpegReader.getWidth() != still.getWidth()
                    || jpegReader.getHeight() != still.getHeight()) {
                if (jpegReader != null) {
                    jpegReader.close();
                }
                jpegReader = ImageReader.newInstance(still.getWidth(), still.getHeight(),
                        ImageFormat.JPEG, JPEG_MAX_IMAGES);
                jpegReader.setOnImageAvailableListener(onJpegAvailable, bg);
            }

            device.createCaptureSession(Arrays.asList(previewSurface, jpegReader.getSurface()),
                    sessionCallback, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "createCaptureSession failed", e);
            postError("Unable to start the preview.", false);
        }
    }

    private final CameraCaptureSession.StateCallback sessionCallback =
            new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession configured) {
                    if (device == null || !started) {
                        configured.close();
                        return;
                    }
                    session = configured;
                    applyRepeating();
                    final CameraCatalog.Lens ready = lens;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (listener != null) {
                                listener.onPreviewReady(ready);
                            }
                        }
                    });
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession failed) {
                    Log.e(TAG, "Session configuration failed");
                    postError("The preview could not be configured for this lens.", false);
                }
            };

    /** Builds the repeating preview request from the current settings and submits it. */
    private void applyRepeating() {
        if (session == null || device == null) {
            return;
        }
        try {
            CaptureRequest.Builder builder = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            applyCommon(builder);
            session.setRepeatingRequest(builder.build(), new CaptureCallbackAdapter(), bg);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "setRepeatingRequest failed: " + e.getMessage());
        }
    }

    /** Settings shared by preview and still requests. */
    private void applyCommon(CaptureRequest.Builder builder) {
        int[] available = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
        if (mode.sceneMode != CameraMetadata.CONTROL_SCENE_MODE_DISABLED
                && containsInt(available, mode.sceneMode)) {
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE);
            builder.set(CaptureRequest.CONTROL_SCENE_MODE, mode.sceneMode);
        } else {
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        }

        int[] afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (containsInt(afModes, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        } else if (containsInt(afModes, CameraMetadata.CONTROL_AF_MODE_AUTO)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
        }

        boolean flashAvailable = lens != null && lens.hasFlash;
        builder.set(CaptureRequest.CONTROL_AE_MODE, flashOn && flashAvailable
                ? CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                : CameraMetadata.CONTROL_AE_MODE_ON);

        Range<Integer> evRange = characteristics.get(
                CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if (evRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    Math.max(evRange.getLower(), Math.min(evRange.getUpper(), evIndex)));
        }

        builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);

        if (focusRegions != null) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, focusRegions);
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, focusRegions);
        }
    }

    private void setZoomInternal(float requested) {
        zoom = clampZoom(requested, lens);
        applyRepeating();
        final float applied = zoom;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onZoomChanged(applied);
                }
            }
        });
    }

    /** Sets AF/AE regions around the tapped point and runs a single AF trigger. */
    private void triggerFocus(float normX, float normY) {
        if (session == null || device == null || characteristics == null) {
            return;
        }
        Rect active = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Integer maxAf = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        if (active == null || maxAf == null || maxAf <= 0) {
            return; // This HAL does not support AF regions; keep continuous AF.
        }
        final float x = clamp01(normX);
        final float y = clamp01(normY);
        int half = Math.max(1, Math.round(active.width() * 0.06f));
        int cx = Math.round(x * (active.width() - 1));
        int cy = Math.round(y * (active.height() - 1));
        Rect region = new Rect(
                Math.max(active.left, cx - half), Math.max(active.top, cy - half),
                Math.min(active.right - 1, cx + half), Math.min(active.bottom - 1, cy + half));
        focusRegions = new MeteringRectangle[] {
                new MeteringRectangle(region, MeteringRectangle.METERING_WEIGHT_MAX - 1)
        };
        try {
            CaptureRequest.Builder builder = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            applyCommon(builder);
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                    CameraMetadata.CONTROL_AF_TRIGGER_START);
            session.capture(builder.build(), new CaptureCallbackAdapter() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request,
                                               TotalCaptureResult result) {
                    Integer state = result.get(CaptureResult.CONTROL_AF_STATE);
                    boolean locked = state != null
                            && (state == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED
                            || state == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED);
                    if (state == null || locked
                            || state == CameraMetadata.CONTROL_AF_STATE_INACTIVE) {
                        notifyFocus(x, y, locked);
                    }
                }
            }, bg);
            applyRepeating();
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "Focus trigger failed: " + e.getMessage());
        }
    }

    private void notifyFocus(final float x, final float y, final boolean locked) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onFocusResult(x, y, locked);
                }
            }
        });
    }

    private void captureStill() {
        if (session == null || device == null || jpegReader == null) {
            postPhotoFailed(new IllegalStateException("Camera is not ready."));
            return;
        }
        try {
            CaptureRequest.Builder builder = device.createCaptureRequest(
                    CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(jpegReader.getSurface());
            applyCommon(builder);
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE);
            builder.set(CaptureRequest.JPEG_ORIENTATION, lens.sensorOrientation);
            builder.set(CaptureRequest.JPEG_QUALITY, (byte) JPEG_QUALITY);
            session.capture(builder.build(), new CaptureCallbackAdapter() {
                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request,
                                            CaptureFailure failure) {
                    postPhotoFailed(new IllegalStateException("Capture failed: " + failure.getReason()));
                }
            }, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            postPhotoFailed(e);
        }
    }

    private final ImageReader.OnImageAvailableListener onJpegAvailable =
            new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image image = reader.acquireLatestImage();
                    if (image == null) {
                        return;
                    }
                    try {
                        ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buffer.remaining()];
                        buffer.get(bytes);
                        photoSaver.save(bytes, new PhotoSaver.Callback() {
                            @Override
                            public void onSaved(final Uri uri) {
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (listener != null) {
                                            listener.onPhotoSaved(uri);
                                        }
                                    }
                                });
                            }

                            @Override
                            public void onFailed(final Exception e) {
                                postPhotoFailed(e);
                            }
                        });
                    } finally {
                        image.close();
                    }
                }
            };

    private void postPhotoFailed(final Exception e) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onPhotoFailed(e);
                }
            }
        });
    }

    private void postError(final String message, final boolean fatal) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onCameraError(message, fatal);
                }
            }
        });
    }

    private void closeSession() {
        if (session != null) {
            try {
                session.stopRepeating();
                session.abortCaptures();
            } catch (CameraAccessException | IllegalStateException ignored) {
                // The session is closing anyway.
            }
            session.close();
            session = null;
        }
    }

    private void closeCamera() {
        closeSession();
        if (jpegReader != null) {
            jpegReader.close();
            jpegReader = null;
        }
        if (device != null) {
            device.close();
            device = null;
        }
        characteristics = null;
        opening = false;
    }

    private void releasePreviewSurface() {
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
        previewTexture = null;
    }

    // ------------------------------------------------------------------
    // Size and range helpers.
    // ------------------------------------------------------------------

    /** Picks the largest preview size near the target aspect ratio, within the pixel budget. */
    static Size choosePreviewSize(Size[] sizes) {
        return chooseBySize(sizes, PREVIEW_ASPECT, MAX_PREVIEW_PIXELS);
    }

    /** Picks the largest still size matching the preview aspect, so framing stays identical. */
    static Size chooseStillSize(Size[] sizes, Size preview) {
        float aspect = preview != null
                ? (float) preview.getWidth() / preview.getHeight() : PREVIEW_ASPECT;
        return chooseBySize(sizes, aspect, Long.MAX_VALUE);
    }

    private static Size chooseBySize(Size[] sizes, float aspect, long maxPixels) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        Size best = null;
        float bestAspectError = Float.MAX_VALUE;
        long bestArea = -1;
        for (Size s : sizes) {
            float error = Math.abs((float) s.getWidth() / s.getHeight() - aspect);
            long area = (long) s.getWidth() * s.getHeight();
            if (area > maxPixels) {
                continue;
            }
            boolean closerAspect = error < bestAspectError - 0.01f;
            boolean sameAspectLarger = Math.abs(error - bestAspectError) <= 0.01f && area > bestArea;
            if (best == null || closerAspect || sameAspectLarger) {
                best = s;
                bestAspectError = error;
                bestArea = area;
            }
        }
        return best != null ? best : sizes[0];
    }

    private float clampZoom(float value, CameraCatalog.Lens target) {
        if (target == null) {
            return Math.max(1f, value);
        }
        return Math.max(target.minZoom, Math.min(target.maxZoom, value));
    }

    private int clampEv(int index) {
        if (characteristics == null) {
            return 0;
        }
        Range<Integer> range = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if (range == null) {
            return 0;
        }
        return Math.max(range.getLower(), Math.min(range.getUpper(), index));
    }

    /** Exposure compensation step in EV, or 0 if the lens does not expose one. */
    public static float evStep(CameraCharacteristics characteristics) {
        Rational step = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        return step != null ? step.floatValue() : 0f;
    }

    private static boolean containsInt(int[] values, int needle) {
        if (values == null) {
            return false;
        }
        for (int v : values) {
            if (v == needle) {
                return true;
            }
        }
        return false;
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    /** Callback base that ignores events the engine does not act on. */
    private static class CaptureCallbackAdapter extends CameraCaptureSession.CaptureCallback {
    }
}
