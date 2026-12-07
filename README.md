# Nyx Translator

Офлайн-first голосовой переводчик для Android. Основная целевая платформа: Xiaomi POCO M5 / Helio G99, ARM64.

## Текущая версия: 0.5.0

- Два направления: русский → испанский и аргентинский испанский → русский.
- Голосовой ввод на обоих языках: запись 5 секунд, локальное распознавание, перевод и озвучивание.
- Аргентинский ASR: streaming Zipformer INT8, специально обученный на Rioplatense Spanish.
- Русский ASR: Offline Zipformer INT8 через sherpa-onnx.
- Перевод текста: ML Kit on-device, модели языков скачиваются по запросу.
- Системный TTS выбирает установленный офлайн-голос целевого языка. Точный es-AR не гарантирован; Piper Daniela пока в планах.
- Управление моделями раздельное: русская ASR, испанская ASR и языковые пакеты перевода можно удалять независимо.
- Записанное аудио не отправляется в сеть.

## Модели

### Аргентинский ASR

- Model: `surus-ai/zipformer-30m-es-rioplatense-streaming`
- Revision: `6a6d7bf`
- Quantization: INT8
- Approximate download: 37 MB
- Language: Rioplatense Spanish (`es-AR`)
- Runtime: sherpa-onnx 2.0.3 OnlineRecognizer

### Русский ASR

- Model: `csukuangfj/sherpa-onnx-zipformer-ru-int8-2025-04-20`
- Revision pinned in CI: `641de8d`
- Files: INT8 encoder and joiner, FP32 decoder, tokens
- Approximate download: 74 MB
- Language: Russian (`ru-RU`)
- Runtime: sherpa-onnx 2.0.3 OfflineRecognizer
- Upstream source: `alphacep/vosk-model-ru`, whose model card lists Apache-2.0.

Both ASR models are downloaded on demand into app-private storage. CI downloads the model files to calculate their SHA-256 values and embeds only a small manifest into the APK. Model weights are not bundled inside the APK.

### Translation

ML Kit downloads language packs on first use. Once prepared, translation runs on-device. Russian and Spanish packs can be deleted from the app's storage/diagnostics panel.

Current limitation: ML Kit may translate non-English language pairs through English as an intermediate language. This is a functional baseline, not the final translation-quality target. Direct RU↔ES Marian/OPUS models remain a future improvement.

## Voice workflow

The microphone button records a fixed five-second phrase. The selected ASR model transcribes locally. The resulting text is placed into the source field, translated, and passed to the local system TTS.

Only one native ASR recognizer is kept loaded at a time to reduce peak memory. Switching direction may require reloading the other model from app-private files; it does not require downloading it again.

The current capture is fixed-length and does not yet use VAD or continuous turn detection. The user should speak after the status changes to the recording prompt.

## Build

GitHub Actions:

1. Installs JDK 17, Gradle 8.13 and Android SDK 36.
2. Downloads and SHA-256 verifies sherpa-onnx 2.0.3.
3. Downloads the pinned Spanish and Russian ASR files and generates SHA-256 manifests.
4. Builds an ARM64 debug APK.
5. Uploads the APK as an Actions artifact and publishes a prerelease.

Open **Actions → Android APK → latest successful run** or **Releases** to download the APK. A persistent debug keystore is cached in GitHub Actions so subsequent APKs can update the installed app without uninstalling it.

## Architecture and privacy

- Kotlin + Android SDK; no local Android Studio installation is required.
- APK target ABI: `arm64-v8a`.
- sherpa-onnx provides both ASR runtimes; no separate ONNX Runtime is bundled.
- Model files are stored in app-private storage and verified with SHA-256 before use.
- Translation language packs are managed by ML Kit / Google Play services.
- Microphone audio and recognized text are processed locally by the ASR and translation steps. No audio is uploaded.
- Internet is required for first-time model and translation-pack downloads; after setup, the ASR and translation pipeline can run offline.

## Roadmap

1. Add offline Argentine Spanish TTS with Piper `es_AR-daniela`.
2. Add Piper Russian TTS and voice selection.
3. Replace ML Kit English-pivot translation with direct RU↔ES Marian/OPUS models and compare quality.
4. Replace fixed five-second capture with speech endpoint detection and a continuous conversation flow.
5. Improve phrase editing, history and one-tap replay.

## Third-party components

- sherpa-onnx 2.0.3: upstream license.
- Spanish ASR model: Apache-2.0.
- Russian ASR source model: Apache-2.0 according to the upstream Vosk model card.
- ML Kit Translate: Google ML Kit SDK and downloaded language packs.

The application source code does not yet declare a project-wide license.
