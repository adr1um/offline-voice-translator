package com.nyx.offlinevoice

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentification
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationWhisperConfig
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** Offline language identification for Russian, Spanish and English using Whisper-tiny. */
class SpokenLanguageIdentifierEngine {
    @Volatile private var recognizer: SpokenLanguageIdentification? = null
    private var modelBytes: Long = 0L

    fun load(
        context: Context,
        onProgress: (String) -> Unit = {},
        onStage: (String) -> Unit = {},
    ): AsrLoadResult {
        onStage("language_id_manifest_read")
        val manifest = JSONObject(
            context.assets.open("language-id-manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        )
        val modelDir = modelDirectory(context)
        if (!modelDir.exists() && !modelDir.mkdirs()) {
            error("Cannot create language identification model directory")
        }

        var totalBytes = 0L
        val files = manifest.getJSONArray("files")
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("name")
            require(name.matches(Regex("^[A-Za-z0-9._-]+$"))) {
                "Invalid language ID model filename: $name"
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
            onStage("language_id_downloading_$name")
            onProgress("Загрузка модели автоопределения языка: $name")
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
                error("Unexpected language identification model size for $name")
            }
            totalBytes += destination.length()
        }

        val encoder = File(modelDir, "tiny-encoder.int8.onnx")
        val decoder = File(modelDir, "tiny-decoder.int8.onnx")
        require(encoder.isFile && encoder.length() > 0L && decoder.isFile && decoder.length() > 0L) {
            "The Whisper-tiny language identification model is incomplete"
        }

        onStage("language_id_recognizer_create_started")
        val started = SystemClock.elapsedRealtime()
        val config = SpokenLanguageIdentificationConfig(
            whisper = SpokenLanguageIdentificationWhisperConfig(
                encoder = encoder.absolutePath,
                decoder = decoder.absolutePath,
            ),
            numThreads = 1,
            debug = false,
            provider = "cpu",
        )
        val next = SpokenLanguageIdentification(config = config)
        onStage("language_id_recognizer_create_completed")
        recognizer?.release()
        recognizer = next
        modelBytes = totalBytes
        val elapsed = SystemClock.elapsedRealtime() - started
        onProgress("Автоопределение языка готово")
        return AsrLoadResult(elapsed, totalBytes, modelDir.absolutePath)
    }

    fun identify(pcm: ShortArray, sampleRate: Int = 16_000): String {
        val active = recognizer ?: error("Language identification model is not loaded")
        require(sampleRate == 16_000) { "Language identification requires 16 kHz audio" }
        require(pcm.size >= sampleRate / 2) { "Not enough speech for language identification" }
        // The first few seconds are sufficient and avoid wasting time on long recordings.
        val count = minOf(pcm.size, sampleRate * 5)
        val floats = FloatArray(count) { pcm[it] / 32768.0f }
        val stream = active.createStream()
        try {
            stream.acceptWaveform(floats, sampleRate)
            return active.compute(stream).trim().lowercase(Locale.ROOT)
        } finally {
            stream.release()
        }
    }

    fun isLoaded(): Boolean = recognizer != null
    fun modelDirectory(context: Context): File =
        File(context.filesDir, "models/whisper-tiny-language-id")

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
