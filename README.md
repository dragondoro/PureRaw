# PureRAW 0.4.0

PureRAW is an independent Android Camera2 camera application focused on saving the highest JPEG and RAW resolutions advertised by the selected camera. Version 0.4.0 adds ARCore-backed spatial focus anchoring on compatible camera configurations while retaining the v0.3 maximum-resolution capture and physical-lens features.

## What changed in 0.4.0

- Adds optional ARCore Shared Camera integration for tracked 3D focus anchors on supported 1x logical-camera configurations.
- Keeps Camera2 responsible for autofocus and exposure metering; the projected anchor retargets supported AF/AE regions as the device moves.
- Adds ARCore installation handling and explicit screen-only fallback states for unsupported lenses/zoom, unavailable tracking, and misses.
- Preserves the v0.3 Camera2 capability discovery, maximum-resolution JPEG/RAW capture, synchronized DNG metadata, and physical lens selection.
- Requires Android 10 or later; ARCore world tracking is available only on devices/configurations supported by Google Play Services for AR.

## Camera capabilities carried forward from 0.3.0

- Discovers rear-facing logical and standalone cameras, plus physical camera IDs exposed by logical multi-camera devices.
- Reads each discovered sensor's JPEG and RAW_SENSOR output sizes and selects the largest advertised size for the active camera.
- Shows the selected JPEG and RAW dimensions in the camera interface; sensors without RAW support are identified as JPEG-only.
- Requests JPEG quality 100 and writes the camera-produced image buffers without resizing or app-side filters.
- Pairs RAW frames with the matching capture result and uses that camera's characteristics and metadata when creating DNG files.
- Captures RAW and JPEG in one session when the camera supports that output combination. If not, it falls back to JPEG rather than presenting a non-working capture session.
- Adds supported 0.6x, 1x, 2x, 3x, and 5x choices. Where Camera2 exposes a matching physical camera, PureRAW routes preview and capture outputs to that physical camera. Other choices use the advertised camera zoom range or a sensor crop and are not represented as optical lenses.
- Tapping the preview applies Camera2 autofocus and auto-exposure metering regions at the mapped sensor location. On supported 1x logical-camera configurations, ARCore Shared Camera hit-tests a plane or oriented feature point and projects a 3D focus anchor as the phone moves.
- Clearly falls back to a screen-fixed focus marker when ARCore is unavailable, the selected sensor/zoom cannot share a calibrated camera feed, tracking is lost, or no reliable hit is found.
- Closes camera sessions and readers during lens changes and activity backgrounding, and guards capture against overlapping requests.
- Saves paired files to `DCIM/PureRAW` through MediaStore.

## Build

The GitHub Actions workflow builds a debug APK on pushes, pull requests, or manual dispatch. It uses Java 17, Gradle 8.9, Android SDK Platform 35, and Build Tools 35.0.0. Download the `PureRAW-debug-apk` artifact from the completed workflow.

The debug APK is intended for local installation and is not a Play Store-signed release. `versionName` is `0.4.0`.

## Camera and image-quality notes

Camera2 only reports capabilities exposed by the device's camera HAL. A physical lens or RAW format is omitted when it is not advertised. The camera HAL may still perform sensor processing; using Camera2 does not disable Samsung firmware, ISP, or Android camera-pipeline processing.

Whether a particular RAW/JPEG/preview stream combination is supported depends on the active camera, selected resolutions, and device firmware. When the simultaneous combination is rejected, the app keeps JPEG preview and capture available and reports the limitation. The app does not claim that every sensor supports RAW or that digital zoom is an optical focal length.

The app requires camera permission. Captures are saved using scoped MediaStore access; no broad storage permission is requested.

## Spatial focus limitations

World anchoring requires an installed, supported ARCore service and a camera configuration whose ID matches the selected logical 1x camera. Physical-lens routes and non-1x zoom deliberately use the clearly labeled screen-only fallback: their feed geometry can differ from ARCore's calibrated camera, so projecting a world anchor there would be misleading. A lens change or camera restart clears the anchor. Tracking pauses retain the last projection, while a stopped/lost anchor changes to the screen-only state. Camera2 AF/AE metering always remains responsible for actual focus and exposure; ARCore does not replace camera metering.

## Verification status

The source repository does not include instrumentation tests or an emulator configuration. A physical Galaxy S25 Ultra was not connected during this work, so S25 Ultra shared-camera stream combinations, spatial tracking stability, lens mapping, DNG compatibility, and image quality still require on-device verification. ARCore session creation and runtime behavior are not validated by source inspection alone.
