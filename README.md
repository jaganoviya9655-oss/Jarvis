# Jarvis

A voice assistant for Android that wakes on **"Hey Jarvis"** and runs alongside Google's Gemini.

- Wake word: [openWakeWord](https://github.com/dscripka/openWakeWord) (`hey_jarvis`), on-device via ONNX Runtime. The pre-trained models are licensed CC BY-NC-SA 4.0 (non-commercial).
- Understanding: Gemini API function calling (bring your own free key from https://aistudio.google.com/apikey), with a small offline rule-based fallback.
- Actions: open apps, call contacts, media play/pause/next, play on YouTube Music/YouTube/Spotify, Google Maps navigation, web search and live answers, alarms/timers, volume, flashlight, settings, text drafts.

## Install
Download `app-debug.apk` from the [latest release](../../releases/latest), then open Jarvis and:
1. Paste your Gemini API key and save.
2. Grant permissions, allow display over other apps, and allow unrestricted battery use.
3. Tap **Start Jarvis** and say "Hey Jarvis".

Android only lets a microphone service start while the app is open, so after a reboot open Jarvis and tap Start.

## Build
Requires JDK 17+ and the Android SDK (API 36): `./gradlew assembleDebug`
