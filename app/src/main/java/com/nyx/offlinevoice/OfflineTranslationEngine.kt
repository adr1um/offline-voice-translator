package com.nyx.offlinevoice

import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

/**
 * On-device RU <-> ES text translation.
 *
 * Models are delivered by ML Kit / Google Play services. After both language
 * packs are downloaded, translate() runs on-device and does not upload text.
 * The implementation keeps one active direction at a time to limit memory.
 */
class OfflineTranslationEngine {
    private var translator: Translator? = null
    private var activePair: String? = null

    fun prepare(sourceCode: String, targetCode: String): Task<Void> {
        require(sourceCode != targetCode) { "Source and target languages must differ" }
        val pair = "$sourceCode-$targetCode"
        if (translator == null || activePair != pair) {
            translator?.close()
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(toMlKitCode(sourceCode))
                .setTargetLanguage(toMlKitCode(targetCode))
                .build()
            translator = Translation.getClient(options)
            activePair = pair
        }
        return requireNotNull(translator).downloadModelIfNeeded(DownloadConditions.Builder().build())
    }

    fun translate(text: String): Task<String> {
        require(text.isNotBlank()) { "Enter some text to translate" }
        val active = translator ?: error("Download the translation models first")
        return active.translate(text.trim())
    }

    fun close() {
        translator?.close()
        translator = null
        activePair = null
    }

    fun deleteRussianSpanishModels(): Task<Void> {
        close()
        val manager = RemoteModelManager.getInstance()
        val russian = TranslateRemoteModel.Builder(TranslateLanguage.RUSSIAN).build()
        val spanish = TranslateRemoteModel.Builder(TranslateLanguage.SPANISH).build()
        val english = TranslateRemoteModel.Builder(TranslateLanguage.ENGLISH).build()
        return Tasks.whenAll(
            manager.deleteDownloadedModel(russian),
            manager.deleteDownloadedModel(spanish),
            manager.deleteDownloadedModel(english)
        )
    }

    private fun toMlKitCode(code: String): String = when (code) {
        "ru" -> TranslateLanguage.RUSSIAN
        "es" -> TranslateLanguage.SPANISH
        "en" -> TranslateLanguage.ENGLISH
        else -> error("Unsupported language: $code")
    }
}
