package com.avium.camera.ui;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraManager;
import android.net.Uri;
import android.os.Bundle;
import android.util.Size;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.avium.camera.R;
import com.avium.camera.camera.CameraCatalog;
import com.avium.camera.camera.CameraEngine;
import com.avium.camera.camera.CameraMode;
import com.avium.camera.camera.CameraSettings;
import com.avium.camera.camera.HdrSetting;
import com.avium.camera.camera.PhotoFilter;
import com.avium.camera.camera.PhotoSaver;
import com.avium.camera.camera.ProSettings;
import com.avium.camera.camera.VideoRecorder;
import com.avium.camera.ui.glass.ExposureSliderView;
import com.avium.camera.ui.glass.FocusRingView;
import com.avium.camera.ui.glass.GridOverlayView;
import com.avium.camera.ui.glass.HistogramView;
import com.avium.camera.ui.glass.LevelView;
import com.avium.camera.ui.glass.ZebraOverlayView;
import com.avium.camera.ui.glass.GlassSegmentedControl;
import com.avium.camera.ui.glass.ShutterButton;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main camera screen. Owns the UI and forwards user intent to {@link CameraEngine}.
 *
 * Camera discovery runs off the main thread and the preview starts as soon as the preview
 * surface and the camera are both ready. The camera is released in onStop so other apps can use it.
 */
public final class CameraActivity extends Activity implements CameraEngine.Listener,
        CameraEngine.PanoramaListener {

    private static final int REQUEST_PERMISSIONS = 42;
    private static final int REQUEST_AUDIO = 43;
    private static final long STATUS_HOLD_MS = 2500L;

    private CameraPreviewView preview;
    private FocusRingView focusRing;
    private TextView status;
    private ImageButton flashButton;
    private ImageButton switchButton;
    private ExposureSliderView exposureSlider;
    private GlassSegmentedControl lensSelector;
    private GlassSegmentedControl modeSelector;
    private ImageView galleryThumbnail;
    private TextView rawToggle;
    private TextView proToggle;
    private ScrollView proScroll;
    private ProPanelView proPanel;
    private GridOverlayView gridOverlay;
    private ZebraOverlayView zebraOverlay;
    private HistogramView histogram;
    private LevelView levelView;
    private final Matrix previewTransform = new Matrix();
    private boolean zebraOn;
    private boolean histogramOn;
    private ShutterButton shutter;
    private View topBar;
    private View controls;

    // Video recording UI. The engine owns the session; VideoRecorder owns the file.
    private View recordStatus;
    private View recordDot;
    private TextView recordTimer;
    private ImageButton pauseButton;
    private ImageButton snapshotButton;
    private ImageButton settingsButton;
    private ImageButton quickSettingsButton;
    private QuickSettingsSheet quickSettings;
    private CameraSettings settings;
    private View videoOptions;
    private TextView videoQuality;
    private TextView videoFps;
    private TextView videoAudio;
    private TextView videoStabilize;
    private ObjectAnimator dotPulse;
    private TextView hdrToggle;
    private View photoOptions;
    private TextView filterToggle;
    private TextView watermarkToggle;
    private PhotoFilter photoFilter = PhotoFilter.NONE;
    private boolean watermarkOn;
    private HdrSetting hdrSetting = HdrSetting.OFF;
    private boolean recordingActive;
    private boolean recordingPaused;
    private boolean recordingStopping;
    private boolean pendingAudioRecord;
    private long recordElapsed;
    /** A notice to show with the saved video, such as an automatic stop for storage or heat. */
    private int pendingNoticeRes;
    private VideoRecorder.Quality videoQualityChoice = VideoRecorder.Quality.FHD_1080;
    private int videoFpsChoice = 30;
    private boolean videoAudioOn = true;
    private boolean videoStabilizeOn;

    private CameraManager cameraManager;
    private PhotoSaver photoSaver;
    private CameraEngine engine;
    private ExecutorService background;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector tapDetector;

    private CameraCatalog.Catalog catalog;
    private final List<CameraCatalog.Lens> lensChips = new ArrayList<>();
    private final List<CameraMode> modes = new ArrayList<>();
    private CameraCatalog.Lens currentLens;
    private CameraCatalog.Lens lastBackLens;
    private Uri lastPhotoUri;
    private boolean frontActive;
    private boolean flashOn;
    private boolean rawOn;
    private ProSettings.Capabilities proCapabilities;
    private CameraMode mode = CameraMode.PHOTO;
    private float zoom = 1f;
    private boolean visible;

    private final Runnable clearStatus = new Runnable() {
        @Override
        public void run() {
            status.setVisibility(View.GONE);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_camera);

        preview = findViewById(R.id.preview);
        focusRing = findViewById(R.id.focus_ring);
        status = findViewById(R.id.camera_status);
        flashButton = findViewById(R.id.flash_button);
        switchButton = findViewById(R.id.switch_camera);
        exposureSlider = findViewById(R.id.exposure_slider);
        lensSelector = findViewById(R.id.lens_selector);
        modeSelector = findViewById(R.id.mode_selector);
        galleryThumbnail = findViewById(R.id.gallery_thumbnail);
        rawToggle = findViewById(R.id.raw_toggle);
        proToggle = findViewById(R.id.pro_toggle);
        proScroll = findViewById(R.id.pro_scroll);
        proPanel = findViewById(R.id.pro_panel);
        gridOverlay = findViewById(R.id.grid_overlay);
        zebraOverlay = findViewById(R.id.zebra_overlay);
        histogram = findViewById(R.id.histogram);
        levelView = findViewById(R.id.level);
        shutter = findViewById(R.id.shutter);
        topBar = findViewById(R.id.top_bar);
        controls = findViewById(R.id.controls);
        hdrToggle = findViewById(R.id.hdr_toggle);
        recordStatus = findViewById(R.id.record_status);
        recordDot = findViewById(R.id.record_dot);
        recordTimer = findViewById(R.id.record_timer);
        pauseButton = findViewById(R.id.pause_button);
        snapshotButton = findViewById(R.id.snapshot_button);
        settingsButton = findViewById(R.id.settings_button);
        quickSettingsButton = findViewById(R.id.quick_settings_button);
        videoOptions = findViewById(R.id.video_options);
        photoOptions = findViewById(R.id.photo_options);
        filterToggle = findViewById(R.id.filter_toggle);
        watermarkToggle = findViewById(R.id.watermark_toggle);
        videoQuality = findViewById(R.id.video_quality);
        videoFps = findViewById(R.id.video_fps);
        videoAudio = findViewById(R.id.video_audio);
        videoStabilize = findViewById(R.id.video_stabilize);
        dotPulse = ObjectAnimator.ofFloat(recordDot, View.ALPHA, 1f, 0.25f);
        dotPulse.setDuration(700);
        dotPulse.setRepeatCount(ObjectAnimator.INFINITE);
        dotPulse.setRepeatMode(ObjectAnimator.REVERSE);

        cameraManager = getSystemService(CameraManager.class);
        photoSaver = new PhotoSaver(getContentResolver());
        engine = new CameraEngine(this, cameraManager, photoSaver);
        settings = new CameraSettings(this);
        loadDefaults();
        engine.setListener(this);
        engine.setQrListener(this::onQrDecoded);
        engine.setPanoramaListener(this);
        background = Executors.newSingleThreadExecutor();

        setupWindowInsets();
        setupPreview();
        updateDisplayRotation();
        setupControls();

        if (hasCameraPermission()) {
            discoverCameras();
        } else {
            requestPermissions(new String[] {Manifest.permission.CAMERA}, REQUEST_PERMISSIONS);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        updateDisplayRotation();
    }

    /** Reads the current display rotation and passes it to the preview and the engine. */
    private void updateDisplayRotation() {
        android.view.Display display = getDisplay();
        if (display == null) {
            return;
        }
        int degrees = display.getRotation() * 90;
        preview.setDisplayRotation(degrees);
        engine.setDisplayRotation(degrees);
        levelView.setDisplayRotation(degrees);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        maybeStartCamera();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Defaults may have changed on the settings screen; pick them up before the user sees them.
        if (settings != null) {
            loadDefaults();
            updateVideoOptions();
            updatePhotoOptions();
            updateHdrToggle();
            refreshShutterAndOptions();
        }
    }

    @Override
    protected void onStop() {
        if (quickSettings != null) {
            quickSettings.dismiss();
        }
        visible = false;
        engine.stop();
        super.onStop();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // Under memory pressure, drop the decoded thumbnail; it reloads when the next photo is saved.
        if (level >= TRIM_MEMORY_RUNNING_LOW && galleryThumbnail != null) {
            galleryThumbnail.setImageDrawable(null);
        }
    }

    @Override
    protected void onDestroy() {
        engine.release();
        photoSaver.shutdown();
        background.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_AUDIO) {
            // Audio is optional: a denial still records video, with a notice.
            boolean granted = grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (!granted) {
                showStatus(getString(R.string.record_permission_audio), false);
            }
            if (pendingAudioRecord) {
                pendingAudioRecord = false;
                beginRecordingUi(granted);
            }
            return;
        }
        if (requestCode != REQUEST_PERMISSIONS) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            discoverCameras();
        } else {
            showStatus(getString(R.string.permission_rationale), true);
        }
    }

    // ------------------------------------------------------------------
    // Setup.
    // ------------------------------------------------------------------

    private boolean hasCameraPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    /** Keeps the top bar and controls clear of the status bar, notch and gesture bar. */
    private void setupWindowInsets() {
        final View root = findViewById(R.id.root);
        final int edge = getResources().getDimensionPixelSize(R.dimen.edge_margin);
        final int baseTop = (int) (12 * getResources().getDisplayMetrics().density);
        final int baseBottom = (int) (24 * getResources().getDisplayMetrics().density);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            topBar.setPadding(edge, baseTop + bars.top, edge, 0);
            controls.setPadding(edge, 0, edge, baseBottom + bars.bottom);
            return insets;
        });
    }

    private void setupPreview() {
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
                engine.attachPreview(surface);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                engine.detachPreview();
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {
            }
        });

        scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float requested = zoom * detector.getScaleFactor();
                engine.setZoom(requested);
                return true;
            }
        });

        tapDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                float[] n = preview.viewToBufferNormalized(e.getX(), e.getY());
                if (n == null) {
                    return true;
                }
                focusRing.show(e.getX(), e.getY(), false);
                engine.focusAt(n[0], n[1]);
                return true;
            }
        });

        preview.setOnTouchListener((v, event) -> {
            scaleDetector.onTouchEvent(event);
            tapDetector.onTouchEvent(event);
            return true;
        });
    }

    private void setupControls() {
        shutter.setOnShutterListener(() -> {
            if (mode == CameraMode.VIDEO) {
                toggleRecording();
            } else {
                engine.capturePhoto();
            }
        });

        pauseButton.setOnClickListener(v -> togglePause());
        quickSettingsButton.setOnClickListener(v -> showQuickSettings());
        settingsButton.setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        snapshotButton.setOnClickListener(v -> engine.capturePhoto());

        videoQuality.setOnClickListener(v -> {
            VideoRecorder.Quality[] all = VideoRecorder.Quality.values();
            videoQualityChoice = all[(videoQualityChoice.ordinal() + 1) % all.length];
            updateVideoOptions();
        });
        videoFps.setOnClickListener(v -> {
            videoFpsChoice = videoFpsChoice == 30 ? 60 : 30;
            updateVideoOptions();
        });
        videoAudio.setOnClickListener(v -> {
            videoAudioOn = !videoAudioOn;
            updateVideoOptions();
        });
        videoStabilize.setOnClickListener(v -> {
            videoStabilizeOn = !videoStabilizeOn;
            updateVideoOptions();
        });
        updateVideoOptions();

        filterToggle.setOnClickListener(v -> {
            photoFilter = photoFilter.next();
            updatePhotoOptions();
        });
        watermarkToggle.setOnClickListener(v -> {
            watermarkOn = !watermarkOn;
            updatePhotoOptions();
        });
        updatePhotoOptions();

        flashButton.setOnClickListener(v -> {
            flashOn = !flashOn;
            engine.setFlash(flashOn);
            updateFlashIcon();
        });

        switchButton.setOnClickListener(v -> toggleFrontBack());

        proToggle.setOnClickListener(v -> {
            boolean show = proScroll.getVisibility() != View.VISIBLE;
            proScroll.setVisibility(show ? View.VISIBLE : View.GONE);
            proToggle.setTextColor(getColor(show ? R.color.accent : R.color.label_secondary));
        });

        proPanel.setCallback(new ProPanelView.Callback() {
            @Override
            public void onExposureChanged(int iso, long nanoseconds) {
                engine.setManualExposure(iso, nanoseconds);
            }

            @Override
            public void onExposureAuto() {
                engine.setManualExposure(null, null);
            }

            @Override
            public void onFocusChanged(float diopters) {
                engine.setManualFocus(diopters);
            }

            @Override
            public void onFocusAuto() {
                engine.setManualFocus(null);
            }

            @Override
            public void onWhiteBalanceChanged(int awbMode) {
                engine.setWhiteBalance(awbMode);
            }

            @Override
            public void onLockChanged(ProPanelView.Lock lock, boolean locked) {
                switch (lock) {
                    case AE:
                        engine.setAeLock(locked);
                        break;
                    case AF:
                        engine.setAfLock(locked);
                        break;
                    case AWB:
                    default:
                        engine.setAwbLock(locked);
                        break;
                }
            }

            @Override
            public void onOverlayChanged(ProPanelView.Overlay overlay, boolean on) {
                setOverlay(overlay, on);
            }
        });

        hdrToggle.setOnClickListener(v -> cycleHdr());

        rawToggle.setOnClickListener(v -> {
            rawOn = !rawOn;
            engine.setRawEnabled(rawOn);
            updateRawToggle();
        });

        galleryThumbnail.setOnClickListener(v -> openLastPhoto());
        galleryThumbnail.setClipToOutline(true);
        galleryThumbnail.setOutlineProvider(ViewOutlineProvider.BACKGROUND);

        exposureSlider.setOnExposureListener(index -> engine.setExposureIndex(index));

        lensSelector.setOnSegmentSelectedListener(index -> {
            if (index >= 0 && index < lensChips.size()) {
                selectLens(lensChips.get(index));
            }
        });

        modeSelector.setOnSegmentSelectedListener(index -> {
            if (recordingActive) {
                return; // The mode row is locked while recording.
            }
            if (index >= 0 && index < modes.size()) {
                mode = modes.get(index);
                engine.setMode(mode);
                refreshShutterAndOptions();
            }
        });
    }

    // ------------------------------------------------------------------
    // Camera discovery and lens/mode selection.
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Video recording (UI side).
    // ------------------------------------------------------------------

    private void toggleRecording() {
        if (recordingActive) {
            stopRecordingFromUi();
        } else {
            startRecordingFromUi();
        }
    }

    private void startRecordingFromUi() {
        if (recordingActive || catalog == null) {
            return;
        }
        if (videoAudioOn && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            pendingAudioRecord = true;
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQUEST_AUDIO);
            return;
        }
        beginRecordingUi(true);
    }

    /** Starts the recording. {@code microphoneAllowed} is false when the user declined audio. */
    private void beginRecordingUi(boolean microphoneAllowed) {
        boolean audio = videoAudioOn && microphoneAllowed;
        VideoRecorder recorder = new VideoRecorder(this, videoListener);
        VideoRecorder.Config config = new VideoRecorder.Config(
                videoQualityChoice, videoFpsChoice, videoStabilizeOn, audio);
        recordingActive = true;
        recordingPaused = false;
        recordingStopping = false;
        pendingNoticeRes = 0;
        recordDot.setAlpha(1f);
        recordStatus.setVisibility(View.VISIBLE);
        pauseButton.setVisibility(View.VISIBLE);
        snapshotButton.setVisibility(View.VISIBLE);
        pauseButton.setImageResource(R.drawable.ic_record_pause);
        pauseButton.setContentDescription(getString(R.string.record_pause));
        updateRecordTimer(0);
        dotPulse.start();
        shutter.setRecording(true);
        setRecordingLocked(true);
        refreshShutterAndOptions();
        engine.startRecording(config, recorder);
    }

    private void stopRecordingFromUi() {
        if (!recordingActive || recordingStopping) {
            return;
        }
        recordingStopping = true;
        engine.stopRecording();
    }

    private void togglePause() {
        if (!recordingActive || recordingStopping) {
            return;
        }
        recordingPaused = !recordingPaused;
        if (recordingPaused) {
            engine.pauseRecording();
            dotPulse.cancel();
            recordDot.setAlpha(0.35f);
        } else {
            engine.resumeRecording();
            recordDot.setAlpha(1f);
            dotPulse.start();
        }
        pauseButton.setImageResource(recordingPaused
                ? R.drawable.ic_record_resume : R.drawable.ic_record_pause);
        pauseButton.setContentDescription(getString(
                recordingPaused ? R.string.record_resume : R.string.record_pause));
        updateRecordTimer(recordElapsed);
    }

    /** Returns the top bar and controls to their idle state once the file is finished. */
    private void finishRecordingUi() {
        recordingActive = false;
        recordingPaused = false;
        recordingStopping = false;
        dotPulse.cancel();
        recordDot.setAlpha(1f);
        recordStatus.setVisibility(View.GONE);
        pauseButton.setVisibility(View.GONE);
        snapshotButton.setVisibility(View.GONE);
        shutter.setRecording(false);
        setRecordingLocked(false);
        refreshShutterAndOptions();
    }

    /** Dims and disables the controls that cannot change while a take is running. */
    private void setRecordingLocked(boolean locked) {
        View[] lockable = {lensSelector, modeSelector, switchButton, flashButton, proToggle, rawToggle, hdrToggle};
        for (View v : lockable) {
            v.setEnabled(!locked);
            v.setAlpha(locked ? 0.4f : 1f);
        }
    }

    /** Shows the video options only in video mode and only when no take is running. */
    private void refreshShutterAndOptions() {
        boolean video = mode == CameraMode.VIDEO;
        shutter.setVideoMode(video);
        videoOptions.setVisibility(video && !recordingActive ? View.VISIBLE : View.GONE);
        photoOptions.setVisibility(!video && !recordingActive ? View.VISIBLE : View.GONE);
        boolean hdrAvailable = mode == CameraMode.PHOTO && currentLens != null
                && currentLens.supportsHdrScene && !recordingActive;
        hdrToggle.setVisibility(hdrAvailable ? View.VISIBLE : View.GONE);
        if (currentLens != null && !currentLens.supportsHdrScene && hdrSetting != HdrSetting.OFF) {
            hdrSetting = HdrSetting.OFF;
            engine.setHdr(hdrSetting);
        }
        updateHdrToggle();
    }

    private void setOverlay(ProPanelView.Overlay overlay, boolean on) {
        switch (overlay) {
            case GRID:
                gridOverlay.setVisibility(on ? View.VISIBLE : View.GONE);
                break;
            case ZEBRA:
                zebraOn = on;
                zebraOverlay.setVisibility(on ? View.VISIBLE : View.GONE);
                updateAnalysis();
                break;
            case HISTOGRAM:
                histogramOn = on;
                histogram.setVisibility(on ? View.VISIBLE : View.GONE);
                updateAnalysis();
                break;
            case LEVEL:
            default:
                levelView.setVisibility(on ? View.VISIBLE : View.GONE);
                break;
        }
    }

    private void cycleHdr() {
        hdrSetting = hdrSetting.next();
        settings.setHdr(hdrSetting);
        engine.setHdr(hdrSetting);
        updateHdrToggle();
    }

    private void showQuickSettings() {
        boolean[] s = new boolean[QuickSettingsSheet.Item.values().length];
        s[QuickSettingsSheet.Item.GRID.ordinal()] = gridOverlay.getVisibility() == View.VISIBLE;
        s[QuickSettingsSheet.Item.LEVEL.ordinal()] = levelView.getVisibility() == View.VISIBLE;
        s[QuickSettingsSheet.Item.ZEBRA.ordinal()] = zebraOn;
        s[QuickSettingsSheet.Item.HISTOGRAM.ordinal()] = histogramOn;
        s[QuickSettingsSheet.Item.FACE_TRACKING.ordinal()] = settings.faceTracking();
        s[QuickSettingsSheet.Item.QR_SCAN.ordinal()] = settings.qrScan();
        s[QuickSettingsSheet.Item.WATERMARK.ordinal()] = watermarkOn;
        quickSettings = new QuickSettingsSheet(this, quickSettingsListener);
        quickSettings.show(s, hdrToggle.getText().toString());
    }

    private final QuickSettingsSheet.Listener quickSettingsListener = new QuickSettingsSheet.Listener() {
        @Override
        public void onItemChanged(QuickSettingsSheet.Item item, boolean on) {
            switch (item) {
                case GRID:
                    setOverlay(ProPanelView.Overlay.GRID, on);
                    break;
                case LEVEL:
                    setOverlay(ProPanelView.Overlay.LEVEL, on);
                    break;
                case ZEBRA:
                    setOverlay(ProPanelView.Overlay.ZEBRA, on);
                    break;
                case HISTOGRAM:
                    setOverlay(ProPanelView.Overlay.HISTOGRAM, on);
                    break;
                case FACE_TRACKING:
                    settings.setFaceTracking(on);
                    engine.setFaceTracking(on);
                    break;
                case QR_SCAN:
                    settings.setQrScan(on);
                    engine.setQrScanning(on);
                    break;
                case WATERMARK:
                default:
                    watermarkOn = on;
                    updatePhotoOptions();
                    break;
            }
        }

        @Override
        public String onHdrCycled() {
            cycleHdr();
            return hdrToggle.getText().toString();
        }
    };

    /** Filter and watermark apply to saved photos, so they are offered in every non-video mode. */
    private void updatePhotoOptions() {
        settings.setPhotoFilter(photoFilter);
        settings.setWatermark(watermarkOn);
        filterToggle.setText(photoFilter.labelRes);
        styleOption(filterToggle, photoFilter != PhotoFilter.NONE);
        styleOption(watermarkToggle, watermarkOn);
        engine.setPhotoEffects(photoFilter, watermarkOn);
    }

    private void updateHdrToggle() {
        int label;
        switch (hdrSetting) {
            case AUTO:
                label = R.string.hdr_auto;
                break;
            case ON:
                label = R.string.hdr_on;
                break;
            case OFF:
            default:
                label = R.string.hdr_off;
                break;
        }
        hdrToggle.setText(label);
        hdrToggle.setTextColor(getColor(hdrSetting == HdrSetting.OFF
                ? R.color.label_secondary : R.color.accent));
        hdrToggle.setSelected(hdrSetting != HdrSetting.OFF);
    }

    private void updateRecordTimer(long seconds) {
        recordElapsed = seconds;
        String time = formatElapsed(seconds);
        recordTimer.setText(recordingPaused
                ? getString(R.string.record_paused_indicator) + "  " + time : time);
    }

    private static String formatElapsed(long seconds) {
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        return h > 0
                ? String.format(Locale.US, "%d:%02d:%02d", h, m, s)
                : String.format(Locale.US, "%02d:%02d", m, s);
    }

    private void updateVideoOptions() {
        settings.setVideoQuality(videoQualityChoice);
        settings.setVideoFps(videoFpsChoice);
        settings.setVideoAudio(videoAudioOn);
        settings.setVideoStabilize(videoStabilizeOn);
        videoQuality.setText(qualityLabel(videoQualityChoice));
        videoFps.setText(videoFpsChoice + " fps");
        videoAudio.setText(R.string.record_audio);
        videoStabilize.setText(R.string.record_stabilize);
        styleOption(videoQuality, true);
        styleOption(videoFps, true);
        styleOption(videoAudio, videoAudioOn);
        styleOption(videoStabilize, videoStabilizeOn);
    }

    private void styleOption(TextView option, boolean on) {
        option.setTextColor(getColor(on ? R.color.accent : R.color.label_secondary));
        option.setSelected(on);
    }

    private static String qualityLabel(VideoRecorder.Quality quality) {
        switch (quality) {
            case HD_720:
                return "720p";
            case UHD_4K:
                return "4K";
            case FHD_1080:
            default:
                return "1080p";
        }
    }

    /** Recorder callbacks arrive on the main thread. */
    private final VideoRecorder.Listener videoListener = new VideoRecorder.Listener() {
        @Override
        public void onElapsed(long seconds) {
            updateRecordTimer(seconds);
        }

        @Override
        public void onFinished(Uri uri) {
            finishRecordingUi();
            lastPhotoUri = uri;
            showStatus(getString(pendingNoticeRes != 0 ? pendingNoticeRes : R.string.record_saved), false);
            pendingNoticeRes = 0;
            showVideoThumbnail(uri);
        }

        @Override
        public void onFailed(int messageRes) {
            finishRecordingUi();
            pendingNoticeRes = 0;
            showStatus(getString(messageRes), false);
        }

        @Override
        public void onAutoStopRequested(int messageRes) {
            // Keep the file that was captured. The notice is shown once it is saved.
            pendingNoticeRes = messageRes;
            stopRecordingFromUi();
        }
    };

    private void showVideoThumbnail(Uri uri) {
        background.execute(() -> {
            try {
                Bitmap thumb = getContentResolver().loadThumbnail(uri, new Size(256, 256), null);
                runOnUiThread(() -> galleryThumbnail.setImageBitmap(thumb));
            } catch (IOException e) {
                // The video is saved; only the preview thumbnail is missing.
            }
        });
    }

    private void discoverCameras() {
        background.execute(() -> {
            CameraCatalog.Catalog found = CameraCatalog.discover(cameraManager);
            runOnUiThread(() -> onCatalogReady(found));
        });
    }

    private void onCatalogReady(CameraCatalog.Catalog found) {
        catalog = found;
        if (catalog.isEmpty()) {
            showStatus(getString(R.string.camera_unavailable), true);
            return;
        }
        lensChips.clear();
        List<String> labels = new ArrayList<>();
        for (CameraCatalog.Lens lens : catalog.backLenses) {
            lensChips.add(lens);
            labels.add(lens.label());
        }
        lensSelector.setItems(labels);

        currentLens = catalog.mainLens != null ? catalog.mainLens
                : (catalog.backLenses.isEmpty() ? catalog.frontLens : catalog.backLenses.get(0));
        lastBackLens = currentLens;
        frontActive = currentLens != null && currentLens.front;
        applyLensToControls(currentLens);
        maybeStartCamera();
    }

    private void maybeStartCamera() {
        if (visible && catalog != null && currentLens != null && hasCameraPermission()) {
            engine.start(currentLens);
        }
    }

    /** Switches the active lens and refreshes every control that depends on it. */
    private void selectLens(CameraCatalog.Lens lens) {
        if (lens == null || lens == currentLens) {
            return;
        }
        performHapticTick();
        currentLens = lens;
        lastBackLens = lens;
        frontActive = false;
        zoom = lens.zoomRatio;
        engine.switchLens(lens);
        applyLensToControls(lens);
        int index = lensChips.indexOf(lens);
        lensSelector.setSelectedIndex(index, true);
    }

    private void toggleFrontBack() {
        if (catalog == null) {
            return;
        }
        if (frontActive) {
            CameraCatalog.Lens back = lastBackLens != null ? lastBackLens
                    : (catalog.mainLens != null ? catalog.mainLens : null);
            if (back != null) {
                frontActive = false;
                currentLens = back;
                zoom = back.zoomRatio;
                engine.switchLens(back);
                applyLensToControls(back);
            }
        } else if (catalog.frontLens != null) {
            frontActive = true;
            currentLens = catalog.frontLens;
            zoom = 1f;
            engine.switchLens(catalog.frontLens);
            applyLensToControls(catalog.frontLens);
        }
        performHapticTick();
    }

    private void applyLensToControls(CameraCatalog.Lens lens) {
        if (lens == null) {
            return;
        }
        boolean showLenses = !frontActive && !lensChips.isEmpty();
        lensSelector.setVisibility(showLenses ? View.VISIBLE : View.GONE);
        if (showLenses) {
            lensSelector.setSelectedIndex(lensChips.indexOf(lastBackLens != null ? lastBackLens : lens), false);
        }

        flashButton.setVisibility(lens.hasFlash ? View.VISIBLE : View.GONE);
        if (!lens.hasFlash && flashOn) {
            flashOn = false;
        }
        updateFlashIcon();

        exposureSlider.setRange(lens.evMin, lens.evMax, lens.evStep);
        exposureSlider.setVisibility(exposureSlider.hasRange() ? View.VISIBLE : View.GONE);
        exposureSlider.setIndex(0);
        engine.setExposureIndex(0);
        proPanel.resetManual();

        rebuildModes(lens);
        refreshShutterAndOptions();
        if (lens.supportsHdrScene) {
            // The engine starts with HDR off; send the saved choice for this lens.
            engine.setHdr(hdrSetting);
        }
    }

    /** Reads the saved capture defaults into the controls. Called at launch and on return. */
    /** Panorama sweep started or a frame was accepted. Toasts only at the start and every fifth frame. */
    @Override
    public void onPanoramaProgress(boolean sweeping, int frames) {
        if (!sweeping) {
            return;
        }
        try {
            if (frames == 0) {
                android.widget.Toast.makeText(this, R.string.panorama_start,
                        android.widget.Toast.LENGTH_LONG).show();
            } else if (frames % 5 == 0) {
                android.widget.Toast.makeText(this, getString(R.string.panorama_frames, frames),
                        android.widget.Toast.LENGTH_SHORT).show();
            }
        } catch (RuntimeException ignored) {
            // Toast unavailable while the activity is finishing; the sweep continues regardless.
        }
    }

    /** The stitched panorama was saved, or could not be built from the sweep. */
    @Override
    public void onPanoramaResult(boolean saved, int frames) {
        try {
            android.widget.Toast.makeText(this,
                    saved ? R.string.panorama_saved : R.string.panorama_failed,
                    android.widget.Toast.LENGTH_LONG).show();
        } catch (RuntimeException ignored) {
            // Toast unavailable while the activity is finishing; the file, if saved, is already in MediaStore.
        }
    }

    /** A QR code came into view: copy its text to the clipboard and say so. Nothing is opened automatically. */
    private void onQrDecoded(String text) {
        try {
            android.content.ClipboardManager clipboard =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("QR", text));
            }
            String shown = text.length() > 60 ? text.substring(0, 60) + "…" : text;
            android.widget.Toast.makeText(this, getString(R.string.qr_copied, shown),
                    android.widget.Toast.LENGTH_LONG).show();
        } catch (RuntimeException ignored) {
            // Clipboard or toast unavailable (e.g. activity finishing); the scan result is not critical.
        }
    }

    private void loadDefaults() {
        videoQualityChoice = settings.videoQuality();
        videoFpsChoice = settings.videoFps();
        videoAudioOn = settings.videoAudio();
        videoStabilizeOn = settings.videoStabilize();
        photoFilter = settings.photoFilter();
        watermarkOn = settings.watermark();
        hdrSetting = settings.hdr();
        if (engine != null) {
            engine.setFaceTracking(settings.faceTracking());
            engine.setQrScanning(settings.qrScan());
        }
    }

    /** Offers only the modes the current lens can run. */
    private void rebuildModes(CameraCatalog.Lens lens) {
        modes.clear();
        List<String> labels = new ArrayList<>();
        for (CameraMode m : CameraMode.values()) {
            if (m.isSupportedBy(lens)) {
                modes.add(m);
                labels.add(getString(m.labelRes));
            }
        }
        if (!modes.contains(mode)) {
            mode = CameraMode.PHOTO;
            engine.setMode(mode);
        }
        modeSelector.setItems(labels);
        modeSelector.setSelectedIndex(modes.indexOf(mode), false);
        modeSelector.setVisibility(modes.size() > 1 ? View.VISIBLE : View.GONE);
    }

    private void updateFlashIcon() {
        flashButton.setImageResource(flashOn ? R.drawable.ic_flash : R.drawable.ic_flash_off);
        flashButton.setContentDescription(getString(flashOn ? R.string.flash_on : R.string.flash_off));
    }

    // ------------------------------------------------------------------
    // Engine callbacks (main thread).
    // ------------------------------------------------------------------

    @Override
    public void onPreviewReady(CameraCatalog.Lens lens) {
        status.setVisibility(View.GONE);
    }

    @Override
    public void onPreviewBufferChanged(int width, int height, int sensorOrientation, boolean front) {
        preview.setBufferInfo(width, height, sensorOrientation, front);
    }

    @Override
    public void onZoomChanged(float applied) {
        zoom = applied;
        if (frontActive || lensChips.isEmpty()) {
            return;
        }
        int nearest = -1;
        float bestDelta = Float.MAX_VALUE;
        for (int i = 0; i < lensChips.size(); i++) {
            float delta = Math.abs(lensChips.get(i).zoomRatio - applied);
            if (delta < bestDelta) {
                bestDelta = delta;
                nearest = i;
            }
        }
        // Only highlight a chip when the zoom is close to one of the physical lenses.
        if (nearest >= 0 && bestDelta < 0.05f && nearest != lensSelector.getSelectedIndex()) {
            lensSelector.setSelectedIndex(nearest, true);
        }
    }

    @Override
    public void onRawCapability(boolean supported) {
        rawToggle.setVisibility(supported ? View.VISIBLE : View.GONE);
        if (!supported && rawOn) {
            rawOn = false;
            engine.setRawEnabled(false);
        }
        updateRawToggle();
    }

    private void updateRawToggle() {
        rawToggle.setTextColor(getColor(rawOn ? R.color.accent : R.color.label_secondary));
        rawToggle.setSelected(rawOn);
    }

    /**
     * Stores the current lens's Pro ranges. The Pro panel reads them to enable only the controls
     * the lens supports; until that panel exists, nothing reads this value.
     */
    @Override
    public void onProCapabilities(ProSettings.Capabilities capabilities) {
        proCapabilities = capabilities;
        proPanel.setCapabilities(capabilities);
    }

    /** Histogram and zebra overlays read analysed frames; they are the only consumers of that stream. */
    @Override
    public void onAnalysisFrame(int[] bins, int[] zebraArgb, int width, int height) {
        if (histogramOn) {
            histogram.setBins(bins, width * height);
        }
        if (zebraOn) {
            zebraOverlay.setBufferSize(preview.getBufferWidth(), preview.getBufferHeight());
            preview.copyTransform(previewTransform);
            zebraOverlay.setPreviewTransform(previewTransform);
            zebraOverlay.setFrame(zebraArgb, width, height);
        }
    }

    private void updateAnalysis() {
        engine.setAnalysisEnabled(zebraOn || histogramOn);
    }

    @Override
    public void onFocusResult(float normX, float normY, boolean locked) {
        focusRing.setLocked(locked);
    }

    @Override
    public void onPhotoSaved(Uri uri) {
        showStatus(getString(rawOn ? R.string.photo_saved_raw : R.string.photo_saved), false);
        background.execute(() -> {
            // Only JPEGs become the gallery thumbnail; DNG files cannot be previewed by the system.
            if (!"image/jpeg".equals(getContentResolver().getType(uri))) {
                return;
            }
            try {
                Bitmap thumb = getContentResolver().loadThumbnail(uri, new Size(256, 256), null);
                runOnUiThread(() -> {
                    lastPhotoUri = uri;
                    galleryThumbnail.setImageBitmap(thumb);
                });
            } catch (IOException e) {
                // The photo is saved; only the preview thumbnail is missing.
            }
        });
    }

    @Override
    public void onPhotoFailed(Exception cause) {
        int message = cause instanceof PhotoSaver.StorageException
                ? R.string.photo_failed_storage : R.string.photo_failed;
        showStatus(getString(message), false);
    }

    @Override
    public void onCameraError(int messageRes, boolean fatal) {
        // A camera error ends the take; the engine saves whatever was recorded.
        if (recordingActive) {
            stopRecordingFromUi();
        }
        showStatus(getString(messageRes), fatal);
    }

    private void showStatus(String message, boolean persistent) {
        status.removeCallbacks(clearStatus);
        status.setText(message);
        status.setVisibility(View.VISIBLE);
        if (!persistent) {
            status.postDelayed(clearStatus, STATUS_HOLD_MS);
        }
    }

    /** Opens the most recent capture in the system viewer through its MediaStore URI. */
    private void openLastPhoto() {
        if (lastPhotoUri == null) {
            return;
        }
        String type = getContentResolver().getType(lastPhotoUri);
        if (type == null) {
            type = "image/*";
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(lastPhotoUri, type)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.open_gallery, Toast.LENGTH_SHORT).show();
        }
    }

    private void performHapticTick() {
        lensSelector.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
    }
}
