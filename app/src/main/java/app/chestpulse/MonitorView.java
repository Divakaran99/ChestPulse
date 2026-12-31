package app.chestpulse;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Everything above the buttons, drawn like a chart recorder: paper, ink, and a red pen for beats.
 *
 * While measuring, the phone lies on the chest and is read from the pillow at a steep angle, which
 * squashes the screen's height. So the live text is drawn tall and narrow, like lettering painted on
 * a road, and looks normal from there. The other screens are read in the hand and use normal type.
 */
public final class MonitorView extends View {

    static final int PAPER = 0xFFE3ECE5, GRID = 0xFFB9CDBF, INK = 0xFF16304D, PEN = 0xFFBE1E3C;

    private static final int IDLE = 0, LIVE = 1, RESULT = 2, NO_SENSOR = 3;
    private static final int TRACE_SECONDS = 6;

    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF box = new RectF();
    private final Typeface heavy = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    private final Typeface plain = Typeface.create("sans-serif", Typeface.NORMAL);
    private final float dp;

    private int mode = IDLE;
    private HeartEngine engine;
    private double rate;
    private final float[] trace = new float[TRACE_SECONDS * HeartEngine.FS];
    private final int[] beatAt = new int[24];
    private float gain;
    private String spoken = "";

    public MonitorView(Context context) {
        super(context);
        dp = context.getResources().getDisplayMetrics().density;
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        say(getContext().getString(R.string.place_title) + ". " + getContext().getString(R.string.place_body));
    }

    void showLive(HeartEngine e) {
        engine = e;
        gain = 0;
        mode = LIVE;
        invalidate();
    }

    void showResult(HeartEngine e, double accelRate) {
        engine = e;
        rate = accelRate;
        mode = RESULT;
        invalidate();
    }

    void showNoSensor() {
        mode = NO_SENSOR;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        c.drawColor(PAPER);
        float w = getWidth(), h = getHeight();
        if (mode == LIVE) {
            drawLive(c, w, h);
            postInvalidateOnAnimation();
        } else if (mode == RESULT) {
            drawResult(c, w, h);
        } else {
            drawPlacement(c, w, h);
        }
    }

    // ---- before -------------------------------------------------------------------------------

    private void drawPlacement(Canvas c, float w, float h) {
        String title = string(mode == NO_SENSOR ? R.string.no_sensor_title : R.string.place_title);
        String body = string(mode == NO_SENSOR ? R.string.no_sensor_body : R.string.place_body);
        float x = 24 * dp, width = w - 2 * x;

        float y = 24 * dp;
        type(heavy, 34 * dp, 1, INK);
        y = paragraph(c, title, x, y, width, 1.08f);
        type(plain, 18 * dp, 1, INK);
        y = paragraph(c, body, x, y + 10 * dp, width, 1.4f);
        if (mode == NO_SENSOR) {
            return;
        }
        type(plain, 14 * dp, 1, INK);
        float noteHeight = height(string(R.string.note), width, 1.35f);
        paragraph(c, string(R.string.note), x, h - noteHeight - 8 * dp, width, 1.35f);
        float top = y + 16 * dp, bottom = h - noteHeight - 24 * dp;
        if (bottom - top > 120 * dp) {
            drawBody(c, w / 2, top, bottom, w);
        }
    }

    /** Head and shoulders from above, with the phone on the breastbone and its lower edge up. */
    private void drawBody(Canvas c, float cx, float top, float bottom, float w) {
        float u = Math.min((bottom - top) / 100, (w - 32 * dp) / 100);
        float y = top + ((bottom - top) - 100 * u) / 2;
        line.setStyle(Paint.Style.STROKE);
        line.setColor(INK);
        line.setStrokeWidth(2.5f * dp);
        box.set(cx - 11 * u, y + 1 * u, cx + 11 * u, y + 28 * u);
        c.drawOval(box, line);
        for (int side = -1; side <= 1; side += 2) {
            path.reset();
            path.moveTo(cx + side * 6 * u, y + 26.5f * u);
            path.cubicTo(cx + side * 6 * u, y + 38 * u, cx + side * 14 * u, y + 38 * u, cx + side * 25 * u, y + 41 * u);
            path.cubicTo(cx + side * 37 * u, y + 44 * u, cx + side * 40 * u, y + 56 * u, cx + side * 42 * u, y + 99 * u);
            c.drawPath(path, line);
            path.reset();
            path.moveTo(cx + side * 27 * u, y + 64 * u);
            path.lineTo(cx + side * 25 * u, y + 99 * u);
            c.drawPath(path, line);
        }
        line.setStyle(Paint.Style.FILL);
        box.set(cx - 9 * u, y + 48 * u, cx + 9 * u, y + 88 * u);
        c.drawRoundRect(box, 2.4f * u, 2.4f * u, line);
        line.setColor(PAPER);                           // the button, at the chin end
        box.set(cx - 6.5f * u, y + 50.5f * u, cx + 6.5f * u, y + 54.5f * u);
        c.drawRoundRect(box, 0.6f * u, 0.6f * u, line);
        line.setStyle(Paint.Style.STROKE);
        line.setColor(PAPER);
        line.setStrokeWidth(2 * dp);
        path.reset();                                   // one beat on its screen
        path.moveTo(cx - 6.5f * u, y + 70 * u);
        path.lineTo(cx - 2.5f * u, y + 70 * u);
        path.lineTo(cx - 1 * u, y + 65 * u);
        path.lineTo(cx + 1 * u, y + 75 * u);
        path.lineTo(cx + 2.5f * u, y + 70 * u);
        path.lineTo(cx + 6.5f * u, y + 70 * u);
        c.drawPath(path, line);
    }

    // ---- during -------------------------------------------------------------------------------

    private void drawLive(Canvas c, float w, float h) {
        HeartEngine.State state;
        double bpm, quality;
        int now, beats = 0;
        synchronized (engine) {
            state = engine.state();
            bpm = engine.bpm();
            quality = engine.quality();
            now = engine.sampleCount();
            engine.copyTrace(trace);
            while (beats < beatAt.length && beats < engine.beatCount()) {
                beatAt[beats] = engine.beatIndex(beats);
                beats++;
            }
        }
        float x = 24 * dp, width = w - 2 * x, strip = h * 0.30f;
        float room = h - strip;                         // the space above the chart

        if (state == HeartEngine.State.LOCKED) {
            String number = String.valueOf(Math.round(bpm));
            float labelSize = room * 0.105f, size = (room - labelSize * 1.7f) * 1.18f;
            type(heavy, size, 1, INK);
            float natural = text.measureText(number.length() < 3 ? "00" : "000");
            float squeeze = Math.min(0.62f, width / natural);
            text.setTextScaleX(squeeze);
            c.drawText(number, x, room - labelSize * 2.0f, text);
            type(heavy, labelSize, 0.62f, INK);
            c.drawText(string(quality >= 0.38 ? R.string.unit : R.string.unit_faint), x, room - labelSize * 0.55f, text);
            say(number + " " + string(R.string.unit));
        } else {
            String message = string(state == HeartEngine.State.LISTENING ? R.string.listening
                    : state == HeartEngine.State.NO_BEAT ? R.string.no_beat : R.string.hold_still);
            boolean longer = state == HeartEngine.State.NO_BEAT;
            type(heavy, room * (longer ? 0.125f : 0.2f), 0.5f, INK);
            paragraph(c, message, x, room * 0.06f, width, 1.1f);
            say(message);
        }
        drawStrip(c, w, h - strip, strip, now, beats);
    }

    /** The moving chart. Upright lines are one second apart; red marks are detected beats. */
    private void drawStrip(Canvas c, float w, float top, float height, int now, int beats) {
        float perSample = w / trace.length, bottom = top + height, mid = top + height * 0.56f;
        line.setStyle(Paint.Style.STROKE);
        line.setColor(GRID);
        line.setStrokeWidth(1.5f * dp);
        c.drawLine(0, top, w, top, line);
        c.drawLine(0, mid, w, mid, line);
        for (int ago = now % HeartEngine.FS; ago < trace.length; ago += HeartEngine.FS) {
            float gx = w - ago * perSample;
            c.drawLine(gx, top, gx, bottom, line);
        }

        float peak = 0.02f;                             // never magnify pure sensor hiss to full height
        for (float v : trace) {
            peak = Math.max(peak, Math.abs(v));
        }
        float target = height * 0.38f / peak;
        gain = gain == 0 || target < gain ? target : gain + 0.03f * (target - gain);
        path.reset();
        for (int i = 0; i < trace.length; i++) {
            float px = i * perSample, py = mid - trace[i] * gain;
            if (i == 0) {
                path.moveTo(px, py);
            } else {
                path.lineTo(px, py);
            }
        }
        line.setColor(INK);
        line.setStrokeWidth(2 * dp);
        c.drawPath(path, line);

        line.setColor(PEN);
        line.setStrokeWidth(5 * dp);
        for (int i = 0; i < beats; i++) {
            float bx = w - (now - beatAt[i]) * perSample;
            if (bx > 0) {
                c.drawLine(bx, top + 4 * dp, bx, top + height * 0.13f, line);
            }
        }
    }

    // ---- after --------------------------------------------------------------------------------

    private void drawResult(Canvas c, float w, float h) {
        float x = 24 * dp, width = w - 2 * x;
        int seconds, average, low, high;
        synchronized (engine) {
            seconds = engine.sampleCount() / HeartEngine.FS;
            average = (int) Math.round(engine.average());
            low = (int) Math.round(engine.lowest());
            high = (int) Math.round(engine.highest());
        }
        if (average == 0) {
            String title = string(seconds < 12 ? R.string.short_title : R.string.none_title);
            String body = string(seconds < 12 ? R.string.short_body : R.string.none_body);
            if (seconds >= 12 && rate < 60) {
                body = getContext().getString(R.string.slow_sensor, (int) Math.round(rate));
            }
            type(heavy, 34 * dp, 1, INK);
            float y = paragraph(c, title, x, 24 * dp, width, 1.08f);
            type(plain, 18 * dp, 1, INK);
            paragraph(c, body, x, y + 10 * dp, width, 1.4f);
            say(title + ". " + body);
            return;
        }
        String unit = string(R.string.average_unit);
        String detail = getContext().getString(R.string.range, low, high, seconds);
        String note = string(R.string.check);
        float size = Math.min(h * 0.36f, 210 * dp);
        type(heavy, size, 1, INK);
        text.setTextScaleX(Math.min(1, width / text.measureText("000")));
        float y = 24 * dp + size * 0.76f;
        c.drawText(String.valueOf(average), x, y, text);
        type(heavy, 24 * dp, 1, INK);
        y = paragraph(c, unit, x, y + 16 * dp, width, 1.15f);
        type(plain, 18 * dp, 1, INK);
        y = paragraph(c, detail, x, y + 10 * dp, width, 1.4f);
        paragraph(c, note, x, y + 14 * dp, width, 1.4f);
        say(average + " " + unit + ". " + detail);
    }

    // ---- helpers ------------------------------------------------------------------------------

    private String string(int id) {
        return getContext().getString(id);
    }

    /** Updates what a screen reader says, only when it changes. */
    private void say(String s) {
        if (!s.equals(spoken)) {
            spoken = s;
            setContentDescription(s);
        }
    }

    private void type(Typeface face, float size, float widthScale, int color) {
        text.setTypeface(face);
        text.setTextSize(size);
        text.setTextScaleX(widthScale);
        text.setColor(color);
    }

    private float height(String s, float width, float leading) {
        return paragraph(null, s, 0, 0, width, leading);
    }

    /** Draws wrapped text whose first line starts at top; returns the bottom of the last line. */
    private float paragraph(Canvas c, String s, float x, float top, float width, float leading) {
        float step = text.getTextSize() * leading, base = top + text.getTextSize() * 0.93f;
        String row = "";
        for (String word : s.split(" ")) {
            String longer = row.isEmpty() ? word : row + " " + word;
            if (!row.isEmpty() && text.measureText(longer) > width) {
                if (c != null) {
                    c.drawText(row, x, base, text);
                }
                base += step;
                row = word;
            } else {
                row = longer;
            }
        }
        if (c != null) {
            c.drawText(row, x, base, text);
        }
        return base + text.getTextSize() * 0.25f;
    }
}
