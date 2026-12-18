# TechGo Navigation for Android

This Android app wraps the live TechGo phone map in a native WebView and provides a native Bluetooth LE connection to the ESP32-S3 display. During navigation it captures the map panel, resizes it to 240×240, compresses it as JPEG, and sends the image to the ESP32 in BLE chunks. This image relay requires the native app; the browser-only install does not expose its map pixels to the ESP32. The phone needs an internet connection for the map and routing UI.

## Build and install

1. Open the `android-demo` folder in Android Studio.
2. Install Android SDK Platform 35 when Android Studio prompts for it.
3. Select **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
4. Find the APK at `app/build/outputs/apk/debug/app-debug.apk`, then transfer it to the Android phone and open it to install. Android may ask you to allow installs from that file app.

The app asks for location access for the map and navigation, and nearby-device/Bluetooth access to find the ESP32. Turn on Bluetooth, power the display, then use **Connect to TechGo display** in the app.

The repository contains the Android Studio project source. GitHub Actions builds `app-debug.apk` from the **Build TechGo Android APK** workflow; download its `techgo-navigation-debug-apk` artifact from the completed workflow run. Android Studio can also build it locally with Android SDK 35.
