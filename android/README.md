# openclips for Android

A small Android app that replaces the discontinued Google Clips app for the
things that still matter: pair with the camera, see what it captured, and
keep or delete photos. No cloud, no account.

It is a Kotlin port of the openclips protocol (`openclips/pb.py`,
`framing.py`, `crypto.py`, `proto.py`, `camera.py`). The unit tests check it
byte for byte against vectors generated from the Python package.

## What it does

- **Photos on camera:** a grid of every moment on the camera, newest first.
  Tap to select, hold to view full size. **Save to phone** writes to
  `Pictures/Google Clips` through MediaStore, so the photos show up in the
  gallery and Google Photos. **Delete** removes moments from the camera
  (`DELETE_MOMENTS`) after a confirmation. Photos already saved are badged.
- **Save all new photos:** one tap, like `openclips sync`.
- **Check camera:** state, lens, battery and charging.
- **Pair camera:** scans for a camera in its setup window (after a 15 s
  pinhole reset) and pairs, like `openclips pair`.

If the lens is still on, the app asks you to turn it off, then completes the
session before listing, just like the documented capture lifecycle.

## How it maps to the protocol

| Piece | Android |
|---|---|
| BLE | `BluetoothGatt`, MTU 512, single Write Requests, indications on the CCCD. The GATT cache is refreshed on connect; Android, like Windows, keeps a stale table after a factory reset. |
| Crypto | Bouncy Castle (`bcprov-jdk18on`) for the P-256 point maths and AES-EAX with a 12-byte tag; HMAC-SHA256 from the platform. |
| SoftAP | `WifiNetworkSpecifier`: Android shows a one-tap "Connect to Clips…?" prompt, the network is bound to the app only, and the phone's normal Wi-Fi comes back when the request is released. |
| HTTP | `POST /fetch_moment` over `Network.openConnection()`. The camera's photos (full resolution, about 15 MB) are cached in the app so Save works without the camera. |

Heartbeats run on their own thread while the SoftAP is open, as
`docs/PROTOCOL.md` requires.

## Build

Requirements: JDK 17 (Android Studio's bundled JBR works) and the Android
SDK with platform 36.

```
cd android
./gradlew :app:testDebugUnitTest      # protocol tests against openclips vectors
./gradlew :app:assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Android 13 (API 33) or newer. Validated on a Pixel 10 running Android 17.

To regenerate the test vectors after a protocol change, run
`python tools/gen_vectors.py app/src/test/resources/vectors.json` with
openclips installed.

## Reusing a pairing from the CLI

A camera paired with `openclips pair` does not need another reset. With a
debug build, copy the CLI's pairing into the app's private storage; the app
imports it on the next launch and deletes the file:

```
adb shell run-as org.openclips.app mkdir -p files
adb shell "run-as org.openclips.app sh -c 'cat > files/pairing.json'" < ~/.config/openclips/pairings.json
```

The pairing key is a device credential: anyone holding it within BLE range
can control the camera. The app keeps it in its private storage, with
backups off.

## Status and limits

- Alpha. It has been tested against one camera (BLE name `GC-2021`; firmware
  build not read): connect, status, complete, list, SoftAP join, full download
  to the gallery, browsing, and delete. Pairing from the app shares its code
  with the tested CLI path but has not been run live yet.
- Photos only. The grid loads full-resolution JPEGs because
  `RESOLUTION_THUMB` is unreliable (see the roadmap).
- One camera per phone.
- No release build or Play Store listing. Install the debug APK.
