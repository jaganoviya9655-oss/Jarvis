# Jarvis

A voice assistant for Android that wakes on **"Hey Jarvis"** and runs alongside Google's Gemini.

- **Wake word:** [openWakeWord](https://github.com/dscripka/openWakeWord) (`hey_jarvis`), on-device via ONNX Runtime. The pre-trained models are licensed CC BY-NC-SA 4.0 (non-commercial).
- **Understanding, fully on-device (no API key):** instant rules for common phrases, then a small local LLM ([LiteRT-LM](https://github.com/google-ai-edge/LiteRT-LM)) that maps what you say to a phone action. Pick *Qwen2.5 1.5B* (best, 1.5 GB) or *Qwen3 0.6B* (0.6 GB) in the app; the model is downloaded once from Hugging Face.
- **Optional Gemini key:** only used for live facts (weather, news, scores) and as a fallback. Without a key those questions open a Google search instead.
- **Actions:** open apps, call contacts, media play/pause/next, play on YouTube Music/YouTube/Spotify, Google Maps navigation, web search, alarms/timers, volume, flashlight, settings, text drafts, battery/time.

## Install
Download `app-debug.apk` from the [latest release](../../releases/latest), then open Jarvis and:
1. Pick a model and tap **Download model** (Wi-Fi recommended).
2. Grant permissions, allow display over other apps, and allow unrestricted battery use.
3. Tap **Start Jarvis** and say "Hey Jarvis".

Android only lets a microphone service start while the app is open, so after a reboot open Jarvis and tap Start.

## Build
Requires JDK 17+ and the Android SDK (API 36): `./gradlew assembleDebug`
