<img src="docs/icon.png" width="128" alt="Scope icon">

# Scope

A USB borescope viewer for Android phones, foldables and tablets.

- Opens by itself when a scope is plugged in, and uses the best resolution and frame rate the scope offers.
- Turn the picture 90° with a button or freely with two fingers. Its size always follows the angle, so it
  fits the screen by itself, and it straightens itself close to 0, 90, 180 and 270°. Turning and zooming
  never mix within one gesture.
- Fit (whole picture) or fill (no empty corners), zoom up to 10x, mirror for side-view tips. Tap the
  picture to hide the controls.
- Photos and videos show what is on the screen, at the scope's full resolution, and go to DCIM/Scope.
  The volume keys and the scope's own button take photos too.

## Supported scopes

- Anything that follows the USB video class standard (nearly all of them): MJPEG and YUY2, isochronous and bulk.
  Tested with a Klein Tools scope (0c45:64ab, 640 x 480).
- "Geek szitman supercamera" scopes made for the UseePlus and Sup-Anesok apps. Written from public protocol
  notes and not yet tested with a real one.

Many scopes, the Klein included, slow down in dim light: they expose each frame for longer, which the app can't
change. Turn the LED up or get closer for the full frame rate.

## Installing

Download the APK from the [latest release](https://github.com/htryban/scope/releases/latest) and open it on
your device. Needs Android 10 or newer, a 64-bit ARM device and USB host (OTG) support.

## Building

`tools/build-native.sh` builds the native library (works on arm64 hosts too), then `./gradlew assembleRelease`.
Tests: `tools/test-native.sh` and `./gradlew testDebugUnitTest`. A debug build shows a made-up camera with
`am start -n com.trydent.scope/.MainActivity --ez demo true`.

## Credits

Supercamera protocol facts come from the public notes of hbens/geek-szitman-supercamera (CC0),
pbkhrv/supercamera-webcam and naorunaoru/szitcam.

## License

Copyright (C) 2026 Henry Tryban

Scope is free software: you can redistribute it and/or modify it under the terms of the
[GNU General Public License, version 3](LICENSE). Anyone who shares this app or a version of it
must share its full source under the same license.

### Name and icon

The license covers the code, not the Scope name or its icon. Use them only to refer to this app or in
unmodified builds of it. If you publish a modified version, give it a different name, icon and
application ID so it isn't mistaken for this app.
