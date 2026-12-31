package app.chestpulse;

import java.util.Arrays;

/**
 * Finds the breathing rate from the slow tilting of the phone as the chest rises and falls.
 *
 * Breathing is far slower than the heartbeat (roughly 6 to 40 a minute), so it is taken from the
 * band from 0.1 to 0.5 Hz, far below the one the heart detector uses. Each breath tilts the phone
 * a fraction of a degree, which moves a little of gravity from one sensor axis to another. The
 * steps are: find the direction of that swing, follow it as one curve, and measure how long the
 * curve takes to repeat.
 *
 * It is fed by HeartEngine and shares its locking.
 */
public final class BreathEngine {

    public static final int FS = 10;
    public static final int WINDOW = 30 * FS;

    private static final int MIN_WINDOW = 15 * FS;
    private static final int MIN_LAG = 15, MAX_LAG = 100;   // 40 down to 6 breaths a minute
    private static final int SETTLE = 2 * FS;
    private static final int HISTORY = 6, NEED = 4;         // one estimate a second
    private static final double MIN_QUALITY = 0.40;
    private static final int DRIFT_SPAN = 35;               // half-width of the drift correction
    private static final double SHORTER_WINS = 0.70;        // prefer one breath over two
    private static final double MIN_SWING = 0.009;          // m/s2; less is sensor noise

    private final double[][] ring = new double[3][WINDOW];
    private final Filters.Cascade[] band = new Filters.Cascade[3];
    private final double[] base = new double[3];
    private boolean started;
    private final double[] axis = { 0, 1, 0 };
    private int count;                                      // samples since the last restart
    private int skip = SETTLE;

    private final double[] history = new double[HISTORY];
    private int historyCount, misses;
    private double rate;

    private double sum, lowest = 1e9, highest;
    private int readings;

    BreathEngine() {
        restart();
    }

    /** Forget everything measured so far, because the phone was moved. The averages are kept. */
    void restart() {
        for (int i = 0; i < 3; i++) {
            band[i] = Filters.breathing();
        }
        started = false;
        count = 0;
        skip = SETTLE;
        historyCount = 0;
        misses = 0;
        rate = 0;
    }

    /** One anti-aliased sample every tenth of a second of each accelerometer axis. */
    void add(double x, double y, double z) {
        if (!started) {                                 // start settled at the first value
            started = true;
            base[0] = x;
            base[1] = y;
            base[2] = z;
        }
        double a = band[0].next(x - base[0]), b = band[1].next(y - base[1]), c = band[2].next(z - base[2]);
        if (skip > 0) {
            skip--;
            return;
        }
        int i = count % WINDOW;
        ring[0][i] = a;
        ring[1][i] = b;
        ring[2][i] = c;
        count++;
        if (count >= MIN_WINDOW && count % FS == 0) {
            estimate();
        }
    }

    /** Breaths per minute, or 0 when there is no reading to trust. */
    public double rate() { return rate; }

    public int readings() { return readings; }
    public double average() { return readings == 0 ? 0 : sum / readings; }
    public double lowest() { return readings == 0 ? 0 : lowest; }
    public double highest() { return highest; }

    /** Copies the breathing curve into out, oldest first. Returns how many points are real. */
    public int copyTrace(float[] out) {
        int n = Math.min(Math.min(count, WINDOW), out.length);
        Arrays.fill(out, 0);
        if (n < 2) {
            return 0;
        }
        double[] curve = curve(n);
        for (int i = 0; i < n; i++) {
            out[out.length - n + i] = (float) curve[i];
        }
        return n;
    }

    private double at(int channel, int n, int i) {
        return ring[channel][(count - n + i) % WINDOW];
    }

    /** The last n samples along the breathing direction, with any steady drift removed. */
    private double[] curve(int n) {
        double[] v = new double[n];
        for (int i = 0; i < n; i++) {
            v[i] = axis[0] * at(0, n, i) + axis[1] * at(1, n, i) + axis[2] * at(2, n, i);
        }
        flatten(v);
        return v;
    }

    private static void flatten(double[] v) {
        int n = v.length;
        double mid = (n - 1) / 2.0, mean = 0, slope = 0, spread = 0;
        for (int i = 0; i < n; i++) {
            mean += v[i] / n;
            slope += (i - mid) * v[i];
            spread += (i - mid) * (i - mid);
        }
        slope /= spread;
        for (int i = 0; i < n; i++) {
            v[i] -= mean + slope * (i - mid);
        }
    }

    /** Subtracts a 7 s moving average, so that settling or shifting slightly does not hide breaths. */
    private static double[] withoutDrift(double[] v) {
        int n = v.length;
        double[] total = new double[n + 1], out = new double[n];
        for (int i = 0; i < n; i++) {
            total[i + 1] = total[i] + v[i];
        }
        for (int i = 0; i < n; i++) {
            int from = Math.max(0, i - DRIFT_SPAN), to = Math.min(n, i + DRIFT_SPAN + 1);
            out[i] = v[i] - (total[to] - total[from]) / (to - from);
        }
        return out;
    }

    /** Turns axis toward the direction in which the signal swings the most. */
    private void findDirection(int n) {
        double[][] v = new double[3][n];
        double[][] m = new double[3][3];
        for (int c = 0; c < 3; c++) {
            for (int i = 0; i < n; i++) {
                v[c][i] = at(c, n, i);
            }
            flatten(v[c]);
        }
        for (int a = 0; a < 3; a++) {
            for (int b = 0; b < 3; b++) {
                for (int i = 0; i < n; i++) {
                    m[a][b] += v[a][i] * v[b][i];
                }
            }
        }
        // Power iteration. A small nudge keeps it from starting at a right angle to the answer.
        double[] d = { axis[0] + 0.01, axis[1] + 0.02, axis[2] + 0.03 };
        for (int k = 0; k < 50; k++) {
            double[] e = new double[3];
            for (int a = 0; a < 3; a++) {
                e[a] = m[a][0] * d[0] + m[a][1] * d[1] + m[a][2] * d[2];
            }
            double size = Math.sqrt(e[0] * e[0] + e[1] * e[1] + e[2] * e[2]);
            if (size < 1e-12) {
                return;
            }
            for (int a = 0; a < 3; a++) {
                d[a] = e[a] / size;
            }
        }
        // Keep the same way up, so the curve on the screen does not flip.
        double same = d[0] * axis[0] + d[1] * axis[1] + d[2] * axis[2];
        for (int a = 0; a < 3; a++) {
            axis[a] = same < 0 ? -d[a] : d[a];
        }
    }

    private void estimate() {
        int n = Math.min(count, WINDOW);
        findDirection(n);
        double[] v = withoutDrift(curve(n));
        double energy = 0;
        for (double s : v) {
            energy += s * s;
        }
        double swing = Math.sqrt(energy / n);

        double found = 0;
        if (swing >= MIN_SWING) {
            int maxLag = Math.min(MAX_LAG, n / 2);          // at least two whole breaths
            double[] r = new double[maxLag + 2];
            for (int lag = MIN_LAG - 1; lag < r.length; lag++) {
                double s = 0, p = 0, q = 0;
                for (int i = lag; i < n; i++) {
                    s += v[i] * v[i - lag];
                    p += v[i] * v[i];
                    q += v[i - lag] * v[i - lag];
                }
                r[lag] = s / Math.sqrt(p * q + 1e-30);
            }
            double top = 0;
            for (int lag = MIN_LAG; lag <= maxLag; lag++) {
                if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1]) {
                    top = Math.max(top, r[lag]);
                }
            }
            for (int lag = MIN_LAG; lag <= maxLag && top >= MIN_QUALITY; lag++) {
                if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1] && r[lag] >= SHORTER_WINS * top) {
                    double a = r[lag - 1], b = r[lag], c = r[lag + 1], d = a - 2 * b + c;
                    found = 60.0 * FS / (d < 0 ? lag + 0.5 * (a - c) / d : lag);
                    break;
                }
            }
        }
        track(found);
    }

    /** Shows a rate once most recent estimates agree within 15 %. Breathing varies more than pulse. */
    private void track(double found) {
        System.arraycopy(history, 0, history, 1, HISTORY - 1);
        history[0] = found;
        historyCount = Math.min(HISTORY, historyCount + 1);
        double centre = 0;
        int agreeing = 0;
        for (int i = 0; i < historyCount; i++) {
            double total = 0;
            int c = 0;
            for (int j = 0; j < historyCount; j++) {
                if (history[i] > 0 && history[j] > 0 && Math.abs(history[j] / history[i] - 1) < 0.15) {
                    c++;
                    total += history[j];
                }
            }
            if (c > agreeing) {
                agreeing = c;
                centre = total / c;
            }
        }
        if (agreeing >= NEED) {
            misses = 0;
            rate = rate == 0 || Math.abs(centre / rate - 1) > 0.25 ? centre : rate + 0.4 * (centre - rate);
            readings++;
            sum += rate;
            lowest = Math.min(lowest, rate);
            highest = Math.max(highest, rate);
        } else if (++misses > 5) {
            rate = 0;
        }
    }
}
