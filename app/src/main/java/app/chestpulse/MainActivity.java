package app.chestpulse;

import android.app.Activity;
import android.content.ContentValues;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** One screen: how to place the phone, then the live reading, then the result. */
public final class MainActivity extends Activity implements SensorEventListener {

    // 200 readings a second is the most Android gives an app without a special permission.
    private static final int SAMPLING_PERIOD_US = 5000;

    private SensorManager sensors;
    private Sensor accelerometer, gyroscope;
    private HandlerThread sensorThread;

    private HeartEngine engine;
    private Recording recording;

    private MonitorView monitor;
    private Button mainButton, saveButton;
    private boolean measuring;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        sensors = (SensorManager) getSystemService(SENSOR_SERVICE);
        accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        gyroscope = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(MonitorView.PAPER);
        page.setOnApplyWindowInsetsListener((v, insets) -> {
            // The app draws behind the system bars on Android 15, so keep the content clear of them.
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });

        monitor = new MonitorView(this);
        monitor.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        page.addView(monitor, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        saveButton = button(false);
        saveButton.setText(R.string.save);
        saveButton.setVisibility(View.GONE);
        saveButton.setOnClickListener(v -> save());
        page.addView(saveButton, buttonLayout(8));

        mainButton = button(true);
        mainButton.setText(R.string.measure);
        mainButton.setOnClickListener(v -> {
            if (measuring) {
                stop();
            } else {
                start();
            }
        });
        page.addView(mainButton, buttonLayout(24));
        setContentView(page);

        if (accelerometer == null) {
            monitor.showNoSensor();
            mainButton.setEnabled(false);
        }
    }

    private void start() {
        engine = new HeartEngine();
        recording = new Recording();
        sensorThread = new HandlerThread("sensors");
        sensorThread.start();
        Handler handler = new Handler(sensorThread.getLooper());
        if (!sensors.registerListener(this, accelerometer, SAMPLING_PERIOD_US, 0, handler)) {
            sensorThread.quitSafely();
            Toast.makeText(this, R.string.sensor_failed, Toast.LENGTH_LONG).show();
            return;
        }
        if (gyroscope != null) {
            sensors.registerListener(this, gyroscope, SAMPLING_PERIOD_US, 0, handler);
        }
        measuring = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mainButton.setText(R.string.stop);
        saveButton.setVisibility(View.GONE);
        monitor.showLive(engine);
    }

    private void stop() {
        if (!measuring) {
            return;
        }
        measuring = false;
        sensors.unregisterListener(this);
        sensorThread.quitSafely();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mainButton.setText(R.string.again);
        synchronized (engine) {                         // a last event may still be running
            saveButton.setVisibility(recording.size() > 0 ? View.VISIBLE : View.GONE);
            monitor.showResult(engine, recording.accelRate());
        }
    }

    /** Leaving the app or turning the screen off ends the measurement and keeps its result. */
    @Override
    protected void onPause() {
        stop();
        super.onPause();
    }

    // Called on the sensor thread.
    @Override
    public void onSensorChanged(SensorEvent e) {
        HeartEngine target = engine;
        synchronized (target) {
            boolean isGyro = e.sensor.getType() == Sensor.TYPE_GYROSCOPE;
            if (isGyro) {
                target.addGyro(e.timestamp, e.values[0], e.values[1], e.values[2]);
            } else {
                target.addAccel(e.timestamp, e.values[0], e.values[1], e.values[2]);
            }
            recording.add(isGyro, e.timestamp, e.values);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) { }

    /** Writes the raw sensor readings to the Downloads folder as a CSV file. */
    private void save() {
        saveButton.setEnabled(false);
        Recording r = recording;
        String header = "# " + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE
                + "\n# accelerometer: " + describe(accelerometer) + "\n# gyroscope: " + describe(gyroscope) + "\n";
        String name = "chest-pulse-" + System.currentTimeMillis() / 1000 + ".csv";
        new Thread(() -> {
            boolean ok = false;
            ContentValues file = new ContentValues();
            file.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            file.put(MediaStore.MediaColumns.MIME_TYPE, "text/csv");
            file.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            try {
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, file);
                if (uri != null) {
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        out.write(header.getBytes(StandardCharsets.UTF_8));
                        r.write(out);
                        ok = true;
                    }
                }
            } catch (Exception e) {
                ok = false;
            }
            boolean saved = ok;
            runOnUiThread(() -> {
                saveButton.setEnabled(true);
                Toast.makeText(this, saved ? getString(R.string.saved, name) : getString(R.string.save_failed),
                        Toast.LENGTH_LONG).show();
            });
        }).start();
    }

    private static String describe(Sensor s) {
        return s == null ? "none" : s.getName() + " by " + s.getVendor() + ", step " + s.getResolution()
                + ", range " + s.getMaximumRange() + ", fastest " + s.getMinDelay() + " us";
    }

    private Button button(boolean filled) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setTextSize(20);
        b.setMinHeight(dp(64));
        b.setStateListAnimator(null);
        b.setTextColor(filled ? MonitorView.PAPER : MonitorView.INK);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(4));
        shape.setColor(filled ? MonitorView.INK : MonitorView.PAPER);
        shape.setStroke(dp(2), MonitorView.INK);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(MonitorView.GRID), shape, null));
        return b;
    }

    private LinearLayout.LayoutParams buttonLayout(int below) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(24), dp(8), dp(24), dp(below));
        return p;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
