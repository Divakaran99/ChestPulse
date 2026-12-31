package app.chestpulse;

/**
 * The live filters that separate heartbeat from breathing: Butterworth designs from
 * scipy.signal.butter(..., output="sos"), run one sample at a time. tools/chest_signals.py designs the
 * same filters, plots their response and applies them to saved recordings.
 */
final class Filters {
    private Filters() { }

    /** Butterworth band-pass, 5 to 25 Hz, N=4, fs=200. Delays a beat by about 36 ms. */
    static Cascade heartbeat() {
        return new Cascade(HEARTBEAT);
    }

    /** Butterworth low-pass, 2 Hz, N=4, fs=200, used before keeping every 20th sample. About 0.21 s. */
    static Cascade antiAlias() {
        return new Cascade(ANTI_ALIAS);
    }

    /** Butterworth band-pass, 0.1 to 0.5 Hz, N=2, fs=10. Follows a change in breathing after about 1 s. */
    static Cascade breathing() {
        return new Cascade(BREATHING);
    }

    /** Butterworth low-pass, 1 Hz, N=2, fs=200, used only to notice the phone being moved. */
    static Cascade tilt() {
        return new Cascade(TILT);
    }

    // One row per second-order section: b0, b1, b2, a1, a2 (a0 is 1).
    private static final double[][] HEARTBEAT = {
            { 0.0048243433577162325, 0.009648686715432465, 0.0048243433577162325, -1.1719909087814908, 0.40931184968231843 },
            { 1.0, 2.0, 1.0, -1.2181948809159393, 0.6892325996551805 },
            { 1.0, -2.0, 1.0, -1.684119181035706, 0.7235079018394279 },
            { 1.0, -2.0, 1.0, -1.8930350853656797, 0.9180337569665631 }
    };
    private static final double[][] ANTI_ALIAS = {
            { 8.984861463970648e-07, 1.7969722927941296e-06, 8.984861463970648e-07, -1.8866095826215064, 0.8903397362840242 },
            { 1.0, 2.0, 1.0, -1.9492159580258417, 0.9530698953278909 }
    };
    private static final double[][] BREATHING = {
            { 0.013359200027856498, 0.026718400055712997, 0.013359200027856498, -1.686278256753083, 0.753714473246724 },
            { 1.0, -2.0, 1.0, -1.9250515947328444, 0.9299234737648037 }
    };
    private static final double[][] TILT = {
            { 0.00024135904904198078, 0.00048271809808396156, 0.00024135904904198078, -1.9555782403150352, 0.9565436765112031 }
    };

    /** Second-order sections in series. The state is kept from one sample to the next. */
    static final class Cascade {
        private final double[][] sos, z;

        private Cascade(double[][] sos) {
            this.sos = sos;
            z = new double[sos.length][2];
        }

        double next(double x) {
            for (int i = 0; i < sos.length; i++) {
                double[] c = sos[i], s = z[i];
                double y = c[0] * x + s[0];
                s[0] = c[1] * x - c[3] * y + s[1];
                s[1] = c[2] * x - c[4] * y;
                x = y;
            }
            return x;
        }
    }
}
