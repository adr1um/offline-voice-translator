package com.nyx.offlinevoice

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** English streaming Zipformer (BPE) for local speech recognition. */
class EnglishAsrEngine {
    @Volatile private var recognizer: OnlineRecognizer? = null
    private var modelBytes: Long = 0L

    fun load(
        context: Context,
        onProgress: (String) -> Unit = {},
        onStage: (String) -> Unit = {},
    ): AsrLoadResult {
        onStage("en_asr_manifest_read")
        val manifest = JSONObject(
            context.assets.open("en-asr-manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        )
        val modelDir = modelDirectory(context)
        if (!modelDir.exists() && !modelDir.mkdirs()) {
            error("Cannot create English ASR model directory")
        }

        var totalBytes = 0L
        val files = manifest.getJSONArray("files")
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("name")
            require(name.matches(Regex("^[A-Za-z0-9._-]+$"))) {
                "Invalid English model filename: $name"
            }
            val destination = File(modelDir, name)
            val expectedSha = item.getString("sha256")
            val expectedSize = item.optLong("sizeBytes", -1L)

            if (destination.isFile && expectedSize >= 0L &&
                destination.length() == expectedSize &&
                sha256(destination).equals(expectedSha, ignoreCase = true)
            ) {
                totalBytes += destination.length()
                onProgress("Проверен локальный файл: $name")
                continue
            }
            destination.delete()
            onStage("en_asr_downloading_$name")
            onProgress("Загрузка английской модели: $name")
            ModelDownloader.downloadAndVerify(
                item.getString("url"),
                destination,
                expectedSha
            ) { downloaded, total ->
                val suffix = if (total > 0L) {
                    " (${downloaded / 1_048_576} / ${total / 1_048_576} MiB)"
                } else {
                    " (${downloaded / 1_048_576} MiB)"
                }
                onProgress("Загрузка $name$suffix")
            }
            if (expectedSize >= 0L && destination.length() != expectedSize) {
                destination.delete()
                error("Unexpected English model file size for $name")
            }
            totalBytes += destination.length()
        }

        val encoder = File(modelDir, "encoder.int8.onnx")
        val decoder = File(modelDir, "decoder.int8.onnx")
        val joiner = File(modelDir, "joiner.int8.onnx")
        val tokens = File(modelDir, "tokens.txt")
        val bpe = File(modelDir, "bpe.model")
        require(listOf(encoder, decoder, joiner, tokens, bpe).all { it.isFile && it.length() > 0L }) {
            "The English ASR model is incomplete"
        }

        onStage("en_asr_model_files_verified")
        onProgress("Файлы проверены; создание English Zipformer...")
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
                numThreads = 2,
                debug = false,
                provider = "cpu",
                modelingUnit = "bpe",
                bpeVocab = bpe.absolutePath,
            ),
            enableEndpoint = false,
            decodingMethod = "greedy_search",
        )
        onStage("en_asr_native_recognizer_create_started")
        val nextRecognizer = OnlineRecognizer(config = config)
        onStage("en_asr_native_recognizer_create_completed")
        recognizer?.release()
        recognizer = nextRecognizer
        modelBytes = totalBytes
        val elapsed = SystemClock.elapsedRealtime() - start
        onProgress("English Zipformer загружен")
        return AsrLoadResult(elapsed, totalBytes, modelDir.absolutePath)
    }

    fun transcribe(
        pcm: ShortArray,
        sampleRate: Int = 16_000,
        chunkSamples: Int = 5_120,
    ): AsrResult {
        val active = recognizer ?: error("English ASR model is not loaded")
        require(sampleRate == 16_000) { "This model requires 16 kHz audio" }
        require(pcm.isNotEmpty()) { "No audio samples were captured" }
        val floats = FloatArray(pcm.size) { pcm[it] / 32768.0f }
        val stream = active.createStream()
        val start = SystemClock.elapsedRealtime()
        try {
            var offset = 0
            while (offset < floats.size) {
                val end = minOf(offset + chunkSamples, floats.size)
                stream.acceptWaveform(floats.copyOfRange(offset, end), sampleRate)
                while (active.isReady(stream)) active.decode(stream)
                offset = end
            }
            stream.inputFinished()
            while (active.isReady(stream)) active.decode(stream)
            val result = active.getResult(stream)
            val elapsed = SystemClock.elapsedRealtime() - start
            val audioMs = pcm.size * 1000L / sampleRate
            return AsrResult(
                text = result.text.trim(),
                audioMs = audioMs,
                inferenceMs = elapsed,
                rtf = if (audioMs > 0L) elapsed.toDouble() / audioMs else 0.0,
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
    fun modelDirectory(context: Context): File = File(context.filesDir, "models/en-us-zipformer")
    fun modelDiskBytes(context: Context): Long {
        val directory = modelDirectory(context)
        return if (directory.exists()) directory.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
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
