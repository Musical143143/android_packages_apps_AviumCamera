package com.avium.camera.camera;

import android.Manifest;

import com.avium.camera.R;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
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
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.Looper;
import android.util.Log;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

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

    // Video recording. While activeRecorder is set, the session outputs are the preview and the
    // recorder surface only. The recorder itself starts once that session is configured.
    private VideoRecorder activeRecorder;
    private boolean recordingStarted;
    private Range<Integer> recordFpsRange;
    private int recordStabilization = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF;
    /** Colour look and watermark for saved JPEG photos. Read on the background thread. */
    private PhotoFilter photoFilter = PhotoFilter.NONE;
    private boolean watermarkOn;

    /** A recorder waiting for its session's onClosed before it is finalized. */
    private VideoRecorder pendingRecorderStop;
    private static final long SESSION_CLOSE_TIMEOUT_MS = 1500;
    /** JPEG output used for video snapshots, sized to the recording (guaranteed alongside video). */
    private ImageReader snapshotReader;
    private Size recordSize;

    // HDR. AUTO needs the analysis stream to measure the scene, so it counts as wanting analysis.
    private HdrSetting hdrSetting = HdrSetting.OFF;
    private boolean autoHdrActive;
    /** Share of pixels at the darkest and brightest luma that mark a high-contrast frame. */
    private static final float AUTO_HDR_SHADOW_SHARE = 0.10f;
    private static final float AUTO_HDR_HIGHLIGHT_SHARE = 0.03f;
    private static final int AUTO_HDR_SHADOW_BIN = 16;
    private static final int AUTO_HDR_HIGHLIGHT_BIN = 240;

    // Analysis stream: a small YUV preview copy used for the histogram and zebra overlay.
    // Enabled only while the Pro overlays are on, because it costs a stream and CPU time.
    private static final int ANALYSIS_TARGET_WIDTH = 320;
    private static final int ANALYSIS_TARGET_HEIGHT = 240;
    private static final int ZEBRA_THRESHOLD = 240;
    private static final int ZEBRA_COLOR = 0xFFFF2D55;
    private static final int ANALYSIS_BUFFERS = 3;
    private ImageReader analysisReader;
    private boolean analysisEnabled;
    /** Set from the settings screen; detected faces steer the AF region. */
    private volatile boolean faceTracking;
    /** Latest face in upright coordinates, for portrait mode. Null when no face was seen. */
    private volatile PortraitComposer.Face lastFace;
    /** When on, analysis frames are scanned for QR codes and each new code is reported once. */
    private volatile boolean qrScanning;
    private volatile QrListener qrListener;
    private final AtomicBoolean qrBusy = new AtomicBoolean();
    private int qrFrameCounter;
    private String lastQrText;
    private static final int QR_EVERY_N_FRAMES = 10;

    // Panorama: while a sweep is active, every few analysis frames are converted to a small
    // colour image and registered against the previous accepted frame on the background thread.
    private static final int PANORAMA_WIDTH = 240;
    private static final int PANORAMA_EVERY_N_FRAMES = 3;
    private volatile PanoramaListener panoramaListener;
    private boolean panoramaActive;
    private PanoramaStitcher panorama;
    private int panoramaFrameCounter;
    private final AtomicBoolean panoramaBusy = new AtomicBoolean();

    // Motion photo: the still is held in memory while a short clip is recorded after it; the
    // two are then joined into one file. Only touched on the background thread.
    private static final long MOTION_CLIP_MS = 3000;
    private byte[] motionStill;
    private VideoRecorder motionRecorder;
    private final VideoRecorder.Listener motionListener = new VideoRecorder.Listener() {
        @Override
        public void onElapsed(long seconds) {
        }

        @Override
        public void onFinished(final Uri uri) {
            bg.post(new Runnable() {
                @Override
                public void run() {
                    finishMotion(uri);
                }
            });
        }

        @Override
        public void onFailed(int messageRes) {
            bg.post(new Runnable() {
                @Override
                public void run() {
                    saveMotionStill(takeMotionStill());
                }
            });
        }

        @Override
        public void onAutoStopRequested(int messageRes) {
            bg.post(new Runnable() {
                @Override
                public void run() {
                    stopMotionClip();
                }
            });
        }
    };
    private final FaceTracker faceTracker = new FaceTracker();
    private final AtomicBoolean faceBusy = new AtomicBoolean();
    private static final int FACE_EVERY_N_FRAMES = 6;
    private static final long FACE_REFOCUS_INTERVAL_MS = 1000L;
    private int faceFrameCounter;
    private long lastFaceFocusMs;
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
                boolean before = wantsAnalysis();
                mode = newMode;
                if (lens != null && !newMode.isSupportedBy(lens)) {
                    mode = CameraMode.PHOTO;
                }
                if (mode != CameraMode.PORTRAIT) {
                    lastFace = null;
                }
                if (mode != CameraMode.PANORAMA) {
                    panoramaActive = false;
                    panorama = null;
                }
                if (before != wantsAnalysis() && started && device != null && activeRecorder == null) {
                    rebuildSession();
                } else {
                    applyRepeating();
                }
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
                // While recording the session must not be rebuilt; the flag applies after stop.
                if (started && device != null && activeRecorder == null) {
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
                if (started && device != null && activeRecorder == null) {
                    rebuildSession();
                }
            }
        });
    }

    /**
     * Starts recording into {@code recorder}. The camera session is rebuilt with the recorder's
     * surface, and recording begins when that session is configured. Any failure is reported
     * through the recorder's listener, so the UI only needs to handle that one path.
     */
    public void startRecording(final VideoRecorder.Config config, final VideoRecorder recorder) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                beginRecording(config, recorder);
            }
        });
    }

    /** Pauses the active recording. Paused time is excluded from the recording length. */
    public void pauseRecording() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                VideoRecorder recording = activeRecorder;
                if (recording != null && recordingStarted) {
                    recording.pause();
                }
            }
        });
    }

    public void resumeRecording() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                VideoRecorder recording = activeRecorder;
                if (recording != null && recordingStarted) {
                    recording.resume();
                }
            }
        });
    }

    /** Sets the colour look and watermark for photos saved from now on. */
    public void setPhotoEffects(final PhotoFilter filter, final boolean watermark) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                photoFilter = filter;
                watermarkOn = watermark;
            }
        });
    }

    /**
     * Sets the HDR behaviour. The analysis stream is needed for AUTO, so switching into or out of
     * AUTO rebuilds the session when the stream's presence changes.
     */
    /** Enables face-driven autofocus. Runs only on the analysis stream, so it costs nothing when off. */
    /** Receives decoded QR text on the UI thread. Called once per distinct code while it stays in view. */
    public interface QrListener {
        void onQrDecoded(String text);
    }

    public void setQrListener(QrListener listener) {
        qrListener = listener;
    }

    /** Enables QR scanning on the analysis stream. */
    public void setQrScanning(final boolean enabled) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                boolean before = wantsAnalysis();
                qrScanning = enabled;
                lastQrText = null;
                if (before != wantsAnalysis() && started && device != null && activeRecorder == null) {
                    rebuildSession();
                }
            }
        });
    }

    public void setFaceTracking(final boolean enabled) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                boolean before = wantsAnalysis();
                faceTracking = enabled;
                if (!enabled) {
                    faceTracker.release();
                }
                if (before != wantsAnalysis() && started && device != null && activeRecorder == null) {
                    rebuildSession();
                }
            }
        });
    }

    public void setHdr(final HdrSetting setting) {
        bg.post(new Runnable() {
            @Override
            public void run() {
                boolean before = wantsAnalysis();
                hdrSetting = setting;
                autoHdrActive = false;
                if (before != wantsAnalysis() && started && device != null && activeRecorder == null) {
                    rebuildSession();
                } else {
                    applyRepeating();
                }
            }
        });
    }

    /** Stops the current recording, finalizes the file, and restores the photo preview session. */
    public void stopRecording() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                endRecording(true);
            }
        });
    }

    /** Captures a JPEG still and saves it through {@link PhotoSaver}. */
    public void capturePhoto() {
        bg.post(new Runnable() {
            @Override
            public void run() {
                if (motionRecorder != null) {
                    // A motion clip is still recording; the next still waits for it.
                    return;
                }
                if (mode == CameraMode.PANORAMA) {
                    togglePanorama();
                } else {
                    captureStill();
                }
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
            endRecording(false);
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
            endRecording(false);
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

            Size analysis = wantsAnalysis()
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
            VideoRecorder recording = activeRecorder;
            if (recording != null) {
                // Recording uses the preview, the recorder and a recording-sized JPEG for video
                // snapshots. Stills at photo size and analysis wait until the take ends.
                outputs.add(recording.getSurface());
                outputs.add(ensureSnapshotReader().getSurface());
            } else {
                outputs.add(jpegReader.getSurface());
                if (rawReader != null) {
                    outputs.add(rawReader.getSurface());
                }
                if (analysisReader != null) {
                    outputs.add(analysisReader.getSurface());
                }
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
                        // The session closed before it could record; drop the recording.
                        endRecording(false);
                        return;
                    }
                    session = configured;
                    if (activeRecorder != null && !recordingStarted) {
                        if (activeRecorder.start()) {
                            recordingStarted = true;
                        } else {
                            // The recorder has already reported why; fall back to the preview.
                            activeRecorder = null;
                            recordFpsRange = null;
                            rebuildSession();
                            return;
                        }
                    }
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
                public void onClosed(CameraCaptureSession closed) {
                    // Frames have stopped; a recording waiting on this session can be finalized.
                    stopPendingRecorder();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession failed) {
                    Log.e(TAG, "Session configuration failed");
                    endRecording(false);
                    postError(R.string.camera_error_configure, false);
                }
            };

    /**
     * Validates the request, picks sizes and frame rate, and rebuilds the session with the
     * recorder surface. Recording starts once that session is configured.
     */
    private void beginRecording(VideoRecorder.Config config, VideoRecorder recorder) {
        if (activeRecorder != null || !started || device == null || previewSurface == null
                || lens == null || characteristics == null) {
            recorder.cancel(R.string.record_error_not_ready);
            return;
        }
        StreamConfigurationMap map = characteristics.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = map == null ? null
                : chooseVideoSize(map.getOutputSizes(MediaRecorder.class), config.quality.height);
        if (size == null) {
            recorder.cancel(R.string.record_error_setup);
            return;
        }
        Range<Integer> range = chooseFpsRange(
                characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES),
                config.fps);
        int fps = range != null ? range.getUpper() : config.fps;
        int[] stabModes = characteristics.get(
                CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
        int stabilization = config.stabilize
                && containsInt(stabModes, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                ? CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                : CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF;

        VideoRecorder.Config adjusted = new VideoRecorder.Config(
                config.quality, fps, config.stabilize, config.audio);
        // prepare() reports its own failures through the recorder listener.
        if (!recorder.prepare(adjusted, size, jpegOrientation())) {
            return;
        }
        activeRecorder = recorder;
        recordingStarted = false;
        recordFpsRange = range;
        recordStabilization = stabilization;
        recordSize = size;
        rebuildSession();
    }

    /**
     * Stops recording. The session is closed before the recorder stops, so no frame can be
     * written after the file is finalized. The photo preview session is restored when asked.
     */
    private void endRecording(boolean reopenPreview) {
        VideoRecorder recording = activeRecorder;
        if (recording == null) {
            return;
        }
        boolean wasStarted = recordingStarted;
        activeRecorder = null;
        recordingStarted = false;
        recordFpsRange = null;
        if (!wasStarted) {
            closeSession();
            recording.cancel(R.string.record_error_start);
        } else if (session != null) {
            // close() is asynchronous: the recorder stops only once the session reports closed,
            // so no frame can reach MediaRecorder after it is finalized.
            pendingRecorderStop = recording;
            closeSession();
            bg.postDelayed(new Runnable() {
                @Override
                public void run() {
                    stopPendingRecorder();
                }
            }, SESSION_CLOSE_TIMEOUT_MS);
        } else {
            recording.stop();
        }
        if (reopenPreview && started && device != null) {
            rebuildSession();
        }
    }

    /** Stops the recorder that was waiting for its session to close, if it still is. */
    private void stopPendingRecorder() {
        VideoRecorder waiting = pendingRecorderStop;
        if (waiting != null) {
            pendingRecorderStop = null;
            waiting.stop();
        }
    }

    /** The 16:9 size at or below the target height, largest first; any aspect if none fits. */
    static Size chooseVideoSize(Size[] sizes, int targetHeight) {
        if (sizes == null || sizes.length == 0) {
            return null;
        }
        final float sixteenNine = 16f / 9f;
        Size best = null;
        for (Size s : sizes) {
            if (Math.abs((float) s.getWidth() / s.getHeight() - sixteenNine) > 0.02f) {
                continue;
            }
            if (s.getHeight() > targetHeight) {
                continue;
            }
            if (best == null || s.getHeight() > best.getHeight()) {
                best = s;
            }
        }
        return best != null ? best : chooseBySize(sizes, sixteenNine, Long.MAX_VALUE);
    }

    /**
     * Range with the highest upper bound not above {@code fps}, preferring a fixed range
     * (lower == upper). Null if the lens offers nothing at or below that rate.
     */
    static Range<Integer> chooseFpsRange(Range<Integer>[] ranges, int fps) {
        if (ranges == null) {
            return null;
        }
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() > fps) {
                continue;
            }
            if (best == null || r.getUpper() > best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) {
                best = r;
            }
        }
        return best;
    }

    /** Video-only request settings, applied after the shared ones. */
    private void applyVideoSettings(CaptureRequest.Builder builder) {
        if (recordFpsRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, recordFpsRange);
        }
        builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, recordStabilization);
    }

    /** Builds the repeating request from the current settings and submits it. */
    private void applyRepeating() {
        if (session == null || device == null) {
            return;
        }
        VideoRecorder recording = activeRecorder;
        try {
            CaptureRequest.Builder builder = device.createCaptureRequest(
                    recording != null ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(previewSurface);
            if (recording != null) {
                builder.addTarget(recording.getSurface());
            }
            applyCommon(builder);
            if (recording != null) {
                applyVideoSettings(builder);
            }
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
        int scene = effectiveSceneMode();
        if (!pro.overridesSceneMode() && scene != CameraMetadata.CONTROL_SCENE_MODE_DISABLED
                && containsInt(available, scene)) {
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE);
            builder.set(CaptureRequest.CONTROL_SCENE_MODE, scene);
        } else {
            builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        }

        int[] afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (mode == CameraMode.MACRO && lens != null && lens.supportsMacro
                && containsInt(afModes, CameraMetadata.CONTROL_AF_MODE_MACRO)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_MACRO);
        } else if (containsInt(afModes, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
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

    /** Scene mode for the current mode, with HDR applied to photos when the setting asks for it. */
    private int effectiveSceneMode() {
        boolean hdrWanted = hdrSetting == HdrSetting.ON
                || (hdrSetting == HdrSetting.AUTO && autoHdrActive);
        if (mode == CameraMode.PHOTO && hdrWanted && lens != null && lens.supportsHdrScene) {
            return CameraMetadata.CONTROL_SCENE_MODE_HDR;
        }
        return mode.sceneMode;
    }

    /** The JPEG reader for video snapshots, created at the recording size. */
    private ImageReader ensureSnapshotReader() {
        if (snapshotReader == null || snapshotReader.getWidth() != recordSize.getWidth()
                || snapshotReader.getHeight() != recordSize.getHeight()) {
            if (snapshotReader != null) {
                snapshotReader.close();
            }
            snapshotReader = ImageReader.newInstance(recordSize.getWidth(), recordSize.getHeight(),
                    ImageFormat.JPEG, JPEG_MAX_IMAGES);
            snapshotReader.setOnImageAvailableListener(onJpegAvailable, bg);
        }
        return snapshotReader;
    }

    /** Whether the analysis stream must run: for the overlays, or to measure the scene for AUTO HDR. */
    private boolean wantsAnalysis() {
        return analysisEnabled || faceTracking || qrScanning || mode == CameraMode.PORTRAIT
                || mode == CameraMode.PANORAMA
                || (hdrSetting == HdrSetting.AUTO && lens != null && lens.supportsHdrScene);
    }

    /**
     * Auto HDR: turns the HDR scene on while the frame has both clipped shadows and clipped
     * highlights. Runs on the background thread for each analysed frame.
     */
    private void updateAutoHdr(int[] luma, int total) {
        if (hdrSetting != HdrSetting.AUTO || lens == null || !lens.supportsHdrScene || total <= 0) {
            return;
        }
        long dark = 0;
        for (int i = 0; i < AUTO_HDR_SHADOW_BIN; i++) {
            dark += luma[i];
        }
        long bright = 0;
        for (int i = AUTO_HDR_HIGHLIGHT_BIN; i < luma.length; i++) {
            bright += luma[i];
        }
        boolean wanted = dark > AUTO_HDR_SHADOW_SHARE * total && bright > AUTO_HDR_HIGHLIGHT_SHARE * total;
        if (wanted != autoHdrActive) {
            autoHdrActive = wanted;
            applyRepeating();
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

    /** Stills per press in burst mode. */
    private static final int BURST_COUNT = 10;

    /**
     * Submits a burst of identical still requests in one call. Each JPEG is saved by the same
     * path as a single photo, so the gallery receives every frame.
     */
    private void captureBurst() {
        if (session == null || device == null || jpegReader == null) {
            postPhotoFailed(new IllegalStateException("Camera is not ready."));
            return;
        }
        try {
            List<CaptureRequest> requests = new ArrayList<>(BURST_COUNT);
            for (int i = 0; i < BURST_COUNT; i++) {
                CaptureRequest.Builder builder = device.createCaptureRequest(
                        CameraDevice.TEMPLATE_STILL_CAPTURE);
                builder.addTarget(jpegReader.getSurface());
                applyCommon(builder);
                builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT,
                        CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE);
                builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation());
                builder.set(CaptureRequest.JPEG_QUALITY, (byte) JPEG_QUALITY);
                requests.add(builder.build());
            }
            session.captureBurst(requests, new CaptureCallbackAdapter() {
                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request,
                                            CaptureFailure failure) {
                    postPhotoFailed(new IllegalStateException("Burst frame failed: " + failure.getReason()));
                }
            }, bg);
        } catch (CameraAccessException | IllegalStateException e) {
            postPhotoFailed(e);
        }
    }

    private void captureStill() {
        // While recording, a still is a video snapshot: JPEG at the recording size, no RAW.
        final boolean snapshot = activeRecorder != null;
        if (!snapshot && mode == CameraMode.BURST) {
            captureBurst();
            return;
        }
        if (snapshot && !recordingStarted) {
            postPhotoFailed(new IllegalStateException("Recording is still starting."));
            return;
        }
        ImageReader target = snapshot ? snapshotReader : jpegReader;
        if (session == null || device == null || target == null) {
            postPhotoFailed(new IllegalStateException("Camera is not ready."));
            return;
        }
        try {
            CaptureRequest.Builder builder = device.createCaptureRequest(snapshot
                    ? CameraDevice.TEMPLATE_VIDEO_SNAPSHOT : CameraDevice.TEMPLATE_STILL_CAPTURE);
            builder.addTarget(target.getSurface());
            if (!snapshot && rawReader != null) {
                builder.addTarget(rawReader.getSurface());
            }
            applyCommon(builder);
            builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, snapshot
                    ? CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_SNAPSHOT
                    : CameraMetadata.CONTROL_CAPTURE_INTENT_STILL_CAPTURE);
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
                    if (snapshot || rawReader == null) {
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
                    // acquireNextImage, not acquireLatestImage: a burst delivers frames faster
                    // than they are saved, and the latest-only read would silently drop frames.
                    Image image = reader.acquireNextImage();
                    if (image == null) {
                        return;
                    }
                    try {
                        ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                        byte[] bytes = new byte[buffer.remaining()];
                        buffer.get(bytes);
                        if (mode == CameraMode.MOTION && activeRecorder == null && motionRecorder == null) {
                            startMotionClip(bytes);
                            return;
                        }
                        PhotoPostProcessor.Options options = new PhotoPostProcessor.Options(
                                photoFilter, watermarkOn, jpegOrientation(),
                                mode == CameraMode.DOCUMENT,
                                mode == CameraMode.PORTRAIT ? lastFace : null);
                        photoSaver.saveProcessed(bytes, options, new PhotoSaver.Callback() {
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
                        updateAutoHdr(histogram, w * h);
                        maybeTrackFaces(image, w, h);
                        maybeScanQr(image, w, h);
                        maybeAddPanoramaFrame(image, w, h);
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
        endRecording(false);
        closeSession();
        if (jpegReader != null) {
            jpegReader.close();
            jpegReader = null;
        }
        if (snapshotReader != null) {
            snapshotReader.close();
            snapshotReader = null;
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
    /** Copies a throttled luma frame and decodes it off the analysis thread; must run while the image is open. */
    /** Receives panorama progress and the final result on the UI thread. */
    public interface PanoramaListener {
        /** Sent when a sweep starts or stops, and each time a frame is accepted. */
        void onPanoramaProgress(boolean sweeping, int frames);

        /** Sent once the stitched image is saved, or when it could not be built. */
        void onPanoramaResult(boolean saved, int frames);
    }

    public void setPanoramaListener(PanoramaListener listener) {
        panoramaListener = listener;
    }

    /** Shutter in Panorama mode: the first press starts a sweep, the second stitches and saves. */
    private void togglePanorama() {
        if (!panoramaActive) {
            panorama = new PanoramaStitcher();
            panoramaActive = true;
            panoramaFrameCounter = 0;
            notifyPanorama(true, 0);
            return;
        }
        panoramaActive = false;
        final PanoramaStitcher finished = panorama;
        panorama = null;
        final int frames = finished == null ? 0 : finished.frameCount();
        PanoramaStitcher.Result result = frames < 2 ? null : finished.render();
        if (result == null) {
            notifyPanoramaResult(false, frames);
            return;
        }
        final Bitmap bitmap = Bitmap.createBitmap(result.argb, result.width, result.height,
                Bitmap.Config.ARGB_8888);
        photoSaver.saveWith(PhotoSaver.MIME_JPEG, ".jpg", new PhotoSaver.StreamWriter() {
            @Override
            public void write(OutputStream out) throws IOException {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                    throw new IOException("Panorama JPEG encode failed");
                }
            }
        }, new PhotoSaver.Callback() {
            @Override
            public void onSaved(Uri uri) {
                bitmap.recycle();
                notifyPanoramaResult(true, frames);
            }

            @Override
            public void onFailed(Exception e) {
                bitmap.recycle();
                notifyPanoramaResult(false, frames);
            }
        });
    }

    /**
     * Converts a throttled analysis frame to a small colour image (nearest sampling of Y, U and V)
     * and queues it for registration. Must be called while the image is still open.
     */
    private void maybeAddPanoramaFrame(Image image, int w, int h) {
        if (!panoramaActive || panoramaBusy.get() || ++panoramaFrameCounter % PANORAMA_EVERY_N_FRAMES != 0) {
            return;
        }
        int tw = Math.min(PANORAMA_WIDTH, w);
        int step = Math.max(1, w / tw);
        int th = h / step;
        if (tw <= 0 || th <= 0) {
            return;
        }
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        int yStride = planes[0].getRowStride();
        ByteBuffer uBuf = planes[1].getBuffer();
        int uStride = planes[1].getRowStride();
        int uPix = planes[1].getPixelStride();
        ByteBuffer vBuf = planes[2].getBuffer();
        int vStride = planes[2].getRowStride();
        int vPix = planes[2].getPixelStride();
        final int[] argb = new int[tw * th];
        for (int oy = 0; oy < th; oy++) {
            int sy = oy * step;
            for (int ox = 0; ox < tw; ox++) {
                int sx = ox * step;
                int y = yBuf.get(sy * yStride + sx) & 0xFF;
                int u = (uBuf.get((sy >> 1) * uStride + (sx >> 1) * uPix) & 0xFF) - 128;
                int v = (vBuf.get((sy >> 1) * vStride + (sx >> 1) * vPix) & 0xFF) - 128;
                int r = clamp8(y + ((1436 * v) >> 10));
                int g = clamp8(y - ((352 * u + 731 * v) >> 10));
                int b = clamp8(y + ((1814 * u) >> 10));
                argb[oy * tw + ox] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        final int fw = tw;
        final int fh = th;
        panoramaBusy.set(true);
        bg.post(new Runnable() {
            @Override
            public void run() {
                try {
                    PanoramaStitcher p = panorama;
                    if (!panoramaActive || p == null) {
                        return;
                    }
                    if (p.addFrame(argb, fw, fh)) {
                        notifyPanorama(true, p.frameCount());
                    }
                } finally {
                    panoramaBusy.set(false);
                }
            }
        });
    }

    private static int clamp8(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private void notifyPanorama(final boolean sweeping, final int frames) {
        final PanoramaListener target = panoramaListener;
        if (target == null) {
            return;
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                target.onPanoramaProgress(sweeping, frames);
            }
        });
    }

    private void notifyPanoramaResult(final boolean saved, final int frames) {
        final PanoramaListener target = panoramaListener;
        if (target == null) {
            return;
        }
        ui.post(new Runnable() {
            @Override
            public void run() {
                target.onPanoramaResult(saved, frames);
            }
        });
    }

    /**
     * Starts the clip that follows a motion-photo still. The still is kept as taken, without the
     * photo filter or watermark, because it has to be joined with the clip unchanged.
     */
    private void startMotionClip(byte[] still) {
        motionStill = still;
        VideoRecorder recorder = new VideoRecorder(context, motionListener);
        motionRecorder = recorder;
        VideoRecorder.Config config = new VideoRecorder.Config(
                VideoRecorder.Quality.HD_720, 30, false, false);
        beginRecording(config, recorder);
        if (activeRecorder != recorder) {
            // beginRecording reported the failure through the listener, which saves the still.
            return;
        }
        bg.postDelayed(new Runnable() {
            @Override
            public void run() {
                stopMotionClip();
            }
        }, MOTION_CLIP_MS);
    }

    private void stopMotionClip() {
        if (motionRecorder != null && activeRecorder == motionRecorder) {
            endRecording(true);
        }
    }

    /** Takes the held still and clears the motion state. Background thread only. */
    private byte[] takeMotionStill() {
        byte[] still = motionStill;
        motionStill = null;
        motionRecorder = null;
        return still;
    }

    /** Joins the held still with the finished clip, then removes the clip from the gallery. */
    private void finishMotion(Uri clip) {
        byte[] still = takeMotionStill();
        if (still == null) {
            return;
        }
        byte[] file = null;
        try {
            byte[] video = readClip(clip);
            file = MotionPhoto.build(still, video, 0L);
        } catch (IOException | IllegalArgumentException | RuntimeException e) {
            Log.w(TAG, "Motion photo join failed; saving the still only", e);
        }
        try {
            context.getContentResolver().delete(clip, null, null);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not remove the temporary clip", e);
        }
        saveMotionStill(file != null ? file : still);
    }

    private byte[] readClip(Uri clip) throws IOException {
        try (InputStream in = context.getContentResolver().openInputStream(clip)) {
            if (in == null) {
                throw new IOException("Clip unavailable");
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    private void saveMotionStill(final byte[] bytes) {
        if (bytes == null) {
            return;
        }
        photoSaver.saveWith(PhotoSaver.MIME_JPEG, ".jpg", new PhotoSaver.StreamWriter() {
            @Override
            public void write(OutputStream out) throws IOException {
                out.write(bytes);
            }
        }, new PhotoSaver.Callback() {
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
    }

    private void maybeScanQr(Image image, int w, int h) {
        if (!qrScanning || qrBusy.get() || ++qrFrameCounter % QR_EVERY_N_FRAMES != 0) {
            return;
        }
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int stride = plane.getRowStride();
        final byte[] copy = new byte[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                copy[y * w + x] = buf.get(y * stride + x);
            }
        }
        qrBusy.set(true);
        bg.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!qrScanning) {
                        return;
                    }
                    String text = QrDecoder.decode(copy, w, h);
                    if (text == null) {
                        lastQrText = null;
                        return;
                    }
                    if (text.equals(lastQrText)) {
                        return;
                    }
                    lastQrText = text;
                    final QrListener target = qrListener;
                    if (target != null) {
                        ui.post(new Runnable() {
                            @Override
                            public void run() {
                                target.onQrDecoded(text);
                            }
                        });
                    }
                } finally {
                    qrBusy.set(false);
                }
            }
        });
    }

    /**
     * Copies a throttled luma frame and runs face detection off the analysis thread.
     * Must be called while the image is still open.
     */
    private void maybeTrackFaces(Image image, int w, int h) {
        if (!(faceTracking || mode == CameraMode.PORTRAIT) || faceBusy.get()) {
            return;
        }
        if (++faceFrameCounter % FACE_EVERY_N_FRAMES != 0) {
            return;
        }
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int stride = plane.getRowStride();
        final byte[] copy = new byte[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                copy[y * w + x] = buf.get(y * stride + x);
            }
        }
        final int rotation = jpegOrientation();
        faceBusy.set(true);
        bg.post(new Runnable() {
            @Override
            public void run() {
                try {
                    float[] c = faceTracker.detect(copy, w, h, rotation);
                    if (c == null) {
                        lastFace = null;
                    } else {
                        lastFace = new PortraitComposer.Face(c[2], c[3], c[4]);
                        long now = SystemClock.uptimeMillis();
                        if (faceTracking && now - lastFaceFocusMs >= FACE_REFOCUS_INTERVAL_MS) {
                            lastFaceFocusMs = now;
                            triggerFocus(c[0], c[1]);
                        }
                    }
                } finally {
                    faceBusy.set(false);
                }
            }
        });
    }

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
