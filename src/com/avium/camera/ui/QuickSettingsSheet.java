package com.avium.camera.ui;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import com.avium.camera.R;

/**
 * Bottom sheet that gathers the settings changed most while shooting: overlays, face tracking,
 * QR scanning, watermark and HDR. It only reports changes; the activity applies them.
 */
final class QuickSettingsSheet {

    enum Item { GRID, LEVEL, ZEBRA, HISTOGRAM, FACE_TRACKING, QR_SCAN, WATERMARK }

    interface Listener {
        void onItemChanged(Item item, boolean on);

        /** Advances HDR to its next setting and returns the label to show. */
        String onHdrCycled();
    }

    private final Activity activity;
    private final Listener listener;
    private Dialog dialog;

    QuickSettingsSheet(Activity activity, Listener listener) {
        this.activity = activity;
        this.listener = listener;
    }

    /** Shows the sheet. {@code states} is indexed by {@link Item#ordinal()}. */
    void show(boolean[] states, String hdrLabel) {
        float dp = activity.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * dp);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad + Math.round(12 * dp));
        GradientDrawable background = new GradientDrawable();
        background.setColor(0xE6101418);
        background.setCornerRadius(28 * dp);
        root.setBackground(background);

        TextView title = new TextView(activity);
        title.setText(R.string.quick_settings_title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(18);
        root.addView(title);

        for (final Item item : Item.values()) {
            Switch row = new Switch(activity);
            row.setText(labelFor(item));
            row.setTextColor(Color.WHITE);
            row.setChecked(states[item.ordinal()]);
            row.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton button, boolean checked) {
                    listener.onItemChanged(item, checked);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Math.round(14 * dp);
            root.addView(row, lp);
        }

        final TextView hdr = new TextView(activity);
        hdr.setTextColor(Color.WHITE);
        hdr.setTextSize(16);
        hdr.setPadding(0, Math.round(16 * dp), 0, 0);
        hdr.setText(activity.getString(R.string.qs_hdr, hdrLabel));
        hdr.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                hdr.setText(activity.getString(R.string.qs_hdr, listener.onHdrCycled()));
            }
        });
        root.addView(hdr);

        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.BOTTOM);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        dialog.show();
    }

    void dismiss() {
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
        }
        dialog = null;
    }

    private String labelFor(Item item) {
        switch (item) {
            case GRID:
                return activity.getString(R.string.qs_grid);
            case LEVEL:
                return activity.getString(R.string.qs_level);
            case ZEBRA:
                return activity.getString(R.string.qs_zebra);
            case HISTOGRAM:
                return activity.getString(R.string.qs_histogram);
            case FACE_TRACKING:
                return activity.getString(R.string.qs_face_tracking);
            case QR_SCAN:
                return activity.getString(R.string.qs_qr);
            case WATERMARK:
            default:
                return activity.getString(R.string.qs_watermark);
        }
    }
}
