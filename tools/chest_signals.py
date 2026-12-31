#!/usr/bin/env python3
"""Separate heartbeat and breathing in a recording from a phone resting on the chest.

    python chest_signals.py recording.csv
    python chest_signals.py recording.csv --axis y --start 10 --end 60 --live

Needs numpy, scipy, pandas and matplotlib.

Input: a CSV with the columns sensor, time_ns, x, y, z (the format Chest Pulse saves). Lines that
start with "#" are skipped and only the "accel" rows are used, in m/s2.

Output: a printed summary, a figure with the raw signal, heartbeat and breathing on one time axis,
and a figure with the frequency response of both filters. --live adds a third figure that compares
the live, block-by-block filters with the zero-phase ones.

These are signal-processing estimates, not medical measurements.
"""

import argparse
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
import pandas as pd
from scipy import signal
from scipy.ndimage import uniform_filter1d

# ---- settings -------------------------------------------------------------------------------------


@dataclass
class Settings:
    axis: str = "z"
    breath_axis: str = ""           # empty: same as axis
    start: float = 4.0              # s, steady section
    end: float = 45.0               # s

    fs: int = 200                   # Hz, even grid for the raw signal and the heartbeat
    heart_band: tuple = (5.0, 25.0) # Hz. Each beat is a short thump, far above 0.8-2.5 Hz
    heart_order: int = 4
    envelope_window: float = 0.12   # s
    min_beat_gap: float = 0.6       # s. 0.6 s cannot follow a heart faster than 100 bpm

    breath_fs: int = 10             # Hz
    breath_band: tuple = (0.1, 0.5) # Hz, 6 to 30 breaths a minute
    breath_order: int = 2
    min_breath_gap: float = 2.5     # s. 2.5 s cannot follow more than 24 breaths a minute

    antialias_hz: float = 2.0       # live version only: causal low-pass before downsampling
    antialias_order: int = 4

    # A peak must stand out by this fraction of the typical peak-to-floor size. This drops the small
    # ripples that would otherwise be counted whenever the real gap is longer than the minimum one.
    beat_prominence: float = 0.25
    breath_prominence: float = 0.25

    # Body movement
    shake_ratio: float = 4.0        # heart-band level, times its usual level
    tilt_step: float = 0.35         # m/s2 change within 1 s, on any axis, after 1 Hz smoothing
    tilt_ratio: float = 4.0         # and this many times the usual change
    max_hole: float = 0.10          # s of missing samples that is still safe to interpolate

    # Reliability: spread of the gaps (standard deviation / mean), and how much data is needed
    max_beat_spread: float = 0.15
    max_breath_spread: float = 0.25
    min_beats: int = 10
    min_breaths: int = 4
    min_clean_share: float = 0.5
    min_breath_size: float = 0.003  # m/s2 RMS. Weaker than this, sensor noise looks like slow breaths


# ---- reading and resampling -----------------------------------------------------------------------


@dataclass
class Recording:
    t: np.ndarray                   # s since the first accelerometer sample, even grid
    xyz: np.ndarray                 # shape (n, 3), m/s2
    rate: float                     # measured sampling rate, Hz
    missing: int                    # samples missing from the original
    holes: list                     # (start, end) of holes too long to interpolate safely


def load(path, s):
    """Reads the accelerometer rows and puts them on an even time grid."""
    # Lines are dropped here, not with comment="#", which would also cut a "#" inside a line.
    with open(path, encoding="utf-8-sig") as f:
        skip = [i for i, line in enumerate(f) if line.startswith("#") or not line.strip()]
    df = pd.read_csv(path, skiprows=skip, encoding="utf-8-sig")
    df.columns = [c.strip() for c in df.columns]
    lost = {"sensor", "time_ns", "x", "y", "z"} - set(df.columns)
    if lost:
        raise SystemExit(f"{path}: missing column(s) {', '.join(sorted(lost))}")
    df = df[df["sensor"].astype(str).str.strip() == "accel"]
    df = df.dropna(subset=["time_ns", "x", "y", "z"])
    df = df.drop_duplicates("time_ns").sort_values("time_ns")
    if len(df) < 2 * s.fs:
        raise SystemExit(f"{path}: only {len(df)} accelerometer rows, too few to analyse")

    ns = df["time_ns"].to_numpy(dtype=np.int64)
    t = (ns - ns[0]) * 1e-9         # subtract first: nanoseconds since boot lose precision as floats
    v = df[["x", "y", "z"]].to_numpy(dtype=float)

    step = np.diff(t)
    usual = np.median(step)
    missing = int(np.sum(np.maximum(np.round(step / usual) - 1, 0)))
    holes = [(t[i], t[i + 1]) for i in np.flatnonzero(step > s.max_hole)]

    grid = np.arange(int(np.floor(t[-1] * s.fs)) + 1) / s.fs
    xyz = np.column_stack([np.interp(grid, t, v[:, i]) for i in range(3)])
    return Recording(grid, xyz, 1 / usual, missing, holes)


# ---- filters --------------------------------------------------------------------------------------


def heart_sos(s):
    return signal.butter(s.heart_order, s.heart_band, "bandpass", fs=s.fs, output="sos")


def breath_sos(s):
    return signal.butter(s.breath_order, s.breath_band, "bandpass", fs=s.breath_fs, output="sos")


def antialias_sos(s):
    return signal.butter(s.antialias_order, s.antialias_hz, "lowpass", fs=s.fs, output="sos")


def largest_pole(sos):
    """A digital filter is stable when every pole lies inside the unit circle."""
    return max(np.abs(np.roots(section[3:])).max() for section in sos)


def delay_at(sos, hz, fs):
    """Group delay of a cascade in seconds: how late a slow change in a tone at hz comes out."""
    d = 1e-4 * hz
    _, h = signal.sosfreqz(sos, [hz - d, hz + d], fs=fs)
    return -np.angle(h[1] / h[0]) / (2 * np.pi * 2 * d)


def peak_shift(sos, hz, fs):
    """Phase delay in seconds: how late the peaks of a steady tone at hz come out."""
    return -np.angle(signal.sosfreqz(sos, [hz], fs=fs)[1][0]) / (2 * np.pi * hz)


def heartbeat(x, s):
    """Zero-phase heartbeat band and its smoothed RMS envelope."""
    band = signal.sosfiltfilt(heart_sos(s), x)
    window = round(s.envelope_window * s.fs) | 1            # odd, so the envelope is centred
    return band, np.sqrt(uniform_filter1d(band ** 2, window, mode="nearest"))


def breathing(x, s, padtype="even"):
    """Zero-phase breathing band at breath_fs. Sample k belongs to the time k / breath_fs."""
    slow = signal.resample_poly(x, s.breath_fs, s.fs, padtype="line")
    # The slow filter rings for several seconds, so give it 10 s of mirrored padding at each end.
    return signal.sosfiltfilt(breath_sos(s), slow, padtype=padtype, padlen=min(len(slow) - 1, 10 * s.breath_fs))


# ---- live filters ---------------------------------------------------------------------------------


class LiveHeartbeat:
    """Causal heartbeat filter. Feed it blocks of any size; the state carries over between them."""

    def __init__(self, s):
        self.sos = heart_sos(s)
        self.zi = None
        self.window = round(s.envelope_window * s.fs) | 1
        self.tail = np.zeros(self.window - 1)               # last squared samples of the past

    def process(self, block):
        """Returns (band, envelope), each as long as the block."""
        block = np.asarray(block, dtype=float)
        if block.size == 0:
            return block, block
        if self.zi is None:                                 # start settled at the first value
            self.zi = signal.sosfilt_zi(self.sos) * block[0]
        band, self.zi = signal.sosfilt(self.sos, block, zi=self.zi)
        squared = np.concatenate([self.tail, band ** 2])
        self.tail = squared[-(self.window - 1):]
        return band, np.sqrt(np.convolve(squared, np.ones(self.window) / self.window, "valid"))


class LiveBreathing:
    """Causal breathing filter: anti-alias at fs, keep every 20th sample, band-pass at breath_fs."""

    def __init__(self, s):
        if s.fs % s.breath_fs:
            raise ValueError("fs must be a whole multiple of breath_fs")
        self.low, self.band = antialias_sos(s), breath_sos(s)
        self.zi_low = self.zi_band = None
        self.step = s.fs // s.breath_fs
        self.skip = 0                                       # input samples until the next kept one

    def process(self, block):
        """Returns the new breathing samples, which can be none if the block is short."""
        block = np.asarray(block, dtype=float)
        if block.size == 0:
            return block
        if self.zi_low is None:
            self.zi_low = signal.sosfilt_zi(self.low) * block[0]
            self.zi_band = signal.sosfilt_zi(self.band) * block[0]
        smooth, self.zi_low = signal.sosfilt(self.low, block, zi=self.zi_low)
        kept = smooth[self.skip::self.step]
        self.skip = (self.skip - block.size) % self.step
        if kept.size == 0:
            return kept
        out, self.zi_band = signal.sosfilt(self.band, kept, zi=self.zi_band)
        return out


def live_delays(s):
    """Approximate delay of each live filter in seconds, at typical signal frequencies.

    Breathing needs two numbers. A band-pass hardly shifts the peaks of steady breathing in the middle
    of its band (phase delay), but it takes longer to follow a change in breathing (group delay).
    """
    heart = np.median([delay_at(heart_sos(s), hz, s.fs) for hz in np.linspace(8, 20, 25)])
    envelope = ((round(s.envelope_window * s.fs) | 1) - 1) / 2 / s.fs
    low = delay_at(antialias_sos(s), 0.25, s.fs)
    rates = (0.15, 0.25, 0.4)
    change = {hz: low + delay_at(breath_sos(s), hz, s.breath_fs) for hz in rates}
    peaks = {hz: low + peak_shift(breath_sos(s), hz, s.breath_fs) for hz in rates}
    return dict(heart=heart, envelope=envelope, antialias=low, change=change, peaks=peaks)


# ---- peaks, movement, reliability -----------------------------------------------------------------


def calm_part(x, t, movement):
    """x without the movement sections, or all of x if nothing is left."""
    calm = np.ones(len(x), dtype=bool)
    for a, b in movement:
        calm &= ~((t >= a) & (t <= b))
    return x[calm] if calm.sum() > 0.1 * len(x) else x


def find_beats(envelope, t, movement, s):
    calm = calm_part(envelope, t, movement)
    size = np.percentile(calm, 95) - np.percentile(calm, 20)
    return signal.find_peaks(envelope, distance=max(1, round(s.min_beat_gap * s.fs)),
                             prominence=s.beat_prominence * size)[0]


def find_breaths(breath, t, movement, s):
    calm = calm_part(breath, t, movement)
    size = np.percentile(calm, 95) - np.percentile(calm, 5)
    return signal.find_peaks(breath, distance=max(1, round(s.min_breath_gap * s.breath_fs)),
                             prominence=s.breath_prominence * size)[0]


def find_movement(xyz, holes, t, s):
    """Sections that no fixed filter can rescue, as (start, end) in seconds.

    Movement has energy inside both pass bands, so the filters let it through. It gives itself away
    by size: a sudden rise in the heart band, or a tilt much quicker than breathing.
    """
    n = len(t)
    band = signal.sosfiltfilt(heart_sos(s), xyz, axis=0)
    level = np.sqrt(uniform_filter1d((band ** 2).sum(axis=1), s.fs // 2, mode="nearest"))
    bad = level > s.shake_ratio * np.median(level)

    smooth = signal.sosfiltfilt(signal.butter(2, 1.0, fs=s.fs, output="sos"), xyz, axis=0)
    half = s.fs // 2
    change = np.zeros(n)
    change[half:n - half] = np.abs(smooth[2 * half:] - smooth[:n - 2 * half]).max(axis=1)
    bad |= change > max(s.tilt_step, s.tilt_ratio * np.median(change))

    for a, b in holes:
        bad |= (t >= a) & (t <= b)
    return spans(bad, t, pad=0.5)


def bridge(x, t, movement):
    """Replaces movement with a straight line, so that it does not ring through the breathing filter
    for seconds on both sides. Nothing inside or beside a bridged section is counted as breathing."""
    out = x.copy()
    for a, b in movement:
        i, j = np.searchsorted(t, [a, b])
        j = min(j, len(x) - 1)
        side = 100                                      # average half a second next to each end
        before, after = x[max(0, i - side):i], x[j + 1:j + 1 + side]
        if len(before) == 0 and len(after) == 0:
            continue
        left = before.mean() if len(before) else after.mean()
        right = after.mean() if len(after) else left
        out[i:j + 1] = np.linspace(left, right, j + 1 - i)
    return out


def remove_trend(xyz, t, movement):
    """Subtracts a straight line from each axis, fitted to the calm part only."""
    calm = np.ones(len(t), dtype=bool)
    for a, b in movement:
        calm &= ~((t >= a) & (t <= b))
    if calm.sum() < 0.1 * len(t):
        calm[:] = True
    middle = t.mean()
    line = np.polyfit(t[calm] - middle, xyz[calm], 1)
    return xyz - np.outer(t - middle, line[0]) - line[1]


def spans(mask, t, pad):
    """Turns a yes/no array into (start, end) times, padded and merged."""
    edges = np.flatnonzero(np.diff(np.concatenate([[0], mask.astype(int), [0]])))
    out = []
    for a, b in zip(edges[::2], edges[1::2]):
        a, b = max(t[0], t[a] - pad), min(t[-1], t[b - 1] + pad)
        if out and a <= out[-1][1]:
            out[-1] = (out[-1][0], max(b, out[-1][1]))
        else:
            out.append((a, b))
    return out


@dataclass
class Rhythm:
    """Peaks of one signal and what they say. Only gaps clear of movement count toward the rate."""
    name: str
    times: np.ndarray
    clean: np.ndarray               # for each peak: is it outside the movement sections?
    gaps: np.ndarray                # s, usable gaps only
    rate: float = np.nan            # per minute
    problems: list = field(default_factory=list)

    @property
    def spread(self):
        return self.gaps.std(ddof=1) / self.gaps.mean() if len(self.gaps) > 1 else np.nan


def measure(name, times, movement, margin):
    """margin: seconds around a movement in which the filter is still disturbed."""
    wide = [(a - margin, b + margin) for a, b in movement]
    clean = np.array([not any(a <= p <= b for a, b in wide) for p in times], dtype=bool)
    gaps = np.array([q - p for p, q in zip(times[:-1], times[1:])
                     if not any(a <= q and p <= b for a, b in wide)])
    return Rhythm(name, times, clean, gaps, 60 / gaps.mean() if len(gaps) else np.nan)


def judge(beats, breaths, envelope, breath_size, movement, seconds, s):
    """Fills in the reasons, if any, not to trust each rate."""
    moving = sum(b - a for a, b in movement)
    for r, least, most in ((beats, s.min_beats, s.max_beat_spread),
                           (breaths, s.min_breaths, s.max_breath_spread)):
        if len(r.gaps) < least - 1:
            r.problems.append(f"only {len(r.gaps)} usable gaps between {r.name}, "
                              f"at least {least - 1} are needed")
        elif r.spread > most:
            r.problems.append(f"the {r.name} are too irregular: the gaps vary by "
                              f"{100 * r.spread:.0f} %, the limit is {100 * most:.0f} %")
        if moving > (1 - s.min_clean_share) * seconds:
            r.problems.append(f"movement covers {100 * moving / seconds:.0f} % of the section")

    if breath_size < s.min_breath_size:
        breaths.problems.append(f"the breathing signal is too weak ({1000 * breath_size:.1f} mm/s2) to tell "
                                f"from sensor noise")

    # A minimum gap that is too long hides itself: at 120 bpm every second beat is skipped and what is
    # left is a tidy 60 bpm. Look for an equally strong peak in the middle of the gaps.
    if len(beats.gaps) >= s.min_beats - 1:
        idx = np.round(beats.times * s.fs).astype(int)
        depth, extra = [], []
        for a, b, ok in zip(idx[:-1], idx[1:], beats.clean[:-1] & beats.clean[1:]):
            if ok:
                g = b - a
                middle = envelope[a + round(0.38 * g):a + round(0.62 * g) + 1].max()
                floor = min(envelope[a:b + 1].min(), middle)
                size = min(envelope[a], envelope[b]) - floor
                extra.append((middle - floor) / size if size > 0 else 0)
                quarter = envelope[[a + round(0.25 * g), a + round(0.75 * g)]].max()
                depth.append(middle > 1.3 * quarter)
        if extra and np.median(extra) > 0.7 and np.mean(depth) > 0.5:
            beats.problems.append(
                f"there is a second, equally strong peak halfway between beats, so the true rate may "
                f"be about {2 * beats.rate:.0f} bpm. Try --min-beat-gap {beats.gaps.mean() * 0.35:.2f}")
    for r, limit, option in ((beats, s.min_beat_gap, "--min-beat-gap"),
                             (breaths, s.min_breath_gap, "--min-breath-gap")):
        if len(r.gaps) and np.mean(r.gaps < 1.08 * limit) > 0.3:
            r.problems.append(f"many gaps sit at the {limit:g} s minimum, so the true rate may be "
                              f"higher than shown. Try a smaller {option}")


# ---- figures --------------------------------------------------------------------------------------

SURFACE, INK, MUTED, GRID = "#fcfcfb", "#0b0b0b", "#52514e", "#e4e3df"
RAW, HEART, BREATH, MARK, MOVED = "#52514e", "#2a78d6", "#008300", "#e34948", "#fab219"


def style(ax, title, ylabel):
    ax.set_facecolor(SURFACE)
    ax.set_title(title, loc="left", fontsize=11, color=INK)
    ax.set_ylabel(ylabel, color=MUTED)
    ax.grid(True, color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)
    ax.tick_params(which="both", colors=MUTED, length=0)
    ax.spines[["top", "right", "left"]].set_visible(False)
    ax.spines["bottom"].set_color(GRID)


def verdict(r, unit):
    if np.isnan(r.rate):
        return "no rate"
    return f"{r.rate:.0f} {unit}" + (", not reliable" if r.problems else "")


def plot_signals(plt, res, s):
    fig, axes = plt.subplots(3, 1, figsize=(12, 8), sharex=True, layout="constrained", facecolor=SURFACE)
    t, tb = res["t"], res["t_breath"]
    lines = (("Raw", res["raw"], t, RAW), ("Heartbeat", res["band"], t, HEART),
             ("Breathing", res["breath"], tb, BREATH))
    beats, breaths = res["beats"], res["breaths"]
    titles = (f"Raw {s.axis} axis, linear trend removed",
              f"Heartbeat, {s.heart_band[0]:g}\N{EN DASH}{s.heart_band[1]:g} Hz: "
              f"{len(beats.times)} beats, {verdict(beats, 'bpm')}",
              f"Breathing" + (f" on the {s.breath_axis} axis" if s.breath_axis else "") + f", {s.breath_band[0]:g}\N{EN DASH}{s.breath_band[1]:g} Hz: "
              f"{len(breaths.times)} breaths, {verdict(breaths, 'a minute')}")
    for ax, (name, y, x, color), title in zip(axes, lines, titles):
        style(ax, title, "m/s²")
        ax.plot(x, y, color=color, linewidth=0.8 if name != "Breathing" else 2, label=name)
        # Scale to the calm part, so that one knock does not flatten everything else.
        for a, b in res["movement"]:
            ax.axvspan(a, b, color=MOVED, alpha=0.25, linewidth=0,
                       label="Movement" if (a, b) == res["movement"][0] else None)
        top = np.abs(calm_part(y, x, res["movement"])).max()
        ax.set_ylim(-1.15 * top, 1.35 * top)
        ax.margins(x=0)
    axes[1].plot(t, res["envelope"], color=INK, linewidth=1.5, label="Envelope")
    for ax, r, x, y, word in ((axes[1], beats, t, res["envelope"], "Beat"),
                              (axes[2], breaths, tb, res["breath"], "Breath")):
        at = np.interp(r.times, x, y)
        ax.plot(r.times[r.clean], at[r.clean], "o", ms=8, color=MARK, mec=SURFACE, mew=1.5, label=word)
        if (~r.clean).any():
            ax.plot(r.times[~r.clean], at[~r.clean], "o", ms=7, mfc=SURFACE, mec=MARK, mew=1.5,
                    label=f"{word}, not counted")
    for ax in axes:
        if len(ax.get_legend_handles_labels()[0]) > 1:
            ax.legend(loc="upper right", ncols=5, frameon=False, fontsize=9, labelcolor=MUTED)
    axes[2].set_xlabel("Time in the recording (s)", color=MUTED)
    return fig


def plot_responses(plt, s):
    fig, axes = plt.subplots(1, 2, figsize=(12, 4.2), layout="constrained", facecolor=SURFACE)
    for ax, name, sos, fs, band, lo, color in (
            (axes[0], "Heartbeat", heart_sos(s), s.fs, s.heart_band, 0.5, HEART),
            (axes[1], "Breathing", breath_sos(s), s.breath_fs, s.breath_band, 0.01, BREATH)):
        f = np.geomspace(lo, fs / 2 * 0.999, 4000)
        gain = np.abs(signal.sosfreqz(sos, f, fs=fs)[1])
        style(ax, f"{name} filter, largest pole {largest_pole(sos):.4f} "
                  f"({'stable' if largest_pole(sos) < 1 else 'UNSTABLE'})", "Gain (dB)")
        ax.axvspan(*band, color=color, alpha=0.08, linewidth=0, label="Pass band")
        ax.semilogx(f, 20 * np.log10(np.maximum(gain, 1e-9)), color=color, linewidth=2, label="Live (one pass)")
        ax.semilogx(f, 40 * np.log10(np.maximum(gain, 1e-9)), color=INK, linewidth=1.5, linestyle="--",
                    label="Recorded (zero phase, two passes)")
        ax.set_ylim(-80, 12)
        ax.set_xlim(f[0], fs / 2)
        ax.xaxis.set_major_formatter(lambda v, _: f"{v:g}")
        ax.set_xlabel("Frequency (Hz)", color=MUTED)
        ax.legend(loc="upper left", ncols=3, frameon=False, fontsize=8, labelcolor=MUTED,
                  columnspacing=1, handlelength=1.6)
    return fig


def plot_live(plt, res, live, s):
    fig, axes = plt.subplots(2, 1, figsize=(12, 6), layout="constrained", facecolor=SURFACE)
    middle = res["t"][len(res["t"]) // 2]
    for ax, title, t, zero, t_live, y, color, window in (
            (axes[0], "Heartbeat, 5 s close-up", res["t"], res["band"], res["t"], live["band"], HEART,
             (middle, middle + 5)),
            (axes[1], "Breathing", res["t_breath"], res["breath"], live["t_breath"], live["breath"], BREATH,
             (res["t"][0], res["t"][-1]))):
        style(ax, title, "m/s²")
        ax.plot(t, zero, color=INK, linewidth=1.2, linestyle="--", label="Recorded (zero phase)")
        ax.plot(t_live, y, color=color, linewidth=1.8, label="Live (delayed)")
        ax.set_xlim(*window)
        shown = np.abs(zero[(t >= window[0]) & (t <= window[1])]).max()
        ax.set_ylim(-1.3 * shown, 1.6 * shown)
        ax.legend(loc="upper right", ncols=2, frameon=False, fontsize=9, labelcolor=MUTED)
    axes[1].set_xlabel("Time in the recording (s)", color=MUTED)
    return fig


# ---- the whole analysis ---------------------------------------------------------------------------


def analyse(rec, s):
    end = min(s.end, rec.t[-1])
    if end - s.start < 10:
        raise SystemExit(f"The section {s.start:g}-{end:g} s is shorter than 10 s. "
                         f"The recording lasts {rec.t[-1]:.1f} s; change --start or --end.")
    keep = (rec.t >= s.start - 1e-9) & (rec.t <= end + 1e-9)
    t = rec.t[keep]
    movement = find_movement(rec.xyz[keep], rec.holes, t, s)
    xyz = remove_trend(rec.xyz[keep], t, movement)
    raw = xyz[:, "xyz".index(s.axis)]
    lungs = "xyz".index(s.breath_axis or s.axis)

    band, envelope = heartbeat(raw, s)
    every = [breathing(bridge(xyz[:, i], t, movement), s) for i in range(3)]
    breath = every[lungs]
    t_breath = t[0] + np.arange(len(breath)) / s.breath_fs
    size = [np.std(calm_part(b, t_breath, movement)) for b in every]
    best = int(np.argmax(size))
    hint = ("xyz"[best], size[best] / size[lungs]) if size[best] > 2 * size[lungs] else None

    beats = measure("beats", t[find_beats(envelope, t, movement, s)], movement, margin=0.0)
    breaths = measure("breaths", t_breath[find_breaths(breath, t_breath, movement, s)], movement, margin=1.5)
    beats.times -= t[0]             # judge() indexes the envelope from the start of the section
    judge(beats, breaths, envelope, size[lungs], movement, t[-1] - t[0], s)
    beats.times += t[0]
    return dict(t=t, raw=raw, raw_breath=xyz[:, lungs], band=band, envelope=envelope, t_breath=t_breath, breath=breath,
                beats=beats, breaths=breaths, movement=movement, hint=hint)


def run_live(res, s, block=37):
    """Feeds the section through the live filters in small blocks, as a phone would deliver it."""
    heart, lungs = LiveHeartbeat(s), LiveBreathing(s)
    raw, slow = res["raw"], res["raw_breath"]
    bands = [heart.process(raw[i:i + block]) for i in range(0, len(raw), block)]
    breath = np.concatenate([lungs.process(slow[i:i + block]) for i in range(0, len(slow), block)])
    return dict(band=np.concatenate([b for b, _ in bands]), envelope=np.concatenate([e for _, e in bands]),
                breath=breath, t_breath=res["t"][0] + np.arange(len(breath)) / s.breath_fs)


def report(path, rec, res, s):
    beats, breaths, movement = res["beats"], res["breaths"], res["movement"]
    print(f"\n{path}")
    print(f"  {rec.t[-1]:.1f} s of accelerometer data at {rec.rate:.0f} Hz, {rec.missing} samples missing")
    print(f"  Analysed: {s.axis} axis" + (f" ({s.breath_axis} for breathing)" if s.breath_axis else "")
          + f", {res['t'][0]:.1f} to {res['t'][-1]:.1f} s")
    if rec.rate < 2.2 * s.heart_band[1]:
        print(f"  WARNING: {rec.rate:.0f} Hz is too slow for a {s.heart_band[1]:g} Hz heartbeat band")

    if movement:
        print("\nBody movement or missing data, left out of the rates:")
        for a, b in movement:
            print(f"  {a:6.1f} to {b:.1f} s")
    else:
        print("\nNo body movement found.")

    for r, title, unit in ((beats, "Heartbeat", "bpm"), (breaths, "Breathing", "breaths a minute")):
        print(f"\n{title}")
        left_out = int((~r.clean).sum())
        print(f"  {len(r.times)} {r.name}" + (f", {left_out} of them during movement" if left_out else ""))
        if len(r.gaps) > 1:
            print(f"  Rate: {r.rate:.1f} {unit}" + ("  <- NOT RELIABLE" if r.problems else ""))
            print(f"  Gaps: mean {r.gaps.mean():.2f} s, standard deviation {r.gaps.std(ddof=1):.2f} s "
                  f"({100 * r.spread:.0f} %), {r.gaps.min():.2f} to {r.gaps.max():.2f} s")
        for p in r.problems:
            print(f"  NOT RELIABLE: {p}")
    if res["hint"]:
        axis, times = res["hint"]
        print(f"  Hint: slow movement is {times:.0f} times stronger on the {axis} axis. "
              f"Try --breath-axis {axis}")


def report_filters(s):
    d = live_delays(s)
    print("\nFilters")
    for name, sos in (("Heartbeat", heart_sos(s)), ("Breathing", breath_sos(s)),
                      ("Live anti-alias", antialias_sos(s))):
        p = largest_pole(sos)
        print(f"  {name}: largest pole {p:.4f}, {'stable' if p < 1 else 'UNSTABLE'}")
        if p >= 1:
            raise SystemExit("An unstable filter gives meaningless output. Change its band or order.")
    print("  Recorded data: zero phase, no delay")
    print(f"  Live delay: heartbeat about {1000 * d['heart']:.0f} ms, "
          f"plus {1000 * d['envelope']:.0f} ms for the envelope")
    print(f"  Live delay: breathing anti-alias filter about {d['antialias']:.2f} s. Together with the band-pass:")
    for hz in d["change"]:
        print(f"    at {60 * hz:2.0f} breaths a minute, peaks shift by {d['peaks'][hz]:+.1f} s "
              f"and a change shows after about {d['change'][hz]:.1f} s")


def main():
    d = Settings()
    p = argparse.ArgumentParser(description="Separate heartbeat and breathing in a chest recording.")
    p.add_argument("csv", type=Path)
    p.add_argument("--axis", choices="xyz", default=d.axis)
    p.add_argument("--breath-axis", choices="xyz", default="", help="axis for breathing (same as --axis)")
    p.add_argument("--start", type=float, default=d.start, help="start of the steady section, s (%(default)s)")
    p.add_argument("--end", type=float, default=d.end, help="end of the steady section, s (%(default)s)")
    p.add_argument("--min-beat-gap", type=float, default=d.min_beat_gap,
                   help="s (%(default)s); 0.6 limits the rate to 100 bpm")
    p.add_argument("--min-breath-gap", type=float, default=d.min_breath_gap, help="s (%(default)s)")
    p.add_argument("--live", action="store_true", help="also run and plot the live filters")
    p.add_argument("--out", type=Path, help="folder for the figures (default: beside the CSV)")
    p.add_argument("--show", action="store_true", help="open the figures in windows as well")
    a = p.parse_args()
    s = Settings(axis=a.axis, breath_axis=a.breath_axis, start=max(0, a.start), end=a.end,
                 min_beat_gap=a.min_beat_gap, min_breath_gap=a.min_breath_gap)

    import matplotlib
    if not a.show:
        matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    rec = load(a.csv, s)
    res = analyse(rec, s)
    report(a.csv, rec, res, s)
    report_filters(s)

    figures = {"signals": plot_signals(plt, res, s), "filters": plot_responses(plt, s)}
    if a.live:
        figures["live"] = plot_live(plt, res, run_live(res, s), s)
    out = a.out or a.csv.parent
    out.mkdir(parents=True, exist_ok=True)
    print()
    for name, fig in figures.items():
        file = out / f"{a.csv.stem}_{name}.png"
        fig.savefig(file, dpi=140, facecolor=fig.get_facecolor())
        print(f"Saved {file}")
    print("\nThese are signal-processing estimates, not medical measurements.")
    if a.show:
        plt.show()


if __name__ == "__main__":
    main()
