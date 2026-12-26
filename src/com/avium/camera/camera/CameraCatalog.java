package com.avium.camera.camera;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Discovers every camera the HAL exposes at runtime: logical multi-cameras,
 * their physical sub-lenses, standalone cameras, focal lengths and the
 * hardware capabilities each one reports. Nothing here is hardcoded to a
 * vendor, camera ID or device.
 */
public final class CameraCatalog {

    private static final String TAG = "AviumCatalog";

    /** Diagonal of a 35 mm full-frame sensor, in millimetres. */
    private static final float FULL_FRAME_DIAGONAL_MM = 43.27f;
    /** Focal length (35 mm equivalent) of a typical phone main camera. */
    private static final float MAIN_REFERENCE_MM = 26f;

    /** A single selectable lens: either a standalone camera or a physical sub-camera. */
    public static final class Lens {
        /** Camera ID to open. For physical lenses this is the logical camera. */
        public final String cameraId;
        /** Physical sub-camera ID, or null for standalone cameras. */
        public final String physicalId;
        public final boolean front;
        /** 35 mm equivalent focal length in millimetres (0 if unknown). */
        public final float focal35mm;
        /** Zoom ratio relative to the main lens. Used as CONTROL_ZOOM_RATIO for logical lenses. */
        public final float zoomRatio;
        public final boolean hasFlash;
        public final int sensorOrientation;
        public final float minZoom;
        public final float maxZoom;
        public final boolean supportsManualSensor;
        public final boolean supportsNightScene;
        public final boolean supportsHdrScene;
        /** True when the lens offers the platform macro focus mode (close focusing). */
        public final boolean supportsMacro;
        /** True when the lens advertises DEPTH_OUTPUT, the only hardware route to a true depth map. */
        public final boolean supportsDepth;
        /** True when this lens is selected through CONTROL_ZOOM_RATIO on a logical camera. */
        public final boolean viaLogicalZoom;
        /** Exposure compensation index range and step (EV = index * evStep). */
        public final int evMin;
        public final int evMax;
        public final float evStep;

        Lens(String cameraId, String physicalId, boolean front, float focal35mm,
             float zoomRatio, boolean hasFlash, int sensorOrientation,
             float minZoom, float maxZoom, boolean manualSensor,
             boolean nightScene, boolean hdrScene, boolean macro, boolean depth, boolean viaLogicalZoom,
             int evMin, int evMax, float evStep) {
            this.cameraId = cameraId;
            this.physicalId = physicalId;
            this.front = front;
            this.focal35mm = focal35mm;
            this.zoomRatio = zoomRatio;
            this.hasFlash = hasFlash;
            this.sensorOrientation = sensorOrientation;
            this.minZoom = minZoom;
            this.maxZoom = maxZoom;
            this.supportsManualSensor = manualSensor;
            this.supportsNightScene = nightScene;
            this.supportsHdrScene = hdrScene;
            this.supportsMacro = macro;
            this.supportsDepth = depth;
            this.viaLogicalZoom = viaLogicalZoom;
            this.evMin = evMin;
            this.evMax = evMax;
            this.evStep = evStep;
        }

        /** Returns this lens with its zoom ratio replaced. Every other field is kept. */
        Lens withZoomRatio(float ratio) {
            return new Lens(cameraId, physicalId, front, focal35mm, ratio, hasFlash,
                    sensorOrientation, minZoom, maxZoom, supportsManualSensor,
                    supportsNightScene, supportsHdrScene, supportsMacro, supportsDepth, viaLogicalZoom,
                    evMin, evMax, evStep);
        }

        /** Short label such as "0.5×", "1×" or "3×". */
        public String label() {
            if (Math.abs(zoomRatio - Math.round(zoomRatio)) < 0.05f) {
                return Math.round(zoomRatio) + "×";
            }
            return String.format(java.util.Locale.US, "%.1f×", zoomRatio);
        }
    }

    /** Snapshot of discovery results. */
    public static final class Catalog {
        /** Back-facing lenses sorted by zoom ratio, ascending. Never contains unavailable lenses. */
        public final List<Lens> backLenses;
        /** First front-facing lens, or null if the device has none. */
        public final Lens frontLens;
        /** Main back lens (the 1× reference), or null if there is no back camera. */
        public final Lens mainLens;

        Catalog(List<Lens> back, Lens front, Lens main) {
            this.backLenses = Collections.unmodifiableList(back);
            this.frontLens = front;
            this.mainLens = main;
        }

        public boolean isEmpty() {
            return backLenses.isEmpty() && frontLens == null;
        }
    }

    private CameraCatalog() {
    }

    /** Performs discovery. Safe to call from a background thread. */
    public static Catalog discover(CameraManager manager) {
        List<Lens> back = new ArrayList<>();
        Lens front = null;
        Set<String> physicalIds = new HashSet<>();

        String[] ids;
        try {
            ids = manager.getCameraIdList();
        } catch (CameraAccessException e) {
            Log.e(TAG, "Unable to list cameras", e);
            return new Catalog(back, null, null);
        }

        // First pass: note every physical sub-camera so it is not also listed standalone.
        for (String id : ids) {
            CameraCharacteristics c = characteristics(manager, id);
            if (c == null || !isLogical(c)) {
                continue;
            }
            for (String pid : c.getPhysicalCameraIds()) {
                physicalIds.add(pid);
            }
        }

        for (String id : ids) {
            CameraCharacteristics c = characteristics(manager, id);
            if (c == null) {
                continue;
            }
            Integer facing = c.get(CameraCharacteristics.LENS_FACING);
            boolean isFront = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
            boolean isBack = facing != null && facing == CameraCharacteristics.LENS_FACING_BACK;

            if (isLogical(c)) {
                // Each physical sub-lens behind a logical back camera becomes its own lens.
                for (String pid : c.getPhysicalCameraIds()) {
                    CameraCharacteristics pc = characteristics(manager, pid);
                    if (pc == null) {
                        continue;
                    }
                    Integer pf = pc.get(CameraCharacteristics.LENS_FACING);
                    if (pf == null || pf != CameraCharacteristics.LENS_FACING_BACK) {
                        continue;
                    }
                    back.add(buildLens(id, pid, pc, false, true));
                }
                // The logical camera itself is also a valid lens (its default main output).
                if (isBack) {
                    back.add(buildLens(id, null, c, false, false));
                }
                continue;
            }

            if (physicalIds.contains(id)) {
                continue; // Already represented through its logical parent.
            }
            if (isBack) {
                back.add(buildLens(id, null, c, false, false));
            } else if (isFront && front == null) {
                front = buildLens(id, null, c, true, false);
            }
        }

        // Remove duplicates that resolve to the same lens and place them in zoom order.
        List<Lens> unique = dedupe(back);
        Collections.sort(unique, new Comparator<Lens>() {
            @Override
            public int compare(Lens a, Lens b) {
                return Float.compare(a.zoomRatio, b.zoomRatio);
            }
        });

        Lens main = pickMain(unique);
        if (main != null) {
            // Re-express every lens relative to the chosen main lens.
            List<Lens> rescaled = new ArrayList<>();
            for (Lens l : unique) {
                float ratio = main.focal35mm > 0 && l.focal35mm > 0
                        ? round2(l.focal35mm / main.focal35mm) : 1f;
                rescaled.add(l.withZoomRatio(ratio));
            }
            Collections.sort(rescaled, new Comparator<Lens>() {
                @Override
                public int compare(Lens a, Lens b) {
                    return Float.compare(a.zoomRatio, b.zoomRatio);
                }
            });
            unique = dedupeByRatio(rescaled);
            main = findByCamera(unique, main.cameraId, main.physicalId);
        }
        return new Catalog(unique, front, main);
    }

    private static CameraCharacteristics characteristics(CameraManager manager, String id) {
        try {
            return manager.getCameraCharacteristics(id);
        } catch (CameraAccessException | IllegalArgumentException e) {
            Log.w(TAG, "Skipping camera " + id + ": " + e.getMessage());
            return null;
        }
    }

    private static boolean isLogical(CameraCharacteristics c) {
        int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps == null) {
            return false;
        }
        for (int cap : caps) {
            if (cap == CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) {
                return true;
            }
        }
        return false;
    }

    private static Lens buildLens(String cameraId, String physicalId,
                                  CameraCharacteristics c, boolean front, boolean viaLogical) {
        float focal = firstFocalLength(c);
        float focal35 = focal > 0 ? focal * cropFactor(c) : 0f;
        Integer orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
        boolean flash = Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));

        float minZoom = 1f;
        float maxZoom = 1f;
        android.util.Range<Float> range = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range != null) {
            minZoom = range.getLower();
            maxZoom = range.getUpper();
        }

        boolean manual = hasCapability(c,
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
        int[] scenes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
        boolean night = containsInt(scenes, CameraMetadata.CONTROL_SCENE_MODE_NIGHT);
        boolean hdr = containsInt(scenes, CameraMetadata.CONTROL_SCENE_MODE_HDR);
        boolean macro = containsInt(c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                CameraMetadata.CONTROL_AF_MODE_MACRO);

        boolean depth = hasCapability(c, CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT);

        int evMin = 0;
        int evMax = 0;
        float evStep = 0f;
        android.util.Range<Integer> ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if (ev != null) {
            evMin = ev.getLower();
            evMax = ev.getUpper();
        }
        android.util.Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        if (step != null) {
            evStep = step.floatValue();
        }

        return new Lens(cameraId, physicalId, front, focal35, 1f, flash,
                orientation != null ? orientation : 90, minZoom, maxZoom,
                manual, night, hdr, macro, depth, viaLogical, evMin, evMax, evStep);
    }

    /** Returns the first advertised focal length in millimetres, or 0 if none. */
    private static float firstFocalLength(CameraCharacteristics c) {
        float[] lengths = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return lengths != null && lengths.length > 0 ? lengths[0] : 0f;
    }

    /** Multiplier that converts the real focal length into a 35 mm equivalent. */
    private static float cropFactor(CameraCharacteristics c) {
        android.util.SizeF size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (size == null || size.getWidth() <= 0 || size.getHeight() <= 0) {
            return 1f;
        }
        double diag = Math.sqrt(size.getWidth() * size.getWidth()
                + size.getHeight() * size.getHeight());
        return (float) (FULL_FRAME_DIAGONAL_MM / diag);
    }

    private static boolean hasCapability(CameraCharacteristics c, int capability) {
        int[] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        return caps != null && containsInt(caps, capability);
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

    /** Drops lenses that report the same camera and focal length, keeping the first. */
    private static List<Lens> dedupe(List<Lens> lenses) {
        List<Lens> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Lens l : lenses) {
            String key = l.cameraId + "/" + l.physicalId;
            if (seen.add(key)) {
                out.add(l);
            }
        }
        return out;
    }

    /**
     * Lenses that resolve to the same zoom ratio (for example a logical camera and its own
     * physical main sensor) are shown once. Input must already be sorted by ratio.
     */
    private static List<Lens> dedupeByRatio(List<Lens> sorted) {
        List<Lens> out = new ArrayList<>();
        for (Lens l : sorted) {
            if (out.isEmpty() || Math.abs(out.get(out.size() - 1).zoomRatio - l.zoomRatio) > 0.05f) {
                out.add(l);
            }
        }
        return out;
    }

    /** The main lens is the back camera whose focal length is closest to a phone's standard 26 mm. */
    private static Lens pickMain(List<Lens> lenses) {
        Lens best = null;
        float bestDelta = Float.MAX_VALUE;
        for (Lens l : lenses) {
            if (l.focal35mm <= 0) {
                continue;
            }
            float delta = Math.abs(l.focal35mm - MAIN_REFERENCE_MM);
            if (delta < bestDelta) {
                bestDelta = delta;
                best = l;
            }
        }
        return best != null ? best : (lenses.isEmpty() ? null : lenses.get(0));
    }

    private static Lens findByCamera(List<Lens> lenses, String cameraId, String physicalId) {
        for (Lens l : lenses) {
            if (l.cameraId.equals(cameraId)
                    && (physicalId == null ? l.physicalId == null : physicalId.equals(l.physicalId))) {
                return l;
            }
        }
        return lenses.isEmpty() ? null : lenses.get(0);
    }

    private static float round2(float v) {
        return Math.round(v * 100f) / 100f;
    }
}
