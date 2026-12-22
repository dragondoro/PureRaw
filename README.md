# PureRAW — GitHub-ready Android Camera2 prototype

PureRAW is an independent Android camera app prototype. This repository includes a GitHub Actions workflow that builds a debug APK in the cloud.

## Build the APK in GitHub (no local Android Studio required)

1. Sign in to GitHub and create a **new empty repository** (for example, `PureRAW`).
2. Upload the contents of this folder to the repository's root. Make sure `.github/workflows/android-apk.yml` is included. You can upload the extracted files through GitHub's web interface, or push them with Git.
3. Open the repository's **Actions** tab.
4. Select **Build PureRAW APK**. If it has not started automatically after your first push, choose **Run workflow**.
5. Wait for the workflow to finish successfully.
6. Open that workflow run and scroll to **Artifacts**.
7. Download **PureRAW-debug-apk** and extract it. The installable file is `app-debug.apk`.
8. Transfer the APK to your Galaxy S25 Ultra and install it. Android may ask you to allow installation from the app you used to open the APK.

The workflow installs Java 17, Gradle 8.9, Android SDK Platform 35 and Build Tools 35.0.0 in GitHub's hosted runner. A Gradle wrapper is not required for this workflow because it invokes the installed Gradle directly.

## What the current prototype does

- Opens the first rear-facing camera exposed through Android Camera2.
- Adds 0.6x, 1x, 3x and 5x zoom/lens buttons when the camera HAL advertises those zoom ratios.
- Applies the selected zoom to both the live preview and still capture; on Samsung logical multi-camera hardware, the HAL may switch physical lenses automatically.
- Captures JPEG at the highest advertised JPEG resolution.
- Captures DNG when the selected camera advertises `RAW_SENSOR`.
- Saves output in `DCIM/PureRAW`.
- Uses an independent Camera2 capture path rather than Samsung Camera.

## Important limitations

This app does **not** disable Samsung's system-wide image processing. It does not remove ISP, sensor, firmware, or Android camera HAL processing. It avoids the Samsung Camera app's own camera pipeline and saves RAW when the selected camera exposes it.

This is an early prototype, not a fully tested S25 Ultra camera replacement. It currently uses the first rear-facing logical camera and requests lens/zoom changes through the Camera2 zoom-ratio API. Whether a button maps to a dedicated physical lens depends on what Samsung exposes through the camera HAL. Manual exposure UI, video, and a full gallery are not yet included. Samsung may expose different capabilities by camera ID and firmware. Test on the actual device.

## Technical details

- Kotlin
- Android Camera2 API
- Min SDK 29 (Android 10)
- Target / compile SDK 35
- Debug APK is unsigned for Play Store distribution; Android can install it for local testing.
