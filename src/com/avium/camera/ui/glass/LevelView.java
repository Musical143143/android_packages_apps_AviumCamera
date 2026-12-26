package com.avium.camera.ui.glass;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.util.AttributeSet;
import android.view.View;

/**
 * Electronic level: a horizon line that tilts with the device's roll and turns green when level.
 * Uses the gravity sensor and is inactive while the view is detached, so it costs nothing in the
 * background.
 */
public final class LevelView extends View {

    private static final float LEVEL_TOLERANCE_DEG = 1.0f;

    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final SensorManager sensorManager;
    private final Sensor gravity;
    private float rollDegrees;
    private int displayRotation;

    private final SensorEventListener listener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            float gx = event.values[0];
            float gy = event.values[1];
            // Re-express gravity in screen axes for the current rotation.
            float x;
            float y;
            switch (displayRotation) {
                case 90:
                    x = -gy;
                    y = gx;
                    break;
                case 180:
                    x = -gx;
                    y = -gy;
                    break;
                case 270:
                    x = gy;
                    y = -gx;
                    break;
                default:
                    x = gx;
                    y = gy;
                    break;
            }
            rollDegrees = (float) Math.toDegrees(Math.atan2(x, y));
            invalidate();
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    public LevelView(Context context, AttributeSet attrs) {
        super(context, attrs);
        sensorManager = context.getSystemService(SensorManager.class);
        gravity = sensorManager != null ? sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY) : null;
        linePaint.setStrokeWidth(getResources().getDisplayMetrics().density * 1.5f);
        setClickable(false);
        setFocusable(false);
    }

    /** Set from the activity's display rotation so the horizon stays horizontal in landscape. */
    public void setDisplayRotation(int degrees) {
        displayRotation = degrees;
    }

    public boolean isSupported() {
        return gravity != null;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (gravity != null) {
            sensorManager.registerListener(listener, gravity, SensorManager.SENSOR_DELAY_UI);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (gravity != null) {
            sensorManager.unregisterListener(listener);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (gravity == null) {
            return;
        }
        boolean level = Math.abs(rollDegrees) < LEVEL_TOLERANCE_DEG;
        linePaint.setColor(level ? 0xFF30D158 : 0xCCFFFFFF);
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float half = getWidth() / 4f;
        canvas.save();
        canvas.rotate(-rollDegrees, cx, cy);
        canvas.drawLine(cx - half, cy, cx + half, cy, linePaint);
        canvas.restore();
    }
}
