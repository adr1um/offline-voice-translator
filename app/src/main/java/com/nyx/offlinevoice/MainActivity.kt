package com.nyx.offlinevoice

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.graphics.Color
import android.graphics.Typeface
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
    private lateinit var reportView: TextView
    private lateinit var statusView: TextView
    private lateinit var ttsInfoView: TextView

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
        root.addView(text("Device Benchmark 0.1.0", 27, Color.WHITE, true).apply {
            setPadding(0, dp(5), 0, dp(4))
        })
        root.addView(text(
            "Диагностическая сборка для POCO M5. Сейчас проверяем железо, микрофон и системный TTS. Нейросетевые модели подключим после проверки базовой конфигурации.",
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
            "Запишем 2,5 секунды локального PCM-аудио 16 кГц / mono. Звук не сохраняется и никуда не отправляется.",
            13, Color.rgb(190, 202, 218), false
        ))
        root.addView(actionButton("Проверить микрофон (2,5 сек)", ::startMicrophoneTest))
        root.addView(panelText("Результат: " + micResult).also { micResultView = it })

        section(root, "3. Синтез речи")
        ttsInfoView = panelText("Проверяем установленный Android TTS...")
        root.addView(ttsInfoView)
        root.addView(actionButton("Озвучить тестовую фразу (локальный испанский)", ::runTtsTest))
        root.addView(panelText("Результат: " + ttsResult).also { ttsResultView = it })

        section(root, "4. CPU")
        root.addView(text(
            "Небольшой повторяемый CPU microbenchmark. Это проверка общей производительности, не скорость ASR или перевода.",
            13, Color.rgb(190, 202, 218), false
        ))
        root.addView(actionButton("Запустить CPU-тест", ::runCpuTest))
        root.addView(panelText("Результат: " + cpuResult).also { cpuResultView = it })

        section(root, "5. Движок и модели")
        root.addView(panelText(
            "sherpa-onnx / ONNX Runtime: пока не подключены. Это сделано намеренно: сначала фиксируем одну совместимую ARM64-сборку runtime, чтобы не получить две конфликтующие libonnxruntime.so. Каталог Hugging Face будет включён после публикации проверенного manifest.json с SHA-256."
        ))
        root.addView(panelText(
            "Загрузчик моделей уже подготовлен в коде: HTTPS, временный .part-файл, проверка SHA-256 и атомарное переименование. В этой версии он ещё не привязан к удалённому каталогу."
        ))

        section(root, "6. Отчёт")
        root.addView(text(
            "Отчёт включает модель устройства, Android API, ABI, доступную память, PSS процесса и результаты тестов.",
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

    private lateinit var micResultView: TextView
    private lateinit var ttsResultView: TextView
    private lateinit var cpuResultView: TextView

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
                        "Офлайн-голос испанского не найден; тест отключён, сетевые голоса не используются"
                    ttsResult = "Нет установленного офлайн-голоса испанского"
                }
                mainHandler.post {
                    ttsInfoView.text = "Движок: " + (engine?.defaultEngine ?: "неизвестен") +
                        "\nГолос: " + selectedVoiceDescription +
                        "\nИспользуется только установленный офлайн-голос. Это не Piper Daniela."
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
            setStatus("Системный TTS ещё не готов или недоступен")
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

    private fun startMicrophoneTest() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
            return
        }
        performMicrophoneTest()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                performMicrophoneTest()
            } else {
                setStatus("Разрешение на микрофон не выдано")
            }
        }
    }

    private fun performMicrophoneTest() {
        setStatus("Запись 2,5 секунды. Скажи несколько слов...")
        worker.execute {
            val sampleRate = 16_000
            val minBytes = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBytes <= 0) {
                mainHandler.post { setStatus("AudioRecord: неподдерживаемая конфигурация, код " + minBytes) }
                return@execute
            }

            var recorder: AudioRecord? = null
            try {
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    max(minBytes, sampleRate * 2)
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioRecord не инициализирован")
                }

                val buffer = ShortArray(max(1024, minBytes / 2))
                var sumSquares = 0.0
                var peak = 0
                var samples = 0L
                val started = SystemClock.elapsedRealtime()
                recorder.startRecording()

                while (SystemClock.elapsedRealtime() - started < 2_500L) {
                    val count = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                    if (count < 0) throw IllegalStateException("Ошибка AudioRecord.read: " + count)
                    for (i in 0 until count) {
                        val value = buffer[i].toInt()
                        val absolute = kotlin.math.abs(value)
                        if (absolute > peak) peak = absolute
                        sumSquares += value.toDouble() * value.toDouble()
                    }
                    samples += count
                }

                val rms = if (samples > 0) sqrt(sumSquares / samples) else 0.0
                val dbfs = if (rms > 0.0) 20.0 * log10(rms / 32768.0) else -120.0
                val duration = SystemClock.elapsedRealtime() - started
                micResult = "Записано " + samples + " samples за " + duration +
                    " мс; RMS=" + "%.0f".format(Locale.US, rms) +
                    "; peak=" + peak + "; level=" + "%.1f".format(Locale.US, dbfs) + " dBFS"
                mainHandler.post {
                    micResultView.text = "Результат: " + micResult
                    setStatus("Микрофон протестирован. Аудио удалено из оперативного буфера.")
                    refreshReport()
                }
            } catch (error: Exception) {
                micResult = "Ошибка: " + (error.message ?: error.javaClass.simpleName)
                mainHandler.post {
                    micResultView.text = "Результат: " + micResult
                    setStatus("Тест микрофона завершился ошибкой")
                    refreshReport()
                }
            } finally {
                try {
                    if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
                } catch (_: Exception) {
                }
                recorder?.release()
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

        val details = buildString {
            append("Устройство: ").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append('\n')
            append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Build: ").append(Build.DEVICE).append(" / ").append(Build.HARDWARE).append('\n')
            append("ABI: ").append(Build.SUPPORTED_ABIS.joinToString()).append('\n')
            append("CPU cores: ").append(Runtime.getRuntime().availableProcessors()).append('\n')
            append("RAM total: ").append(memory.totalMem / (1024 * 1024)).append(" MB\n")
            append("RAM available: ").append(memory.availMem / (1024 * 1024)).append(" MB\n")
            append("Low memory flag: ").append(memory.lowMemory).append('\n')
            append("App PSS: ").append(processMemory.totalPss).append(" KB\n")
            append("Private dirty: ").append(processMemory.totalPrivateDirty).append(" KB\n")
            append("Thermal status: ").append(thermal).append('\n')
            append("Mic test: ").append(micResult).append('\n')
            append("System TTS: ").append(ttsResult).append('\n')
            append("Exact es-AR voice: ").append(exactArgentineVoice).append('\n')
            append("TTS voice info: ").append(selectedVoiceDescription).append('\n')
            append("CPU test: ").append(cpuResult).append('\n')
            append("ONNX / sherpa-onnx: not integrated in 0.1.0")
        }
        reportView.text = details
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

    private fun reportText(): String = if (::reportView.isInitialized) reportView.text.toString() else ""

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_MIC = 4102
    }
}
