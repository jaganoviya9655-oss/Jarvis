package com.jarvis.assistant

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import java.io.File

data class ModelSpec(
    val id: String,
    val title: String,
    val url: String,
    val fileName: String,
    val bytes: Long,
    /** Qwen3 "thinks" by default, which is slow; this suffix switches it off. */
    val promptSuffix: String
)

object Models {
    val SMART = ModelSpec(
        id = "qwen25_15b",
        title = "Smart: Qwen2.5 1.5B (1.5 GB, best answers)",
        url = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/" +
            "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
        fileName = "qwen2.5-1.5b.litertlm",
        bytes = 1_597_922_856L,
        promptSuffix = ""
    )
    val SMALL = ModelSpec(
        id = "qwen3_06b",
        title = "Small: Qwen3 0.6B (0.6 GB, less RAM)",
        url = "https://huggingface.co/litert-community/Qwen3-0.6B/resolve/main/Qwen3-0.6B.litertlm",
        fileName = "qwen3-0.6b.litertlm",
        bytes = 613_722_264L,
        promptSuffix = " /no_think"
    )
    val ALL = listOf(SMART, SMALL)

    fun selected(c: Context): ModelSpec = ALL.firstOrNull { it.id == Prefs.modelId(c) } ?: SMART

    fun file(c: Context, m: ModelSpec) =
        File(c.getExternalFilesDir(null) ?: c.filesDir, "models/${m.fileName}")

    fun ready(c: Context, m: ModelSpec) = file(c, m).length() == m.bytes

    /** The selected model if downloaded, otherwise any downloaded one. */
    fun usable(c: Context): ModelSpec? = selected(c).takeIf { ready(c, it) } ?: ALL.firstOrNull { ready(c, it) }

    fun download(c: Context, m: ModelSpec) {
        val dm = c.getSystemService(DownloadManager::class.java)
        Prefs.downloadId(c).takeIf { it >= 0 }?.let { dm.remove(it) }
        file(c, m).apply { parentFile?.mkdirs(); delete() }
        val request = DownloadManager.Request(Uri.parse(m.url))
            .setTitle("Jarvis model: ${m.title}")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalFilesDir(c, null, "models/${m.fileName}")
        Prefs.setDownload(c, dm.enqueue(request), m.id)
    }

    /** Human-readable model state for the UI. */
    fun status(c: Context, m: ModelSpec): String {
        if (ready(c, m)) return "✅ ${m.title.substringBefore(':')} model ready (offline)"
        val id = Prefs.downloadId(c)
        if (id >= 0 && Prefs.downloadModel(c) == m.id) {
            val dm = c.getSystemService(DownloadManager::class.java)
            dm.query(DownloadManager.Query().setFilterById(id))?.use { cur ->
                if (cur.moveToFirst()) {
                    val done = cur.getLong(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val pct = (done * 100 / m.bytes).toInt().coerceIn(0, 100)
                    return when (cur.getInt(cur.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                        DownloadManager.STATUS_RUNNING -> "⬇️ Downloading… $pct%"
                        DownloadManager.STATUS_PENDING -> "⏳ Download queued…"
                        DownloadManager.STATUS_PAUSED -> "⏸ Download paused (waiting for network) $pct%"
                        DownloadManager.STATUS_FAILED -> "❌ Download failed, tap Download to retry"
                        else -> "Finishing… $pct%"
                    }
                }
            }
        }
        return "❌ Model not downloaded (${m.bytes / 1_000_000} MB)"
    }
}
