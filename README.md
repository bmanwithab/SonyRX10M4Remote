# RX10 IV Remote

Android 14+ native Kotlin remote for the Sony DSC-RX10M4. This is an experimental independent client for Sony’s older Scalar Web API. Firmware support must be checked on the camera.

## First connection

1. In shooting mode open Network → Ctrl w/ Smartphone, turn it on and select Connection. Display the SSID and password on the camera.
2. Join the camera’s DIRECT network in Android Wi-Fi settings. Stay connected if Android reports no internet. Close other Sony remote apps.
3. Open RX10 IV Remote and tap **Connect RX10 IV**. Discovery requires a Sony camera service advertising RX10M4 or RX10 IV in its model or friendly name. The app uses HTTP on the camera Wi-Fi network. Use a trusted network.
4. In still mode tap the shutter. The app opens the returned JPEG automatically. Double-tap or pinch to inspect it. Tap **Save to phone** to copy the received bytes to Pictures/RX10 IV, or enable **Options → Auto-save JPEGs to phone**.
5. **Back to camera** returns to shooting. The thumbnail opens up to 24 recent temporary JPEGs. Android can reclaim cached files. Save anything important.

## Transfer and shooting notes

- Under Tools, check **JPEG transfer size** if offered. A smaller size speeds up review. Choose Original before shooting for the largest camera-supplied JPEG when supported. Saving a smaller preview does not retrieve an original. RAW and SD card browsing are not implemented.
- **Watch camera shutter events** polls while connected in the foreground. It depends on the camera publishing a new takePicture URL. It can miss rapid sequences and repeated URLs. Default off.
- The app never retries a shutter on a missing URL. Check the camera card before shooting again. If a JPEG download fails while connected, choose **Tools → Retry JPEG download**.
- Zoom, tap focus, recording, burst, bulb and exposure options depend on the current camera API list and dial mode. Select the appropriate shooting mode first. Use STOP before leaving the app. Check the camera after any connection loss.
- Interval timing is a pause after each transfer. Enable auto-save for longer sequences. Keep the app in the foreground. Leaving it cancels intervals and attempts to stop app-started recordings or exposures.
- To diagnose compatibility, record Tools → Available commands, firmware version, transfer size and any displayed error. Test still capture, review, saving, Wi-Fi loss, camera shutter events and rotation on real hardware.

## Build

Use JDK 17, Android SDK 36 and build tools 35.0.0. Run `./gradlew testDebugUnitTest assembleDebug`. The debug APK is in app/build/outputs/apk/debug. Debug signing keys vary between build machines, so separate builds may require uninstalling a previous test build. Save cached images first.

Derived from [RealMadScientist/SonyRX10M3Remote](https://github.com/RealMadScientist/SonyRX10M3Remote). See LICENSE for MIT terms.
