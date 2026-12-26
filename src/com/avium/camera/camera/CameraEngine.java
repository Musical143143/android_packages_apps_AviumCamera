package com.avium.camera.camera;

import android.Manifest;

import com.avium.camera.R;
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
import android.hardware.camera2.DngCreator;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.ExifInterface;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
        /** Whether the current lens can capture RAW_SENSOR (DNG). Reported after each session configures. */
        void onRawCapability(boolean supported);

        /**
         * One analysed preview frame, for the histogram and zebra overlay. {@code zebraArgb} holds
         * width*height ARGB pixels; transparent where there is no clipping. The arrays are reused
         * after a few frames, so consume them during the callback.
         */
        void onAnalysisFrame(int[] histogram, int[] zebraArgb, int width, int height);

        /** Manual-control ranges and support for the current lens. Reported after each session configures. */
        void onProCapabilities(ProSettings.Capabilities capabilities);

        void onCameraError(int messageRes, boolean fatal);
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

    // RAW (DNG) state. RAW images and their capture results arrive on separate callbacks in
    // either order, so each side waits for the other, keyed by sensor timestamp.
    private static final int RAW_MAX_IMAGES = 2;
    private static final int PENDING_LIMIT = 4;
    private ImageReader rawReader;
    private boolean rawEnabled;
    /** Current display rotation in degrees (0, 90, 180, 270). Read on the background thread. */
    private int displayRotation;
    private final ProSettings pro = new ProSettings();

    // Analysis stream: a small YUV preview copy used for the histogram and zebra overlay.
    // Enabled only while the Pro overlays are on, because it costs a stream and CPU time.
    private static final int ANALYSIS_TARGET_WIDTH = 320;
    private static final int ANALYSIS_TARGET_HEIGHT = 240;
    private static final int ZEBRA_THRESHOLD = 240;
    private static final int ZEBRA_COLOR = 0xFFFF2D55;
    private static final int ANALYSIS_BUFFERS = 3;
    private ImageReader analysisReader;
    private boolean analysisEnabled;
    private final int[] histogram = new int[256];
    private final int[][] analysisBuffers = new int[ANALYSIS_BUFFERS][];
    private int analysisIndex;
    private final Map<Long, Image> pendingRawImages = new LinkedHashMap<>();
    private final Map<Long, TotalCaptureResult> pendingResults = new LinkedHashMap<>();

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
                pro.reset();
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

    /** Tells the engine how the device is rotated so JPEG and DNG orientation match the screen. */
    public void setDisplayRotation(final int degrees) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                displayRotation = degrees;
            }
        });
    }

    /** Sets manual ISO and shutter, or null for both to return to auto exposure. */
    public void setManualExposure(final Integer iso, final Long shutterNs) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                pro.setExposure(iso, shutterNs);
                applyRepeating();
            }
        });
    }

    /** Sets a manual focus distance in dioptres, or null to return to autofocus. */
    public void setManualFocus(final Float diopters) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                pro.setFocusDiopters(diopters);
                applyRepeating();
            }
        });
    }

    /** Sets a white-balance mode such as CONTROL_AWB_MODE_DAYLIGHT. Modes the lens lacks are ignored. */
    public void setWhiteBalance(final int awbMode) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                pro.setWhiteBalance(awbMode);
                applyRepeating();
            }
        });
    }

    public void setAeLock(final boolean locked) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                pro.setAeLock(locked);
                applyRepeating();
            }
        });
    }

    public void setAwbLock(final boolean locked) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                pro.setAwbLock(locked);
                applyRepeating();
            }
        });
    }

    public void setAfLock(final boolean locked) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                pro.setAfLock(locked);
                applyRepeating();
            }
        });
    }

    /** Turns the histogram and zebra analysis stream on or off. */
    public void setAnalysisEnabled(final boolean enabled) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                if (analysisEnabled == enabled) {
                    return;
                }
                analysisEnabled = enabled;
                if (started && device != null) {
                    rebuildSession();
                }
            }
        });
    }

    /**
     * Enables RAW capture. When on and supported, every still produces a JPEG and a DNG from the
     * same exposure. Turning it on or off rebuilds the session, which briefly pauses the preview.
     */
    public void setRawEnabled(final boolean enabled) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                if (rawEnabled == enabled) {
                    return;
                }
                rawEnabled = enabled;
                if (started && device != null) {
                    rebuildSession();
                }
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
            postError(R.string.camera_error_permission, true);
            return;
        }
        try {
            characteristics = cameraManager.getCameraCharacteristics(lens.cameraId);
            opening = true;
            cameraManager.openCamera(lens.cameraId, deviceCallback, bg);
        } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
            opening = false;
            Log.e(TAG, "openCamera failed", e);
            postError(R.string.camera_error_open, false);
            scheduleRetry();
        }
    }

    private void scheduleRetry() {
        if (openRetries >= MAX_OPEN_RETRIES) {
            postError(R.string.camera_error_fatal, true);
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
                postError(R.string.camera_error_disconnected, false);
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
                postError(R.string.camera_error_retrying, false);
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
                postError(R.string.camera_error_no_config, true);
                return;
            }
            Size preview = choosePreviewSize(map.getOutputSizes(SurfaceTexture.class));
            Size still = chooseStillSize(map.getOutputSizes(ImageFormat.JPEG), preview);
            if (preview == null || still == null) {
                postError(R.string.camera_error_no_size, true);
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

            Size raw = rawEnabled && supportsRaw(characteristics)
                    ? largestSize(map.getOutputSizes(ImageFormat.RAW_SENSOR)) : null;
            if (raw != null) {
                if (rawReader == null || rawReader.getWidth() != raw.getWidth()
                        || rawReader.getHeight() != raw.getHeight()) {
                    if (rawReader != null) {
                        rawReader.close();
                    }
                    rawReader = ImageReader.newInstance(raw.getWidth(), raw.getHeight(),
                            ImageFormat.RAW_SENSOR, RAW_MAX_IMAGES);
                    rawReader.setOnImageAvailableListener(onRawAvailable, bg);
                }
            } else if (rawReader != null) {
                rawReader.close();
                rawReader = null;
            }

            Size analysis = analysisEnabled
                    ? chooseAnalysisSize(map.getOutputSizes(ImageFormat.YUV_420_888)) : null;
            if (analysis != null) {
                if (analysisReader == null || analysisReader.getWidth() != analysis.getWidth()
                        || analysisReader.getHeight() != analysis.getHeight()) {
                    if (analysisReader != null) {
                        analysisReader.close();
                    }
                    analysisReader = ImageReader.newInstance(analysis.getWidth(), analysis.getHeight(),
                            ImageFormat.YUV_420_888, 2);
                    analysisReader.setOnImageAvailableListener(onAnalysisAvailable, bg);
                }
            } else if (analysisReader != null) {
                analysisReader.close();
                analysisReader = null;
            }

            List<Surface> outputs = new ArrayList<>();
            outputs.add(previewSurface);
            outputs.add(jpegReader.getSurface());
            if (rawReader != null) {
                outputs.add(rawReader.getSurface());
            }
            if (analysisReader != null) {
                outputs.add(analysisReader.getSurface());
            }
            device.createCaptureSession(outputs, sessionCallback, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.e(TAG, "createCaptureSession failed", e);
            postError(R.string.camera_error_preview, false);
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
                    final ProSettings.Capabilities proCaps = ProSettings.describe(characteristics);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (listener != null) {
                                listener.onProCapabilities(proCaps);
                            }
                        }
                    });
                    final boolean rawSupported = characteristics != null
                            && supportsRaw(characteristics);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (listener != null) {
                                listener.onRawCapability(rawSupported);
                            }
                        }
                    });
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
                    postError(R.string.camera_error_configure, false);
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
            session.setRepeatingRequest(builder.build(), new CaptureCallbackAdapter() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request,
                                               TotalCaptureResult result) {
                    pro.recordFocusDistance(result.get(CaptureResult.LENS_FOCUS_DISTANCE));
                }
            }, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "setRepeatingRequest failed: " + e.getMessage());
        }
    }

    /** Settings shared by preview and still requests. */
    private void applyCommon(CaptureRequest.Builder builder) {
        int[] available = characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
        // Scene modes ignore manual sensor and focus settings, so Pro settings turn them off.
        if (!pro.overridesSceneMode() && mode.sceneMode != CameraMetadata.CONTROL_SCENE_MODE_DISABLED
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

        // Last, so manual values override the automatic defaults above.
        pro.apply(builder, characteristics);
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
            if (rawReader != null) {
                builder.addTarget(rawReader.getSurface());
            }
            applyCommon(builder);
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE);
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
            builder.set(CaptureRequest.JPEG_QUALITY, (byte) JPEG_QUALITY);
            session.capture(builder.build(), new CaptureCallbackAdapter() {
                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request,
                                            CaptureFailure failure) {
                    postPhotoFailed(new IllegalStateException("Capture failed: " + failure.getReason()));
                }

                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request,
                                               TotalCaptureResult result) {
                    if (rawReader == null) {
                        return;
                    }
                    Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
                    if (timestamp == null) {
                        return;
                    }
                    Image image = pendingRawImages.remove(timestamp);
                    if (image != null) {
                        saveDng(image, result);
                    } else {
                        pendingResults.put(timestamp, result);
                        trimPendingResults();
                    }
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

    private final ImageReader.OnImageAvailableListener onRawAvailable =
            new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image image = reader.acquireLatestImage();
                    if (image == null) {
                        return;
                    }
                    long timestamp = image.getTimestamp();
                    TotalCaptureResult result = pendingResults.remove(timestamp);
                    if (result != null) {
                        saveDng(image, result);
                    } else {
                        // Keep the image until its result arrives; the oldest are dropped when full.
                        Image previous = pendingRawImages.put(timestamp, image);
                        if (previous != null) {
                            previous.close();
                        }
                        trimPendingImages();
                    }
                }
            };

    /** Writes one DNG using the capture's own metadata, then releases the image. */
    private void saveDng(final Image image, final TotalCaptureResult result) {
        if (characteristics == null || lens == null) {
            image.close();
            postPhotoFailed(new IllegalStateException("Camera closed before the RAW image was saved."));
            return;
        }
        final DngCreator dng = new DngCreator(characteristics, result);
        dng.setOrientation(exifOrientation(jpegOrientation()));
        photoSaver.saveWith(PhotoSaver.MIME_DNG, ".dng", new PhotoSaver.StreamWriter() {
            @Override
            public void write(java.io.OutputStream out) throws java.io.IOException {
                dng.writeImage(out, image);
            }
        }, new PhotoSaver.Callback() {
            @Override
            public void onSaved(Uri uri) {
                dng.close();
                image.close();
                postPhotoSaved(uri);
            }

            @Override
            public void onFailed(Exception e) {
                dng.close();
                image.close();
                postPhotoFailed(e);
            }
        });
    }

    private void trimPendingImages() {
        while (pendingRawImages.size() > PENDING_LIMIT) {
            java.util.Iterator<Image> it = pendingRawImages.values().iterator();
            it.next().close();
            it.remove();
        }
    }

    private void trimPendingResults() {
        while (pendingResults.size() > PENDING_LIMIT) {
            pendingResults.remove(pendingResults.keySet().iterator().next());
        }
    }

    private final ImageReader.OnImageAvailableListener onAnalysisAvailable =
            new ImageReader.OnImageAvailableListener() {
                @Override
                public void onImageAvailable(ImageReader reader) {
                    Image image = reader.acquireLatestImage();
                    if (image == null) {
                        return;
                    }
                    try {
                        int w = image.getWidth();
                        int h = image.getHeight();
                        Image.Plane luma = image.getPlanes()[0];
                        ByteBuffer buf = luma.getBuffer();
                        int stride = luma.getRowStride();

                        int[] out = analysisBuffers[analysisIndex];
                        if (out == null || out.length != w * h) {
                            out = new int[w * h];
                            analysisBuffers[analysisIndex] = out;
                        }
                        Arrays.fill(histogram, 0);
                        for (int y = 0; y < h; y++) {
                            int rowBase = y * stride;
                            int outBase = y * w;
                            for (int x = 0; x < w; x++) {
                                int v = buf.get(rowBase + x) & 0xFF;
                                histogram[v]++;
                                // Diagonal stripes on clipped highlights, 8-pixel bands.
                                boolean stripe = v >= ZEBRA_THRESHOLD && (((x + y) >> 3) & 1) == 0;
                                out[outBase + x] = stripe ? ZEBRA_COLOR : 0;
                            }
                        }
                        final int[] frame = out;
                        final int[] bins = histogram.clone();
                        analysisIndex = (analysisIndex + 1) % ANALYSIS_BUFFERS;
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                if (listener != null) {
                                    listener.onAnalysisFrame(bins, frame, w, h);
                                }
                            }
                        });
                    } finally {
                        image.close();
                    }
                }
            };

    /** Smallest 4:3 YUV size at least 320x240, so analysis stays cheap. */
    static Size chooseAnalysisSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        long target = (long) ANALYSIS_TARGET_WIDTH * ANALYSIS_TARGET_HEIGHT;
        for (Size sz : sizes) {
            boolean fourThree = Math.abs((float) sz.getWidth() / sz.getHeight() - PREVIEW_ASPECT) < 0.02f;
            long area = (long) sz.getWidth() * sz.getHeight();
            if (fourThree && area >= target && area < bestArea) {
                best = sz;
                bestArea = area;
            }
        }
        return best != null ? best : chooseBySize(sizes, PREVIEW_ASPECT, Long.MAX_VALUE);
    }

    private void postPhotoSaved(final Uri uri) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onPhotoSaved(uri);
                }
            }
        });
    }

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

    private void postError(final int messageRes, final boolean fatal) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (listener != null) {
                    listener.onCameraError(messageRes, fatal);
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
        if (rawReader != null) {
            rawReader.close();
            rawReader = null;
        }
        if (analysisReader != null) {
            analysisReader.close();
            analysisReader = null;
        }
        for (Image image : pendingRawImages.values()) {
            image.close();
        }
        pendingRawImages.clear();
        pendingResults.clear();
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

    /**
     * JPEG/DNG orientation for the current lens and display rotation. Back cameras subtract the
     * display rotation; front cameras add it, because their frame is mirrored.
     */
    private int jpegOrientation() {
        if (lens == null) {
            return 0;
        }
        int sensor = lens.sensorOrientation;
        int value = lens.front ? sensor + displayRotation : sensor - displayRotation;
        return ((value % 360) + 360) % 360;
    }

    /** Whether the lens advertises RAW capture (REQUEST_AVAILABLE_CAPABILITIES_RAW). */
    public static boolean supportsRaw(CameraCharacteristics characteristics) {
        if (characteristics == null) {
            return false;
        }
        return containsInt(characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW);
    }

    private static Size largestSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        Size best = sizes[0];
        for (Size s : sizes) {
            if ((long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) {
                best = s;
            }
        }
        return best;
    }

    /** Maps the sensor rotation to the EXIF orientation DngCreator expects, for a portrait-locked preview. */
    private static int exifOrientation(int degrees) {
        switch (degrees) {
            case 90:
                return ExifInterface.ORIENTATION_ROTATE_90;
            case 180:
                return ExifInterface.ORIENTATION_ROTATE_180;
            case 270:
                return ExifInterface.ORIENTATION_ROTATE_270;
            default:
                return ExifInterface.ORIENTATION_NORMAL;
        }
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
