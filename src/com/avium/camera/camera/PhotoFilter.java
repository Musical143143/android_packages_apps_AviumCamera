package com.avium.camera.camera;

import android.graphics.ColorMatrix;

import com.avium.camera.R;

/**
 * Colour looks applied to saved JPEG photos. Each filter is one colour matrix, so the same
 * definition drives the saved file and any preview that uses it.
 */
public enum PhotoFilter {
    NONE(R.string.filter_none),
    MONO(R.string.filter_mono),
    WARM(R.string.filter_warm),
    COOL(R.string.filter_cool),
    VIVID(R.string.filter_vivid);

    public final int labelRes;

    PhotoFilter(int labelRes) {
        this.labelRes = labelRes;
    }

    public PhotoFilter next() {
        return values()[(ordinal() + 1) % values().length];
    }

    /** The colour matrix for this filter, or null for no change. */
    public ColorMatrix matrix() {
        ColorMatrix m = new ColorMatrix();
        switch (this) {
            case MONO:
                m.setSaturation(0f);
                return m;
            case WARM:
                m.setScale(1.06f, 1.0f, 0.92f, 1f);
                return m;
            case COOL:
                m.setScale(0.94f, 1.0f, 1.08f, 1f);
                return m;
            case VIVID:
                m.setSaturation(1.35f);
                return m;
            case NONE:
            default:
                return null;
        }
    }
}
