package com.avium.camera.camera;

/**
 * HDR for photo capture.
 *
 * OFF: plain auto exposure. ON: the lens's platform HDR scene on every photo. AUTO: the engine
 * watches the preview histogram and turns the HDR scene on only while the frame has both clipped
 * shadows and clipped highlights, so flat scenes are not processed needlessly.
 */
public enum HdrSetting {
    OFF,
    AUTO,
    ON;

    public HdrSetting next() {
        return values()[(ordinal() + 1) % values().length];
    }
}
