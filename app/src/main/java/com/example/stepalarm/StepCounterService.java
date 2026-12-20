package com.example.stepalarm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

public class StepCounterService extends Service implements SensorEventListener {
    private static final String TAG = "StepCounterService";
    private static final String CHANNEL_ID = "StepCounterServiceChannel";
    private static final int NOTIFICATION_ID = 1;
    private final IBinder binder = new LocalBinder();
    private SensorManager sensorManager;
    private Sensor accelerometerSensor;
    private Sensor stepDetectorSensor;
    private Sensor stepCounterSensor;
    private long stepCount = 0;
    private boolean isCounting = false;
    private StepTracker tracker;

    public class LocalBinder extends Binder {
        StepCounterService getService() {
            return StepCounterService.this;
        }
    }

    @Override
    public void onCreate() {
        LogFileWriter.logInfo(this, TAG, "=== StepCounterService.onCreate() called ===");
        super.onCreate();
        createNotificationChannel();
        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        
        if (sensorManager == null) {
            LogFileWriter.logError(this, TAG, "SensorManager is null — service cannot function");
            stopSelf();
            return;
        }
        
        accelerometerSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        stepDetectorSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR);
        stepCounterSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel serviceChannel = new NotificationChannel(
                CHANNEL_ID,
                "Step Counter Service Channel",
                NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(serviceChannel);
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (!isCounting || event == null) return;

        switch (event.sensor.getType()) {
            case Sensor.TYPE_STEP_DETECTOR:
                if (event.values[0] == 1f) tracker.detect(event.timestamp);
                break;
            case Sensor.TYPE_STEP_COUNTER:
                tracker.counter(event.timestamp, event.values[0]);
                break;
            case Sensor.TYPE_ACCELEROMETER:
                tracker.motion(event.timestamp, event.values[0], event.values[1], event.values[2]);
                break;
            default:
                return;
        }

        long total = tracker.total();
        if (total <= stepCount) return;
        stepCount = total;
        LogFileWriter.logInfo(this, TAG, "Steps=" + total + " " + tracker);
        if (stepCount >= 10) onTargetReached();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        Log.d(TAG, "Sensor accuracy changed: " + accuracy);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        LogFileWriter.logInfo(this, TAG, "=== StepCounterService.onStartCommand() called ===");
        // Start as foreground service
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, createNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH);
        } else {
            startForeground(NOTIFICATION_ID, createNotification());
        }
        LogFileWriter.logInfo(this, TAG, "Service started as foreground");
        return START_STICKY;
    }

    private Notification createNotification() {
        Intent notificationIntent = new Intent(this, AlarmActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(
            this, 0, notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Step Counter Active")
            .setContentText("Counting steps for alarm")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pendingIntent)
            .build();
    }

    public void startCounting() {
        LogFileWriter.logInfo(this, TAG, "=== startCounting() called ===");
        
        if (isCounting) {
            LogFileWriter.logWarning(this, TAG, "Step counting already in progress");
            return;
        }
        
        long start = android.os.SystemClock.elapsedRealtimeNanos();
        boolean detector = register(stepDetectorSensor, SensorManager.SENSOR_DELAY_NORMAL);
        boolean counter = register(stepCounterSensor, SensorManager.SENSOR_DELAY_NORMAL);
        android.content.SharedPreferences profile = getSharedPreferences("step_profile", MODE_PRIVATE);
        boolean calibrated = profile.contains("threshold");
        boolean preferMotion = calibrated && detector != counter
                && profile.getBoolean(detector ? "poorDetector" : "poorCounter", false);
        boolean motion = (preferMotion || detector == counter)
                && register(accelerometerSensor, SensorManager.SENSOR_DELAY_GAME);
        if (!detector && !counter && !motion) {
            LogFileWriter.logError(this, TAG, "No usable step sensors");
            stopSelf();
            return;
        }
        // Prefer calibrated motion over a lone sensor that failed the known walk.
        if (motion && preferMotion) {
            sensorManager.unregisterListener(this, detector ? stepDetectorSensor : stepCounterSensor);
            detector = counter = false;
        }
        tracker = new StepTracker(start, detector, counter, motion,
                profile.getFloat("threshold", 1.2f), profile.getLong("interval", 250_000_000L));
        stepCount = 0;
        isCounting = true;
        LogFileWriter.logInfo(this, TAG, "Registered detector=" + detector
                + " counter=" + counter + " motion=" + motion);
    }

    private boolean register(Sensor sensor, int delay) {
        if (sensor == null) return false;
        try {
            return sensorManager.registerListener(this, sensor, delay, 0);
        } catch (SecurityException denied) {
            LogFileWriter.logWarning(this, TAG, "Permission denied for " + sensor.getName());
            return false;
        }
    }

    public void stopCounting() {
        if (isCounting) {
            sensorManager.unregisterListener(this);
            isCounting = false;
            LogFileWriter.logInfo(this, TAG, "Stopped step counting");
        }
    }

    public long getStepCount() {
        return stepCount;
    }

    @Override
    public void onDestroy() {
        LogFileWriter.logInfo(this, TAG, "=== StepCounterService.onDestroy() called ===");
        super.onDestroy();
        stopCounting();
    }

    private void onTargetReached() {
        LogFileWriter.logInfo(this, TAG, "Target step count reached, stopping alarm");

        // 1. Stop counting
        stopCounting();

        // 2. Notify app to stop alarm sound (choose one mechanism):

        // a) Send broadcast
        Intent intent = new Intent("com.example.stepalarm.ACTION_STEPS_COMPLETED");
        sendBroadcast(intent);

        // 3. Optionally stop foreground & service
        stopForeground(true);
        stopSelf();
    }
}