package com.avium.camera.ui;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.avium.camera.R;
import com.avium.camera.camera.CameraSettings;
import com.avium.camera.camera.HdrSetting;
import com.avium.camera.camera.VideoRecorder;

import java.util.ArrayList;
import java.util.List;

/**
 * Default capture choices. Each row cycles or toggles its value and saves it at once. The screen
 * follows the chosen theme; the camera screen itself stays dark, because it sits over the preview.
 * The column is capped at 480dp, so tablets and folds show it centred rather than stretched.
 */
public final class SettingsActivity extends Activity {

    private static final int MAX_COLUMN_DP = 480;

    private CameraSettings settings;
    private LinearLayout list;
    private View root;
    private TextView title;
    private final List<Row> rows = new ArrayList<>();

    /** One setting: its label, how its value reads, and what tapping it does. */
    private abstract static class Row {
        final int labelRes;

        Row(int labelRes) {
            this.labelRes = labelRes;
        }

        abstract String value();

        abstract void cycle();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        settings = new CameraSettings(this);
        buildRows();
        setContentView(buildLayout());
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();
    }

    private void buildRows() {
        rows.add(new Row(R.string.settings_theme) {
            @Override
            String value() {
                return getString(themeLabel(settings.theme()));
            }

            @Override
            void cycle() {
                settings.setTheme(settings.theme().next());
            }
        });
        rows.add(new Row(R.string.settings_video_quality) {
            @Override
            String value() {
                return qualityLabel(settings.videoQuality());
            }

            @Override
            void cycle() {
                VideoRecorder.Quality[] all = VideoRecorder.Quality.values();
                VideoRecorder.Quality current = settings.videoQuality();
                settings.setVideoQuality(all[(current.ordinal() + 1) % all.length]);
            }
        });
        rows.add(new Row(R.string.settings_video_fps) {
            @Override
            String value() {
                return settings.videoFps() + " fps";
            }

            @Override
            void cycle() {
                settings.setVideoFps(settings.videoFps() == 30 ? 60 : 30);
            }
        });
        rows.add(new Row(R.string.settings_audio) {
            @Override
            String value() {
                return getString(settings.videoAudio() ? R.string.on_label : R.string.off_label);
            }

            @Override
            void cycle() {
                settings.setVideoAudio(!settings.videoAudio());
            }
        });
        rows.add(new Row(R.string.settings_stabilize) {
            @Override
            String value() {
                return getString(settings.videoStabilize() ? R.string.on_label : R.string.off_label);
            }

            @Override
            void cycle() {
                settings.setVideoStabilize(!settings.videoStabilize());
            }
        });
        rows.add(new Row(R.string.settings_filter) {
            @Override
            String value() {
                return getString(settings.photoFilter().labelRes);
            }

            @Override
            void cycle() {
                settings.setPhotoFilter(settings.photoFilter().next());
            }
        });
        rows.add(new Row(R.string.settings_watermark) {
            @Override
            String value() {
                return getString(settings.watermark() ? R.string.on_label : R.string.off_label);
            }

            @Override
            void cycle() {
                settings.setWatermark(!settings.watermark());
            }
        });
        rows.add(new Row(R.string.settings_qr_scan) {
            @Override
            String value() {
                return getString(settings.qrScan() ? R.string.on_label : R.string.off_label);
            }

            @Override
            void cycle() {
                settings.setQrScan(!settings.qrScan());
            }
        });
        rows.add(new Row(R.string.settings_face_tracking) {
            @Override
            String value() {
                return getString(settings.faceTracking() ? R.string.on_label : R.string.off_label);
            }

            @Override
            void cycle() {
                settings.setFaceTracking(!settings.faceTracking());
            }
        });
        rows.add(new Row(R.string.settings_hdr) {
            @Override
            String value() {
                return getString(hdrLabel(settings.hdr()));
            }

            @Override
            void cycle() {
                settings.setHdr(settings.hdr().next());
            }
        });
    }

    private View buildLayout() {
        root = new FrameLayout(this);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        column.setPadding(pad, dp(48), pad, pad);

        title = new TextView(this);
        title.setText(R.string.settings_title);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setPadding(0, 0, 0, dp(20));
        column.addView(title);

        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        column.addView(list);

        int width = Math.min(getResources().getDisplayMetrics().widthPixels, dp(MAX_COLUMN_DP));
        FrameLayout.LayoutParams columnParams = new FrameLayout.LayoutParams(width,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL);
        scroll.addView(column, columnParams);
        return root;
    }

    /** Rebuilds the rows from saved settings and applies the chosen colours. */
    private void render() {
        boolean dark = isDark();
        int background = dark ? 0xFF000000 : 0xFFF5F5F7;
        int textPrimary = dark ? 0xFFF5F5F7 : 0xFF111111;
        int textSecondary = dark ? 0xFF9A9AA0 : 0xFF6E6E73;
        int rowFill = dark ? 0x1FFFFFFF : 0x14000000;
        int accent = dark ? 0xFFFFD60A : 0xFFB38600;

        root.setBackgroundColor(background);
        title.setTextColor(textPrimary);

        list.removeAllViews();
        for (Row row : rows) {
            list.addView(buildRow(row, textPrimary, textSecondary, rowFill, accent));
        }
    }

    private View buildRow(final Row row, int textPrimary, int textSecondary, int rowFill, int accent) {
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(dp(56));
        line.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable fill = new GradientDrawable();
        fill.setCornerRadius(dp(16));
        fill.setColor(rowFill);
        line.setBackground(fill);
        line.setFocusable(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(10);
        line.setLayoutParams(params);

        TextView label = new TextView(this);
        label.setText(row.labelRes);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        label.setTextColor(textPrimary);
        line.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView value = new TextView(this);
        value.setText(row.value());
        value.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        value.setTextColor(accent);
        line.addView(value);

        line.setOnClickListener(v -> {
            row.cycle();
            render();
        });
        line.setContentDescription(getString(row.labelRes) + ", " + row.value());
        return line;
    }

    /** SYSTEM follows the device's night mode; LIGHT and DARK are fixed. */
    private boolean isDark() {
        switch (settings.theme()) {
            case LIGHT:
                return false;
            case DARK:
                return true;
            case SYSTEM:
            default:
                int mode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
                return mode == Configuration.UI_MODE_NIGHT_YES;
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int themeLabel(CameraSettings.Theme theme) {
        switch (theme) {
            case LIGHT:
                return R.string.theme_light;
            case DARK:
                return R.string.theme_dark;
            case SYSTEM:
            default:
                return R.string.theme_system;
        }
    }

    private static int hdrLabel(HdrSetting setting) {
        switch (setting) {
            case AUTO:
                return R.string.hdr_auto;
            case ON:
                return R.string.hdr_on;
            case OFF:
            default:
                return R.string.hdr_off;
        }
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
}
