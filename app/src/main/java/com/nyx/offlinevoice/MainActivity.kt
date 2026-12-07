package com.nyx.offlinevoice

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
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
    private val russianAsrEngine = RussianAsrEngine()
    private val englishAsrEngine = EnglishAsrEngine()
    private val vadEngine = VadEngine()
    private val supertonicTtsEngine = SupertonicTtsEngine()
    private val translationEngine = OfflineTranslationEngine()
    private var currentLanguagePair = "ru-es"
    private var sourceIsRussian = true
    @Volatile private var voiceCaptureActive = false
    @Volatile private var stopVoiceCaptureRequested = false
    private var lastTranslatedText = ""
    private lateinit var directionView: TextView
    private lateinit var languagePairButton: Button
    private lateinit var continuousModeCheckBox: CheckBox
    private lateinit var sourceLabelView: TextView
    private lateinit var inputView: EditText
    private lateinit var outputView: TextView
    private lateinit var voiceInputButton: Button
    private lateinit var debugContainer: LinearLayout
    private lateinit var diagnostics: DiagnosticsStore
    private var previousCrashNotice: String? = null

    private lateinit var reportView: TextView
    private lateinit var statusView: TextView
    private lateinit var ttsInfoView: TextView
    private lateinit var micResultView: TextView
    private lateinit var ttsResultView: TextView
    private lateinit var cpuResultView: TextView
    private lateinit var asrInfoView: TextView
    private lateinit var asrResultView: TextView
    private lateinit var russianAsrInfoView: TextView
    private lateinit var russianAsrResultView: TextView
    private lateinit var englishAsrInfoView: TextView
    private lateinit var vadInfoView: TextView
    private lateinit var neuralTtsInfoView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        diagnostics = DiagnosticsStore(this)
        previousCrashNotice = diagnostics.beginSession()
        installCrashHandler()
        restoreSavedResults()
        diagnostics.stage("activity_on_create")
        createScreen()
        initializeSystemTts()
        inputView.setText(diagnostics.saved("last_source_text", ""))
        lastTranslatedText = diagnostics.saved("last_translation", "")
        if (lastTranslatedText.isNotBlank()) outputView.text = lastTranslatedText
        currentLanguagePair = diagnostics.saved("language_pair", "ru-es")
            .takeIf { it == "ru-es" || it == "ru-en" } ?: "ru-es"
        continuousModeCheckBox.isChecked =
            diagnostics.saved("continuous_listening", "false").toBoolean()
        updateDirectionUi()
        val storedModelBytes = asrEngine.modelDiskBytes(this)
        if (storedModelBytes > 0L) {
            asrInfoView.text = "Файлы модели уже на диске: " +
                "%.1f".format(Locale.US, storedModelBytes / 1_048_576.0) +
                " MiB. Нажми «Загрузить ASR из файлов», повторной загрузки быть не должно."
        }
        val storedRussianModelBytes = russianAsrEngine.modelDiskBytes(this)
        if (storedRussianModelBytes > 0L) {
            russianAsrInfoView.text = "Русская модель уже на диске: " +
                "%.1f".format(Locale.US, storedRussianModelBytes / 1_048_576.0) +
                " MiB. Файлы проверяются при загрузке."
        }
        val storedEnglishModelBytes = englishAsrEngine.modelDiskBytes(this)
        if (storedEnglishModelBytes > 0L) {
            englishAsrInfoView.text = "English-модель уже на диске: " +
                "%.1f".format(Locale.US, storedEnglishModelBytes / 1_048_576.0) + " MiB"
        }
        if (vadEngine.modelDiskBytes(this) > 0L) vadInfoView.text = "Silero VAD уже загружен"
        if (supertonicTtsEngine.modelDiskBytes(this) > 0L) {
            neuralTtsInfoView.text = "Supertonic 3 уже загружен: " +
                "%.1f".format(Locale.US, supertonicTtsEngine.modelDiskBytes(this) / 1_048_576.0) + " MiB"
        }
        if (previousCrashNotice != null) {
            statusView.text = "Обнаружено аварийное завершение: " + previousCrashNotice
        }
        diagnostics.event("activity_created; model_bytes_on_disk=" + storedModelBytes)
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
        root.addView(text("Офлайн-переводчик RU ⇄ ES-AR", 24, Color.WHITE, true).apply {
            setPadding(0, dp(5), 0, dp(4))
        })
        root.addView(text(
            "Речь или текст → перевод → голос. Текст и аудио обрабатываются на устройстве.",
            14, Color.rgb(190, 202, 218), false
        ))

        statusView = panelText("Статус: приложение запущено")
        root.addView(statusView)

        section(root, "Направление перевода")
        directionView = panelText("")
        root.addView(directionView)
        languagePairButton = actionButton("Языковая пара: RU ↔ ES-AR", ::toggleLanguagePair)
        root.addView(languagePairButton)
        root.addView(actionButton("Поменять направление", ::toggleDirection))

        sourceLabelView = text("Исходный текст", 14, Color.rgb(190, 202, 218), true)
        root.addView(sourceLabelView)
        inputView = EditText(this).apply {
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(120, 139, 160))
            hint = "Напиши фразу или вставь текст..."
            textSize = 17f
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(Color.rgb(24, 36, 53))
        }
        root.addView(inputView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })

        root.addView(actionButton("Подготовить офлайн-перевод (загрузить языковые пакеты)", ::prepareTranslation))
        root.addView(actionButton("Перевести и озвучить", ::translateAndSpeak))
        voiceInputButton = actionButton("Говорить на выбранном языке", ::startVoiceTranslation)
        root.addView(voiceInputButton)
        continuousModeCheckBox = CheckBox(this).apply {
            text = "Hands-free: автоматически слушать следующую реплику"
            setTextColor(Color.rgb(190, 202, 218))
            textSize = 14f
            isChecked = diagnostics.saved("continuous_listening", "false").toBoolean()
            setOnCheckedChangeListener { _, checked ->
                diagnostics.save("continuous_listening", checked.toString())
                setStatus(if (checked) {
                    "Hands-free включён. Следующая реплика начнёт записываться автоматически."
                } else {
                    "Hands-free выключен."
                })
            }
        }
        root.addView(continuousModeCheckBox)

        section(root, "Перевод")
        outputView = panelText("Здесь появится перевод")
        root.addView(outputView)
        root.addView(actionButton("Озвучить перевод ещё раз", ::speakCurrentTranslation))
        root.addView(actionButton("Очистить поля", ::clearConversation))

        root.addView(text(
            "Первая подготовка скачивает ASR для выбранных языков, Silero VAD, языковые пакеты ML Kit и Supertonic 3 (около 145 MiB). После загрузки распознавание, перевод и озвучка выполняются на телефоне без отправки аудио в облако. Для испанского предпочитается установленный офлайн-голос es-AR.",
            12, Color.rgb(160, 176, 196), false
        ).apply { setPadding(0, dp(12), 0, dp(4)) })

        root.addView(actionButton("Управление хранилищем и диагностика", ::toggleDebugPanel))
        debugContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        root.addView(debugContainer)

        section(debugContainer, "Диагностика устройства")
        reportView = panelText("")
        debugContainer.addView(reportView)
        debugContainer.addView(actionButton("Обновить показатели памяти", ::refreshReport))

        section(debugContainer, "Испанский ASR")
        asrInfoView = panelText("Модель не загружена")
        debugContainer.addView(asrInfoView)
        debugContainer.addView(actionButton("Загрузить испанский ASR", { prepareSpanishAsr() }))
        asrResultView = panelText("ASR ещё не проверялся")
        debugContainer.addView(asrResultView)
        micResultView = panelText("Микрофон ещё не проверялся")
        debugContainer.addView(micResultView)
        debugContainer.addView(actionButton("Удалить скачанную ASR-модель", ::confirmModelCleanup))

        section(debugContainer, "Русский ASR")
        russianAsrInfoView = panelText("Модель не загружена")
        debugContainer.addView(russianAsrInfoView)
        russianAsrResultView = panelText(
            diagnostics.saved("ru_asr_run_result", "Русский ASR ещё не проверялся")
        )
        debugContainer.addView(russianAsrResultView)
        debugContainer.addView(actionButton("Загрузить русскую ASR-модель", { prepareRussianAsr() }))
        debugContainer.addView(actionButton("Удалить русскую ASR-модель", ::confirmRussianModelCleanup))

        section(debugContainer, "Английский ASR")
        englishAsrInfoView = panelText("English Zipformer не загружен")
        debugContainer.addView(englishAsrInfoView)
        debugContainer.addView(actionButton("Загрузить English ASR", { prepareEnglishAsr() }))
        debugContainer.addView(actionButton("Удалить English ASR", ::confirmEnglishModelCleanup))

        section(debugContainer, "Автоматическое определение конца фразы")
        vadInfoView = panelText("Silero VAD не загружен")
        debugContainer.addView(vadInfoView)
        debugContainer.addView(actionButton("Загрузить Silero VAD", { prepareVad() }))
        debugContainer.addView(actionButton("Удалить Silero VAD", ::confirmVadCleanup))

        section(debugContainer, "Офлайн-нейроголос")
        neuralTtsInfoView = panelText("Supertonic 3 не загружен. Поддерживает RU / EN / ES.")
        debugContainer.addView(neuralTtsInfoView)
        debugContainer.addView(actionButton("Загрузить Supertonic 3 (около 145 MiB)", { prepareSupertonicTts() }))
        ttsInfoView = panelText("Проверка системного Android TTS...")
        debugContainer.addView(ttsInfoView)
        ttsResultView = panelText(ttsResult)
        debugContainer.addView(ttsResultView)
        debugContainer.addView(actionButton("Проверить озвучивание текущего языка", ::runTtsTest))
        debugContainer.addView(actionButton("Удалить Supertonic 3", ::confirmSupertonicCleanup))

        section(debugContainer, "Модели перевода")
        debugContainer.addView(actionButton("Удалить языковые пакеты RU, ES и EN", ::confirmTranslationCleanup))

        section(debugContainer, "Полный диагностический отчёт")
        cpuResultView = panelText("CPU benchmark больше не требуется для обычной работы")
        debugContainer.addView(cpuResultView)
        debugContainer.addView(actionButton("Поделиться полной диагностикой", ::shareReport))
        debugContainer.addView(actionButton("Скопировать диагностику", ::copyReport))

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
                diagnostics.save("tts_voice", selectedVoiceDescription)
                diagnostics.save("tts_result", ttsResult)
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
        val language = targetLanguageCode()
        val sample = when (language) {
            "ru" -> "Привет. Это проверка автономного синтеза русской речи."
            "en" -> "Hello. This is a test of offline speech synthesis."
            else -> "Hola, ¿cómo andás? Esta es una prueba de voz sin conexión."
        }
        speakTranslatedText(sample, language)
    }

    private fun toggleLanguagePair() {
        currentLanguagePair = if (currentLanguagePair == "ru-es") "ru-en" else "ru-es"
        sourceIsRussian = true
        updateDirectionUi()
        inputView.setText("")
        outputView.text = "Перевод появится здесь"
        lastTranslatedText = ""
        diagnostics.save("language_pair", currentLanguagePair)
        setStatus(if (currentLanguagePair == "ru-es") {
            "Выбрана пара русский ↔ аргентинский испанский"
        } else {
            "Выбрана пара русский ↔ английский"
        })
    }

    private fun toggleDirection() {
        sourceIsRussian = !sourceIsRussian
        updateDirectionUi()
        outputView.text = "Перевод появится здесь"
        lastTranslatedText = ""
        setStatus("Направление: " + sourceLanguageName() + " → " + targetLanguageName())
    }

    private fun sourceLanguageCode(): String = when {
        sourceIsRussian -> "ru"
        currentLanguagePair == "ru-es" -> "es"
        else -> "en"
    }

    private fun targetLanguageCode(): String = if (sourceIsRussian) {
        if (currentLanguagePair == "ru-es") "es" else "en"
    } else {
        "ru"
    }

    private fun sourceLanguageName(): String = when (sourceLanguageCode()) {
        "ru" -> "русский"
        "en" -> "английский"
        else -> "аргентинский испанский"
    }

    private fun targetLanguageName(): String = when (targetLanguageCode()) {
        "ru" -> "русский"
        "en" -> "английский"
        else -> "аргентинский испанский"
    }

    private fun updateDirectionUi() {
        if (!::directionView.isInitialized) return
        languagePairButton.text = if (currentLanguagePair == "ru-es") {
            "Языковая пара: RU ↔ ES-AR"
        } else {
            "Языковая пара: RU ↔ EN"
        }
        val source = when (sourceLanguageCode()) {
            "ru" -> "Русский"
            "en" -> "English"
            else -> "Español (Argentina)"
        }
        val target = when (targetLanguageCode()) {
            "ru" -> "Русский"
            "en" -> "English"
            else -> "Español (Argentina)"
        }
        directionView.text = "$source  →  $target"
        sourceLabelView.text = "Исходный текст ($source)"
        voiceInputButton.text = if (voiceCaptureActive) {
            "Остановить запись"
        } else {
            "Говорить на языке: " + sourceLanguageName()
        }
        voiceInputButton.isEnabled = true
    }

    private fun toggleDebugPanel() {
        if (!::debugContainer.isInitialized) return
        debugContainer.visibility =
            if (debugContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (debugContainer.visibility == View.VISIBLE) refreshReport()
    }

    private fun clearConversation() {
        inputView.setText("")
        outputView.text = "Здесь появится перевод"
        lastTranslatedText = ""
        diagnostics.save("last_source_text", "")
        diagnostics.save("last_translation", "")
        setStatus("Поля очищены")
    }

    private fun prepareTranslation() {
        val source = sourceLanguageCode()
        val target = targetLanguageCode()
        setStatus("Проверка и загрузка офлайн-пакетов перевода...")
        translationEngine.prepare(source, target)
            .addOnSuccessListener {
                setStatus("Пакеты перевода готовы. Теперь можно переводить без интернета.")
                diagnostics.event("TRANSLATION_MODELS_READY $source-$target")
            }
            .addOnFailureListener { error ->
                diagnostics.recordFailure("TRANSLATION_MODEL_DOWNLOAD", error)
                setStatus("Не удалось подготовить перевод: " + (error.message ?: error.javaClass.simpleName))
            }
    }

    private fun translateAndSpeak() {
        val original = inputView.text?.toString()?.trim().orEmpty()
        if (original.isBlank()) {
            setStatus("Сначала введи текст или надиктуй фразу")
            return
        }
        val source = sourceLanguageCode()
        val target = targetLanguageCode()
        diagnostics.save("last_source_text", original)
        setStatus("Подготовка локального перевода...")
        translationEngine.prepare(source, target)
            .addOnSuccessListener {
                setStatus("Перевод выполняется на устройстве...")
                translationEngine.translate(original)
                    .addOnSuccessListener { translated ->
                        lastTranslatedText = translated
                        outputView.text = translated
                        diagnostics.save("last_translation", translated)
                        diagnostics.event("TRANSLATED $source-$target chars=" + original.length)
                        setStatus("Переведено локально")
                        speakTranslatedText(translated, target)
                    }
                    .addOnFailureListener { error ->
                        diagnostics.recordFailure("TRANSLATION", error)
                        setStatus("Ошибка перевода: " + (error.message ?: error.javaClass.simpleName))
                    }
            }
            .addOnFailureListener { error ->
                diagnostics.recordFailure("TRANSLATION_MODEL_DOWNLOAD", error)
                setStatus("Не удалось подготовить языковые пакеты: " + (error.message ?: error.javaClass.simpleName))
            }
    }

    private fun speakCurrentTranslation() {
        if (lastTranslatedText.isBlank()) {
            setStatus("Сначала сделай перевод")
            return
        }
        speakTranslatedText(lastTranslatedText, targetLanguageCode())
    }

    private fun speakTranslatedText(value: String, languageCode: String) {
        val engine = tts
        val localArgentineVoice = if (languageCode == "es") {
            engine?.voices.orEmpty().firstOrNull {
                it.locale.language.equals("es", true) &&
                    it.locale.country.equals("AR", true) &&
                    !it.isNetworkConnectionRequired
            }
        } else null

        // Prefer a real offline Rioplatense voice when the phone provides one.
        if (localArgentineVoice != null && engine != null) {
            engine.voice = localArgentineVoice
            selectedVoiceDescription = localArgentineVoice.locale.toLanguageTag() +
                " / " + localArgentineVoice.name + " / offline=true"
            diagnostics.save("tts_voice", selectedVoiceDescription)
            val utteranceId = "nyx-translation-" + SystemClock.elapsedRealtime()
            engine.setSpeechRate(0.96f)
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {
                    mainHandler.post { setStatus("Озвучивание локальным голосом es-AR") }
                }
                override fun onDone(id: String?) {
                    mainHandler.post {
                        setStatus("Готово. Перевод озвучен локально.")
                        continueHandsFreeConversation()
                    }
                }
                override fun onError(id: String?) {
                    mainHandler.post { setStatus("Системный es-AR TTS завершился ошибкой") }
                }
            })
            if (engine.speak(value, TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.ERROR) {
                setStatus("Системный TTS вернул ошибку")
            }
            return
        }

        if (!supertonicTtsEngine.isLoaded()) {
            prepareSupertonicTts {
                speakTranslatedText(value, languageCode)
            }
            return
        }

        setStatus("Озвучивание автономным нейроголосом...")
        worker.execute {
            try {
                val elapsed = supertonicTtsEngine.speak(value, languageCode) { message ->
                    mainHandler.post { setStatus(message) }
                }
                diagnostics.save("tts_voice", "Supertonic 3 / " + languageCode + " / offline=true")
                diagnostics.saveLong("tts_last_total_ms", elapsed)
                diagnostics.event("TTS_DONE language=" + languageCode + " total_ms=" + elapsed)
                mainHandler.post {
                    ttsResult = "Supertonic 3: озвучено за " + elapsed + " мс"
                    ttsResultView.text = ttsResult
                    neuralTtsInfoView.text = "Supertonic 3 загружен. Последняя озвучка: " + elapsed + " мс."
                    setStatus("Готово. Перевод озвучен локально.")
                    refreshReport()
                    continueHandsFreeConversation()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("SUPERTONIC_TTS", error)
                mainHandler.post {
                    setStatus("Ошибка автономной озвучки: " + (error.message ?: error.javaClass.simpleName))
                    refreshReport()
                }
            }
        }
    }

    private fun continueHandsFreeConversation() {
        if (!::continuousModeCheckBox.isInitialized ||
            !continuousModeCheckBox.isChecked ||
            isFinishing ||
            isDestroyed ||
            voiceCaptureActive
        ) return
        mainHandler.postDelayed({
            if (::continuousModeCheckBox.isInitialized &&
                continuousModeCheckBox.isChecked &&
                !isFinishing &&
                !isDestroyed &&
                !voiceCaptureActive
            ) {
                startVoiceTranslation()
            }
        }, 350L)
    }

    private fun startVoiceTranslation() {
        if (voiceCaptureActive) {
            stopVoiceCaptureRequested = true
            setStatus("Останавливаю запись и завершаю текущую реплику...")
            return
        }
        if (!hasMicrophonePermission()) {
            requestMicrophonePermission()
            return
        }

        val sourceCode = sourceLanguageCode()
        voiceCaptureActive = true
        stopVoiceCaptureRequested = false
        updateDirectionUi()
        setStatus("Подготовка автоматического определения речи...")
        prepareVad {
            prepareSourceAsr(sourceCode) {
                beginVadCapture(sourceCode)
            }
        }
    }

    private fun prepareSourceAsr(language: String, onReady: () -> Unit) {
        when (language) {
            "ru" -> prepareRussianAsr(onReady)
            "es" -> prepareSpanishAsr(onReady)
            "en" -> prepareEnglishAsr(onReady)
            else -> {
                voiceCaptureActive = false
                updateDirectionUi()
                setStatus("Неизвестный исходный язык: " + language)
            }
        }
    }

    private fun beginVadCapture(language: String) {
        setStatus("Говори на языке: " + sourceLanguageName() +
            ". Пауза завершит реплику. Нажми эту же кнопку для остановки.")
        worker.execute {
            try {
                val pcm = captureSpeechWithVad()
                require(pcm.isNotEmpty()) { "Не удалось выделить речевую фразу" }
                micResult = describePcmSignal(pcm, "VAD speech segment")
                diagnostics.save("mic_result", micResult)
                val result = when (language) {
                    "ru" -> russianAsrEngine.transcribe(pcm)
                    "es" -> asrEngine.transcribe(pcm)
                    "en" -> englishAsrEngine.transcribe(pcm)
                    else -> error("Unsupported ASR language: " + language)
                }
                val metric = buildString {
                    append("Распознано символов: ").append(result.text.length)
                    append("\nДлительность: ").append(result.audioMs).append(" мс")
                    append("\nASR inference: ").append(result.inferenceMs).append(" мс")
                    append("\nRTF: ").append("%.3f".format(Locale.US, result.rtf))
                }
                diagnostics.save("last_asr_metrics_" + language, metric)
                diagnostics.saveLong("asr_" + language + "_audio_ms", result.audioMs)
                diagnostics.saveLong("asr_" + language + "_inference_ms", result.inferenceMs)
                diagnostics.saveDouble("asr_" + language + "_rtf", result.rtf)
                diagnostics.event("VOICE_SOURCE " + language + " chars=" + result.text.length +
                    " inference_ms=" + result.inferenceMs)
                mainHandler.post {
                    voiceCaptureActive = false
                    updateDirectionUi()
                    if (sourceLanguageCode() != language) {
                        setStatus("Язык направления изменился во время записи. Повтори ввод.")
                    } else if (result.text.isBlank()) {
                        setStatus("Речь не распознана. Попробуй ещё раз.")
                    } else {
                        when (language) {
                            "ru" -> russianAsrResultView.text = metric
                            "es" -> asrResultView.text = metric
                            "en" -> englishAsrInfoView.text = "Последнее распознавание:\n" + metric
                        }
                        inputView.setText(result.text)
                        translateAndSpeak()
                    }
                    refreshReport()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("VOICE_TRANSLATION_" + language, error)
                mainHandler.post {
                    voiceCaptureActive = false
                    updateDirectionUi()
                    setStatus("Ошибка голосового перевода: " +
                        (error.message ?: error.javaClass.simpleName))
                    refreshReport()
                }
            } finally {
                stopVoiceCaptureRequested = false
            }
        }
    }

    private fun captureSpeechWithVad(
        noSpeechTimeoutMs: Long = 8_000L,
        maxDurationMs: Long = 15_000L,
    ): ShortArray {
        val sampleRate = 16_000
        val vad = vadEngine.get()
        val minimumBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimumBytes <= 0) error("AudioRecord unsupported: " + minimumBytes)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minimumBytes * 2, 512 * 2 * 4),
        )
        val segments = ArrayList<FloatArray>()
        var totalSamples = 0
        var heardSpeech = false
        val started = SystemClock.elapsedRealtime()
        vad.reset()
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) error("Microphone failed to initialize")
            recorder.startRecording()
            val block = ShortArray(512)
            while (!stopVoiceCaptureRequested &&
                SystemClock.elapsedRealtime() - started < maxDurationMs
            ) {
                val count = recorder.read(block, 0, block.size, AudioRecord.READ_BLOCKING)
                if (count < 0) error("AudioRecord.read failed: " + count)
                if (count == 0) continue
                val samples = FloatArray(count) { block[it] / 32768.0f }
                vad.acceptWaveform(samples)
                if (vad.isSpeechDetected()) heardSpeech = true
                while (!vad.empty()) {
                    val speech = vad.front().samples
                    vad.pop()
                    if (speech.isNotEmpty()) {
                        segments += speech
                        totalSamples += speech.size
                    }
                }
                if (totalSamples > 0) break
                if (!heardSpeech && SystemClock.elapsedRealtime() - started >= noSpeechTimeoutMs) {
                    error("Речь не обнаружена за 8 секунд. Начни говорить сразу после нажатия.")
                }
            }
            if (vad.isSpeechDetected() || stopVoiceCaptureRequested) {
                vad.flush()
            }
            while (!vad.empty()) {
                val speech = vad.front().samples
                vad.pop()
                if (speech.isNotEmpty()) {
                    segments += speech
                    totalSamples += speech.size
                }
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
        }
        if (totalSamples == 0) error("VAD не выделил речевой сегмент")
        val output = ShortArray(totalSamples)
        var offset = 0
        for (segment in segments) {
            for (sample in segment) {
                output[offset++] = (sample.coerceIn(-1.0f, 1.0f) * 32767.0f).toInt().toShort()
            }
        }
        return output
    }

    private fun confirmTranslationCleanup() {
        AlertDialog.Builder(this)
            .setTitle("Удалить языковые пакеты перевода?")
            .setMessage(
                "Будут удалены скачанные модели русского, испанского и английского языков ML Kit. " +
                    "ASR-модели останутся. Для повторного перевода потребуется скачать языковые пакеты снова."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                setStatus("Удаление языковых пакетов...")
                translationEngine.deleteRussianSpanishModels()
                    .addOnSuccessListener {
                        setStatus("Языковые пакеты перевода удалены. Модель ASR не затронута.")
                        diagnostics.event("TRANSLATION_MODELS_DELETED")
                    }
                    .addOnFailureListener { error ->
                        diagnostics.recordFailure("TRANSLATION_MODEL_DELETE", error)
                        setStatus("Ошибка очистки языковых пакетов: " + (error.message ?: error.javaClass.simpleName))
                    }
            }
            .show()
    }

    private fun prepareVad(onReady: (() -> Unit)? = null) {
        if (vadEngine.isLoaded()) {
            onReady?.invoke()
            return
        }
        vadInfoView.text = "Silero VAD: подготовка..."
        diagnostics.stage("vad_load_requested")
        worker.execute {
            try {
                val elapsed = vadEngine.load(this) { message ->
                    mainHandler.post { vadInfoView.text = message }
                }
                diagnostics.saveLong("vad_load_ms", elapsed)
                diagnostics.stage("vad_ready")
                mainHandler.post {
                    vadInfoView.text = "Silero VAD готов. Автоконец фразы: пауза 650 мс."
                    setStatus("Автоматическое определение речи готово")
                    onReady?.invoke()
                    refreshReport()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("VAD_LOAD", error)
                mainHandler.post {
                    vadInfoView.text = "Ошибка VAD: " +
                        (error.message ?: error.javaClass.simpleName)
                    voiceCaptureActive = false
                    updateDirectionUi()
                    setStatus("Не удалось загрузить Silero VAD")
                }
            }
        }
    }

    private fun prepareSupertonicTts(onReady: (() -> Unit)? = null) {
        if (supertonicTtsEngine.isLoaded()) {
            onReady?.invoke()
            return
        }
        neuralTtsInfoView.text = "Supertonic 3: загрузка языковой модели..."
        diagnostics.stage("supertonic_load_requested")
        worker.execute {
            try {
                // Avoid keeping a speech recognizer and the larger TTS model in RAM together.
                asrEngine.close()
                russianAsrEngine.close()
                englishAsrEngine.close()
                val elapsed = supertonicTtsEngine.load(this) { message ->
                    mainHandler.post { neuralTtsInfoView.text = message }
                }
                diagnostics.saveLong("supertonic_load_ms", elapsed)
                diagnostics.saveLong("supertonic_model_bytes", supertonicTtsEngine.modelBytes())
                diagnostics.stage("supertonic_ready")
                mainHandler.post {
                    neuralTtsInfoView.text = "Supertonic 3 готов. Офлайн RU / EN / ES."
                    ttsResult = "Модель загружена за " + elapsed + " мс"
                    ttsResultView.text = ttsResult
                    setStatus("Автономная озвучка готова")
                    onReady?.invoke()
                    refreshReport()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("SUPERTONIC_LOAD", error)
                mainHandler.post {
                    neuralTtsInfoView.text = "Ошибка загрузки Supertonic: " +
                        (error.message ?: error.javaClass.simpleName)
                    setStatus("Не удалось загрузить нейроголос")
                    refreshReport()
                }
            }
        }
    }

    private fun prepareEnglishAsr(onReady: (() -> Unit)? = null) {
        if (englishAsrEngine.isLoaded()) {
            onReady?.invoke()
            return
        }
        englishAsrInfoView.text = "English Zipformer: загрузка началась"
        diagnostics.stage("en_asr_load_requested")
        setStatus("Подготовка английской ASR-модели...")
        worker.execute {
            try {
                asrEngine.close()
                russianAsrEngine.close()
                supertonicTtsEngine.close()
                val result = englishAsrEngine.load(
                    this,
                    onProgress = { message ->
                        mainHandler.post { englishAsrInfoView.text = message }
                    },
                    onStage = { stage -> diagnostics.stage(stage) },
                )
                val summary = "Файлы: " +
                    "%.1f".format(Locale.US, result.modelBytes / 1_048_576.0) +
                    " MiB; recognizer: " + result.modelLoadMs + " мс"
                diagnostics.save("en_asr_load_result", summary)
                diagnostics.saveLong("en_asr_load_ms", result.modelLoadMs)
                diagnostics.stage("en_asr_ready")
                mainHandler.post {
                    englishAsrInfoView.text = "English Zipformer готов\n" + summary
                    setStatus("Английское распознавание готово офлайн")
                    onReady?.invoke()
                    refreshReport()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("EN_ASR_LOAD", error)
                mainHandler.post {
                    englishAsrInfoView.text = "Ошибка English ASR: " +
                        (error.message ?: error.javaClass.simpleName)
                    setStatus("Не удалось загрузить английскую модель")
                    voiceCaptureActive = false
                    updateDirectionUi()
                    refreshReport()
                }
            }
        }
    }

    private fun prepareSpanishAsr(onReady: (() -> Unit)? = null) {
        if (asrEngine.isLoaded()) {
            setStatus("Rioplatense ASR уже загружен")
            onReady?.invoke()
            return
        }
        diagnostics.stage("asr_load_requested")
        setStatus("Проверка локальных файлов и подготовка Rioplatense ASR...")
        asrInfoView.text = "Модель: загрузка началась"
        worker.execute {
            try {
                // Keep only one ASR model and no neural TTS resident during recognition.
                russianAsrEngine.close()
                englishAsrEngine.close()
                supertonicTtsEngine.close()
                var lastLoggedProgress = ""
                val result = asrEngine.load(
                    context = this,
                    onProgress = { message ->
                        if (message != lastLoggedProgress) {
                            diagnostics.event("ASR_PROGRESS " + message)
                            lastLoggedProgress = message
                        }
                        mainHandler.post { asrInfoView.text = "Модель: " + message }
                    },
                    onStage = { stage ->
                        diagnostics.stage(stage)
                        if (stage.startsWith("native_recognizer_create")) {
                            diagnostics.event("MEMORY_CHECKPOINT " + memorySnapshot())
                        }
                    }
                )
                asrLoadMs = result.modelLoadMs
                asrLoadResult = "Файлы: " +
                    "%.1f".format(Locale.US, result.modelBytes / 1_048_576.0) +
                    " MiB; recognizer: " + result.modelLoadMs + " мс"
                diagnostics.save("asr_load_result", asrLoadResult)
                diagnostics.saveLong("asr_load_ms", asrLoadMs)
                diagnostics.stage("asr_ready")
                mainHandler.post {
                    asrInfoView.text = "Модель готова\n" + asrLoadResult
                    setStatus("Rioplatense ASR загружен и готов к офлайн-распознаванию")
                    refreshReport()
                    onReady?.invoke()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("ASR_LOAD", error)
                asrLoadResult = "Ошибка загрузки: " +
                    (error.message ?: error.javaClass.simpleName)
                diagnostics.save("asr_load_result", asrLoadResult)
                diagnostics.stage("asr_load_failed_" + error.javaClass.simpleName)
                if (error is VirtualMachineError || error is ThreadDeath) throw error
                mainHandler.post {
                    asrInfoView.text = asrLoadResult
                    setStatus("Не удалось подготовить ASR-модель")
                    refreshReport()
                }
            }
        }
    }

    private fun prepareRussianAsr(onReady: (() -> Unit)? = null) {
        if (russianAsrEngine.isLoaded()) {
            setStatus("Русский ASR уже загружен")
            onReady?.invoke()
            return
        }
        diagnostics.stage("ru_asr_load_requested")
        setStatus("Проверка файлов и подготовка русской ASR-модели...")
        russianAsrInfoView.text = "Русская модель: загрузка началась"
        worker.execute {
            try {
                // Keep only one ASR model and no neural TTS resident during recognition.
                asrEngine.close()
                englishAsrEngine.close()
                supertonicTtsEngine.close()
                var lastLoggedProgress = ""
                val result = russianAsrEngine.load(
                    context = this,
                    onProgress = { message ->
                        if (message != lastLoggedProgress) {
                            diagnostics.event("RU_ASR_PROGRESS " + message)
                            lastLoggedProgress = message
                        }
                        mainHandler.post {
                            russianAsrInfoView.text = "Русская модель: " + message
                        }
                    },
                    onStage = { stage ->
                        diagnostics.stage("ru_" + stage)
                        if (stage.startsWith("native_recognizer_create")) {
                            diagnostics.event("RU_ASR_MEMORY_CHECKPOINT " + memorySnapshot())
                        }
                    }
                )
                val summary = "Файлы: " +
                    "%.1f".format(Locale.US, result.modelBytes / 1_048_576.0) +
                    " MiB; recognizer: " + result.modelLoadMs + " мс"
                diagnostics.save("ru_asr_load_result", summary)
                diagnostics.saveLong("ru_asr_load_ms", result.modelLoadMs)
                diagnostics.stage("ru_asr_ready")
                mainHandler.post {
                    russianAsrInfoView.text = "Русская модель готова\n" + summary
                    setStatus("Русский ASR загружен. Распознавание работает офлайн.")
                    refreshReport()
                    onReady?.invoke()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("RU_ASR_LOAD", error)
                diagnostics.save(
                    "ru_asr_load_result",
                    "Ошибка загрузки: " + (error.message ?: error.javaClass.simpleName)
                )
                diagnostics.stage("ru_asr_load_failed_" + error.javaClass.simpleName)
                if (error is VirtualMachineError || error is ThreadDeath) throw error
                mainHandler.post {
                    russianAsrInfoView.text =
                        "Ошибка загрузки русской модели: " +
                            (error.message ?: error.javaClass.simpleName)
                    setStatus("Не удалось подготовить русскую ASR-модель")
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
                micResult = describePcmSignal(pcm, "ASR capture")
                diagnostics.save("mic_result", micResult)
                diagnostics.event("ASR_AUDIO_CAPTURE " + micResult)
                mainHandler.post { micResultView.text = "Результат: " + micResult }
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
                diagnostics.save("asr_run_result", asrRunResult)
                diagnostics.saveLong("asr_inference_ms", asrInferenceMs)
                diagnostics.saveDouble("asr_rtf", asrRtf)
                diagnostics.stage("asr_transcription_completed")
                mainHandler.post {
                    asrResultView.text = asrRunResult
                    setStatus("Rioplatense ASR завершил локальное распознавание")
                    refreshReport()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("ASR_INFERENCE", error)
                asrRunResult = "Ошибка ASR: " +
                    (error.message ?: error.javaClass.simpleName)
                diagnostics.save("asr_run_result", asrRunResult)
                diagnostics.stage("asr_inference_failed_" + error.javaClass.simpleName)
                if (error is VirtualMachineError || error is ThreadDeath) throw error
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
                diagnostics.save("mic_result", micResult)
                diagnostics.event("MIC_TEST " + micResult)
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

    private fun describePcmSignal(pcm: ShortArray, source: String): String {
        if (pcm.isEmpty()) return source + ": empty audio buffer"
        var sumSquares = 0.0
        var peak = 0
        for (sample in pcm) {
            val value = sample.toInt()
            val magnitude = kotlin.math.abs(value)
            if (magnitude > peak) peak = magnitude
            sumSquares += value.toDouble() * value.toDouble()
        }
        val rms = sqrt(sumSquares / pcm.size)
        val rmsDbfs = if (rms > 0.0) 20.0 * log10(rms / 32768.0) else -120.0
        val peakDbfs = if (peak > 0) 20.0 * log10(peak / 32768.0) else -120.0
        val durationMs = pcm.size * 1000L / 16_000
        return source + ": samples=" + pcm.size +
            "; duration=" + durationMs + " ms" +
            "; RMS=" + "%.0f".format(Locale.US, rms) +
            " (" + "%.1f".format(Locale.US, rmsDbfs) + " dBFS)" +
            "; peak=" + peak +
            " (" + "%.1f".format(Locale.US, peakDbfs) + " dBFS)"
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
            diagnostics.save("cpu_result", cpuResult)
            diagnostics.event("CPU_TEST " + cpuResult)
            mainHandler.post {
                cpuResultView.text = "Результат: " + cpuResult
                setStatus("CPU microbenchmark завершён")
                refreshReport()
            }
        }
    }

    private fun appVersionCode(): Long {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return info.longVersionCode
        @Suppress("DEPRECATION")
        val legacyCode = info.versionCode
        return legacyCode.toLong()
    }

    private fun signingCertificateSha256(): String {
        return try {
            val certificateBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val info = packageManager.getPackageInfo(
                    packageName,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                )
                val signing = info.signingInfo ?: return "unavailable"
                val signatures = if (signing.hasMultipleSigners()) {
                    signing.apkContentsSigners
                } else {
                    signing.signingCertificateHistory
                }
                signatures.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                val legacyInfo = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                val legacySignatures = legacyInfo.signatures
                legacySignatures?.firstOrNull()?.toByteArray()
            } ?: return "unavailable"
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(certificateBytes)
            digest.joinToString(":") { "%02X".format(it) }
        } catch (error: Exception) {
            "error: " + (error.message ?: error.javaClass.simpleName)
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
            append("RAM SKU: ").append(memory.totalMem / (1024 * 1024)).append(" MiB (physical total reported by Android)\n")
            append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("Build: ").append(Build.DEVICE).append(" / ").append(Build.HARDWARE).append('\n')
            append("ABI: ").append(Build.SUPPORTED_ABIS.joinToString()).append('\n')
            append("CPU cores: ").append(Runtime.getRuntime().availableProcessors()).append('\n')
            val packageInfo = packageManager.getPackageInfo(packageName, 0)
            append("App package: ").append(packageName).append('\n')
            append("App version: ").append(packageInfo.versionName).append('\n')
            append("App versionCode: ").append(appVersionCode()).append('\n')
            append("Signing certificate SHA-256: ").append(signingCertificateSha256()).append('\n')
            append("Language pair: ").append(currentLanguagePair).append('\n')
            append("Java heap max/total/free: ")
                .append(Runtime.getRuntime().maxMemory() / (1024 * 1024)).append("/")
                .append(Runtime.getRuntime().totalMemory() / (1024 * 1024)).append("/")
                .append(Runtime.getRuntime().freeMemory() / (1024 * 1024)).append(" MiB\n")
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
            append("sherpa-onnx Spanish: ").append(if (asrEngine.isLoaded()) "loaded" else "not loaded").append('\n')
            append("Russian ASR model: ")
                .append(diagnostics.saved("ru_asr_load_result", "not loaded")).append('\n')
            append("Russian ASR load ms: ")
                .append(diagnostics.savedLong("ru_asr_load_ms", -1L)).append('\n')
            append("Russian ASR result: ")
                .append(diagnostics.saved("ru_asr_run_result", "not tested")).append('\n')
            append("Russian ASR audio ms: ")
                .append(diagnostics.savedLong("ru_asr_audio_ms", -1L)).append('\n')
            append("Russian ASR inference ms: ")
                .append(diagnostics.savedLong("ru_asr_inference_ms", -1L)).append('\n')
            val ruRtf = diagnostics.savedDouble("ru_asr_rtf", -1.0)
            append("Russian ASR RTF: ")
                .append(if (ruRtf >= 0.0) "%.3f".format(Locale.US, ruRtf) else "not tested")
                .append('\n')
            append("sherpa-onnx Russian: ").append(if (russianAsrEngine.isLoaded()) "loaded" else "not loaded").append('\n')
            append("English ASR model: ").append(diagnostics.saved("en_asr_load_result", "not loaded")).append('\n')
            append("English ASR loaded: ").append(englishAsrEngine.isLoaded()).append('\n')
            append("English ASR load ms: ").append(diagnostics.savedLong("en_asr_load_ms", -1L)).append('\n')
            append("English ASR model files: ").append(englishAsrEngine.modelDiskBytes(this@MainActivity)).append(" bytes\n")
            append("Silero VAD loaded: ").append(vadEngine.isLoaded()).append('\n')
            append("Silero VAD model files: ").append(vadEngine.modelDiskBytes(this@MainActivity)).append(" bytes\n")
            append("Supertonic TTS loaded: ").append(supertonicTtsEngine.isLoaded()).append('\n')
            append("Supertonic TTS model files: ").append(supertonicTtsEngine.modelDiskBytes(this@MainActivity)).append(" bytes\n")
            append("Voice capture active: ").append(voiceCaptureActive).append('\n')
            append("Current ASR stage: ").append(diagnostics.currentStage()).append('\n')
            append("Previous unexpected exit: ").append(diagnostics.previousInterruption()).append('\n')
            append("Last Java/Kotlin exception: ").append(diagnostics.lastException()).append('\n')
            val modelDir = asrEngine.modelDirectory(this@MainActivity)
            append("Model directory exists: ").append(modelDir.exists()).append('\n')
            append("Model files total: ").append(asrEngine.modelDiskBytes(this@MainActivity)).append(" bytes\n")
            if (modelDir.exists()) {
                modelDir.walkTopDown().filter { it.isFile }.forEach {
                    append("Model file: ").append(it.name).append(" / ").append(it.length()).append(" bytes\n")
                }
            }
            val ruModelDir = russianAsrEngine.modelDirectory(this@MainActivity)
            append("Russian model directory exists: ").append(ruModelDir.exists()).append('\n')
            append("Russian model files total: ")
                .append(russianAsrEngine.modelDiskBytes(this@MainActivity)).append(" bytes\n")
            if (ruModelDir.exists()) {
                ruModelDir.walkTopDown().filter { it.isFile }.forEach {
                    append("Russian model file: ").append(it.name).append(" / ")
                        .append(it.length()).append(" bytes\n")
                }
            }
            append("App data free: ").append(filesDir.usableSpace / (1024 * 1024)).append(" MiB\n")
            append("App cache bytes: ").append(folderSize(cacheDir)).append('\n')
            val nativeDir = File(applicationInfo.nativeLibraryDir)
            val extractNative = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_EXTRACT_NATIVE_LIBS) != 0
            append("Native library extraction enabled: ").append(extractNative).append('\n')
            append("Native library directory: ").append(nativeDir.absolutePath).append('\n')
            append("Native library directory exists: ").append(nativeDir.isDirectory).append('\n')
            val abi = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" || it == "armeabi-v7a" || it == "armeabi" }
            if (abi != null) {
                val apk = File(applicationInfo.sourceDir)
                append("Checking native libraries inside APK: ").append(apk.name).append('\n')
                try {
                    java.util.zip.ZipFile(apk).use { zip ->
                        listOf("libonnxruntime.so", "libsherpa-onnx-c-api.so", "libsherpa-onnx-cxx-api.so", "libsherpa-onnx-jni.so")
                            .forEach { library ->
                                val entry = zip.getEntry("lib/" + abi + "/" + library)
                                append("APK native lib ").append(library).append(": ")
                                    .append(if (entry != null) entry.size.toString() + " bytes" else "MISSING")
                                    .append('\n')
                            }
                    }
                } catch (error: Exception) {
                    append("APK native library inspection failed: ").append(error.message).append('\n')
                }
            }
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

    private fun fullDiagnosticText(): String {
        refreshReport()
        return reportView.text.toString() +
            "\n\n=== PERSISTENT EVENT LOG (last 12 KB) ===\n" +
            diagnostics.logTail(24_000) +
            "\n\n=== LAST EXCEPTION ===\n" + diagnostics.lastException()
    }

    private fun copyReport() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(
            ClipData.newPlainText("Nyx Translator diagnostics", fullDiagnosticText())
        )
        setStatus("Полная диагностика скопирована")
    }

    private fun shareReport() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_SUBJECT,
                "Nyx Translator " + packageManager.getPackageInfo(packageName, 0).versionName + " diagnostics"
            )
            putExtra(Intent.EXTRA_TEXT, fullDiagnosticText())
        }
        startActivity(Intent.createChooser(intent, "Отправить диагностику"))
    }

    private fun confirmModelCleanup() {
        val bytes = asrEngine.modelDiskBytes(this)
        AlertDialog.Builder(this)
            .setTitle("Удалить скачанную ASR-модель?")
            .setMessage(
                "Будут удалены файлы модели и временные файлы загрузки. " +
                    "Можно освободить примерно " +
                    "%.1f MiB".format(Locale.US, bytes / 1_048_576.0) +
                    ". Журнал диагностики останется."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                diagnostics.event("model_cleanup_requested")
                setStatus("Удаление модели...")
                worker.execute {
                    try {
                        asrEngine.close()
                        val modelDir = asrEngine.modelDirectory(this)
                        val removed = if (modelDir.exists()) modelDir.deleteRecursively() else true
                        val cachedBytes = folderSize(cacheDir)
                        cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                        diagnostics.save("asr_load_result", "Модель удалена пользователем")
                        diagnostics.saveLong("asr_load_ms", -1L)
                        diagnostics.save("asr_run_result", "ASR ещё не проверялся")
                        diagnostics.saveLong("asr_inference_ms", -1L)
                        diagnostics.saveDouble("asr_rtf", -1.0)
                        diagnostics.stage("model_cleanup_completed")
                        diagnostics.event("MODEL_CLEANUP removed=" + removed + "; cache_bytes_before=" + cachedBytes)
                        asrLoadResult = "Модель удалена; освобождено около " +
                            "%.1f MiB".format(Locale.US, bytes / 1_048_576.0)
                        asrLoadMs = -1L
                        asrRunResult = "ASR ещё не проверялся"
                        asrInferenceMs = -1L
                        asrRtf = -1.0
                        mainHandler.post {
                            asrInfoView.text = asrLoadResult
                            asrResultView.text = "Результат: " + asrRunResult
                            setStatus(if (removed) "Файлы модели удалены" else "Не все файлы удалось удалить")
                            refreshReport()
                        }
                    } catch (error: Throwable) {
                        diagnostics.recordFailure("MODEL_CLEANUP", error)
                        mainHandler.post { setStatus("Ошибка очистки: " + error.message) }
                    }
                }
            }
            .show()
    }

    private fun folderSize(directory: File): Long {
        if (!directory.exists()) return 0L
        return directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun confirmEnglishModelCleanup() {
        val bytes = englishAsrEngine.modelDiskBytes(this)
        AlertDialog.Builder(this)
            .setTitle("Удалить English ASR?")
            .setMessage("Освободится примерно " +
                "%.1f MiB".format(Locale.US, bytes / 1_048_576.0) +
                ". Модели русского и испанского распознавания останутся.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                worker.execute {
                    englishAsrEngine.close()
                    val directory = englishAsrEngine.modelDirectory(this)
                    val removed = !directory.exists() || directory.deleteRecursively()
                    diagnostics.save("en_asr_load_result", "Удалено пользователем")
                    diagnostics.event("EN_ASR_CLEANUP removed=" + removed)
                    mainHandler.post {
                        englishAsrInfoView.text = "English ASR удалён"
                        setStatus(if (removed) "English ASR удалён" else "Не все файлы удалены")
                        refreshReport()
                    }
                }
            }.show()
    }

    private fun confirmVadCleanup() {
        val bytes = vadEngine.modelDiskBytes(this)
        AlertDialog.Builder(this)
            .setTitle("Удалить Silero VAD?")
            .setMessage("Освободится примерно " +
                "%.1f MiB".format(Locale.US, bytes / 1_048_576.0) + ".")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                worker.execute {
                    vadEngine.close()
                    val directory = vadEngine.modelDirectory(this)
                    val removed = !directory.exists() || directory.deleteRecursively()
                    diagnostics.event("VAD_CLEANUP removed=" + removed)
                    mainHandler.post {
                        vadInfoView.text = "Silero VAD удалён"
                        setStatus(if (removed) "VAD-модель удалена" else "Не все файлы удалены")
                        refreshReport()
                    }
                }
            }.show()
    }

    private fun confirmSupertonicCleanup() {
        val bytes = supertonicTtsEngine.modelDiskBytes(this)
        AlertDialog.Builder(this)
            .setTitle("Удалить Supertonic 3?")
            .setMessage("Освободится примерно " +
                "%.1f MiB".format(Locale.US, bytes / 1_048_576.0) +
                ". Системный голос es-AR останется доступен.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                worker.execute {
                    supertonicTtsEngine.close()
                    val directory = supertonicTtsEngine.modelDirectory(this)
                    val removed = !directory.exists() || directory.deleteRecursively()
                    diagnostics.event("SUPERTONIC_CLEANUP removed=" + removed)
                    mainHandler.post {
                        neuralTtsInfoView.text = "Supertonic 3 удалён"
                        setStatus(if (removed) "Нейроголос удалён" else "Не все файлы удалены")
                        refreshReport()
                    }
                }
            }.show()
    }

    private fun confirmRussianModelCleanup() {
        val bytes = russianAsrEngine.modelDiskBytes(this)
        AlertDialog.Builder(this)
            .setTitle("Удалить русскую ASR-модель?")
            .setMessage(
                "Будут удалены файлы русской модели и незавершённые загрузки. " +
                    "Можно освободить примерно " +
                    "%.1f MiB".format(Locale.US, bytes / 1_048_576.0) +
                    ". Испанская ASR-модель и пакеты перевода останутся."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                setStatus("Удаление русской ASR-модели...")
                worker.execute {
                    try {
                        russianAsrEngine.close()
                        val modelDir = russianAsrEngine.modelDirectory(this)
                        val removed = if (modelDir.exists()) modelDir.deleteRecursively() else true
                        diagnostics.save("ru_asr_load_result", "Модель удалена пользователем")
                        diagnostics.saveLong("ru_asr_load_ms", -1L)
                        diagnostics.save("ru_asr_run_result", "Русский ASR ещё не проверялся")
                        diagnostics.saveLong("ru_asr_audio_ms", -1L)
                        diagnostics.saveLong("ru_asr_inference_ms", -1L)
                        diagnostics.saveDouble("ru_asr_rtf", -1.0)
                        diagnostics.stage("ru_asr_cleanup_completed")
                        diagnostics.event("RU_MODEL_CLEANUP removed=" + removed)
                        mainHandler.post {
                            russianAsrInfoView.text = "Русская ASR-модель удалена"
                            russianAsrResultView.text = "Русский ASR ещё не проверялся"
                            setStatus(
                                if (removed) "Файлы русской модели удалены"
                                else "Не все файлы русской модели удалось удалить"
                            )
                            refreshReport()
                        }
                    } catch (error: Throwable) {
                        diagnostics.recordFailure("RU_MODEL_CLEANUP", error)
                        mainHandler.post {
                            setStatus("Ошибка очистки русской модели: " + error.message)
                        }
                    }
                }
            }
            .show()
    }

    private fun memorySnapshot(): String {
        val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memory)
        val pss = Debug.MemoryInfo()
        Debug.getMemoryInfo(pss)
        val runtime = Runtime.getRuntime()
        return "avail=" + memory.availMem / (1024 * 1024) +
            "MiB; appPss=" + pss.totalPss + "KB; javaHeap=" +
            runtime.totalMemory() / (1024 * 1024) + "/" +
            runtime.maxMemory() / (1024 * 1024) + "MiB"
    }

    private fun restoreSavedResults() {
        micResult = diagnostics.saved("mic_result", micResult)
        cpuResult = diagnostics.saved("cpu_result", cpuResult)
        ttsResult = diagnostics.saved("tts_result", ttsResult)
        selectedVoiceDescription = diagnostics.saved("tts_voice", selectedVoiceDescription)
        asrLoadResult = diagnostics.saved("asr_load_result", asrLoadResult)
        asrRunResult = diagnostics.saved("asr_run_result", asrRunResult)
        asrLoadMs = diagnostics.savedLong("asr_load_ms", asrLoadMs)
        asrInferenceMs = diagnostics.savedLong("asr_inference_ms", asrInferenceMs)
        asrRtf = diagnostics.savedDouble("asr_rtf", asrRtf)
    }

    private fun installCrashHandler() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                diagnostics.recordFailure("UNCAUGHT thread=" + thread.name, error)
                diagnostics.stage("uncaught_exception_" + error.javaClass.simpleName)
            } catch (_: Throwable) {
            }
            previousHandler?.uncaughtException(thread, error)
        }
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
        diagnostics.stage("activity_destroyed")
        diagnostics.endSession()
        stopVoiceCaptureRequested = true
        supertonicTtsEngine.stop()
        tts?.stop()
        tts?.shutdown()
        translationEngine.close()
        vadEngine.close()
        supertonicTtsEngine.close()
        asrEngine.close()
        russianAsrEngine.close()
        englishAsrEngine.close()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_MIC = 4102
    }
}
