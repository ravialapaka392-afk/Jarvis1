# Jarvis for Android

Jarvis is a small Kotlin Android app that listens for **Hey Jarvis** with the
openWakeWord ONNX models. After activation it speaks **చెప్పండి రవి**, listens
for an app name in Telugu or English, and opens a matching installed app.

## Run it

Open this repository in Android Studio and run the `app` configuration, or
install `app/build/outputs/apk/debug/app-debug.apk`. Tap **Turn ON** and grant
microphone and notification permissions. Jarvis runs as a microphone foreground
service and keeps an ongoing notification with a **Turn OFF** action.

Speech recognition uses the Android speech-recognition service on the device.
Android 14 and newer are asked to detect Telugu and English automatically; older
versions request Telugu recognition. The Telugu response requires a Telugu
text-to-speech voice installed in Android settings.

Android may block an app from opening another app while Jarvis is in the
background. When that happens, Jarvis leaves a notification; tap it to open the
recognized app. If Jarvis is visible, the app opens immediately.

## Download a debug APK

The **Build debug APK** GitHub Actions workflow runs for pushes to `main`, pull
requests, and manual dispatches. Download the `Jarvis-debug-apk` artifact from
the completed workflow run.

## Models

The required openWakeWord v0.5.1 ONNX assets are bundled in
`app/src/main/assets/models/`. Attribution and license details are included
there. The ONNX Runtime Android dependency is declared in `app/build.gradle.kts`.
