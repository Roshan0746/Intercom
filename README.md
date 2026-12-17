# Intercom v2.0

Pro-grade local Wi-Fi Hotspot Intercom app built for Rider & Pillion helmet earbuds (zero internet required).

## Key Features
- **Native C++ JNI AI Voice Isolation**: Automatically compiles **Xiph RNNoise** neural voice isolator in GitHub Actions (with a built-in native C++ STFT Spectral Wiener fallback for 100% build reliability).
- **5-Stage Helmet Voice DSP**:
  1. Snug-Helmet Mic Gain (`0.5x – 3.0x`)
  2. 4th-Order Wind Rumble High-Pass (`180 Hz – 400 Hz`) + Hiss Low-Pass (`3.6 kHz`)
  3. Neural RNNoise / Spectral Wiener Voice Isolation (`0% – 100%`)
  4. Helmet Vocal Presence Clarity EQ (`2.2 kHz` boost + `360 Hz` mud cut)
  5. Horn & Wind Gust Soft-Knee Compressor / Limiter + Adaptive VOX Gate
- **TEST MY VOICE (Helmet Check)**: Test your helmet earbuds solo with a 0.5s loopback monitor and live A/B **AI ON vs RAW MIC** toggle.
- **3 One-Tap Riding Presets**: City (Visor Closed), Open Visor (Wind Cut), Heavy Traffic (Horn Shield).
- **Anti-Kill Background Armor**: `START_STICKY` Foreground Service, Partial WakeLock, Low-Latency Wi-Fi Lock, `onTaskRemoved` self-revive, Battery Unrestricted helper, and explicit **KILL APP** notification button.
