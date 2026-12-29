# Brassbox

An Android camera app that gets cleaner, sharper photos out of an old, low-end phone by working at capture time, not by applying filters afterwards.

Built and tested on a Tecno Spark 6 Air (Android 10, Helio A22, 2-3 GB RAM, 13 MP camera, 256 MB app heap). Written in plain Java on the Camera2 API, with no ML framework and no Gradle or Android Studio.

## Install

1. Copy `Brassbox.apk` to an Android phone (Android 10 or newer; minSdk 29).
2. Allow installing from unknown sources when asked, open the file, and install.
3. Grant the camera permission on first launch.

The APK is signed with the debug key in `app/debug.keystore`. Updates install over older builds because the key is the same.

## What it does

One shot takes 8 full-size uncompressed frames and turns them into a single photo:

1. **Plan the shot.** Picks shutter and ISO so handheld shake stays at 1/20 s or faster, and locks exposure and white balance across the burst.
2. **Capture YUV frames.** Phone noise reduction and sharpening are off. The frame count is capped by free heap (80 MB reserve), with out-of-memory fallbacks.
3. **Align and merge.** Sub-pixel registration (tile search plus Lucas-Kanade) and a Gaussian gather. Moving areas are rejected per cell. HDR mode fuses exposures, and Night mode lifts the dark tones.
4. **Remove noise.** Measures the noise level from the image itself, then runs non-local means. Skips the step if there is little noise.
5. **Undo blur.** Measures blur width from the strongest edges, then runs Richardson-Lucy deconvolution. Skips the step if the image is already sharp.
6. **Finish.** Tone, colour and local contrast, then saves a JPEG.

Modes: Auto, Burst, HDR, Night, Single and Zoom. The "Camera info" button shows what the phone's camera supports. The antique-look page in `app/assets/index.html` applies vintage styles separately.

## Results, and what they mean

Numbers from simulated images (ground truth known) and from the phone are kept separate.

| Check | Result | Kind |
|---|---|---|
| Denoise, white noise level 8 | 30.08 to 37.67 dB (best plain blur: 31.92 dB) | simulated |
| Denoise, correlated noise 0.4 / 0.6 / 0.8 | 37.47 / 36.36 / 34.85 dB | simulated |
| Deblur after denoise, blur 0.5 / 0.7 / 1.0 px | +4.7 / +3.3 / +1.8 dB | simulated |
| Merge vs single frame | 25.2 to 30.1 dB; HDR washed-out area 2.9% to 0.0% | simulated |
| Night shot on the phone | merged photo visibly brighter, cleaner and crisper than the plain frame | real, by eye |
| Flat-wall noise measure, two shots | 1.81 to 0.50 and 2.29 to 0.87 | real |
| Run time | 8 of 8 frames, about 166 s for a Night shot | real |
| 13 MP stage timing on a desktop | denoise ~5 s, deblur ~6 s, finish ~1 s | desktop |

**Not verified:** any comparison with other camera apps or phone HDR pipelines, results on other phones, and a quantified real-world noise reduction beyond the two flat-wall measurements.

## Neural network experiment (not shipped)

`research/` holds a small PyTorch residual CNN (about 7.8k multiply-accumulates per pixel) trained on simulated blur and noise. On 38 held-out simulated crops it beat the Java pipeline by 1.6 to 3.8 dB in four of five scenarios (and by 0.2 dB in the heaviest one). On real phone frames its output was almost identical to the input, because real sensor noise differs from the simulation. It was therefore left out of the app. The fix would be training on real frames from the phone; see "Next steps".

Files: `common.py` (data split, degradation, network), `train.py` (arguments: C L STEPS out), `probe.py`, `mk_eval.py`, `eval.py`, `JavaPipe.java`, `train16b.log`, and the weights `net16b.pt`. The training images (BSD100, Set14, Urban100 and others) come from the public SelfExSR repository and are not included.

## Layout

```
Brassbox.apk          ready-to-install build, version 4.0 (versionCode 7)
app/
  AndroidManifest.xml
  build.sh            builds and signs the APK
  src/com/adi/brassbox/
    CameraActivity.java   viewfinder, capture, pipeline
    Exposure.java         shutter / ISO planner
    YuvFrame.java         frame container
    SuperRes.java         sub-pixel alignment and merge
    Stacker.java          HDR fusion and basic merging
    Denoise.java          noise measurement and non-local means
    Deblur.java           blur measurement and Richardson-Lucy
    Finish.java           tone, colour, local contrast
    MainActivity.java     antique-look page
  assets/index.html       antique looks
  test/                   desktop tests with simulated ground truth
research/                 neural network experiment (Python)
```

## Build

Needs a JDK plus `aapt`, `apksigner`, `zipalign`, `dalvik-exchange` and the Android 23 platform jar (the paths are at the top of `build.sh`).

```
cd app
sh build.sh      # writes app/Brassbox.apk
```

## Run the tests

The tests are plain Java programs that run on a desktop and score each stage against known ground truth.

```
cd app
mkdir -p /tmp/bb && javac -d /tmp/bb src/com/adi/brassbox/Denoise.java src/com/adi/brassbox/Finish.java test/DenoiseTest.java
java -cp /tmp/bb DenoiseTest
```

The other tests (`DeblurTest`, `StackerTest`, `SuperResTest`, `ExposureTest`, `YuvTest`, `TimingTest`, `FinishTest`) are built the same way with the source files they import. `YuvTest` needs `test/shadow`, a small desktop stand-in for `android.media.Image`. `FinishTest` expects an image path as an argument.

## Known limits

- A shot takes minutes on this phone. Time was deliberately traded for cleaner images.
- No raw capture (the phone does not offer it) and no gyroscope, so shake is judged with the accelerometer.
- Zoom is basic and was not a focus.
- Deblurring assumes one blur width for the whole image. Directional motion blur is not modelled.
- Tested on one phone.

## Next steps

- A "Save training data" capture mode (small crops of the 8 frames, about 4 MB per shot) to train the network on real noise, then port inference to pure Java and measure time and quality.
- A matched-scene comparison against the stock camera and other apps, with a blind side-by-side.
- Speed: skip merging on bright, clean scenes and cut iterations when blur is small.
- CI that runs the desktop tests.
