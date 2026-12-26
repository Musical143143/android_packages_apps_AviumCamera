package com.avium.camera.camera;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.util.Range;

/**
 * Manual capture settings for Pro mode: ISO, shutter speed, manual focus, white balance presets
 * and the AE, AF and AWB locks.
 *
 * Every value is clamped to the range the camera reports. Controls the lens cannot honour are
 * reported as unavailable through {@link Capabilities} and are not applied, so the UI can disable them.
 * Kelvin temperature is not offered: Camera2 has no Kelvin control, and approximating it with colour
 * correction gains would be a fake control.
 */
public final class ProSettings {

    /** What the current lens supports. Read once per session configuration. */
    public static final class Capabilities {
        public final boolean manualSensor;
        public final Range<Integer> isoRange;
        public final Range<Long> shutterRangeNs;
        public final float minFocusDistance;
        public final int[] awbModes;
        public final boolean awbLockAvailable;
        public final boolean aeLockAvailable;

        Capabilities(boolean manualSensor, Range<Integer> isoRange, Range<Long> shutterRangeNs,
                     float minFocusDistance, int[] awbModes, boolean awbLockAvailable,
                     boolean aeLockAvailable) {
            this.manualSensor = manualSensor;
            this.isoRange = isoRange;
            this.shutterRangeNs = shutterRangeNs;
            this.minFocusDistance = minFocusDistance;
            this.awbModes = awbModes;
            this.awbLockAvailable = awbLockAvailable;
            this.aeLockAvailable = aeLockAvailable;
        }

        public boolean supportsManualExposure() {
            return manualSensor && isoRange != null && shutterRangeNs != null;
        }

        /** Manual focus needs a lens with a real minimum focus distance (0 means fixed focus). */
        public boolean supportsManualFocus() {
            return manualSensor && minFocusDistance > 0f;
        }

        public boolean supportsWhiteBalance(int mode) {
            return containsInt(awbModes, mode);
        }
    }

    private Integer iso;
    private Long shutterNs;
    private Float focusDiopters;
    private int awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO;
    private boolean aeLock;
    private boolean awbLock;
    private boolean afLock;
    private Float lastFocusDistance;

    /** Capabilities of a lens that reports nothing: every manual control is unavailable. */
    public static Capabilities unavailable() {
        return describe(null);
    }

    public static Capabilities describe(CameraCharacteristics c) {
        if (c == null) {
            return new Capabilities(false, null, null, 0f, new int[0], false, false);
        }
        int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        boolean manual = containsInt(caps, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
        Range<Integer> iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> shutter = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Float minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        int[] awb = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        Boolean awbLock = c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE);
        Boolean aeLock = c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE);
        return new Capabilities(manual, iso, shutter,
                minFocus != null ? minFocus : 0f,
                awb != null ? awb : new int[0],
                Boolean.TRUE.equals(awbLock),
                Boolean.TRUE.equals(aeLock));
    }

    /** Sets manual ISO and shutter, or clears both (null) to return to auto exposure. */
    public void setExposure(Integer isoValue, Long shutterValueNs) {
        if (isoValue == null || shutterValueNs == null) {
            iso = null;
            shutterNs = null;
        } else {
            iso = isoValue;
            shutterNs = shutterValueNs;
        }
    }

    /** Sets a manual focus distance in dioptres, or null to return to autofocus. */
    public void setFocusDiopters(Float diopters) {
        focusDiopters = diopters;
    }

    public void setWhiteBalance(int mode) {
        awbMode = mode;
    }

    public void setAeLock(boolean locked) {
        aeLock = locked;
    }

    public void setAwbLock(boolean locked) {
        awbLock = locked;
    }

    /** Locks focus at the last distance the lens reported. Has no effect while manual focus is set. */
    public void setAfLock(boolean locked) {
        afLock = locked;
    }

    /** Remembers the focus distance from capture results so AF lock can hold it. */
    public void recordFocusDistance(Float distance) {
        if (distance != null) {
            lastFocusDistance = distance;
        }
    }

    /** Clears every manual setting, for example when the lens changes. */
    public void reset() {
        iso = null;
        shutterNs = null;
        focusDiopters = null;
        awbMode = CameraMetadata.CONTROL_AWB_MODE_AUTO;
        aeLock = false;
        awbLock = false;
        afLock = false;
        lastFocusDistance = null;
    }

    /**
     * True when a Pro setting needs CONTROL_MODE_AUTO. Scene modes ignore manual sensor and focus
     * settings, so they must be turned off for these to take effect.
     */
    public boolean overridesSceneMode() {
        return iso != null || focusDiopters != null || awbMode != CameraMetadata.CONTROL_AWB_MODE_AUTO
                || aeLock || awbLock || afLock;
    }

    /** Applies the settings to a request. Call after the defaults so these take precedence. */
    public void apply(CaptureRequest.Builder b, CameraCharacteristics c) {
        if (iso != null && shutterNs != null) {
            Capabilities caps = describe(c);
            if (caps.supportsManualExposure()) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
                b.set(CaptureRequest.SENSOR_SENSITIVITY, clamp(iso, caps.isoRange));
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, clampLong(shutterNs, caps.shutterRangeNs));
            }
        } else if (aeLock && describe(c).aeLockAvailable) {
            b.set(CaptureRequest.CONTROL_AE_LOCK, true);
        }

        Capabilities caps = describe(c);
        if (focusDiopters != null && caps.supportsManualFocus()) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            float distance = Math.max(0f, Math.min(caps.minFocusDistance, focusDiopters));
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, distance);
        } else if (afLock && lastFocusDistance != null && caps.manualSensor) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, lastFocusDistance);
        }

        if (caps.supportsWhiteBalance(awbMode)) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode);
        }
        if (awbLock && caps.awbLockAvailable) {
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true);
        }
    }

    private static int clamp(int value, Range<Integer> range) {
        return Math.max(range.getLower(), Math.min(range.getUpper(), value));
    }

    private static long clampLong(long value, Range<Long> range) {
        return Math.max(range.getLower(), Math.min(range.getUpper(), value));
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
}
