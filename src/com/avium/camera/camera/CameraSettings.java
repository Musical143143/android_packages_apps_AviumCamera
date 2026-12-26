package com.avium.camera.camera;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Default capture choices, kept between launches. The camera screen writes each pill change here,
 * so the settings screen and the next launch start from what the user last chose.
 */
public final class CameraSettings {

    private static final String PREFS = "avium_settings";
    private static final String KEY_QUALITY = "video_quality";
    private static final String KEY_FPS = "video_fps";
    private static final String KEY_AUDIO = "video_audio";
    private static final String KEY_STABILIZE = "video_stabilize";
    private static final String KEY_FILTER = "photo_filter";
    private static final String KEY_WATERMARK = "photo_watermark";
    private static final String KEY_HDR = "photo_hdr";
    private static final String KEY_THEME = "theme";
    private static final String KEY_FACE_TRACKING = "face_tracking";
    private static final String KEY_QR = "qr_scan";

    /** Theme choice for the settings screen. The camera screen is always dark. */
    public enum Theme {
        SYSTEM,
        LIGHT,
        DARK;

        public Theme next() {
            return values()[(ordinal() + 1) % values().length];
        }
    }

    private final SharedPreferences prefs;

    public CameraSettings(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public VideoRecorder.Quality videoQuality() {
        return enumValue(VideoRecorder.Quality.class, KEY_QUALITY, VideoRecorder.Quality.FHD_1080);
    }

    public void setVideoQuality(VideoRecorder.Quality quality) {
        prefs.edit().putString(KEY_QUALITY, quality.name()).apply();
    }

    public int videoFps() {
        int fps = prefs.getInt(KEY_FPS, 30);
        return fps == 60 ? 60 : 30;
    }

    public void setVideoFps(int fps) {
        prefs.edit().putInt(KEY_FPS, fps).apply();
    }

    public boolean videoAudio() {
        return prefs.getBoolean(KEY_AUDIO, true);
    }

    public void setVideoAudio(boolean on) {
        prefs.edit().putBoolean(KEY_AUDIO, on).apply();
    }

    public boolean videoStabilize() {
        return prefs.getBoolean(KEY_STABILIZE, false);
    }

    public void setVideoStabilize(boolean on) {
        prefs.edit().putBoolean(KEY_STABILIZE, on).apply();
    }

    public PhotoFilter photoFilter() {
        return enumValue(PhotoFilter.class, KEY_FILTER, PhotoFilter.NONE);
    }

    public void setPhotoFilter(PhotoFilter filter) {
        prefs.edit().putString(KEY_FILTER, filter.name()).apply();
    }

    public boolean watermark() {
        return prefs.getBoolean(KEY_WATERMARK, false);
    }

    public void setWatermark(boolean on) {
        prefs.edit().putBoolean(KEY_WATERMARK, on).apply();
    }

    public boolean qrScan() {
        return prefs.getBoolean(KEY_QR, false);
    }

    public void setQrScan(boolean on) {
        prefs.edit().putBoolean(KEY_QR, on).apply();
    }

    public boolean faceTracking() {
        return prefs.getBoolean(KEY_FACE_TRACKING, false);
    }

    public void setFaceTracking(boolean on) {
        prefs.edit().putBoolean(KEY_FACE_TRACKING, on).apply();
    }

    public HdrSetting hdr() {
        return enumValue(HdrSetting.class, KEY_HDR, HdrSetting.OFF);
    }

    public void setHdr(HdrSetting setting) {
        prefs.edit().putString(KEY_HDR, setting.name()).apply();
    }

    public Theme theme() {
        return enumValue(Theme.class, KEY_THEME, Theme.SYSTEM);
    }

    public void setTheme(Theme theme) {
        prefs.edit().putString(KEY_THEME, theme.name()).apply();
    }

    /** Reads an enum by name, falling back when the stored value is missing or unknown. */
    private <E extends Enum<E>> E enumValue(Class<E> type, String key, E fallback) {
        String stored = prefs.getString(key, null);
        if (stored == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, stored);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
