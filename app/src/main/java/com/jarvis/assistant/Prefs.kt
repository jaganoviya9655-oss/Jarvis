package com.jarvis.assistant

import android.content.Context

object Prefs {
    const val DEFAULT_MODEL = "gemini-2.5-flash"

    private fun p(c: Context) = c.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun apiKey(c: Context): String = p(c).getString("api_key", "") ?: ""
    fun model(c: Context): String =
        (p(c).getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL).ifBlank { DEFAULT_MODEL }

    fun save(c: Context, key: String, model: String) {
        p(c).edit().putString("api_key", key.trim()).putString("model", model.trim()).apply()
    }
}
