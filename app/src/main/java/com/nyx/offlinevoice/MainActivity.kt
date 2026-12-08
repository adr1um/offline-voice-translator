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
import android.graphics.drawable.GradientDrawable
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    // Loading models on a separate executor lets AudioRecord start immediately.
    private val modelLoader = Executors.newSingleThreadExecutor()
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
    private val russianStreamingAsrEngine = RussianStreamingAsrEngine()
    private val spokenLanguageIdentifier = SpokenLanguageIdentifierEngine()
    private val englishAsrEngine = EnglishAsrEngine()
    private val vadEngine = VadEngine()
    private val supertonicTtsEngine = SupertonicTtsEngine()
    private val translationEngine = OfflineTranslationEngine()
    private var currentLanguagePair = "ru-es"
    private var sourceIsRussian = true
    private var autoDetectLanguage = true
    @Volatile private var autoDetectedLanguage: String? = null
    @Volatile private var autoDetectionError: String? = null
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
    private lateinit var reverseVoiceInputButton: Button
    private lateinit var stopButton: Button
    private lateinit var voiceOutputCheckBox: CheckBox
    @Volatile private var activeTurnId: Long = 0L
    @Volatile private var voiceSessionServiceStarted = false
    private data class CapturedSpeech(
        val pcm: ShortArray,
        val streamingText: String?,
        val streamingInferenceMs: Long,
        val detectedLanguage: String?,
    )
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
        sourceIsRussian = diagnostics.saved("direction_source_ru", "true").toBoolean()
        autoDetectLanguage = diagnostics.saved("auto_language_detection", "true").toBoolean()
        continuousModeCheckBox.isChecked =
            diagnostics.saved("continuous_listening", "false").toBoolean()
        updateDirectionUi()
        val storedModelBytes = asrEngine.modelDiskBytes(this)
        if (storedModelBytes > 0L) {
            asrInfoView.text = "Файлы модели уже на диске: " +
                "%.1f".format(Locale.US, storedModelBytes / 1_048_576.0) +
                " MiB. Нажми «Загрузить ASR из файлов», повторной загрузки быть не должно."
        }
        val storedRussianModelBytes = russianStreamingAsrEngine.modelDiskBytes(this)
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
        val bg = Color.rgb(11, 16, 23)
        val surface = Color.rgb(23, 32, 44)
        val accent = Color.rgb(116, 238, 207)
        val white = Color.rgb(239, 245, 250)
        val muted = Color.rgb(151, 168, 188)

        window.statusBarColor = bg
        window.navigationBarColor = bg
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }
        setContentView(shell)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(12))
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(text("NYX", 23, accent, true))
        brand.addView(text("OFFLINE TRANSLATOR", 9, muted, true))
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(text("ОФЛАЙН", 10, accent, true).apply {
            setPadding(dp(11), dp(7), dp(11), dp(7))
            background = roundedBackground(surface, dp(14))
        })
        shell.addView(header)

        languagePairButton = actionButton("Пара: RU  ↔  ES-AR", ::toggleLanguagePair).apply {
            textSize = 14f
            setTextColor(bg)
            background = roundedBackground(accent, dp(13))
        }
        shell.addView(languagePairButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { bottomMargin = dp(8) })

        directionView = actionButton("Я говорю: Русский  →  Español (Argentina)", ::toggleDirection).apply {
            textSize = 14f
            setTextColor(white)
            background = roundedBackground(surface, dp(13), Color.rgb(52, 69, 87))
        }
        shell.addView(directionView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
        ).apply { bottomMargin = dp(8) })

        statusView = panelText("Готов к разговору")
        statusView.textSize = 12f
        statusView.setTextColor(accent)
        shell.addView(statusView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, -2
        ).apply { bottomMargin = dp(8) })

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        scroll.addView(body)
        shell.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        sourceLabelView = text("ОРИГИНАЛ · РУССКИЙ", 10, muted, true).apply {
            setPadding(dp(2), dp(8), 0, dp(5))
        }
        body.addView(sourceLabelView)

        inputView = EditText(this).apply {
            setTextColor(white)
            setHintTextColor(Color.rgb(115, 132, 151))
            hint = "Говори или введи текст…"
            textSize = 18f
            minLines = 3
            maxLines = 5
            gravity = Gravity.TOP or Gravity.START
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = roundedBackground(surface, dp(13), Color.rgb(48, 64, 82))
        }
        body.addView(inputView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, -2
        ).apply { bottomMargin = dp(8) })

        body.addView(actionButton("ПЕРЕВЕСТИ ТЕКСТ", ::translateAndSpeak).apply {
            textSize = 13f
            setTextColor(bg)
            background = roundedBackground(accent, dp(12))
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { bottomMargin = dp(12) })

        body.addView(text("ПЕРЕВОД", 10, muted, true).apply {
            setPadding(dp(2), dp(2), 0, dp(5))
        })
        outputView = text("Перевод появится здесь", 22, white, true).apply {
            setPadding(dp(14), dp(16), dp(14), dp(16))
            background = roundedBackground(surface, dp(13), Color.rgb(48, 64, 82))
            minHeight = dp(112)
            gravity = Gravity.CENTER_VERTICAL
        }
        body.addView(outputView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, -2
        ).apply { bottomMargin = dp(8) })

        val resultActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        resultActions.addView(actionButton("Озвучить", ::speakCurrentTranslation),
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(5) })
        resultActions.addView(actionButton("Очистить", ::clearConversation),
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(5) })
        body.addView(resultActions)

        body.addView(actionButton("Настройки и диагностика  ▾", ::toggleDebugPanel).apply {
            textSize = 12f
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        ).apply { topMargin = dp(12) })

        debugContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(11), dp(8), dp(11), dp(10))
            background = roundedBackground(surface, dp(13), Color.rgb(48, 64, 82))
        }
        body.addView(debugContainer)

        voiceOutputCheckBox = CheckBox(this).apply {
            text = "Автоматически озвучивать перевод"
            textSize = 13f
            setTextColor(white)
            buttonTintList = android.content.res.ColorStateList.valueOf(accent)
            isChecked = diagnostics.saved("speak_translation", "true").toBoolean()
            setOnCheckedChangeListener { _, checked ->
                diagnostics.save("speak_translation", checked.toString())
                setStatus(if (checked) "Автоозвучка включена" else "Автоозвучка выключена")
            }
        }
        debugContainer.addView(voiceOutputCheckBox)

        continuousModeCheckBox = CheckBox(this).apply {
            text = "Автоматически слушать следующую реплику"
            textSize = 13f
            setTextColor(white)
            buttonTintList = android.content.res.ColorStateList.valueOf(accent)
            isChecked = diagnostics.saved("continuous_listening", "false").toBoolean()
            setOnCheckedChangeListener { _, checked ->
                diagnostics.save("continuous_listening", checked.toString())
                setStatus(if (checked) "Повторное прослушивание включено" else "Повторное прослушивание выключено")
                if (!checked) stopVoiceSessionService()
            }
        }
        debugContainer.addView(continuousModeCheckBox)
        debugContainer.addView(panelText(
            "При первом использовании нужен интернет для загрузки речевой и переводческой моделей. После загрузки перевод работает на устройстве."
        ))

        section(debugContainer, "РАСПОЗНАВАНИЕ")
        asrInfoView = panelText("ES-AR: модель ещё не загружена")
        debugContainer.addView(asrInfoView)
        asrResultView = panelText("Последнее распознавание ES-AR: нет данных")
        debugContainer.addView(asrResultView)
        russianAsrInfoView = panelText("Русская модель ещё не загружена")
        debugContainer.addView(russianAsrInfoView)
        russianAsrResultView = panelText("Последнее распознавание RU: нет данных")
        debugContainer.addView(russianAsrResultView)
        englishAsrInfoView = panelText("English-модель ещё не загружена")
        debugContainer.addView(englishAsrInfoView)
        vadInfoView = panelText("Автозавершение по уровню микрофона. Silero VAD не обязателен.")
        debugContainer.addView(vadInfoView)
        micResultView = panelText("Уровень микрофона ещё не измерялся")
        debugContainer.addView(micResultView)
        debugContainer.addView(actionButton("Проверить микрофон", ::startMicrophoneTest))

        section(debugContainer, "ОЗВУЧИВАНИЕ")
        neuralTtsInfoView = panelText("Автономный голос загружается при первой озвучке")
        debugContainer.addView(neuralTtsInfoView)
        ttsInfoView = panelText("Проверка системного голоса…")
        debugContainer.addView(ttsInfoView)
        ttsResultView = panelText(ttsResult)
        debugContainer.addView(ttsResultView)

        section(debugContainer, "ПАМЯТЬ И ОТЧЁТ")
        reportView = panelText("")
        debugContainer.addView(reportView)
        cpuResultView = panelText("CPU benchmark не запускался")
        debugContainer.addView(cpuResultView)
        debugContainer.addView(actionButton("Обновить отчёт", ::refreshReport))
        debugContainer.addView(actionButton("Подготовить языковые пакеты перевода", ::prepareTranslation))
        debugContainer.addView(actionButton("Скопировать диагностику", ::copyReport))
        debugContainer.addView(actionButton("Поделиться диагностикой", ::shareReport))

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        voiceInputButton = actionButton("НАЧАТЬ ГОВОРИТЬ", {
            startVoiceTranslationFrom(sourceIsRussian)
        }).apply {
            textSize = 15f
            setTextColor(bg)
            background = roundedBackground(accent, dp(15))
            minHeight = dp(66)
        }
        reverseVoiceInputButton = voiceInputButton
        stopButton = voiceInputButton
        footer.addView(voiceInputButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(66)
        ))
        shell.addView(footer)
        updateDirectionUi()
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
        invalidateCurrentTurn()
        currentLanguagePair = if (currentLanguagePair == "ru-es") "ru-en" else "ru-es"
        sourceIsRussian = true
        updateDirectionUi()
        inputView.setText("")
        outputView.text = "Перевод появится здесь"
        lastTranslatedText = ""
        diagnostics.save("language_pair", currentLanguagePair)
        diagnostics.save("direction_source_ru", "true")
        setStatus(if (currentLanguagePair == "ru-es") {
            "Выбрана пара русский ↔ аргентинский испанский"
        } else {
            "Выбрана пара русский ↔ английский"
        })
    }

    private fun toggleDirection() {
        invalidateCurrentTurn()
        when {
            autoDetectLanguage -> {
                autoDetectLanguage = false
                sourceIsRussian = true
            }
            sourceIsRussian -> sourceIsRussian = false
            else -> {
                autoDetectLanguage = true
                sourceIsRussian = true
            }
        }
        diagnostics.save("auto_language_detection", autoDetectLanguage.toString())
        diagnostics.save("direction_source_ru", sourceIsRussian.toString())
        updateDirectionUi()
        outputView.text = "Перевод появится здесь"
        lastTranslatedText = ""
        setStatus(if (autoDetectLanguage) {
            "Автоопределение включено: русский, аргентинский испанский или английский"
        } else {
            "Направление: " + sourceLanguageName() + " → " + targetLanguageName()
        })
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

    private fun sourceLanguageName(): String = if (autoDetectLanguage) {
        "авто (русский / аргентинский испанский / английский)"
    } else when (sourceLanguageCode()) {
        "ru" -> "русский"
        "en" -> "английский"
        else -> "аргентинский испанский"
    }
    private fun targetLanguageName(): String = if (autoDetectLanguage) {
        "автоматически"
    } else when (targetLanguageCode()) {
        "ru" -> "русский"
        "en" -> "английский"
        else -> "аргентинский испанский"
    }
    private fun updateDirectionUi() {
        if (!::directionView.isInitialized) return
        languagePairButton.text = if (currentLanguagePair == "ru-es") {
            "Перевод с русского: ES-AR"
        } else {
            "Перевод с русского: EN"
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
        directionView.text = if (autoDetectLanguage) {
            "Автоязык: RU  /  ES-AR  /  EN   ⇄"
        } else {
            "Я говорю: $source  →  $target   ⇄"
        }
        sourceLabelView.text = if (autoDetectLanguage) {
            "ОРИГИНАЛ · АВТОЯЗЫК"
        } else {
            "ОРИГИНАЛ · $source"
        }
        voiceInputButton.text = if (voiceCaptureActive) {
            "СЛУШАЮ…  НАЖМИ, ЧТОБЫ ОСТАНОВИТЬ"
        } else if (autoDetectLanguage) {
            "НАЧАТЬ ГОВОРИТЬ · АВТОЯЗЫК"
        } else {
            "НАЧАТЬ ГОВОРИТЬ · $source"
        }
        voiceInputButton.isEnabled = true
        voiceInputButton.setTextColor(Color.rgb(10, 14, 20))
        voiceInputButton.background = roundedBackground(
            if (voiceCaptureActive) Color.rgb(255, 190, 112) else Color.rgb(116, 238, 207),
            dp(15),
        )
    }
    private fun toggleDebugPanel() {
        if (!::debugContainer.isInitialized) return
        debugContainer.visibility =
            if (debugContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (debugContainer.visibility == View.VISIBLE) refreshReport()
    }

    private fun clearConversation() {
        invalidateCurrentTurn()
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
        translateAndSpeak(sourceLanguageCode(), targetLanguageCode())
    }

    private fun translateAndSpeak(source: String, target: String) {
        val original = inputView.text?.toString()?.trim().orEmpty()
        if (original.isBlank()) {
            setStatus("Сначала введи текст или надиктуй фразу")
            return
        }
        val turnId = activeTurnId + 1L
        activeTurnId = turnId
        diagnostics.save("last_source_text", original)
        setStatus("Подготовка локального перевода…")
        translationEngine.prepare(source, target)
            .addOnSuccessListener {
                if (turnId != activeTurnId) return@addOnSuccessListener
                setStatus("Перевод выполняется на устройстве…")
                translationEngine.translate(original)
                    .addOnSuccessListener { translated ->
                        if (turnId != activeTurnId) return@addOnSuccessListener
                        lastTranslatedText = translated
                        outputView.text = translated
                        diagnostics.save("last_translation", translated)
                        diagnostics.event("TRANSLATED $source-$target chars=" + original.length)
                        if (::voiceOutputCheckBox.isInitialized && voiceOutputCheckBox.isChecked) {
                            setStatus("Переведено локально")
                            speakTranslatedText(translated, target)
                        } else {
                            setStatus("Перевод готов. Автоматическая озвучка выключена.")
                            continueHandsFreeConversation()
                        }
                    }
                    .addOnFailureListener { error ->
                        if (turnId != activeTurnId) return@addOnFailureListener
                        diagnostics.recordFailure("TRANSLATION", error)
                        setStatus("Ошибка перевода: " + (error.message ?: error.javaClass.simpleName))
                        stopVoiceSessionService()
                    }
            }
            .addOnFailureListener { error ->
                if (turnId != activeTurnId) return@addOnFailureListener
                diagnostics.recordFailure("TRANSLATION_MODEL_DOWNLOAD", error)
                setStatus("Не удалось подготовить языковые пакеты: " + (error.message ?: error.javaClass.simpleName))
                stopVoiceSessionService()
            }
    }

    private fun targetLanguageForDetectedSource(source: String): String =
        if (source == "ru") {
            if (currentLanguagePair == "ru-es") "es" else "en"
        } else {
            "ru"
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
                    mainHandler.post {
                        setStatus("Системный es-AR TTS завершился ошибкой")
                        stopVoiceSessionService()
                    }
                }
            })
            if (engine.speak(value, TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.ERROR) {
                setStatus("Системный TTS вернул ошибку")
            }
            return
        }

        if (!supertonicTtsEngine.isLoaded()) {
            val turnId = activeTurnId
            prepareSupertonicTts {
                if (turnId == activeTurnId) speakTranslatedText(value, languageCode)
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
            isDestroyed
        ) {
            stopVoiceSessionService()
            return
        }
        if (voiceCaptureActive) return
        mainHandler.postDelayed({
            if (::continuousModeCheckBox.isInitialized &&
                continuousModeCheckBox.isChecked &&
                !isFinishing &&
                !isDestroyed &&
                !voiceCaptureActive
            ) {
                startVoiceTranslation()
            } else {
                stopVoiceSessionService()
            }
        }, 350L)
    }

    private fun startVoiceTranslationFrom(fromRussian: Boolean) {
        if (voiceCaptureActive) {
            stopCurrentTurn()
            return
        }
        sourceIsRussian = fromRussian
        updateDirectionUi()
        startVoiceTranslation()
    }

    private fun startVoiceSessionService() {
        if (voiceSessionServiceStarted) return
        try {
            val intent = Intent(this, VoiceSessionService::class.java).apply {
                action = VoiceSessionService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
            voiceSessionServiceStarted = true
            diagnostics.event("VOICE_FOREGROUND_SERVICE_STARTED")
        } catch (error: Exception) {
            voiceSessionServiceStarted = false
            diagnostics.recordFailure("VOICE_FOREGROUND_SERVICE_START", error)
            setStatus("Фоновая сессия недоступна: " +
                (error.message ?: error.javaClass.simpleName))
        }
    }

    private fun stopVoiceSessionService() {
        if (!voiceSessionServiceStarted) return
        try { stopService(Intent(this, VoiceSessionService::class.java)) } catch (_: Exception) {}
        voiceSessionServiceStarted = false
        diagnostics.event("VOICE_FOREGROUND_SERVICE_STOPPED")
    }

    private fun invalidateCurrentTurn() {
        activeTurnId += 1L
        stopVoiceCaptureRequested = true
        stopVoiceSessionService()
        try { tts?.stop() } catch (_: Exception) {}
        try { supertonicTtsEngine.stop() } catch (_: Exception) {}
    }

    private fun stopCurrentTurn() {
        val wasActive = voiceCaptureActive
        invalidateCurrentTurn()
        if (::continuousModeCheckBox.isInitialized && continuousModeCheckBox.isChecked) {
            continuousModeCheckBox.isChecked = false
        }
        diagnostics.event("STOP_REQUESTED active=" + wasActive)
        setStatus(if (wasActive) {
            "Остановка текущей реплики…"
        } else {
            "Воспроизведение и автоматическое продолжение остановлены"
        })
        updateDirectionUi()
    }

    private fun startVoiceTranslation() {
        if (voiceCaptureActive) {
            stopVoiceCaptureRequested = true
            setStatus("Завершаю текущую фразу…")
            return
        }
        if (!hasMicrophonePermission()) {
            requestMicrophonePermission()
            return
        }

        val sourceCode = if (autoDetectLanguage) "auto" else sourceLanguageCode()
        val turnId = activeTurnId + 1L
        activeTurnId = turnId
        voiceCaptureActive = true
        stopVoiceCaptureRequested = false
        autoDetectedLanguage = null
        autoDetectionError = null
        inputView.setText("")
        startVoiceSessionService()
        updateDirectionUi()

        // Do not wait for an ASR model before opening AudioRecord.
        if (sourceCode == "auto") {
            setStatus("Микрофон запускается. Определяю язык во время речи…")
            prepareLanguageIdentifier()
        } else {
            setStatus("Микрофон запускается. Подготавливаю распознавание параллельно…")
            prepareSourceAsr(sourceCode)
        }
        beginVadCapture(sourceCode, turnId)
    }

    private fun languageDisplayName(language: String): String = when (language) {
        "ru" -> "Русский"
        "es" -> "Español (Argentina)"
        "en" -> "English"
        else -> language
    }

    private fun normalizeDetectedLanguage(raw: String): String = when (
        raw.trim().lowercase(Locale.ROOT).substringBefore('-')
    ) {
        "ru", "rus", "russian" -> "ru"
        "es", "spa", "spanish" -> "es"
        "en", "eng", "english" -> "en"
        else -> error("Не удалось определить язык речи: $raw")
    }

    private fun isAsrLoaded(language: String): Boolean = when (language) {
        "ru" -> russianStreamingAsrEngine.isLoaded()
        "es" -> asrEngine.isLoaded()
        "en" -> englishAsrEngine.isLoaded()
        else -> false
    }

    private fun prepareLanguageIdentifier() {
        if (spokenLanguageIdentifier.isLoaded()) return
        diagnostics.stage("language_id_load_requested")
        modelLoader.execute {
            try {
                if (!spokenLanguageIdentifier.isLoaded()) {
                    val result = spokenLanguageIdentifier.load(
                        context = this,
                        onProgress = { message ->
                            diagnostics.event("LANGUAGE_ID_PROGRESS $message")
                            mainHandler.post {
                                if (voiceCaptureActive) setStatus(message)
                            }
                        },
                        onStage = { stage -> diagnostics.stage(stage) },
                    )
                    diagnostics.save("language_id_load_result", result.modelBytes.toString())
                    diagnostics.saveLong("language_id_load_ms", result.modelLoadMs)
                    diagnostics.stage("language_id_ready")
                }
            } catch (error: Throwable) {
                autoDetectionError = error.message ?: error.javaClass.simpleName
                diagnostics.recordFailure("LANGUAGE_ID_LOAD", error)
                mainHandler.post {
                    if (voiceCaptureActive) {
                        setStatus("Ошибка загрузки автоопределения: " +
                            (error.message ?: error.javaClass.simpleName))
                    }
                }
            }
        }
    }

    /** This function is called only on modelLoader, never on the AudioRecord thread. */
    private fun loadAsrModelBlocking(language: String) {
        if (isAsrLoaded(language)) return
        diagnostics.stage(language + "_asr_load_requested")
        when (language) {
            "ru" -> {
                asrEngine.close()
                russianAsrEngine.close()
                englishAsrEngine.close()
                supertonicTtsEngine.close()
                val result = russianStreamingAsrEngine.load(
                    context = this,
                    onProgress = { message ->
                        diagnostics.event("RU_STREAM_ASR_PROGRESS $message")
                        mainHandler.post { russianAsrInfoView.text = "Русская модель: $message" }
                    },
                    onStage = { stage -> diagnostics.stage(stage) },
                )
                val summary = "Потоковая модель: " +
                    "%.1f".format(Locale.US, result.modelBytes / 1_048_576.0) +
                    " MiB; запуск: " + result.modelLoadMs + " мс"
                diagnostics.save("ru_stream_asr_load_result", summary)
                diagnostics.saveLong("ru_stream_asr_load_ms", result.modelLoadMs)
                mainHandler.post {
                    russianAsrInfoView.text = "Русская потоковая модель готова\n" + summary
                }
            }
            "es" -> {
                russianStreamingAsrEngine.close()
                russianAsrEngine.close()
                englishAsrEngine.close()
                supertonicTtsEngine.close()
                val result = asrEngine.load(
                    context = this,
                    onProgress = { message ->
                        diagnostics.event("ES_ASR_PROGRESS $message")
                        mainHandler.post { asrInfoView.text = "ES-AR: $message" }
                    },
                    onStage = { stage -> diagnostics.stage(stage) },
                )
                val summary = "Файлы: " +
                    "%.1f".format(Locale.US, result.modelBytes / 1_048_576.0) +
                    " MiB; запуск: " + result.modelLoadMs + " мс"
                diagnostics.save("es_asr_load_result", summary)
                diagnostics.saveLong("es_asr_load_ms", result.modelLoadMs)
                mainHandler.post { asrInfoView.text = "ES-AR готова\n" + summary }
            }
            "en" -> {
                russianStreamingAsrEngine.close()
                russianAsrEngine.close()
                asrEngine.close()
                supertonicTtsEngine.close()
                val result = englishAsrEngine.load(
                    context = this,
                    onProgress = { message ->
                        diagnostics.event("EN_ASR_PROGRESS $message")
                        mainHandler.post { englishAsrInfoView.text = message }
                    },
                    onStage = { stage -> diagnostics.stage(stage) },
                )
                val summary = "Файлы: " +
                    "%.1f".format(Locale.US, result.modelBytes / 1_048_576.0) +
                    " MiB; запуск: " + result.modelLoadMs + " мс"
                diagnostics.save("en_asr_load_result", summary)
                diagnostics.saveLong("en_asr_load_ms", result.modelLoadMs)
                mainHandler.post { englishAsrInfoView.text = "English ready\n" + summary }
            }
            else -> error("Unsupported ASR language: $language")
        }
        diagnostics.stage(language + "_asr_ready")
    }

    private fun prepareAsrModel(language: String, onReady: (() -> Unit)? = null) {
        if (isAsrLoaded(language)) {
            onReady?.invoke()
            return
        }
        setStatus("Подготавливаю " + languageDisplayName(language) +
            " ASR параллельно с записью…")
        modelLoader.execute {
            try {
                loadAsrModelBlocking(language)
                mainHandler.post {
                    if (voiceCaptureActive) setStatus("Распознаватель готов. Запись продолжается.")
                    refreshReport()
                    onReady?.invoke()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure(language.uppercase(Locale.ROOT) + "_ASR_LOAD", error)
                mainHandler.post {
                    setStatus("Не удалось загрузить " + languageDisplayName(language) +
                        ": " + (error.message ?: error.javaClass.simpleName))
                    refreshReport()
                }
            }
        }
    }

    private fun detectLanguageAndLoad(pcm: ShortArray): String {
        return modelLoader.submit<String> {
            if (!spokenLanguageIdentifier.isLoaded()) {
                spokenLanguageIdentifier.load(
                    context = this,
                    onProgress = { message -> diagnostics.event("LANGUAGE_ID_PROGRESS $message") },
                    onStage = { stage -> diagnostics.stage(stage) },
                )
            }
            val detected = normalizeDetectedLanguage(
                spokenLanguageIdentifier.identify(pcm, 16_000)
            )
            autoDetectedLanguage = detected
            diagnostics.event("AUTO_LANGUAGE_DETECTED_AFTER_CAPTURE $detected")
            loadAsrModelBlocking(detected)
            detected
        }.get()
    }

    private fun transcribeCapturedSpeech(language: String, pcm: ShortArray): AsrResult =
        when (language) {
            "ru" -> russianStreamingAsrEngine.transcribe(pcm)
            "es" -> asrEngine.transcribe(pcm)
            "en" -> englishAsrEngine.transcribe(pcm)
            else -> error("Unsupported ASR language: $language")
        }

    private fun prepareSourceAsr(language: String, onReady: (() -> Unit)? = null) {
        if (language == "ru" || language == "es" || language == "en") {
            prepareAsrModel(language, onReady)
        } else {
            voiceCaptureActive = false
            updateDirectionUi()
            setStatus("Неизвестный исходный язык: " + language)
        }
    }
    private fun beginVadCapture(language: String, turnId: Long) {
        setStatus(if (language == "auto") {
            "Слушаю сразу. Говори на русском, аргентинском испанском или английском."
        } else {
            "Слушаю речь на языке: " + sourceLanguageName() + "."
        })
        worker.execute {
            try {
                if (turnId != activeTurnId) return@execute
                val captured = captureSpeech(
                    language = language,
                    onPartialText = { partial ->
                        mainHandler.post {
                            if (turnId == activeTurnId && partial.isNotBlank()) {
                                inputView.setText(partial)
                                inputView.setSelection(inputView.text.length)
                            }
                        }
                    },
                    onLanguageDetected = { detected ->
                        mainHandler.post {
                            if (turnId == activeTurnId) {
                                sourceLabelView.text = "ОРИГИНАЛ · " +
                                    languageDisplayName(detected).uppercase(Locale.ROOT)
                                setStatus("Определён язык: " + languageDisplayName(detected))
                            }
                        }
                    },
                    onAudioLevel = { level ->
                        mainHandler.post {
                            if (turnId == activeTurnId && voiceCaptureActive) setStatus(level)
                        }
                    },
                )
                val pcm = captured.pcm
                require(pcm.isNotEmpty()) { "Не удалось выделить речевую фразу" }
                if (turnId != activeTurnId) return@execute

                val recognizedLanguage = if (language == "auto") {
                    captured.detectedLanguage ?: autoDetectedLanguage ?: detectLanguageAndLoad(pcm)
                } else {
                    language
                }

                // The ASR may have finished loading only after the utterance ended.
                modelLoader.submit<Unit> {
                    loadAsrModelBlocking(recognizedLanguage)
                }.get()

                micResult = describePcmSignal(pcm, "voice speech segment")
                diagnostics.save("mic_result", micResult)
                val result = if (!captured.streamingText.isNullOrBlank()) {
                    val audioMs = pcm.size * 1000L / 16_000L
                    AsrResult(
                        text = captured.streamingText.trim(),
                        audioMs = audioMs,
                        inferenceMs = captured.streamingInferenceMs,
                        rtf = if (audioMs > 0L) captured.streamingInferenceMs.toDouble() / audioMs else 0.0,
                    )
                } else {
                    transcribeCapturedSpeech(recognizedLanguage, pcm)
                }
                val metric = buildString {
                    append("Распознано символов: ").append(result.text.length)
                    append("\nДлительность: ").append(result.audioMs).append(" мс")
                    append("\nASR inference: ").append(result.inferenceMs).append(" мс")
                    append("\nRTF: ").append("%.3f".format(Locale.US, result.rtf))
                }
                diagnostics.save("last_asr_metrics_" + recognizedLanguage, metric)
                diagnostics.saveLong("asr_" + recognizedLanguage + "_audio_ms", result.audioMs)
                diagnostics.saveLong("asr_" + recognizedLanguage + "_inference_ms", result.inferenceMs)
                diagnostics.saveDouble("asr_" + recognizedLanguage + "_rtf", result.rtf)
                diagnostics.event("VOICE_SOURCE " + recognizedLanguage + " chars=" + result.text.length +
                    " inference_ms=" + result.inferenceMs +
                    " live_preview_chars=" + (captured.streamingText?.length ?: 0))

                mainHandler.post {
                    if (turnId != activeTurnId) {
                        voiceCaptureActive = false
                        updateDirectionUi()
                        return@post
                    }
                    voiceCaptureActive = false
                    updateDirectionUi()
                    if (language != "auto" && !autoDetectLanguage &&
                        sourceLanguageCode() != recognizedLanguage
                    ) {
                        setStatus("Направление изменилось во время записи. Повтори ввод.")
                    } else if (result.text.isBlank()) {
                        setStatus("Речь не распознана. Попробуй ещё раз.")
                    } else {
                        sourceLabelView.text = "ОРИГИНАЛ · " +
                            languageDisplayName(recognizedLanguage).uppercase(Locale.ROOT)
                        when (recognizedLanguage) {
                            "ru" -> russianAsrResultView.text = metric
                            "es" -> asrResultView.text = metric
                            "en" -> englishAsrInfoView.text = "Последнее распознавание:\n" + metric
                        }
                        inputView.setText(result.text)
                        translateAndSpeak(
                            recognizedLanguage,
                            targetLanguageForDetectedSource(recognizedLanguage),
                        )
                    }
                    refreshReport()
                }
            } catch (error: Throwable) {
                diagnostics.recordFailure("VOICE_TRANSLATION_" + language, error)
                mainHandler.post {
                    if (turnId != activeTurnId) {
                        voiceCaptureActive = false
                        updateDirectionUi()
                        return@post
                    }
                    voiceCaptureActive = false
                    updateDirectionUi()
                    setStatus("Ошибка голосового перевода: " +
                        (error.message ?: error.javaClass.simpleName))
                    stopVoiceSessionService()
                    refreshReport()
                }
            } finally {
                stopVoiceCaptureRequested = false
                if (turnId != activeTurnId) {
                    mainHandler.post {
                        voiceCaptureActive = false
                        updateDirectionUi()
                    }
                }
            }
        }
    }
    private fun captureSpeech(
        language: String,
        onPartialText: (String) -> Unit = {},
        onLanguageDetected: (String) -> Unit = {},
        onAudioLevel: (String) -> Unit = {},
        noSpeechTimeoutMs: Long = 8_000L,
        maxDurationMs: Long = 20_000L,
    ): CapturedSpeech {
        val sampleRate = 16_000
        val blockSamples = 512
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        require(minBytes > 0) { "Телефон не поддерживает запись 16 kHz mono: $minBytes" }

        fun createRecorder(source: Int): AudioRecord? {
            val candidate = try {
                AudioRecord(
                    source,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBytes * 4, sampleRate * 2 * 2),
                )
            } catch (_: Exception) {
                return null
            }
            if (candidate.state != AudioRecord.STATE_INITIALIZED) {
                candidate.release()
                return null
            }
            return candidate
        }

        val recorder = createRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            ?: createRecorder(MediaRecorder.AudioSource.MIC)
            ?: error("Android не смог открыть микрофон. Проверь разрешение и переключатель конфиденциальности микрофона.")

        // Decoding runs off the capture thread so the microphone keeps draining its buffer.
        val streamingExecutor = Executors.newSingleThreadExecutor()
        val streamingText = AtomicReference("")
        val streamingInferenceMs = AtomicLong(0L)
        val streamingError = AtomicReference<Throwable?>(null)
        var spanishStream: SpanishAsrEngine.StreamingSession? = null
        var englishStream: EnglishAsrEngine.StreamingSession? = null
        var russianStream: RussianStreamingAsrEngine.StreamingSession? = null
        var streamLanguage: String? = null
        var queuedFrameCount = 0
        var languageDetectionStarted = false

        val preRoll = java.util.ArrayDeque<ShortArray>()
        val audioFrames = ArrayList<ShortArray>()
        var preRollSamples = 0
        var speechStarted = false
        var speechSamples = 0L
        var silenceSamples = 0L
        var maxRms = 0.0
        var maxPeak = 0
        var lastLevelUpdate = 0L
        val started = SystemClock.elapsedRealtime()
        val silenceLimitSamples = sampleRate * 6L / 10L
        val preRollLimitSamples = sampleRate / 5
        val speechThresholdRms = 180.0
        val speechThresholdPeak = 700

        fun engineLoaded(target: String): Boolean = when (target) {
            "ru" -> russianStreamingAsrEngine.isLoaded()
            "es" -> asrEngine.isLoaded()
            "en" -> englishAsrEngine.isLoaded()
            else -> false
        }

        fun decodeFrameOnWorker(target: String, frame: ShortArray) {
            if (streamingError.get() != null) return
            try {
                val floats = FloatArray(frame.size) { frame[it] / 32768.0f }
                val decodeStarted = SystemClock.elapsedRealtimeNanos()
                val partial = when (target) {
                    "ru" -> russianStream?.accept(floats).orEmpty()
                    "es" -> spanishStream?.accept(floats).orEmpty()
                    "en" -> englishStream?.accept(floats).orEmpty()
                    else -> ""
                }
                streamingInferenceMs.addAndGet(
                    (SystemClock.elapsedRealtimeNanos() - decodeStarted) / 1_000_000L
                )
                if (partial.isNotBlank() && partial != streamingText.get()) {
                    streamingText.set(partial)
                    onPartialText(partial)
                }
            } catch (error: Throwable) {
                streamingError.set(error)
                diagnostics.recordFailure(target.uppercase(Locale.ROOT) + "_STREAM_DECODE", error)
            }
        }

        fun queueStreamingFrame(target: String, frame: ShortArray) {
            streamingExecutor.execute { decodeFrameOnWorker(target, frame) }
        }

        fun ensureStreamingSession() {
            val wanted = if (language == "auto") autoDetectedLanguage else language
            if (wanted.isNullOrBlank() || !engineLoaded(wanted)) return
            if (streamLanguage == null) {
                streamLanguage = wanted
                val initialFrames = audioFrames.toList()
                queuedFrameCount = initialFrames.size
                streamingExecutor.execute {
                    try {
                        when (wanted) {
                            "ru" -> russianStream = russianStreamingAsrEngine.createStreamingSession()
                            "es" -> spanishStream = asrEngine.createStreamingSession()
                            "en" -> englishStream = englishAsrEngine.createStreamingSession()
                        }
                        for (frame in initialFrames) decodeFrameOnWorker(wanted, frame)
                    } catch (error: Throwable) {
                        streamingError.set(error)
                        diagnostics.recordFailure(wanted.uppercase(Locale.ROOT) + "_STREAM_CREATE", error)
                    }
                }
            } else if (streamLanguage == wanted) {
                while (queuedFrameCount < audioFrames.size) {
                    queueStreamingFrame(wanted, audioFrames[queuedFrameCount])
                    queuedFrameCount += 1
                }
            }
        }

        fun pcmSnapshot(frames: List<ShortArray>, maxSamples: Int): ShortArray {
            val total = minOf(frames.sumOf { it.size }, maxSamples)
            val snapshot = ShortArray(total)
            var offset = 0
            for (frame in frames) {
                if (offset >= total) break
                val count = minOf(frame.size, total - offset)
                frame.copyInto(snapshot, offset, 0, count)
                offset += count
            }
            return snapshot
        }

        fun maybeStartLanguageDetection() {
            if (language != "auto" || languageDetectionStarted ||
                !spokenLanguageIdentifier.isLoaded()
            ) return
            val capturedSamples = audioFrames.sumOf { it.size }
            if (capturedSamples < sampleRate * 2) return
            languageDetectionStarted = true
            val snapshot = pcmSnapshot(audioFrames, sampleRate * 4)
            modelLoader.execute {
                try {
                    val detected = normalizeDetectedLanguage(
                        spokenLanguageIdentifier.identify(snapshot, sampleRate)
                    )
                    autoDetectedLanguage = detected
                    diagnostics.event("AUTO_LANGUAGE_DETECTED $detected")
                    mainHandler.post {
                        onLanguageDetected(detected)
                    }
                    loadAsrModelBlocking(detected)
                } catch (error: Throwable) {
                    autoDetectionError = error.message ?: error.javaClass.simpleName
                    diagnostics.recordFailure("AUTO_LANGUAGE_DETECTION", error)
                }
            }
        }

        fun closeStreamsOnWorker() {
            try { spanishStream?.close() } catch (_: Exception) {}
            try { englishStream?.close() } catch (_: Exception) {}
            try { russianStream?.close() } catch (_: Exception) {}
            spanishStream = null
            englishStream = null
            russianStream = null
        }

        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                error("Android не перевёл микрофон в режим записи")
            }
            diagnostics.event("MIC_CAPTURE_STARTED source=" + recorder.audioSource +
                " sample_rate=" + sampleRate + " min_buffer_bytes=" + minBytes)

            val block = ShortArray(blockSamples)
            while (!stopVoiceCaptureRequested &&
                SystemClock.elapsedRealtime() - started < maxDurationMs
            ) {
                val count = recorder.read(block, 0, block.size, AudioRecord.READ_BLOCKING)
                if (count == AudioRecord.ERROR_DEAD_OBJECT) {
                    error("Микрофон отключился во время записи (ERROR_DEAD_OBJECT)")
                }
                if (count == AudioRecord.ERROR_INVALID_OPERATION ||
                    count == AudioRecord.ERROR_BAD_VALUE
                ) {
                    error("Ошибка чтения микрофона: $count")
                }
                if (count < 0) error("AudioRecord.read завершился с кодом $count")
                if (count == 0) continue

                val frame = block.copyOf(count)
                var sumSquares = 0.0
                var peak = 0
                for (sample in frame) {
                    val value = sample.toInt()
                    val absolute = kotlin.math.abs(value)
                    if (absolute > peak) peak = absolute
                    sumSquares += value.toDouble() * value.toDouble()
                }
                val rms = if (frame.isNotEmpty()) sqrt(sumSquares / frame.size) else 0.0
                if (rms > maxRms) maxRms = rms
                if (peak > maxPeak) maxPeak = peak
                val dbfs = if (rms > 0.0) 20.0 * log10(rms / 32768.0) else -120.0
                val speechLike = rms >= speechThresholdRms || peak >= speechThresholdPeak

                if (!speechStarted) {
                    preRoll.addLast(frame)
                    preRollSamples += frame.size
                    while (preRollSamples > preRollLimitSamples && preRoll.isNotEmpty()) {
                        preRollSamples -= preRoll.removeFirst().size
                    }
                    if (speechLike) {
                        speechStarted = true
                        while (preRoll.isNotEmpty()) {
                            audioFrames.add(preRoll.removeFirst())
                        }
                        speechSamples = frame.size.toLong()
                        preRollSamples = 0
                        onAudioLevel("Речь обнаружена · уровень " +
                            "%.1f".format(Locale.US, dbfs) + " dBFS")
                    }
                } else {
                    audioFrames.add(frame)
                    if (speechLike) {
                        speechSamples += frame.size
                        silenceSamples = 0L
                    } else {
                        silenceSamples += frame.size
                    }
                }

                // Detection/model initialization and recognition do not block mic reads.
                maybeStartLanguageDetection()
                ensureStreamingSession()

                val now = SystemClock.elapsedRealtime()
                if (now - lastLevelUpdate >= 350L) {
                    lastLevelUpdate = now
                    val label = if (speechStarted) {
                        "Слушаю речь · уровень " + "%.1f".format(Locale.US, dbfs) + " dBFS"
                    } else {
                        "Микрофон активен · скажи фразу · " +
                            "%.1f".format(Locale.US, dbfs) + " dBFS"
                    }
                    onAudioLevel(label)
                    diagnostics.save("last_mic_level", label)
                }

                if (speechStarted &&
                    speechSamples >= sampleRate / 4L &&
                    silenceSamples >= silenceLimitSamples
                ) break

                if (!speechStarted &&
                    SystemClock.elapsedRealtime() - started >= noSpeechTimeoutMs
                ) {
                    error(
                        "Микрофон получает слишком тихий сигнал. Максимум: " +
                            "%.0f".format(Locale.US, maxRms) + " RMS, peak " + maxPeak +
                            ". Проверь системный доступ к микрофону и говори ближе к телефону."
                    )
                }
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
        }

        var finalStreamText = ""
        try {
            if (streamLanguage != null && streamingError.get() == null) {
                finalStreamText = streamingExecutor.submit<String> {
                    val decodeStarted = SystemClock.elapsedRealtimeNanos()
                    val finalText = when (streamLanguage) {
                        "ru" -> russianStream?.finish().orEmpty()
                        "es" -> spanishStream?.finish().orEmpty()
                        "en" -> englishStream?.finish().orEmpty()
                        else -> ""
                    }
                    streamingInferenceMs.addAndGet(
                        (SystemClock.elapsedRealtimeNanos() - decodeStarted) / 1_000_000L
                    )
                    if (finalText.isNotBlank()) streamingText.set(finalText)
                    closeStreamsOnWorker()
                    finalText
                }.get()
            } else {
                streamingExecutor.submit<Unit> { closeStreamsOnWorker() }.get()
            }
        } catch (error: Throwable) {
            diagnostics.recordFailure("STREAM_FINISH", error)
        } finally {
            streamingExecutor.shutdownNow()
        }

        if (!speechStarted || speechSamples < sampleRate / 4L || audioFrames.isEmpty()) {
            error("Речь не обнаружена. Максимальный уровень микрофона: " +
                "%.0f".format(Locale.US, maxRms) + " RMS / peak " + maxPeak)
        }

        val totalSamples = audioFrames.sumOf { it.size }
        val output = ShortArray(totalSamples)
        var offset = 0
        for (frame in audioFrames) {
            frame.copyInto(output, offset)
            offset += frame.size
        }
        micResult = "Записано " + output.size + " samples / " +
            (output.size * 1000L / sampleRate) + " ms; max RMS=" +
            "%.0f".format(Locale.US, maxRms) + "; peak=" + maxPeak
        diagnostics.save("mic_result", micResult)
        diagnostics.event("MIC_CAPTURE_DONE " + micResult)
        return CapturedSpeech(
            output,
            streamingText.get().takeIf { it.isNotBlank() }
                ?: finalStreamText.takeIf { it.isNotBlank() },
            streamingInferenceMs.get(),
            if (language == "auto") autoDetectedLanguage else language,
        )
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
                    stopVoiceSessionService()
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
                    stopVoiceSessionService()
                    refreshReport()
                }
            }
        }
    }

    private fun prepareEnglishAsr(onReady: (() -> Unit)? = null) {
        prepareAsrModel("en", onReady)
    }
    private fun prepareSpanishAsr(onReady: (() -> Unit)? = null) {
        prepareAsrModel("es", onReady)
    }
    private fun prepareRussianAsr(onReady: (() -> Unit)? = null) {
        prepareAsrModel("ru", onReady)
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
            append("sherpa-onnx Russian streaming: ").append(if (russianStreamingAsrEngine.isLoaded()) "loaded" else "not loaded").append('\n')
            append("Language identification loaded: ").append(spokenLanguageIdentifier.isLoaded()).append('\n')
            append("Language identification model files: ").append(spokenLanguageIdentifier.modelDiskBytes(this@MainActivity)).append(" bytes\n")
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
            val ruModelDir = russianStreamingAsrEngine.modelDirectory(this@MainActivity)
            append("Russian streaming model directory exists: ").append(ruModelDir.exists()).append('\n')
            append("Russian streaming model files total: ")
                .append(russianStreamingAsrEngine.modelDiskBytes(this@MainActivity)).append(" bytes\n")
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
        val streamingBytes = russianStreamingAsrEngine.modelDiskBytes(this)
        val legacyBytes = russianAsrEngine.modelDiskBytes(this)
        val bytes = streamingBytes + legacyBytes
        AlertDialog.Builder(this)
            .setTitle("Удалить русские ASR-модели?")
            .setMessage(
                "Будут удалены потоковая и старая русская модели. " +
                    "Можно освободить примерно " +
                    "%.1f MiB".format(Locale.US, bytes / 1_048_576.0) +
                    ". Модель автоопределения языка и переводческие пакеты останутся."
            )
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                setStatus("Удаление русских ASR-моделей...")
                worker.execute {
                    try {
                        russianStreamingAsrEngine.close()
                        russianAsrEngine.close()
                        val streamingDir = russianStreamingAsrEngine.modelDirectory(this)
                        val legacyDir = russianAsrEngine.modelDirectory(this)
                        val streamingRemoved = !streamingDir.exists() || streamingDir.deleteRecursively()
                        val legacyRemoved = !legacyDir.exists() || legacyDir.deleteRecursively()
                        val removed = streamingRemoved && legacyRemoved
                        diagnostics.save("ru_asr_load_result", "Модель удалена пользователем")
                        diagnostics.saveLong("ru_asr_load_ms", -1L)
                        diagnostics.save("ru_asr_run_result", "Русский ASR ещё не проверялся")
                        diagnostics.saveLong("ru_asr_audio_ms", -1L)
                        diagnostics.saveLong("ru_asr_inference_ms", -1L)
                        diagnostics.saveDouble("ru_asr_rtf", -1.0)
                        diagnostics.stage("ru_asr_cleanup_completed")
                        diagnostics.event("RU_MODEL_CLEANUP removed=" + removed)
                        mainHandler.post {
                            russianAsrInfoView.text = "Русские ASR-модели удалены"
                            russianAsrResultView.text = "Русский ASR ещё не проверялся"
                            setStatus(
                                if (removed) "Файлы русских моделей удалены"
                                else "Не все файлы русских моделей удалось удалить"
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

    private fun roundedBackground(
        fill: Int,
        radius: Int = dp(12),
        stroke: Int = fill,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radius.toFloat()
        if (stroke != fill) setStroke(dp(1), stroke)
    }

    private fun panelText(value: String): TextView {
        return text(value, 13, Color.rgb(220, 229, 240), false).apply {
            setPadding(dp(13), dp(12), dp(13), dp(12))
            background = roundedBackground(Color.rgb(24, 36, 53), dp(12), Color.rgb(42, 56, 72))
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
            textSize = 13f
            setTextColor(Color.rgb(224, 233, 242))
            background = roundedBackground(Color.rgb(27, 36, 49), dp(11), Color.rgb(45, 60, 77))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) stateListAnimator = null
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

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || isFinishing || isDestroyed) return
        worker.execute {
            if (!voiceCaptureActive &&
                (!::continuousModeCheckBox.isInitialized || !continuousModeCheckBox.isChecked)
            ) {
                asrEngine.close()
                russianAsrEngine.close()
                russianStreamingAsrEngine.close()
                englishAsrEngine.close()
                spokenLanguageIdentifier.close()
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) supertonicTtsEngine.close()
                diagnostics.event("MEMORY_TRIM level=" + level)
            }
        }
    }

    override fun onDestroy() {
        diagnostics.stage("activity_destroyed")
        diagnostics.endSession()
        stopVoiceSessionService()
        stopVoiceCaptureRequested = true
        activeTurnId += 1L
        supertonicTtsEngine.stop()
        tts?.stop()
        tts?.shutdown()
        translationEngine.close()
        vadEngine.close()
        supertonicTtsEngine.close()
        asrEngine.close()
        russianAsrEngine.close()
        russianStreamingAsrEngine.close()
        englishAsrEngine.close()
        spokenLanguageIdentifier.close()
        worker.shutdownNow()
        modelLoader.shutdownNow()
        super.onDestroy()
    }
    companion object {
        private const val REQUEST_MIC = 4102
    }
}
