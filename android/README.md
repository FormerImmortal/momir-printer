# Momir BIXOLON Android prototype

This is a separate native Android prototype for testing Bluetooth Classic printing to a paired BIXOLON receipt printer. It does not change the existing Momir web app or TT-TPrint BLE implementation.

## Current prototype

- Lists Bluetooth devices already paired in Android Settings.
- Connects using the standard Bluetooth Serial Port Profile (SPP) UUID.
- Sends a small ESC/POS-compatible test receipt.
- Shows connection and printing errors on screen.

## Build

Requires JDK 17 and Gradle 8.9:

```sh
gradle assembleDebug
```

The debug APK is created at `app/build/outputs/apk/debug/app-debug.apk`.

A GitHub Actions workflow builds this project on pushes to the BIXOLON development branch and uploads the debug APK as an artifact.

## Device test

1. Pair the BIXOLON printer in Android Settings first.
2. Install the debug APK on the Android tablet.
3. Open Momir BIXOLON Test and grant the Bluetooth permission.
4. Select the paired printer and tap **Connect to printer**.
5. Once connected, tap **Print test receipt**.

The first prototype uses Android's standard RFCOMM SPP connection. If this printer's Bluetooth firmware exposes a different service UUID or requires a vendor-specific connection method, the app will report the connection error and we can adapt the transport before integrating Momir's card UI.
