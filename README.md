# Chest Pulse

An Android app that reads your heart rate from the phone's motion sensors while the phone rests on
your chest. It works offline and asks for no permissions. It needs Android 10 or later.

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
3. Tap Measure heartbeat, let go, and lie still. The first number takes about 10 to 15 seconds.
4. Tap Stop for the average and range.

Save recording writes the raw sensor readings to Downloads as a CSV file, for tuning.

## How it works

`HeartEngine.java` does all the detection and has no Android code in it:

1. Resample each accelerometer axis (and gyroscope axis, if there is one) to 100 Hz.
2. Keep 10 to 30 Hz, where the heart's vibration is, and drop gravity and breathing.
3. Take the envelope, even out the swell of breathing, and autocorrelate the last 10 seconds.
4. Combine the axes, giving the more regular ones more weight.
5. Show a number only when 5 of the last 8 half-second estimates agree within 8 %.

`MonitorView.java` draws the screens. `MainActivity.java` handles the sensors and buttons.

## Tested so far

The engine was replayed over 461 phone-on-chest recordings from the MSCardio dataset
(https://github.com/TaebiLab/MSCardio, Taebi and Rahman, 2025). That dataset has no ECG, so the
comparison is with a separate offline analysis of the same recordings, not with a true pulse.

| Test | Result |
| --- | --- |
| Recordings that gave a reading | 455 of 461 |
| Time to the first reading | 13.5 s (median) |
| Readings within 5 bpm of the offline analysis | 93 % |
| Same, with noise added to imitate a cheap sensor | 93 %, from 421 of 461 recordings |
| Pure noise, no heart: recordings with a false reading | 1 of 60 |

Known weak spot: when both heart sounds are equally strong, the app can show double the true rate.
The app has not yet been run on a phone.
