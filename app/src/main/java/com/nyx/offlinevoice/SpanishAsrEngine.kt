package com.nyx.offlinevoice

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.json.JSONObject
import java.io.File
import java.util.Locale
import android.os.SystemClock

data class AsrLoadResult(
    val modelLoadMs: Long,
    val modelBytes: Long,
    val modelDirectory: String,
)

data class AsrResult(
    val text: String,
    val audioMs: Long,
    val inferenceMs: Long,
    val rtf: Double,
)

class SpanishAsrEngine {
    @Volatile private var recognizer: OnlineRecognizer? = null
    private var modelBytes: Long = 0

    fun load(
        context: Context,
        onProgress: (String) -> Unit = {},
        onStage: (String) -> Unit = {}
    ): AsrLoadResult {
        onStage("asr_manifest_read")
        val manifestText = context.assets.open("model-manifest.json")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        val manifest = JSONObject(manifestText)
        val modelId = manifest.optString("modelId", "zipformer-30m-es-rioplatense")
        val files = manifest.getJSONArray("files")
        val modelDir = File(context.filesDir, "models/es-ar-rioplatense")
        if (!modelDir.exists() && !modelDir.mkdirs()) {
            error("Cannot create model directory")
        }

        onStage("asr_model_files_check")
        var totalBytes = 0L
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("name")
            require(name.matches(Regex("^[A-Za-z0-9._-]+$"))) {
                "Invalid model filename: $name"
            }
            val url = item.getString("url")
            val sha = item.getString("sha256")
            val size = item.optLong("sizeBytes", -1L)
            val destination = File(modelDir, name)

            if (destination.isFile && size >= 0 && destination.length() == size) {
                if (sha256(destination).equals(sha, ignoreCase = true)) {
                    totalBytes += destination.length()
                    onProgress("Проверен локальный файл: $name")
                    continue
                }
                destination.delete()
            }

            onStage("asr_downloading_$name")
            onProgress("Загрузка $name...")
            ModelDownloader.downloadAndVerify(url, destination, sha) { downloaded, total ->
                val suffix = if (total > 0) {
                    " (${downloaded / 1_048_576} / ${total / 1_048_576} MiB)"
                } else {
                    " (${downloaded / 1_048_576} MiB)"
                }
                onProgress("Загрузка $name$suffix")
            }
            if (size >= 0 && destination.length() != size) {
                destination.delete()
                error("Unexpected model file size for $name")
            }
            totalBytes += destination.length()
        }

        val encoder = File(modelDir, "encoder.int8.onnx")
        val decoder = File(modelDir, "decoder.int8.onnx")
        val joiner = File(modelDir, "joiner.int8.onnx")
        val tokens = File(modelDir, "tokens.txt")
        require(listOf(encoder, decoder, joiner, tokens).all { it.isFile && it.length() > 0 }) {
            "The downloaded ASR model is incomplete"
        }

        onStage("asr_model_files_verified")
        onProgress("Файлы модели проверены; создание sherpa-onnx recognizer...")
        val start = SystemClock.elapsedRealtime()
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    joiner = joiner.absolutePath,
                ),
                tokens = tokens.absolutePath,
                numThreads = 4,
                debug = false,
                provider = "cpu",
                // Let sherpa inspect the ONNX metadata and select zipformer/zipformer2.
                // This matches the model card's from_transducer example.
            ),
            enableEndpoint = false,
            decodingMethod = "greedy_search",
        )

        onStage("native_recognizer_create_started")
        val nextRecognizer = OnlineRecognizer(config = config)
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
        chunkSamples: Int = 5_120
    ): AsrResult {
        val activeRecognizer = recognizer ?: error("ASR model is not loaded")
        require(sampleRate == 16_000) { "This model requires 16 kHz audio" }
        require(pcm.isNotEmpty()) { "No audio samples were captured" }

        val floats = FloatArray(pcm.size) { pcm[it] / 32768.0f }
        val stream = activeRecognizer.createStream()
        val start = SystemClock.elapsedRealtime()
        try {
            var offset = 0
            while (offset < floats.size) {
                val end = minOf(offset + chunkSamples, floats.size)
                stream.acceptWaveform(floats.copyOfRange(offset, end), sampleRate)
                while (activeRecognizer.isReady(stream)) {
                    activeRecognizer.decode(stream)
                }
                offset = end
            }

            stream.inputFinished()
            while (activeRecognizer.isReady(stream)) {
                activeRecognizer.decode(stream)
            }

            val result = activeRecognizer.getResult(stream)
            val elapsed = SystemClock.elapsedRealtime() - start
            val audioMs = (pcm.size * 1000L) / sampleRate
            val rtf = if (audioMs > 0) elapsed.toDouble() / audioMs.toDouble() else 0.0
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

    /**
     * A live ASR stream. Feed microphone frames as they arrive and call finish()
     * after VAD detects the end of the utterance.
     */
    fun createStreamingSession(): StreamingSession {
        val active = recognizer ?: error("ASR model is not loaded")
        return StreamingSession(active, active.createStream())
    }

    class StreamingSession internal constructor(
        private val recognizer: OnlineRecognizer,
        private val stream: OnlineStream,
    ) : AutoCloseable {
        private var finished = false

        fun accept(samples: FloatArray, sampleRate: Int = 16_000): String {
            check(!finished) { "ASR stream is already finished" }
            if (samples.isEmpty()) return recognizer.getResult(stream).text.trim()
            require(sampleRate == 16_000) { "This model requires 16 kHz audio" }
            stream.acceptWaveform(samples, sampleRate)
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        }

        fun finish(sampleRate: Int = 16_000): String {
            if (!finished) {
                // Small tail padding gives the streaming model right context for the last word.
                stream.acceptWaveform(FloatArray(sampleRate / 5), sampleRate)
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                stream.inputFinished()
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                finished = true
            }
            return recognizer.getResult(stream).text.trim()
        }

        override fun close() {
            stream.release()
            finished = true
        }
    }

    fun isLoaded(): Boolean = recognizer != null

    fun loadedModelBytes(): Long = modelBytes

    fun modelDirectory(context: Context): File =
        File(context.filesDir, "models/es-ar-rioplatense")

    fun modelDiskBytes(context: Context): Long {
        val directory = modelDirectory(context)
        if (!directory.exists()) return 0L
        return directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun close() {
        recognizer?.release()
        recognizer = null
        modelBytes = 0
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
