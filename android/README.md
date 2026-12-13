# Photo Pocket Guide for Android

The same page as the web app (`../index.html`, bundled so it works with no signal), plus a
**Send to camera** button on each Settings tile. It sets ISO, aperture, shutter speed and white
balance on a Nikon D7100 through the WU-1a Wi-Fi adaptor, using PTP/IP (port 15740).

- `PtpIpClient.java`: the camera protocol (pure Java).
- `CameraSettings.java`: picks the nearest value the camera offers and sets it; respects the mode dial.
- `MainActivity.java`: WebView plus the `PPGCamera` bridge the page calls.
- `tools/fake_camera.py`: a fake camera on localhost for testing the protocol code on a PC.

GitHub Actions builds the APK on every push and attaches it to a release.

Signing uses the shared `debug.keystore` so each build installs over the last. To use a private key,
add `PPG_KEYSTORE_B64` (base64 keystore, alias `ppg`) and `PPG_KEYSTORE_PASSWORD` as repository secrets.
