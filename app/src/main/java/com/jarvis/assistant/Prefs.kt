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

    /** Wake-word score needed to trigger; lower is more sensitive. */
    fun threshold(c: Context): Float = p(c).getFloat("threshold", 0.35f)
    fun setThreshold(c: Context, v: Float) = p(c).edit().putFloat("threshold", v).apply()

    fun modelId(c: Context): String = p(c).getString("model_id", Models.SMART.id) ?: Models.SMART.id
    fun setModelId(c: Context, id: String) = p(c).edit().putString("model_id", id).apply()

    fun downloadId(c: Context): Long = p(c).getLong("download_id", -1L)
    fun downloadModel(c: Context): String = p(c).getString("download_model", "") ?: ""
    fun setDownload(c: Context, id: Long, model: String) =
        p(c).edit().putLong("download_id", id).putString("download_model", model).apply()
}
