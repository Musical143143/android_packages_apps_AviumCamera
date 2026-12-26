package com.avium.camera.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.avium.camera.R;
import com.avium.camera.camera.ProSettings;
import com.avium.camera.ui.glass.GlassDrawable;
import com.avium.camera.ui.glass.GlassSegmentedControl;
import com.avium.camera.ui.glass.GlassSliderView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pro controls: manual ISO, shutter, focus, white-balance presets, the AE/AF/AWB locks and the
 * overlay toggles. A row is enabled only when the current lens reports support for it, and
 * unsupported rows show their state as unavailable instead of silently doing nothing.
 *
 * Shutter uses a logarithmic slider, because a linear one would spend most of its travel on the
 * long exposures that matter least for everyday shooting.
 */
public final class ProPanelView extends LinearLayout {

    public enum Lock { AE, AF, AWB }

    public enum Overlay { GRID, ZEBRA, HISTOGRAM, LEVEL }

    public interface Callback {
        /** Manual exposure needs ISO and shutter together, so both are always sent. */
        void onExposureChanged(int iso, long nanoseconds);

        /** Either AUTO pill returns exposure to automatic control. */
        void onExposureAuto();

        void onFocusChanged(float diopters);

        void onFocusAuto();

        void onWhiteBalanceChanged(int awbMode);

        void onLockChanged(Lock lock, boolean locked);

        void onOverlayChanged(Overlay overlay, boolean on);
    }

    /** Presets offered in the panel. Only modes the lens supports are shown. */
    private static final int[] WB_MODES = {
            android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO,
            android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
            android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
            android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
            android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
    };
    private static final String[] WB_LABELS = {"Auto", "Day", "Cloudy", "Tungsten", "Fluor"};

    private final List<Integer> wbShown = new ArrayList<>();
    private final TextView[] lockPills = new TextView[Lock.values().length];
    private final TextView[] overlayPills = new TextView[Overlay.values().length];
    private final boolean[] lockOn = new boolean[Lock.values().length];
    private final boolean[] overlayOn = new boolean[Overlay.values().length];

    private final Row iso;
    private final Row shutter;
    private final Row focus;
    private final GlassSegmentedControl whiteBalance;
    private ProSettings.Capabilities caps;
    private Callback callback;
    /** Current manual exposure pair, or null when exposure is automatic. */
    private Integer manualIso;
    private Long manualShutter;

    /** One slider row: label, value readout, slider and an AUTO pill that restores automatic control. */
    private final class Row {
        final TextView value;
        final GlassSliderView slider;
        final TextView auto;
        final View root;

        Row(String name, Runnable onAuto, GlassSliderView.OnFractionChangedListener onFraction) {
            LinearLayout line = new LinearLayout(getContext());
            line.setOrientation(HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);

            TextView label = text(name);
            label.setMinWidth(dp(44));
            line.addView(label);

            slider = new GlassSliderView(getContext(), null);
            slider.setOnFractionChangedListener(onFraction);
            line.addView(slider, new LayoutParams(0, dp(36), 1f));

            value = text("AUTO");
            value.setMinWidth(dp(74));
            value.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            line.addView(value);

            auto = pill("A");
            auto.setOnClickListener(v -> onAuto.run());
            line.addView(auto);

            root = line;
            addView(line, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        }

        void setEnabledRow(boolean enabled) {
            slider.setEnabled(enabled);
            slider.setAlpha(enabled ? 1f : 0.35f);
            auto.setEnabled(enabled);
            auto.setAlpha(enabled ? 1f : 0.35f);
        }
    }

    public ProPanelView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
        setBackground(new GlassDrawable(context, getResources().getDimension(R.dimen.glass_radius)));
        int pad = dp(14);
        setPadding(pad, pad, pad, pad);

        iso = new Row("ISO", this::exposureAuto, f -> {
            manualIso = Math.round(isoMin() + f * (isoMax() - isoMin()));
            setIsoReadout(manualIso);
            ensureShutter();
            sendExposure();
        });

        shutter = new Row("Shutter", this::exposureAuto, f -> {
            manualShutter = shutterAt(f);
            setShutterReadout(manualShutter);
            ensureIso();
            sendExposure();
        });

        focus = new Row("Focus", () -> {
            setFocusReadout(null);
            if (callback != null) {
                callback.onFocusAuto();
            }
        }, f -> {
            float diopters = f * caps.minFocusDistance;
            setFocusReadout(diopters);
            if (callback != null) {
                callback.onFocusChanged(diopters);
            }
        });

        addView(spacer(dp(8)));
        whiteBalance = new GlassSegmentedControl(context, null);
        whiteBalance.setOnSegmentSelectedListener(index -> {
            if (callback != null && index >= 0 && index < wbShown.size()) {
                callback.onWhiteBalanceChanged(wbShown.get(index));
            }
        });
        addView(labelled("White balance"));
        addView(whiteBalance, new LayoutParams(LayoutParams.MATCH_PARENT, dp(36)));

        addView(spacer(dp(8)));
        addView(labelled("Locks"));
        LinearLayout locks = row();
        for (Lock lock : Lock.values()) {
            final int i = lock.ordinal();
            lockPills[i] = pill(lock.name());
            lockPills[i].setOnClickListener(v -> {
                if (!lockPills[i].isEnabled()) {
                    return;
                }
                lockOn[i] = !lockOn[i];
                refreshPill(lockPills[i], lockOn[i]);
                if (callback != null) {
                    callback.onLockChanged(lock, lockOn[i]);
                }
            });
            locks.addView(lockPills[i]);
        }
        addView(locks);

        addView(spacer(dp(8)));
        addView(labelled("Overlays"));
        LinearLayout overlays = row();
        for (Overlay overlay : Overlay.values()) {
            final int i = overlay.ordinal();
            overlayPills[i] = pill(overlayLabel(overlay));
            overlayPills[i].setOnClickListener(v -> {
                overlayOn[i] = !overlayOn[i];
                refreshPill(overlayPills[i], overlayOn[i]);
                if (callback != null) {
                    callback.onOverlayChanged(overlay, overlayOn[i]);
                }
            });
            overlays.addView(overlayPills[i]);
        }
        addView(overlays);

        // Until the first capability report, nothing is available.
        setCapabilities(new ProSettings.Capabilities(false, null, null, 0f, new int[0], false, false));
    }

    public void setCallback(Callback callback) {
        this.callback = callback;
    }

    /** Enables only the rows and toggles the current lens supports. */
    public void setCapabilities(ProSettings.Capabilities capabilities) {
        this.caps = capabilities;
        iso.setEnabledRow(capabilities.supportsManualExposure());
        shutter.setEnabledRow(capabilities.supportsManualExposure());
        focus.setEnabledRow(capabilities.supportsManualFocus());
        lockPills[Lock.AE.ordinal()].setEnabled(capabilities.aeLockAvailable);
        lockPills[Lock.AWB.ordinal()].setEnabled(capabilities.awbLockAvailable);
        lockPills[Lock.AF.ordinal()].setEnabled(capabilities.supportsManualFocus());
        for (Lock lock : Lock.values()) {
            lockPills[lock.ordinal()].setAlpha(lockPills[lock.ordinal()].isEnabled() ? 1f : 0.35f);
        }

        wbShown.clear();
        List<String> labels = new ArrayList<>();
        for (int i = 0; i < WB_MODES.length; i++) {
            if (capabilities.supportsWhiteBalance(WB_MODES[i])) {
                wbShown.add(WB_MODES[i]);
                labels.add(WB_LABELS[i]);
            }
        }
        whiteBalance.setItems(labels);
        whiteBalance.setSelectedIndex(wbShown.indexOf(
                android.hardware.camera2.CameraMetadata.CONTROL_AWB_MODE_AUTO), false);
        whiteBalance.setVisibility(labels.size() > 1 ? VISIBLE : GONE);
    }

    private void exposureAuto() {
        manualIso = null;
        manualShutter = null;
        setIsoReadout(null);
        setShutterReadout(null);
        if (callback != null) {
            callback.onExposureAuto();
        }
    }

    /** Fills in a shutter speed (the geometric middle of its range) if the user has set only ISO. */
    private void ensureShutter() {
        if (manualShutter == null) {
            manualShutter = shutterAt(0.5f);
            setShutterReadout(manualShutter);
        }
    }

    private void ensureIso() {
        if (manualIso == null) {
            manualIso = Math.round((isoMin() + isoMax()) / 2f);
            setIsoReadout(manualIso);
        }
    }

    private void sendExposure() {
        if (callback != null && manualIso != null && manualShutter != null) {
            callback.onExposureChanged(manualIso, manualShutter);
        }
    }

    /** Clears manual readouts and lock state, for example after the lens changes. */
    public void resetManual() {
        exposureAuto();
        setFocusReadout(null);
        for (Lock lock : Lock.values()) {
            setLockState(lock, false);
        }
    }

    /** Shows the readout for each control, for example "1/125" or "ISO 400". */
    public void setIsoReadout(Integer isoValue) {
        if (isoValue == null) {
            iso.value.setText("AUTO");
        } else {
            iso.value.setText(String.format(Locale.US, "%d", isoValue));
            iso.slider.setFraction((isoValue - isoMin()) / (float) Math.max(1, isoMax() - isoMin()));
        }
    }

    public void setShutterReadout(Long nanoseconds) {
        if (nanoseconds == null) {
            shutter.value.setText("AUTO");
            return;
        }
        shutter.value.setText(formatShutter(nanoseconds));
        shutter.slider.setFraction(fractionForShutter(nanoseconds));
    }

    public void setFocusReadout(Float diopters) {
        if (diopters == null) {
            focus.value.setText("AUTO");
            return;
        }
        if (diopters <= 0f) {
            focus.value.setText("\u221E");
        } else {
            focus.value.setText(String.format(Locale.US, "%.2f m", 1f / diopters));
        }
        focus.slider.setFraction(caps.minFocusDistance > 0f ? diopters / caps.minFocusDistance : 0f);
    }

    /** Reflects a lock or overlay state set elsewhere, such as the engine. */
    public void setLockState(Lock lock, boolean locked) {
        lockOn[lock.ordinal()] = locked;
        refreshPill(lockPills[lock.ordinal()], locked);
    }

    public void setOverlayState(Overlay overlay, boolean on) {
        overlayOn[overlay.ordinal()] = on;
        refreshPill(overlayPills[overlay.ordinal()], on);
    }

    // ------------------------------------------------------------------
    // Mapping between slider fractions and camera values.
    // ------------------------------------------------------------------

    private int isoMin() {
        return caps.isoRange != null ? caps.isoRange.getLower() : 100;
    }

    private int isoMax() {
        return caps.isoRange != null ? caps.isoRange.getUpper() : 100;
    }

    private long shutterAt(float fraction) {
        double lo = Math.log(caps.shutterRangeNs.getLower());
        double hi = Math.log(caps.shutterRangeNs.getUpper());
        return Math.round(Math.exp(lo + fraction * (hi - lo)));
    }

    private float fractionForShutter(long ns) {
        double lo = Math.log(caps.shutterRangeNs.getLower());
        double hi = Math.log(caps.shutterRangeNs.getUpper());
        return (float) ((Math.log(ns) - lo) / Math.max(1e-9, hi - lo));
    }

    static String formatShutter(long ns) {
        if (ns >= 1_000_000_000L) {
            return String.format(Locale.US, "%.1f s", ns / 1e9);
        }
        return String.format(Locale.US, "1/%d", Math.round(1e9 / ns));
    }

    // ------------------------------------------------------------------
    // View helpers.
    // ------------------------------------------------------------------

    private static String overlayLabel(Overlay overlay) {
        switch (overlay) {
            case GRID:
                return "Grid";
            case ZEBRA:
                return "Zebra";
            case HISTOGRAM:
                return "Histo";
            case LEVEL:
            default:
                return "Level";
        }
    }

    private void refreshPill(TextView pill, boolean on) {
        pill.setTextColor(getContext().getColor(on ? R.color.accent : R.color.label_secondary));
    }

    private TextView pill(String text) {
        TextView t = new TextView(getContext());
        t.setText(text);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTextColor(getContext().getColor(R.color.label_secondary));
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(44));
        t.setMinHeight(dp(30));
        t.setPadding(dp(10), 0, dp(10), 0);
        t.setBackground(getContext().getDrawable(R.drawable.glass_pill));
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(30));
        lp.setMarginEnd(dp(6));
        t.setLayoutParams(lp);
        return t;
    }

    private TextView text(String s) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        t.setTextColor(getContext().getColor(R.color.label_primary));
        return t;
    }

    private TextView labelled(String s) {
        TextView t = text(s);
        t.setTextColor(getContext().getColor(R.color.label_secondary));
        t.setPadding(0, 0, 0, dp(4));
        return t;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(getContext());
        l.setOrientation(HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private View spacer(int height) {
        View v = new View(getContext());
        v.setLayoutParams(new LayoutParams(LayoutParams.MATCH_PARENT, height));
        return v;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
