package com.nyx.offlinevoice

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Private crash journal. Audio and transcripts are never written here. */
class DiagnosticsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("nyx_diagnostics_v1", Context.MODE_PRIVATE)
    private val logFile = File(appContext.filesDir, "nyx-diagnostics.log")

    @Synchronized
    fun beginSession(): String? {
        val wasActive = prefs.getBoolean("session_active", false)
        val previousStage = prefs.getString("current_stage", "unknown") ?: "unknown"
        val previousExit = if (wasActive) {
            "Предыдущий процесс завершился без штатного закрытия. Последний этап: $previousStage"
        } else {
            null
        }
        if (wasActive) {
            prefs.edit()
                .putString("previous_interruption", previousExit)
                .putLong("previous_interruption_time", System.currentTimeMillis())
                .commit()
            append("INTERRUPTED previous_stage=$previousStage")
        }
        prefs.edit()
            .putBoolean("session_active", true)
            .putString("current_stage", "app_start")
            .putLong("session_started", System.currentTimeMillis())
            .commit()
        append(
            "SESSION_START app_version=" + BuildConfig.VERSION_NAME +
                " version_code=" + BuildConfig.VERSION_CODE
        )
        return previousExit
    }

    @Synchronized
    fun stage(value: String) {
        prefs.edit().putString("current_stage", value).commit()
        append("STAGE $value")
    }

    @Synchronized
    fun event(value: String) {
        append("EVENT $value")
    }

    fun save(key: String, value: String) {
        prefs.edit().putString("saved_$key", value).apply()
    }

    fun saved(key: String, fallback: String): String =
        prefs.getString("saved_$key", fallback) ?: fallback

    fun saveLong(key: String, value: Long) {
        prefs.edit().putLong("saved_$key", value).apply()
    }

    fun savedLong(key: String, fallback: Long): Long =
        prefs.getLong("saved_$key", fallback)

    fun saveDouble(key: String, value: Double) {
        prefs.edit().putString("saved_$key", value.toString()).apply()
    }

    fun savedDouble(key: String, fallback: Double): Double =
        prefs.getString("saved_$key", null)?.toDoubleOrNull() ?: fallback

    @Synchronized
    fun recordFailure(label: String, error: Throwable) {
        val stack = buildString {
            append(label).append(": ")
            append(error.javaClass.name).append(": ")
            append(error.message ?: "(no message)").append('\n')
            error.stackTrace.take(35).forEach { append("  at ").append(it).append('\n') }
            var cause = error.cause
            var depth = 0
            while (cause != null && depth < 3) {
                append("Caused by: ").append(cause.javaClass.name)
                    .append(": ").append(cause.message).append('\n')
                cause.stackTrace.take(12).forEach { append("  at ").append(it).append('\n') }
                cause = cause.cause
                depth++
            }
        }
        prefs.edit().putString("last_exception", stack.take(12_000)).commit()
        append("FAILURE $label " + error.javaClass.name + ": " + (error.message ?: "(no message)"))
        append(stack.take(8_000))
    }

    fun previousInterruption(): String =
        prefs.getString("previous_interruption", "Нет данных о предыдущем аварийном завершении")
            ?: "Нет данных о предыдущем аварийном завершении"

    fun lastException(): String =
        prefs.getString("last_exception", "Нет перехваченных Java/Kotlin-исключений")
            ?: "Нет перехваченных Java/Kotlin-исключений"

    fun currentStage(): String =
        prefs.getString("current_stage", "unknown") ?: "unknown"

    fun logTail(maxChars: Int = 12_000): String {
        return try {
            if (!logFile.isFile) return "Журнал пока пуст"
            val text = logFile.readText(Charsets.UTF_8)
            if (text.length <= maxChars) text else text.takeLast(maxChars)
        } catch (error: Exception) {
            "Не удалось прочитать журнал: " + error.message
        }
    }

    @Synchronized
    fun endSession() {
        prefs.edit().putBoolean("session_active", false).commit()
        append("SESSION_END")
    }

    @Synchronized
    private fun append(line: String) {
        try {
            val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                .format(Date())
            logFile.appendText(timestamp + " " + line + "\n", Charsets.UTF_8)
            if (logFile.length() > 96 * 1024) {
                val tail = logFile.readText(Charsets.UTF_8).takeLast(48 * 1024)
                logFile.writeText(tail, Charsets.UTF_8)
            }
        } catch (_: Exception) {
            // Diagnostics must never crash the application.
        }
    }
}
