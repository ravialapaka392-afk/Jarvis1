# Jarvis for Android

Jarvis is a small Kotlin Android app that listens for **Hey Jarvis** with the
openWakeWord ONNX models. After activation it speaks **చెప్పండి రవి**, listens
for an app name in Telugu or English, and opens a matching installed app.

## Run it

Open this repository in Android Studio and run the `app` configuration, or
install `app/build/outputs/apk/debug/app-debug.apk`. Tap **Turn ON** and grant
microphone and notification permissions. Jarvis runs as a restartable
microphone foreground service and keeps an ongoing notification with a
**Turn OFF** action, including after the app is swiped from recents. The app
screen shows microphone state, the latest wake-word score, and the latest error.

Grant **Overlay permission** in Jarvis to display its listening panel over the
current app after “Hey Jarvis” is heard. The **Battery permission** button opens
Android’s battery-optimization exemption prompt; allow it if the phone’s power
management otherwise stops background listening. Android and device vendors
may still restrict microphone foreground services or battery usage.

Speech recognition uses the Android speech-recognition service on the device.
Android 14 and newer are asked to detect Telugu and English automatically; older
versions request Telugu recognition. The Telugu response requires a Telugu
text-to-speech voice installed in Android settings.

Android may block an app from opening another app while Jarvis is in the
background. When that happens, Jarvis leaves a notification; tap it to open the
recognized app. If Jarvis is visible, the app opens immediately.

## WhatsApp messages

On the Jarvis screen, tap **Turn ON** and grant Contacts permission. Tap
**Enable WhatsApp send access**, then select **Jarvis WhatsApp Send** under
**Settings → Accessibility → Installed apps** and turn it on. Android displays
a sensitive-accessibility warning; review it and enable the service only if you
want this feature.

Say **“send message to <name> <text>”** or
**“<name> కి <text> అని మెసేజ్ పంపు”** after the wake prompt. If multiple phone
contacts match, tap the Jarvis notification and choose the intended recipient.
Jarvis reads the contact and message aloud and listens for **“yes”** or
**“పంపు”**. Only after that explicit confirmation does it enable the Send tap.
Tap the Jarvis notification within two minutes to open the WhatsApp `wa.me`
chat; the accessibility service taps Send only when WhatsApp shows the exact
confirmed text in its message field. If WhatsApp does not expose a matching
field or Send button, Jarvis does not tap and reports an error.

The Accessibility service can inspect WhatsApp's visible screen while enabled.
Disable it in Android Accessibility settings whenever you do not need message
sending. Message links are created on-device and use URL-encoded text.

## Download a debug APK

The **Build debug APK** GitHub Actions workflow runs for pushes to `main`, pull
requests, and manual dispatches. Download the `Jarvis-debug-apk` artifact from
the completed workflow run.

The workflow also compares the Kotlin ONNX pipeline against openWakeWord 0.5.1
using a 16 kHz mono “Hey Jarvis” test WAV before building the APK.
While listening, the app screen and optional overlay show RMS mic volume, the
latest wake-word score, and the highest score observed since listening started.

## Models

The required openWakeWord v0.5.1 ONNX assets are bundled in
`app/src/main/assets/models/`. Attribution and license details are included
there. The ONNX Runtime Android dependency is declared in `app/build.gradle.kts`.
