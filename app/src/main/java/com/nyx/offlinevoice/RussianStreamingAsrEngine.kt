package com.nyx.offlinevoice

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** Lightweight streaming Russian Zipformer (Vosk-derived, BPE INT8). */
class RussianStreamingAsrEngine {
    @Volatile private var recognizer: OnlineRecognizer? = null
    private var modelBytes: Long = 0L

    fun load(
        context: Context,
        onProgress: (String) -> Unit = {},
        onStage: (String) -> Unit = {},
    ): AsrLoadResult {
        onStage("ru_stream_manifest_read")
        val manifest = JSONObject(
            context.assets.open("ru-stream-asr-manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        )
        val modelDir = modelDirectory(context)
        if (!modelDir.exists() && !modelDir.mkdirs()) {
            error("Cannot create Russian streaming ASR directory")
        }

        var totalBytes = 0L
        val files = manifest.getJSONArray("files")
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("name")
            require(name.matches(Regex("^[A-Za-z0-9._-]+$"))) {
                "Invalid Russian streaming model filename: $name"
            }
            val destination = File(modelDir, name)
            val size = item.optLong("sizeBytes", -1L)
            val sha = item.getString("sha256")
            if (destination.isFile && size >= 0L && destination.length() == size &&
                sha256(destination).equals(sha, ignoreCase = true)
            ) {
                totalBytes += destination.length()
                onProgress("Проверен локальный файл: $name")
                continue
            }
            destination.delete()
            onStage("ru_stream_downloading_$name")
            onProgress("Загрузка русской потоковой модели: $name")
            ModelDownloader.downloadAndVerify(item.getString("url"), destination, sha) { downloaded, total ->
                val suffix = if (total > 0L) {
                    " (${downloaded / 1_048_576} / ${total / 1_048_576} MiB)"
                } else {
                    " (${downloaded / 1_048_576} MiB)"
                }
                onProgress("Загрузка $name$suffix")
            }
            if (size >= 0L && destination.length() != size) {
                destination.delete()
                error("Unexpected Russian streaming model size for $name")
            }
            totalBytes += destination.length()
        }

        val encoder = File(modelDir, "encoder.int8.onnx")
        val decoder = File(modelDir, "decoder.int8.onnx")
        val joiner = File(modelDir, "joiner.int8.onnx")
        val tokens = File(modelDir, "tokens.txt")
        val bpe = File(modelDir, "bpe.model")
        require(listOf(encoder, decoder, joiner, tokens, bpe).all { it.isFile && it.length() > 0L }) {
            "The Russian streaming ASR model is incomplete"
        }

        onStage("ru_stream_recognizer_create_started")
        val started = SystemClock.elapsedRealtime()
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
        val next = OnlineRecognizer(config = config)
        onStage("ru_stream_recognizer_create_completed")
        recognizer?.release()
        recognizer = next
        modelBytes = totalBytes
        val elapsed = SystemClock.elapsedRealtime() - started
        onProgress("Русская потоковая модель готова")
        return AsrLoadResult(elapsed, totalBytes, modelDir.absolutePath)
    }

    fun createStreamingSession(): StreamingSession {
        val active = recognizer ?: error("Russian streaming ASR model is not loaded")
        return StreamingSession(active, active.createStream())
    }

    fun transcribe(pcm: ShortArray, sampleRate: Int = 16_000): AsrResult {
        require(pcm.isNotEmpty()) { "No audio samples were captured" }
        val started = SystemClock.elapsedRealtime()
        val session = createStreamingSession()
        val chunkSize = 5_120
        try {
            var offset = 0
            while (offset < pcm.size) {
                val end = minOf(offset + chunkSize, pcm.size)
                val floats = FloatArray(end - offset) { pcm[offset + it] / 32768.0f }
                session.accept(floats, sampleRate)
                offset = end
            }
            val text = session.finish()
            val elapsed = SystemClock.elapsedRealtime() - started
            val audioMs = pcm.size * 1000L / sampleRate
            return AsrResult(
                text = text,
                audioMs = audioMs,
                inferenceMs = elapsed,
                rtf = if (audioMs > 0L) elapsed.toDouble() / audioMs else 0.0,
            )
        } finally {
            session.close()
        }
    }

    class StreamingSession internal constructor(
        private val recognizer: OnlineRecognizer,
        private val stream: OnlineStream,
    ) : AutoCloseable {
        private var finished = false

        fun accept(samples: FloatArray, sampleRate: Int = 16_000): String {
            check(!finished) { "Russian ASR stream is already finished" }
            if (samples.isEmpty()) return recognizer.getResult(stream).text.trim()
            require(sampleRate == 16_000) { "This model requires 16 kHz audio" }
            stream.acceptWaveform(samples, sampleRate)
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        }

        fun finish(sampleRate: Int = 16_000): String {
            if (!finished) {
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
    fun modelDirectory(context: Context): File =
        File(context.filesDir, "models/ru-streaming-zipformer-vosk-int8")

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
