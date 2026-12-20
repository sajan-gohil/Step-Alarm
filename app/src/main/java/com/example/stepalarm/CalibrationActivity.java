package com.example.stepalarm;

import android.app.Activity;
import android.content.SharedPreferences;
import android.hardware.*;
import android.os.*;
import android.view.WindowManager;
import android.widget.*;
import java.util.ArrayList;
import java.util.List;

public class CalibrationActivity extends Activity implements SensorEventListener {
    private static final String[] TITLES = {"Hold still", "Move the phone", "Walk 20 steps"};
    private static final String[] HELP = {
        "Hold your phone still for 5 seconds. This measures background noise.",
        "Stay in place for 5 seconds. Lift and turn the phone as you would when waking up. Keep your feet still.",
        "Carry the phone as you would during an alarm. Count exactly 20 steps at your usual pace, then stop and tap Done. Stay still while delayed readings arrive."
    };

    // Run the alarm's actual motion filter for each candidate. No raw samples are stored.
    private static class Candidate {
        final float threshold;
        final long interval;
        StepTracker tracker;
        long still, handling;

        Candidate(float threshold, long interval) {
            this.threshold = threshold;
            this.interval = interval;
        }

        long error() {
            return Math.abs(tracker.total() - 20);
        }

        long score() {
            return error() + 3 * handling;
        }
    }

    private final List<Candidate> candidates = new ArrayList<>();
    private final Handler timer = new Handler(Looper.getMainLooper());
    private SensorManager sensors;
    private SharedPreferences profile;
    private TextView heading, help, status;
    private Button action, reset;
    private int stage, samples, detectorSteps;
    private boolean showingResult, active, waiting, detector, counter;
    private long start, firstSample, lastSample, lastDetection, baseline, latest;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        sensors = getSystemService(SensorManager.class);
        profile = getSharedPreferences("step_profile", MODE_PRIVATE);
        ScrollView scroll = new ScrollView(this);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        column.setPadding(pad, pad, pad, pad);
        scroll.addView(column);
        heading = new TextView(this);
        heading.setTextSize(24);
        help = new TextView(this);
        help.setTextSize(18);
        help.setPadding(0, pad, 0, pad);
        status = new TextView(this);
        status.setPadding(0, 0, 0, pad);
        action = new Button(this);
        reset = new Button(this);
        reset.setText("Restore defaults");
        column.addView(heading);
        column.addView(help);
        column.addView(status);
        column.addView(action);
        column.addView(reset);
        setContentView(scroll);
        action.setOnClickListener(v -> {
            if (showingResult) prompt("Ready to recalibrate.");
            else if (!active) begin();
            else if (stage == 2 && !waiting) finishWalk();
        });
        reset.setOnClickListener(v -> {
            profile.edit().clear().apply();
            stage = 0;
            prompt("Default settings restored.");
        });
        prompt(profile.contains("threshold") ? "Personal settings are active. Repeat to recalibrate."
                : "Optional • Your settings are calculated on this phone.");
    }

    private void prompt(String message) {
        showingResult = false;
        heading.setText((stage + 1) + " of 3   ·   " + TITLES[stage]);
        help.setText(HELP[stage]);
        status.setText(message);
        action.setEnabled(true);
        action.setText(stage == 2 ? "Start walking" : "Start 5 seconds");
        reset.setEnabled(profile.contains("threshold"));
    }

    private boolean register(int type) {
        if (sensors == null) return false;
        Sensor sensor = sensors.getDefaultSensor(type);
        try {
            return sensor != null && sensors.registerListener(this, sensor,
                    SensorManager.SENSOR_DELAY_GAME, 0);
        } catch (SecurityException denied) {
            return false;
        }
    }

    private void begin() {
        if (stage == 0) {
            candidates.clear();
            for (float threshold : new float[]{1.2f, 1f, 1.5f, .8f, 1.8f, .6f, 2.2f, 2.6f})
                for (long ms : new long[]{250, 300, 350, 400, 450})
                    candidates.add(new Candidate(threshold, ms * 1_000_000L));
        }
        start = SystemClock.elapsedRealtimeNanos();
        for (Candidate c : candidates)
            c.tracker = new StepTracker(start, false, false, true, c.threshold, c.interval);
        if (!register(Sensor.TYPE_ACCELEROMETER)) {
            prompt("Calibration requires an available accelerometer. Settings unchanged.");
            return;
        }
        samples = detectorSteps = 0;
        baseline = latest = lastDetection = -1;
        detector = stage == 2 && register(Sensor.TYPE_STEP_DETECTOR);
        counter = stage == 2 && register(Sensor.TYPE_STEP_COUNTER);
        active = true;
        waiting = false;
        reset.setEnabled(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        action.setEnabled(stage == 2);
        action.setText(stage == 2 ? "Done • 20 steps" : "Recording…");
        countdown(stage == 2 ? 60 : 5);
    }

    private void countdown(int seconds) {
        if (seconds > 0) {
            status.setText((waiting ? "Stay still • " : "Recording • ") + seconds + " s remaining");
            timer.postDelayed(() -> countdown(seconds - 1), 1000);
        } else if (stage == 2 && !waiting) {
            stopRecording();
            prompt("Time expired. Repeat the walk and tap Done after 20 steps.");
        } else {
            completeStage();
        }
    }

    private void finishWalk() {
        timer.removeCallbacksAndMessages(null);
        waiting = true;
        action.setEnabled(false);
        countdown(counter ? 10 : 2);
    }

    @Override public void onSensorChanged(SensorEvent e) {
        if (!active) return;
        long t = e.timestamp;
        switch (e.sensor.getType()) {
            case Sensor.TYPE_ACCELEROMETER:
                if (waiting || t < start) return;
                if (samples++ == 0) firstSample = t;
                lastSample = t;
                for (Candidate c : candidates)
                    c.tracker.motion(t, e.values[0], e.values[1], e.values[2]);
                break;
            case Sensor.TYPE_STEP_DETECTOR:
                if (t >= start && e.values[0] == 1 && (lastDetection < 0 || t - lastDetection >= 250_000_000L)) {
                    detectorSteps++;
                    lastDetection = t;
                }
                break;
            case Sensor.TYPE_STEP_COUNTER:
                latest = (long) e.values[0];
                if (baseline < 0 || t < start) baseline = latest;
                break;
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void completeStage() {
        stopRecording();
        if (samples < 40 || lastSample - firstSample < 4_000_000_000L) {
            prompt("Too little motion data. Repeat this stage.");
            return;
        }
        if (stage < 2) {
            for (Candidate c : candidates) {
                if (stage == 0) c.still = c.tracker.total();
                else c.handling = c.tracker.total();
            }
            stage++;
            prompt("Ready for the next recording.");
            return;
        }
        Candidate best = null;
        for (Candidate c : candidates) {
            if (c.still != 0 || c.handling > 1 || c.error() > 2) continue;
            if (best == null || c.score() < best.score()) best = c;
        }
        stage = 0;
        if (best == null) {
            prompt("Couldn’t separate walking from handling. Settings unchanged. Try again with steady strides.");
            return;
        }
        profile.edit().putFloat("threshold", best.threshold).putLong("interval", best.interval)
                .putBoolean("poorDetector", detector && Math.abs(detectorSteps - 20) > 4)
                .putBoolean("poorCounter", counter && baseline >= 0 && Math.abs(latest - baseline - 20) > 4)
                .apply();
        prompt("Personal settings saved.");
        showingResult = true;
        heading.setText("Calibration complete");
        help.setText("Motion estimate: " + best.tracker.total() + " of 20 steps. Your next alarm will use these settings. Press Back to return.");
        action.setText("Calibrate again");
    }

    private void stopRecording() {
        active = false;
        timer.removeCallbacksAndMessages(null);
        sensors.unregisterListener(this);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override protected void onPause() {
        if (active) {
            stopRecording();
            prompt("Recording interrupted. Repeat this stage.");
        }
        super.onPause();
    }
}
