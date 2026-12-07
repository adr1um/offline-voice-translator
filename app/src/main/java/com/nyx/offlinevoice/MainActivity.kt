package com.nyx.offlinevoice

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var exactArgentineVoice = false
    private var selectedVoiceDescription = "Проверка не завершена"
    private var micResult = "Ещё не проверялся"
    private var cpuResult = "Ещё не проверялся"
    private var ttsResult = "Инициализация системного TTS..."
    private var asrLoadResult = "Модель ещё не загружена"
    private var asrRunResult = "ASR ещё не проверялся"
    private var asrLoadMs = -1L
    private var asrInferenceMs = -1L
    private var asrRtf = -1.0
    private val asrEngine = SpanishAsrEngine()

    private lateinit var reportView: TextView
    private lateinit var statusView: TextView
    private lateinit var ttsInfoView: TextView
    private lateinit var micResultView: TextView
    private lateinit var ttsResultView: TextView
    private lateinit var cpuResultView: TextView
    private lateinit var asrInfoView: TextView
    private lateinit var asrResultView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createScreen()
        initializeSystemTts()
        refreshReport()
    }

    private fun createScreen() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(11, 18, 32))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(text("NYX TRANSLATOR", 13, Color.rgb(53, 208, 186), true))
        root.addView(text("Device + ASR Benchmark 0.2.0", 25, Color.WHITE, true).apply {
            setPadding(0, dp(5), 0, dp(4))
        })
        root.addView(text(
            "Проверка POCO M5 и первый локальный распознаватель аргентинского испанского. Модель загружается один раз, затем работает без интернета.",
            14, Color.rgb(190, 202, 218), false
        ))

        statusView = panelText("Статус: приложение запущено")
        root.addView(statusView)

        section(root, "1. Устройство и память")
        reportView = panelText("")
        root.addView(reportView)
        root.addView(actionButton("Обновить показатели памяти", ::refreshReport))

        section(root, "2. Микрофон")
        root.addView(text(
            "Локальная запись PCM 16 кГц / mono. Аудио не сохраняется и не отправляется.",
            13, Color.rgb(190, 202, 218), false
        ))
        root.addView(actionButton("Проверить микрофон (2,5 сек)", ::startMicrophoneTest))
        micResultView = panelText("Результат: " + micResult)
        root.addView(micResultView)

        section(root, "3. Rioplatense ASR")
        root.addView(panelText(
            "Zipformer INT8 для аргентинского испанского, около 37 MB. Первый запуск скачивает четыре файла с Hugging Face и проверяет SHA-256. После этого распознавание работает локально."
        ))
        asrInfoView = panelText("Модель: не загружена")
        root.addView(asrInfoView)
        root.addView(actionButton("Скачать и загрузить ASR-модель", ::prepareSpanishAsr))
        root.addView(text(
            "Тестовая фраза: «Hola, ¿cómo andás? Necesito un turno para mañana». После нажатия говори около 5 секунд.",
            13, Color.rgb(190, 202, 218), false
        ))
        root.addView(actionButton("Записать 5 секунд и распознать", ::startAsrTest))
        asrResultView = panelText("Результат: " + asrRunResult)
        root.addView(asrResultView)

        section(root, "4. Синтез речи")
        ttsInfoView = panelText("Проверяем установленный Android TTS...")
        root.addView(ttsInfoView)
        root.addView(actionButton("Озвучить тестовую фразу (локальный испанский)", ::runTtsTest))
        ttsResultView = panelText("Результат: " + ttsResult)
        root.addView(ttsResultView)

        section(root, "5. CPU")
        root.addView(text(
            "Простой целочисленный microbenchmark для сравнения сборок. Это не тест скорости нейросети.",
            13, Color.rgb(190, 202, 218), false
        ))
        root.addView(actionButton("Запустить CPU-тест", ::runCpuTest))
        cpuResultView = panelText("Результат: " + cpuResult)
        root.addView(cpuResultView)

        section(root, "6. Отчёт")
        root.addView(text(
            "Скопируй отчёт после загрузки ASR-модели и выполнения распознавания. Он сравнит память до и после inference.",
            13, Color.rgb(190, 202, 218), false
        ))
        root.addView(actionButton("Скопировать отчёт", ::copyReport))
        root.addView(actionButton("Поделиться отчётом", ::shareReport))

        root.addView(text(
            "NYX • OFFLINE FIRST • NO CLOUD AUDIO",
            11, Color.rgb(105, 125, 148), true
        ).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, 0)
        })
    }

    private fun initializeSystemTts() {
        tts = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) {
                val engine = tts
                val voices = engine?.voices.orEmpty()
                val localArgentine = voices.firstOrNull {
                    it.locale.language.equals("es", true) &&
                        it.locale.country.equals("AR", true) &&
                        !it.isNetworkConnectionRequired
                }
                val localSpanish = localArgentine ?: voices.firstOrNull {
                    it.locale.language.equals("es", true) &&
                        !it.isNetworkConnectionRequired
                }
                exactArgentineVoice = localArgentine != null
                ttsReady = localSpanish != null
                if (localSpanish != null) {
                    engine?.voice = localSpanish
                    selectedVoiceDescription = localSpanish.locale.toLanguageTag() +
                        " / " + localSpanish.name +
                        " / offline=true" +
                        (if (localArgentine == null) " / fallback, not es-AR" else " / exact es-AR")
                } else {
                    selectedVoiceDescription =
                        "Офлайн-голос испанского не найден; сетевые голоса не используются"
                    ttsResult = "Нет установленного офлайн-голоса испанского"
                }
                mainHandler.post {
                    ttsInfoView.text = "Движок: " + (engine?.defaultEngine ?: "неизвестен") +
                        "\nГолос: " + selectedVoiceDescription +
                        "\nЭто системный голос телефона, не Piper Daniela."
                    refreshReport()
                }
            } else {
                ttsReady = false
                ttsResult = "Системный Android TTS не инициализировался (код " + result + ")"
                mainHandler.post {
                    ttsInfoView.text = ttsResult
                    ttsResultView.text = "Результат: " + ttsResult
                    refreshReport()
                }
            }
        }
    }

    private fun runTtsTest() {
        val engine = tts
        if (!ttsReady || engine == null) {
            setStatus("Нет установленного офлайн-голоса испанского")
            return
        }

        val utteranceId = "nyx-" + SystemClock.elapsedRealtime()
        val startedAt = SystemClock.elapsedRealtime()
        engine.setSpeechRate(0.95f)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {
                val latency = SystemClock.elapsedRealtime() - startedAt
                mainHandler.post {
                    ttsResult = "Начало воспроизведения: " + latency + " мс"
                    ttsResultView.text = "Результат: " + ttsResult
                    refreshReport()
                }
            }

            override fun onDone(id: String?) {
                mainHandler.post {
                    ttsResult = "Озвучивание завершено"
                    ttsResultView.text = "Результат: " + ttsResult
                    refreshReport()
                }
            }

            override fun onError(id: String?) {
                mainHandler.post {
                    ttsResult = "Ошибка синтеза речи"
                    ttsResultView.text = "Результат: " + ttsResult
                    refreshReport()
                }
            }
        })
        val speakResult = engine.speak(
            "Hola, ¿cómo andás? Esta es una prueba de voz local.",
            TextToSpeech.QUEUE_FLUSH,
            null,
            utteranceId
        )
        if (speakResult == TextToSpeech.ERROR) {
            ttsResult = "TTS вернул ошибку при запуске"
            ttsResultView.text = "Результат: " + ttsResult
        } else {
            ttsResult = "Команда передана системному TTS"
            ttsResultView.text = "Результат: " + ttsResult
        }
        refreshReport()
    }

    private fun prepareSpanishAsr() {
        if (asrEngine.isLoaded()) {
            setStatus("Rioplatense ASR уже загружен")
            return
        }
        setStatus("Подготовка модели Rioplatense. Первичная загрузка около 37 MB...")
        asrInfoView.text = "Модель: загрузка началась"
        worker.execute {
            try {
                val result = asrEngine.load(this) { message ->
                    mainHandler.post { asrInfoView.text = "Модель: " + message }
                }
                asrLoadMs = result.modelLoadMs
                asrLoadResult = "Загружена: " +
                    "%.1f".format(Locale.US, result.modelBytes / 1_048_576.0) +
                    " MiB; создание recognizer " + result.modelLoadMs + " мс"
                mainHandler.post {
                    asrInfoView.text = "Модель готова\n" + asrLoadResult
                    setStatus("Rioplatense ASR загружен и готов к офлайн-распознаванию")
                    refreshReport()
                }
            } catch (error: Exception) {
                asrLoadResult = "Ошибка загрузки: " +
                    (error.message ?: error.javaClass.simpleName)
                mainHandler.post {
                    asrInfoView.text = asrLoadResult
                    setStatus("Не удалось подготовить ASR-модель")
                    refreshReport()
                }
            }
        }
    }

    private fun startAsrTest() {
        if (!asrEngine.isLoaded()) {
            setStatus("Сначала скачай и загрузи ASR-модель")
            return
        }
        if (!hasMicrophonePermission()) {
            requestMicrophonePermission()
            return
        }
        setStatus("Запись 5 секунд. Говори по-аргентински...")
        worker.execute {
            try {
                val pcm = capturePcm(5_000)
                val result = asrEngine.transcribe(pcm)
                asrRunResult = buildString {
                    append("Распознано: ")
                    append(if (result.text.isBlank()) "(пустой результат)" else result.text)
                    append("\nАудио: ").append(result.audioMs).append(" мс")
                    append("\nInference: ").append(result.inferenceMs).append(" мс")
                    append("\nRTF: ").append("%.3f".format(Locale.US, result.rtf))
                }
                asrInferenceMs = result.inferenceMs
                asrRtf = result.rtf
                mainHandler.post {
                    asrResultView.text = asrRunResult
                    setStatus("Rioplatense ASR завершил локальное распознавание")
                    refreshReport()
                }
            } catch (error: Exception) {
                asrRunResult = "Ошибка ASR: " +
                    (error.message ?: error.javaClass.simpleName)
                mainHandler.post {
                    asrResultView.text = asrRunResult
                    setStatus("Тест ASR завершился ошибкой")
                    refreshReport()
                }
            }
        }
    }

    private fun capturePcm(durationMs: Int): ShortArray {
        val sampleRate = 16_000
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBytes <= 0) error("AudioRecord unsupported: $minBytes")

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minBytes, sampleRate * 2)
        )
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                error("AudioRecord failed to initialize")
            }
            val targetSamples = sampleRate * durationMs / 1000
            val output = ShortArray(targetSamples)
            recorder.startRecording()
            var offset = 0
            while (offset < targetSamples) {
                val count = recorder.read(
                    output,
                    offset,
                    targetSamples - offset,
                    AudioRecord.READ_BLOCKING
                )
                if (count < 0) error("AudioRecord.read failed: $count")
                if (count == 0) continue
                offset += count
            }
            micResult = "ASR-запись: $offset samples; ожидается $targetSamples samples"
            return output
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
        }
    }

    private fun startMicrophoneTest() {
        if (!hasMicrophonePermission()) {
            requestMicrophonePermission()
            return
        }
        setStatus("Запись 2,5 секунды. Скажи несколько слов...")
        worker.execute {
            try {
                val pcm = capturePcm(2_500)
                var sumSquares = 0.0
                var peak = 0
                for (sample in pcm) {
                    val value = sample.toInt()
                    val absolute = kotlin.math.abs(value)
                    if (absolute > peak) peak = absolute
                    sumSquares += value.toDouble() * value.toDouble()
                }
                val rms = if (pcm.isNotEmpty()) sqrt(sumSquares / pcm.size) else 0.0
                val dbfs = if (rms > 0.0) 20.0 * log10(rms / 32768.0) else -120.0
                val peakDbfs = if (peak > 0) 20.0 * log10(peak / 32768.0) else -120.0
                micResult = "Записано " + pcm.size + " samples; duration=" +
                    (pcm.size * 1000L / 16_000) + " мс; RMS=" +
                    "%.0f".format(Locale.US, rms) + "; peak=" + peak +
                    " (" + "%.1f".format(Locale.US, peakDbfs) + " dBFS); level=" +
                    "%.1f".format(Locale.US, dbfs) + " dBFS"
                mainHandler.post {
                    micResultView.text = "Результат: " + micResult
                    setStatus("Микрофон протестирован. Буфер аудио удалён.")
                    refreshReport()
                }
            } catch (error: Exception) {
                micResult = "Ошибка: " + (error.message ?: error.javaClass.simpleName)
                mainHandler.post {
                    micResultView.text = "Результат: " + micResult
                    setStatus("Тест микрофона завершился ошибкой")
                    refreshReport()
                }
            }
        }
    }

    private fun hasMicrophonePermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestMicrophonePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
        }
    }

    @Deprecated("Use Activity Result API in a future UI refactor")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                setStatus("Разрешение микрофона получено. Повтори тест.")
            } else {
                setStatus("Разрешение на микрофон не выдано")
            }
        }
    }

    private fun runCpuTest() {
        setStatus("Выполняется CPU microbenchmark...")
        worker.execute {
            val started = SystemClock.elapsedRealtimeNanos()
            var value = 0x1234ABCDL
            for (i in 0 until 3_000_000) {
                value = (value * 1_664_525L + 1_013_904_223L) and 0xFFFFFFFFL
            }
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
            cpuResult = "%.1f".format(Locale.US, elapsedMs) +
                " мс / 3 000 000 итераций; checksum=" + value
            mainHandler.post {
                cpuResultView.text = "Результат: " + cpuResult
                setStatus("CPU microbenchmark завершён")
                refreshReport()
            }
        }
    }

    private fun refreshReport() {
        if (!::reportView.isInitialized) return
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memory)
        val processMemory = Debug.MemoryInfo()
        Debug.getMemoryInfo(processMemory)
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            thermalLabel(power.currentThermalStatus)
        } else {
            "API ниже 29"
        }
        val proc = readProcMemInfo()

        val details = buildString {
            append("Устройство: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append('\n')
            append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Build: ").append(Build.DEVICE).append(" / ").append(Build.HARDWARE).append('\n')
            append("ABI: ").append(Build.SUPPORTED_ABIS.joinToString()).append('\n')
            append("CPU cores: ").append(Runtime.getRuntime().availableProcessors()).append('\n')
            append("ActivityManager RAM total: ").append(memory.totalMem / (1024 * 1024)).append(" MiB\n")
            append("ActivityManager RAM available: ").append(memory.availMem / (1024 * 1024)).append(" MiB\n")
            append("Memory class: ").append(activityManager.memoryClass).append(" MiB\n")
            append("Large memory class: ").append(activityManager.largeMemoryClass).append(" MiB\n")
            append("isLowRamDevice: ").append(activityManager.isLowRamDevice).append('\n')
            append("Proc MemTotal: ").append(proc["MemTotal"] ?: "unavailable").append('\n')
            append("Proc MemAvailable: ").append(proc["MemAvailable"] ?: "unavailable").append('\n')
            append("Proc SwapTotal: ").append(proc["SwapTotal"] ?: "unavailable").append('\n')
            append("Proc SwapFree: ").append(proc["SwapFree"] ?: "unavailable").append('\n')
            append("Low memory flag: ").append(memory.lowMemory).append('\n')
            append("App PSS: ").append(processMemory.totalPss).append(" KB\n")
            append("Private dirty: ").append(processMemory.totalPrivateDirty).append(" KB\n")
            append("Thermal status: ").append(thermal).append('\n')
            append("Mic test: ").append(micResult).append('\n')
            append("System TTS: ").append(ttsResult).append('\n')
            append("Exact es-AR system voice: ").append(exactArgentineVoice).append('\n')
            append("TTS voice info: ").append(selectedVoiceDescription).append('\n')
            append("CPU test: ").append(cpuResult).append('\n')
            append("ASR model: ").append(asrLoadResult).append('\n')
            append("ASR inference: ").append(asrRunResult).append('\n')
            append("ASR load ms: ").append(asrLoadMs).append('\n')
            append("ASR inference ms: ").append(asrInferenceMs).append('\n')
            append("ASR RTF: ").append(if (asrRtf >= 0) "%.3f".format(Locale.US, asrRtf) else "not tested").append('\n')
            append("sherpa-onnx: ").append(if (asrEngine.isLoaded()) "loaded" else "not loaded")
        }
        reportView.text = details
    }

    private fun readProcMemInfo(): Map<String, String> {
        val wanted = setOf("MemTotal", "MemAvailable", "SwapTotal", "SwapFree")
        return try {
            File("/proc/meminfo").useLines { lines ->
                lines.mapNotNull { line ->
                    val key = line.substringBefore(':')
                    if (key !in wanted) return@mapNotNull null
                    key to line.substringAfter(':').trim()
                }.toMap()
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun thermalLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> status.toString()
    }

    private fun copyReport() {
        refreshReport()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Nyx Translator diagnostics", reportView.text))
        setStatus("Отчёт скопирован в буфер обмена")
    }

    private fun shareReport() {
        refreshReport()
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Nyx Translator diagnostics")
            putExtra(Intent.EXTRA_TEXT, reportView.text.toString())
        }
        startActivity(Intent.createChooser(intent, "Поделиться диагностикой"))
    }

    private fun setStatus(message: String) {
        mainHandler.post {
            if (::statusView.isInitialized) statusView.text = "Статус: " + message
        }
    }

    private fun section(parent: LinearLayout, title: String) {
        parent.addView(text(title, 18, Color.WHITE, true).apply {
            setPadding(0, dp(20), 0, dp(7))
        })
    }

    private fun text(value: String, size: Int, color: Int, bold: Boolean): TextView {
        return TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(3), 0, dp(3))
        }
    }

    private fun panelText(value: String): TextView {
        return text(value, 13, Color.rgb(220, 229, 240), false).apply {
            setPadding(dp(13), dp(12), dp(13), dp(12))
            setBackgroundColor(Color.rgb(24, 36, 53))
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.bottomMargin = dp(8)
            layoutParams = params
        }
    }

    private fun actionButton(label: String, action: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { action() }
            val params = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            params.bottomMargin = dp(7)
            layoutParams = params
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        asrEngine.close()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_MIC = 4102
    }
}
