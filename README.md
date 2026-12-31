# Chest Pulse

An Android app that reads your heart rate and breathing rate from the phone's motion sensors while
the phone rests on your chest. It works offline and asks for no permissions. It needs Android 10 or later.

It gives an estimate. It is not a medical device.

## Build it

**Android Studio:** open this folder, wait for the sync to finish, connect the phone with USB
debugging on, and press Run.

**GitHub, with no computer set-up:** push this folder to a repository. The "Build APK" workflow runs
by itself on the main branch. When it finishes, open Releases on the phone, download
`ChestPulse.apk` and open it to install.

## Use it

1. Take off a thick case. Lie on your back.
2. Rest the phone flat on your breastbone, screen up, lower edge toward your chin.
3. Tap Start measuring, let go, and lie still. Heart rate takes about 10 to 15 seconds, breathing
   about 30.
4. Tap Stop for the averages and ranges.

Save recording writes the raw sensor readings to Downloads as a CSV file, for tuning.

## How it works

The same signal holds two rhythms: a faint, fast vibration from the heart and a slow tilt from
breathing. The detection code has no Android code in it.

`HeartEngine.java` finds the heartbeat:

1. Resample each accelerometer axis (and gyroscope axis, if there is one) to 200 Hz.
2. Butterworth band-pass, 5 to 25 Hz, N=4, where the heart's vibration is.
3. Take the 0.12 s RMS envelope, even out the swell of breathing, and autocorrelate the last 10 seconds.
4. Combine the axes, giving the more regular ones more weight.
5. Show a number only when 5 of the last 8 half-second estimates agree within 8 %.

`BreathEngine.java` finds the breathing rate, from about 6 to 30 breaths a minute:

1. Causal 2 Hz anti-alias filter, down to 10 Hz, then Butterworth band-pass, 0.1 to 0.5 Hz, N=2.
2. Find the direction in which the phone tilts the most, and follow it as one curve.
3. Remove slow drift and autocorrelate the last 30 seconds.
4. Show a number only when 4 of the last 6 one-second estimates agree within 15 %.

`Filters.java` holds the filters, which match scipy's `sosfilt` to rounding error.

`MonitorView.java` draws the screens. `MainActivity.java` handles the sensors and buttons.

## Analyse a saved recording

`tools/chest_signals.py` applies the same filters to a CSV made with Save recording:

    pip install numpy scipy pandas matplotlib
    python tools/chest_signals.py chest-pulse-123.csv --breath-axis y --live

It counts peaks, as set out in its settings, where the app measures how often the signal repeats. That
keeps it easy to check by eye, but it needs a cleaner recording than the app does.

## Tested so far

The detection code was replayed over 461 phone-on-chest recordings from the MSCardio dataset
(https://github.com/TaebiLab/MSCardio, Taebi and Rahman, 2025). That dataset has no ECG or
breathing belt, so the comparison is with a separate offline analysis of the same recordings, not
with a true pulse or breath count.

| Heart | Result |
| --- | --- |
| Recordings that gave a reading | 444 of 461 |
| Time to the first reading | 14 s (median) |
| Readings within 5 bpm of the offline analysis | 94 % |
| Same, with noise added to imitate a cheap sensor | 94 %, from 438 of 461 recordings |
| Pure noise, no heart: recordings with a false reading | 0 of 60 |

| Breathing | Result |
| --- | --- |
| Recordings that gave a reading at some point | 456 of 461 |
| Share of the time a rate was shown | 60 % |
| Time to the first reading | 26 s (median) |
| Within 2 breaths a minute of the offline FFT, where that was clear | 94 % |
| Simulated breathing at 8 to 26 a minute: average error | under 1 breath a minute |
| Pure noise: recordings with a false reading | 0 of 60 |

Known weak spots: uneven breathing often gives no rate, because there is no steady rhythm to find. When both heart sounds are equally strong, the app can show double the true rate.

Each build is signed with a new test key, so uninstall the old version before installing a new one.
