package app.chestpulse;

import java.util.Arrays;

/**
 * Turns raw motion-sensor samples from a phone resting on the chest into a live heart rate.
 *
 * Each beat makes the chest wall shake twice, faintly: once as the heart contracts and the valves
 * open, once as they close. The steps are:
 *
 *   1. Resample every axis to an even 100 Hz (Android sensor timing is irregular).
 *   2. Band-pass, which drops gravity, breathing and hiss and keeps the heart vibration.
 *   3. Take the envelope (how strong the shaking is), so each beat becomes a bump.
 *   4. Even out breathing, autocorrelate the last 10 s of bumps on each axis and add the axes,
 *      weighted by how regular each one is. The repeat time is the time between beats.
 *   5. Show a number only when several successive estimates agree.
 *
 * There are no Android classes in here, so it can be tested on a computer. It is not thread-safe:
 * callers must synchronize on the instance.
 */
public final class HeartEngine {

    public enum State { SETTLING, MOVING, LISTENING, LOCKED, NO_BEAT }

    public static final int FS = 100;

    private static final int MIN_BPM = 40, MAX_BPM = 200;
    private static final int WINDOW = 10 * FS;          // longest stretch analysed
    private static final int MIN_WINDOW = 6 * FS;       // shortest stretch that gives an estimate
    private static final int STEP = FS / 2;             // a new estimate twice a second
    private static final int SETTLE = FS;               // filter warm-up after a restart
    private static final int RING = 2048;               // a power of two, and more than WINDOW

    private static final double BAND_LO = 10, BAND_HI = 30, ENV_LP = 6; // Hz
    private static final double SHORTER_WINS = 0.80;    // prefer a shorter period if nearly as good
    private static final int LEVEL_SPAN = FS;           // half-width of the breathing correction
    private static final double MIN_QUALITY = 0.30;
    private static final double AGREE = 0.08;           // estimates within 8 % count as agreeing
    private static final int HISTORY = 8, NEED = 5;     // 5 of the last 8 estimates must agree
    private static final double MOVE_SHAKE = 2.5;       // m/s2 in the heart band
    private static final double MOVE_TILT = 1.2;        // m/s2 change of gravity over a second

    /** Breathing, measured from the slow part of the same signal. */
    public final BreathEngine breath = new BreathEngine();

    private final Sensor3 accel = new Sensor3(), gyro = new Sensor3();
    private long t0 = Long.MIN_VALUE;
    private int startIndex;                             // analysis uses samples from here onwards
    private int nextStep;

    private State state = State.SETTLING;
    private double bpm, quality;
    private final double[] history = new double[HISTORY];
    private int historyCount;
    private int lastAgreed;
    private int listeningSince;

    private Axis chartAxis = accel.axis[2];
    private int lastBeat = -10000;
    private final int[] beats = new int[32];
    private int beatCount;

    private double sum, lowest = 1e9, highest;
    private int readings;

    // ---- input --------------------------------------------------------------------------------

    /** Acceleration including gravity, in m/s2, with the sensor event's own timestamp. */
    public void addAccel(long tNanos, double x, double y, double z) {
        if (t0 == Long.MIN_VALUE) {
            t0 = tNanos;
        }
        int before = accel.count;
        accel.add(tNanos - t0, x, y, z);
        for (int n = before; n < accel.count; n++) {
            onSample(n);
        }
    }

    /** Rotation rate in rad/s. Optional: call it only if the phone has a gyroscope. */
    public void addGyro(long tNanos, double x, double y, double z) {
        if (t0 != Long.MIN_VALUE && tNanos >= t0) {
            gyro.add(tNanos - t0, x, y, z);
        }
    }

    // ---- output -------------------------------------------------------------------------------

    public State state() { return state; }

    /** Current heart rate, or 0 when there is no reading to trust. */
    public double bpm() { return state == State.LOCKED ? bpm : 0; }

    /** 0 to 1: how regular the detected beat is. */
    public double quality() { return quality; }

    public int readings() { return readings; }
    public double average() { return readings == 0 ? 0 : sum / readings; }
    public double lowest() { return readings == 0 ? 0 : lowest; }
    public double highest() { return highest; }

    /** Number of evenly spaced samples so far. Sample n was taken n / FS seconds after the start. */
    public int sampleCount() { return accel.count; }

    public int beatCount() { return beatCount; }

    /** Sample number of a recent beat; ago = 0 is the latest. */
    public int beatIndex(int ago) { return beats[(beatCount - 1 - ago) & 31]; }

    /** Copies the newest filtered samples into out, oldest first. */
    public void copyTrace(float[] out) {
        for (int i = 0; i < out.length; i++) {
            int n = accel.count - out.length + i;
            out[i] = n < 0 ? 0 : (float) chartAxis.band[n & (RING - 1)];
        }
    }

    // ---- analysis -----------------------------------------------------------------------------

    private void onSample(int n) {
        if (moved(n)) {
            state = State.MOVING;
            startIndex = n + SETTLE;
            nextStep = startIndex + MIN_WINDOW;
            listeningSince = startIndex;
            historyCount = 0;
            quality = 0;
            breath.restart();
            return;
        }
        if (n >= startIndex && n % (FS / BreathEngine.FS) == 0) {
            int i = n & (RING - 1);
            breath.add(accel.axis[0].slow[i], accel.axis[1].slow[i], accel.axis[2].slow[i]);
        }
        if (n < SETTLE) {
            startIndex = SETTLE;
            nextStep = SETTLE + MIN_WINDOW;
            listeningSince = SETTLE;
            return;
        }
        if (n >= startIndex && (state == State.MOVING || state == State.SETTLING)) {
            state = State.LISTENING;
        }
        if (n >= nextStep) {
            nextStep = n + STEP;
            estimate(n);
        }
        if (state == State.LOCKED) {
            findBeat(n);
        }
    }

    private boolean moved(int n) {
        double shake = 0, tilt = 0;
        for (Axis a : accel.axis) {
            shake = Math.max(shake, Math.abs(a.band[n & (RING - 1)]));
            if (n >= FS) {
                double d = a.slow[n & (RING - 1)] - a.slow[(n - FS) & (RING - 1)];
                tilt += d * d;
            }
        }
        return n >= FS / 2 && shake > MOVE_SHAKE || Math.sqrt(tilt) > MOVE_TILT;
    }

    private void estimate(int end) {
        int len = Math.min(WINDOW, end - startIndex + 1);
        int minLag = FS * 60 / MAX_BPM, maxLag = FS * 60 / MIN_BPM;
        double[] fused = new double[2 * maxLag + 3];
        double weights = 0, bestAxisPeak = 0;
        Axis best = chartAxis;

        for (int s = 0; s < 2; s++) {
            Sensor3 src = s == 0 ? accel : gyro;
            if (src.count < end - FS / 4 || src.count < len + SETTLE) {
                continue;                               // no gyroscope, or it stopped
            }
            int last = Math.min(end, src.count - 1);
            for (Axis a : src.axis) {
                double[] r = a.autocorrelation(last, len, fused.length);
                if (r == null) {
                    continue;
                }
                double peak = 0;
                for (int lag = minLag; lag <= maxLag; lag++) {
                    if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1]) {
                        peak = Math.max(peak, r[lag]);
                    }
                }
                double w = peak * peak;
                weights += w;
                for (int i = 0; i < fused.length; i++) {
                    fused[i] += w * r[i];
                }
                if (s == 0 && peak > bestAxisPeak) {
                    bestAxisPeak = peak;
                    best = a;
                }
            }
        }
        double found = 0;
        quality = 0;
        if (weights > 0) {
            for (int i = 0; i < fused.length; i++) {
                fused[i] /= weights;
            }
            double lag = pickPeriod(fused, minLag, maxLag);
            if (lag > 0) {
                quality = Math.max(0, Math.min(1, fused[(int) Math.round(lag)]));
                if (quality >= MIN_QUALITY) {
                    found = 60.0 * FS / refine(fused, lag);
                }
            }
        }
        track(end, found, best);
    }

    /** Average of the correlation one and two periods away: a real beat repeats at both. */
    private static double score(double[] r, int lag) {
        double twice = Math.max(r[2 * lag], Math.max(r[2 * lag - 1], r[2 * lag + 1]));
        return 0.6 * r[lag] + 0.4 * twice;
    }

    private double pickPeriod(double[] r, int minLag, int maxLag) {
        double top = 0;
        for (int lag = minLag; lag <= maxLag; lag++) {
            if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1]) {
                top = Math.max(top, score(r, lag));
            }
        }
        if (top <= 0) {
            return 0;
        }
        // Two beats apart correlates as well as one beat apart, so the shortest good period wins.
        // Within a beat, the two heart sounds correlate less, which keeps them from counting twice.
        for (int lag = minLag; lag <= maxLag; lag++) {
            if (r[lag] > r[lag - 1] && r[lag] >= r[lag + 1] && score(r, lag) >= SHORTER_WINS * top) {
                return lag;
            }
        }
        return 0;
    }

    /** Sub-sample precision, using the peak two periods away when it is clear. */
    private static double refine(double[] r, double lag) {
        double one = vertex(r, (int) lag);
        int near = (int) Math.round(2 * one), at = near;
        for (int i = near - 4; i <= near + 4 && i < r.length - 1; i++) {
            if (r[i] > r[at]) {
                at = i;
            }
        }
        if (at + 1 < r.length && r[at] > r[at - 1] && r[at] >= r[at + 1] && r[at] > 0.5 * r[(int) lag]) {
            return (one + vertex(r, at)) / 3;
        }
        return one;
    }

    private static double vertex(double[] r, int i) {
        double a = r[i - 1], b = r[i], c = r[i + 1], d = a - 2 * b + c;
        return d >= 0 ? i : i + 0.5 * (a - c) / d;
    }

    private void track(int now, double found, Axis best) {
        System.arraycopy(history, 0, history, 1, HISTORY - 1);
        history[0] = found;
        historyCount = Math.min(HISTORY, historyCount + 1);

        double centre = 0;
        int agreeing = 0;
        for (int i = 0; i < historyCount; i++) {        // the value most other estimates agree with
            if (history[i] <= 0) {
                continue;
            }
            int c = 0;
            double total = 0;
            for (int j = 0; j < historyCount; j++) {
                if (history[j] > 0 && Math.abs(history[j] / history[i] - 1) < AGREE) {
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
            if (state != State.LOCKED) {
                chartAxis = best;
                bpm = centre;
                lastBeat = now - FS;
            }
            state = State.LOCKED;
            bpm += (Math.abs(centre / bpm - 1) < 0.15 ? 0.4 : 1) * (centre - bpm);
            lastAgreed = now;
            readings++;
            sum += bpm;
            lowest = Math.min(lowest, bpm);
            highest = Math.max(highest, bpm);
        } else if (state == State.LOCKED && now - lastAgreed > 4 * FS) {
            state = State.LISTENING;
            listeningSince = now;
        } else if (state == State.LISTENING && now - listeningSince > 18 * FS) {
            state = State.NO_BEAT;
        }
    }

    /** Marks individual beats for the moving chart, a fraction of a beat after they happen. */
    private void findBeat(int n) {
        double period = 60.0 * FS / bpm;
        int ahead = (int) (0.35 * period), back = (int) (0.45 * period);
        int k = n - ahead;
        if (k - lastBeat < 0.62 * period || k < startIndex) {
            return;
        }
        double here = chartAxis.env[k & (RING - 1)];
        for (int i = k - back; i <= n; i++) {
            if (i - lastBeat > 0.3 * period && chartAxis.env[i & (RING - 1)] > here) {
                return;
            }
        }
        lastBeat = k;
        beats[beatCount++ & 31] = k;
    }

    // ---- signal chain -------------------------------------------------------------------------

    /** Three axes resampled together onto the shared 100 Hz grid. */
    private static final class Sensor3 {
        final Axis[] axis = { new Axis(), new Axis(), new Axis() };
        private final double[] prev = new double[3];
        private double prevT = -1;
        int count;

        void add(long tNanos, double... v) {
            double t = tNanos * 1e-9 * FS;              // time measured in output samples
            if (prevT < 0) {
                count = (int) Math.ceil(t);
            } else if (t <= prevT) {
                return;                                 // repeated or out-of-order event
            }
            while (count <= t) {
                double f = prevT < 0 ? 1 : (count - prevT) / (t - prevT);
                for (int i = 0; i < 3; i++) {
                    axis[i].push(count, prev[i] + f * (v[i] - prev[i]), prevT < 0 ? v[i] : prev[i]);
                }
                count++;
            }
            System.arraycopy(v, 0, prev, 0, 3);
            prevT = t;
        }
    }

    private static final class Axis {
        final double[] band = new double[RING], env = new double[RING], slow = new double[RING];
        private final Biquad hp1 = Biquad.highPass(BAND_LO, 0.5412), hp2 = Biquad.highPass(BAND_LO, 1.3066);
        private final Biquad lp1 = Biquad.lowPass(BAND_HI, 0.5412), lp2 = Biquad.lowPass(BAND_HI, 1.3066);
        private final Biquad smooth = Biquad.lowPass(ENV_LP, 0.7071), gravity = Biquad.lowPass(1, 0.7071);
        private boolean started;
        private double base;

        void push(int n, double v, double first) {
            if (!started) {                             // remove gravity so the filters start quietly
                started = true;
                base = first;
            }
            v -= base;
            int i = n & (RING - 1);
            slow[i] = gravity.next(v);
            band[i] = lp2.next(lp1.next(hp2.next(hp1.next(v))));
            env[i] = smooth.next(Math.abs(band[i]));
        }

        /** Normalised autocorrelation of the envelope, or null if there is no signal at all. */
        double[] autocorrelation(int end, int len, int lags) {
            double[] x = new double[len];
            for (int i = 0; i < len; i++) {
                x[i] = env[(end - len + 1 + i) & (RING - 1)];
            }
            double[] sorted = x.clone();
            Arrays.sort(sorted);
            double cap = 4 * sorted[len / 2];           // one knock must not outweigh all the beats
            if (cap <= 0) {
                return null;
            }
            // Breathing makes beats swell and fade over a few seconds. Dividing by the local average
            // evens them out, so the breathing rhythm is not mistaken for the heart's.
            double[] total = new double[len + 1];
            for (int i = 0; i < len; i++) {
                x[i] = Math.min(x[i], cap);
                total[i + 1] = total[i] + x[i];
            }
            double mean = 0;
            for (int i = 0; i < len; i++) {
                int from = Math.max(0, i - LEVEL_SPAN), to = Math.min(len, i + LEVEL_SPAN + 1);
                double local = (total[to] - total[from]) / (to - from);
                x[i] = local > 0 ? x[i] / local : 0;
                mean += x[i] / len;
            }
            double[] energy = new double[len + 1];
            for (int i = 0; i < len; i++) {
                x[i] -= mean;
                energy[i + 1] = energy[i] + x[i] * x[i];
            }
            double[] r = new double[lags];
            for (int lag = 0; lag < lags && lag < len; lag++) {
                double s = 0;
                for (int i = lag; i < len; i++) {
                    s += x[i] * x[i - lag];
                }
                double norm = Math.sqrt((energy[len] - energy[lag]) * energy[len - lag]);
                r[lag] = norm > 0 ? s / norm : 0;
            }
            return r;
        }
    }

    /** Second-order filter section (RBJ cookbook). */
    static final class Biquad {
        private final double b0, b1, b2, a1, a2;
        private double z1, z2;

        private Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = b0 / a0;
            this.b1 = b1 / a0;
            this.b2 = b2 / a0;
            this.a1 = a1 / a0;
            this.a2 = a2 / a0;
        }

        static Biquad lowPass(double hz, double q) {
            double w = 2 * Math.PI * hz / FS, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
        }

        static Biquad highPass(double hz, double q) {
            double w = 2 * Math.PI * hz / FS, c = Math.cos(w), al = Math.sin(w) / (2 * q);
            return new Biquad((1 + c) / 2, -1 - c, (1 + c) / 2, 1 + al, -2 * c, 1 - al);
        }

        double next(double x) {
            double y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }
    }
}
