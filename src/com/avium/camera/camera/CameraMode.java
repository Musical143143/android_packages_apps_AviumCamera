package com.avium.camera.camera;

import android.hardware.camera2.CameraMetadata;

import com.avium.camera.R;

/**
 * Capture modes. Each mode maps to a concrete Camera2 configuration. A mode is only
 * offered when the selected lens actually reports the capability it needs, so unsupported
 * modes are hidden rather than shown as non-working buttons.
 *
 * Planned modes that need hardware or framework work not yet in this foundation
 * (Portrait depth blur, Pro manual controls UI, Video, RAW/DNG) are deliberately absent.
 */
public enum CameraMode {

    /** Standard auto-exposure still capture. Always available. */
    PHOTO(R.string.mode_photo, CameraMetadata.CONTROL_SCENE_MODE_DISABLED),

    /** Night scene mode, using the HAL's long-exposure night pipeline. */
    NIGHT(R.string.mode_night, CameraMetadata.CONTROL_SCENE_MODE_NIGHT),

    /** Burst: each press takes a short series of stills in one Camera2 burst request. */
    BURST(R.string.mode_burst, CameraMetadata.CONTROL_SCENE_MODE_DISABLED),

    /** Macro: close focusing with the platform macro AF mode. Only on lenses that offer it. */
    MACRO(R.string.mode_macro, CameraMetadata.CONTROL_SCENE_MODE_DISABLED),

    /** Document: photo whose page is found, flattened and shown as a scan. */
    DOCUMENT(R.string.mode_document, CameraMetadata.CONTROL_SCENE_MODE_DISABLED),

    /**
     * Portrait: the face is kept sharp and the background is softened. This is an estimate from
     * the detected face, not depth; it runs on any lens.
     */
    PORTRAIT(R.string.mode_portrait, CameraMetadata.CONTROL_SCENE_MODE_DISABLED),

    /**
     * Panorama: the shutter starts a hand sweep and the next press stitches the frames
     * into one wide JPEG. Translation-only registration; see PanoramaStitcher.
     */
    PANORAMA(R.string.mode_panorama, CameraMetadata.CONTROL_SCENE_MODE_DISABLED),

    /**
     * Motion photo: a still followed by a short clip, saved as one file that plays the clip on
     * tap in viewers that support the motion photo format (see MotionPhoto).
     */
    MOTION(R.string.mode_motion, CameraMetadata.CONTROL_SCENE_MODE_DISABLED),

    /**
     * Video. The shutter records instead of capturing a still. No scene mode: scene modes
     * are not defined for recording sessions.
     */
    VIDEO(R.string.mode_video, CameraMetadata.CONTROL_SCENE_MODE_DISABLED);

    public final int labelRes;
    /** Value written to CONTROL_SCENE_MODE. CONTROL_SCENE_MODE_DISABLED means plain AE/AF. */
    public final int sceneMode;

    CameraMode(int labelRes, int sceneMode) {
        this.labelRes = labelRes;
        this.sceneMode = sceneMode;
    }

    /** Whether this mode can run on the given lens. */
    public boolean isSupportedBy(CameraCatalog.Lens lens) {
        switch (this) {
            case NIGHT:
                return lens != null && lens.supportsNightScene;
            case MACRO:
                return lens != null && lens.supportsMacro;
            case PHOTO:
            case BURST:
            case DOCUMENT:
            case PORTRAIT:
            case PANORAMA:
            case MOTION:
            case VIDEO:
            default:
                return true;
        }
    }
}
