# Nyx Translator

Offline-first, on-device speech translation for Android, initially targeting the Xiaomi POCO M5 (Helio G99).

## Current milestone: 0.2.0 — Rioplatense ASR probe

The app includes:

- Android/device/RAM/PSS/thermal diagnostics, including `/proc/meminfo`.
- Local 16 kHz mono microphone capture.
- System TTS baseline, restricted to installed offline Spanish voices.
- CPU microbenchmark (not an inference benchmark).
- sherpa-onnx 2.0.3 Android runtime.
- Download and SHA-256 verification of the Rioplatense Zipformer INT8 model.
- Local Spanish transcription benchmark with inference time and RTF.
- No microphone audio is uploaded.

The first model download is approximately 37 MB. After the files are downloaded and verified, transcription runs offline.

## Build

GitHub Actions downloads the pinned sherpa-onnx Android AAR, verifies its SHA-256, downloads the pinned model files from Hugging Face to calculate their SHA-256, embeds the manifest into the APK, and builds an ARM64 debug APK.

Open **Actions → Android APK → latest successful run** or **Releases** to download the APK. The APK is signed with a persistent debug key stored in GitHub Actions Cache so subsequent builds can update the installed app without uninstalling it.

## ASR model

- Model: `surus-ai/zipformer-30m-es-rioplatense-streaming`
- Revision pinned in CI: `6a6d7bf`
- Quantization: INT8
- Audio: 16 kHz, mono, 80-dimensional features
- License: Apache-2.0
- Runtime: sherpa-onnx 2.0.3

The model card reports 5.67% WER on its Rioplatense held-out set for the INT8 ONNX model. Its published RTF and latency were measured on a 24-core server CPU, not on the POCO M5. The app therefore measures the real device rather than assuming those figures transfer.

## Architecture decisions

- Kotlin + Android SDK; no local Android Studio is required.
- The APK targets `arm64-v8a`.
- sherpa-onnx provides the speech runtime; no second ONNX Runtime is bundled.
- The ASR model is downloaded on demand and stored under app-private storage.
- Model downloads use HTTPS and SHA-256 verification.
- Model weights are not bundled inside the APK.
- No audio leaves the device.

## Next milestones

1. Measure ASR load time, RTF, PSS, thermal state and recognition quality on the POCO M5.
2. Add Argentine Piper TTS and test end-to-end Spanish audio.
3. Add RU+EN speech recognition.
4. Integrate MarianMT with tokenizer and offline translation.
5. Build the two-direction conversation UI and optimize memory/latency.

## Privacy

Microphone audio is captured and processed locally. Audio samples are discarded after inference and are not uploaded. Model files are downloaded from Hugging Face during setup; after setup, ASR works without internet.

## License

Project code has no license selected yet. Third-party runtime and model licenses are documented separately. sherpa-onnx is distributed under its upstream license; the selected ASR model is Apache-2.0.
