package com.nyx.offlinevoice

import android.content.Context
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import org.json.JSONObject
import java.io.File

/** Silero VAD wrapper. The caller feeds 16 kHz mono FloatArray blocks. */
class VadEngine {
    private var detector: Vad? = null

    fun load(
        context: Context,
        onProgress: (String) -> Unit = {},
    ): Long {
        detector?.let { return 0L }
        val manifest = JSONObject(
            context.assets.open("vad-manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        )
        val files = manifest.getJSONArray("files")
        val directory = modelDirectory(context)
        if (!directory.exists() && !directory.mkdirs()) error("Cannot create VAD directory")

        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("name")
            require(name == "silero_vad.onnx") { "Unexpected VAD filename" }
            val destination = File(directory, name)
            val sha = item.getString("sha256")
            val size = item.optLong("sizeBytes", -1L)
            if (destination.isFile && size >= 0L && destination.length() == size) {
                val actual = sha256(destination)
                if (actual.equals(sha, ignoreCase = true)) {
                    onProgress("Silero VAD уже загружен")
                    continue
                }
                destination.delete()
            }
            onProgress("Загрузка Silero VAD...")
            ModelDownloader.downloadAndVerify(item.getString("url"), destination, sha)
            if (size >= 0L && destination.length() != size) {
                destination.delete()
                error("Unexpected VAD model size")
            }
        }

        val model = File(directory, "silero_vad.onnx")
        require(model.isFile && model.length() > 0L) { "Silero VAD file is missing" }
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = model.absolutePath,
                threshold = 0.45f,
                minSilenceDuration = 0.65f,
                minSpeechDuration = 0.25f,
                windowSize = 512,
                maxSpeechDuration = 15.0f,
            ),
            sampleRate = 16_000,
            numThreads = 1,
            provider = "cpu",
            debug = false,
        )
        val start = android.os.SystemClock.elapsedRealtime()
        detector = Vad(config = config)
        onProgress("Silero VAD готов")
        return android.os.SystemClock.elapsedRealtime() - start
    }

    fun get(): Vad = detector ?: error("Silero VAD is not loaded")
    fun isLoaded(): Boolean = detector != null
    fun close() {
        detector?.release()
        detector = null
    }

    fun modelDirectory(context: Context): File = File(context.filesDir, "models/silero-vad")
    fun modelDiskBytes(context: Context): Long {
        val directory = modelDirectory(context)
        return if (directory.exists()) directory.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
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
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
