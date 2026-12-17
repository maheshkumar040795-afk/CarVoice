package com.mahi.carvoice

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("carvoice", Context.MODE_PRIVATE)

    /** Wake phrases, comma separated, e.g. "jarvis, hey toto" */
    fun wakeWordsRaw(c: Context) = sp(c).getString("wake_words", DEFAULT_WAKE) ?: DEFAULT_WAKE
    fun wakeWords(c: Context): List<String> =
        wakeWordsRaw(c).split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("jarvis") }
    fun geminiKey(c: Context) = sp(c).getString("gemini_key", "") ?: ""
    fun claudeKey(c: Context) = sp(c).getString("claude_key", "") ?: ""

    /** Blank = use the default model of whichever AI is in use. */
    fun modelOverride(c: Context) = sp(c).getString("model", "") ?: ""
    fun language(c: Context) = sp(c).getString("lang", "ta-IN") ?: "ta-IN"

    /** spotify | youtube_music | youtube */
    fun musicApp(c: Context) = sp(c).getString("music_app", "spotify") ?: "spotify"
    fun spokenReplies(c: Context) = sp(c).getBoolean("speak", true)

    fun save(
        c: Context, wake: String, gemini: String, claude: String, model: String,
        lang: String, music: String, speak: Boolean
    ) {
        sp(c).edit()
            .putString("wake_words", wake.trim().ifBlank { DEFAULT_WAKE })
            .putString("gemini_key", gemini.trim())
            .putString("claude_key", claude.trim())
            .putString("model", model.trim())
            .putString("lang", lang.trim().ifBlank { "ta-IN" })
            .putString("music_app", music)
            .putBoolean("speak", speak)
            .apply()
    }

    const val DEFAULT_WAKE = "jarvis, hey toto"
    const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
    const val DEFAULT_CLAUDE_MODEL = "claude-haiku-5-5"
}
