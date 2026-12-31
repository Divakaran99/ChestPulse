package app.chestpulse;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The raw sensor readings of one measurement, held in memory. Stops growing after about 5 minutes. */
final class Recording {
    private static final int MAX = 120_000;

    private long[] time = new long[8192];               // nanoseconds
    private boolean[] gyro = new boolean[8192];
    private float[] value = new float[3 * 8192];
    private int size, accelCount;
    private long firstAccel, lastAccel;

    void add(boolean isGyro, long t, float[] v) {
        if (!isGyro) {
            if (accelCount++ == 0) {
                firstAccel = t;
            }
            lastAccel = t;
        }
        if (size == MAX) {
            return;
        }
        if (size == time.length) {
            int bigger = Math.min(MAX, size * 2);
            time = Arrays.copyOf(time, bigger);
            gyro = Arrays.copyOf(gyro, bigger);
            value = Arrays.copyOf(value, 3 * bigger);
        }
        time[size] = t;
        gyro[size] = isGyro;
        System.arraycopy(v, 0, value, 3 * size, 3);
        size++;
    }

    int size() { return size; }

    /** Accelerometer readings per second actually delivered by the phone. */
    double accelRate() {
        return lastAccel > firstAccel ? (accelCount - 1) * 1e9 / (lastAccel - firstAccel) : 0;
    }

    void write(OutputStream to) throws IOException {
        OutputStream out = new BufferedOutputStream(to, 1 << 16);
        out.write("sensor,time_ns,x,y,z\n".getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < size; i++) {
            String line = (gyro[i] ? "gyro," : "accel,") + time[i] + ',' + value[3 * i] + ','
                    + value[3 * i + 1] + ',' + value[3 * i + 2] + '\n';
            out.write(line.getBytes(StandardCharsets.US_ASCII));
        }
        out.flush();
    }
}
