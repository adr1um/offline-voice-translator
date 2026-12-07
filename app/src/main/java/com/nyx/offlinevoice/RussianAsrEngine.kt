package com.nyx.offlinevoice

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Local Russian speech recognition using sherpa-onnx OfflineRecognizer.
 * The model is downloaded on demand and kept in app-private storage.
 */
class RussianAsrEngine {
    private var recognizer: OfflineRecognizer? = null
    private var modelBytes: Long = 0L

    fun load(
        context: Context,
        onProgress: (String) -> Unit = {},
        onStage: (String) -> Unit = {},
    ): AsrLoadResult {
        onStage("asr_manifest_read")
        val manifestText = context.assets.open("ru-asr-manifest.json")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        val manifest = JSONObject(manifestText)
        val modelId = manifest.optString("modelId", "sherpa-onnx-zipformer-ru-int8")
        val files = manifest.getJSONArray("files")
        val modelDir = modelDirectory(context)
        if (!modelDir.exists() && !modelDir.mkdirs()) {
            error("Cannot create Russian ASR model directory")
        }

        onStage("asr_model_files_check")
        var totalBytes = 0L
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("name")
            require(name.matches(Regex("^[A-Za-z0-9._-]+$"))) {
                "Invalid Russian model filename: $name"
            }
            val url = item.getString("url")
            val sha = item.getString("sha256")
            val size = item.optLong("sizeBytes", -1L)
            val destination = File(modelDir, name)

            if (destination.isFile && size >= 0L && destination.length() == size) {
                if (sha256(destination).equals(sha, ignoreCase = true)) {
                    totalBytes += destination.length()
                    onProgress("Проверен локальный файл: $name")
                    continue
                }
                destination.delete()
            }

            onStage("asr_downloading_$name")
            onProgress("Загрузка русской модели: $name")
            ModelDownloader.downloadAndVerify(url, destination, sha) { downloaded, total ->
                val progress = if (total > 0L) {
                    " (" + (downloaded / 1_048_576) + " / " +
                        (total / 1_048_576) + " MiB)"
                } else {
                    " (" + (downloaded / 1_048_576) + " MiB)"
                }
                onProgress("Загрузка $name$progress")
            }
            if (size >= 0L && destination.length() != size) {
                destination.delete()
                error("Unexpected Russian model file size for $name")
            }
            totalBytes += destination.length()
        }

        val encoder = File(modelDir, "encoder.int8.onnx")
        val decoder = File(modelDir, "decoder.onnx")
        val joiner = File(modelDir, "joiner.int8.onnx")
        val tokens = File(modelDir, "tokens.txt")
        require(listOf(encoder, decoder, joiner, tokens).all { it.isFile && it.length() > 0L }) {
            "The downloaded Russian ASR model is incomplete"
        }

        onStage("asr_model_files_verified")
        onProgress("Файлы проверены; создание OfflineRecognizer...")
        val start = SystemClock.elapsedRealtime()
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath,
                ),
                tokens = tokens.absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu",
                modelType = "transducer",
                modelingUnit = "cjkchar",
            ),
            decodingMethod = "greedy_search",
        )

        onStage("native_recognizer_create_started")
        val nextRecognizer = OfflineRecognizer(config = config)
        onStage("native_recognizer_create_completed")
        recognizer?.release()
        recognizer = nextRecognizer
        modelBytes = totalBytes
        val elapsed = SystemClock.elapsedRealtime() - start

        onProgress("$modelId загружена и готова")
        return AsrLoadResult(elapsed, totalBytes, modelDir.absolutePath)
    }

    fun transcribe(
        pcm: ShortArray,
        sampleRate: Int = 16_000,
    ): AsrResult {
        val activeRecognizer = recognizer ?: error("Russian ASR model is not loaded")
        require(sampleRate == 16_000) { "This model requires 16 kHz audio" }
        require(pcm.isNotEmpty()) { "No audio samples were captured" }

        val floats = FloatArray(pcm.size) { pcm[it] / 32768.0f }
        val stream = activeRecognizer.createStream()
        val start = SystemClock.elapsedRealtime()
        try {
            stream.acceptWaveform(floats, sampleRate)
            activeRecognizer.decode(stream)
            val result = activeRecognizer.getResult(stream)
            val elapsed = SystemClock.elapsedRealtime() - start
            val audioMs = (pcm.size * 1000L) / sampleRate
            val rtf = if (audioMs > 0L) elapsed.toDouble() / audioMs.toDouble() else 0.0
            return AsrResult(
                text = result.text.trim(),
                audioMs = audioMs,
                inferenceMs = elapsed,
                rtf = rtf,
            )
        } finally {
            stream.release()
        }
    }

    fun isLoaded(): Boolean = recognizer != null

    fun loadedModelBytes(): Long = modelBytes

    fun modelDirectory(context: Context): File =
        File(context.filesDir, "models/ru-ru-zipformer")

    fun modelDiskBytes(context: Context): Long {
        val directory = modelDirectory(context)
        if (!directory.exists()) return 0L
        return directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun close() {
        recognizer?.release()
        recognizer = null
        modelBytes = 0L
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }
}
