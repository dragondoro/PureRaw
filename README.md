# PureRAW 0.3.0

PureRAW is an independent Android Camera2 camera application focused on saving the highest JPEG and RAW resolutions advertised by the selected camera. This release adds camera and lens capability discovery, full-resolution capture, synchronized RAW/JPEG saving, and a clearer distinction between optical lenses and zoom.

## What changed in 0.3.0

- Discovers rear-facing logical and standalone cameras, plus physical camera IDs exposed by logical multi-camera devices.
- Reads each discovered sensor's JPEG and RAW_SENSOR output sizes and selects the largest advertised size for the active camera.
- Shows the selected JPEG and RAW dimensions in the camera interface; sensors without RAW support are identified as JPEG-only.
- Requests JPEG quality 100 and writes the camera-produced image buffers without resizing or app-side filters.
- Pairs RAW frames with the matching capture result and uses that camera's characteristics and metadata when creating DNG files.
- Captures RAW and JPEG in one session when the camera supports that output combination. If not, it falls back to JPEG rather than presenting a non-working capture session.
- Adds supported 0.6x, 1x, 2x, 3x, and 5x choices. Where Camera2 exposes a matching physical camera, PureRAW routes preview and capture outputs to that physical camera. Other choices use the advertised camera zoom range or a sensor crop and are not represented as optical lenses.
- Closes camera sessions and readers during lens changes and activity backgrounding, and guards capture against overlapping requests.
- Saves paired files to `DCIM/PureRAW` through MediaStore.

## Build

The GitHub Actions workflow builds a debug APK on pushes, pull requests, or manual dispatch. It uses Java 17, Gradle 8.9, Android SDK Platform 35, and Build Tools 35.0.0. Download the `PureRAW-debug-apk` artifact from the completed workflow.

The debug APK is intended for local installation and is not a Play Store-signed release. `versionName` is `0.3.0`.

## Camera and image-quality notes

Camera2 only reports capabilities exposed by the device's camera HAL. A physical lens or RAW format is omitted when it is not advertised. The camera HAL may still perform sensor processing; using Camera2 does not disable Samsung firmware, ISP, or Android camera-pipeline processing.

Whether a particular RAW/JPEG/preview stream combination is supported depends on the active camera, selected resolutions, and device firmware. When the simultaneous combination is rejected, the app keeps JPEG preview and capture available and reports the limitation. The app does not claim that every sensor supports RAW or that digital zoom is an optical focal length.

The app requires camera permission. Captures are saved using scoped MediaStore access; no broad storage permission is requested.

## Verification status

The source repository does not include instrumentation tests or an emulator configuration. A physical Galaxy S25 Ultra was not connected during this work, so S25 Ultra lens mapping, stream combinations, DNG compatibility, and image quality still require on-device verification. See the release report in the change handoff for the build and automated-test results available in this environment.
