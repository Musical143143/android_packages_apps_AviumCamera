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

    /** HDR scene mode, using the HAL's multi-frame HDR pipeline. */
    HDR(R.string.mode_hdr, CameraMetadata.CONTROL_SCENE_MODE_HDR),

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
            case HDR:
                return lens != null && lens.supportsHdrScene;
            case PHOTO:
            case VIDEO:
            default:
                return true;
        }
    }
}
