package com.avium.camera.ui.anim;

import android.view.Choreographer;

/**
 * A damped harmonic spring driven by display-frame callbacks.
 *
 * Retargeting mid-flight keeps the current velocity, so interrupted gestures stay fluid.
 * Integration is capped at 30 ms per step so a dropped frame cannot make the spring explode.
 * Must be used from the main thread, where {@link Choreographer} is bound.
 */
public final class Spring {

    public interface Listener {
        void onSpringValue(float value);
    }

    private static final float MAX_STEP_SECONDS = 1f / 30f;
    private static final float REST_DISTANCE = 0.0005f;
    private static final float REST_VELOCITY = 0.005f;

    private final Listener listener;
    private final Choreographer choreographer = Choreographer.getInstance();

    private float value;
    private float velocity;
    private float target;
    private float stiffness = 420f;
    private float dampingRatio = 0.82f;
    private boolean running;
    private long lastFrameNanos = -1L;

    private final Choreographer.FrameCallback frame = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            advance(frameTimeNanos);
        }
    };

    public Spring(float initial, Listener listener) {
        this.listener = listener;
        this.value = initial;
        this.target = initial;
    }

    /** Stiffness in N/m-equivalent units. Higher values settle faster. */
    public Spring setStiffness(float stiffness) {
        this.stiffness = stiffness;
        return this;
    }

    /** Damping ratio: 1 is critically damped, below 1 overshoots slightly. */
    public Spring setDampingRatio(float dampingRatio) {
        this.dampingRatio = dampingRatio;
        return this;
    }

    public float getValue() {
        return value;
    }

    public float getTarget() {
        return target;
    }

    /** Animates towards {@code newTarget}, preserving current velocity. */
    public void animateTo(float newTarget) {
        target = newTarget;
        if (!running) {
            running = true;
            lastFrameNanos = -1L;
            choreographer.postFrameCallback(frame);
        }
    }

    /** Jumps to {@code newValue} immediately with no motion. */
    public void snapTo(float newValue) {
        value = newValue;
        target = newValue;
        velocity = 0f;
        if (running) {
            running = false;
            choreographer.removeFrameCallback(frame);
        }
        listener.onSpringValue(value);
    }

    /** Stops the spring where it is. */
    public void cancel() {
        if (running) {
            running = false;
            choreographer.removeFrameCallback(frame);
        }
    }

    private void advance(long frameTimeNanos) {
        float dt;
        if (lastFrameNanos < 0) {
            dt = 1f / 60f;
        } else {
            dt = Math.min(MAX_STEP_SECONDS, (frameTimeNanos - lastFrameNanos) / 1_000_000_000f);
        }
        lastFrameNanos = frameTimeNanos;

        float omega = (float) Math.sqrt(stiffness);
        float damping = 2f * dampingRatio * omega;
        float acceleration = -stiffness * (value - target) - damping * velocity;
        velocity += acceleration * dt;
        value += velocity * dt;

        if (Math.abs(value - target) < REST_DISTANCE && Math.abs(velocity) < REST_VELOCITY) {
            value = target;
            velocity = 0f;
            running = false;
            listener.onSpringValue(value);
            return;
        }
        listener.onSpringValue(value);
        choreographer.postFrameCallback(frame);
    }
}
