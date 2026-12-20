package com.example.stepalarm;

/** One alarm session. All times use Android's elapsed realtime in nanoseconds. */
final class StepTracker {
    private final long minInterval;
    private final double threshold;
    private static final long MAX_INTERVAL = 1_500_000_000L;
    private final boolean hasDetector, hasCounter, hasMotion;
    private final long start;
    private long lastDetection = -1, lastCounterTime = -1, lastRaw = -1;
    private long detected, counted, peaks;
    private long lastSample = -1, lastPeak = -1;
    private double gravity, filtered;
    private boolean armed, walking;

    StepTracker(long start, boolean detector, boolean counter, boolean motion, double threshold, long minInterval) {
        this.threshold = threshold;
        this.minInterval = minInterval;
        this.start = start;
        hasDetector = detector;
        hasCounter = counter;
        hasMotion = motion;
    }

    void detect(long time) {
        if (time < start || (lastDetection >= 0 && time - lastDetection < 250_000_000L)) return;
        lastDetection = time;
        detected++;
    }

    void counter(long time, float value) {
        // The initial snapshot may describe the last step before the alarm.
        if (time <= lastCounterTime || !Float.isFinite(value) || value < 0) return;
        long raw = (long) value;
        if (time >= start && lastRaw >= 0 && raw > lastRaw) counted += raw - lastRaw;
        lastRaw = raw; // Rebase after a sensor reset without losing session progress.
        lastCounterTime = time;
    }

    void motion(long time, float x, float y, float z) {
        if (time < start || time <= lastSample) return;
        double magnitude = Math.sqrt(x * x + y * y + z * z);
        if (!Double.isFinite(magnitude)) return;
        long gap = time - lastSample;
        if (lastSample < 0 || gap > MAX_INTERVAL) {
            gravity = magnitude;
            filtered = 0;
            armed = true;
            lastSample = time;
            return;
        }
        lastSample = time;
        // Smooth signed excursions above gravity using sample time, independent of orientation.
        double dt = gap / 1e9;
        gravity += dt / (0.75 + dt) * (magnitude - gravity);
        filtered += dt / (0.05 + dt) * (magnitude - gravity - filtered);
        if (filtered < 0.25) armed = true;
        if (!armed || filtered < threshold) return;
        armed = false;
        long interval = time - lastPeak;
        if (lastPeak >= 0 && interval < minInterval) return;
        // Hold isolated bumps until a second stride confirms the cadence.
        if (lastPeak < 0 || interval > MAX_INTERVAL) {
            walking = false;
        } else {
            peaks += walking ? 1 : 2;
            walking = true;
        }
        lastPeak = time;
    }

    long total() {
        // Compare session totals, never add overlapping reports. With three sources
        // the median tolerates one delayed stream or one overcounting stream.
        if (hasDetector && hasCounter) {
            long high = Math.max(detected, counted);
            if (!hasMotion) return high;
            return Math.max(Math.min(detected, counted), Math.min(high, peaks));
        }
        // A lone hardware sensor takes priority over inferred motion.
        if (hasDetector) return detected;
        if (hasCounter) return counted;
        return peaks;
    }

    @Override
    public String toString() {
        return "detector=" + detected + " counter=" + counted + " motion=" + peaks;
    }
}
