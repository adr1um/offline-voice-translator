# Nyx Translator

Offline-first, on-device speech translation for Android, initially targeting the Xiaomi POCO M5 (Helio G99, 4 GB RAM).

## Current milestone: 0.1.0 benchmark shell

This first APK is a device probe, not yet a speech translator. It checks:

- Android/device/ABI information and app memory (PSS).
- Microphone capture at 16 kHz mono PCM and input level.
- The phone's installed Android TTS engine and its available Spanish (Argentina) voice.
- A small repeatable CPU microbenchmark.
- Diagnostic report export.

The system TTS test is only a baseline. It is **not** the project's final Piper/Supertonic neural TTS. ASR and ONNX Runtime are deliberately not reported as working until the selected native runtime and model are integrated and tested.

## Build

GitHub Actions builds an ARM64 debug APK on pushes to `main` and on manual dispatch. The workflow also uploads the APK as a workflow artifact and creates a prerelease containing the APK.

Open **Actions → Android APK → latest successful run** or **Releases** to download it. Install the APK on the POCO M5 and grant microphone permission when prompted.

## Architecture decisions

- Kotlin + Android SDK; no local Android Studio is required.
- Initial UI uses platform Android views to keep the first build dependency-light.
- The first diagnostic build targets `arm64-v8a`.
- Model weights are not bundled in the APK.
- Model downloads must use HTTPS and SHA-256 verification.
- sherpa-onnx / ONNX Runtime is intentionally not added until its Android native-library version is pinned, so we do not accidentally package two incompatible `libonnxruntime.so` copies.

## Next milestones

1. Verify this APK on the POCO M5 and capture the diagnostics report.
2. Pin and integrate one sherpa-onnx Android distribution; test VAD and ASR with a tiny model.
3. Integrate a translation runtime and tokenizer.
4. Add model manifests, Hugging Face downloads, checksums, and offline model storage.
5. Tune memory, thermal behavior, and end-to-end latency on-device.

## Privacy

The benchmark does not upload microphone audio. Audio is captured locally for the duration of the microphone test and discarded after calculating local input statistics. The report contains device/build/runtime information and test metrics; review it before sharing.

## License

No project license has been selected yet. Third-party model and runtime licenses will be documented separately before redistributing model packages.