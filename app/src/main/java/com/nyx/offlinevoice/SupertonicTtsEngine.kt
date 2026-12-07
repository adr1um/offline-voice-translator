package com.nyx.offlinevoice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import org.json.JSONObject
import java.io.File

/** Multilingual offline Supertonic 3. One sentence is generated and played at a time. */
class SupertonicTtsEngine {
    private var tts: OfflineTts? = null
    @Volatile private var activeTrack: AudioTrack? = null
    private var modelBytes: Long = 0L

    fun load(context: Context, onProgress: (String) -> Unit = {}): Long {
        tts?.let { return 0L }
        val manifest = JSONObject(
            context.assets.open("supertonic-manifest.json")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
        )
        val files = manifest.getJSONArray("files")
        val directory = modelDirectory(context)
        if (!directory.exists() && !directory.mkdirs()) error("Cannot create Supertonic directory")

        var total = 0L
        for (i in 0 until files.length()) {
            val item = files.getJSONObject(i)
            val name = item.getString("name")
            require(name.matches(Regex("^[A-Za-z0-9._-]+$"))) { "Invalid Supertonic filename" }
            val destination = File(directory, name)
            val sha = item.getString("sha256")
            val size = item.optLong("sizeBytes", -1L)
            if (destination.isFile && size >= 0L && destination.length() == size &&
                sha256(destination).equals(sha, ignoreCase = true)
            ) {
                total += destination.length()
                continue
            }
            destination.delete()
            onProgress("Проверка и загрузка голоса: $name")
            ModelDownloader.downloadAndVerify(item.getString("url"), destination, sha) { downloaded, length ->
                val suffix = if (length > 0L) " (${downloaded / 1_048_576} / ${length / 1_048_576} MiB)" else ""
                onProgress("Загрузка $name$suffix")
            }
            if (size >= 0L && destination.length() != size) {
                destination.delete()
                error("Unexpected Supertonic file size for $name")
            }
            total += destination.length()
        }

        fun path(name: String) = File(directory, name).absolutePath
        val model = OfflineTtsModelConfig(
            supertonic = OfflineTtsSupertonicModelConfig(
                durationPredictor = path("duration_predictor.int8.onnx"),
                textEncoder = path("text_encoder.int8.onnx"),
                vectorEstimator = path("vector_estimator.int8.onnx"),
                vocoder = path("vocoder.int8.onnx"),
                ttsJson = path("tts.json"),
                unicodeIndexer = path("unicode_indexer.bin"),
                voiceStyle = path("voice.bin"),
            ),
            numThreads = 2,
            debug = false,
            provider = "cpu",
        )
        val config = OfflineTtsConfig(
            model = model,
            maxNumSentences = 1,
            silenceScale = 0.2f,
        )
        val start = SystemClock.elapsedRealtime()
        val next = OfflineTts(config = config)
        tts = next
        modelBytes = total
        onProgress("Supertonic 3 готов")
        return SystemClock.elapsedRealtime() - start
    }

    fun isLoaded(): Boolean = tts != null
    fun modelBytes(): Long = modelBytes
    fun modelDirectory(context: Context): File = File(context.filesDir, "models/supertonic-3")
    fun modelDiskBytes(context: Context): Long {
        val directory = modelDirectory(context)
        return if (directory.exists()) directory.walkTopDown().filter { it.isFile }.sumOf { it.length() } else 0L
    }

    fun speak(
        text: String,
        language: String,
        onProgress: (String) -> Unit = {},
    ): Long {
        require(language in setOf("ru", "en", "es")) { "Unsupported Supertonic language: $language" }
        val engine = tts ?: error("Supertonic voice model is not loaded")
        require(text.isNotBlank()) { "Text is empty" }
        val start = SystemClock.elapsedRealtime()
        val sentences = splitSentences(text)
        for ((index, sentence) in sentences.withIndex()) {
            onProgress("Синтез фразы ${index + 1}/${sentences.size} ($language)")
            val generated = engine.generateWithConfig(
                sentence,
                GenerationConfig(
                    sid = 0,
                    speed = 1.0f,
                    numSteps = 5,
                    extra = mapOf("lang" to language),
                )
            )
            playAudio(generated.samples, generated.sampleRate)
        }
        return SystemClock.elapsedRealtime() - start
    }

    fun stop() {
        try {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.stop()
        } catch (_: Exception) {
        }
    }

    private fun splitSentences(text: String): List<String> {
        val raw = text.trim().split(Regex("(?<=[.!?。！？])\\s+")).filter { it.isNotBlank() }
        val result = ArrayList<String>()
        for (sentence in raw) {
            if (sentence.length <= 180) {
                result += sentence
            } else {
                val words = sentence.split(Regex("\\s+"))
                var current = StringBuilder()
                for (word in words) {
                    if (current.isNotEmpty() && current.length + word.length + 1 > 170) {
                        result += current.toString()
                        current = StringBuilder()
                    }
                    if (current.isNotEmpty()) current.append(' ')
                    current.append(word)
                }
                if (current.isNotEmpty()) result += current.toString()
            }
        }
        return result.ifEmpty { listOf(text.trim()) }
    }

    private fun playAudio(samples: FloatArray, sampleRate: Int) {
        require(samples.isNotEmpty()) { "Supertonic generated empty audio" }
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        require(minBuffer > 0) { "AudioTrack is not supported at $sampleRate Hz" }
        val track = AudioTrack(
            AudioManager.STREAM_MUSIC,
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuffer, sampleRate / 2 * 2),
            AudioTrack.MODE_STREAM,
        )
        activeTrack = track
        try {
            require(track.state == AudioTrack.STATE_INITIALIZED) { "Cannot initialize AudioTrack" }
            val pcm = ShortArray(samples.size) {
                (samples[it].coerceIn(-1.0f, 1.0f) * 32767.0f).toInt().toShort()
            }
            track.play()
            var offset = 0
            while (offset < pcm.size) {
                val count = minOf(8192, pcm.size - offset)
                val written = track.write(pcm, offset, count, AudioTrack.WRITE_BLOCKING)
                if (written < 0) error("AudioTrack.write failed: $written")
                if (written == 0) continue
                offset += written
            }
            val deadline = SystemClock.elapsedRealtime() + (pcm.size * 1000L / sampleRate) + 2_000L
            while (track.playbackHeadPosition < pcm.size && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(15L)
                if (Thread.currentThread().isInterrupted) break
            }
        } finally {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            } catch (_: Exception) {
            }
            track.release()
            activeTrack = null
        }
    }

    fun close() {
        stop()
        tts?.release()
        tts = null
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
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
