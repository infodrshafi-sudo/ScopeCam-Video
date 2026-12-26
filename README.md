# ScopeCam Video

A minimal Android USB camera viewer based on the uploaded ScopeCam 1.0 source project. The existing camera support and controls are retained, with only two on-screen capture actions added: screenshot and silent video recording.

## Retained functionality

- Standard USB UVC cameras, including borescopes, endoscopes and webcams.
- Geek Szitman Supercamera devices (`0329:2022` and `2ce3:3828`).
- USB camera attach detection and permission handling.
- Live camera preview.
- Automatic selection of the largest available MJPEG preview mode by default.
- Manual UVC resolution/format selection.
- Fullscreen preview and orientation lock/unlock.
- Existing physical camera shutter button support.
- Existing photo saving behaviour.

## Added capture actions

- **Screenshot:** saves a JPEG image to `Pictures/ScopeCam`.
- **Video:** tap the red record control to start and tap the stop control to finish. Saves a silent MP4 video to `Movies/ScopeCam`.
- **Calibration:** tap the calibration button below Record to open the dedicated calibration screen (the main screen shows only Capture, Record, and Calibration). Inside Calibration you can adjust rotation across `0°–360°` using the slider, exact angle input, or `-90°` / `-1°` / `+1°` / `+90°` quick buttons, toggle **Flip H** / **Flip V**, reset to `0°`, and **Save** or **Cancel**. Saved calibration persists across app launches and applies to live preview, photos, and videos for both UVC and Supercamera devices.

Video recording does not request microphone permission and does not include an audio track. UVC preview uses `TextureView` transforms so any arbitrary `0°–360°` angle and flip renders smoothly without clipping. The proprietary Supercamera JPEG stream (and calibrated UVC video) is encoded to H.264/MP4 by the app.

## Build an APK using GitHub (no Android Studio required)

1. Create a new empty repository on GitHub.
2. Extract this ZIP file on your phone or computer.
3. Upload the **contents** of this folder to the root of your GitHub repository. The `.github/workflows/build.yml` file must remain in that exact location.
4. Open the repository on GitHub and select **Actions**.
5. Open **Build Android APK**. If GitHub asks, enable Actions for the repository.
6. Wait for the workflow to finish successfully.
7. Open the completed workflow run and scroll to **Artifacts**.
8. Download **ScopeCam-APK** and extract it. Install the included APK on your Android phone.

The workflow runs the unit tests and builds a debug APK on every push, pull request, or manual workflow run. The debug APK is signed automatically for installation.

## Build locally

With JDK 17 and Android SDK 36 installed:

```sh
./gradlew testDebugUnitTest assembleDebug
```

The APK is generated at:

```text
build/outputs/apk/debug/scope-camera-debug.apk
```

## Technical details

- Kotlin / native Android Activity.
- Android Gradle Plugin 9.5.1.
- Gradle 9.9.0.
- Compile SDK 36; minimum SDK 30.
- UVC camera support: `com.herohan:UVCAndroid:1.0.13`.
- No internet permission, accounts, analytics or tracking.

## Important testing note

The APK must be tested with the actual USB camera and Android phone. USB camera firmware, supported frame sizes, encoder capabilities and USB OTG power behaviour vary by device. The Supercamera MP4 encoder is included for the JPEG-frame camera protocol; confirm playback and sustained recording on the target phone before relying on it for clinical or other critical use.

## License and attribution

This project retains the original Apache-2.0 license and notices. See [LICENSE](LICENSE) and [NOTICE](NOTICE). UVCAndroid is separately licensed under Apache-2.0: https://github.com/shiyinghan/UVCAndroid.


## App icon

The launcher icon uses the supplied laryngoscope artwork.
