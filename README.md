# LG Magic Remote — Native Android App

A standalone Kotlin + Jetpack Compose Android app that turns your phone into an **LG Magic Remote** over local Wi-Fi—with **no laptop or intermediate server required**.

## Features
- **Direct TV Connection**: Connects straight from your phone to `ws://<TV_IP>:3000` or `wss://<TV_IP>:3001` (handling the TV's self-signed TLS certificate automatically).
- **SSDP Auto-Scan**: Discovers LG webOS TVs on your Wi-Fi network with one tap.
- **Persistent Pairing**: Saves your TV's `client-key` locally in `SharedPreferences` after you accept the prompt on the TV once.
- **Air Mouse Touchpad & Phone Gyroscope**: Drag on the touchpad or enable **Gyro** to move the TV pointer using your phone's gyroscope sensor.
- **5-Way D-Pad, Volume, Channels, Number Pad, Color Keys, App Launcher & Keyboard**: Full remote control plus **Wake-on-LAN** to turn the TV on from standby.

## Option 1: Build APK in the Cloud (GitHub Actions, No Android Studio Needed)
1. Unzip this folder and push all files (including `.github/workflows/build-apk.yml`) to a new GitHub repository (`main` or `master` branch).
2. Open the **Actions** tab in your GitHub repository and wait ~2 minutes for **Build Android APK** to finish.
3. Download **`lg-magic-remote-apk`** from the **Artifacts** section at the bottom of the workflow run, unzip it on your Android phone, and tap `app-debug.apk` to install.

> The build uses the committed **Gradle wrapper (8.7)** and JDK 17. Don't build with a system-wide Gradle 9.x - the Android Gradle Plugin (8.5.2) doesn't support it.

## Option 2: Build Locally
Command line (needs JDK 17 and the Android SDK with platform 34): `./gradlew assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`

Or with Android Studio:
1. Unzip the folder and open it in **Android Studio** (Jellyfish / Koala or newer).
2. Let Gradle sync, then click **Build → Build Bundle(s) / APK(s) → Build APK(s)** (or **Run ▶** with USB Debugging enabled).
3. On your LG TV, ensure **LG Connect Apps** is enabled (Settings → Network), then tap **Scan** and **Pair** in the app.

## Troubleshooting
- **Pairing prompt never appears**: make sure the phone and TV are on the same Wi-Fi and **LG Connect Apps** is on. If you declined once, tap **Pair** again.
- **Wake button does nothing**: enable *Wake on LAN / Mobile TV On* in the TV's network settings and enter the TV's Wi-Fi/Ethernet MAC.
